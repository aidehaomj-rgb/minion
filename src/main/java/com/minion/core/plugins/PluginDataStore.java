package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 插件的数据根（能力补齐 WP16 第 5 条，2026-12-16）：每个插件一个跨版本的目录，放它的运行状态，和只读的版本缓存分开。
 *
 * <p>布局：{@code <程序目录>/.minion/plugins/data/<插件名>/}——{@code cache/} 的兄弟目录。按插件身份（名字——安装记录、
 * 启用清单、用户配置、锁文件都用它当键）隔离，一个插件的所有版本共用一个目录：升级、升级失败保留旧版、回退、卸载都不动它；
 * 安装器的事务只碰 {@code cache/}。目录里有一份宿主写的标记 {@link #MARKER}：数据目录布局的格式版本、第一次发放的时间、
 * 用过它的插件版本（最近的在前，最多 {@link #MAX_VERSIONS} 个——插件自己升级时可以照它认出上一版的数据格式）。
 * 宿主不改写插件自己的文件，也不替插件迁移数据；只在回退（现在装的版本比记过的最高版本老）时提醒一句。</p>
 *
 * <p>发放规则：只有 manifest 写了 {@code "pluginData": true} 的插件才发放（没有一次性默认开启），装载时发
 * （{@link PluginLoader}）。{@link #problem} 只核对、不建任何东西：插件名必须是安全的目录段；数据根和插件目录不能是符号链接；
 * 标记属于别的插件、或者格式比这个宿主认识的新，都不发放；用量超过 {@link #WARN_BYTES} 照发但在健康检查里提醒，
 * 超过 {@link #MAX_BYTES}（或文件多到统计不完）不再发放——清掉之后才恢复。{@link #provision} 才建目录、写标记。</p>
 *
 * <p>插件拿到它的是环境变量 {@link #ENV}（脚本工具、插件 Hook、插件的 stdio MCP 服务，装载时挂上去）。</p>
 *
 * <p>卸载保留数据目录（和用户配置同一个规矩），{@link #purge} 才清。</p>
 */
public final class PluginDataStore {
    /** 交给插件进程的环境变量：它自己的数据目录（绝对路径） */
    public static final String ENV = "MINION_PLUGIN_DATA";
    /** 宿主这边数据目录布局的格式版本：标记里写的比它新就不发放（降级过宿主） */
    static final int FORMAT = 1;
    /** 宿主写在每个插件数据目录里的标记 */
    static final String MARKER = ".minion-plugin-data.json";
    /** 用量超过它：照发，健康检查里提醒 */
    static final long WARN_BYTES = 100L * 1024 * 1024;
    /** 用量超过它：不再发放，直到清掉 */
    static final long MAX_BYTES = 500L * 1024 * 1024;
    /** 统计用量时最多看这么多项；再多就按「统计不完」处理，不再发放 */
    static final int MAX_ENTRIES = 100000;
    /** 标记里最多记多少个用过的版本（最近的在前） */
    static final int MAX_VERSIONS = 20;
    private static final long MAX_MARKER_BYTES = 64 * 1024;

    /** 一个插件数据目录的用量 */
    public static final class Usage {
        public final long bytes;
        public final int files;
        /** 文件多到没统计完（超过 {@link #MAX_ENTRIES}）：字节数只是下界 */
        public final boolean truncated;

        Usage(long bytes, int files, boolean truncated) {
            this.bytes = bytes;
            this.files = files;
            this.truncated = truncated;
        }

        /** 给人看的：{@code 12.3 MiB（34 个文件）} */
        public String text() {
            return describe(bytes) + "（" + files + " 个文件）" + (truncated ? "，文件太多没有统计完" : "");
        }
    }

    /** 一次核对的全部结果（{@link #check}）：只走一遍目录 */
    public static final class Check {
        /** 不能发放的原因（怎么恢复也写在里面）；可以发放 = null */
        public final String problem;
        /** 提醒（回退、超过警戒线），不算不合格；没有 = 空表 */
        public final List<String> notes;

        Check(String problem, List<String> notes) {
            this.problem = problem;
            this.notes = Collections.unmodifiableList(new ArrayList<String>(notes));
        }
    }

    private final Path root;
    private final long warnBytes, maxBytes;
    private final int maxEntries;

    /** 正式装配：数据根是 {@code <程序目录>/.minion/plugins/data}，容量按默认值 */
    public static PluginDataStore create(Path jarDir) {
        return new PluginDataStore(jarDir.resolve(".minion").resolve("plugins").resolve("data"), WARN_BYTES, MAX_BYTES, MAX_ENTRIES);
    }

    /** 数据根在 root，容量按默认值（测试和 CLI 用） */
    public PluginDataStore(Path root) {
        this(root, WARN_BYTES, MAX_BYTES, MAX_ENTRIES);
    }

    /** 容量也可以换（测试用小值） */
    PluginDataStore(Path root, long warnBytes, long maxBytes, int maxEntries) {
        this.root = root.toAbsolutePath().normalize();
        this.warnBytes = warnBytes;
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
    }

    /** 数据根（{@code <程序目录>/.minion/plugins/data}） */
    public Path root() { return root; }

    // ==================== 路径 ====================

    /**
     * 这个插件的数据目录在哪。只校验、不建：名字必须是安全的目录段；数据根、插件目录已存在时不能是符号链接；
     * 解析出来的路径必须落在数据根里。不合格抛 IOException（一句说清是哪一条）
     */
    public Path dir(String plugin) throws IOException {
        if (plugin == null || !plugin.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}") || ".".equals(plugin) || "..".equals(plugin))
            throw new IOException("插件名「" + plugin + "」不能当数据目录的名字（只能是字母、数字、_ . -，字母或数字开头，最长 128）");
        Path pluginDir = root.resolve(plugin).normalize();
        if (!pluginDir.startsWith(root) || pluginDir.equals(root))
            throw new IOException("插件 " + plugin + " 的数据目录越出了数据根: " + pluginDir);
        // 数据根的上一级（plugins）、数据根、插件目录：已存在的哪一层会把写到别处去（符号链接、junction、挂载点）都不发
        Path plugins = root.getParent();
        if (plugins != null) refuseRedirect(plugins, "插件状态目录");
        refuseRedirect(root, "数据根");
        refuseRedirect(pluginDir, "插件 " + plugin + " 的数据目录");
        if (Files.exists(pluginDir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(pluginDir, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("插件 " + plugin + " 的数据目录不是一个目录: " + pluginDir);
        return pluginDir;
    }

    private static void refuseRedirect(Path path, String what) throws IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && redirects(path))
            throw new IOException(what + "是符号链接或重解析点（junction、挂载点之类），不往里写: " + path);
    }

    /**
     * 这个目录是不是「会把写到别处去」的东西：符号链接，或者别的重解析点目录（junction、挂载点）。JDK 8 在 Windows 上不把 junction
     * 当符号链接（isSymbolicLink=false、isDirectory=true），walkFileTree 会跟着它走进去——只有 isOther() 看得出它。
     * 属性读不出来也算（2026-12-17 审计：以前读不出来返回 false——安全检测失败之后放行）；路径不存在 = 没有东西可以重定向，返回 false
     */
    static boolean redirects(Path dir) {
        return redirects(dir, () -> {
            try { return Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (IOException unreadable) { throw new java.io.UncheckedIOException(unreadable); }
        });
    }

    /** 同上；属性由调用方给（遍历时用已经读到的），读不出来抛异常就算重定向 */
    static boolean redirects(Path dir, java.util.function.Supplier<BasicFileAttributes> attributes) {
        if (Files.isSymbolicLink(dir)) return true;
        try {
            return attributes.get().isOther();
        } catch (RuntimeException unreadable) {
            if (unreadable instanceof java.io.UncheckedIOException
                    && ((java.io.UncheckedIOException) unreadable).getCause() instanceof NoSuchFileException) return false;
            return true;
        }
    }

    /** 核对和真正动手之间留给测试的钩子：模拟「刚核对完、目录就被换成指向别处的链接」；正式运行时是 null */
    static volatile Runnable betweenCheckAndAction;

    // ==================== 核对 ====================

    /**
     * 现在能不能把这个插件的数据目录交给它，顺带的提醒是什么。只核对、不建任何东西——装载和健康检查每个声明了数据目录的插件
     * 都过一遍这一条，不合格的整包不装载。installedVersion = 现在装的插件版本（不知道给 null）
     */
    public Check check(String plugin, String installedVersion) {
        List<String> notes = new ArrayList<String>();
        try {
            Path dir = dir(plugin);
            JsonObject marker = readMarker(dir);
            if (marker != null) {
                String owner = text(marker, "plugin");
                if (!plugin.equals(owner))
                    return new Check("数据目录里的标记属于插件「" + owner + "」，不是 " + plugin
                            + "（目录被拷贝或改名了：改回去，或 /plugin data purge 清掉它）", notes);
                int format = integer(marker, "format", FORMAT);
                if (format > FORMAT)
                    return new Check("数据目录的格式（" + format + "）比这个 minion 认识的（" + FORMAT
                            + "）新：它被更新的版本用过，换回旧版之前先备份，再 /plugin data purge 清掉它", notes);
                if (installedVersion != null && !installedVersion.isEmpty()) {
                    String newest = highest(versions(marker));
                    if (newest != null && PluginVersion.compare(installedVersion, newest) < 0)
                        notes.add("回退：数据目录曾被插件 " + newest + " 用过，现在装的是 " + installedVersion
                                + "——新版写的数据旧版不一定读得懂，出问题就 /plugin data purge 清掉它");
                }
            }
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return new Check(null, notes);
            Usage usage = usageOf(dir);
            if (usage.truncated)
                return new Check("数据目录里的文件超过 " + maxEntries + " 个，统计不完：按超过上限处理，不再发放——清理之后才恢复", notes);
            if (usage.bytes > maxBytes)
                return new Check("数据目录 " + describe(usage.bytes) + "，超过上限 " + describe(maxBytes)
                        + "，不再发放——清理之后才恢复（/plugin data purge 可以整个清掉）", notes);
            if (usage.bytes > warnBytes)
                notes.add("数据目录 " + describe(usage.bytes) + "，超过警戒线 " + describe(warnBytes) + "（上限 " + describe(maxBytes)
                        + "）——不需要的清理一下，/plugin data purge 可以整个清掉");
            return new Check(null, notes);
        } catch (IOException | RuntimeException bad) {
            return new Check(bad.getMessage() == null ? bad.toString() : bad.getMessage(), Collections.<String>emptyList());
        }
    }

    /** {@link #check} 的不合格原因：能发放 = null；不能 = 一句原因（怎么恢复也写在里面） */
    public String problem(String plugin) {
        return check(plugin, null).problem;
    }

    /** {@link #check} 的提醒（回退、超过警戒线）；不算不合格 */
    public List<String> notes(String plugin, String installedVersion) {
        return check(plugin, installedVersion).notes;
    }

    /** 记过的版本里最高的一个（认不出的版本号跳过）；一个都没有 = null */
    private static String highest(JsonArray versions) {
        String newest = null;
        for (JsonElement e : versions) {
            String candidate = e.isJsonPrimitive() ? e.getAsString() : null;
            if (candidate == null || !PluginVersion.valid(candidate)) continue;
            if (newest == null || PluginVersion.compare(candidate, newest) > 0) newest = candidate;
        }
        return newest;
    }

    // ==================== 发放 ====================

    /**
     * 把数据目录交给插件用：先按 {@link #check} 核对，合格才建目录、写标记、记下这个插件版本。
     * 不合格抛 IOException（那句原因）。返回数据目录的绝对路径
     */
    public synchronized Path provision(String plugin, String version) throws IOException {
        String problem = check(plugin, null).problem;
        if (problem != null) throw new IOException("插件 " + plugin + " 的数据目录不可用：" + problem);
        Path dir = dir(plugin);
        Runnable hook = betweenCheckAndAction;
        if (hook != null) hook.run();
        Files.createDirectories(dir);
        JsonObject marker = readMarker(dir);
        boolean changed = marker == null;
        if (marker == null) {
            marker = new JsonObject();
            marker.addProperty("plugin", plugin);
            marker.addProperty("format", FORMAT);
            marker.addProperty("created", java.time.ZonedDateTime.now().toString());
            marker.add("versions", new JsonArray());
        }
        JsonArray versions = versions(marker);
        boolean known = false;
        for (JsonElement e : versions) if (e.isJsonPrimitive() && e.getAsString().equals(version)) known = true;
        if (!known && version != null && !version.isEmpty()) {
            JsonArray kept = new JsonArray();
            kept.add(version);
            for (int i = 0; i < versions.size() && kept.size() < MAX_VERSIONS; i++) kept.add(versions.get(i));
            marker.add("versions", kept);
            changed = true;
        }
        if (changed) {
            // 核对之后、真正写之前目录可能已被换成指向别处的链接（2026-12-17 审计）：写标记之前把路径再核一遍，紧挨着写
            dir(plugin);
            AtomicFiles.writeBytes(dir.resolve(MARKER), (marker.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return dir;
    }

    /** 这个插件的数据目录用了多少；没有目录 = 0 */
    public Usage usage(String plugin) throws IOException {
        Path dir = dir(plugin);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return new Usage(0, 0, false);
        return usageOf(dir);
    }

    /** 目录里全部文件的字节数与个数；超过 maxEntries 项就停下，按统计不完处理 */
    private Usage usageOf(Path dir) throws IOException {
        final long[] bytes = {0};
        final int[] files = {0};
        final boolean[] truncated = {false};
        Files.walkFileTree(dir, Collections.<java.nio.file.FileVisitOption>emptySet(), Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                // 目录里藏着指向别处的链接（junction 之类）：不进去，它背后的东西不是这个目录的（属性用遍历刚读到的）
                return redirects(d, () -> attrs) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                // 不跟着符号链接走：链接本身不算地方，它指向的东西不是这个目录的
                files[0]++;
                if (!attrs.isSymbolicLink()) bytes[0] += attrs.size();
                if (files[0] > maxEntries) { truncated[0] = true; return FileVisitResult.TERMINATE; }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException e) {
                return FileVisitResult.CONTINUE;   // 读不了的那一项不算，剩下的照旧统计
            }
        });
        return new Usage(bytes[0], files[0], truncated[0]);
    }

    /** 标记文件的内容给插件 / 命令看；还没有数据目录或标记 = null。标记有问题抛 IOException */
    public JsonObject marker(String plugin) throws IOException {
        return readMarker(dir(plugin));
    }

    /** 标记文件的内容；还没有 = null。是符号链接、超过 64 KB、读不出来、不是 JSON 对象都按 IOException 报出去（不当作「没有」放过去） */
    private static JsonObject readMarker(Path dir) throws IOException {
        Path file = dir.resolve(MARKER);
        if (Files.isSymbolicLink(file)) throw new IOException("数据目录的标记是符号链接: " + file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (Files.size(file) > MAX_MARKER_BYTES) throw new IOException("数据目录的标记超过 64 KB: " + file);
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        } catch (IOException broken) {
            throw broken;
        } catch (RuntimeException notJson) {
            throw new IOException("数据目录的标记不是合法的 JSON: " + file);
        }
        if (!parsed.isJsonObject()) throw new IOException("数据目录的标记不是 JSON 对象: " + file);
        return parsed.getAsJsonObject();
    }

    // ==================== 清除 ====================

    /** 删掉这个插件的数据目录（只删它自己的；符号链接只删链接本身）。返回「原来有没有」 */
    public synchronized boolean purge(String plugin) throws IOException {
        Path dir = dir(plugin);
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return false;
        Runnable hook = betweenCheckAndAction;
        if (hook != null) hook.run();
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) throws IOException {
                // 刚核对过、开始遍历之前，目录本身可能已被换成指向别处的链接（2026-12-17 审计）：顶层目录刚读到的属性就是链接的 → 不清除。
                // 里面藏着的链接（junction 之类）重新读一遍属性再定：只删链接本身，绝不进去删它背后的东西
                boolean elsewhere = d.equals(dir) ? redirects(d, () -> attrs) : redirects(d);
                if (elsewhere) {
                    if (d.equals(dir))
                        throw new IOException("插件 " + plugin + " 的数据目录在清除前变成了符号链接或重解析点，不清除: " + dir);
                    Files.delete(d);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                if (e != null) throw e;
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
        return true;
    }

    // ==================== 清单 ====================

    /** 有数据目录的插件名（按名字排序；卸载了的插件留下的也在）；数据根还没有 = 空表 */
    public List<String> names() {
        List<String> out = new ArrayList<String>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || redirects(root)) return out;
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path p : stream)
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !redirects(p)) out.add(p.getFileName().toString());
        } catch (IOException | RuntimeException unreadable) {
            return out;
        }
        java.util.Collections.sort(out);
        return out;
    }

    // ==================== 给人看的（/plugin data、minion plugin data 共用） ====================

    /** {@code /plugin data}、{@code minion plugin data} 的清单：每个有数据目录的插件一行（卸载了的留下的也在） */
    public String listing(java.util.Set<String> installed) {
        List<String> names = names();
        if (names.isEmpty())
            return "插件的数据目录（" + root + "）：没有。插件在 manifest 里写 \"pluginData\": true 并装载之后才会有";
        StringBuilder out = new StringBuilder("插件的数据目录（").append(root).append("）");
        for (String name : names) {
            try {
                out.append(String.format("%n  ")).append(row(name, installed.contains(name)));
            } catch (IOException unreadable) {
                out.append(String.format("%n  %-20s %s", name, "读不了：" + unreadable.getMessage()));
            }
        }
        return out.toString();
    }

    private String row(String name, boolean installed) throws IOException {
        Check check = check(name, null);
        String state = check.problem == null ? "可用" : "不可用：" + check.problem;
        String notes = check.notes.isEmpty() ? "" : "；" + String.join("；", check.notes);
        return String.format(java.util.Locale.ROOT, "%-20s %-8s %s；%s%s", name, installed ? "已安装" : "未安装",
                usage(name).text(), state, notes);
    }

    /**
     * {@code /plugin data show <插件名>}、{@code minion plugin data show <插件名>} 的那一段：在哪、用了多少、能不能用、
     * 标记里记着什么（用过的版本）、提醒。没有数据目录时说明可能的原因
     */
    public String detail(String plugin, boolean installed) throws IOException {
        JsonObject marker = marker(plugin);
        Path dir = dir(plugin);
        if (marker == null && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
            return "插件 " + plugin + " 没有数据目录（它没有在 manifest 里写 \"pluginData\": true，或者装载时没能发放）";
        Check check = check(plugin, null);
        StringBuilder out = new StringBuilder("插件 ").append(plugin).append(installed ? "" : "（未安装，这是卸载留下的）")
                .append(" 的数据目录：").append(dir).append(String.format("%n  用量：")).append(usage(plugin).text())
                .append("；").append(check.problem == null ? "现在可用" : "不可用：" + check.problem);
        if (marker != null) {
            out.append(String.format("%n  标记：布局格式 ")).append(integer(marker, "format", 0))
                    .append("；第一次发放 ").append(text(marker, "created").isEmpty() ? "（没记）" : text(marker, "created"));
            JsonArray used = versions(marker);
            List<String> shown = new ArrayList<String>();
            for (JsonElement e : used) if (e.isJsonPrimitive()) shown.add(e.getAsString());
            out.append("；用过的插件版本 ").append(shown.isEmpty() ? "（没记）" : String.join("、", shown));
        }
        for (String note : check.notes) out.append(String.format("%n  提醒：")).append(note);
        return out.append(String.format("%n  插件的脚本工具、Hook、stdio MCP 服务经环境变量 %s 拿到它；升级 / 回退 / 卸载都保留，", ENV))
                .append("/plugin data purge ").append(plugin).append(" 清掉").toString();
    }

    /** {@link #purge} 删掉了之后给人看的那一句 */
    public String purgedMessage(String plugin) throws IOException {
        return "已清除插件 " + plugin + " 的数据目录（" + dir(plugin) + "）";
    }

    /** {@link #purge} 发现本来就没有时给人看的那一句 */
    public static String nothingToPurge(String plugin) {
        return "插件 " + plugin + " 本来就没有数据目录";
    }

    // ==================== 小工具 ====================

    private static JsonArray versions(JsonObject marker) {
        return marker.has("versions") && marker.get("versions").isJsonArray() ? marker.getAsJsonArray("versions") : new JsonArray();
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static int integer(JsonObject o, String key, int fallback) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive()) return fallback;
        try { return o.get(key).getAsInt(); } catch (RuntimeException notNumber) { return fallback; }
    }

    /** 给人看的大小：B / KiB / MiB */
    static String describe(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0));
    }
}
