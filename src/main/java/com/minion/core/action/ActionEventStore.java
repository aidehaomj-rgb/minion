package com.minion.core.action;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 宿主侧动作事件 JSONL 持久存储（append-only，UTF-8，一行一个 JSON）。
 * <p>并发与多实例：进程内按账本路径共享可重入锁，跨进程用旁路 {@code <file>.lock} 文件锁，
 * 等锁时间有上限（默认 {@link #DEFAULT_LOCK_TIMEOUT_MILLIS} ms），超上限抛 {@link IOException}。
 * 追加前若发现文件尾没有换行（上次半行残留），先补换行再写新行，避免污染新记录。
 * 读取容忍半行、坏 JSON、非法 UTF-8、缺 actionId 的行：跳过并计数，绝不整文件报废。</p>
 */
public class ActionEventStore {
    public static final String DEFAULT_FILE_NAME = "action-events.jsonl";
    public static final long DEFAULT_LOCK_TIMEOUT_MILLIS = 5000L;
    private static final long RETRY_SLEEP_MILLIS = 20L;
    private static final int MAX_LINE_BYTES = 4 * 1024 * 1024;

    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS =
            new ConcurrentHashMap<Path, ReentrantLock>();

    private final Path file;
    private final Path lockFile;
    private final ReentrantLock jvmLock;
    private final AtomicLong skippedCorruptTotal = new AtomicLong(0L);
    private volatile long lastReadSkippedCorrupt = 0L;
    private volatile long lockTimeoutMillis = DEFAULT_LOCK_TIMEOUT_MILLIS;

    /**
     * 构造存储：参数以 {@code .jsonl} 结尾（或已是存在的普通文件）时视为账本文件本身，
     * 否则视为存储目录并在其中使用默认文件名 {@value #DEFAULT_FILE_NAME}。
     */
    public ActionEventStore(Path directoryOrFile) {
        if (directoryOrFile == null) throw new IllegalArgumentException("存储路径不能为 null");
        Path p = directoryOrFile.toAbsolutePath().normalize();
        String name = p.getFileName() == null ? "" : p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        this.file = (name.endsWith(".jsonl") || Files.isRegularFile(p))
                ? p : p.resolve(DEFAULT_FILE_NAME);
        this.lockFile = this.file.resolveSibling(this.file.getFileName() + ".lock");
        ReentrantLock lock = JVM_LOCKS.get(lockFile);
        if (lock == null) {
            ReentrantLock fresh = new ReentrantLock();
            lock = JVM_LOCKS.putIfAbsent(lockFile, fresh);
            if (lock == null) lock = fresh;
        }
        this.jvmLock = lock;
    }

    /** 在指定目录下使用指定文件名创建存储。 */
    public ActionEventStore(Path directory, String fileName) {
        this((directory == null ? null : directory.resolve(fileName)));
    }

    public Path filePath() {
        return file;
    }

    public Path getFilePath() {
        return file;
    }

    public long getLockTimeoutMillis() {
        return lockTimeoutMillis;
    }

    /** 设置获取文件锁的最大等待毫秒数（小于 0 按 0 处理）。 */
    public void setLockTimeoutMillis(long lockTimeoutMillis) {
        this.lockTimeoutMillis = Math.max(0L, lockTimeoutMillis);
    }

    /** 自本实例创建以来累计跳过的损坏行数（含读时跳过的缺 actionId / 非 JSON / 非 UTF-8 行）。 */
    public long skippedCorruptLines() {
        return skippedCorruptTotal.get();
    }

    /** 最近一次 {@link #readAll()} 跳过的损坏行数。 */
    public long lastReadSkippedCorruptLines() {
        return lastReadSkippedCorrupt;
    }

    /** 追加一条事件并 fsync；写失败抛出明确 {@link IOException}。 */
    public void append(ActionEvent event) throws IOException {
        if (event == null) throw new IllegalArgumentException("event 不能为 null");
        byte[] line = (ActionEventJson.toJson(event) + "\n").getBytes(StandardCharsets.UTF_8);
        jvmLock.lock();
        try {
            Files.createDirectories(file.getParent());
            try (LockedFile lf = lockExclusive(lockTimeoutMillis)) {
                try (FileChannel ch = FileChannel.open(file,
                        StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    long size = ch.size();
                    ch.position(size);
                    if (size > 0L) {
                        ByteBuffer last = ByteBuffer.allocate(1);
                        ch.read(last, size - 1L);
                        byte b = last.array()[0];
                        if (b != (byte) '\n') {
                            ch.write(ByteBuffer.wrap(new byte[]{(byte) '\n'}));
                        }
                    }
                    ByteBuffer buf = ByteBuffer.wrap(line);
                    while (buf.hasRemaining()) {
                        ch.write(buf);
                    }
                    ch.force(true);
                }
            }
        } finally {
            jvmLock.unlock();
        }
    }

    /** 读取全部合法事件（按文件顺序）；坏行跳过并计数。 */
    public List<ActionEvent> readAll() throws IOException {
        jvmLock.lock();
        try {
            List<ActionEvent> out = new ArrayList<ActionEvent>();
            long skipped = 0L;
            if (!Files.exists(file)) {
                lastReadSkippedCorrupt = 0L;
                return out;
            }
            try (LockedFile lf = lockExclusive(lockTimeoutMillis);
                 InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
                ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(512);
                boolean overflow = false;
                long b;
                while ((b = readByte(in)) >= 0) {
                    if (b == '\n') {
                        if (!overflow) {
                            byte[] bytes = lineBuf.toByteArray();
                            if (!isBlank(bytes)) {
                                ActionEvent ev = parseLine(bytes);
                                if (ev != null) out.add(ev);
                                else skipped++;
                            }
                        } else {
                            skipped++;
                        }
                        lineBuf.reset();
                        overflow = false;
                    } else {
                        if (!overflow) {
                            lineBuf.write((int) b);
                            if (lineBuf.size() > MAX_LINE_BYTES) overflow = true;
                        }
                    }
                }
                if (!overflow && lineBuf.size() > 0 && !isBlank(lineBuf.toByteArray())) {
                    ActionEvent ev = parseLine(lineBuf.toByteArray());
                    if (ev != null) out.add(ev);
                    else skipped++;
                } else if (overflow) {
                    skipped++;
                }
            }
            lastReadSkippedCorrupt = skipped;
            skippedCorruptTotal.addAndGet(skipped);
            return out;
        } finally {
            jvmLock.unlock();
        }
    }

    /** 按 sessionId 过滤（精确匹配；sessionId 为 null 时返回空列表）。 */
    public List<ActionEvent> forSession(String sessionId) throws IOException {
        List<ActionEvent> out = new ArrayList<ActionEvent>();
        if (sessionId == null) return out;
        for (ActionEvent e : readAll()) {
            if (sessionId.equals(e.getSessionId())) out.add(e);
        }
        return out;
    }

    /**
     * 折叠每个 actionId 的最新状态，返回 {@code actionId -> ActionEvent}（保持首次出现顺序）。
     * 规则：先按 {@code timestampMillis} 大者胜；相同时间戳取文件中后追加的那条。
     * {@code sessionId} 为 null 时不限会话；{@code taskRevision} 小于 0 时不限修订号。
     */
    public Map<String, ActionEvent> latestByActionId(String sessionId, long taskRevision) throws IOException {
        Map<String, ActionEvent> latest = new LinkedHashMap<String, ActionEvent>();
        for (ActionEvent e : readAll()) {
            if (sessionId != null && !sessionId.equals(e.getSessionId())) continue;
            if (taskRevision >= 0L && e.getTaskRevision() != taskRevision) continue;
            ActionEvent prev = latest.get(e.getActionId());
            if (prev == null || e.getTimestampMillis() >= prev.getTimestampMillis()) {
                latest.put(e.getActionId(), e);
            }
        }
        return latest;
    }

    private static long readByte(InputStream in) throws IOException {
        return in.read();
    }

    private static boolean isBlank(byte[] bytes) {
        for (byte b : bytes) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') return false;
        }
        return true;
    }

    private static ActionEvent parseLine(byte[] raw) {
        String line = new String(raw, 0, raw.length, StandardCharsets.UTF_8);
        try {
            CharsetDecoderHolder.utf8Strict().decode(ByteBuffer.wrap(raw));
        } catch (CharacterCodingException e) {
            return null;
        }
        try {
            return ActionEventJson.fromJson(line);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private LockedFile lockExclusive(long timeoutMillis) throws IOException {
        Files.createDirectories(lockFile.getParent());
        final FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMillis);
        try {
            while (true) {
                FileLock lock = null;
                try {
                    lock = ch.tryLock();
                } catch (OverlappingFileLockException ignored) {
                    // 其它线程持有，重试到上限
                }
                if (lock != null) return new LockedFile(ch, lock);
                if (System.currentTimeMillis() >= deadline) {
                    throw new IOException("动作事件账本锁等待超时（" + timeoutMillis + " ms）: " + file);
                }
                try {
                    Thread.sleep(RETRY_SLEEP_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("动作事件账本锁等待被中断", e);
                }
            }
        } catch (IOException | RuntimeException e) {
            try { ch.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    private static final class CharsetDecoderHolder {
        static java.nio.charset.CharsetDecoder utf8Strict() {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
        }
    }

    private static final class LockedFile implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;

        LockedFile(FileChannel channel, FileLock lock) {
            this.channel = channel;
            this.lock = lock;
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            try {
                lock.release();
            } catch (IOException e) {
                failure = e;
            }
            try {
                channel.close();
            } catch (IOException e) {
                if (failure == null) failure = e;
            }
            if (failure != null) throw failure;
        }
    }
}
