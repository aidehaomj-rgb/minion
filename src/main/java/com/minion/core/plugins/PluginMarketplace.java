package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * §7.2 本地插件市场：directory=目录直读；git=内网 git 服务器地址（2026-12-03 接入：登记时浅克隆到
 * {jarDir}/.minion/plugins/marketplaces/<名>，之后按 directory 一样直读，update 做 git pull --ff-only），
 * github/url/npm 等在线源一律剔除。
 * 已知市场存 {jarDir}/.minion/plugins/known_marketplaces.json。
 */
public final class PluginMarketplace {

    /** 市场条目：name + type(directory|git) + path/url */
    public static final class Source {
        public final String name;
        public final String type;     // directory | git
        public final String location; // 目录路径或内网 git URL
        public final Path dir;        // directory 类型解析出的目录

        Source(String name, String type, String location, Path dir) {
            this.name = name;
            this.type = type;
            this.location = location;
            this.dir = dir;
        }
    }

    public static final String KNOWN_FILE = "known_marketplaces.json";
    /** git 源（2026-12-03 接入；Win7 实机 git x64 的 POC 第 5 项 11-23 已通过）：登记时克隆到本地缓存目录，
     *  之后按 directory 一样直读；/plugin market update <名> 做 git pull --ff-only。在线源（github/url/npm）照旧剔除。 */
    static final long GIT_TIMEOUT_MS = 120 * 1000L;
    /** 公共代码托管站点：内网市场不接受（与 §7.2 “在线源一律剔除”同口径） */
    private static final String[] PUBLIC_FORGES = {"github.com", "gitlab.com", "bitbucket.org", "gitee.com", "codeberg.org"};

    private final Path knownFile;

    public PluginMarketplace(Path jarDir) {
        this.knownFile = jarDir.resolve(".minion").resolve("plugins").resolve(KNOWN_FILE);
    }

