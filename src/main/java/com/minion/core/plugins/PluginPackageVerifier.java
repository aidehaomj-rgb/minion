package com.minion.core.plugins;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 插件包的 fail-closed 文件与完整性校验，不跟随包内符号链接。
 *
 * <p>2026-12-07 内网效能升级 W8 收紧两处：
 * <ul>
 *   <li>{@code integrity} 清单一旦提供就必须<b>覆盖包里的每一个文件</b>——清单外的未声明文件按篡改处理
 *       （只有 plugin.json 自己、签名文件 signature.sig、Python 运行时生成的 __pycache__ / .pyc / .pyo 不算）；
 *       没提供清单的包照旧只做结构检查。</li>
 *   <li>数字签名（{@link PluginSignature}）：带 signature.sig 的包必须有一把受信公钥验得过，否则无论是否强制验签都拒；
 *     {@code plugins.requireSignature=true} 时没有签名的包一律拒；带签名的包必须同时带 integrity 清单
 *     （签名只盖住 plugin.json，靠清单盖住其余文件）。</li>
 * </ul>
 */
final class PluginPackageVerifier {
    private PluginPackageVerifier() { }

    /**
     * @param trustedKeysDir 受信公钥目录（&lt;jarDir&gt;/.minion/trusted-keys）；null = 没有受信公钥
     * @param requireSignature plugins.requireSignature：true = 没有签名的包一律拒
     */
    static List<String> verify(PluginManifest manifest, Path trustedKeysDir, boolean requireSignature) {
        final List<String> issues = new ArrayList<String>();
        Path root = manifest.dir;
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            issues.add("插件目录不存在或是符号链接");
            return issues;
        }
        final Path normalizedRoot = root.toAbsolutePath().normalize();
        final Set<String> present = new TreeSet<String>();
        final List<String> caches = new ArrayList<String>();
        try {
            Files.walkFileTree(normalizedRoot, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(dir)) {
                        issues.add("不允许目录符号链接: " + normalizedRoot.relativize(dir));
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if ("__pycache__".equals(String.valueOf(dir.getFileName()))) {
                        caches.add(normalizedRoot.relativize(dir).toString().replace('\\', '/'));
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                        issues.add("不允许符号链接或非普通文件: " + normalizedRoot.relativize(file));
                        return FileVisitResult.CONTINUE;
                    }
                    String relative = normalizedRoot.relativize(file).toString().replace('\\', '/');
                    if (isBytecodeCache(file.getFileName().toString(), relative)) {
                        caches.add(relative);
                        return FileVisitResult.CONTINUE;
                    }
                    if (!excludedFromCoverage(relative)) present.add(relative);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file, IOException error) {
                    issues.add("无法读取: " + normalizedRoot.relativize(file) + "（" + error.getMessage() + "）");
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            issues.add("遍历插件包失败: " + e.getMessage());
        }
        if (!caches.isEmpty()) {
            java.util.Collections.sort(caches);
            issues.add("包里有 Python 字节码缓存（" + String.join("、", caches.subList(0, Math.min(caches.size(), 5)))
                    + (caches.size() > 5 ? " 等 " + caches.size() + " 处" : "")
                    + "）：字节码不进签名和清单校验，却能盖过同名的 .py 被加载；删掉后重新打包");
        }
        PluginSignature.Status signature = PluginSignature.verify(normalizedRoot, trustedKeysDir);
        if (signature.state == PluginSignature.Status.INVALID)
            issues.add("插件包的数字签名无效: " + signature.detail);
        else if (!signature.present() && requireSignature)
            issues.add("插件包没有数字签名（plugins.requireSignature=true：须由 .minion/trusted-keys 里的公钥签发）");
        else if (signature.verified() && manifest.integrity.isEmpty())
            issues.add("带数字签名的插件包必须同时提供 integrity 清单（签名只盖住 plugin.json，其余文件靠清单盖住）");
        for (Map.Entry<String, String> entry : new TreeMap<String, String>(manifest.integrity).entrySet()) {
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
        // 覆盖检查：清单里有的文件都已核对过；包里还有清单没列的文件 = 来源不明，拒
        if (!manifest.integrity.isEmpty()) {
            List<String> undeclared = new ArrayList<String>();
            for (String file : present) if (!manifest.integrity.containsKey(file)) undeclared.add(file);
            if (!undeclared.isEmpty())
                issues.add("integrity 清单没有覆盖包里的这些文件: " + String.join("、", undeclared));
        }
        // WP16：userConfig 声明本身要合规（不认识的键、无效的默认值、敏感项带默认值……）——不合规的包装不上，装了的也不装载
        try {
            PluginUserConfig.parse(manifest.userConfig);
        } catch (IOException invalid) {
            issues.add(invalid.getMessage());
        }
        // WP16 第 5 条：pluginData 只认布尔值（true = 这个插件要用与版本缓存分开的持久数据目录；不用就不写），别的写法不合规
        if (manifest.pluginData != null && !manifest.persistentData
                && !(manifest.pluginData.isJsonNull() || manifest.pluginData.isJsonPrimitive()
                && manifest.pluginData.getAsJsonPrimitive().isBoolean()))
            issues.add("pluginData 须是布尔值（true = 这个插件要使用与版本缓存分开的持久数据目录；不用就不写），现在是: "
                    + manifest.pluginData);
        // 能力补齐 WP17：插件 API 契约——minionVersion / apiVersion / 不认识的字段 / 没有执行接线的扩展点（错误码在每句最前面）
        issues.addAll(PluginApiContract.problems(manifest, com.minion.core.BuildInfo.VERSION));
        return issues;
    }

    /** 不进覆盖检查的文件：清单与签名自己（盖不住自己） */
    private static boolean excludedFromCoverage(String relative) {
        return ".minion-plugin/plugin.json".equals(relative) || ".minion-plugin/signature.sig".equals(relative)
                || "signature.sig".equals(relative);
    }

    /**
     * Python 的字节码缓存：__pycache__ 目录里的文件，或者散在目录里的 .pyc / .pyo（含没有同名源码的「无源码字节码」）。
     * 2026-12-09 审计 P0-2：W8 时把它当「Python 首次 import 时生成的缓存」豁免掉——可不签名、不进清单、
     * 不进指纹的文件，Python 照样拿它代替同名的 .py 执行，往包里塞一个 .pyc 就绕过了全部校验。
     * 现在插件包、锁文件摘要、脚本工具的指纹里都不许有它；minion 自己起的 Python 也不写字节码
     * （{@link com.minion.core.tools.python.PythonRuntime#NO_BYTECODE_ENV}），所以它不该出现。
     *
     * @param relativeWithSlashes 相对包目录的路径（正斜杠）；只按文件名判断时传 null
     */
    static boolean isBytecodeCache(String fileName, String relativeWithSlashes) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pyc") || lower.endsWith(".pyo")) return true;
        return relativeWithSlashes != null && relativeWithSlashes.indexOf("__pycache__/") >= 0;
    }

    static void requireValid(PluginManifest manifest, Path trustedKeysDir, boolean requireSignature) throws IOException {
        List<String> issues = verify(manifest, trustedKeysDir, requireSignature);
        if (!issues.isEmpty()) throw new IOException(String.join("；", issues));
    }

    /** 清单文件名排序后的列表（离线包导入的结果说明用） */
    static List<String> integrityFiles(PluginManifest manifest) {
        return Collections.unmodifiableList(new ArrayList<String>(new TreeSet<String>(manifest.integrity.keySet())));
    }

    static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return out.toString();
    }
}
