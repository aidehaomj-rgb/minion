package com.minion.core.tools.dev;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.ToolResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RepoMap（路线图 T18）：零外部依赖的轻量符号图谱——按引用热度列出“哪些文件、哪些符号最常被别处提到”。
 * 词法近似，不是调用图：同名符号（不同类型里的 run/get）合并计数，import 别名与重载不区分。
 * 进程内 LRU 的键是“根路径 + 限额 + 每个已读文件的路径与内容哈希 + 跳过/出错计数”：每次调用都重读文件算哈希
 * （命中时只读不解析），内容一变键就变；不落盘。
 */
final class RepoMap {
    private RepoMap() { }

    private static final int KEEP = 4;
    private static final Map<String, String> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(8, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > KEEP; }
            });
    /** 测试用。 */
    static void clearCache() { CACHE.clear(); }
    static int cachedEntries() { return CACHE.size(); }

    private static final String ID = "[\\p{L}_$][\\p{L}\\p{N}_$]*";
    /** 带模式前缀的名字只留最后一段（dbo.t_order → t_order）；带引号或带空格的名字不是词法符号，不认。 */
    private static final Pattern SQL_DEF = Pattern.compile("(?i)\\bCREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:UNIQUE\\s+)?"
            + "(?:MATERIALIZED\\s+VIEW|TABLE|VIEW|INDEX|FUNCTION|PROCEDURE|SEQUENCE|TRIGGER|SCHEMA|DATABASE)"
            + "\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:[\\w$]+\\.)?(" + ID + ")");
    private static final String[] SQL_KINDS = {"MATERIALIZED VIEW", "TABLE", "VIEW", "INDEX", "FUNCTION", "PROCEDURE", "SEQUENCE", "TRIGGER", "SCHEMA", "DATABASE"};
    private static final String[] TYPE_KINDS = {"CLASS", "INTERFACE", "ENUM", "RECORD", "DEF", "FUNCTION", "TYPE", "NAMESPACE"};
    private static final Pattern SQL_KEYWORD_BEFORE_NAME = Pattern.compile("(?i)(" + String.join("|", SQL_KINDS) + ")\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[\\w$.]*$");
    private static final Pattern TYPE_KEYWORD_BEFORE_NAME = Pattern.compile("(?i)(" + String.join("|", TYPE_KINDS) + ")\\s+$");
    /** 语句起点：行首（只跟本行的缩进），或 { ; } 之后最多 80 个空白符。注释块掩码后是大片空行，
     *  若允许从这里一路吞到下一条声明，空白段每多一行匹配就多走一遍，退化成平方级。 */
    private static final String STMT = "(?:^[ \\t]*|[;{}][ \\t\\r\\n]{0,80})";
    private static final String JAVA_TYPE = "([\\w.<>\\[\\],?]+(?:\\s+[\\w.<>\\[\\],?]+)*)";
    /** Java 成员方法 / 字段：带修饰符的在任何嵌套层级都认；不带修饰符的只在顶层类型里认（那里只可能是成员，
     *  方法体里的局部变量至少深两层）。组：1 修饰符，2 紧跟其后的 final，3 类型，4 名字。 */
    private static final Pattern JAVA_MEMBER_METHOD = Pattern.compile(STMT
            + "((?:(?:public|protected|private|static|abstract|synchronized|native|default|strictfp)\\s+)*)(final\\b)?"
            + "(?:@\\w+(?:\\([^()]*\\))?\\s*)*" + JAVA_TYPE + "\\s+(" + ID + ")\\s*\\(", Pattern.MULTILINE);
    private static final Pattern JAVA_MEMBER_FIELD = Pattern.compile(STMT
            + "((?:(?:public|protected|private|static|volatile|transient)\\s+)*)(final\\b)?"
            + "(?:@\\w+(?:\\([^()]*\\))?\\s*)*" + JAVA_TYPE + "\\s+(" + ID + ")\\s*(?:=|;)", Pattern.MULTILINE);
    /** 构造函数：语句起点 + 可见性修饰符（可省）+ 名字 + 参数表 + {。参数表里的括号最多嵌套一层。 */
    private static final Pattern JAVA_CONSTRUCTOR = Pattern.compile(STMT + "((?:(?:public|protected|private)\\s+)?)(" + ID + ")"
            + "\\s*\\([^()]*+(?:\\([^()]*\\)[^()]*+)*+\\)\\s*(?:throws\\s+[^{;]+)?\\{", Pattern.MULTILINE);
    /** JS/TS 导出的名字：export const/let/var/function/class X（export default class extends X 里的 extends 不是名字）。 */
    private static final Pattern JS_EXPORT = Pattern.compile("(?m)^[ \\t]*export\\s+(?:default\\s+)?(?:async\\s+)?(?:const|let|var|function|class)\\s+(?!extends\\b)(" + ID + ")");
    /** 到处都有的短名字：入度没有指向性，不进热点也不进孤儿样本。 */
    private static final Set<String> NOISE = new HashSet<String>(Arrays.asList(
            "main", "run", "get", "set", "add", "put", "apply", "call", "accept", "test", "init", "initialize",
            "toString", "equals", "hashCode", "valueOf", "format", "append", "remove", "iterator", "size", "length",
            "value", "values", "of", "is", "name", "id", "type", "self", "builder", "getText", "info", "warn", "debug", "error",
            "__init__", "constructor", "render", "update", "execute", "close", "read", "write", "create", "build"));
    private static final Set<String> LANGUAGES = new HashSet<String>(Arrays.asList("java", "python", "js", "ts", "sql"));
    private static final String[] JS_SUFFIXES = {".js", ".jsx", ".mjs", ".cjs"}, TS_SUFFIXES = {".ts", ".tsx"};
    private static final int MAX_ENTRIES = 200000, MAX_DEPTH = 64;

    static ToolResult build(Path base, Path logicalBase, String boundary, Path root, JsonObject args,
                            BooleanSupplier cancellation) throws IOException {
        Limits limits = new Limits(args);
        Scanned scan = readAll(base, logicalBase, boundary, root, limits, cancellation);
        String key = CodeIndexTool.sha256((root + "|" + limits.stamp() + "|" + scan.fingerprint).getBytes(StandardCharsets.UTF_8));
        String cached;
        synchronized (CACHE) { cached = CACHE.get(key); }
        if (cached != null) return ToolResult.success(cached.replace("\"cache\":\"miss\"", "\"cache\":\"hit\""));
        String text = analyze(scan, limits, cancellation).toString();
        if (!scan.cancelled) synchronized (CACHE) { CACHE.put(key, text); }   // 被取消的半截结果不进缓存
        return ToolResult.success(text);
    }

    /** 上限：默认值取“够用且几秒内出结果”的量级，上限防失控。max_entries 在这里是热点榜单的长度。 */
    private static final class Limits {
        final int maxFiles, maxBytes, maxFileBytes, maxEntries;
        final Set<String> languages;
        Limits(JsonObject args) {
            maxFiles = CodeIndexTool.limit(args, "max_files", 2000, 20000);
            maxBytes = CodeIndexTool.limit(args, "max_bytes", 32 * 1024 * 1024, 64 * 1024 * 1024);
            maxFileBytes = CodeIndexTool.limit(args, "max_file_bytes", 1024 * 1024, 2 * 1024 * 1024);
            maxEntries = CodeIndexTool.limit(args, "max_entries", 40, 200);
            String raw = CodeIndexTool.text(args, "languages").toLowerCase(Locale.ROOT).trim();
            Set<String> set = new LinkedHashSet<String>();
            for (String part : raw.split("[,\\s]+")) if (LANGUAGES.contains(part)) set.add(part);
            languages = set.isEmpty() ? LANGUAGES : Collections.unmodifiableSet(set);
        }
        String stamp() { return maxFiles + "/" + maxBytes + "/" + maxFileBytes + "/" + maxEntries + "/" + languages; }
        static String language(String lowerName) {
            if (lowerName.endsWith(".java")) return "java";
            if (lowerName.endsWith(".py")) return "python";
            if (lowerName.endsWith(".sql")) return "sql";
            if (endsWithAny(lowerName, TS_SUFFIXES)) return "ts";
            if (endsWithAny(lowerName, JS_SUFFIXES)) return "js";
            return null;
        }
        private static boolean endsWithAny(String text, String[] suffixes) {
            for (String suffix : suffixes) if (text.endsWith(suffix)) return true;
            return false;
        }
    }

    /** 一个已读入内存的源文件：相对路径、语言、原始字节。正文只在分析时按文件解码一次，用完即释放。 */
    private static final class Source {
        final String path, language;
        final byte[] data;
        Source(String path, String language, byte[] data) { this.path = path; this.language = language; this.data = data; }
        boolean python() { return language.equals("python"); }
        boolean sql() { return language.equals("sql"); }
    }

    /** 一个符号定义：名字、种类、所在文件、行号。 */
    private static final class Def {
        final String name, kind, file;
        final int line;
        Def(String name, String kind, String file, int line) { this.name = name; this.kind = kind; this.file = file; this.line = line; }
    }

    /** 一处候选定义。bare / localFinal 只对 Java 有意义：见 toDefs 的深度规则。 */
    private static final class Candidate {
        final int at;
        final String name, kind;
        final boolean bare, localFinal, type;
        Candidate(int at, String name, String kind, boolean bare, boolean localFinal, boolean type) {
            this.at = at; this.name = name; this.kind = kind; this.bare = bare; this.localFinal = localFinal; this.type = type;
        }
    }

    private static final class Scanned {
        final List<Source> sources = new ArrayList<Source>();
        final StringBuilder fingerprint = new StringBuilder();
        int files, bytes, skipped, errors;
        boolean truncated, cancelled;
        final Set<String> reasons = new LinkedHashSet<String>();
    }

    private static Scanned readAll(final Path base, final Path logicalBase, final String boundary, final Path root,
                                   final Limits limits, final BooleanSupplier cancellation) throws IOException {
        final Scanned scan = new Scanned();
        final int[] entries = {0};
        SimpleFileVisitor<Path> visitor = new SimpleFileVisitor<Path>() {
            boolean stop() {
                if (Thread.currentThread().isInterrupted() || cancellation.getAsBoolean()) {
                    scan.cancelled = true; scan.reasons.add("cancelled"); return true;
                }
                return false;
            }
            Path anchor(Path absolute) {
                return absolute.startsWith(logicalBase) ? logicalBase : (absolute.startsWith(base) ? base : null);
            }
            /** 目录逐个做真实路径校验：符号链接 / 联接点指向工作区外，或名字在跳过名单里，整棵子树都不进。
             *  文件继承所在目录的校验结果，自己只需不是符号链接——每个条目都 toRealPath 的话，
             *  大仓库光这一项就是几十万次系统调用。 */
            boolean allowedDir(Path p) {
                if (Files.isSymbolicLink(p) || !PathsGuard.inside(boundary, p)) return false;
                Path absolute = p.toAbsolutePath().normalize();
                Path anchor = anchor(absolute);
                if (anchor == null) return false;
                for (Path part : anchor.relativize(absolute))
                    if (CodeIndexTool.SKIP.contains(part.toString().toLowerCase(Locale.ROOT))) return false;
                return true;
            }
            FileVisitResult enter(Path p) {
                if (stop()) return FileVisitResult.TERMINATE;
                if (++entries[0] > MAX_ENTRIES) { scan.truncated = true; scan.reasons.add("entry_limit"); return FileVisitResult.TERMINATE; }
                return null;
            }
            @Override public FileVisitResult preVisitDirectory(Path p, BasicFileAttributes a) {
                FileVisitResult r = enter(p); if (r != null) return r;
                if (!allowedDir(p)) { scan.skipped++; return FileVisitResult.SKIP_SUBTREE; }
                if (p.getNameCount() - root.getNameCount() >= MAX_DEPTH) {   // 深度上限自己截并如实报告（walkFileTree 的上限是静默的）
                    scan.truncated = true; scan.reasons.add("max_depth"); return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) throws IOException {
                FileVisitResult r = enter(p); if (r != null) return r;
                if (!a.isRegularFile() || a.isSymbolicLink()) { scan.skipped++; return FileVisitResult.CONTINUE; }
                String language = Limits.language(p.getFileName().toString().toLowerCase(Locale.ROOT));
                if (language == null || !limits.languages.contains(language)) return FileVisitResult.CONTINUE;
                if (scan.files >= limits.maxFiles) { scan.truncated = true; scan.reasons.add("max_files"); return FileVisitResult.TERMINATE; }
                if (a.size() > limits.maxFileBytes) { scan.skipped++; scan.truncated = true; scan.reasons.add("max_file_bytes"); return FileVisitResult.CONTINUE; }
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(a.size(), limits.maxFileBytes) + 1);
                try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] buffer = new byte[8192]; int n;
                    while (true) {
                        if (stop()) return FileVisitResult.TERMINATE;
                        int remaining = Math.min(limits.maxFileBytes - out.size(), limits.maxBytes - scan.bytes);
                        if (remaining == 0) {
                            if (in.read() < 0) break;   // 刚好填满额度：后面没有内容了，不算截断
                            scan.truncated = true; scan.skipped++;
                            scan.reasons.add(scan.bytes >= limits.maxBytes ? "max_bytes" : "max_file_bytes");
                            return FileVisitResult.CONTINUE;
                        }
                        n = in.read(buffer, 0, Math.min(buffer.length, remaining)); if (n < 0) break;
                        out.write(buffer, 0, n); scan.bytes += n;
                    }
                } catch (IOException e) { scan.errors++; return FileVisitResult.CONTINUE; }
                byte[] data = out.toByteArray();
                if (CodeIndexTool.binary(data)) { scan.skipped++; return FileVisitResult.CONTINUE; }   // 二进制（带 BOM 的 UTF-16 不算）
                scan.files++;
                Path absolute = p.toAbsolutePath().normalize();
                String path = anchor(absolute).relativize(absolute).toString().replace('\\', '/');
                scan.fingerprint.append(path).append('\n').append(CodeIndexTool.sha256(data)).append('\n');
                scan.sources.add(new Source(path, language, data));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path p, IOException e) {
                FileVisitResult r = enter(p); scan.errors++; return r == null ? FileVisitResult.CONTINUE : r;
            }
            @Override public FileVisitResult postVisitDirectory(Path p, IOException e) {   // 目录迭代中途出错：记一笔，继续扫其余部分
                if (e != null) scan.errors++;
                return stop() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
        };
        Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE, visitor);
        // 没读进来的那部分也进指纹：某个文件从读不了变成能读，结果就不能再沿用缓存
        scan.fingerprint.append("|skipped=").append(scan.skipped).append("|errors=").append(scan.errors);
        return scan;
    }

    private static JsonObject analyze(Scanned scan, Limits limits, BooleanSupplier cancellation) {
        Map<String, Integer> occurrences = new HashMap<String, Integer>(1 << 16);
        final Map<String, Integer> filesUsing = new HashMap<String, Integer>(1 << 16);
        final Map<String, List<Def>> definitionsByName = new LinkedHashMap<String, List<Def>>();
        int definitions = 0;
        // 一遍：逐文件解码、掩码、取定义，统计每个标识符的出现次数与出现它的文件数；处理完的正文立即释放
        for (Source source : scan.sources) {
            if (cancellation.getAsBoolean() || Thread.currentThread().isInterrupted()) { scan.cancelled = true; scan.reasons.add("cancelled"); break; }
            String text = CodeIndexTool.decode(source.data);   // W15：与 symbols / references 同一套编码探测（UTF-8 / GBK / 带 BOM 的 UTF-16）
            if (text == null) continue;   // UTF-16 写坏了：这个文件不参与
            String code = CodeIndexTool.mask(text, source.python(), source.sql());
            for (Def d : definitions(source, code)) {
                List<Def> same = definitionsByName.get(d.name);
                if (same == null) definitionsByName.put(d.name, same = new ArrayList<Def>());
                same.add(d);
                definitions++;
            }
            Set<String> seenHere = new HashSet<String>();
            Matcher tokens = CodeIndexTool.TOKEN.matcher(code);
            while (tokens.find()) {
                String value = tokens.group();
                if (value.length() > 128) continue;
                if (source.sql()) value = value.toLowerCase(Locale.ROOT);
                Integer n = occurrences.get(value);
                occurrences.put(value, n == null ? 1 : n + 1);
                if (seenHere.add(value)) {
                    Integer files = filesUsing.get(value);
                    filesUsing.put(value, files == null ? 1 : files + 1);
                }
            }
        }
        // 定义 → 入度（出现次数减去同名定义的个数）
        final Map<String, Integer> refs = new HashMap<String, Integer>();
        Map<String, Set<String>> filesPerName = new HashMap<String, Set<String>>();
        for (Map.Entry<String, List<Def>> e : definitionsByName.entrySet()) {
            Integer n = occurrences.get(e.getKey());
            refs.put(e.getKey(), Math.max(0, (n == null ? 0 : n) - e.getValue().size()));
            Set<String> where = new HashSet<String>();
            for (Def d : e.getValue()) where.add(d.file);
            filesPerName.put(e.getKey(), where);
        }
        final Signal signal = new Signal(filesPerName, filesUsing);
        // 文件热度 = 该文件定义的、有指向性的符号的入度之和（同名只算一次）。词法上同名即合并，所以同一个名字可能在几个文件里
        // 都有定义（TeamMailbox 里嵌套的 Message 与 core 的 Message）：入度只记给“文件名 = 类型名”的那个文件（Java 顶层类型的惯例），
        // 没有这样的文件（都是嵌套类）就平摊——否则嵌套类会白捡顶层类的入度。
        Map<String, Long> fileScore = new HashMap<String, Long>();
        Map<String, Integer> fileSymbols = new HashMap<String, Integer>();
        Map<String, Set<String>> fileNames = new HashMap<String, Set<String>>();
        Map<String, List<Def>> perFile = new LinkedHashMap<String, List<Def>>();
        for (List<Def> same : definitionsByName.values()) {
            long inbound = refs.get(same.get(0).name);
            boolean namesake = false;
            for (Def d : same) namesake |= d.file.endsWith("/" + d.name + ".java");
            for (Def d : same) {
                Set<String> names = fileNames.get(d.file);
                if (names == null) { fileNames.put(d.file, names = new HashSet<String>()); perFile.put(d.file, new ArrayList<Def>()); }
                perFile.get(d.file).add(d);
                if (!names.add(d.name)) continue;
                fileSymbols.merge(d.file, 1, Integer::sum);
                if (!signal.specific(d.name, d.kind)) continue;
                boolean own = same.size() == 1 || d.file.endsWith("/" + d.name + ".java");
                fileScore.merge(d.file, own ? inbound : namesake ? 0 : inbound / same.size(), Long::sum);
            }
        }
        // 热点符号：有指向性、不是到处都有的短名字、入度大于 0；孤儿：同样的筛选，只是入度为 0
        List<Def> hot = new ArrayList<Def>();
        int generic = 0, orphanCount = 0;
        JsonArray orphanSample = new JsonArray();
        for (List<Def> same : definitionsByName.values()) {
            Def d = same.get(0);   // 同名只保留第一条作为代表
            if (!signal.specific(d.name, d.kind)) { generic++; continue; }
            if (NOISE.contains(d.name) || d.name.length() < 3) continue;
            if (refs.get(d.name) == 0) { if (++orphanCount <= 20) orphanSample.add(d.name); continue; }
            hot.add(d);
        }
        hot.sort((a, b) -> {
            int byRefs = Integer.compare(refs.get(b.name), refs.get(a.name));
            return byRefs != 0 ? byRefs : a.name.compareTo(b.name);
        });
        JsonArray symbols = new JsonArray();
        for (Def d : hot) {
            if (symbols.size() >= limits.maxEntries) break;
            JsonObject s = new JsonObject();
            s.addProperty("symbol", d.name); s.addProperty("kind", d.kind); s.addProperty("refs", refs.get(d.name));
            s.addProperty("file", d.file); s.addProperty("line", d.line);
            symbols.add(s);
        }
        List<Map.Entry<String, Long>> hotFiles = new ArrayList<Map.Entry<String, Long>>(fileScore.entrySet());
        hotFiles.sort((a, b) -> {
            int byScore = Long.compare(b.getValue(), a.getValue());
            return byScore != 0 ? byScore : a.getKey().compareTo(b.getKey());
        });
        JsonArray files = new JsonArray();
        for (Map.Entry<String, Long> file : hotFiles) {
            if (files.size() >= limits.maxEntries) break;
            JsonObject o = new JsonObject();
            o.addProperty("file", file.getKey());
            o.addProperty("refs", file.getValue());
            o.addProperty("symbols", fileSymbols.get(file.getKey()));
            List<Def> inFile = new ArrayList<Def>(perFile.get(file.getKey()));
            inFile.sort((a, b) -> {
                int byRefs = Integer.compare(refs.get(b.name), refs.get(a.name));
                return byRefs != 0 ? byRefs : a.name.compareTo(b.name);
            });
            JsonArray top = new JsonArray();
            Set<String> listed = new HashSet<String>();
            for (Def d : inFile) {
                if (top.size() >= 5) break;
                if (refs.get(d.name) == 0 || !signal.specific(d.name, d.kind) || NOISE.contains(d.name) || !listed.add(d.name)) continue;
                JsonObject t = new JsonObject();
                t.addProperty("symbol", d.name); t.addProperty("kind", d.kind); t.addProperty("refs", refs.get(d.name));
                top.add(t);
            }
            o.add("top", top);
            files.add(o);
        }
        JsonObject out = new JsonObject();
        out.addProperty("action", "map");
        out.addProperty("approximate", true);
        out.addProperty("notice", "Lexical approximation, not a call graph: same-named symbols are merged; import aliases and overloads unresolved. "
                + "refs = occurrences of the name elsewhere in the scanned files; hot lists only carry names with refs > 0. "
                + "Names defined in more than 3 files (types: 12) are treated as generic names and left out of the hot lists. "
                + "orphans = specific names never mentioned elsewhere in the scanned files; entry points invoked from outside (main, handlers) are included. "
                + "Java skeleton: type declarations, modifier-bearing members at any nesting, unmodified members of top-level types; locals and parameters never count. "
                + "SQL names are case-insensitive and keep the last schema-qualified segment. Text is decoded as UTF-8, falling back to GBK, or as UTF-16 when it starts with a BOM; comments/strings excluded.");
        out.addProperty("cache", "miss");
        out.addProperty("truncated", scan.truncated);
        out.addProperty("cancelled", scan.cancelled);
        out.addProperty("complete", !scan.truncated && !scan.cancelled && scan.errors == 0);
        out.addProperty("files_scanned", scan.files);
        out.addProperty("bytes_read", scan.bytes);
        out.addProperty("symbols", definitions);
        out.addProperty("generic_names", generic);
        out.addProperty("skipped", scan.skipped);
        out.addProperty("errors", scan.errors);
        JsonArray langs = new JsonArray();
        for (String language : limits.languages) langs.add(language);
        out.add("languages", langs);
        JsonArray why = new JsonArray();
        for (String reason : scan.reasons) why.add(reason);
        out.add("reasons", why);
        out.add("hot_files", files);
        out.add("hot_symbols", symbols);
        JsonObject orphans = new JsonObject();
        orphans.addProperty("count", orphanCount);
        orphans.add("sample", orphanSample);
        out.add("orphans", orphans);
        return out;
    }

    /** 一个名字是否“有指向性”：词法图谱里同名即合并，所以要先把泛用名字剔掉，否则热点全是 out / args / trim。
     *  同名成员定义在超过 3 个文件里就是泛用名；类型名是骨架，放宽到 12 个文件。 */
    private static final class Signal {
        final Map<String, Set<String>> filesPerName;
        final Map<String, Integer> filesUsing;
        Signal(Map<String, Set<String>> filesPerName, Map<String, Integer> filesUsing) { this.filesPerName = filesPerName; this.filesUsing = filesUsing; }
        boolean type(String kind) { return "class".equals(kind) || "interface".equals(kind) || "enum".equals(kind) || "record".equals(kind); }
        boolean specific(String name, String kind) {
            Set<String> where = filesPerName.get(name);
            if (where == null || where.size() > (type(kind) ? 12 : 3)) return false;
            if (type(kind)) return true;
            Integer files = filesUsing.get(name);
            return files == null || files <= 12 || name.length() >= 10;
        }
    }

    /**
     * 一个文件里的符号定义。为了高信噪比，只认“对外可见的骨架”，不认方法体里的局部变量：
     * Java = 类型声明 + 成员（带修饰符的任何层级都认；不带修饰符的按花括号深度只在顶层类型里认）+ 构造函数；
     * Python = def / class；JS/TS = function / class / type / namespace + export 出来的名字；SQL = CREATE 出来的对象。
     */
    private static List<Def> definitions(Source source, String code) {
        List<Candidate> found = new ArrayList<Candidate>();
        if (source.sql()) {
            Matcher m = SQL_DEF.matcher(code);
            while (m.find()) found.add(new Candidate(m.start(1), m.group(1).toLowerCase(Locale.ROOT), sqlKind(code, m.start(1)), false, false, false));
            return toDefs(source, code, found, false);
        }
        Matcher types = CodeIndexTool.DECL.matcher(code);
        while (types.find()) found.add(new Candidate(types.start(1), types.group(1), typeKind(code, types.start(1)), false, false, true));
        boolean java = source.language.equals("java");
        if (java) {
            javaMembers(code, JAVA_MEMBER_METHOD, "method", found);
            javaMembers(code, JAVA_MEMBER_FIELD, "field", found);
            Matcher ctors = JAVA_CONSTRUCTOR.matcher(code);
            while (ctors.find()) found.add(new Candidate(ctors.start(2), ctors.group(2), "constructor", ctors.group(1) == null, false, false));
        } else if (!source.python()) {
            Matcher exports = JS_EXPORT.matcher(code);
            while (exports.find()) found.add(new Candidate(exports.start(1), exports.group(1), "export", false, false, false));
        }
        return toDefs(source, code, found, java);
    }

    private static void javaMembers(String code, Pattern pattern, String kind, List<Candidate> out) {
        Matcher m = pattern.matcher(code);
        while (m.find()) {
            if (topLevelComma(m.group(3))) continue;   // 枚举常量列表 RED, GREEN, BLUE; 不是字段声明
            out.add(new Candidate(m.start(4), m.group(4), kind, m.group(1).isEmpty() && m.group(2) == null, m.group(1).isEmpty() && m.group(2) != null, false));
        }
    }

    /** 按花括号深度筛掉局部变量，去掉同一位置上的重复（如 @interface 与 interface），顺带算出行号。 */
    private static List<Def> toDefs(Source source, String code, List<Candidate> found, boolean depthRules) {
        found.sort((a, b) -> Integer.compare(a.at, b.at));
        int[] offsets = new int[found.size()];
        for (int i = 0; i < offsets.length; i++) offsets[i] = found.get(i).at;
        int[] depth = depthRules ? depths(code, offsets) : null;
        Set<String> typeNames = new HashSet<String>();
        if (depthRules) for (Candidate c : found) if (c.type) typeNames.add(c.name);
        List<Def> out = new ArrayList<Def>();
        Set<Integer> taken = new HashSet<Integer>();
        int line = 1;
        for (int i = 0, cursor = 0; i < found.size(); i++) {
            Candidate c = found.get(i);
            while (cursor < c.at) if (code.charAt(cursor++) == '\n') line++;
            if (depthRules && depth[i] != 1 && (c.bare || c.localFinal)) continue;   // 不带修饰符的声明只在顶层类型里才是成员
            if ("constructor".equals(c.kind) && typeNames.contains(c.name)) continue; // 构造函数与类型同名：不重复计一个定义
            if (taken.add(c.at)) out.add(new Def(c.name, c.kind, source.path, line));
        }
        return out;
    }

    /** 每个偏移处的花括号深度（掩码后的代码：字符串与注释里的括号已是空格）。偏移升序；顶层类型的直接成员深度为 1。 */
    private static int[] depths(String code, int[] offsets) {
        int[] depth = new int[offsets.length];
        int level = 0;
        for (int i = 0, k = 0; i < code.length() && k < offsets.length; i++) {
            while (k < offsets.length && offsets[k] <= i) depth[k++] = level;
            char c = code.charAt(i);
            if (c == '{') level++; else if (c == '}') level--;
        }
        return depth;
    }

    /** 泛型实参里的逗号（Map<String, Integer>）在尖括号里；顶层的逗号说明这是逗号分隔的多个名字（枚举常量列表）。 */
    private static boolean topLevelComma(String type) {
        int angle = 0;
        for (int i = 0; i < type.length(); i++) {
            char c = type.charAt(i);
            if (c == '<') angle++; else if (c == '>') angle--; else if (c == ',' && angle == 0) return true;
        }
        return false;
    }

    private static String sqlKind(String code, int offset) {
        Matcher keyword = SQL_KEYWORD_BEFORE_NAME.matcher(code.substring(Math.max(0, offset - 80), offset));
        return keyword.find() ? keyword.group(1).toLowerCase(Locale.ROOT).replace(' ', '_') : "object";
    }

    private static String typeKind(String code, int offset) {
        Matcher keyword = TYPE_KEYWORD_BEFORE_NAME.matcher(code.substring(Math.max(0, offset - 80), offset));
        return keyword.find() ? keyword.group(1).toLowerCase(Locale.ROOT) : "symbol";
    }
}