    /** 已知市场列表（无文件=空） */
    public List<Source> known() {
        List<Source> out = new ArrayList<Source>();
        try {
            if (!Files.isRegularFile(knownFile)) return out;
            JsonElement parsed = JsonParser.parseString(
                    new String(Files.readAllBytes(knownFile), StandardCharsets.UTF_8));
            if (!parsed.isJsonArray()) return out;
            for (JsonElement e : parsed.getAsJsonArray()) {
                if (!e.isJsonObject()) continue;
                JsonObject o = e.getAsJsonObject();
                String name = o.has("name") ? o.get("name").getAsString() : null;
                String type = o.has("type") ? o.get("type").getAsString() : "directory";
                String location = o.has("location") ? o.get("location").getAsString() : null;
                if (name == null || location == null) continue;
                if ("github".equalsIgnoreCase(type) || "url".equalsIgnoreCase(type)
                        || "npm".equalsIgnoreCase(type))
                    continue;   // 在线源剔除（§7.2）
                Path dir = "directory".equals(type) ? Paths.get(location)
                        : "git".equals(type) ? cacheDir(name) : null;   // git 源：读克隆缓存（没克隆过 / 已删 = 空目录）
                out.add(new Source(name, type, location, dir));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 登记市场：directory 须为存在的目录；git 须为内网 git URL（公共托管站点剔除），当场克隆到缓存目录，克隆失败不登记 */
    public synchronized String add(String name, String type, String location) {
        if (name == null || name.trim().isEmpty() || location == null || location.trim().isEmpty())
            return "用法: /plugin market add <名> <directory|git> <路径或内网URL>";
        String t = "git".equalsIgnoreCase(type) ? "git" : "directory";
        if ("directory".equals(t)) {
            try {
                if (!Files.isDirectory(Paths.get(location))) return "目录不存在: " + location;
            } catch (java.nio.file.InvalidPathException badPath) {
                return "非法路径: " + location + "（directory 类型须为本地目录）";
            }
        } else {
            String forged = publicForge(location);
            if (forged != null) return "在线源不接受（" + forged + "）：git 市场须为内网 git 服务器地址";
            if (!name.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) return "市场名只能用字母、数字、-、_（git 市场用它做缓存目录名）";
            List<Source> known = known();
            for (Source s : known)
                if (s.name.equals(name)) return "市场已存在: " + name + "（先 remove）";
            String cloned = clone(name, location);
            if (cloned != null) return cloned;
            List<Map<String, String>> rows = new ArrayList<Map<String, String>>();
            for (Source s : known) row(rows, s);
            Map<String, String> fresh = new LinkedHashMap<String, String>();
            fresh.put("name", name);fresh.put("type", t);fresh.put("location", location);
            rows.add(fresh);
            String saved = saveRows(rows);
            if (saved != null) return saved;
            return "已登记市场 " + name + "（git，已克隆到 " + cacheDir(name) + "）";
        }
        List<Source> known = known();
        for (Source s : known)
            if (s.name.equals(name)) return "市场已存在: " + name + "（先 remove）";
        List<Map<String, String>> rows = new ArrayList<Map<String, String>>();
        for (Source s : known) row(rows, s);
        Map<String, String> fresh = new LinkedHashMap<String, String>();
        fresh.put("name", name);
        fresh.put("type", t);
        fresh.put("location", location);
        rows.add(fresh);
        String saved = saveRows(rows);
        return saved != null ? saved : "已登记市场 " + name + "（" + t + "）";
    }

    /** git 市场更新：缓存目录里 git pull --ff-only；非 git 市场直接说明 */
    public synchronized String update(String name) {
        for (Source s : known()) {
            if (!s.name.equals(name)) continue;
            if (!"git".equals(s.type)) return "市场 " + name + " 不是 git 源（directory 直接读目录，无需更新）";
            Path cache = cacheDir(name);
            if (!Files.isDirectory(cache)) {
                String recloned = clone(name, s.location);
                return recloned == null ? "缓存不存在，已重新克隆 " + name : recloned;
            }
            try {
                com.minion.core.tools.dev.GitCommand.Result r = com.minion.core.tools.dev.GitCommand.run(cache,
                        java.util.Arrays.asList("pull", "--ff-only"), GIT_TIMEOUT_MS, 256 * 1024);
                if (r.exitCode != 0) return "更新失败: " + (r.stderr == null || r.stderr.trim().isEmpty() ? r.text() : r.stderr).trim();
                return "已更新市场 " + name + "（git pull --ff-only）";
            } catch (Exception e) {
                return "更新失败: " + e.getMessage();
            }
        }
        return "未找到市场: " + name;
    }

    public synchronized String remove(String name) {
        List<Source> known = known();
        boolean removed = false;
        String type = null;
        List<Map<String, String>> rows = new ArrayList<Map<String, String>>();
        for (Source s : known) {
            if (s.name.equals(name)) { removed = true; type = s.type; continue; }
            row(rows, s);
        }
        if (!removed) return "未找到市场: " + name;
        String saved = saveRows(rows);
        if (saved != null) return saved;
        if ("git".equals(type)) deleteRecursively(cacheDir(name));   // 克隆缓存一并删；删不掉不影响登记已移除
        return "已移除市场 " + name;
    }

    private static void row(List<Map<String, String>> rows, Source s) {
        Map<String, String> r = new LinkedHashMap<String, String>();
        r.put("name", s.name);
        r.put("type", s.type);
        r.put("location", s.location);
        rows.add(r);
    }

    private String saveRows(List<Map<String, String>> rows) {
        try {
            Files.createDirectories(knownFile.getParent());
            JsonArray arr = new JsonArray();
            for (Map<String, String> r : rows) {
                JsonObject o = new JsonObject();
                for (Map.Entry<String, String> e : r.entrySet()) o.addProperty(e.getKey(), e.getValue());
                arr.add(o);
            }
            Files.write(knownFile, arr.toString().getBytes(StandardCharsets.UTF_8));
            return null;
        } catch (Exception e) {
            return "登记失败: " + e.getMessage();
        }
    }

    /** git 市场的克隆缓存：{jarDir}/.minion/plugins/marketplaces/<名> */
    Path cacheDir(String name) { return knownFile.getParent().resolve("marketplaces").resolve(name); }

    /** 浅克隆到缓存目录；返回 null = 成功 */
    private String clone(String name, String url) {
        Path cache = cacheDir(name);
        try {
            if (Files.exists(cache)) deleteRecursively(cache);
            Files.createDirectories(cache.getParent());
            com.minion.core.tools.dev.GitCommand.Result r = com.minion.core.tools.dev.GitCommand.run(cache.getParent(),
                    java.util.Arrays.asList("clone", "--depth", "1", "--", url, cache.toString()), GIT_TIMEOUT_MS, 256 * 1024);
            if (r.exitCode != 0 || !Files.isDirectory(cache)) {
                deleteRecursively(cache);
                return "克隆失败: " + (r.stderr == null || r.stderr.trim().isEmpty() ? r.text() : r.stderr).trim()
                        + "（需要本机 git；内网 git 服务器地址示例 http://git.内网/组/市场.git）";
            }
            return null;
        } catch (Exception e) {
            try { deleteRecursively(cache); } catch (Exception ignored) { /* 留给用户 */ }
            return "克隆失败: " + e.getMessage();
        }
    }

    /** URL 落在公共代码托管站点上就剔除（在线源不接受）；不是则返回 null */
    static String publicForge(String url) {
        String lower = url == null ? "" : url.toLowerCase(java.util.Locale.ROOT);
        for (String forge : PUBLIC_FORGES) {
            if (lower.contains("://" + forge + "/") || lower.contains("://" + forge + ":") || lower.startsWith(forge + ":")
                    || lower.contains("@" + forge + ":") || lower.contains("@" + forge + "/")) return forge;
        }
        return null;
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        for(int attempt=0;attempt<3;attempt++){
            try{
                forceWritable(dir);
                if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
                    try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                        for (Path p : stream) deleteRecursively(p);
                    }
                Files.deleteIfExists(dir);
                if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return;
            }catch(Exception ignored){ }
            try{Thread.sleep(100);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
        }
    }

    private static void forceWritable(Path path){
        try{Files.setAttribute(path,"dos:readonly",false,LinkOption.NOFOLLOW_LINKS);}
        catch(Exception ignored){ }
        try{path.toFile().setWritable(true,true);}catch(Exception ignored){ }
    }

    /** 列出市场内插件（directory / git 的克隆缓存直读子目录，逐个读 manifest；.git 这类隐藏目录不算插件） */
    public List<PluginManifest> listPlugins(Source market) {
        List<PluginManifest> out = new ArrayList<PluginManifest>();
        if (market == null || market.dir == null || !Files.isDirectory(market.dir)) return out;
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(market.dir)) {
            for (Path child : stream) {
                if (!Files.isDirectory(child) || child.getFileName() == null || child.getFileName().toString().startsWith(".")) continue;
                try {
                    out.add(PluginManifest.load(child));
                } catch (Exception bad) {   // 单个坏插件不阻断列表
                    out.add(PluginManifest.broken(child));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 在全部本地 directory 市场里按名找插件 */
    public PluginManifest find(String pluginName) {
        for (Source market : known()) {
            for (PluginManifest m : listPlugins(market))
                if (m.name.equals(pluginName)) return m;
        }
        return null;
    }

    public Path knownFile() { return knownFile; }
}
