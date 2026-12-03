package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.Message;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import com.minion.core.tools.PathLocks;

/**
 * 子 Agent 转录的增量层（2026-12-03，开发说明《多子 Agent 长任务可靠性修复》§6.1 / §6.2）。
 *
 * <p>以前每次保存都把整段历史全量重写成一份 JSON，并以 32MB 作为不可恢复的硬边界。现在：
 * <ul>
 *   <li>{@code <id>.jsonl}：事件日志，只追加。每个新消息一条事件（{@code type=message}），
 *       大于 {@link #INLINE_LIMIT} 字节的正文放 {@code <id>.blobs/<eventId>} 外置文件，事件只记引用与 SHA-256；</li>
 *   <li>{@code <id>.json}：快照，状态变化、压缩、结束、退出时写，此外每 {@code snapshotEvery} 条事件写一次；</li>
 *   <li>恢复：流式读快照（不整段载入）→ 重放 {@code seq > lastEventSeq} 的事件 → 校验；
 *       半行 / seq 缺口 / 未知主版本 / 哈希不符一律停止自动恢复、复制为 {@code .corrupt-{时间}} 并抛出，
 *       不静默截断。</li>
 * </ul>
 * 单写者：同一 attempt 只有子 Agent 线程写；跨进程由调用方保证不会同时写同一文件。
 */
final class ChildTranscript {

    static final int SCHEMA = 1;
    /** 单条事件正文超过这个大小就外置 */
    static final int INLINE_LIMIT = 64 * 1024;
    /** 超过这个大小不再自动恢复（流式读取本可更大，但这么大的转录几乎必然是失控输出） */
    static final long HARD_LIMIT = 512L * 1024 * 1024;
    /** 跨进程写租约；每个保存点续租。只有过期后才允许另一个进程接管。 */
    static volatile long ownerLeaseMillis = 30L * 60 * 1000;
    static volatile int lockWaitSeconds = 5;

    private static final Gson GSON = new Gson();

    private final Path snapshotFile;
    private final Path logFile;
    private final Path blobDir;
    private final Path lockFile;
    private final Path ownerFile;
    private final int snapshotEvery;
    private final String ownerToken = UUID.randomUUID().toString();

    /** 已写成事件（或快照）的消息数：messages 下标小于它的都已持久化 */
    int transcribed;
    /** 日志里最后一个事件的 seq */
    private long lastSeq;
    /** 上次快照以来追加的事件数 */
    private int eventsSinceSnapshot;

    ChildTranscript(Path snapshotFile, int snapshotEvery) {
        this.snapshotFile = snapshotFile;
        String name = snapshotFile.getFileName().toString().replaceFirst("\\.json$", "");
        this.logFile = snapshotFile.resolveSibling(name + ".jsonl");
        this.blobDir = snapshotFile.resolveSibling(name + ".blobs");
        this.lockFile = snapshotFile.resolveSibling(name + ".transcript.lock");
        this.ownerFile = snapshotFile.resolveSibling(name + ".transcript.owner.json");
        this.snapshotEvery = Math.max(1, snapshotEvery);
    }

    Path logFile() { return logFile; }

    /** 调用方每次想保存时调用：先把新消息追加成事件，再决定要不要写快照。
     *  @param status 当前状态；非 running 一律写快照
     *  @param fields 快照里除 messages / lastEventSeq 之外的字段（调用方按当前状态填好） */
    void save(String status, List<Message> messages, JsonObject fields) throws IOException {
        withTranscriptLock(new IoOp<Void>() {
            @Override public Void run() throws IOException {
                claimOwner(System.currentTimeMillis());
                boolean shrunk = messages.size() < transcribed;
                boolean full = !"running".equals(status) || eventsSinceSnapshot >= snapshotEvery
                        || !Files.exists(snapshotFile, LinkOption.NOFOLLOW_LINKS) || shrunk;
                appendEvents(messages);
                if (full) {
                    writeSnapshot(status, messages, fields);
                    transcribed = messages.size();
                }
                if (!"running".equals(status)) Files.deleteIfExists(ownerFile);
                return null;
            }
        });
    }

