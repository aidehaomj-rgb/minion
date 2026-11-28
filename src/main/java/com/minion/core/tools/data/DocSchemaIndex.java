package com.minion.core.tools.data;

import com.minion.core.diagnostics.DiagnosticLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 文档结构索引（路线图 T18）：把 Word 的章节树、Excel 的表头与列类型、PDF 的书签、PPT 的各页标题
 * 提取成一段紧凑的大纲，模型一次调用就能知道“这份文档里有什么”，省掉首轮的盲搜。
 * 结果缓存在 {@code <工作区>/.minion/cache/doc-schema/}（键 = 路径 + 大小 + 修改时间；临时文件 + 原子替换写入，
 * 带版本行与结束行，写了一半的文件视同未命中）。打开工作区时后台预热（守护线程、总预算 30 秒、单文档 5 秒、
 * 同一根目录 10 分钟内不重复），失败只记诊断日志，从不影响使用。
 */
public final class DocSchemaIndex {
    public static final int MAX_DOCS = 200;
    /** 缓存条目上限必须大于单次摘要的文档上限，否则大目录每一轮都会把上一轮的条目挤出去，命中率恒为 0。 */
    static final int MAX_CACHE_FILES = 256;
    private static final int SUMMARY_ENTRIES = 6, MAX_VISITED = 100000, MAX_FOUND = MAX_DOCS * 10, MAX_DEPTH = 8;
    private static final long PREWARM_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(30), PER_DOC_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long SUMMARY_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(20), WARM_FRESH_NANOS = TimeUnit.MINUTES.toNanos(10);
    /** 临时文件放了这么久还没改名落盘，就是上次写缓存时崩溃留下的（正常写入只占几毫秒） */
    private static final long STALE_TEMP_MILLIS = TimeUnit.MINUTES.toMillis(10);
    private static final String VERSION = "#minion-doc-schema 1", END = "#end";
    private static final Set<String> SKIP = new HashSet<String>(Arrays.asList(
            ".git", ".minion", "node_modules", "venv", ".venv", "env", "__pycache__", ".idea", ".gradle", "build", "dist", "target", ".next", "vendor"));
    private static final Set<Path> PREWARMING = ConcurrentHashMap.newKeySet();
    private static final Map<Path, Long> WARMED = new ConcurrentHashMap<Path, Long>();
    /** 固定两个工作线程：解析库不理会中断，超时的文档只能让它跑完；线程池有界，卡住的文档最多占住两个线程。 */
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "minion-doc-schema");
        t.setDaemon(true);
        return t;
    });

    private DocSchemaIndex() { }

    public static boolean supported(Path file) {
        return DocSchemaReader.supported(name(file));
    }

    /** 旧版二进制 Office 文件：没有解析库，读不出结构。 */
    public static boolean legacy(Path file) {
        return DocSchemaReader.legacy(name(file));
    }

    private static String name(Path file) {
        return file == null || file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
    }

    public static Path cacheDir(Path workDir) {
        return workDir.toAbsolutePath().normalize().resolve(".minion/cache/doc-schema");
    }

    /** 不经缓存，直接提取并渲染成大纲。 */
    public static String describe(Path file) throws IOException {
        return render(DocSchemaReader.read(file));
    }

    /** 带缓存：命中直接返回；未命中提取后写缓存（写失败不影响返回）。 */
    public static String cached(Path file, Path cacheDir) throws IOException {
        return render(cachedOutline(file, cacheDir));
    }

    /** 目录下所有受支持文档的结构摘要（每份一条，带顶层结构）。总预算 20 秒，到点后剩下的只列文件名。 */
    public static String summarize(Path dir, Path cacheDir) throws IOException {
        if (!Files.isDirectory(dir)) throw new IOException("不是目录: " + dir);
        Found found = collect(dir);
        int listed = Math.min(found.docs.size(), MAX_DOCS);
        StringBuilder out = new StringBuilder("文档结构索引：").append(listed).append(" 份");
        if (found.docs.isEmpty()) {
            return out.append("。目录里没有 Word / Excel / PDF / PPT；旧版 .doc/.xls/.ppt 读不出结构，请先另存为新格式。").toString();
        }
        if (found.more) out.append("（目录里文档很多，只列按路径排序的前 ").append(MAX_DOCS).append(" 份）");
        if (found.legacy > 0) out.append("（另有 ").append(found.legacy).append(" 份旧版 .doc/.xls/.ppt 读不出结构，请先另存为新格式）");
        out.append('\n');
        Path base = dir.toAbsolutePath().normalize();
        long deadline = System.nanoTime() + SUMMARY_BUDGET_NANOS;
        int failed = 0, deferred = 0;
        for (Path doc : found.docs.subList(0, listed)) {
            String relative = base.relativize(doc.toAbsolutePath().normalize()).toString().replace('\\', '/');
            if (System.nanoTime() >= deadline) { deferred++; out.append("\n【未及解析】").append(relative); continue; }
            DocSchemaReader.Outline outline;
            try { outline = cachedOutline(doc, cacheDir); }
            catch (Exception unreadable) { failed++; out.append("\n【读取失败】").append(unreadable.getMessage()).append(" — ").append(relative); continue; }
            out.append("\n【").append(outline.kind).append("】").append(outline.header).append(" — ").append(relative);
            int shown = 0;
            boolean excel = "Excel".equals(outline.kind), slides = "PPT".equals(outline.kind);
            for (String[] entry : outline.entries) {
                if (excel) { out.append("\n    ").append(firstLine(entry[1])); if (++shown >= SUMMARY_ENTRIES) break; continue; }   // 只列工作表名
                if (slides) { if (shown >= 5) break; out.append("\n    ").append(entry[1]); shown++; continue; }
                if (level(entry[0]) > 2 || shown >= SUMMARY_ENTRIES) continue;                                       // 只列到二级
                out.append("\n    ").append(entry[1]);
                shown++;
            }
        }
        if (failed > 0) out.append("\n").append(failed).append(" 份文档读取失败。");
        if (deferred > 0) out.append("\n").append(deferred).append(" 份没来得及解析，可用 schema(path=文件) 单独查看。");
        out.append("\n（大纲由本地解析得出：Word 按标题样式，Excel 按表头与前 ").append(DocSchemaReader.MAX_SHEET_ROWS)
                .append(" 行推断列类型，PDF 取书签；只说明结构，不代表内容已核对。）");
        return out.toString();
    }

    /** 后台预热：把 root 下文档的结构提前算进缓存。立即返回，从不抛异常；只做一次目录判断。 */
    public static void prewarm(Path root, Path cacheDir) {
        if (root == null || cacheDir == null) return;
        final Path key = root.toAbsolutePath().normalize();
        Long warmed = WARMED.get(key);
        if (warmed != null && System.nanoTime() - warmed < WARM_FRESH_NANOS) return;
        if (!PREWARMING.add(key)) return;
        WARMED.put(key, System.nanoTime());
        Thread coordinator = new Thread(() -> warm(key, cacheDir), "minion-doc-schema-prewarm");
        coordinator.setDaemon(true);
        coordinator.start();
    }

    private static void warm(Path root, Path cacheDir) {
        long deadline = System.nanoTime() + PREWARM_BUDGET_NANOS;
        int done = 0, slow = 0, broken = 0;
        try {
            if (!Files.isDirectory(root) && !Files.isRegularFile(root)) return;
            List<Path> docs = Files.isRegularFile(root) ? Collections.singletonList(root) : collect(root).docs;
            for (Path doc : docs) {
                if (System.nanoTime() >= deadline) break;
                try {
                    Path target = cacheFile(doc, cacheDir);
                    if (load(target) != null) continue;
                    FutureTask<DocSchemaReader.Outline> one = new FutureTask<DocSchemaReader.Outline>(() -> DocSchemaReader.read(doc));
                    WORKERS.execute(one);
                    try { store(target, encode(one.get(PER_DOC_NANOS, TimeUnit.MILLISECONDS))); done++; }
                    catch (TimeoutException tooSlow) { slow++; /* 解析库不理会中断：让它在工作线程上跑完，调度不等它 */ }
                } catch (Exception perDocument) { broken++; /* 文件刚被删掉或改坏：跳过这一份，继续下一份 */ }
            }
            // 汇总一行而不是逐份记：预热失败不影响使用，但“为什么没预热上”要能从日志里看出来
            DiagnosticLog.info("doc-schema", "预热 " + done + " 份文档结构: " + root
                    + (slow + broken == 0 ? "" : "（" + slow + " 份解析超时跳过，" + broken + " 份读不了）"));
        } catch (Exception e) {
            DiagnosticLog.warn("doc-schema", "文档结构预热失败（不影响使用）: " + e.getMessage());
        } finally {
            PREWARMING.remove(root);
        }
    }

    // ---------------------------------------------------------------- 内部

    /** 目录扫描结果：文档按路径排序；legacy = 旧版二进制格式的份数；more = 文档太多、只留了前一部分。 */
    private static final class Found {
        final List<Path> docs = new ArrayList<Path>();
        int legacy;
        boolean more;
    }

    private static Found collect(Path dir) throws IOException {
        final Found found = new Found();
        final int[] visited = {0};
        Files.walkFileTree(dir, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, java.nio.file.attribute.BasicFileAttributes a) {
                if (!d.equals(dir) && SKIP.contains(name(d))) return FileVisitResult.SKIP_SUBTREE;
                return ++visited[0] > MAX_VISITED ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) {
                if (a.isSymbolicLink() || !a.isRegularFile()) return FileVisitResult.CONTINUE;
                if (legacy(f)) found.legacy++;
                else if (supported(f)) { if (found.docs.size() < MAX_FOUND) found.docs.add(f); else found.more = true; }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
        });
        Collections.sort(found.docs);
        found.more |= found.docs.size() > MAX_DOCS;
        return found;
    }

    static DocSchemaReader.Outline cachedOutline(Path file, Path cacheDir) throws IOException {
        Path target = cacheFile(file, cacheDir);
        DocSchemaReader.Outline cached = load(target);
        if (cached != null) return cached;
        DocSchemaReader.Outline outline = DocSchemaReader.read(file);
        store(target, encode(outline));
        return outline;
    }

    private static DocSchemaReader.Outline load(Path target) {
        if (!Files.isRegularFile(target)) return null;
        try {
            DocSchemaReader.Outline outline = decode(new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
            if (outline != null) try { Files.setLastModifiedTime(target, FileTime.from(Instant.now())); } catch (IOException ignored) { }   // 按最近使用淘汰
            return outline;
        } catch (IOException unreadable) {
            return null;                                            // 正在写入、读不了：视同未命中
        }
    }

    /** 渲染：第一行是说明行，之后每条一行；层级用缩进与前缀（H=Word 章节，L=PDF 书签，P=PPT 页）。 */
    static String render(DocSchemaReader.Outline outline) {
        StringBuilder out = new StringBuilder("【").append(outline.kind).append("】").append(outline.header);
        for (String[] entry : outline.entries) {
            if ("Excel".equals(outline.kind) || "PPT".equals(outline.kind)) {
                out.append("\n  ").append(entry[1]);
                continue;
            }
            StringBuilder indent = new StringBuilder();
            for (int i = 1; i < level(entry[0]); i++) indent.append("  ");
            out.append("\n  ").append(indent).append("Word".equals(outline.kind) ? "H" : "L").append(level(entry[0])).append(' ').append(entry[1]);
        }
        return out.toString();
    }

    /** 缓存文件格式：版本行；“类型\t说明行”；每行“层级\t文本”（换行、制表符与反斜杠转义，保证一条一行）；结束行。
     *  结束行不在 = 上次写到一半：视同未命中。 */
    static String encode(DocSchemaReader.Outline outline) {
        StringBuilder out = new StringBuilder(VERSION).append('\n').append(escape(outline.kind)).append('\t').append(escape(outline.header));
        for (String[] entry : outline.entries) out.append('\n').append(escape(entry[0])).append('\t').append(escape(entry[1]));
        return out.append('\n').append(END).toString();
    }

    static DocSchemaReader.Outline decode(String text) {
        if (text == null || !text.endsWith("\n" + END) || !text.startsWith(VERSION + "\n")) return null;
        String[] lines = text.substring(VERSION.length() + 1, text.length() - END.length() - 1).split("\n", -1);
        int first = lines[0].indexOf('\t');
        if (first < 0) return null;
        String kind = unescape(lines[0].substring(0, first));
        if (!"Word".equals(kind) && !"Excel".equals(kind) && !"PDF".equals(kind) && !"PPT".equals(kind)) return null;
        List<String[]> entries = new ArrayList<String[]>();
        for (int i = 1; i < lines.length; i++) {
            int tab = lines[i].indexOf('\t');
            if (tab < 0) return null;
            entries.add(new String[] { unescape(lines[i].substring(0, tab)), unescape(lines[i].substring(tab + 1)) });
        }
        return new DocSchemaReader.Outline(kind, unescape(lines[0].substring(first + 1)), entries);
    }

    static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\\') out.append("\\\\");
            else if (ch == '\n') out.append("\\n");
            else if (ch == '\t') out.append("\\t");
            else out.append(ch);
        }
        return out.toString();
    }

    static String unescape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch != '\\' || i + 1 >= text.length()) { out.append(ch); continue; }
            char next = text.charAt(++i);
            out.append(next == 'n' ? '\n' : next == 't' ? '\t' : next);
        }
        return out.toString();
    }

    private static int level(String value) {
        try { return Math.max(1, Integer.parseInt(value.trim())); } catch (NumberFormatException invalid) { return 1; }
    }

    private static String firstLine(String text) {
        int nl = text.indexOf('\n');
        return nl < 0 ? text : text.substring(0, nl);
    }

    static Path cacheFile(Path file, Path cacheDir) throws IOException {
        Path absolute = file.toAbsolutePath().normalize();
        long size = Files.size(absolute), mtime = Files.getLastModifiedTime(absolute).toMillis();
        return cacheDir.resolve(digest((absolute + "|" + size + "|" + mtime).getBytes(StandardCharsets.UTF_8)) + ".txt");
    }

    /** 写缓存是尽力而为：任何失败都不影响返回。 */
    private static void store(Path target, String text) {
        try {
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), "doc-schema-", ".tmp");
            try {
                Files.write(temp, text.getBytes(StandardCharsets.UTF_8));
                try { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
                catch (IOException noAtomic) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException unwritable) {
            return;
        }
        try { evict(target.getParent()); } catch (IOException | RuntimeException ignored) { }
    }

    /** 清掉上次写缓存时崩溃留下的临时文件（只清放了很久的：别的线程可能正在写）；条目超过上限时删最久未使用的。 */
    static void evict(Path cacheDir) throws IOException {
        List<Path> stale = new ArrayList<Path>(), files = new ArrayList<Path>();
        Map<Path, Long> times = new java.util.HashMap<Path, Long>();
        long now = System.currentTimeMillis();
        // 目录流必须关：不关会一直占着目录句柄（Windows 上还导致缓存目录删不掉）
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(cacheDir)) {
            for (Path p : entries) {
                String name = p.getFileName().toString();
                if (name.endsWith(".tmp")) {
                    try { if (now - Files.getLastModifiedTime(p).toMillis() > STALE_TEMP_MILLIS) stale.add(p); } catch (IOException vanished) { }
                    continue;
                }
                if (name.endsWith(".txt")) try { times.put(p, Files.getLastModifiedTime(p).toMillis()); files.add(p); } catch (IOException vanished) { }
            }
        }
        for (Path p : stale) Files.deleteIfExists(p);
        if (files.size() <= MAX_CACHE_FILES) return;
        Collections.sort(files, (a, b) -> Long.compare(times.get(a), times.get(b)));
        for (int i = 0; files.size() - i > MAX_CACHE_FILES; i++) Files.deleteIfExists(files.get(i));
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    static String digest(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            char[] hex = new char[hash.length * 2];
            for (int i = 0; i < hash.length; i++) { hex[2 * i] = HEX[(hash[i] & 255) >> 4]; hex[2 * i + 1] = HEX[hash[i] & 15]; }
            return new String(hex);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
