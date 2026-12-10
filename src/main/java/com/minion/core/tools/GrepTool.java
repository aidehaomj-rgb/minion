package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.search.RipgrepSidecar;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** 正则内容搜索。参数: pattern(必), path(可选搜索起点), ignoreCase, maxResults,
 *  glob, type, output_mode, context, head_limit, offset, multiline。
 *  有随包 rg.exe 时全部参数都交给 rg（含增强参数与 multiline），没有 rg 或 rg 出错时回退纯 Java 遍历；
 *  两条路径把命中喂给同一份结果整形，输出格式相同。单行内容截断 1000 字符；显示层有条数与 3 万字符双上限，
 *  超限全量落盘到会话临时目录 <jarDir>/.session/tmp/<sessionId>/grep-*.txt（模型可用 Read 查看）。 */
public class GrepTool implements Tool {

    private static final int MAX_RESULTS = 250;    // 显示条数默认与钳制上限
    private static final int LINE_MAX = 1000;      // 单行内容截断（防 minified JS/单行 JSON 爆炸）
    private static final int DISPLAY_CHARS = 30000; // 显示总字符上限

    /** type 的取值 → 扩展名。登记过的类型名按表展开（如 js 含 jsx / mjs / cjs），其余取值当扩展名本身 */
    static final Map<String, String[]> TYPE_EXTENSIONS = new LinkedHashMap<String, String[]>();
    static {
        TYPE_EXTENSIONS.put("java", new String[]{"java"});
        TYPE_EXTENSIONS.put("py", new String[]{"py", "pyw", "pyi"});
        TYPE_EXTENSIONS.put("js", new String[]{"js", "jsx", "mjs", "cjs"});
        TYPE_EXTENSIONS.put("ts", new String[]{"ts", "tsx"});
        TYPE_EXTENSIONS.put("json", new String[]{"json"});
        TYPE_EXTENSIONS.put("xml", new String[]{"xml"});
        TYPE_EXTENSIONS.put("md", new String[]{"md", "markdown"});
        TYPE_EXTENSIONS.put("sql", new String[]{"sql"});
        TYPE_EXTENSIONS.put("yml", new String[]{"yml", "yaml"});
        TYPE_EXTENSIONS.put("yaml", new String[]{"yml", "yaml"});
        TYPE_EXTENSIONS.put("properties", new String[]{"properties"});
        TYPE_EXTENSIONS.put("css", new String[]{"css"});
        TYPE_EXTENSIONS.put("html", new String[]{"html", "htm"});
    }

    private final Workspace workspace;
    private final String skillsDir;
    /** 会话临时目录（jarDir/.session/tmp/<sessionId>；null = 落盘降级） */
    private final Path tmpDir;
    private final ConfirmGate confirm;

    public GrepTool(Workspace workspace) { this(workspace, null); }

    public GrepTool(Workspace workspace, String skillsDir) { this(workspace, skillsDir, null); }

    public GrepTool(Workspace workspace, String skillsDir, ConfirmGate confirm) {
        this(workspace, skillsDir, null, confirm);
    }

    public GrepTool(Workspace workspace, String skillsDir, String tmpDir, ConfirmGate confirm) {
        this.workspace = workspace;
        this.skillsDir = skillsDir;
        this.tmpDir = tmpDir == null ? null : Paths.get(tmpDir);
        this.confirm = confirm;
    }

    @Override
    public String name() { return "Grep"; }

    /** §2.1 标注：只读、并发安全 */
    @Override public boolean isReadOnly(JsonObject args) { return true; }
    @Override public boolean isConcurrencySafe(JsonObject args) { return true; }

