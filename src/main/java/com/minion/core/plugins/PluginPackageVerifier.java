package com.minion.core.plugins;

import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 插件包的 fail-closed 文件与完整性校验，不跟随包内符号链接。 */
final class PluginPackageVerifier {
    private PluginPackageVerifier() { }

    static List<String> verify(PluginManifest manifest) {
        final List<String> issues = new ArrayList<String>();
        Path root = manifest.dir;
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            issues.add("插件目录不存在或是符号链接");
            return issues;
        }
        final Path normalizedRoot = root.toAbsolutePath().normalize();
        try {
            Files.walkFileTree(normalizedRoot, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(dir)) {
                        issues.add("不允许目录符号链接: " + normalizedRoot.relativize(dir));
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                        issues.add("不允许符号链接或非普通文件: " + normalizedRoot.relativize(file));
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file, java.io.IOException error) {
                    issues.add("无法读取: " + normalizedRoot.relativize(file) + "（" + error.getMessage() + "）");
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            issues.add("遍历插件包失败: " + e.getMessage());
        }
        for (Map.Entry<String, String> entry : manifest.integrity.entrySet()) {
            String relative = entry.getKey();
            try {
                if (relative == null || relative.trim().isEmpty() || relative.indexOf('\\') >= 0) {
                    issues.add("integrity 路径必须使用非空正斜杠相对路径: " + relative);
                    continue;
                }
                Path file = normalizedRoot.resolve(relative).normalize();
                if (file.isAbsolute() && !file.startsWith(normalizedRoot) || file.equals(normalizedRoot)
                        || java.nio.file.Paths.get(relative).isAbsolute()) {
                    issues.add("integrity 路径越界: " + relative);
                    continue;
                }
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
                    issues.add("integrity 文件缺失或不是普通文件: " + relative);
                    continue;
                }
                String expected = entry.getValue() == null ? "" : entry.getValue().trim().toLowerCase(Locale.ROOT);
                if (!expected.matches("[0-9a-f]{64}")) {
                    issues.add("integrity 不是 64 位 SHA-256: " + relative);
                    continue;
                }
                String actual = sha256(file);
                if (!expected.equals(actual)) issues.add("SHA-256 不匹配: " + relative);
            } catch (Exception e) {
                issues.add("校验失败 " + relative + ": " + e.getMessage());
            }
        }
        return issues;
    }

    static void requireValid(PluginManifest manifest) throws java.io.IOException {
        List<String> issues = verify(manifest);
        if (!issues.isEmpty()) throw new java.io.IOException(String.join("；", issues));
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return hex.toString();
    }
}
