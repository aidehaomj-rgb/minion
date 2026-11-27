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
import java.util.Comparator;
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
 * 进程内 LRU 的键是“根路径 + 限额 + 每个已读文件的内容哈希”：每次调用都重读文件算哈希，
 * 内容一变键就变，不存在“大小与修改时间都没变但内容变了”的陈旧结果；不落盘。
 */
final class RepoMap {
    private RepoMap() { }

    private static final int KEEP = 4;
    private static final Map<String, String> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(8, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > KEEP; }
            });

    /** 测试用：清空进程内缓存。 */
    static void clearCache() { CACHE.clear(); }
    static int cachedEntries() { synchronized (CACHE) { return CACHE.size(); } }

    private static final Pattern SQL_DEF = Pattern.compile("(?i)\\bCREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:UNIQUE\\s+)?"
            + "(?:MATERIALIZED\\s+VIEW|TABLE|VIEW|INDEX|FUNCTION|PROCEDURE|SEQUENCE|TRIGGER|SCHEMA|DATABASE)"
            + "\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([A-Za-z_][\\w$]*(?:\\.[A-Za-z_][\\w$]*)?)");
    private static final Pattern SQL_COMMENT = Pattern.compile("(?m)--[^\\n]*");
    private static final String ID = "[\\p{L}_$][\\p{L}\\p{N}_$]*";
    private static final Pattern LEADING_FINAL = Pattern.compile("^[;{}\\s]*final\\s");
    /** Java 成员方法：语句起点（行首或 { ; } 之后）+ 一串修饰符 + 返回类型 + 名字 + “(”。构造函数与无修饰符的局部变量都不带修饰符，天然排除。 */
    private static final Pattern JAVA_MEMBER_METHOD = Pattern.compile("(?:^|[;{}])[ \\t\\r\\n]*(?:(?:public|protected|private|static|abstract|synchronized|native|default|final)\\s+)+"
            + "[\\w.<>\\[\\],?]+(?:\\s+[\\w.<>\\[\\],?]+)*\\s+(" + ID + ")\\s*\\(", Pattern.MULTILINE);
    /** Java 成员字段：语句起点 + 一串修饰符 + 类型 + 名字 + “=” 或 “;”。 */
    private static final Pattern JAVA_MEMBER_FIELD = Pattern.compile("(?:^|[;{}])[ \\t\\r\\n]*(?:(?:public|protected|private|static|final|volatile|transient)\\s+)+"
            + "[\\w.<>\\[\\],?]+(?:\\s+[\\w.<>\\[\\],?]+)*\\s+(" + ID + ")\\s*(?:=|;)", Pattern.MULTILINE);
    /** JS/TS 导出的名字：export const/let/var/function/class X。 */
    private static final Pattern JS_EXPORT = Pattern.compile("(?m)^[ \\t]*export\\s+(?:default\\s+)?(?:async\\s+)?(?:const|let|var|function|class)\\s+(" + ID + ")");
    /** 到处都有的短名字：入度没有指向性，不进热点也不进孤儿样本。 */
    private static final Set<String> NOISE = new HashSet<String>(Arrays.asList(
            "main", "run", "get", "set", "add", "put", "apply", "call", "accept", "test", "init", "initialize",
            "toString", "equals", "hashCode", "valueOf", "format", "append", "remove", "iterator", "size", "length",
            "value", "values", "of", "is", "name", "id", "type", "self", "builder", "getText", "info", "warn", "debug", "error",
            "__init__", "constructor", "render", "update", "execute", "close", "read", "write", "create", "build"));
    private static final Set<String> LANGUAGES = new HashSet<String>(Arrays.asList("java", "python", "js", "ts", "sql"));
    private static final String[] SQL_KINDS = {"MATERIALIZED VIEW", "TABLE", "VIEW", "INDEX", "FUNCTION", "PROCEDURE", "SEQUENCE", "TRIGGER", "SCHEMA", "DATABASE"};
    private static final String[] TYPE_KINDS = {"CLASS", "INTERFACE", "ENUM", "RECORD", "DEF", "FUNCTION", "TYPE", "NAMESPACE"};
    private static final Pattern SQL_KEYWORD_BEFORE_NAME = Pattern.compile("(?i)(" + String.join("|", SQL_KINDS) + ")\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[\\w$.]*$");
    private static final Pattern TYPE_KEYWORD_BEFORE_NAME = Pattern.compile("(?i)(" + String.join("|", TYPE_KINDS) + ")\\s+$");

    static ToolResult build(Path base, Path logicalBase, String boundary, Path root, JsonObject args,
                            BooleanSupplier cancellation) throws IOException {
        Limits limits = new Limits(args);
        Scanned scan = readAll(base, logicalBase, boundary, root, limits, cancellation);
        String key = CodeIndexTool.sha256((root + "|" + limits.stamp() + "|" + scan.fingerprint()).getBytes(StandardCharsets.UTF_8));
        String cached;
        synchronized (CACHE) {
            cached = CACHE.get(key);
            if (cached != null) CACHE.put(key, cached);      // 访问序 LRU：刷新新鲜度
        }
        if (cached != null) return ToolResult.success(cached.replace("\"cache\":\"miss\"", "\"cache\":\"hit\""));
        String text = analyze(scan, limits).toString();
        synchronized (CACHE) { CACHE.put(key, text); }
        return ToolResult.success(text);
    }

    /** 上限：默认值取“够用且几秒内出结果”的量级，上限防失控。 */
    private static final class Limits {
        final int maxFiles, maxBytes, maxFileBytes, maxEntries;
        final Set<String> languages;
        Limits(JsonObject args) {
            maxFiles = CodeIndexTool.limit(args, "max_files", 2000, 20000);
            maxBytes = CodeIndexTool.limit(args, "max_bytes", 32 * 1024 * 1024, 128 * 1024 * 1024);
            maxFileBytes = CodeIndexTool.limit(args, "max_file_bytes", 1024 * 1024, 4 * 1024 * 1024);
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
            if (lowerName.matches(".*\\.(ts|tsx)$")) return "ts";
            if (lowerName.matches(".*\\.(js|jsx|mjs|cjs)$")) return "js";
            return null;
        }
    }

    /** 一个已读入内存的源文件：路径、语言、内容哈希、掩码后的代码与换行位置（行号二分用）。 */
    private static final class Source {
        final String path, language;
        final String code;
        int[] newLines;
        Source(String path, String language, String code) { this.path = path; this.language = language; this.code = code; }
        int line(int offset) {
            if (newLines == null) {
                List<Integer> positions = new ArrayList<Integer>();
                for (int i = code.indexOf('\n'); i >= 0; i = code.indexOf('\n', i + 1)) positions.add(i);
                int[] array = new int[positions.size()];
                for (int i = 0; i < array.length; i++) array[i] = positions.get(i);
                newLines = array;
            }
            int at = Arrays.binarySearch(newLines, offset);
            return (at >= 0 ? at : -at - 1) + 1;
        }
    }

    private static final class Scanned {
        final List<Source> sources = new ArrayList<Source>();
        final StringBuilder fingerprint = new StringBuilder();
        int files, bytes, skipped, errors;
        boolean truncated, cancelled;
        final Set<String> reasons = new LinkedHashSet<String>();
        String fingerprint() { return CodeIndexTool.sha256(fingerprint.toString().getBytes(StandardCharsets.UTF_8)); }
    }

    private static Scanned readAll(final Path base, final Path logicalBase, final String boundary, Path root,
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
            boolean allowed(Path p) {
                if (!PathsGuard.inside(boundary, p) || Files.isSymbolicLink(p)) return false;
                Path absolute = p.toAbsolutePath().normalize();
                Path anchor = anchor(absolute);
                if (anchor == null) return false;
                for (Path part : anchor.relativize(absolute))
                    if (CodeIndexTool.SKIP.contains(part.toString().toLowerCase(Locale.ROOT))) return false;
                return true;
            }
            FileVisitResult enter(Path p) {
                if (stop()) return FileVisitResult.TERMINATE;
                if (++entries[0] > 200000) { scan.truncated = true; scan.reasons.add("max_entries"); return FileVisitResult.TERMINATE; }
                return null;
            }
            @Override public FileVisitResult preVisitDirectory(Path p, BasicFileAttributes a) {
                FileVisitResult r = enter(p); if (r != null) return r;
                if (!allowed(p)) { scan.skipped++; return FileVisitResult.SKIP_SUBTREE; }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) throws IOException {
                FileVisitResult r = enter(p); if (r != null) return r;
                if (!a.isRegularFile() || !allowed(p)) { scan.skipped++; return FileVisitResult.CONTINUE; }
                String language = Limits.language(p.getFileName().toString().toLowerCase(Locale.ROOT));
                if (language == null || !limits.languages.contains(language)) return FileVisitResult.CONTINUE;
                if (scan.files >= limits.maxFiles) { scan.truncated = true; scan.reasons.add("max_files"); return FileVisitResult.TERMINATE; }
                if (a.size() > limits.maxFileBytes) { scan.skipped++; scan.truncated = true; scan.reasons.add("max_file_bytes"); return FileVisitResult.CONTINUE; }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] buffer = new byte[8192]; int n;
                    while (true) {
                        if (stop()) return FileVisitResult.TERMINATE;
                        int remaining = Math.min(limits.maxFileBytes - out.size(), limits.maxBytes - scan.bytes);
                        if (remaining == 0) {
                            scan.truncated = true; scan.skipped++;
                            scan.reasons.add(scan.bytes >= limits.maxBytes ? "max_bytes" : "max_file_bytes");
                            return FileVisitResult.CONTINUE;
                        }
                        n = in.read(buffer, 0, Math.min(buffer.length, remaining)); if (n < 0) break;
                        out.write(buffer, 0, n); scan.bytes += n;
                    }
                } catch (IOException e) { scan.errors++; return FileVisitResult.CONTINUE; }
                byte[] data = out.toByteArray();
                for (byte b : data) if (b == 0) { scan.skipped++; return FileVisitResult.CONTINUE; }
                scan.files++;
                Path absolute = p.toAbsolutePath().normalize();
                String path = anchor(absolute).relativize(absolute).toString().replace('\\', '/');
                scan.fingerprint.append(path).append('\n').append(CodeIndexTool.sha256(data)).append('\n');
                String code = CodeIndexTool.mask(new String(data, StandardCharsets.UTF_8), !language.equals("java") && !language.equals("js") && !language.equals("ts"));
                if (language.equals("sql")) code = SQL_COMMENT.matcher(code).replaceAll("");
                scan.sources.add(new Source(path, language, code));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path p, IOException e) {
                FileVisitResult r = enter(p); scan.errors++; return r == null ? FileVisitResult.CONTINUE : r;
            }
        };
        Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), 64, visitor);
        return scan;
    }

    /** 一个符号定义：名字、种类、所在文件、行号。 */
    private static final class Def {
        final String name, kind, file;
        final int line;
        Def(String name, String kind, String file, int line) { this.name = name; this.kind = kind; this.file = file; this.line = line; }
    }

    private static JsonObject analyze(Scanned scan, Limits limits) {
        List<Source> sources = scan.sources;
        Map<String, Integer> occurrences = new HashMap<String, Integer>(1 << 16);
        final Map<String, Integer> filesUsing = new HashMap<String, Integer>(1 << 16);
        List<Def> all = new ArrayList<Def>();
        List<Map<Integer, String[]>> perSource = new ArrayList<Map<Integer, String[]>>(sources.size());
        // 第一遍：每个文件的符号定义（偏移 → 名字、种类），全仓库每个标识符的出现次数，以及它出现在多少个文件里
        for (Source source : sources) {
            String code = source.code;
            Map<Integer, String[]> defs = new LinkedHashMap<Integer, String[]>();
            definitions(source, defs);
            perSource.add(defs);
            Set<String> seenHere = new HashSet<String>();
            Matcher tokens = CodeIndexTool.TOKEN.matcher(code);
            while (tokens.find()) {
                String value = tokens.group();
                if (value.length() > 128) continue;
                if (source.language.equals("sql")) value = value.toLowerCase(Locale.ROOT);
                Integer n = occurrences.get(value);
                occurrences.put(value, n == null ? 1 : n + 1);
                if (seenHere.add(value)) {
                    Integer files = filesUsing.get(value);
                    filesUsing.put(value, files == null ? 1 : files + 1);
                }
            }
        }
        // 定义 → 入度（出现次数减去同名定义的个数）；同名定义只保留第一条作为代表
        Map<String, Integer> refs = new HashMap<String, Integer>();
        Map<String, List<Def>> definitionsByName = new HashMap<String, List<Def>>();
        for (int f = 0; f < sources.size(); f++) {
            Source source = sources.get(f);
            boolean sql = source.language.equals("sql");
            for (Map.Entry<Integer, String[]> e : perSource.get(f).entrySet()) {
                String raw = e.getValue()[0];
                String name = sql ? raw.toLowerCase(Locale.ROOT) : raw;
                Def d = new Def(name, e.getValue()[1], source.path, source.line(e.getKey()));
                all.add(d);
                List<Def> same = definitionsByName.get(name);
                if (same == null) definitionsByName.put(name, same = new ArrayList<Def>());
                same.add(d);
            }
        }
        for (Map.Entry<String, List<Def>> e : definitionsByName.entrySet()) {
            Integer n = occurrences.get(e.getKey());
            refs.put(e.getKey(), Math.max(0, (n == null ? 0 : n) - e.getValue().size()));
        }
        // 一个名字在越多文件里被定义，越说明它是泛用成员名（text / args / path …）而不是这个仓库的骨架：
        // 定义它的文件超过 3 个的名字不进热点，也不计入文件热度。
        Map<String, Set<String>> filesPerName = new HashMap<String, Set<String>>();
        for (Def d : all) {
            Set<String> where = filesPerName.get(d.name);
            if (where == null) filesPerName.put(d.name, where = new HashSet<String>());
            where.add(d.file);
        }
        // 文件热度 = 该文件定义的、有指向性的符号的入度之和（同名只算一次）
        Map<String, Long> fileScore = new HashMap<String, Long>();
        Map<String, Integer> fileSymbols = new HashMap<String, Integer>();
        Map<String, Set<String>> fileNames = new HashMap<String, Set<String>>();
        Map<String, List<Def>> perFile = new LinkedHashMap<String, List<Def>>();
        final Signal signal = new Signal(filesPerName, filesUsing);
        for (Def d : all) {
            Set<String> names = fileNames.get(d.file);
            if (names == null) fileNames.put(d.file, names = new HashSet<String>());
            List<Def> list = perFile.get(d.file);
            if (list == null) perFile.put(d.file, list = new ArrayList<Def>());
            list.add(d);
            if (!names.add(d.name)) continue;
            fileSymbols.put(d.file, (fileSymbols.get(d.file) == null ? 0 : fileSymbols.get(d.file)) + 1);
            if (!signal.specific(d.name, d.kind)) continue;
            fileScore.put(d.file, (fileScore.get(d.file) == null ? 0L : fileScore.get(d.file)) + refs.get(d.name));
        }
        Comparator<Def> byRefs = new Comparator<Def>() {
            public int compare(Def a, Def b) { return Integer.compare(refs.get(b.name), refs.get(a.name)); }
        };
        int generic = 0;
        int orphanCount = 0;
        JsonArray orphanSample = new JsonArray();
        Set<String> sampled = new HashSet<String>();
        for (Map.Entry<String, List<Def>> e : definitionsByName.entrySet()) {
            if (!signal.specific(e.getKey(), e.getValue().get(0).kind)) { generic++; continue; }
            if (refs.get(e.getKey()) != 0 || NOISE.contains(e.getKey()) || e.getKey().length() < 3) continue;
            orphanCount++;
            if (orphanSample.size() < 20 && sampled.add(e.getKey())) orphanSample.add(e.getKey());
        }
        List<Def> hotSymbols = new ArrayList<Def>(all);
        Collections.sort(hotSymbols, new Comparator<Def>() {
            public int compare(Def a, Def b) {
                int byRefs = Integer.compare(refs.get(b.name), refs.get(a.name));
                if (byRefs != 0) return byRefs;
                int byName = a.name.compareTo(b.name);
                return byName != 0 ? byName : a.file.compareTo(b.file);
            }
        });
        JsonArray symbols = new JsonArray();
        Set<String> seenSymbols = new HashSet<String>();
        for (Def d : hotSymbols) {
            if (symbols.size() >= limits.maxEntries) break;
            if (d.name.length() < 3 || NOISE.contains(d.name) || !signal.specific(d.name, d.kind) || !seenSymbols.add(d.name)) continue;
            JsonObject s = new JsonObject();
            s.addProperty("symbol", d.name); s.addProperty("kind", d.kind); s.addProperty("refs", refs.get(d.name));
            s.addProperty("file", d.file); s.addProperty("line", d.line);
            symbols.add(s);
        }
        List<Map.Entry<String, Long>> hotFiles = new ArrayList<Map.Entry<String, Long>>(fileScore.entrySet());
        Collections.sort(hotFiles, new Comparator<Map.Entry<String, Long>>() {
            public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                int byScore = Long.compare(b.getValue(), a.getValue());
                return byScore != 0 ? byScore : a.getKey().compareTo(b.getKey());
            }
        });
        JsonArray files = new JsonArray();
        for (Map.Entry<String, Long> file : hotFiles) {
            if (files.size() >= limits.maxEntries) break;
            JsonObject o = new JsonObject();
            o.addProperty("file", file.getKey());
            o.addProperty("refs", file.getValue());
            o.addProperty("symbols", fileSymbols.get(file.getKey()));
            List<Def> inFile = new ArrayList<Def>(perFile.get(file.getKey()));
            Collections.sort(inFile, byRefs);
            JsonArray top = new JsonArray();
            Set<String> listed = new HashSet<String>();
            for (Def d : inFile) {
                if (top.size() >= 5) break;
                if (!signal.specific(d.name, d.kind) || NOISE.contains(d.name) || !listed.add(d.name)) continue;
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
                + "refs = occurrences of the name elsewhere in the scanned files. Names defined in more than 3 files are treated as generic member names "
                + "and left out of the hot lists. SQL names are case-insensitive. UTF-8 only; comments/strings excluded.");
        out.addProperty("cache", "miss");
        out.addProperty("truncated", scan.truncated);
        out.addProperty("cancelled", scan.cancelled);
        out.addProperty("complete", !scan.truncated && !scan.cancelled && scan.errors == 0);
        out.addProperty("files_scanned", scan.files);
        out.addProperty("bytes_read", scan.bytes);
        out.addProperty("symbols", all.size());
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
     *  定义它的文件超过 3 个，或在超过 12 个文件里出现且名字不到 10 个字符的成员，都算泛用；类型名除外（它们正是骨架）。 */
    private static final class Signal {
        final Map<String, Set<String>> filesPerName;
        final Map<String, Integer> filesUsing;
        Signal(Map<String, Set<String>> filesPerName, Map<String, Integer> filesUsing) { this.filesPerName = filesPerName; this.filesUsing = filesUsing; }
        boolean type(String kind) { return "class".equals(kind) || "interface".equals(kind) || "enum".equals(kind) || "record".equals(kind); }
        boolean specific(String name, String kind) {
            Set<String> where = filesPerName.get(name);
            if (where == null || where.size() > 3) return false;
            if (type(kind)) return true;
            Integer files = filesUsing.get(name);
            return files == null || files <= 12 || name.length() >= 10;
        }
    }

    /**
     * 一个文件里的符号定义（偏移 → {名字, 种类}）。为了高信噪比，只认“对外可见的骨架”，不认方法体里的局部变量：
     * Java = 类型声明 + 带修饰符的成员方法 / 字段（首词是 final 的声明是局部变量，跳过）；
     * Python = def / class；JS/TS = function / class / type / namespace + export 出来的名字；SQL = CREATE 出来的对象。
     */
    private static void definitions(Source source, Map<Integer, String[]> defs) {
        String code = source.code;
        if (source.language.equals("sql")) {
            Matcher m = SQL_DEF.matcher(code);
            while (m.find()) defs.put(m.start(1), new String[] { m.group(1), sqlKind(code, m.start(1)) });
            return;
        }
        Matcher types = CodeIndexTool.DECL.matcher(code);
        while (types.find()) defs.put(types.start(1), new String[] { types.group(1), typeKind(code, types.start(1)) });
        if (source.language.equals("java")) {
            member(code, JAVA_MEMBER_METHOD, "method", defs);
            member(code, JAVA_MEMBER_FIELD, "field", defs);
        } else if (!source.language.equals("python")) {
            collect(code, JS_EXPORT, "export", defs);
        }
    }

    private static void member(String code, Pattern pattern, String kind, Map<Integer, String[]> defs) {
        Matcher m = pattern.matcher(code);
        while (m.find()) {
            if (LEADING_FINAL.matcher(m.group()).find()) continue;   // 首个修饰符是 final：方法体里的局部常量
            if (!defs.containsKey(m.start(1))) defs.put(m.start(1), new String[] { m.group(1), kind });
        }
    }

    private static void collect(String code, Pattern pattern, String kind, Map<Integer, String[]> defs) {
        Matcher m = pattern.matcher(code);
        while (m.find()) if (!defs.containsKey(m.start(1))) defs.put(m.start(1), new String[] { m.group(1), kind });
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