    @Override
    public String description() {
        return "在工作路径内按正则搜索文件内容，输出 文件:行号:内容（有随包 rg.exe 时走 rg，否则逐文件搜索，结果格式相同）。"
                + "output_mode：content（默认；context>0 时上下文行记作 文件:行号-）| files_with_matches（只列文件）| count（文件:匹配行数）。"
                + "glob 为逗号分隔的多个通配，! 开头表示排除；type 为扩展名或类型名（java/py/js/ts/json/xml/md/sql/yml/properties/css/html 等）。"
                + "head_limit / offset：content 模式按输出行计（含上下文行），files_with_matches / count 按 offset 跳过前几个文件。"
                + "multiline=true（跨行匹配）需要随包 rg.exe。";
    }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.objectSchema("正则搜索文件内容",
                new String[]{"pattern", "path", "ignoreCase", "maxResults",
                        "glob", "type", "output_mode", "context", "head_limit", "offset", "multiline"},
                new String[]{"pattern"});
    }

    @Override
    public ToolResult execute(JsonObject args) throws IOException, InterruptedException {
        String pattern = args.has("pattern") ? args.get("pattern").getAsString() : "";
        if (pattern.isEmpty()) return ToolResult.error("缺少 pattern 参数");
        final boolean ignoreCase = args.has("ignoreCase") && args.get("ignoreCase").getAsBoolean();
        final Pattern p;
        try {
            p = Pattern.compile(pattern, ignoreCase ? Pattern.CASE_INSENSITIVE : 0);
        } catch (PatternSyntaxException e) {
            return ToolResult.error("正则语法错误: " + e.getMessage());
        }
        String start = args.has("path") ? args.get("path").getAsString() : ".";
        final Path root = PathsGuard.resolve(workspace.cwd().toString(), start);
        if (!Files.exists(root)) return ToolResult.error("路径不存在: " + root);
        ToolResult guard = PathsGuard.errorIfOutside(workspace, skillsDir,
                tmpDir == null ? null : tmpDir.toString(), root);
        if (guard != null) {
            if (confirm == null || !confirm.checkReadOutside(this, args, root.toString())) return guard;
        }
        // 结果路径格式：cwd 内输出相对路径（模型可直接 Read）；cwd 外（技能目录等）输出绝对路径
        final Path rootAbs = workspace.cwd().toAbsolutePath().normalize();
        final boolean rootInWork = root.toAbsolutePath().normalize().startsWith(rootAbs);
        final int max;
        try {
            // 钳制到 MAX_RESULTS：模型传超大值不放大显示量（防上下文爆炸）
            max = args.has("maxResults")
                    ? Math.min(args.get("maxResults").getAsInt(), MAX_RESULTS)
                    : MAX_RESULTS;
        } catch (NumberFormatException e) {
            return ToolResult.error("参数 maxResults 格式错误: " + e.getMessage());
        }
        if (max < 0) return ToolResult.error("参数 maxResults 不能为负: " + max);

        // §3.1 参数补全（切片 29）：glob/type/output_mode/context/head_limit/offset，另加 multiline。
        // 有随包 rg.exe 时全部原生映射给 rg；没有 rg 或 rg 出错时回退 Java 遍历（multiline 除外：明确报错，不静默降级）
        final String globFilter = args.has("glob") ? args.get("glob").getAsString() : "";
        final String typeFilter = args.has("type") ? args.get("type").getAsString() : "";
        final String outputMode = args.has("output_mode") ? args.get("output_mode").getAsString() : "content";
        if (!Arrays.asList("content", "files_with_matches", "count").contains(outputMode))
            return ToolResult.error("output_mode 仅支持 content|files_with_matches|count: " + outputMode);
        final boolean multiline = args.has("multiline") && args.get("multiline").getAsBoolean();
        final int contextLines = intOf(args, "context", 0);
        if (contextLines < 0 || contextLines > 10)
            return ToolResult.error("context 范围 0..10");
        final int headLimit = intOf(args, "head_limit", max);
        // 显式传 head_limit：≤0 表示不限（切片 29 的写法）；没传时沿用 maxResults（0 就是 0 条）
        final int displayLimit = args.has("head_limit") && headLimit <= 0 ? Integer.MAX_VALUE : headLimit;
        final int offset = intOf(args, "offset", 0);
        if (offset < 0) return ToolResult.error("参数 offset 不能为负");
        final List<String> globs = new ArrayList<String>();
        final List<PathMatcher> includeGlobs = new ArrayList<PathMatcher>();
        final List<PathMatcher> excludeGlobs = new ArrayList<PathMatcher>();
        try {
            for (String g : globFilter.split(",")) {
                String trimmed = g.trim();
                if (trimmed.isEmpty()) continue;
                boolean exclude = trimmed.startsWith("!");
                globs.add(trimmed);
                (exclude ? excludeGlobs : includeGlobs).add(FileSystems.getDefault()
                        .getPathMatcher("glob:" + (exclude ? trimmed.substring(1) : trimmed)));
            }
        } catch (IllegalArgumentException invalid) {
            return ToolResult.error("glob 语法错误: " + invalid.getMessage());
        }
        final Set<String> typeExts = typeExtensions(typeFilter);

        // 落盘：全量匹配流式写入；失败降级（没有落盘文件时纯内存截断，不阻断执行）。
        // 跳过落盘目录：jar 目录可能嵌套/重叠工作空间（如 jar 放在项目目录运行），
        // dump 文件内容本身含匹配文本，遍历到会自噬（自身被匹配再写入自身）
        final Path dumpPath = OutputDump.write(tmpDir, "grep", "");
        final Path dumpDirPath = tmpDir == null ? null : tmpDir.toAbsolutePath().normalize();
        final Path rootNormalized = root.toAbsolutePath().normalize();

        final GrepSink sink = new GrepSink(outputMode, rootInWork ? rootAbs : null, offset, displayLimit, dumpPath);
        try {
            boolean rgDone = false;
            String rg = RipgrepSidecar.resolve();
            // path 指向单个文件时同样走 rg（2026-12-09 审计 P1 #3）：以前只有目录才走 rg，单文件落到 Java 逐行搜索，
            // multiline=true 就直接报错。单文件时 cwd 换成它的上级目录、目标就是这个文件
            final boolean singleFile = Files.isRegularFile(root);
            if (rg != null && rgSafePattern(pattern) && (Files.isDirectory(root) || singleFile)) {
                rgDone = tryRipgrep(rg, pattern, ignoreCase, singleFile ? root.getParent() : root, root, rootNormalized,
                        dumpPath, dumpDirPath, globs, includeGlobs, excludeGlobs, typeExts, contextLines, multiline,
                        outputMode, sink, singleFile);
            }
            if (rgDone) return sink.finish(pattern);
            if (multiline) {
                sink.discard();
                return ToolResult.error("multiline 模式只有随包 rg.exe 支持；当前 rg 不可用，或正则含非 ASCII 字符、"
                        + "\\b\\w\\d\\s 这类转义而回退了 Java 逐行搜索，不支持 multiline。请改写为逐行模式或分多次搜索");
            }
            javaSearch(root, rootNormalized, dumpPath, dumpDirPath, p, includeGlobs, excludeGlobs,
                    typeExts, contextLines, sink);
            return sink.finish(pattern);
        } catch (IOException | InterruptedException | RuntimeException failed) {
            // 中途出错（Java 遍历抛了 IOException、被中断……）：落盘文件开着的话关掉、半截结果删掉，再把异常照旧往上抛。
            // 以前这里不管：文件句柄要等 GC 才放，Windows 上会话删不掉它（2026-12-10 审计 P2）。
            // rg 那条路的超时 / 取消 / 中断在 tryRipgrep 里已经自己 discard 过，这里再 discard 一次没有副作用
            sink.discard();
            throw failed;
        }
    }

    // ==================== 结果整形（rg 路径与 Java 回退路径共用） ====================

    /**
     * 三种 output_mode、offset / head_limit、落盘与截断提示只有这一份实现：rg 路径和 Java 回退路径喂进同样的命中，
     * 出来的输出就相同。content 模式逐行流式处理，不把结果攒在内存里。
     */
    private static final class GrepSink {
        private final String outputMode;
        /** 搜索根在工作目录内：输出相对 cwd 的路径；null = 输出绝对路径 */
        private final Path cwd;
        private final int offset;
        private final int displayLimit;
        private final Path dumpPath;
        private BufferedWriter dumpWriter;
        private final StringBuilder disp = new StringBuilder();  // 显示层
        private int shown;       // 已入显示层的条数
        private int total;       // 全量条数（含落盘）
        private boolean displayFull;   // 显示层已满：继续落盘，不再 append
        /** files_with_matches / count：文件 → 匹配行数（只存文件名） */
        private final Map<String, Integer> files = new LinkedHashMap<String, Integer>();

        GrepSink(String outputMode, Path cwd, int offset, int displayLimit, Path dumpPath) throws IOException {
            this.outputMode = outputMode;
            this.cwd = cwd;
            this.offset = offset;
            this.displayLimit = displayLimit;
            this.dumpPath = dumpPath;
            this.dumpWriter = dumpPath == null ? null : Files.newBufferedWriter(dumpPath, StandardCharsets.UTF_8);
        }

        private String name(Path file) {
            Path rel = cwd == null ? file : cwd.relativize(file);
            return rel.toString().replace('\\', '/');
        }

        /** files_with_matches / count：某文件命中（lines = 该文件的匹配行数，或 rg -c 给出的计数） */
        void match(Path file, int lines) {
            String name = name(file);
            Integer previous = files.get(name);
            if (previous == null) { files.put(name, lines); total++; }
            else files.put(name, previous + lines);
        }

        /** content：一条输出行——匹配行，或 context 模式下它前后的上下文行 */
        void line(Path file, int lineNo, String text, boolean match) {
            total++;
            String entry = name(file) + ":" + lineNo + (match ? ": " : "- ")
                    + truncateLine(text.trim()) + "\n";
            if (dumpWriter != null) {
                try { dumpWriter.write(entry); } catch (IOException ignored) { }
            }
            if (displayFull || total - 1 < offset) return;
            // 先检查后 append：max=0 时显示 0 条（旧实现先 append 后检查会多显示 1 条）
            if (shown >= displayLimit || disp.length() >= DISPLAY_CHARS) displayFull = true;
            else { disp.append(entry); shown++; }
        }

        ToolResult finish(String pattern) throws IOException {
            if (!"content".equals(outputMode)) {
                // files_with_matches / count：搜索结束后一次性整形，超出显示层的整份落盘
                StringBuilder all = new StringBuilder();
                int index = 0;
                for (Map.Entry<String, Integer> e : files.entrySet()) {
                    String entry = "count".equals(outputMode)
                            ? e.getKey() + ":" + e.getValue() + "\n" : e.getKey() + "\n";
                    all.append(entry);
                    if (index++ < offset) continue;
                    // head_limit / maxResults 对这两种模式同样生效（2026-12-09 审计 P1 #1：以前漏了这一条，全量都进显示层）
                    if (shown >= displayLimit || disp.length() >= DISPLAY_CHARS) displayFull = true;
                    else { disp.append(entry); shown++; }
                }
                if (dumpWriter != null && shown < total) {
                    try { dumpWriter.write(all.toString()); } catch (IOException ignored) { }
                }
            }
            if (dumpWriter != null) {
                try { dumpWriter.close(); } catch (IOException ignored) { }
                dumpWriter = null;
            }
            if (shown >= total) {
                if (dumpPath != null) {
                    dumpPath.toFile().delete();
                    // 顺带删空的 tmp 目录，保证"不超限不落盘"零磁盘痕迹
                    try { Files.deleteIfExists(dumpPath.getParent()); } catch (IOException ignored) { }
                }
                return ToolResult.success(disp.toString().trim().isEmpty()
                        ? "未匹配: " + pattern : disp.toString().trim());
            }
            // 分页（offset / head_limit）与显示层装不下的，都交代总数与全量结果的去处
            String skipped = offset > 0 ? "（已跳过前 " + Math.min(offset, total) + " 条）" : "";
            String note = dumpPath == null
                    ? "\n... 共 " + total + " 条" + skipped + "，落盘失败未保存完整结果，以上为仅存内容\n"
                    : "\n... 共 " + total + " 条" + skipped + "，完整结果已保存到 " + dumpPath.toAbsolutePath()
                    + "，可用 Read 查看\n";
            return ToolResult.success(disp.toString() + note);
        }

        /** rg 中途失败、或结果作废：丢弃已经写进显示层和落盘文件的全部内容 */
        void discard() {
            if (dumpWriter != null) {
                try { dumpWriter.close(); } catch (IOException ignored) { }
                dumpWriter = null;
            }
            disp.setLength(0); shown = 0; total = 0; displayFull = false;
            files.clear();
            if (dumpPath != null) {
                try {
                    Files.deleteIfExists(dumpPath);
                    Files.deleteIfExists(dumpPath.getParent());
                } catch (IOException ignored) { }
            }
        }

        /** 失败重置：显示层 / 计数清零，落盘文件重建，保证 Java 回退从零开始 */
        void reset() {
            discard();
            if (dumpPath == null) return;
            try {
                // discard 可能已删掉空的 tmp 目录，newBufferedWriter 不建父目录，必须先重建
                Files.createDirectories(dumpPath.getParent());
                dumpWriter = Files.newBufferedWriter(dumpPath, StandardCharsets.UTF_8);
            } catch (IOException e) {
                dumpWriter = null;
            }
        }
    }

    // ==================== Java 回退（没有 rg 或 rg 出错时） ====================

    private void javaSearch(final Path root, final Path rootNormalized, final Path dumpPath, final Path dumpDirPath,
            final Pattern p, final List<PathMatcher> includeGlobs, final List<PathMatcher> excludeGlobs,
            final Set<String> typeExts, final int contextLines, final GrepSink sink) throws IOException {
        final boolean content = "content".equals(sink.outputMode);
        final boolean filesOnly = "files_with_matches".equals(sink.outputMode);
        final com.minion.core.tools.search.GitignoreFilter ignore =
                new com.minion.core.tools.search.GitignoreFilter(root);
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                boolean isDumpDir = dumpDirPath != null
                        && dir.toAbsolutePath().normalize().equals(dumpDirPath);
                // 仅当命中落盘目录且不是搜索根时才跳过：root==tmpDir 时根自身即落盘目录，
                // 跳过会导致"未匹配"（模型 grep 自己的临时目录与"可自由读写"承诺相悖）
                if (isDumpDir && !dir.toAbsolutePath().normalize().equals(rootNormalized)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (com.minion.core.tools.search.GitignoreFilter.isAlwaysSkippedDirectory(dir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (ignore.isIgnored(dir, true)) return FileVisitResult.SKIP_SUBTREE;
                if (!dir.toAbsolutePath().normalize().equals(rootNormalized)) ignore.enterDirectory(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                ignore.leaveDirectory();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                // 落盘文件本身跳过：遍历中持续写入，读它会自噬（匹配内容写入自身）
                if (dumpPath != null
                        && file.toAbsolutePath().normalize().equals(dumpPath.toAbsolutePath().normalize())) {
                    return FileVisitResult.CONTINUE;
                }
                if (ignore.isIgnored(file, false)) return FileVisitResult.CONTINUE;
                if (com.minion.core.tools.search.GitignoreFilter.isBinary(file)) return FileVisitResult.CONTINUE;
                if (!accepted(file, root, includeGlobs, excludeGlobs, typeExts)) return FileVisitResult.CONTINUE;
                try {
                    // 逐文件读入（只占当前文件的大小），读完即丢
                    List<String> lines = TextFiles.readAllLines(file).lines;
                    if (!content) {
                        int hits = 0;
                        for (String line : lines) {
                            if (p.matcher(line).find() && ++hits == 1 && filesOnly) break;
                        }
                        if (hits > 0) sink.match(file, hits);
                        return FileVisitResult.CONTINUE;
                    }
                    // 与 rg -C 同样的分组：每个命中带前后 contextLines 行，相邻的组并成一段，同一行只出一次，
                    // 按文件顺序输出；落在别人的上下文里的命中行仍然按匹配行（:）输出
                    List<Integer> hits = new ArrayList<Integer>();
                    java.util.BitSet isHit = contextLines == 0 ? null : new java.util.BitSet();
                    for (int i = 0; i < lines.size(); i++)
                        if (p.matcher(lines.get(i)).find()) { hits.add(i); if (isHit != null) isHit.set(i); }
                    int lastEnd = -1;
                    for (int h : hits) {
                        int from = Math.max(h - contextLines, lastEnd + 1);
                        int to = Math.min(lines.size() - 1, h + contextLines);
                        for (int i = from; i <= to; i++)
                            sink.line(file, i + 1, lines.get(i), contextLines == 0 || isHit.get(i));
                        lastEnd = Math.max(lastEnd, to);
                    }
                } catch (IOException ignored) { }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** glob / type 文件过滤：有正向 glob 时必须命中其一；! 开头的排除 glob 命中即排除；type 看扩展名 */
    private static boolean accepted(Path file, Path root, List<PathMatcher> includeGlobs,
            List<PathMatcher> excludeGlobs, Set<String> typeExts) {
        Path rel = root.relativize(file);
        if (!includeGlobs.isEmpty() && !anyMatches(includeGlobs, file, rel)) return false;
        if (anyMatches(excludeGlobs, file, rel)) return false;
        if (!typeExts.isEmpty()) {
            String fileName = file.getFileName().toString();
            int dot = fileName.lastIndexOf('.');
            String ext = dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (!typeExts.contains(ext)) return false;
        }
        return true;
    }

    /** 与 rg -g 对齐：不带目录的写法匹配文件名，带目录的写法匹配相对搜索根的路径 */
    private static boolean anyMatches(List<PathMatcher> matchers, Path file, Path rel) {
        for (PathMatcher m : matchers) {
            try {
                if (m.matches(file.getFileName()) || m.matches(rel) || m.matches(file)) return true;
            } catch (IllegalArgumentException malformed) { /* 个别写法只对其中一种路径合法 */ }
        }
        return false;
    }

    /** type 取值 → 扩展名集合：按空白 / 逗号 / 点切开后逐个查表；没登记的取值当扩展名本身（兼容 type="py"、type="java,xml"） */
    static Set<String> typeExtensions(String typeFilter) {
        Set<String> out = new LinkedHashSet<String>();
        if (typeFilter == null) return out;
        for (String token : typeFilter.split("[\\s,]+"))
            for (String piece : token.split("\\."))
                if (!piece.isEmpty()) {
                    String key = piece.toLowerCase(Locale.ROOT);
                    String[] exts = TYPE_EXTENSIONS.get(key);
                    if (exts != null) for (String ext : exts) out.add(ext);
                    else out.add(key);
                }
        return out;
    }

    // ==================== ripgrep 旁路 ====================

    /** .git 目录恒不进入（与 Java 遍历一致；--no-require-git 下 rg 不再特判 .git，双保险） */
    private static boolean inGitDir(Path root, Path file) {
        for (Path part : root.relativize(file)) {
            if (part.toString().equals(".git")) return true;
        }
        return false;
    }

    /** §3.1 数值参数安全读取（缺省/非法回落默认值） */
    private static int intOf(JsonObject args, String key, int fallback) {
        try {
            return args.has(key) && args.get(key).isJsonPrimitive()
                    ? args.get(key).getAsInt() : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 旁路适用性：非 ASCII 模式回退（rg 按 UTF-8 搜索，GBK 文件中文会漏配，Java 遍历有 GBK 回退）；
     *  \b\w\d\s 类转义回退（Java 默认 ASCII 语义，rg 是 Unicode 语义，中文邻接处行为不同）。
     *  rg 不支持的语法（环视/反向引用等）会退出码 2，运行时自动回退。 */
    public static boolean rgSafePattern(String pattern) {
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c > 127) return false;
            if (c == '\\') {
                if (i + 1 >= pattern.length()) return true;
                char n = pattern.charAt(i + 1);
                if ("bBwWdDsS".indexOf(n) >= 0) return false;
                i++;
            }
        }
        return true;
    }

    /** rg -0 输出里路径之后的部分：{@code 行号} + {@code :}（匹配行）或 {@code -}（上下文行）+ 正文 */
    private static final Pattern RG_TAIL = Pattern.compile("^(\\d+)([:\\-])(.*)$");

    /** rg -0 输出里 -c 模式路径之后的部分：计数 */
    private static final Pattern RG_COUNT = Pattern.compile("^(\\d+)$");

    /**
     * ripgrep 旁路：全部参数原生映射给随包 rg.exe。成功（退出码 0/1）返回 true；
     * 任何失败（退出码 >1、启动失败）丢弃已有结果后返回 false，调用方回退 Java 遍历。
     * 进程由 RipgrepSidecar.Guard 托管：超时 / 取消时终止，close 时释放 Job。
     *
     * @param rgDir        rg 的 cwd（输出相对路径）；搜索单个文件时是它的上级目录
     * @param root         搜索根（目录，或单个文件）
     * @param rootNormalized 搜索根的绝对路径
     * @param singleFile   搜索根是一个文件：目标就是它，rg 对显式给出的文件不套 -g / --type，过滤放到读结果时做
     */
    private boolean tryRipgrep(String rg, String pattern, boolean ignoreCase, Path rgDir, Path root, Path rootNormalized,
            Path dumpPath, Path dumpDirPath, List<String> globs, List<PathMatcher> includeGlobs,
            List<PathMatcher> excludeGlobs, Set<String> typeExts, int contextLines,
            boolean multiline, String outputMode, GrepSink sink, boolean singleFile)
            throws IOException, InterruptedException {
        RipgrepSidecar.Guard guard = null;
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add(rg);
            // 与 Java 遍历对齐：不读全局/父目录/.ignore/exclude 规则；含隐藏文件
            cmd.add("--no-config"); cmd.add("--no-require-git");
            cmd.add("--no-ignore-parent"); cmd.add("--no-ignore-dot"); cmd.add("--no-ignore-exclude");
            cmd.add("--hidden"); cmd.add("--no-messages");
            cmd.add("--sort"); cmd.add("path"); cmd.add("--color"); cmd.add("never");
            final boolean content = "content".equals(outputMode);
            final boolean count = "count".equals(outputMode);
            // 路径后接 NUL：路径 / 行号 / 正文的边界不靠正则猜（正文里出现 "12:30:45" 也不会认错）
            if (content || count) cmd.add("-0");
            if (ignoreCase) cmd.add("-i");
            if (!singleFile) {
                // rg 的 -g 是“后写的优先”，不是交集（2026-12-09 审计 P1 #2，随包 rg 13 实测）：
                // 包含类在前（用户 glob、type），排除类一律写在最后（.git、落盘目录、! 开头的用户 glob）。
                // 以前 .git / 落盘目录的排除写在最前面，后面的 type 会把 ! 排除盖掉。
                // glob 与 type 之间要的是交集，-g 写不出来：这里只让 rg 把范围收窄，
                // 最终收不收由下面读结果时按文件再判一次（与 Java 回退是同一个 accepted）
                for (String g : globs) if (!g.startsWith("!")) { cmd.add("-g"); cmd.add(g); }
                // type 一律映射成 -g *.<扩展名>：不依赖 rg 的 --type 定义随版本变化
                for (String ext : typeExts) { cmd.add("-g"); cmd.add("*." + ext); }
                // .git 恒不进入：--no-require-git 下 rg 不再特判 .git，需显式排除
                cmd.add("-g"); cmd.add("!.git");
                // 落盘目录防自噬：与 Java 遍历同语义（root==dumpDir 时只排除落盘文件本身）
                if (dumpPath != null && dumpDirPath != null) {
                    if (dumpDirPath.equals(rootNormalized)) {
                        cmd.add("-g"); cmd.add("!" + dumpPath.getFileName().toString());
                    } else if (dumpDirPath.startsWith(rootNormalized)) {
                        cmd.add("-g");
                        cmd.add("!" + rootNormalized.relativize(dumpDirPath).toString().replace('\\', '/') + "/");
                    }
                }
                for (String g : globs) if (g.startsWith("!")) { cmd.add("-g"); cmd.add(g); }
            }
            if ("files_with_matches".equals(outputMode)) cmd.add("-l");
            // 计数也要带文件名：显式只给一个文件时 rg 默认只输出数字、不带路径，解析就对不上了
            else if (count) { cmd.add("-c"); cmd.add("--with-filename"); }
            else {
                cmd.add("--no-heading"); cmd.add("--with-filename"); cmd.add("--line-number");
                if (contextLines > 0) { cmd.add("-C"); cmd.add(String.valueOf(contextLines)); }
            }
            if (multiline) { cmd.add("-U"); cmd.add("--multiline-dotall"); }
            cmd.add("-e"); cmd.add(pattern);
            // 单文件：目标就是这个文件（随包 rg 13 实测：显式给出的文件不套 -g / --type）。
            // 文件名和选项之间隔上 --：名字恰好是 rg 选项的文件（如 -l、--help）以前被 rg 当成了选项，退出码 0、搜的却不是这个文件
            //（2026-12-10 复核；随包 rg 13 实测，不是选项的名字 rg 报错退出码 2，回退 Java 遍历，结果反而对）
            if (singleFile) cmd.add("--");
            cmd.add(singleFile ? root.getFileName().toString() : ".");
            // cwd=rgDir：输出相对路径，避免 Windows 盘符冒号与 文件:行号 格式歧义
            guard = RipgrepSidecar.startGuarded(
                    new ProcessBuilder(cmd).directory(rgDir.toFile()), "Grep");
            final Process proc = guard.process();
            // 收不收最终由这里按文件判（与 Java 回退同一个 accepted）：rg 的 -g 只是把范围收窄。
            // 输出按路径排过序，同一个文件连续出现，判一次记一次
            final java.util.function.Predicate<Path> keeps = new java.util.function.Predicate<Path>() {
                private Path judged;
                private boolean kept;
                @Override public boolean test(Path file) {
                    if (file.equals(judged)) return kept;
                    kept = !inGitDir(rootNormalized, file)
                            && accepted(file, rootNormalized, includeGlobs, excludeGlobs, typeExts);
                    judged = file;
                    return kept;
                }
            };
            final StringBuilder err = new StringBuilder();
            Thread drain = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] buf = new byte[4096];
                    try {
                        int n;
                        while ((n = proc.getErrorStream().read(buf)) >= 0) {
                            if (err.length() < 2048) err.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        }
                    } catch (IOException ignored) { }
                }
            });
            drain.setDaemon(true);
            drain.start();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                guard.throwIfAborted();
                Path file;
                if (content) {
                    int nul = line.indexOf('\0');
                    if (nul <= 0) continue;   // 上下文分组之间的 "--"
                    Matcher m = RG_TAIL.matcher(line.substring(nul + 1));
                    if (!m.matches()) continue;
                    file = rgDir.resolve(line.substring(0, nul)).normalize();
                    if (!keeps.test(file)) continue;
                    sink.line(file, Integer.parseInt(m.group(1)), m.group(3), ":".equals(m.group(2)));
                    continue;
                }
                int hits = 1;
                if (count) {
                    int nul = line.indexOf('\0');
                    if (nul <= 0) continue;
                    Matcher m = RG_COUNT.matcher(line.substring(nul + 1));
                    if (!m.matches()) continue;
                    hits = Integer.parseInt(m.group(1));
                    file = rgDir.resolve(line.substring(0, nul)).normalize();
                } else {
                    file = rgDir.resolve(line).normalize();   // files_with_matches：整行就是路径
                }
                if (!keeps.test(file)) continue;
                sink.match(file, hits);
            }
            int exit = proc.waitFor();
            guard.throwIfAborted();
            drain.join(2000);
            if (exit == 0 || exit == 1) return true;
            DiagnosticLog.warn("grep", "rg 退出码 " + exit + "，回退 Java 遍历: " + err);
        } catch (IOException e) {
            if (guard != null && guard.timedOut()) {
                sink.discard();
                throw new IOException(guard.abortMessage(), e);
            }
            if (guard != null && guard.cancelled()) {
                sink.discard();
                Thread.currentThread().interrupt();
                throw new InterruptedException(guard.abortMessage());
            }
            DiagnosticLog.warn("grep", "rg 执行失败，回退 Java 遍历: " + e);
        } catch (InterruptedException e) {
            sink.discard();
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (guard != null) guard.close();   // 终止没退干净的进程，并释放 Job 句柄
        }
        sink.reset();   // 失败重置：显示层 / 计数清零，落盘文件重建，保证 Java 回退从零开始
        return false;
    }

    /** 单行截断：>1000 字符截断并加省略号（落盘与显示同格式，文件大小可控） */
    private static String truncateLine(String s) {
        if (s.length() <= LINE_MAX) return s;
        String cut = s.substring(0, LINE_MAX);
        // 截断点可能切在代理对（如 emoji）中间，丢弃尾部孤立高代理，避免输出非法字符
        if (Character.isHighSurrogate(cut.charAt(cut.length() - 1))) {
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut + "...";
    }
}
