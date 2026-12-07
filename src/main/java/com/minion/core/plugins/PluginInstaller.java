package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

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

    public PluginInstaller(Path jarDir, PluginMarketplace market) {
        Path plugins = jarDir.resolve(".minion").resolve("plugins");
        this.cacheRoot = plugins.resolve("cache");
        this.installedFile = plugins.resolve("installed_plugins.json");
        this.market = market;
    }

    public Path cacheRoot() { return cacheRoot; }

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
                issues.addAll(PluginPackageVerifier.verify(manifest));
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
        for (Map.Entry<String, String> dependency : found.dependencies.entrySet()) {
            PluginManifest dep = market.find(dependency.getKey());
            if (dep == null)
                return "安装失败：缺少依赖 " + dependency.getKey() + "（本地市场无此插件，禁止联网解析）；已保留原版本";
            if (!PluginVersion.satisfies(dep.version, dependency.getValue()))
                return "安装失败：依赖 " + dependency.getKey() + " "
                        + PluginVersion.describeError(dep.version, dependency.getValue()) + "；已保留原版本";
        }
        try {
            PluginPackageVerifier.requireValid(found);
        } catch (Exception e) {
            return "安装失败（源包校验）: " + e.getMessage() + "；已保留原版本";
        }

        Path parent = cacheRoot.resolve(marketNameOf(found)).resolve(found.name);
        Path target = parent.resolve(found.version);
        Path staging = parent.resolve(".installing-" + UUID.randomUUID().toString());
        Path backup = parent.resolve(".backup-" + UUID.randomUUID().toString());
        boolean targetMoved = false;
        boolean installedNew = false;
        try {
            copyRecursively(found.dir, staging);
            PluginManifest cached = PluginManifest.load(staging);
            if (!found.name.equals(cached.name) || !found.version.equals(cached.version))
                throw new IOException("复制后的 manifest 名称或版本发生变化");
            PluginPackageVerifier.requireValid(cached);
            Files.createDirectories(parent);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(target, backup);
                targetMoved = true;
            }
            Files.move(staging, target);
            installedNew = true;
            saveMetadata(cached.name, cached, target);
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
            return "已安装 " + cached.name + "@" + cached.version + "（缓存隔离目录 " + target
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
        } finally {
            try { if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) deleteRecursively(staging); } catch (Exception ignored) { }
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
            PluginPackageVerifier.requireValid(previousManifest);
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
