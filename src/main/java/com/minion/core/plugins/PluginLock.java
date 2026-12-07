package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * {@code .minion/plugins/plugins-lock.json}（2026-12-07 内网效能升级 W8）：记录当前已安装插件的解析结果——
 * 版本、来源、包级 SHA-256、它对各依赖的版本约束。每次装 / 卸 / 回退成功后原子重写。
 *
 * <p>包级摘要的用处：没带 integrity 清单的包，装好之后被改过文件（健康检查时）也能发现；
 * 「别人这台机器上装的是哪一版、摘要多少」也有了可核对的凭据。
 */
final class PluginLock {
    static final String FILE = "plugins-lock.json";
    private static final int FORMAT = 1;

    static final class Entry {
        final String name;
        final String version;
        final String market;
        /** 包级摘要；算不出来（缓存目录读不了）= 空串 */
        final String sha256;
        /** 它对各依赖的版本约束 */
        final Map<String, String> requires;

        Entry(String name, String version, String market, String sha256, Map<String, String> requires) {
            this.name = name;
            this.version = version;
            this.market = market;
            this.sha256 = sha256;
            this.requires = Collections.unmodifiableMap(new TreeMap<String, String>(requires));
        }
    }

    private final Path file;

    PluginLock(Path pluginsDir) {
        this.file = pluginsDir.resolve(FILE);
    }

    Path file() { return file; }

    /** 读出来（插件名 → 条目）。文件不存在或读不懂 = 空表：锁文件只用来核对，不让它自己把安装器弄瘫 */
    Map<String, Entry> read() {
        Map<String, Entry> out = new LinkedHashMap<String, Entry>();
        try {
            if (!Files.isRegularFile(file)) return out;
            JsonElement parsed = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) return out;
            JsonObject root = parsed.getAsJsonObject();
            if (!root.has("plugins") || !root.get("plugins").isJsonArray()) return out;
            for (JsonElement e : root.getAsJsonArray("plugins")) {
                if (!e.isJsonObject()) continue;
                JsonObject o = e.getAsJsonObject();
                String name = text(o, "name");
                if (name == null) continue;
                Map<String, String> requires = new TreeMap<String, String>();
                if (o.has("requires") && o.get("requires").isJsonObject())
                    for (Map.Entry<String, JsonElement> r : o.getAsJsonObject("requires").entrySet())
                        requires.put(r.getKey(), r.getValue().isJsonPrimitive() ? r.getValue().getAsString() : "*");
                out.put(name, new Entry(name, text(o, "version"), text(o, "market"), text(o, "sha256"), requires));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 原子写入（先写临时文件再换名） */
    void write(List<Entry> entries) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("format", FORMAT);
        root.addProperty("note", "由 minion 在安装 / 卸载 / 回退插件时自动重写，记录已解析的插件树与包级 SHA-256；不要手工编辑");
        JsonArray plugins = new JsonArray();
        for (Entry entry : entries) {
            JsonObject o = new JsonObject();
            o.addProperty("name", entry.name);
            o.addProperty("version", entry.version);
            o.addProperty("market", entry.market);
            o.addProperty("sha256", entry.sha256);
            JsonObject requires = new JsonObject();
            for (Map.Entry<String, String> r : entry.requires.entrySet()) requires.addProperty(r.getKey(), r.getValue());
            o.add("requires", requires);
            plugins.add(o);
        }
        root.add("plugins", plugins);
        String json = new com.google.gson.GsonBuilder().setPrettyPrinting()
                .disableHtmlEscaping().create().toJson(root);
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName().toString() + ".tmp-" + UUID.randomUUID());
        try {
            Files.write(temporary, json.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String text(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? "" : e.isJsonPrimitive() ? e.getAsString() : "";
    }

    /**
     * 包级摘要：包里每个文件（按相对路径排序；不含 Python 运行时生成的 __pycache__ 与 .pyc / .pyo）
     * 的「相对路径 + 内容 SHA-256」逐条喂给 SHA-256。
     */
    static String packageSha256(Path dir) throws IOException {
        final Path root = dir.toAbsolutePath().normalize();
        final List<String[]> files = new ArrayList<String[]>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                return "__pycache__".equals(String.valueOf(d.getFileName()))
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String name = file.getFileName().toString();
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && !name.endsWith(".pyc") && !name.endsWith(".pyo"))
                    files.add(new String[]{root.relativize(file).toString().replace('\\', '/'), fileSha256(file)});
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(files, (a, b) -> a[0].compareTo(b[0]));
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 不可用: " + impossible.getMessage());
        }
        for (String[] file : files) {
            digest.update(file[0].getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(file[1].getBytes(StandardCharsets.US_ASCII));
            digest.update((byte) '\n');
        }
        return PluginPackageVerifier.hex(digest.digest());
    }

    private static String fileSha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 不可用: " + impossible.getMessage());
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        return PluginPackageVerifier.hex(digest.digest());
    }
}
