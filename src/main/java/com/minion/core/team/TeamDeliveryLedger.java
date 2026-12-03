package com.minion.core.team;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 团队消息的执行链与结果链（2026-12-03，开发说明《多子 Agent 长任务可靠性修复》§3/§4）。
 *
 * <p>以前一次 {@code ack} 同时表达“消息已读 / 工作完成 / 结果已交付”：回执写不回去也 ack，结果永久丢失；
 * 崩溃在 ack 前又会把有副作用的执行重跑一遍。现在拆成三段：
 * <ol>
 *   <li>消息链：{@link TeamMailbox} 的 inbox + 已读游标（不变，at-least-once 投递）；</li>
 *   <li>执行链：{@link ExecutionAttempt}——一条消息的一次执行尝试，先租约后执行，状态
 *       {@code leased → running → returned_pending | failed | interrupted_needs_review | cancelled}；</li>
 *   <li>结果链：{@link OutboxRecord}——结果先落盘（pending），投递成功才 delivered；投不出去只重试投递，
 *       超界才 dead_letter（可读、可人工重投）。</li>
 * </ol>
 * 不变量：结果没落盘不得确认交付；旧执行没静止且副作用没核对不得重跑；同一 messageId 不会同时有两个运行中的 attempt；
 * 崩溃恢复只能得到 interrupted_needs_review，不会悄悄变成成功。
 * 每个成员两个 JSON 文件（attempts/{agent}.json、outbox/{agent}.json），原子替换写；损坏隔离为 .corrupt-{时间} 并停在
 * recovery_required，不按空重建。
 */
public final class TeamDeliveryLedger {

    public static final String LEASED = "leased", RUNNING = "running", RETURNED_PENDING = "returned_pending",
            FAILED = "failed", INTERRUPTED_NEEDS_REVIEW = "interrupted_needs_review", CANCELLED = "cancelled";

    public static final String OUTBOX_PENDING = "pending", OUTBOX_DELIVERED = "delivered", OUTBOX_DEAD_LETTER = "dead_letter";

    /** 投递失败多少次后进 dead_letter（team.outbox.maxAttempts，默认 300；之后仍可人工重投） */
    static volatile int maxDeliveryAttempts = 300;

    private static final Gson GSON = new Gson();

    /** 执行链：一条消息的一次执行尝试 */
    public static final class ExecutionAttempt {
        public String attemptId;
        public String messageId;
        public String workerId;
        public String team;
        public String status = LEASED;
        /** 持有租约的进程 / 线程标识 */
        public String leaseOwner;
        public long leaseEpoch;
        public long startedAt;
        public long finishedAt;
        /** none = 确定没发生副作用（执行根本没开始）；unknown = 不确定；confirmed = 已核对有副作用 */
        public String sideEffectStatus = "unknown";
        /** 结果引用（outbox 记录 id） */
        public String resultRef;
        public String lastError;
    }

    /** 结果链：已落盘、待投递 / 已投递 / 死信 的回执 */
    public static final class OutboxRecord {
        public String outboxId;
        public String messageId;
        public String attemptId;
        public String team;
        public String from;
        public String to;
        public String status = OUTBOX_PENDING;
        public String text;
        public long firstCreatedAt;
        public long lastUpdatedAt;
        public long deliveredAt;
        public int attempts;
        public String deliveryError;
    }

    private final Path teamDir;
    private final String team;
    private final Path attemptsDir;
    private final Path outboxDir;

    public TeamDeliveryLedger(Path teamsRoot, String team) {
        if (team == null || !team.matches("[A-Za-z0-9_.-]{1,64}")) throw new IllegalArgumentException("Invalid team name");
        this.team = team;
        this.teamDir = teamsRoot.resolve(team);
        this.attemptsDir = teamDir.resolve("attempts");
        this.outboxDir = teamDir.resolve("outbox");
    }

    public String team() { return team; }

    // ==================== 执行链 ====================

    /** 某成员的全部执行尝试（按创建顺序） */
    public synchronized List<ExecutionAttempt> attempts(String agent) throws IOException {
        return readList(attemptsFile(agent), new TypeToken<List<ExecutionAttempt>>() { }.getType());
    }

    /** 这条消息最近一次尝试；没有则 null */
    public synchronized ExecutionAttempt latestFor(String agent, String messageId) throws IOException {
        ExecutionAttempt latest = null;
        for (ExecutionAttempt a : attempts(agent)) if (a.messageId != null && a.messageId.equals(messageId)) latest = a;
        return latest;
    }

