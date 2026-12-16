package com.minion.core.plugins;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * golden 包（{@code src/test/resources/plugin-golden/golden-demo}，能力补齐 WP18）在测试里的入口：
 * 从测试资源里拷一份出来、照打包脚本 {@code plugins/build_offline_plugins.py} 的做法封上 integrity、打成离线包。
 * golden 本身不入清单（入库的文本文件在检出的时候换行符会变，哈希对不上），所以每个测试自己拷出来再封。
 */
public final class GoldenPlugin {
    public static final String NAME = "golden-demo";
    public static final String VERSION = "1.0.0";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private GoldenPlugin() { }

    /** golden 包在测试资源里的目录 */
    public static Path resource() throws IOException {
        try {
            java.net.URL url = GoldenPlugin.class.getResource("/plugin-golden/" + NAME);
            if (url == null) throw new IllegalStateException("测试资源里没有 plugin-golden/" + NAME);
            return Paths.get(url.toURI());
        } catch (java.net.URISyntaxException | IllegalArgumentException notADirectory) {
            throw new IOException("golden 包的资源目录不是文件系统上的目录: " + notADirectory.getMessage(), notADirectory);
        }
    }

    /** 把 golden 包拷到 dest（尚不存在的目录）；.cmd / .bat 统一成 CRLF（cmd 按行读批处理） */
    public static Path copy(Path dest) throws IOException {
        Path source = resource();
        Files.createDirectories(dest);
        List<Path> files = new ArrayList<Path>();
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(files);
        for (Path file : files) {
            Path target = dest.resolve(source.relativize(file).toString());
            Files.createDirectories(target.getParent());
            String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            if (name.endsWith(".cmd") || name.endsWith(".bat")) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("\r\n", "\n").replace("\n", "\r\n");
                Files.write(target, text.getBytes(StandardCharsets.UTF_8));
            } else {
                Files.copy(file, target);
            }
        }
        return dest;
    }

    /** 拷一份出来并封上 integrity（除 plugin.json 和签名文件之外的每个文件的 SHA-256，和打包脚本的 write_integrity 一样） */
    public static Path sealed(Path dest) throws IOException {
        return seal(copy(dest));
    }

    public static Path seal(Path plugin) throws IOException {
        Path manifestFile = plugin.resolve(".minion-plugin").resolve("plugin.json");
        JsonObject manifest = JsonParser.parseString(new String(Files.readAllBytes(manifestFile), StandardCharsets.UTF_8))
                .getAsJsonObject();
        TreeMap<String, String> integrity = new TreeMap<String, String>();
        List<Path> files = new ArrayList<Path>();
        Files.walkFileTree(plugin, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        for (Path file : files) {
            String relative = plugin.relativize(file).toString().replace('\\', '/');
            if (".minion-plugin/plugin.json".equals(relative) || ".minion-plugin/signature.sig".equals(relative)
                    || "signature.sig".equals(relative))
                continue;
            integrity.put(relative, sha256(file));
        }
        JsonObject list = new JsonObject();
        for (Map.Entry<String, String> entry : integrity.entrySet()) list.addProperty(entry.getKey(), entry.getValue());
        manifest.add("integrity", list);
        Files.write(manifestFile, (GSON.toJson(manifest) + "\n").getBytes(StandardCharsets.UTF_8));
        return plugin;
    }

    /** 照打包脚本的 write_archive 打成离线包：条目名是「包目录名/相对路径」 */
    public static Path zip(Path plugin, Path output) throws IOException {
        Files.createDirectories(output.getParent());
        List<Path> files = new ArrayList<Path>();
        Files.walkFileTree(plugin, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(files);
        try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(output))) {
            for (Path file : files) {
                archive.putNextEntry(new ZipEntry(plugin.getFileName() + "/" + plugin.relativize(file).toString().replace('\\', '/')));
                archive.write(Files.readAllBytes(file));
                archive.closeEntry();
            }
        }
        return output;
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format("%02x", b & 0xFF));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException(impossible);
        }
    }

    /** 改 plugin.json 的一个字符串项（测试造各种不合规的包用） */
    public static Path withManifest(Path plugin, String key, String value) throws IOException {
        Path manifestFile = plugin.resolve(".minion-plugin").resolve("plugin.json");
        JsonObject manifest = JsonParser.parseString(new String(Files.readAllBytes(manifestFile), StandardCharsets.UTF_8))
                .getAsJsonObject();
        manifest.addProperty(key, value);
        Files.write(manifestFile, (GSON.toJson(manifest) + "\n").getBytes(StandardCharsets.UTF_8));
        return plugin;
    }

    /** 往 plugin.json 里加一段 JSON（成员） */
    public static Path withManifestMember(Path plugin, String key, String json) throws IOException {
        Path manifestFile = plugin.resolve(".minion-plugin").resolve("plugin.json");
        JsonObject manifest = JsonParser.parseString(new String(Files.readAllBytes(manifestFile), StandardCharsets.UTF_8))
                .getAsJsonObject();
        manifest.add(key, JsonParser.parseString(json));
        Files.write(manifestFile, (GSON.toJson(manifest) + "\n").getBytes(StandardCharsets.UTF_8));
        return plugin;
    }
}
