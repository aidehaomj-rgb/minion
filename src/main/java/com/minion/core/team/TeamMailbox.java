package com.minion.core.team;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import com.minion.core.tools.PathLocks;

/**
 * 团队文件邮箱（开发说明 v2.4 §8.3）：{teamsRoot}/{team}/inboxes/{agent}.json + lockfile。
 *
 * <p>消息类型：text、shutdown_request、plan_approval_request、plan_approval_response。
 * 每条消息唯一 messageId；<b>接收方持久化已读游标</b>（read-cursors/{agent}.json）防重启重复消费。
 * 写入在锁内「读取→追加→原子替换」；跨进程用 {@code .lock} 文件锁（java.nio FileLock）。
 * 广播（to="*"）逐 inbox 各写一份（每成员独立去重）。损坏的 inbox / 游标不再按空重建：复制为 .corrupt-{时间} 后抛 IOException，
 * 停在 recovery_required（2026-12-03）。执行链与结果链见 {@link TeamDeliveryLedger}：ack 只在结果落盘并投递之后。
 */
public final class TeamMailbox {

    public static final String BROADCAST = "*";

    private static final Gson GSON = new Gson();

    public static final class Message {
        public String messageId;
        public String from;
        public String to;
        public String type = "text";     // text / shutdown_request / plan_approval_request / plan_approval_response
        public String text;
        public long time;
    }

    private final Path teamsRoot;
    private final String team;
    private final Path teamDir;
    private final Path inboxes;
    private final Path cursors;

    public TeamMailbox(Path teamsRoot, String team) {
        if (team == null || !team.matches("[A-Za-z0-9_.-]{1,64}")) throw new IllegalArgumentException("Invalid team name");
        this.teamsRoot = teamsRoot;
        this.team = team;
        this.teamDir = teamsRoot.resolve(team);
        this.inboxes = teamDir.resolve("inboxes");
        this.cursors = teamDir.resolve("read-cursors");
    }

    public String team() { return team; }

    /** 创建团队目录与成员 inbox（幂等；members 至少含 lead） */
    public synchronized void create(List<String> members) throws IOException {
        if (members == null || members.isEmpty()) throw new IllegalArgumentException("team needs at least one member");
        for (String m : members) requireAgent(m);
        Files.createDirectories(inboxes);
        Files.createDirectories(cursors);
        for (String m : members) {
            Path box = inboxes.resolve(m + ".json");
            if (!Files.exists(box)) writeLocked(box, new ArrayList<Message>());
        }
    }

    /** 成员列表（inbox 文件名） */
    public synchronized List<String> members() throws IOException {
        List<String> out = new ArrayList<String>();
        if (!Files.isDirectory(inboxes)) return out;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(inboxes, "*.json")) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (n.endsWith(".json")) out.add(n.substring(0, n.length() - 5));
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    /** 发送：to=* 广播到全部成员（不含发送者自己）；否则写入单个 inbox。返回送达 inbox 数 */
    public synchronized int send(String from, String to, String type, String text) throws IOException {
        return send(from, to, type, text, null);
    }

    /**
     * 发送并允许指定 messageId。outbox 重投使用稳定的 outboxId 作为 messageId：
     * 若“已送达、状态尚未落盘”时崩溃，重启后再次发送同一 id 会被 inbox 去重，不会产生第二条可见消息。
     */
    public synchronized int send(String from, String to, String type, String text, String messageId) throws IOException {
        requireAgent(from);
        List<String> targets = new ArrayList<String>();
        if (BROADCAST.equals(to)) {
            for (String m : members()) if (!m.equals(from)) targets.add(m);
        } else {
            requireAgent(to);
            Path box = inboxes.resolve(to + ".json");
            if (!Files.exists(box)) throw new IOException("目标成员不存在: " + to);
            targets.add(to);
        }
        for (String target : targets) {
            Message m = new Message();
            m.messageId = messageId == null || messageId.trim().isEmpty()
                    ? UUID.randomUUID().toString()
                    : messageId.trim();
            m.from = from;
            m.to = target;
            m.type = type == null || type.trim().isEmpty() ? "text" : type;
            m.text = text;
            m.time = System.currentTimeMillis();
            deliver(m);
        }
        return targets.size();
    }

