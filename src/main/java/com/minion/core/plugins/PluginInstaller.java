package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;

/**
 * 本地／内网插件安装器。版本目录隔离；先校验并写暂存目录，再原子替换元数据，
 * 任一步失败均保留旧版本。不会在依赖解析或安装过程中访问互联网。
 */
public final class PluginInstaller {

    public static final class Installed {
        public final String name, market, version;
        public final boolean enabled;
        public final Path cacheDir;

        Installed(String name, String market, String version, boolean enabled, Path cacheDir) {
            this.name = name;
            this.market = market;
            this.version = version;
            this.enabled = enabled;
            this.cacheDir = cacheDir;
        }
    }

    /** 单个插件的只读健康报告；healthy=false 时插件不应被视为可可靠使用。 */
    public static final class Health {
        public final String name;
        public final String version;
        public final boolean enabled;
        public final List<String> issues;

        Health(String name, String version, boolean enabled, List<String> issues) {
            this.name = name;
            this.version = version;
            this.enabled = enabled;
            this.issues = java.util.Collections.unmodifiableList(new ArrayList<String>(issues));
        }

        public boolean healthy() { return issues.isEmpty(); }

        public String text() {
            return name + "@" + version + " [" + (enabled ? "启用" : "停用") + "] "
                    + (healthy() ? "健康" : "异常：" + String.join("；", issues));
        }
    }

    private final Path cacheRoot;
    private final Path installedFile;
    private final PluginMarketplace market;
    /** 企业离线验签的受信公钥目录：<jarDir>/.minion/trusted-keys */
    private final Path trustedKeysDir;
    /** plugins.requireSignature：true = 没有受信公钥签名的包一律不装、不装载 */
    private final boolean requireSignature;
    /** 压缩包条目名既没打 UTF-8 标记、又解不出 UTF-8 时（Win7 资源管理器压的包用系统代码页）退回的字符集 */
    private Charset archiveFallbackCharset = Charset.defaultCharset();
    /** 最近一次装成功的插件名（离线包导入后调用方据此重载、请求批准） */
    private String lastInstalled;

    /** 离线包导入进缓存时登记的来源名 */
    static final String ARCHIVE_MARKET = "zip";
    static final long MAX_ARCHIVE_BYTES = 256L * 1024 * 1024;
    static final long MAX_ARCHIVE_TOTAL_BYTES = 256L * 1024 * 1024;
    static final long MAX_ARCHIVE_ENTRY_BYTES = 64L * 1024 * 1024;
    static final int MAX_ARCHIVE_FILES = 4096;

    public PluginInstaller(Path jarDir, PluginMarketplace market) {
        this(jarDir, market, false);
    }

    public PluginInstaller(Path jarDir, PluginMarketplace market, boolean requireSignature) {
        Path plugins = jarDir.resolve(".minion").resolve("plugins");
        this.cacheRoot = plugins.resolve("cache");
        this.installedFile = plugins.resolve("installed_plugins.json");
        this.market = market;
        this.trustedKeysDir = jarDir.resolve(".minion").resolve("trusted-keys");
        this.requireSignature = requireSignature;
    }

    public Path cacheRoot() { return cacheRoot; }
    public Path trustedKeysDir() { return trustedKeysDir; }
    public boolean requireSignature() { return requireSignature; }

    /** 最近一次装成功的插件名（离线包导入时命令里给的是文件路径，调用方从这里拿插件名）；没装过 = null */
    public String lastInstalled() { return lastInstalled; }

    /** 压缩包条目名的备用字符集（默认系统代码页；测试显式指定，不依赖跑测试的机器） */
    void archiveFallbackCharset(Charset charset) { this.archiveFallbackCharset = charset; }

    public List<Installed> installed() {
        List<Installed> out = new ArrayList<Installed>();
        try {
            if (!Files.isRegularFile(installedFile)) return out;
            JsonElement parsed = JsonParser.parseString(
                    new String(Files.readAllBytes(installedFile), StandardCharsets.UTF_8));
            if (!parsed.isJsonArray()) return out;
            for (JsonElement e : parsed.getAsJsonArray()) {
                if (!e.isJsonObject()) continue;
                JsonObject o = e.getAsJsonObject();
                String name = primitive(o, "name");
                String ver = primitive(o, "version") == null ? "?" : primitive(o, "version");
                String mk = primitive(o, "market") == null ? "local" : primitive(o, "market");
                String dir = primitive(o, "dir");
                if (name == null || dir == null) continue;
                out.add(new Installed(name, mk, ver, enabledNames().contains(name), java.nio.file.Paths.get(dir)));
            }
        } catch (Exception ignored) {
            // health() 会对无法解析的元数据给出显式异常，而不是“没有插件”的健康假象。
        }
        return out;
    }