    /** 开始执行一条消息前取租约。
     *  @return 新建的 leased attempt；已有尝试且不允许新建时返回 null（调用方不得执行）
     *  @throws IOException 账本损坏 */
    public synchronized ExecutionAttempt begin(String agent, String messageId, String leaseOwner, boolean allowNewAttempt)
            throws IOException {
        ExecutionAttempt latest = latestFor(agent, messageId);
        if (latest != null) {
            if (LEASED.equals(latest.status) || RUNNING.equals(latest.status)) return null;   // 运行中：不得再启动
            boolean provedNoSideEffect = "none".equals(latest.sideEffectStatus);
            if (!(allowNewAttempt && provedNoSideEffect)) return null;   // 终态：不重跑，等人工核对
        }
        List<ExecutionAttempt> all = attempts(agent);
        ExecutionAttempt fresh = new ExecutionAttempt();
        fresh.attemptId = UUID.randomUUID().toString();
        fresh.messageId = messageId;
        fresh.workerId = agent;
        fresh.team = team;
        fresh.status = LEASED;
        fresh.leaseOwner = leaseOwner;
        fresh.leaseEpoch = all.size() + 1;
        fresh.startedAt = System.currentTimeMillis();
        all.add(fresh);
        writeList(attemptsFile(agent), all);
        return copy(fresh, ExecutionAttempt.class);
    }

    public synchronized void markRunning(String agent, String attemptId) throws IOException {
        List<ExecutionAttempt> all = attempts(agent);
        for (ExecutionAttempt a : all) if (attemptId.equals(a.attemptId)) {
            if (LEASED.equals(a.status)) { a.status = RUNNING; writeList(attemptsFile(agent), all); }
            return;
        }
    }

    /** 结束一次尝试：状态与副作用结论一起记（终态不可再变，除非是 interrupted → cancelled 的人工收口） */
    public synchronized void finish(String agent, String attemptId, String status, String sideEffectStatus, String error)
            throws IOException {
        List<ExecutionAttempt> all = attempts(agent);
        for (ExecutionAttempt a : all) if (attemptId.equals(a.attemptId)) {
            a.status = status;
            if (sideEffectStatus != null) a.sideEffectStatus = sideEffectStatus;
            a.lastError = error;
            a.finishedAt = System.currentTimeMillis();
            writeList(attemptsFile(agent), all);
            return;
        }
        throw new IOException("执行尝试不存在: " + attemptId);
    }

    /** 崩溃恢复：本进程启动时仍停在 leased / running 的尝试，说明创建它的线程已不在——只能标成 interrupted_needs_review，
     *  副作用不确定；不自动重跑。返回改写的条数。 */
    public synchronized int recoverInterrupted(String agent, String note) throws IOException {
        int changed = 0;
        List<ExecutionAttempt> all = attempts(agent);
        for (ExecutionAttempt a : all) {
            if (!LEASED.equals(a.status) && !RUNNING.equals(a.status)) continue;
            a.status = INTERRUPTED_NEEDS_REVIEW;
            if (!"none".equals(a.sideEffectStatus)) a.sideEffectStatus = "unknown";
            a.lastError = note;
            a.finishedAt = System.currentTimeMillis();
            changed++;
        }
        if (changed > 0) writeList(attemptsFile(agent), all);
        return changed;
    }

    /** 人工收口：放弃一条 interrupted_needs_review（不重跑） */
    public synchronized void dismiss(String agent, String attemptId, String note) throws IOException {
        finish(agent, attemptId, CANCELLED, null, note);
    }

    // ==================== 结果链 ====================

    public synchronized List<OutboxRecord> outbox(String agent) throws IOException {
        return readList(outboxFile(agent), new TypeToken<List<OutboxRecord>>() { }.getType());
    }

    /** 执行结束：结果先落盘（pending），attempt 转 returned_pending。返回 outbox 记录。 */
    public synchronized OutboxRecord persistResult(String agent, String attemptId, String messageId, String to, String text)
            throws IOException {
        List<OutboxRecord> all = outbox(agent);
        for (OutboxRecord r : all) if (attemptId.equals(r.attemptId)) return copy(r, OutboxRecord.class);   // 幂等：同一 attempt 只落一份
        OutboxRecord r = new OutboxRecord();
        r.outboxId = UUID.randomUUID().toString();
        r.messageId = messageId;
        r.attemptId = attemptId;
        r.team = team;
        r.from = agent;
        r.to = to;
        r.text = text;
        r.status = OUTBOX_PENDING;
        long now = System.currentTimeMillis();
        r.firstCreatedAt = now;
        r.lastUpdatedAt = now;
        all.add(r);
        writeList(outboxFile(agent), all);
        List<ExecutionAttempt> attempts = attempts(agent);
        for (ExecutionAttempt a : attempts) if (attemptId.equals(a.attemptId)) {
            a.status = RETURNED_PENDING;
            a.resultRef = r.outboxId;
            a.finishedAt = now;
        }
        writeList(attemptsFile(agent), attempts);
        return copy(r, OutboxRecord.class);
    }

