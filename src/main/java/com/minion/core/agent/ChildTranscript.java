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
 *       大于 {@link #INLINE_LIMIT} 字节的正文放 {@code <id>.blobs/<sha256>} 外置文件（按内容寻址，同一份正文只存一个），
 *       事件只记引用与 SHA-256；</li>
 *   <li>{@code <id>.json}：快照，状态变化、压缩、结束、退出时写；此外每 {@code snapshotEvery} 条事件写一次；
 *       已持久化的消息内容被原地改掉（条数不变）或日志刚被归档、事件序号重新计数时，也会立刻写一份新的；</li>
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
    /** 已持久化消息的跟踪项，下标与 messages 对应、长度恒等于 transcribed。
     *  游标只数条数不够：同条数的原地修改（替换工具结果、条数恰好不变的压缩）不比对内容就发现不了，
     *  崩溃恢复会回到旧内容（2026-12-04 审查） */
    private static final class Tracked {
        /** 对象图的身份签名：不序列化就能看出“可能变了” */
        long signature;
        /** 内容指纹（JSON 的 SHA-256）；null = 还没算过（刚恢复出来的消息） */
        byte[] fingerprint;
        Tracked(long signature, byte[] fingerprint) { this.signature = signature; this.fingerprint = fingerprint; }
    }
    private final List<Tracked> tracked = new ArrayList<Tracked>();
    /** 日志被归档、事件 seq 从 1 重新计数之后：下一次保存必须先写整份快照。
     *  否则磁盘上还是旧快照（旧内容 + 旧的 lastEventSeq），新事件 seq 比它小，恢复时会被整段跳过——
     *  重试一个子 Agent 时甚至恢复成上一轮运行的内容 */
    private boolean snapshotStale;
    private final java.security.MessageDigest sha256 = newSha256();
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
                boolean rewritten = persistedPrefixChanged(messages);
                boolean full = !"running".equals(status) || eventsSinceSnapshot >= snapshotEvery
                        || !Files.exists(snapshotFile, LinkOption.NOFOLLOW_LINKS) || shrunk || rewritten || snapshotStale;
                appendEvents(messages);
                if (full) {
                    writeSnapshot(status, messages, fields);
                    transcribed = messages.size();
                    snapshotStale = false;
                }
                if (!"running".equals(status)) Files.deleteIfExists(ownerFile);
                return null;
            }
        });
    }

    /** 已持久化的那一段里，有没有哪条消息的内容真的变了（条数不变的原地修改 / 同条数的压缩）。
     *  先比身份签名（不序列化，每次保存都做）；签名变了才序列化算指纹确认——只是对象换了、内容没变的不算 */
    private boolean persistedPrefixChanged(List<Message> messages) {
        int limit = Math.min(transcribed, Math.min(messages.size(), tracked.size()));
        boolean changed = false;
        for (int i = 0; i < limit; i++) {
            Message message = messages.get(i);
            Tracked known = tracked.get(i);
            long signature = identitySignature(message, SIGNATURE_DEPTH, 17L);
            if (signature == known.signature) continue;
            byte[] fingerprint = sha256(GSON.toJson(message).getBytes(StandardCharsets.UTF_8));
            if (known.fingerprint != null && !java.util.Arrays.equals(fingerprint, known.fingerprint)) changed = true;
            known.signature = signature;
            known.fingerprint = fingerprint;
        }
        return changed;
    }

    private static final int SIGNATURE_DEPTH = 4;
    private static final java.util.concurrent.ConcurrentMap<Class<?>, java.lang.reflect.Field[]> BEAN_FIELDS =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, java.lang.reflect.Field[]>();

    /** 对象图的身份签名：任一字段换了对象、集合增删、基本类型改值，签名都会变；内容没变则不变。
     *  按反射遍历全部实例字段，Message 以后加字段也自动覆盖。String / 包装类型 / 枚举不可变，身份就够 */
    static long identitySignature(Object bean, int depth, long seed) {
        long h = seed * 1000003L;
        if (bean == null) return h;
        if (bean instanceof String || bean instanceof Number || bean instanceof Boolean || bean instanceof Character || bean instanceof Enum)
            return h + System.identityHashCode(bean);
        if (bean instanceof List) {
            List<?> list = (List<?>) bean;
            h = h + 7919 + list.size();
            if (depth > 0) for (Object item : list) h = identitySignature(item, depth - 1, h);
            return h;
        }
        if (bean.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(bean);
            h = h + 104729 + length;
            if (depth > 0) for (int i = 0; i < length; i++) h = identitySignature(java.lang.reflect.Array.get(bean, i), depth - 1, h);
            return h;
        }
        if (depth <= 0) return h + System.identityHashCode(bean);
        for (java.lang.reflect.Field field : beanFields(bean.getClass())) {
            try {
                // 基本类型按“值”算：Long.valueOf 每次装箱可能是新对象，按身份算会让时间戳这类字段每次都“变了”
                Class<?> type = field.getType();
                if (type == boolean.class) h = h * 31L + (field.getBoolean(bean) ? 1231 : 1237);
                else if (type == long.class) h = h * 31L + field.getLong(bean);
                else if (type == int.class) h = h * 31L + field.getInt(bean);
                else if (type == double.class) h = h * 31L + Double.doubleToLongBits(field.getDouble(bean));
                else if (type == float.class) h = h * 31L + Float.floatToIntBits(field.getFloat(bean));
                else if (type == char.class) h = h * 31L + field.getChar(bean);
                else if (type.isPrimitive()) h = h * 31L + ((Object) field.get(bean)).hashCode();
                else h = identitySignature(field.get(bean), depth - 1, h);
            } catch (IllegalAccessException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return h;
    }

    private static java.lang.reflect.Field[] beanFields(Class<?> type) {
        java.lang.reflect.Field[] fields = BEAN_FIELDS.get(type);
        if (fields == null) {
            List<java.lang.reflect.Field> instance = new ArrayList<java.lang.reflect.Field>();
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                instance.add(field);
            }
            fields = instance.toArray(new java.lang.reflect.Field[instance.size()]);
            BEAN_FIELDS.putIfAbsent(type, fields);
            fields = BEAN_FIELDS.get(type);
        }
        return fields;
    }

    private static java.security.MessageDigest newSha256() {
        try { return java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** 与 {@link FileEvidence#hash} 同样的十六进制形式（这里不复用它：它每个字节都 String.format，逐条消息算太慢） */
    private static String hex(byte[] digest) {
        char[] out = new char[digest.length * 2];
        final String digits = "0123456789abcdef";
        for (int i = 0; i < digest.length; i++) {
            out[i * 2] = digits.charAt((digest[i] & 0xf0) >>> 4);
            out[i * 2 + 1] = digits.charAt(digest[i] & 0xf);
        }
        return new String(out);
    }

    private byte[] sha256(byte[] bytes) {
        java.security.MessageDigest digest = sha256;
        digest.reset();
        return digest.digest(bytes);
    }

    private void appendEvents(List<Message> messages) throws IOException {
        if (transcribed >= messages.size()) return;
        Files.createDirectories(logFile.getParent());
        try (FileChannel ch = FileChannel.open(logFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            for (int i = transcribed; i < messages.size(); i++) {
                Message m = messages.get(i);
                byte[] bytes = GSON.toJson(m).getBytes(StandardCharsets.UTF_8);
                byte[] hash = sha256(bytes);
                JsonObject event = new JsonObject();
                String eventId = UUID.randomUUID().toString();
                event.addProperty("schemaVersion", SCHEMA);
                event.addProperty("eventId", eventId);
                event.addProperty("seq", ++lastSeq);
                event.addProperty("timestamp", System.currentTimeMillis());
                event.addProperty("type", "message");
                if (bytes.length > INLINE_LIMIT) {
                    Path blob = writeBlob(bytes, hash);
                    event.addProperty("payloadRef", blob.getFileName().toString());
                    event.addProperty("payloadSha256", hex(hash));
                } else {
                    event.add("payload", JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)));
                }
                byte[] line = (event.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                writeFully(ch, ByteBuffer.wrap(line));
                transcribed++;
                eventsSinceSnapshot++;
                tracked.add(new Tracked(identitySignature(m, SIGNATURE_DEPTH, 17L), hash));
            }
            ch.force(true);
        }
    }

    /** 外置正文按内容寻址：同一份正文只存一个文件，事件与快照引用同一个，反复写快照不再成倍占盘。
     *  先写临时文件再原子改名：写到一半崩溃不会留下一个“存在但内容不全”的正文（那会让下次恢复因哈希不符而中止）。 */
    private Path writeBlob(byte[] bytes, byte[] hash) throws IOException {
        Files.createDirectories(blobDir);
        String id = hex(hash);
        Path blob = blobDir.resolve(id);
        if (Files.isRegularFile(blob)) return blob;
        Path temp = blobDir.resolve(id + ".tmp-" + ownerToken);
        Files.write(temp, bytes);
        try {
            Files.move(temp, blob, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.FileAlreadyExistsException alreadyThere) {
            Files.deleteIfExists(temp);
        }
        return blob;
    }

    private void writeSnapshot(String status, List<Message> messages, JsonObject fields) throws IOException {
        JsonObject record = fields == null ? new JsonObject() : fields.deepCopy();
        record.addProperty("schemaVersion", SCHEMA);
        record.addProperty("status", status);
        record.addProperty("lastEventSeq", lastSeq);
        com.google.gson.JsonArray stored = new com.google.gson.JsonArray();
        List<Tracked> persisted = new ArrayList<Tracked>(messages.size());
        for (Message message : messages) {
            byte[] bytes = GSON.toJson(message).getBytes(StandardCharsets.UTF_8);
            byte[] hash = sha256(bytes);
            if (bytes.length > INLINE_LIMIT) {
                Path blob = writeBlob(bytes, hash);
                JsonObject ref = new JsonObject();
                ref.addProperty("messageRef", blob.getFileName().toString());
                ref.addProperty("payloadSha256", hex(hash));
                stored.add(ref);
            } else {
                stored.add(JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)));
            }
            persisted.add(new Tracked(identitySignature(message, SIGNATURE_DEPTH, 17L), hash));
        }
        record.add("messages", stored);
        Files.createDirectories(snapshotFile.getParent());
        Path temp = snapshotFile.resolveSibling(snapshotFile.getFileName() + ".tmp");
        Files.write(temp, GSON.toJson(record).getBytes(StandardCharsets.UTF_8));
        Files.move(temp, snapshotFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        eventsSinceSnapshot = 0;
        // 快照写成功之后，已持久化的就是这 messages.size() 条（条数变少的压缩也在这里对齐）
        tracked.clear();
        tracked.addAll(persisted);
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
        // 恢复出来的就是已持久化的内容：只登记身份签名（指纹等真正需要确认时再算）
        tracked.clear();
        for (Message message : out.messages) tracked.add(new Tracked(identitySignature(message, SIGNATURE_DEPTH, 17L), null));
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
                // 新日志从 seq 1 记起，磁盘上的旧快照却还带着旧的 lastEventSeq 与旧内容：下一次保存必须先换掉它
                snapshotStale = true;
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
