package com.minion.core.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 配置事实扫描（2026-12-13 WP1）：代码里读取配置键的地方、出厂模板、离线预设、开关目录、环境变量映射，
 * 扫成一份事实给 {@link ConfigFactTableTest} 做漂移检查，也给配置事实表文档出数据。
 *
 * <p>只认字面量：取值器里的 {@code get("键", "回落")} 与包了一层的 {@code longOf / clampInt / clampLong /
 * positiveBudget}，以及其它类里 {@code config.get("键")} 这种带接收者的读取。按键名拼出来的动态读取
 * （{@code lsp.servers.*}、{@code cost.price.*}）记为「按前缀读取」。
 *
 * <p>「读了」不等于「生效」：取值器定义了却没人调用、开关只在目录里登记而没人读，都算没有消费方
 * （{@link Facts#consumed}）。这是文本扫描不是语法分析：新写法扫不到时漂移检查会少一条约束，不会误报。
 */
public final class ConfigFactScanner {
    private ConfigFactScanner() { }

    /** 回落值不是字面量（表达式，或 get 没给回落） */
    public static final String EXPRESSION = "<expr>";

    public static final class Read {
        public final String key;
        public final String fallback;
        public final String where;
        /** 读它的 Config 取值器名（只在这一个文件里有） */
        public final String accessor;
        Read(String key, String fallback, String where, String accessor) {
            this.key = key;
            this.fallback = fallback;
            this.where = where;
            this.accessor = accessor;
        }
        public boolean literal() { return !EXPRESSION.equals(fallback); }
    }

    public static final class Facts {
        public static final String ACCESSORS = "Config.java";
        /** 只是登记表、本身不消费配置的文件：事实以它们为准，但「有人读这个键」不能由它们证明 */
        public static final String[] REGISTRIES = {"Config.java", "FeatureFlags.java", "SettingsChain.java", "EnvMapping.java",
                "UnwiredFlagCatalog.java", "FeatureWiringStatusCatalog.java"};

        /** 键 → 读取处（按位置排序） */
        public final Map<String, List<Read>> reads = new TreeMap<String, List<Read>>();
        /** 出厂模板 src/resource/config.properties */
        public final Map<String, String> template = new LinkedHashMap<String, String>();
        /** 离线预设 src/resource/replica-offline.properties */
        public final Map<String, String> preset = new LinkedHashMap<String, String>();
        /** 配置键 → 环境变量名 */
        public final Map<String, String> env = new LinkedHashMap<String, String>();
        public final Map<String, FeatureFlags.Flag> catalog = new LinkedHashMap<String, FeatureFlags.Flag>();
        /** 按前缀读取的前缀（以点结尾） */
        public final TreeSet<String> prefixReads = new TreeSet<String>();
        /** 取值器名 → 取值器声明之外的调用次数 */
        final Map<String, Integer> accessorCalls = new TreeMap<String, Integer>();
        /** 登记表之外的主代码（去注释）：查「键的字面量有没有出现在别处」 */
        String consumersText = "";
        public final List<String> scannedFiles = new ArrayList<String>();

        public boolean read(String key) { return reads.containsKey(key); }

        /** 取值器（Config.java）里的字面量回落值；没有 = null */
        public String accessorFallback(String key) {
            List<Read> list = reads.get(key);
            if (list == null) return null;
            for (Read r : list) if (ACCESSORS.equals(r.where.split(":")[0]) && r.literal()) return r.fallback;
            return null;
        }

        public boolean prefixConsumed(String key) {
            for (String prefix : prefixReads) if (key.startsWith(prefix)) return true;
            return false;
        }

        /**
         * 有没有消费方：别的类直接 get；取值器在声明之外被调用过；键的字面量出现在登记表之外的代码里
         * （{@code flags.enabled("键")}、规则库自己解析等）；或按前缀读取。
         */
        public boolean consumed(String key) {
            if (prefixConsumed(key)) return true;
            List<Read> list = reads.get(key);
            if (list != null) for (Read r : list)
                if (!ACCESSORS.equals(r.where.split(":")[0])) return true;
            if (list != null) for (Read r : list)
                if (r.accessor != null && accessorCalls.getOrDefault(r.accessor, 0) > 0) return true;
            return consumersText.contains("\"" + key + "\"");
        }

        public TreeSet<String> allKeys() {
            TreeSet<String> out = new TreeSet<String>();
            out.addAll(reads.keySet());
            out.addAll(template.keySet());
            out.addAll(catalog.keySet());
            return out;
        }

        /** 读取处：类名:行号，去重，最多 4 处 */
        public String readers(String key) {
            List<String> out = new ArrayList<String>();
            for (Read r : reads.getOrDefault(key, java.util.Collections.<Read>emptyList()))
                if (!out.contains(r.where)) out.add(r.where);
            if (out.size() > 4) return String.join(", ", out.subList(0, 4)) + " …";
            return String.join(", ", out);
        }
    }

    private static final Pattern GET = Pattern.compile(
            "(?<![\\w.])get\\(\\s*\"([^\"]+)\"\\s*(?:,\\s*(\"(?:[^\"\\\\]|\\\\.)*\"|[^),]+))?");
    private static final Pattern QUALIFIED = Pattern.compile(
            "\\b(?:config|cfg|c)\\.get\\(\\s*\"([^\"]+)\"(?:\\s*,\\s*(\"(?:[^\"\\\\]|\\\\.)*\"|[^),]+))?(?=\\s*[),+])");
    private static final Pattern WRAP = Pattern.compile(
            "\\b(?:longOf|clampInt|clampLong)\\(\\s*\"([^\"]+)\"\\s*,\\s*(\"[^\"]*\"|\\d+)");
    private static final Pattern POSITIVE = Pattern.compile("\\bpositiveBudget\\(\\s*\"([^\"]+)\"\\s*,\\s*(\\d+)");
    private static final Pattern METHOD = Pattern.compile(
            "\\bpublic\\s+(?:static\\s+)?[\\w<>\\[\\],.? ]+?\\s+(\\w+)\\s*\\([^;{}]*?\\)\\s*(?:throws\\s+[\\w,\\s]+)?\\s*\\{");

    /** 从测试的工作目录找仓库根（含 src/main/java 的那一层） */
    public static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath().normalize();
        for (int up = 0; up < 4 && dir != null; up++) {
            if (Files.isDirectory(dir.resolve("src").resolve("main").resolve("java"))) return dir;
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到仓库根（src/main/java）: " + Paths.get("").toAbsolutePath());
    }

    public static Facts scan(Path repoRoot) throws IOException {
        final Facts facts = new Facts();
        for (FeatureFlags.Flag flag : FeatureFlags.catalog()) facts.catalog.put(flag.key, flag);
        facts.env.putAll(EnvMapping.table());
        loadProperties(repoRoot.resolve("src/resource/config.properties"), facts.template);
        loadProperties(repoRoot.resolve("src/resource/replica-offline.properties"), facts.preset);

        final Path sourceRoot = repoRoot.resolve("src/main/java");
        final Map<String, String> sources = new LinkedHashMap<String, String>();
        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!file.toString().endsWith(".java")) return FileVisitResult.CONTINUE;
                String name = sourceRoot.relativize(file).toString().replace('\\', '/');
                sources.put(name, stripComments(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)));
                return FileVisitResult.CONTINUE;
            }
        });

        // 取值器的调用次数：全库主代码里「名字(」出现的次数减去声明本身
        String everywhere = String.join("\n", sources.values());
        String accessors = sources.get("com/minion/core/config/Config.java");
        List<int[]> declarations = new ArrayList<int[]>();     // {start, end}
        List<String> declarationNames = new ArrayList<String>();
        Matcher m = METHOD.matcher(accessors);
        while (m.find()) {
            declarations.add(new int[]{m.start(), m.end()});
            declarationNames.add(m.group(1));
        }

        for (Map.Entry<String, String> source : sources.entrySet()) {
            String name = source.getKey(), text = source.getValue();
            boolean inConfigPackage = name.startsWith("com/minion/core/config/");
            boolean registry = inConfigPackage && name.endsWith("/Config.java") == false
                    && isRegistry(name);
            // 只看拿得到配置的文件：config 包里的，或引用了 Config / FeatureFlags 门面的（如 ReadWriteToolScheduler 经 FeatureFlags 读键）
            if (inConfigPackage || text.contains("core.config.Config") || text.contains("core.config.FeatureFlags")) facts.scannedFiles.add(name);
            else continue;
            if (name.endsWith("core/config/Config.java")) {
                Matcher g = GET.matcher(text);
                while (g.find())
                    add(facts, g.group(1), fallback(g.group(2)), Facts.ACCESSORS + ":" + lineOf(text, g.start()),
                            enclosing(declarations, declarationNames, g.start()));
                Matcher w = WRAP.matcher(text);
                while (w.find())
                    add(facts, w.group(1), unquoteOrNumber(w.group(2)), Facts.ACCESSORS + ":" + lineOf(text, w.start()),
                            enclosing(declarations, declarationNames, w.start()));
                Matcher p = POSITIVE.matcher(text);
                while (p.find())
                    add(facts, p.group(1), p.group(2), Facts.ACCESSORS + ":" + lineOf(text, p.start()),
                            enclosing(declarations, declarationNames, p.start()));
            } else {
                Matcher q = QUALIFIED.matcher(text);
                while (q.find())
                    add(facts, q.group(1), fallback(q.group(2)), simpleName(name) + ":" + lineOf(text, q.start()), null);
            }
            if (!registry && !name.endsWith("core/config/Config.java"))
                facts.consumersText += "\n" + text;   // 登记表与取值器之外：这里出现的键才算有人消费
        }
        for (Read read : allReads(facts)) {
            if (read.accessor == null || facts.accessorCalls.containsKey(read.accessor)) continue;
            Matcher calls = Pattern.compile("\\b" + Pattern.quote(read.accessor) + "\\s*\\(").matcher(everywhere);
            int count = 0;
            while (calls.find()) count++;
            facts.accessorCalls.put(read.accessor, Math.max(0, count - 1));
        }
        return facts;
    }

    private static boolean isRegistry(String name) {
        for (String registry : Facts.REGISTRIES) if (name.endsWith("/" + registry)) return true;
        return false;
    }

    private static String fallback(String raw) {
        return raw != null && raw.startsWith("\"") ? unquoteOrNumber(raw) : EXPRESSION;
    }

    private static String unquoteOrNumber(String literal) {
        return literal.startsWith("\"") ? unquote(literal) : literal;
    }

    /** 离这个读取最近、且在它前面的那个方法声明的名字（读它的取值器）；找不到 = null */
    private static String enclosing(List<int[]> spans, List<String> names, int offset) {
        for (int i = spans.size() - 1; i >= 0; i--)
            if (spans.get(i)[0] < offset) return names.get(i);
        return null;
    }

    private static List<Read> allReads(Facts facts) {
        List<Read> out = new ArrayList<Read>();
        for (List<Read> list : facts.reads.values()) out.addAll(list);
        return out;
    }

    private static String simpleName(String name) {
        return name.substring(name.lastIndexOf('/') + 1);
    }

    private static void add(Facts facts, String key, String fallback, String where, String accessor) {
        if (key.endsWith(".")) { facts.prefixReads.add(key); return; }
        List<Read> list = facts.reads.get(key);
        if (list == null) { list = new ArrayList<Read>(); facts.reads.put(key, list); }
        for (Read r : list) if (r.where.equals(where)) return;
        list.add(new Read(key, fallback, where, accessor));
    }

    static String unquote(String literal) {
        String body = literal.substring(1, literal.length() - 1);
        StringBuilder sb = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\' && i + 1 < body.length()) { sb.append(body.charAt(++i)); continue; }
            sb.append(c);
        }
        return sb.toString();
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) if (text.charAt(i) == '\n') line++;
        return line;
    }

    /** 去掉注释：字符串字面量原样保留，换行与字符位置都不变（行号还对得上） */
    static String stripComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        boolean inString = false, inBlock = false, inLine = false;
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i), n = i + 1 < src.length() ? src.charAt(i + 1) : '\0';
            if (inLine) {
                if (c == '\n') { inLine = false; out.append(c); } else out.append(' ');
            } else if (inBlock) {
                if (c == '*' && n == '/') { inBlock = false; out.append("  "); i++; }
                else out.append(c == '\n' ? '\n' : ' ');
            } else if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < src.length()) out.append(src.charAt(++i));
                else if (c == '"') inString = false;
            } else if (c == '"') { inString = true; out.append(c); }
            else if (c == '/' && n == '/') { inLine = true; out.append("  "); i++; }
            else if (c == '/' && n == '*') { inBlock = true; out.append("  "); i++; }
            else out.append(c);
        }
        return out.toString();
    }

    /** properties 文件：# 开头是注释；等号两侧的空白不算；值里的反斜杠转义不处理（配置值里没有用到） */
    static void loadProperties(Path file, Map<String, String> out) throws IOException {
        for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            out.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
    }

    // ==================== 事实表文档 ====================

    /**
     * 配置事实表（Markdown）。数值全部来自扫描；备注来自登记表（已知分歧、只在代码里、外部消费、未接线）。
     * 「消费方」一列：有 = 别处读了或取值器被调用；没有 = 设了不生效。
     */
    public static String render(Facts facts, Map<String, String> notes) {
        StringBuilder sb = new StringBuilder();
        sb.append("| 键 | 出厂模板 | 离线预设 | 代码回落 | 开关目录（默认 · 生效范围） | 环境变量 | 读取入口 | 消费方 | 备注 |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|\n");
        for (String key : facts.allKeys()) {
            String template = facts.template.get(key), preset = facts.preset.get(key);
            String fallback = facts.accessorFallback(key), env = facts.env.get(key);
            FeatureFlags.Flag flag = facts.catalog.get(key);
            String readers = facts.readers(key);
            sb.append("| `").append(key).append("` | ")
                    .append(template == null ? "—" : "`" + template + "`").append(" | ")
                    .append(preset == null ? "—" : "`" + preset + "`").append(" | ")
                    .append(fallback == null ? (facts.read(key) ? "非字面量" : "—") : "`" + fallback + "`").append(" | ")
                    .append(flag == null ? "—" : "`" + flag.legacyDefault + "` · " + flag.scope
                            + (flag.securityException ? " · 安全例外" : "")).append(" | ")
                    .append(env == null ? "—" : "`" + env + "`").append(" | ")
                    .append(readers.isEmpty() ? (facts.prefixConsumed(key) ? "按前缀读取" : "—") : readers).append(" | ")
                    .append(facts.consumed(key) ? "有" : "**没有**").append(" | ")
                    .append(notes.getOrDefault(key, "")).append(" |\n");
        }
        return sb.toString();
    }
}
