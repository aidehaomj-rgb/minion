package com.minion.core.team;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.PathLocks;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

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
    /** 执行租约：默认 60 秒无心跳判定过期；执行线程每 10 秒续租 */
    static volatile long leaseTtlMillis = 60_000L;
    static volatile long leaseHeartbeatMillis = 10_000L;
    /** 账本跨进程文件锁等待上限 */
    static volatile int lockWaitSeconds = 5;

    private static final Gson GSON = new Gson();
    private static final ThreadLocal<Path> LOCKED_FILE = new ThreadLocal<Path>();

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
        public long lastHeartbeatAt;
        public long leaseExpiresAt;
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
        return withLedgerLock(agent, new LockedOp<List<ExecutionAttempt>>() {
            @Override public List<ExecutionAttempt> run() throws IOException { return readAttempts(agent); }
        });
    }

    /** 这条消息最近一次尝试；没有则 null */
    public synchronized ExecutionAttempt latestFor(String agent, String messageId) throws IOException {
        return withLedgerLock(agent, new LockedOp<ExecutionAttempt>() {
            @Override public ExecutionAttempt run() throws IOException {
                ExecutionAttempt latest = null;
                for (ExecutionAttempt a : readAttempts(agent)) if (a.messageId != null && a.messageId.equals(messageId)) latest = a;
                return latest;
            }
        });
    }

    /** 开始执行一条消息前取租约。
     *  @return 新建的 leased attempt；已有尝试且不允许新建时返回 null（调用方不得执行）
     *  @throws IOException 账本损坏 */
    public synchronized ExecutionAttempt begin(String agent, String messageId, String leaseOwner, boolean allowNewAttempt)
            throws IOException {
        return withLedgerLock(agent, new LockedOp<ExecutionAttempt>() {
            @Override public ExecutionAttempt run() throws IOException {
                long now = System.currentTimeMillis();
                List<ExecutionAttempt> all = readAttempts(agent);
                ExecutionAttempt latest = null;
                for (ExecutionAttempt a : all) if (a.messageId != null && a.messageId.equals(messageId)) latest = a;
                if (latest != null) {
                    if (LEASED.equals(latest.status) || RUNNING.equals(latest.status)) {
                        // 另一个进程仍持有未过期租约时不得抢；过期后才能进入“不自动重放”的恢复状态。
                        if (latest.leaseExpiresAt <= 0 || latest.leaseExpiresAt > now) return null;
                        markExpired(latest, "租约已过期，执行状态不明，不自动重放", now);
                        writeAttempts(agent, all);
                        return null;
                    }
                    boolean provedNoSideEffect = "none".equals(latest.sideEffectStatus);
                    if (!(allowNewAttempt && provedNoSideEffect)) return null;   // 终态：不重跑，等人工核对
                }
                ExecutionAttempt fresh = new ExecutionAttempt();
                fresh.attemptId = UUID.randomUUID().toString();
                fresh.messageId = messageId;
                fresh.workerId = agent;
                fresh.team = team;
                fresh.status = LEASED;
                fresh.leaseOwner = leaseOwner;
                fresh.leaseEpoch = all.size() + 1;
                fresh.startedAt = now;
                fresh.lastHeartbeatAt = now;
                fresh.leaseExpiresAt = now + leaseTtlMillis;
                all.add(fresh);
                writeAttempts(agent, all);
                return copy(fresh, ExecutionAttempt.class);
            }
        });
    }

    public synchronized void markRunning(String agent, String attemptId, String leaseOwner) throws IOException {
        withLedgerLock(agent, new LockedOp<Void>() {
            @Override public Void run() throws IOException {
                List<ExecutionAttempt> all = readAttempts(agent);
                for (ExecutionAttempt a : all) if (attemptId.equals(a.attemptId)) {
                    if (!ownerMatches(a, leaseOwner)) throw new IOException("执行租约不属于当前 owner: " + attemptId);
                    if (LEASED.equals(a.status)) a.status = RUNNING;
                    touchLease(a);
                    writeAttempts(agent, all);
                    return null;
                }
                throw new IOException("执行尝试不存在: " + attemptId);
            }
        });
    }

    /** 执行线程定期续租；owner 不匹配或状态已结束则返回 false。 */
    public synchronized boolean heartbeat(String agent, String attemptId, String leaseOwner) throws IOException {
        return withLedgerLock(agent, new LockedOp<Boolean>() {
            @Override public Boolean run() throws IOException {
                List<ExecutionAttempt> all = readAttempts(agent);
                for (ExecutionAttempt a : all) if (attemptId.equals(a.attemptId)) {
                    if (!(LEASED.equals(a.status) || RUNNING.equals(a.status)) || !ownerMatches(a, leaseOwner)) return false;
                    touchLease(a);
                    writeAttempts(agent, all);
                    return true;
                }
                return false;
            }
        });
    }

    /** 结束一次尝试：状态与副作用结论一起记（终态不可再变，除非是 interrupted → cancelled 的人工收口） */
    public synchronized void finish(String agent, String attemptId, String status, String sideEffectStatus, String error)
            throws IOException {
        withLedgerLock(agent, new LockedOp<Void>() {
            @Override public Void run() throws IOException {
                List<ExecutionAttempt> all = readAttempts(agent);
                for (ExecutionAttempt a : all) if (attemptId.equals(a.attemptId)) {
                    a.status = status;
                    if (sideEffectStatus != null) a.sideEffectStatus = sideEffectStatus;
                    a.lastError = error;
                    a.finishedAt = System.currentTimeMillis();
                    a.leaseExpiresAt = 0;
                    writeAttempts(agent, all);
                    return null;
                }
                throw new IOException("执行尝试不存在: " + attemptId);
            }
        });
    }

    /** 恢复只处理租约已过期的 leased/running；另一个进程仍心跳的 attempt 绝不能被误判。 */
    public synchronized int recoverInterrupted(String agent, String note) throws IOException {
        return withLedgerLock(agent, new LockedOp<Integer>() {
            @Override public Integer run() throws IOException {
                int changed = 0;
                long now = System.currentTimeMillis();
                List<ExecutionAttempt> all = readAttempts(agent);
                for (ExecutionAttempt a : all) {
                    if (!LEASED.equals(a.status) && !RUNNING.equals(a.status)) continue;
                    if (a.leaseExpiresAt > 0 && a.leaseExpiresAt > now) continue;
                    markExpired(a, note, now);
                    changed++;
                }
                if (changed > 0) writeAttempts(agent, all);
                return changed;
            }
        });
    }

    /** 人工收口：放弃一条 interrupted_needs_review（不重跑） */
    public synchronized void dismiss(String agent, String attemptId, String note) throws IOException {
        finish(agent, attemptId, CANCELLED, null, note);
    }

    // ==================== 结果链 ====================

    public synchronized List<OutboxRecord> outbox(String agent) throws IOException {
        return withLedgerLock(agent, new LockedOp<List<OutboxRecord>>() {
            @Override public List<OutboxRecord> run() throws IOException { return readOutbox(agent); }
        });
    }

    /** 执行结束：结果先落盘（pending），attempt 转 returned_pending。返回 outbox 记录。 */
    public synchronized OutboxRecord persistResult(String agent, String attemptId, String messageId, String to, String text)
            throws IOException {
        return withLedgerLock(agent, new LockedOp<OutboxRecord>() {
            @Override public OutboxRecord run() throws IOException {
                List<ExecutionAttempt> attempts = readAttempts(agent);
                ExecutionAttempt attempt = null;
                for (ExecutionAttempt candidate : attempts) if (attemptId.equals(candidate.attemptId)) attempt = candidate;
                if (attempt == null) throw new IOException("执行尝试不存在: " + attemptId);

                List<OutboxRecord> all = readOutbox(agent);
                OutboxRecord r = null;
                for (OutboxRecord candidate : all) if (attemptId.equals(candidate.attemptId)) { r = candidate; break; }
                if (r == null) {
                    r = new OutboxRecord();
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
                    writeOutbox(agent, all);
                }
                attempt.status = RETURNED_PENDING;
                attempt.resultRef = r.outboxId;
                attempt.finishedAt = System.currentTimeMillis();
                attempt.leaseExpiresAt = 0;
                writeAttempts(agent, attempts);
                return copy(r, OutboxRecord.class);
            }
        });
    }

    /** 实际发信的动作（由 TeamMailbox.send 提供，便于测试替换） */
    public interface Sender { void send(String deliveryId, String from, String to, String type, String text) throws IOException; }

    /** 一次补投的结构化结果；调用方只能 ack deliveredMessageIds。 */
    public static final class DeliveryResult {
        public final List<String> deliveredMessageIds = new ArrayList<String>();
        public final List<String> pendingMessageIds = new ArrayList<String>();
        public final List<String> deadLetterMessageIds = new ArrayList<String>();
        public boolean delivered(String messageId) { return deliveredMessageIds.contains(messageId); }
    }

    /**
     * 补投全部 pending。实际 send 在账本锁外执行，但使用稳定 outboxId 作为 messageId；
     * 两个进程同时补投同一结果也只会得到一条 inbox 消息。dead_letter 永远不进入 delivered 集。
     */
    public DeliveryResult deliverPending(String agent, Sender sender) throws IOException {
        List<OutboxRecord> pending = withLedgerLock(agent, new LockedOp<List<OutboxRecord>>() {
            @Override public List<OutboxRecord> run() throws IOException {
                List<OutboxRecord> out = new ArrayList<OutboxRecord>();
                for (OutboxRecord r : readOutbox(agent)) if (OUTBOX_PENDING.equals(r.status)) out.add(copy(r, OutboxRecord.class));
                return out;
            }
        });
        for (final OutboxRecord pendingRecord : pending) {
            final IOException[] failure = new IOException[1];
            try {
                sender.send(pendingRecord.outboxId, pendingRecord.from, pendingRecord.to, "text", pendingRecord.text);
            } catch (IOException unavailable) {
                failure[0] = unavailable;
            }
            withLedgerLock(agent, new LockedOp<Void>() {
                @Override public Void run() throws IOException {
                    List<OutboxRecord> all = readOutbox(agent);
                    boolean changed = false;
                    for (OutboxRecord r : all) if (pendingRecord.outboxId.equals(r.outboxId) && OUTBOX_PENDING.equals(r.status)) {
                        changed = true;
                        r.lastUpdatedAt = System.currentTimeMillis();
                        if (failure[0] == null) {
                            r.status = OUTBOX_DELIVERED;
                            r.deliveredAt = r.lastUpdatedAt;
                            r.deliveryError = null;
                        } else {
                            r.attempts++;
                            r.deliveryError = failure[0].getMessage();
                            if (r.attempts >= maxDeliveryAttempts) r.status = OUTBOX_DEAD_LETTER;
                        }
                    }
                    if (changed) writeOutbox(agent, all);
                    return null;
                }
            });
        }
        return withLedgerLock(agent, new LockedOp<DeliveryResult>() {
            @Override public DeliveryResult run() throws IOException {
                DeliveryResult result = new DeliveryResult();
                Set<String> delivered = new LinkedHashSet<String>(), pendingIds = new LinkedHashSet<String>(),
                        dead = new LinkedHashSet<String>();
                for (OutboxRecord r : readOutbox(agent)) {
                    if (OUTBOX_DELIVERED.equals(r.status)) delivered.add(r.messageId);
                    else if (OUTBOX_PENDING.equals(r.status)) pendingIds.add(r.messageId);
                    else if (OUTBOX_DEAD_LETTER.equals(r.status)) dead.add(r.messageId);
                }
                result.deliveredMessageIds.addAll(delivered);
                result.pendingMessageIds.addAll(pendingIds);
                result.deadLetterMessageIds.addAll(dead);
                return result;
            }
        });
    }

    /** 某条消息是否已经有 delivered 的结果，可安全推进消息游标。 */
    public synchronized boolean deliveredFor(String agent, String messageId) throws IOException {
        return withLedgerLock(agent, new LockedOp<Boolean>() {
            @Override public Boolean run() throws IOException {
                for (OutboxRecord r : readOutbox(agent))
                    if (messageId.equals(r.messageId) && OUTBOX_DELIVERED.equals(r.status)) return true;
                return false;
            }
        });
    }

    public synchronized boolean hasPendingFor(String agent, String messageId) throws IOException {
        return withLedgerLock(agent, new LockedOp<Boolean>() {
            @Override public Boolean run() throws IOException {
                for (OutboxRecord r : readOutbox(agent)) if (messageId.equals(r.messageId) && OUTBOX_PENDING.equals(r.status)) return true;
                return false;
            }
        });
    }

    /** 死信：可读、可导出、可人工重投 */
    public synchronized List<OutboxRecord> deadLetters(String agent) throws IOException {
        return withLedgerLock(agent, new LockedOp<List<OutboxRecord>>() {
            @Override public List<OutboxRecord> run() throws IOException {
                List<OutboxRecord> out = new ArrayList<OutboxRecord>();
                for (OutboxRecord r : readOutbox(agent)) if (OUTBOX_DEAD_LETTER.equals(r.status)) out.add(r);
                return out;
            }
        });
    }

    /** 人工重投一条死信：回到 pending、计数清零 */
    public synchronized boolean redeliver(String agent, String outboxId) throws IOException {
        return withLedgerLock(agent, new LockedOp<Boolean>() {
            @Override public Boolean run() throws IOException {
                List<OutboxRecord> all = readOutbox(agent);
                for (OutboxRecord r : all) if (outboxId.equals(r.outboxId)) {
                    r.status = OUTBOX_PENDING; r.attempts = 0; r.deliveryError = null; r.lastUpdatedAt = System.currentTimeMillis();
                    writeOutbox(agent, all);
                    return true;
                }
                return false;
            }
        });
    }

    /** 状态一览（TeamBoard / 诊断用）：需要人工核对的尝试与死信 */
    public synchronized String recoverySummary(String agent) throws IOException {
        return withLedgerLock(agent, new LockedOp<String>() {
            @Override public String run() throws IOException {
                StringBuilder out = new StringBuilder();
                for (ExecutionAttempt a : readAttempts(agent)) if (INTERRUPTED_NEEDS_REVIEW.equals(a.status))
                    out.append("interrupted_needs_review: message=").append(a.messageId).append(" attempt=").append(a.attemptId)
                       .append(" 副作用=").append(a.sideEffectStatus).append('\n');
                for (OutboxRecord r : readOutbox(agent)) if (OUTBOX_DEAD_LETTER.equals(r.status))
                    out.append("dead_letter: message=").append(r.messageId).append(" to=").append(r.to)
                       .append(" 错误=").append(r.deliveryError).append('\n');
                return out.toString();
            }
        });
    }

    // ==================== 持久化 ====================

    private Path attemptsFile(String agent) throws IOException { return file(attemptsDir, agent); }
    private Path outboxFile(String agent) throws IOException { return file(outboxDir, agent); }

    private List<ExecutionAttempt> readAttempts(String agent) throws IOException {
        return readList(attemptsFile(agent), new TypeToken<List<ExecutionAttempt>>() { }.getType());
    }
    private List<OutboxRecord> readOutbox(String agent) throws IOException {
        return readList(outboxFile(agent), new TypeToken<List<OutboxRecord>>() { }.getType());
    }
    private void writeAttempts(String agent, List<ExecutionAttempt> values) throws IOException { writeList(attemptsFile(agent), values); }
    private void writeOutbox(String agent, List<OutboxRecord> values) throws IOException { writeList(outboxFile(agent), values); }

    private static boolean ownerMatches(ExecutionAttempt a, String owner) {
        return owner != null && owner.equals(a.leaseOwner);
    }
    private static void touchLease(ExecutionAttempt a) {
        long now = System.currentTimeMillis();
        a.lastHeartbeatAt = now;
        a.leaseExpiresAt = now + leaseTtlMillis;
    }
    private static void markExpired(ExecutionAttempt a, String note, long now) {
        a.status = INTERRUPTED_NEEDS_REVIEW;
        if (!"none".equals(a.sideEffectStatus)) a.sideEffectStatus = "unknown";
        a.lastError = note;
        a.finishedAt = now;
        a.leaseExpiresAt = 0;
    }

    private interface LockedOp<T> { T run() throws IOException; }

    private <T> T withLedgerLock(String agent, LockedOp<T> operation) throws IOException {
        if (agent == null || !agent.matches("[A-Za-z0-9_.-]{1,64}"))
            throw new IOException("成员名非法: " + agent);
        Path lockFile = teamDir.resolve("ledger-" + agent + ".lock");
        Path held = LOCKED_FILE.get();
        if (held != null) {
            if (!held.equals(lockFile)) throw new IOException("团队账本禁止嵌套不同成员锁: " + held + " → " + lockFile);
            return operation.run();
        }
        ReentrantLock jvmLock = PathLocks.forPath(lockFile);
        jvmLock.lock();
        try {
            Files.createDirectories(lockFile.getParent());
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = acquire(channel, lockFile)) {
                LOCKED_FILE.set(lockFile);
                try { return operation.run(); }
                finally { LOCKED_FILE.remove(); }
            }
        } finally {
            jvmLock.unlock();
        }
    }

    private static FileLock acquire(FileChannel channel, Path lockFile) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(Math.max(0, lockWaitSeconds));
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (java.nio.channels.OverlappingFileLockException overlapping) {
                throw new IOException("团队账本锁在本进程内被重复获取: " + lockFile);
            }
            if (System.nanoTime() >= deadline)
                throw new IOException("团队账本正被另一个 Minion 进程占用，" + lockWaitSeconds + " 秒内没有释放: " + lockFile);
            try { Thread.sleep(50); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待团队账本锁时被中断: " + lockFile);
            }
        }
    }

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