    /**
     * 读取：返回目标 inbox 中<b>已读游标之后</b>的消息（游标=已全部消费的最后 messageId），
     * 消费成功后由调用方调 {@link #ack}。崩溃在 ack 前重读会再次返回同批（at-least-once）。
     */
    public synchronized List<Message> receive(String agent) throws IOException {
        requireAgent(agent);
        List<Message> box = read(inboxes.resolve(agent + ".json"));
        String cursor = readCursor(agent);
        if (cursor == null) return box;
        int idx = -1;
        for (int i = box.size() - 1; i >= 0; i--)
            if (cursor.equals(box.get(i).messageId)) { idx = i; break; }
        return new ArrayList<Message>(box.subList(idx + 1, box.size()));
    }

    /** Read-only snapshot for the Team board; does not advance the durable cursor. */
    public synchronized List<Message> inboxSnapshot(String agent) throws IOException {
        requireAgent(agent);
        return new ArrayList<Message>(read(inboxes.resolve(agent + ".json")));
    }

    /** 确认消费到最后一条（游标原子持久化；重启不重复消费）。
     *  游标只向前推进：传入的 messageId 不在 inbox 里或已在前一次游标之前（补投旧 outbox 时会发生）则不动，避免倒退重投。 */
    public synchronized void ack(String agent, String lastMessageId) throws IOException {
        requireAgent(agent);
        int target = indexOf(inboxes.resolve(agent + ".json"), lastMessageId);
        if (target < 0) return;
        String cursor = readCursor(agent);
        int current = cursor == null ? -1 : indexOf(inboxes.resolve(agent + ".json"), cursor);
        if (current >= target) return;
        Files.createDirectories(cursors);
        Path cur = cursors.resolve(agent + ".json");
        Path tmp = cursors.resolve(agent + ".json.tmp");
        ReentrantLock cursorLock=PathLocks.forPath(cur);
        cursorLock.lock();
        try {
            Files.write(tmp, ("{\"lastMessageId\":\"" + lastMessageId + "\"}").getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, cur, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {
            cursorLock.unlock();
        }
    }

    private int indexOf(Path box, String messageId) throws IOException {
        List<Message> messages = read(box);
        for (int i = 0; i < messages.size(); i++) if (messageId.equals(messages.get(i).messageId)) return i;
        return -1;
    }

    /** 删除团队：停成员、清目录由调用方确认；本方法删除 inbox/cursor 数据（不可逆） */
    public synchronized void deleteTeam() throws IOException {
        deleteRecursively(teamDir);
    }

    // ==================== 内部 ====================

    private void deliver(Message m) throws IOException {
        Path box = inboxes.resolve(m.to + ".json");
        ReentrantLock jvmLock=PathLocks.forPath(box);
        jvmLock.lock();
        try {
            List<Message> current = read(box);
            boolean duplicate = false;
            for (Message existing : current)
                if (existing != null && m.messageId.equals(existing.messageId)) {
                    duplicate = true;
                    break;
                }
            if (duplicate) return;
            current.add(m);
            writeLocked(box, current);
        } finally {
            jvmLock.unlock();
        }
    }

    /** 锁内原子替换写：{file}.lock 文件锁 + tmp+rename */
    private void writeLocked(Path file, List<Message> messages) throws IOException {
        Files.createDirectories(file.getParent());
        ReentrantLock jvmLock=PathLocks.forPath(file);
        jvmLock.lock();
        try {
            Path lockFile = file.resolveSibling(file.getFileName().toString() + ".lock");
            // 等文件锁要有上限：这里持有的是进程级的条带锁，无限期地等一个被别的进程（或崩溃残留的实例）
            // 占着的 .lock 文件，会让落到同一条带的无关文件写入一起卡住（2026-12-01 审查）
            try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = acquire(ch, lockFile)) {
                Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
                Files.write(tmp, GSON.toJson(messages).getBytes(StandardCharsets.UTF_8));
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
        } finally {
            jvmLock.unlock();
        }
    }

    /** 等文件锁的秒数（测试用；默认 5 秒） */
    static volatile int lockWaitSeconds = 5;

    /** 带超时地取文件锁（FileChannel 没有带超时的 tryLock，按 50ms 轮询）；另一个进程一直占着就抛 IOException，
     *  调用方（SendMessage）把它如实报给模型 */
    private static FileLock acquire(FileChannel channel, Path lockFile) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS
                .toNanos(Math.max(0, lockWaitSeconds));
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (java.nio.channels.OverlappingFileLockException overlapping) {
                throw new IOException("团队邮箱锁在本进程内被重复获取: " + lockFile);
            }
            if (System.nanoTime() >= deadline)
                throw new IOException("团队邮箱正被另一个 Minion 进程占用，" + lockWaitSeconds
                        + " 秒内没有释放: " + lockFile);
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待团队邮箱锁时被中断: " + lockFile);
            }
        }
    }

    private List<Message> read(Path file) throws IOException {
        ReentrantLock jvmLock=PathLocks.forPath(file);
        jvmLock.lock();
        try {
            return readUnlocked(file);
        } finally {
            jvmLock.unlock();
        }
    }

    private List<Message> readUnlocked(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return new ArrayList<Message>();
        try {
            List<Message> parsed = GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8),
                    new TypeToken<List<Message>>() { }.getType());
            if (parsed == null) return new ArrayList<Message>();
            // 去重（messageId 唯一）：重复投递不留副本
            java.util.LinkedHashMap<String, Message> unique = new java.util.LinkedHashMap<String, Message>();
            for (Message m : parsed) if (m != null && m.messageId != null) unique.put(m.messageId, m);
            return new ArrayList<Message>(unique.values());
        } catch (RuntimeException corrupt) {
            // 2026-12-03：损坏不再按空重建——那会把 inbox 里的消息和恢复证据静默清掉。隔离备份 + 停在 recovery_required
            throw quarantine(file, corrupt);
        }
    }

    /** 把损坏的文件复制为 .corrupt-{时间} 后抛 IOException（调用方不得把它当空数据继续） */
    private static IOException quarantine(Path file, RuntimeException corrupt) throws IOException {
        Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
        Files.createDirectories(file.getParent());
        Files.copy(file, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        com.minion.core.diagnostics.DiagnosticLog.warn("team", "团队邮箱文件损坏，已隔离到 " + backup + "；停在 recovery_required，不按空重建: " + corrupt);
        return new IOException("团队邮箱文件损坏（已备份到 " + backup.getFileName() + "），需人工核对后再继续: " + file.getFileName());
    }

    private String readCursor(String agent) throws IOException {
        Path cur = cursors.resolve(agent + ".json");
        ReentrantLock jvmLock=PathLocks.forPath(cur);
        jvmLock.lock();
        try {
            return readCursorUnlocked(cur);
        } finally {
            jvmLock.unlock();
        }
    }

    private String readCursorUnlocked(Path cur) throws IOException {
        if (!Files.isRegularFile(cur)) return null;
        try {
            Map<String, Object> raw = GSON.fromJson(new String(Files.readAllBytes(cur), StandardCharsets.UTF_8),
                    new TypeToken<Map<String, Object>>() { }.getType());
            Object v = raw == null ? null : raw.get("lastMessageId");
            return v instanceof String ? (String) v : null;
        } catch (RuntimeException corrupt) {
            // 游标损坏若按“没有游标”处理会把整箱消息重投一遍（= 重复执行）：同样隔离 + 停下
            throw quarantine(cur, corrupt);
        }
    }

    /** 执行链 / 结果链账本（与邮箱同一团队目录；2026-12-03） */
    public TeamDeliveryLedger ledger() { return new TeamDeliveryLedger(teamsRoot, team); }

    private static void requireAgent(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_.-]{1,64}"))
            throw new IllegalArgumentException("Invalid agent name: " + name);
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) return;
        if (Files.isDirectory(p)) {
            try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                for (Path c : ds) deleteRecursively(c);
            }
        }
        Files.deleteIfExists(p);
    }
}
