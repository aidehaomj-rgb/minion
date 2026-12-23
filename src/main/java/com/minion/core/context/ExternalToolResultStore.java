package com.minion.core.context;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * P1-B 大工具结果外置存储：按 sessionId 隔离目录与句柄命名空间，句柄分段读回原文。
 * 跨会话/跨工作区句柄读取一律拒绝（0 字节泄露，也不泄露对方 totalChars/哈希）。
 * 磁盘有界：单文件字节上限、每会话文件数上限（超上限淘汰最旧）、保留期清理；不跟随符号链接/junction。
 */
public final class ExternalToolResultStore {
    private static final Pattern SAFE_HANDLE = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    /** 与 ToolOutputStore 的 .minion/tool-results 物理分家，避免其递归按 .txt 清理误删外置正文。 */
    static final String ROOT_DIR_NAME = "tool-results-ext";
    /** stableHandle 产出 32 位小写 hex（SAFE_HANDLE 子集）；临时文件为 writeAtomic 的 <handle>.meta.json.<uuid>.tmp。 */
    private static final String HANDLE_NAME_RE = "[0-9a-f]{32}";
    private static final Pattern OWNED_META_NAME = Pattern.compile(HANDLE_NAME_RE + "\\.meta\\.json");
    private static final Pattern OWNED_FILE_NAME = Pattern.compile("(?:" + HANDLE_NAME_RE + "\\.txt|"
            + HANDLE_NAME_RE + "\\.meta\\.json|" + HANDLE_NAME_RE
            + "\\.meta\\.json\\.[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.tmp)");
    private static final Gson GSON = new Gson();
    public static final String ERR_CROSS_SESSION = "CROSS_SESSION_DENIED";
    public static final String ERR_HANDLE_INVALID = "INVALID_HANDLE";
    public static final String ERR_HANDLE_UNAVAILABLE = "HANDLE_NOT_FOUND_OR_DENIED";
    public static final String ERR_INTEGRITY = "EXTERNAL_INTEGRITY_MISMATCH";
    public static final String ERR_STORAGE = "EXTERNAL_STORAGE_ERROR";

    public static final long DEFAULT_MAX_FILE_BYTES = 16777216L;
    public static final int DEFAULT_MAX_FILES = 500;
    public static final long DEFAULT_RETENTION_MS = java.util.concurrent.TimeUnit.DAYS.toMillis(3);

    private final Path workspaceRoot;
    private final String sessionId;
    private final long maxFileBytes;
    private final int maxFiles;
    private final long retentionMs;

    public ExternalToolResultStore(Path workspaceRoot, String sessionId) {
        this(workspaceRoot, sessionId, DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_FILES, DEFAULT_RETENTION_MS);
    }

    public ExternalToolResultStore(Path workspaceRoot, String sessionId, long maxFileBytes, int maxFiles, long retentionMs) {
        if (workspaceRoot == null) throw new IllegalArgumentException("workspaceRoot");
        if (sessionId == null || sessionId.trim().isEmpty()) throw new IllegalArgumentException("sessionId");
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.sessionId = sessionId;
        this.maxFileBytes = Math.max(65536L, maxFileBytes);
        this.maxFiles = Math.max(16, maxFiles);
        this.retentionMs = Math.max(0L, retentionMs);
    }

    public static ExternalToolResultStore fromConfig(Path workspaceRoot, String sessionId,
                                                    com.minion.core.config.SessionContextConfig cfg) {
        if (cfg == null) return new ExternalToolResultStore(workspaceRoot, sessionId);
        return new ExternalToolResultStore(workspaceRoot, sessionId, cfg.toolExternalMaxFileBytes,
                cfg.toolExternalMaxFilesPerSession,
                java.util.concurrent.TimeUnit.DAYS.toMillis(Math.max(0L, cfg.toolExternalRetentionDays)));
    }

    public String sessionId() { return sessionId; }
    public Path workspaceRoot() { return workspaceRoot; }

    public Path sessionDir() {
        return workspaceRoot.resolve(".minion").resolve(ROOT_DIR_NAME).resolve(safeName(sessionId));
    }