    private void appendEvents(List<Message> messages) throws IOException {
        if (transcribed >= messages.size()) return;
        Files.createDirectories(logFile.getParent());
        try (FileChannel ch = FileChannel.open(logFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            for (int i = transcribed; i < messages.size(); i++) {
                Message m = messages.get(i);
                JsonObject event = new JsonObject();
                String eventId = UUID.randomUUID().toString();
                event.addProperty("schemaVersion", SCHEMA);
                event.addProperty("eventId", eventId);
                event.addProperty("seq", ++lastSeq);
                event.addProperty("timestamp", System.currentTimeMillis());
                event.addProperty("type", "message");
                String json = GSON.toJson(m);
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > INLINE_LIMIT) {
                    Files.createDirectories(blobDir);
                    Path blob = blobDir.resolve(eventId);
                    Files.write(blob, bytes);
                    event.addProperty("payloadRef", blob.getFileName().toString());
                    event.addProperty("payloadSha256", FileEvidence.hash(bytes));
                } else {
                    event.add("payload", JsonParser.parseString(json));
                }
                byte[] line = (event.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                writeFully(ch, ByteBuffer.wrap(line));
                transcribed++;
                eventsSinceSnapshot++;
            }
            ch.force(true);
        }
    }

    private void writeSnapshot(String status, List<Message> messages, JsonObject fields) throws IOException {
        JsonObject record = fields == null ? new JsonObject() : fields.deepCopy();
        record.addProperty("schemaVersion", SCHEMA);
        record.addProperty("status", status);
        record.addProperty("lastEventSeq", lastSeq);
        com.google.gson.JsonArray stored = new com.google.gson.JsonArray();
        for (Message message : messages) {
            String json = GSON.toJson(message);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > INLINE_LIMIT) {
                Files.createDirectories(blobDir);
                String blobId = "snapshot-" + UUID.randomUUID().toString();
                Path blob = blobDir.resolve(blobId);
                Files.write(blob, bytes);
                JsonObject ref = new JsonObject();
                ref.addProperty("messageRef", blob.getFileName().toString());
                ref.addProperty("payloadSha256", FileEvidence.hash(bytes));
                stored.add(ref);
            } else {
                stored.add(GSON.toJsonTree(message));
            }
        }
        record.add("messages", stored);
        Files.createDirectories(snapshotFile.getParent());
        Path temp = snapshotFile.resolveSibling(snapshotFile.getFileName() + ".tmp");
        Files.write(temp, GSON.toJson(record).getBytes(StandardCharsets.UTF_8));
        Files.move(temp, snapshotFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        eventsSinceSnapshot = 0;
    }

    /** 一次恢复的结果：消息列表与快照里的其它字段 */
    static final class Restored {
        final List<Message> messages = new ArrayList<Message>();
        JsonObject fields;
    }

    /** 流式读快照 + 重放事件尾部。任何无法确认的情况都抛 IOException（调用方不自动恢复）。 */
    Restored restore() throws IOException {
        return withTranscriptLock(new IoOp<Restored>() {
            @Override public Restored run() throws IOException { return restoreLocked(); }
        });
    }

    private Restored restoreLocked() throws IOException {
        Restored out = new Restored();
        long snapshotSeq = 0;
        if (Files.isRegularFile(snapshotFile)) {
            if (Files.size(snapshotFile) > HARD_LIMIT) throw new IOException("子Agent记录过大（" + Files.size(snapshotFile) + " 字节），请先人工核对");
            if (Files.size(snapshotFile) > 32L * 1024 * 1024)
                DiagnosticLog.warn("subagent", "子Agent快照超过 32MB（" + Files.size(snapshotFile) + " 字节），按流式恢复");
            out.fields = new JsonObject();
            try (JsonReader reader = new JsonReader(new InputStreamReader(Files.newInputStream(snapshotFile), StandardCharsets.UTF_8))) {
                boolean schemaSeen = false, seqSeen = false, statusSeen = false;
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if ("messages".equals(name)) {
                        reader.beginArray();
                        while (reader.hasNext()) {
                            com.google.gson.JsonElement element = JsonParser.parseReader(reader);
                            Message message;
                            if (element.isJsonObject() && element.getAsJsonObject().has("messageRef")) {
                                JsonObject ref = element.getAsJsonObject();
                                Path blob = blobDir.resolve(ref.get("messageRef").getAsString());
                                if (!Files.isRegularFile(blob) || !PathsGuardLike.inside(blobDir, blob))
                                    throw quarantine(snapshotFile, "快照外置消息缺失: " + blob.getFileName());
                                byte[] bytes = Files.readAllBytes(blob);
                                if (!ref.has("payloadSha256") || !ref.get("payloadSha256").getAsString().equals(FileEvidence.hash(bytes)))
                                    throw quarantine(snapshotFile, "快照外置消息哈希不符: " + blob.getFileName());
                                message = GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), Message.class);
                            } else {
                                message = GSON.fromJson(element, Message.class);
                            }
                            if (message != null) out.messages.add(message);
                        }
                        reader.endArray();
                    } else if ("schemaVersion".equals(name)) {
                        schemaSeen = true;
                        int schema = reader.nextInt();
                        if (schema != SCHEMA) throw quarantine(snapshotFile, "快照主版本未知: " + schema);
                    } else if ("status".equals(name)) {
                        statusSeen = true;
                        String status = reader.nextString();
                        if (status == null || status.trim().isEmpty()) throw quarantine(snapshotFile, "快照状态为空");
                    } else if ("lastEventSeq".equals(name)) {
                        snapshotSeq = reader.nextLong();
                        seqSeen = true;
                        if (snapshotSeq < 0) throw quarantine(snapshotFile, "快照 lastEventSeq 非法: " + snapshotSeq);
                    } else {
                        out.fields.add(name, JsonParser.parseReader(reader));
                    }
                }
                reader.endObject();
                if (!schemaSeen && !seqSeen && !statusSeen) {
                    snapshotSeq = 0; // 旧版 <id>.json：允许只读恢复，后续保存会迁移为带 schema 的新快照
                } else if (!schemaSeen || !seqSeen || !statusSeen) {
                    throw quarantine(snapshotFile, "快照缺少 schemaVersion/status/lastEventSeq");
                }
            } catch (RuntimeException corrupt) {
                throw quarantine(snapshotFile, "快照损坏: " + corrupt.getMessage());
            }
        }
        if (Files.isRegularFile(logFile)) replay(out, snapshotSeq);
        transcribed = out.messages.size();
        return out;
    }

    private void replay(Restored out, long snapshotSeq) throws IOException {
        long expect = snapshotSeq + 1;
        lastSeq = snapshotSeq;
        java.util.Set<String> seen = new java.util.HashSet<String>();
        try (BufferedReader reader = Files.newBufferedReader(logFile, StandardCharsets.UTF_8)) {
            int lineNumber = 0;
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                lineNumber++;
                if (!line.trim().isEmpty()) {
                    JsonObject event;
                    try { event = JsonParser.parseString(line).getAsJsonObject(); }
                    catch (RuntimeException torn) {
                        throw quarantine(logFile, "事件日志有半行或损坏（第 " + lineNumber + " 行）");
                    }
                    if (!event.has("schemaVersion") || event.get("schemaVersion").getAsInt() != SCHEMA)
                        throw quarantine(logFile, "事件主版本未知: " + event.get("schemaVersion"));
                    long seq = event.has("seq") ? event.get("seq").getAsLong() : -1;
                    if (seq <= snapshotSeq) {
                        continue;    // 已折叠进快照
                    }
                    if (seq != expect) throw quarantine(logFile, "事件 seq 缺口: 期望 " + expect + " 实际 " + seq);
                    expect = seq + 1;
                    lastSeq = seq;
                    String eventId = event.has("eventId") ? event.get("eventId").getAsString() : null;
                    if (eventId == null || !seen.add(eventId)) throw quarantine(logFile, "事件 eventId 缺失或重复: " + eventId);
                    if ("message".equals(event.has("type") ? event.get("type").getAsString() : "")) {
                        String json;
                        if (event.has("payloadRef")) {
                            Path blob = blobDir.resolve(event.get("payloadRef").getAsString());
                            if (!Files.isRegularFile(blob) || !PathsGuardLike.inside(blobDir, blob)) throw quarantine(logFile, "外置正文缺失: " + blob.getFileName());
                            byte[] bytes = Files.readAllBytes(blob);
                            if (!event.has("payloadSha256") || !event.get("payloadSha256").getAsString().equals(FileEvidence.hash(bytes)))
                                throw quarantine(logFile, "外置正文哈希不符: " + blob.getFileName());
                            json = new String(bytes, StandardCharsets.UTF_8);
                        } else json = event.get("payload").toString();
                        Message m;
                        try { m = GSON.fromJson(json, Message.class); }
                        catch (RuntimeException bad) { throw quarantine(logFile, "事件正文无法解析: " + eventId); }
                        if (m != null && m.role != null) out.messages.add(m);
                    }
                }
            }
        }
    }

    private interface IoOp<T> { T run() throws IOException; }

    private <T> T withTranscriptLock(IoOp<T> operation) throws IOException {
        ReentrantLock jvmLock = PathLocks.forPath(lockFile);
        jvmLock.lock();
        try {
            Files.createDirectories(lockFile.getParent());
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = acquireLock(channel)) {
                return operation.run();
            }
        } finally {
            jvmLock.unlock();
        }
    }

    private static FileLock acquireLock(FileChannel channel) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(Math.max(0, lockWaitSeconds));
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (java.nio.channels.OverlappingFileLockException overlapping) {
                throw new IOException("子Agent转录锁在本进程内被重复获取");
            }
            if (System.nanoTime() >= deadline)
                throw new IOException("子Agent转录正被另一个 Minion 进程占用，" + lockWaitSeconds + " 秒内没有释放");
            try { Thread.sleep(50); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待子Agent转录锁时被中断");
            }
        }
    }

    private static final class OwnerLease {
        String token;
        String process;
        long updatedAt;
    }

    private void claimOwner(long now) throws IOException {
        OwnerLease current = null;
        if (Files.isRegularFile(ownerFile)) {
            try {
                current = GSON.fromJson(new String(Files.readAllBytes(ownerFile), StandardCharsets.UTF_8), OwnerLease.class);
            } catch (RuntimeException corrupt) {
                throw quarantine(ownerFile, "写租约损坏");
            }
        }
        if (current != null && current.token != null && !ownerToken.equals(current.token)
                && current.updatedAt > 0 && now - current.updatedAt < ownerLeaseMillis) {
            throw new IOException("子Agent转录仍由另一个进程写入（owner=" + safeOwner(current.process)
                    + "，最后心跳 " + (now - current.updatedAt) + "ms 前）");
        }
        OwnerLease lease = new OwnerLease();
        lease.token = ownerToken;
        lease.process = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        lease.updatedAt = now;
        com.minion.core.tools.AtomicFiles.writeText(ownerFile, GSON.toJson(lease), StandardCharsets.UTF_8);
    }

    private static String safeOwner(String value) {
        return value == null ? "unknown" : value.replaceAll("[\\r\\n]", " ");
    }

    private static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private static IOException quarantine(Path file, String why) throws IOException {
        Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
        Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
        DiagnosticLog.warn("subagent", "子Agent转录需人工核对（" + why + "），已备份到 " + backup + "；不自动恢复");
        return new IOException("子Agent转录" + why + "（已备份到 " + backup.getFileName() + "），请先人工核对");
    }

    /** 把当前日志挪到一边（恢复 / 重试后新日志从零开始）；返回归档路径，没有日志则 null */
    Path rotateLog(String reason) throws IOException {
        return withTranscriptLock(new IoOp<Path>() {
            @Override public Path run() throws IOException {
                claimOwner(System.currentTimeMillis());
                if (!Files.isRegularFile(logFile)) return null;
                Path moved = logFile.resolveSibling(logFile.getFileName() + "." + reason + "-" + UUID.randomUUID() + ".jsonl");
                Files.move(logFile, moved, StandardCopyOption.REPLACE_EXISTING);
                lastSeq = 0; eventsSinceSnapshot = 0;
                Files.deleteIfExists(ownerFile);
                return moved;
            }
        });
    }

    /** 外置正文目录（归档 / 清理用） */
    Path blobDir() { return blobDir; }

    /** 路径检查的小别名：不用引 com.minion.core.tools（避免 core.agent ↔ core.tools 的新增依赖方向变化） */
    private static final class PathsGuardLike {
        static boolean inside(Path dir, Path p) { return p.toAbsolutePath().normalize().startsWith(dir.toAbsolutePath().normalize()); }
    }
}