    public List<Health> health() {
        List<Health> reports = new ArrayList<Health>();
        try {
            if (Files.isRegularFile(installedFile)) {
                JsonElement parsed = JsonParser.parseString(new String(Files.readAllBytes(installedFile), StandardCharsets.UTF_8));
                if (!parsed.isJsonArray()) throw new IOException("installed_plugins.json 不是数组");
            }
        } catch (Exception e) {
            reports.add(new Health("<metadata>", "?", false,
                    java.util.Collections.singletonList("插件元数据不可读: " + e.getMessage())));
            return reports;
        }
        for (Installed installed : installed()) reports.add(inspect(installed));
        return reports;
    }

    public Health health(String pluginName) {
        for (Installed installed : installed()) if (installed.name.equals(pluginName)) return inspect(installed);
        return new Health(pluginName, "?", false, java.util.Collections.singletonList("未安装"));
    }

    private Health inspect(Installed installed) {
        List<String> issues = new ArrayList<String>();
        try {
            Path root = installed.cacheDir.toAbsolutePath().normalize();
            if (!root.startsWith(cacheRoot.toAbsolutePath().normalize()))
                issues.add("缓存目录越出插件缓存根目录");
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) {
                issues.add("缓存目录缺失或是符号链接");
            } else {
                PluginManifest manifest = PluginManifest.load(root);
                if (!installed.name.equals(manifest.name)) issues.add("manifest 名称与安装记录不一致");
                if (!installed.version.equals(manifest.version)) issues.add("manifest 版本与安装记录不一致");
                issues.addAll(PluginPackageVerifier.verify(manifest, trustedKeysDir, requireSignature));
                for (Map.Entry<String, String> dependency : manifest.dependencies.entrySet()) {
                    PluginManifest found = market.find(dependency.getKey());
                    if (found == null) issues.add("本地市场缺少依赖 " + dependency.getKey());
                    else if (!PluginVersion.satisfies(found.version, dependency.getValue()))
                        issues.add("依赖 " + dependency.getKey() + " "
                                + PluginVersion.describeError(found.version, dependency.getValue()));
                }
            }
        } catch (Exception e) {
            issues.add("manifest 或缓存不可读: " + e.getMessage());
        }
        return new Health(installed.name, installed.version, installed.enabled, issues);
    }

    public java.util.Set<String> enabledNames() {
        java.util.Set<String> names = new java.util.LinkedHashSet<String>();
        try {
            JsonElement parsed = JsonParser.parseString(
                    new String(Files.readAllBytes(enabledFile()), StandardCharsets.UTF_8));
            if (parsed.isJsonObject() && parsed.getAsJsonObject().has("enabledPlugins")
                    && parsed.getAsJsonObject().get("enabledPlugins").isJsonArray())
                for (JsonElement e : parsed.getAsJsonObject().getAsJsonArray("enabledPlugins"))
                    if (e.isJsonPrimitive()) names.add(e.getAsString());
        } catch (Exception ignored) {
        }
        if (names.isEmpty()) {
            Path legacy = installedFile.getParent().resolve("enabled_plugins.txt");
            try {
                if (Files.isRegularFile(legacy))
                    for (String line : Files.readAllLines(legacy, StandardCharsets.UTF_8))
                        if (!line.trim().isEmpty()) names.add(line.trim());
            } catch (IOException ignored) {
            }
        }
        return names;
    }

    private Path enabledFile() { return installedFile.getParent().resolve("settings.json"); }

    public synchronized String install(String pluginName) {
        PluginManifest found = market.find(pluginName);
        if (found == null) return "未在本地市场找到插件: " + pluginName;
        if (!safeSegment(found.name) || !safeSegment(found.version) || !PluginVersion.valid(found.version))
            return "安装失败：插件名或版本无效（名称须为安全目录段，版本须为语义化版本）；已保留原版本";
        String dependencyProblem = dependencyProblem(found);
        if (dependencyProblem != null) return dependencyProblem;
        try {
            PluginPackageVerifier.requireValid(found, trustedKeysDir, requireSignature);
        } catch (Exception e) {
            return "安装失败（源包校验）: " + e.getMessage() + "；已保留原版本";
        }

        Path parent = cacheRoot.resolve(marketNameOf(found)).resolve(found.name);
        Path staging = parent.resolve(".installing-" + UUID.randomUUID().toString());
        try {
            copyRecursively(found.dir, staging);
            PluginManifest cached = PluginManifest.load(staging);
            if (!found.name.equals(cached.name) || !found.version.equals(cached.version))
                throw new IOException("复制后的 manifest 名称或版本发生变化");
            PluginPackageVerifier.requireValid(cached, trustedKeysDir, requireSignature);
            return publish(cached, staging, marketNameOf(found), "");
        } catch (Exception e) {
            return "安装失败: " + e.getMessage() + "；已保留原版本";
        } finally {
            try { if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) deleteRecursively(staging); } catch (Exception ignored) { }
        }
    }

    /** 这个插件的依赖现在满足不了时返回一句失败说明（调用方原样返回），满足返回 null */
    private String dependencyProblem(PluginManifest plugin) {
        for (Map.Entry<String, String> dependency : plugin.dependencies.entrySet()) {
            String name = dependency.getKey(), constraint = dependency.getValue();
            PluginManifest dep = market.find(name);
            String version = dep == null ? installedVersion(name) : dep.version;
            if (version == null)
                return "安装失败：缺少依赖 " + name + "（本地市场无此插件，禁止联网解析）；已保留原版本";
            if (!PluginVersion.satisfies(version, constraint))
                return "安装失败：依赖 " + name + " " + PluginVersion.describeError(version, constraint) + "；已保留原版本";
        }
        return null;
    }

    /** 已安装的某个插件的版本号（未安装 = null） */
    private String installedVersion(String pluginName) {
        for (Installed i : installed()) if (i.name.equals(pluginName)) return i.version;
        return null;
    }

    /**
     * 单包离线导入（2026-12-07 W8）：把 .zip 解到缓存根下的暂存目录，包名、版本、完整性清单、数字签名、依赖
     * 全部通过后才原子换成正式版本目录；任何一步失败都不留半截安装。压缩包里要么只有一个插件目录，
     * 要么 .minion-plugin/plugin.json 就在压缩包的根上；离线包必须带 plugin.json（写明 name 与 version）。
     * 依赖不会联网解析：须已安装，或在本地市场里。
     */
    public synchronized String installArchive(Path archive) {
        if (archive == null || !Files.isRegularFile(archive))
            return "离线包不存在: " + archive + "（/plugin install <包.zip>）";
        Path zip = archive.toAbsolutePath().normalize();
        Path staging = null;
        try {
            if (Files.size(zip) > MAX_ARCHIVE_BYTES)
                return "安装失败：离线包超过 " + describeBytes(MAX_ARCHIVE_BYTES) + "；已保留原版本";
            staging = Files.createDirectories(cacheRoot).resolve(".staging-" + UUID.randomUUID().toString());
            Extracted extracted = extract(zip, staging);
            Path root = extracted.root;
            if (!Files.isRegularFile(root.resolve(".minion-plugin").resolve("plugin.json")))
                throw new IOException("离线包里没有 .minion-plugin/plugin.json（离线包必须写明 name 与 version）");
            PluginManifest manifest = PluginManifest.load(root);
            if (!safeSegment(manifest.name) || !safeSegment(manifest.version) || !PluginVersion.valid(manifest.version))
                throw new IOException("插件名或版本无效（名称须为安全目录段，版本须为语义化版本）");
            PluginPackageVerifier.requireValid(manifest, trustedKeysDir, requireSignature);
            String dependencyProblem = dependencyProblem(manifest);
            if (dependencyProblem != null) return dependencyProblem;
            PluginSignature.Status signature = PluginSignature.verify(root, trustedKeysDir);
            String note = "离线包 " + zip + "；" + extracted.files + " 个文件；验签: "
                    + (signature.verified() ? "通过（" + signature.detail + "）" : signature.detail)
                    + (manifest.integrity.isEmpty() ? "；未提供 integrity 清单"
                            : "；integrity 清单 " + manifest.integrity.size() + " 项全部核对通过") + "；";
            return publish(manifest, root, ARCHIVE_MARKET, note);
        } catch (Exception e) {
            return "安装失败（离线包校验）: " + (e.getMessage() == null ? e.toString() : e.getMessage()) + "；已保留原版本";
        } finally {
            try { if (staging != null && Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) deleteRecursively(staging); }
            catch (Exception ignored) { }
        }
    }

    /** 解压结果：插件根目录（暂存目录本身，或它下面唯一的那个子目录）与文件数 */
    private static final class Extracted {
        final Path root;
        final int files;
        Extracted(Path root, int files) { this.root = root; this.files = files; }
    }

    /** 先按 UTF-8 解条目名；解不出（没打 UTF-8 标记的系统代码页包）就清掉暂存目录，按备用字符集重来一遍 */
    private Extracted extract(Path zip, Path staging) throws IOException {
        try {
            return extract(zip, staging, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedName) {
            deleteRecursively(staging);
            Files.createDirectories(staging);
            return extract(zip, staging, archiveFallbackCharset);
        }
    }

    /**
     * 安全解压：只建普通文件和目录（不建链接）；拒绝路径穿越、绝对路径、反斜杠、冒号、Windows 不允许的字符、
     * 重复条目与大小写重名；限制条目数、单文件大小、解压后总大小（防压缩炸弹）。
     */
    private Extracted extract(Path zip, Path staging, Charset charset) throws IOException {
        Map<String, String> casing = new LinkedHashMap<String, String>();   // 小写路径 → 第一次出现的写法
        java.util.Set<String> files = new java.util.HashSet<String>();
        int count = 0, fileCount = 0;
        long total = 0;
        try (ZipInputStream in = new ZipInputStream(
                new java.io.BufferedInputStream(Files.newInputStream(zip), 64 * 1024), charset)) {
            java.util.zip.ZipEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = in.getNextEntry()) != null) {
                String name = entry.getName();
                boolean directory = name.endsWith("/");
                String relative = directory ? name.substring(0, name.length() - 1) : name;
                String problem = entryProblem(relative);
                if (problem != null) throw new IOException("压缩包条目 " + name + " " + problem);
                if (++count > MAX_ARCHIVE_FILES)
                    throw new IOException("压缩包里的条目超过 " + MAX_ARCHIVE_FILES + " 个");
                // 文件对文件：同名（不分大小写）重复；目录对目录的大小写冲突由 registerCasing 报
                boolean duplicateFile = !directory && !files.add(relative.toLowerCase(Locale.ROOT));
                if (duplicateFile) throw new IOException("压缩包里有重复条目或大小写重名: " + name);
                registerCasing(casing, relative);
                Path target = staging.resolve(relative).normalize();
                if (!target.startsWith(staging) || target.equals(staging))
                    throw new IOException("压缩包条目 " + name + " 越出了暂存目录");
                if (directory) {
                    ensureDirectory(target, name);
                    continue;
                }
                if (entry.getSize() > MAX_ARCHIVE_ENTRY_BYTES)
                    throw new IOException("压缩包条目 " + name + " 超过 " + describeBytes(MAX_ARCHIVE_ENTRY_BYTES));
                ensureDirectory(target.getParent(), name);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("压缩包里同一路径既是文件又是目录: " + name);
                fileCount++;
                try (java.io.OutputStream out = Files.newOutputStream(target)) {
                    int read;
                    long written = 0;
                    while ((read = in.read(buffer)) >= 0) {
                        if (read == 0) continue;
                        written += read;
                        total += read;
                        if (written > MAX_ARCHIVE_ENTRY_BYTES)
                            throw new IOException("压缩包条目 " + name + " 超过 " + describeBytes(MAX_ARCHIVE_ENTRY_BYTES));
                        if (total > MAX_ARCHIVE_TOTAL_BYTES)
                            throw new IOException("压缩包解压后超过 " + describeBytes(MAX_ARCHIVE_TOTAL_BYTES));
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
        if (Files.isRegularFile(staging.resolve(".minion-plugin").resolve("plugin.json")))
            return new Extracted(staging, fileCount);
        List<Path> children = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(staging)) {
            for (Path child : stream) children.add(child);
        }
        if (children.size() == 1 && Files.isDirectory(children.get(0), LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(children.get(0)))
            return new Extracted(children.get(0), fileCount);
        throw new IOException("压缩包里须只有一个插件目录（或 .minion-plugin/plugin.json 在压缩包的根上）");
    }

    /** 建目录；它或它的哪一级上级已经是文件 = 压缩包里同一路径既当文件又当目录 */
    private static void ensureDirectory(Path dir, String entryName) throws IOException {
        try {
            Files.createDirectories(dir);
        } catch (java.nio.file.FileAlreadyExistsException isFile) {
            throw new IOException("压缩包里同一路径既是文件又是目录: " + entryName);
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("压缩包里同一路径既是文件又是目录: " + entryName);
    }

    /** 同一个路径（含每一级目录）只能有一种大小写写法：Windows 不分大小写，a.md 与 A.md 会互相覆盖 */
    private static void registerCasing(Map<String, String> casing, String relative) throws IOException {
        String[] segments = relative.split("/");
        StringBuilder path = new StringBuilder();
        for (String segment : segments) {
            if (path.length() > 0) path.append('/');
            path.append(segment);
            String seen = casing.put(path.toString().toLowerCase(Locale.ROOT), path.toString());
            if (seen != null && !seen.equals(path.toString()))
                throw new IOException("压缩包里有大小写重名: " + seen + " 与 " + path);
        }
    }

    /** 条目名不合规时返回原因（合规返回 null）：在 Windows 上落不了盘、或者能越出暂存目录的写法都拒 */
    private static String entryProblem(String relative) {
        if (relative.isEmpty()) return "名字为空";
        if (relative.indexOf('\\') >= 0) return "用了反斜杠分隔符";
        if (relative.startsWith("/")) return "是绝对路径";
        for (String segment : relative.split("/", -1)) {
            if (segment.isEmpty()) return "含空路径段";
            if (".".equals(segment) || "..".equals(segment)) return "含 . 或 .. 路径段（路径穿越）";
            if (segment.indexOf(':') >= 0) return "含冒号（盘符 / 备用数据流）";
            if (segment.endsWith(".") || segment.endsWith(" ")) return "以点或空格结尾";
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (c < 0x20 || c == 0x7F || c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*')
                    return "含 Windows 不允许的字符";
            }
        }
        return null;
    }

    private static String describeBytes(long bytes) {
        return (bytes / (1024 * 1024)) + " MiB";
    }

    /**
     * 把校验过的暂存目录原子换成正式版本目录，登记元数据并启用。任何一步失败都恢复原版本
     * （旧版本目录先挪到备份，新的落位后再删备份）。staging 由调用方清理，这里只负责搬走或原样留着。
     *
     * @param note 结果说明里「缓存隔离目录」前面的一段（离线包的来源、验签、清单）
     */
    private String publish(PluginManifest cached, Path staging, String marketName, String note) {
        Path parent = cacheRoot.resolve(marketName).resolve(cached.name);
        Path target = parent.resolve(cached.version);
        Path backup = parent.resolve(".backup-" + UUID.randomUUID().toString());
        boolean targetMoved = false;
        boolean installedNew = false;
        try {
            Files.createDirectories(parent);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(target, backup);
                targetMoved = true;
            }
            Files.move(staging, target);
            installedNew = true;
            saveMetadata(cached.name, cached.version, target, marketName);
            if (targetMoved) {
                try { deleteRecursively(backup); } catch (Exception ignored) {
                    // 安装已经成功，旧缓存清理失败不能触发事务回滚或删除新版本。
                }
            }
            String enableNotice = "";
            if (!enabledNames().contains(cached.name)) {
                String enabled = setEnabled(cached.name, true);
                if (!enabled.startsWith("已启用")) enableNotice = "；" + enabled;
            }
            Health health = health(cached.name);
            lastInstalled = cached.name;
            return "已安装 " + cached.name + "@" + cached.version + "（" + note + "缓存隔离目录 " + target
                    + "；" + (health.healthy() ? "健康检查通过" : health.text()) + enableNotice + "）";
        } catch (Exception e) {
            try {
                if (installedNew && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) deleteRecursively(target);
                if (targetMoved && Files.exists(backup, LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) Files.move(backup, target);
            } catch (Exception rollbackError) {
                return "安装失败: " + e.getMessage() + "；恢复原缓存也失败: " + rollbackError.getMessage()
                        + "（旧安装记录未主动改写，请先执行 /plugin health）";
            }
            return "安装失败: " + e.getMessage() + "；已保留原版本";
        }
    }

    public synchronized String uninstall(String pluginName) {
        List<JsonObject> kept = new ArrayList<JsonObject>();
        boolean removed = false;
        for (Installed i : installed()) {
            if (i.name.equals(pluginName)) { removed = true; continue; }
            kept.add(record(i));
        }
        if (!removed) return "未安装: " + pluginName;
        try {
            writeMetadata(kept);
            return "已卸载 " + pluginName + "（缓存目录保留可重装；彻底清理请手动删除 "
                    + cacheRoot.resolve("*/" + pluginName) + "）";
        } catch (Exception e) {
            return "卸载失败（元数据未更新）: " + e.getMessage();
        }
    }

    public synchronized String setEnabled(String pluginName, boolean enabled) {
        java.util.Set<String> names = enabledNames();
        if (enabled) names.add(pluginName); else names.remove(pluginName);
        try {
            JsonObject root = new JsonObject();
            JsonArray arr = new JsonArray();
            for (String n : names) arr.add(n);
            root.add("enabledPlugins", arr);
            writeAtomically(enabledFile(), root.toString().getBytes(StandardCharsets.UTF_8));
            return (enabled ? "已启用 " : "已停用 ") + pluginName
                    + (enabled ? "（技能/命令生效需 /reload-plugins 或新会话）"
                               : "（已打开的会话要等 /plugin reload 或新会话才看不到它的技能）");
        } catch (Exception e) {
            return "写入启用状态失败: " + e.getMessage();
        }
    }

    public synchronized String rollback(String pluginName) {
        List<Installed> all = installed();
        Installed current = null;
        for (Installed i : all) if (i.name.equals(pluginName)) { current = i; break; }
        if (current == null) return "未安装: " + pluginName;
        Path versionsRoot = current.cacheDir.getParent();
        List<String> versions = new ArrayList<String>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(versionsRoot)) {
            for (Path p : stream)
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(p)
                        && !p.getFileName().toString().startsWith(".")) versions.add(p.getFileName().toString());
        } catch (IOException e) {
            return "读取版本目录失败: " + e.getMessage();
        }
        versions.sort((a, b) -> {
            if (PluginVersion.valid(a) && PluginVersion.valid(b)) return PluginVersion.compare(a, b);
            return a.compareTo(b);
        });
        int idx = versions.indexOf(current.version);
        if (idx <= 0) return "无更早版本可回退（当前 " + current.version + "）";
        String previous = versions.get(idx - 1);
        try {
            PluginManifest previousManifest = PluginManifest.load(versionsRoot.resolve(previous));
            PluginPackageVerifier.requireValid(previousManifest, trustedKeysDir, requireSignature);
            saveMetadata(current.name, previous, versionsRoot.resolve(previous), current.market);
            return "已回退 " + pluginName + ": " + current.version + " → " + previous;
        } catch (Exception e) {
            return "回退失败（已保留当前版本）: " + e.getMessage();
        }
    }

    private void saveMetadata(String name, PluginManifest m, Path dir) throws IOException {
        saveMetadata(name, m.version, dir, marketNameOf(m));
    }

    private void saveMetadata(String name, String version, Path dir, String marketName) throws IOException {
        List<JsonObject> rows = new ArrayList<JsonObject>();
        for (Installed i : installed()) if (!i.name.equals(name)) rows.add(record(i));
        JsonObject fresh = new JsonObject();
        fresh.addProperty("name", name);
        fresh.addProperty("version", version);
        fresh.addProperty("market", marketName);
        fresh.addProperty("dir", dir.toString());
        rows.add(fresh);
        writeMetadata(rows);
    }

    private static JsonObject record(Installed i) {
        JsonObject o = new JsonObject();
        o.addProperty("name", i.name);
        o.addProperty("version", i.version);
        o.addProperty("market", i.market);
        o.addProperty("dir", i.cacheDir.toString());
        return o;
    }

    private void writeMetadata(List<JsonObject> rows) throws IOException {
        JsonArray arr = new JsonArray();
        for (JsonObject o : rows) arr.add(o);
        writeAtomically(installedFile, arr.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeAtomically(Path file, byte[] content) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName().toString() + ".tmp-" + UUID.randomUUID().toString());
        try {
            Files.write(temporary, content);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String primitive(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : null;
    }

    private static boolean safeSegment(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
                && !".".equals(value) && !"..".equals(value);
    }

    private static String marketNameOf(PluginManifest m) {
        return m.dir == null || m.dir.getParent() == null || m.dir.getParent().getFileName() == null
                ? "local" : m.dir.getParent().getFileName().toString();
    }

    private static void copyRecursively(final Path from, final Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                if (Files.isSymbolicLink(dir)) throw new IOException("不允许复制目录符号链接: " + from.relativize(dir));
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("不允许复制符号链接或非普通文件: " + from.relativize(file));
                Path dest = to.resolve(from.relativize(file).toString());
                Files.createDirectories(dest.getParent());
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path d, IOException e)
                    throws IOException {
                if (e != null) throw e;
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