    public ExternalResult externalize(String fullText, String toolName) {
        return externalize(sessionId, fullText, toolName);
    }

    /** 外置：句柄按（会话、落盘内容哈希、落盘长度）确定，同一段原文重复外置复用已有文件、不重复写盘。 */
    public ExternalResult externalize(String requestedSessionId, String fullText, String toolName) {
        if (requestedSessionId == null || !sessionId.equals(requestedSessionId))
            return ExternalResult.fail(ERR_CROSS_SESSION, "拒绝向其他会话的外置空间写入结果");
        if (fullText == null) fullText = "";
        synchronized (this) {
            try {
                Path dir = sessionDir();
                Files.createDirectories(dir);
                byte[] originalBytes = fullText.getBytes(StandardCharsets.UTF_8);
                byte[] storedBytes = originalBytes;
                boolean truncatedOnStore = false;
                if (originalBytes.length > maxFileBytes) {
                    int cut = completeUtf8Boundary(originalBytes, (int) maxFileBytes);
                    storedBytes = new byte[cut];
                    System.arraycopy(originalBytes, 0, storedBytes, 0, cut);
                    truncatedOnStore = true;
                }
                String storedText = new String(storedBytes, StandardCharsets.UTF_8);
                String sha = sha256(storedBytes);
                String handle = stableHandle(sha, storedBytes.length);
                Path txt = dir.resolve(handle + ".txt");
                Path meta = dir.resolve(handle + ".meta.json");

                ExternalResult r = new ExternalResult();
                r.ok = true; r.handle = handle; r.path = txt.toString();
                r.totalChars = storedText.length(); r.originalChars = fullText.length();
                r.sha256 = sha; r.storedTruncated = truncatedOnStore;

                boolean reusable = false;
                boolean txtExists = Files.exists(txt, LinkOption.NOFOLLOW_LINKS);
                boolean metaExists = Files.exists(meta, LinkOption.NOFOLLOW_LINKS);
                if (txtExists || metaExists) {
                    if ((txtExists && unsafeOrNotFile(txt)) || (metaExists && unsafeOrNotFile(meta)))
                        return ExternalResult.fail(ERR_STORAGE, "外置结果落盘失败: 句柄目标为符号链接/重解析点或非普通文件");
                    Path realDir = dir.toRealPath();
                    if ((txtExists && !txt.toRealPath().startsWith(realDir))
                            || (metaExists && !meta.toRealPath().startsWith(realDir)))
                        return ExternalResult.fail(ERR_STORAGE, "外置结果落盘失败: 句柄路径越界");
                    JsonObject existing = metaExists ? readMeta(meta) : null;
                    reusable = txtExists && metaExists && existing != null && sha.equals(str(existing, "sha256"))
                            && sessionId.equals(str(existing, "sessionId"));
                    if (!reusable) {   // 同会话目录内安全普通文件的半写残片或元数据对不上：清掉残片重写
                        if (txtExists) Files.deleteIfExists(txt);
                        if (metaExists) Files.deleteIfExists(meta);
                    }
                }
                if (reusable) {
                    // 仍被引用的句柄刷新修改时间：淘汰与保留期清理都先动最久没用过的
                    try {
                        java.nio.file.attribute.FileTime now = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis());
                        Files.setLastModifiedTime(txt, now);
                        Files.setLastModifiedTime(meta, now);
                    } catch (IOException touchedTooLate) { /* 只影响淘汰顺序，不影响这次外置 */ }
                    evictOverflow(dir);
                    return r;
                }
                Files.write(txt, storedBytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);

                JsonObject m = new JsonObject();
                m.addProperty("version", 1);
                m.addProperty("handle", handle);
                m.addProperty("sessionId", sessionId);
                m.addProperty("workspaceRoot", workspaceRoot.toString());
                m.addProperty("toolName", toolName == null ? "" : toolName);
                m.addProperty("totalChars", storedText.length());
                m.addProperty("originalChars", fullText.length());
                m.addProperty("sha256", sha);
                m.addProperty("storedTruncated", truncatedOnStore);
                m.addProperty("createdAt", System.currentTimeMillis());
                writeAtomic(meta, GSON.toJson(m).getBytes(StandardCharsets.UTF_8));
                evictOverflow(dir);
                // 注意：不在每次 externalize 热路径做全工作区目录树保留期扫描（O(文件总数) 元数据系统调用会随会话数平方放大）。
                // 磁盘有界由 maxFileBytes + maxFilesPerSession 即时保证；按保留天数清理走显式 cleanupExpiredRetention / 静态 cleanupExpired。

                return r;
            } catch (Exception e) {
                return ExternalResult.fail(ERR_STORAGE, "外置结果落盘失败: " + e.getMessage());
            }
        }
    }

    /** 同一段原文在同一个会话里永远得到同一个句柄；换了会话句柄也不同，不暴露两个会话内容相同。 */
    private String stableHandle(String sha, int storedBytes) {
        String digest = sha256((sessionId + "\n" + sha + "\n" + storedBytes).getBytes(StandardCharsets.UTF_8));
        return digest.length() >= 32 ? digest.substring(0, 32)
                : UUID.randomUUID().toString().replace("-", "");
    }

    private static JsonObject readMeta(Path meta) {
        try {
            return new JsonParser().parse(new String(Files.readAllBytes(meta), StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** 授权分段读回：句柄必须在当前会话专属目录且元数据 sessionId/哈希匹配，否则拒绝并返回 0 字节。 */
    public ReadResult read(String requestedSessionId, String handle, int offset, int maxChars) {
        if (requestedSessionId == null || !sessionId.equals(requestedSessionId))
            return ReadResult.deny(ERR_CROSS_SESSION, "跨会话句柄读取已拒绝");
        if (handle == null || !SAFE_HANDLE.matcher(handle).matches())
            return ReadResult.deny(ERR_HANDLE_INVALID, "句柄格式非法");
        synchronized (this) {
            try {
                Path dir = sessionDir();
                Path txt = dir.resolve(handle + ".txt");
                Path meta = dir.resolve(handle + ".meta.json");
                if (unsafeOrNotFile(txt) || unsafeOrNotFile(meta))
                    return ReadResult.deny(ERR_HANDLE_UNAVAILABLE, "句柄在当前会话不存在或不可读");
                // 二次确认真实路径未通过 junction 逃逸出本会话目录
                Path realDir = dir.toRealPath();
                if (!txt.toRealPath().startsWith(realDir) || !meta.toRealPath().startsWith(realDir))
                    return ReadResult.deny(ERR_HANDLE_UNAVAILABLE, "句柄路径越界，拒绝读取");
                JsonObject m = new JsonParser().parse(new String(Files.readAllBytes(meta), StandardCharsets.UTF_8)).getAsJsonObject();
                if (m == null || !requestedSessionId.equals(str(m, "sessionId")))
                    return ReadResult.deny(ERR_CROSS_SESSION, "句柄归属会话不匹配，拒绝读取");
                byte[] raw = Files.readAllBytes(txt);
                String sha = sha256(raw);
                if (!sha.equals(str(m, "sha256")))
                    return ReadResult.deny(ERR_INTEGRITY, "外置文件哈希校验失败，拒绝读取");
                String text = new String(raw, StandardCharsets.UTF_8);
                int total = text.length();
                int from = Math.max(0, Math.min(offset, total));
                if (from > 0 && from < total && Character.isLowSurrogate(text.charAt(from))
                        && Character.isHighSurrogate(text.charAt(from - 1))) from--;
                int to = maxChars <= 0 ? from : (int) Math.min((long) total, (long) from + maxChars);
                if (to < total && to > from && Character.isHighSurrogate(text.charAt(to - 1))) {
                    if (to - 1 == from) to = Math.min(total, to + 1);   // 窗口容不下完整码点时强制含整对代理项，保证前进
                    else to--;
                }
                if (to <= from && from < total) {
                    to = from + 1;
                    if (to < total && Character.isHighSurrogate(text.charAt(from)) && Character.isLowSurrogate(text.charAt(to))) to++;
                }

                ReadResult r = new ReadResult();
                r.ok = true; r.handle = handle; r.content = text.substring(from, to);
                r.offset = from; r.nextOffset = to; r.totalChars = total;
                r.omitted = total - to; r.hasMore = to < total; r.sha256 = sha;
                r.errorCategory = null; r.message = "";
                return r;
            } catch (Exception e) {
                return ReadResult.deny(ERR_STORAGE, "外置结果读取失败: " + e.getMessage());
            }
        }
    }

    public int cleanupSession() {
        synchronized (this) {
            int removed = 0;
            Path dir = sessionDir();
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || unsafePath(dir)) return 0;
            Path realDir;
            try { realDir = dir.toRealPath(); } catch (Exception e) { return 0; }
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                for (Path p : ds) {
                    String n = p.getFileName().toString();
                    if (!isOwnedFileName(n)) continue;
                    if (isLinkOrReparse(p) || unsafePath(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                    try { if (!p.toRealPath().startsWith(realDir)) continue; } catch (Exception e) { continue; }
                    try { if (Files.deleteIfExists(p)) removed++; } catch (IOException ignored) { }
                }
            } catch (Exception ignored) { }
            try { Files.deleteIfExists(dir); } catch (Exception ignored) { }
            return removed;
        }
    }

    /** 只清理本会话目录中超过保留期的文件（会话结束/定时任务调用，复杂度仅限本会话文件数）。 */
    public int cleanupExpiredRetention() {
        if (retentionMs <= 0) return 0;
        Path dir = sessionDir();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || unsafePath(dir)) return 0;
        Path rootReal;
        try { rootReal = dir.toRealPath(); } catch (Exception e) { return 0; }
        int[] count = new int[1];
        cleanupDirTreeCount(dir, System.currentTimeMillis() - retentionMs, count, rootReal);
        return count[0];
    }

    public static int cleanupExpired(Path workspaceRoot, long retentionMs) {
        if (workspaceRoot == null) return 0;
        Path root = workspaceRoot.toAbsolutePath().normalize().resolve(".minion").resolve(ROOT_DIR_NAME);
        long cutoff = System.currentTimeMillis() - Math.max(0L, retentionMs);
        int[] count = new int[1];
        try {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || unsafePath(root)) return 0;
            Path rootReal = root.toRealPath();
            cleanupDirTreeCount(root, cutoff, count, rootReal);
        } catch (Exception ignored) { }
        return count[0];
    }

    private static void cleanupDirTreeCount(Path dir, long cutoff, int[] count, Path rootReal) {
        if (unsafePath(dir)) return;
        try {
            if (!dir.toRealPath().startsWith(rootReal)) return;
        } catch (Exception e) { return; }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                if (isLinkOrReparse(p)) continue;
                String n = p.getFileName().toString();
                if (unsafePath(p)) continue;
                try { if (!p.toRealPath().startsWith(rootReal)) continue; } catch (Exception e) { continue; }
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    cleanupDirTreeCount(p, cutoff, count, rootReal);
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { }
                } else if (isOwnedFileName(n)
                        && Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoff) {
                    try { if (Files.deleteIfExists(p)) count[0]++; } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
    }

    private void evictOverflow(Path dir) throws IOException {
        List<Path> metas = new ArrayList<Path>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.meta.json")) {
            for (Path p : ds) {
                if (!isOwnedMetaFileName(p.getFileName().toString())) continue;
                if (isLinkOrReparse(p) || unsafePath(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                metas.add(p);
            }
        }
        if (metas.size() <= maxFiles) return;
        metas.sort(Comparator.comparingLong(p -> {
            try { return Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis(); }
            catch (Exception e) { return 0L; }
        }));
        int remove = metas.size() - maxFiles;
        for (int i = 0; i < remove; i++) {
            String name = metas.get(i).getFileName().toString();
            String handle = name.substring(0, name.length() - ".meta.json".length());
            Path txt = dir.resolve(handle + ".txt");
            try {
                if (!isLinkOrReparse(txt) && !unsafePath(txt) && Files.isRegularFile(txt, LinkOption.NOFOLLOW_LINKS))
                    Files.deleteIfExists(txt);
            } catch (Exception ignored) { }
            try { Files.deleteIfExists(metas.get(i)); } catch (Exception ignored) { }
        }
    }

    private static boolean isOwnedMetaFileName(String name) {
        return name != null && OWNED_META_NAME.matcher(name).matches();
    }

    private static boolean isOwnedFileName(String name) {
        return name != null && OWNED_FILE_NAME.matcher(name).matches();
    }

    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isLinkOrReparse(Path p) {
        try {
            return Files.isSymbolicLink(p) || isReparsePoint(p);
        } catch (Exception e) { return true; }
    }

    private static boolean isReparsePoint(Path p) {
        try {
            Object attrs = Files.getAttribute(p, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
            return attrs != null && attrs.toString().contains("REPARSE_POINT");
        } catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
            try {
                Object rp = Files.getAttribute(p, "windows:reparsePoint", LinkOption.NOFOLLOW_LINKS);
                return Boolean.TRUE.equals(rp);
            } catch (Exception e2) { return false; }
        } catch (Exception e) { return true; }   // 读属性异常安全跳过不删
    }

    private static boolean unsafePath(Path p) {
        try {
            if (isLinkOrReparse(p)) return true;
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return true;
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isOther() || a.isSymbolicLink();
        } catch (Exception e) { return true; }
    }

    private static boolean unsafeOrNotFile(Path p) {
        return unsafePath(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS);
    }

    private static String safeName(String s) {
        String clean = s.replaceAll("[^a-zA-Z0-9_-]", "_");
        if (clean.length() > 48) clean = clean.substring(0, 48);
        return clean + "-" + Integer.toHexString(s.hashCode() & 0x7fffffff);
    }

    static String sha256(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    private static int completeUtf8Boundary(byte[] b, int limit) {
        int end = Math.min(limit, b.length);
        int i = end - 1, cont = 0;
        while (i >= 0 && cont < 3 && (b[i] & 0xC0) == 0x80) { cont++; i--; }
        if (i < 0) return 0;
        int c = b[i] & 0xff;
        int need = c < 0x80 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : (c & 0xF8) == 0xF0 ? 4 : 1;
        return i + need <= end ? i + need : i;
    }

    private static String str(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    public static final class ExternalResult {
        public boolean ok;
        public String handle = "";
        public String path = "";
        public int totalChars;
        public int originalChars;
        public String sha256 = "";
        public boolean storedTruncated;
        public String errorCategory = "";
        public String message = "";
        static ExternalResult fail(String cat, String msg) {
            ExternalResult r = new ExternalResult(); r.ok = false; r.errorCategory = cat; r.message = msg; return r;
        }
    }

    public static final class ReadResult {
        public boolean ok;
        public String handle = "";
        public String content = "";
        public int offset, nextOffset, totalChars, omitted;
        public boolean hasMore;
        public String sha256 = "";
        public String errorCategory = "";
        public String message = "";
        static ReadResult deny(String cat, String msg) {
            ReadResult r = new ReadResult(); r.ok = false; r.errorCategory = cat; r.message = msg;
            r.content = ""; r.offset = 0; r.nextOffset = 0; r.totalChars = 0; r.omitted = 0; r.hasMore = false;
            return r;
        }
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("ok", ok); o.addProperty("handle", handle); o.addProperty("content", content);
            o.addProperty("offset", offset); o.addProperty("nextOffset", nextOffset);
            o.addProperty("totalChars", totalChars); o.addProperty("omitted", omitted);
            o.addProperty("hasMore", hasMore);
            if (errorCategory == null || errorCategory.isEmpty()) o.add("errorCategory", null);
            else o.addProperty("errorCategory", errorCategory);
            o.addProperty("message", message);
            return o;
        }
    }
}