    /** 实际发信的动作（由 TeamMailbox.send 提供，便于测试替换） */
    public interface Sender { void send(String from, String to, String type, String text) throws IOException; }

    /** 投递全部 pending 的结果：成功的记 delivered；失败的留 pending 下次再试，超界进 dead_letter。
     *  @return 投完之后是否没有 pending 了（true = 可以推进 ack） */
    public synchronized boolean deliverPending(String agent, Sender sender) throws IOException {
        List<OutboxRecord> all = outbox(agent);
        boolean changed = false, pendingRemains = false;
        for (OutboxRecord r : all) {
            if (!OUTBOX_PENDING.equals(r.status)) continue;
            try {
                sender.send(r.from, r.to, "text", r.text);
                r.status = OUTBOX_DELIVERED;
                r.deliveredAt = System.currentTimeMillis();
                r.deliveryError = null;
            } catch (IOException unavailable) {
                r.attempts++;
                r.deliveryError = unavailable.getMessage();
                if (r.attempts >= maxDeliveryAttempts) r.status = OUTBOX_DEAD_LETTER;
                else pendingRemains = true;
            }
            r.lastUpdatedAt = System.currentTimeMillis();
            changed = true;
        }
        if (changed) writeList(outboxFile(agent), all);
        return !pendingRemains;
    }

    public synchronized boolean hasPendingFor(String agent, String messageId) throws IOException {
        for (OutboxRecord r : outbox(agent)) if (messageId.equals(r.messageId) && OUTBOX_PENDING.equals(r.status)) return true;
        return false;
    }

    /** 死信：可读、可导出、可人工重投 */
    public synchronized List<OutboxRecord> deadLetters(String agent) throws IOException {
        List<OutboxRecord> out = new ArrayList<OutboxRecord>();
        for (OutboxRecord r : outbox(agent)) if (OUTBOX_DEAD_LETTER.equals(r.status)) out.add(r);
        return out;
    }

    /** 人工重投一条死信：回到 pending、计数清零 */
    public synchronized boolean redeliver(String agent, String outboxId) throws IOException {
        List<OutboxRecord> all = outbox(agent);
        for (OutboxRecord r : all) if (outboxId.equals(r.outboxId)) {
            r.status = OUTBOX_PENDING; r.attempts = 0; r.deliveryError = null; r.lastUpdatedAt = System.currentTimeMillis();
            writeList(outboxFile(agent), all);
            return true;
        }
        return false;
    }

    /** 状态一览（TeamBoard / 诊断用）：需要人工核对的尝试与死信 */
    public synchronized String recoverySummary(String agent) throws IOException {
        StringBuilder out = new StringBuilder();
        for (ExecutionAttempt a : attempts(agent)) if (INTERRUPTED_NEEDS_REVIEW.equals(a.status))
            out.append("interrupted_needs_review: message=").append(a.messageId).append(" attempt=").append(a.attemptId)
               .append(" 副作用=").append(a.sideEffectStatus).append('\n');
        for (OutboxRecord r : deadLetters(agent))
            out.append("dead_letter: message=").append(r.messageId).append(" to=").append(r.to)
               .append(" 错误=").append(r.deliveryError).append('\n');
        return out.toString();
    }

    // ==================== 持久化 ====================

    private Path attemptsFile(String agent) throws IOException { return file(attemptsDir, agent); }
    private Path outboxFile(String agent) throws IOException { return file(outboxDir, agent); }

    private static Path file(Path dir, String agent) throws IOException {
        if (agent == null || !agent.matches("[A-Za-z0-9_.-]{1,64}")) throw new IOException("成员名非法: " + agent);
        return dir.resolve(agent + ".json");
    }

    private <T> List<T> readList(Path file, java.lang.reflect.Type type) throws IOException {
        if (!Files.isRegularFile(file)) return new ArrayList<T>();
        String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        try {
            List<T> parsed = GSON.fromJson(json, type);
            return parsed == null ? new ArrayList<T>() : parsed;
        } catch (RuntimeException corrupt) {
            Path quarantine = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
            try (java.io.InputStream in = Files.newInputStream(file)) { Files.copy(in, quarantine); }
            com.minion.core.diagnostics.DiagnosticLog.warn("team", "团队账本损坏，已隔离到 " + quarantine + "；停在 recovery_required，不按空重建");
            throw new IOException("团队账本损坏（已备份到 " + quarantine.getFileName() + "），需人工核对后再继续: " + file.getFileName());
        }
    }

    private void writeList(Path file, List<?> values) throws IOException {
        Files.createDirectories(file.getParent());
        AtomicFiles.writeText(file, GSON.toJson(values), StandardCharsets.UTF_8);
    }

    private static <T> T copy(T value, java.lang.Class<T> type) { return GSON.fromJson(GSON.toJson(value), type); }

    /** 兼容旧调用：直接原子写（测试 / 迁移用） */
    static void atomicWrite(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
