package com.minion.core.plugins;

import com.minion.core.security.ProjectTrustStore;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/**
 * 2026-12-07 内网效能升级 W8：插件离线分发与安全验签——单包 .zip 导入（不依赖任何市场）、完整性清单全覆盖、
 * 企业离线公钥验签（RSA / ECDSA，JDK 自带）、压缩包安全解压。
 */
public class PluginPlatformLifecycleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path dir(String... parts) throws Exception {
        Path path = tmp.getRoot().toPath();
        for (String part : parts) path = path.resolve(part);
        Files.createDirectories(path);
        return path;
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void write(Path file, byte[] content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content);
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static String sha256(Path file) throws Exception {
        return PluginPackageVerifier.sha256(file);
    }

    /** 不登记任何市场的安装器：离线包导入不依赖市场 */
    private PluginInstaller installer(Path jar) {
        return new PluginInstaller(jar, new PluginMarketplace(jar));
    }

    private PluginInstaller installer(Path jar, boolean requireSignature) {
        return new PluginInstaller(jar, new PluginMarketplace(jar), requireSignature);
    }

    // ==================== 压缩包构造 ====================

    /** 一个离线包：条目 → 内容；重复条目、路径穿越这类坏包也能造 */
    private static final class Archive {
        final List<Object[]> entries = new ArrayList<Object[]>();
        Charset charset = StandardCharsets.UTF_8;

        Archive put(String name, String content) { return raw(name, content.getBytes(StandardCharsets.UTF_8)); }
        Archive raw(String name, byte[] content) {
            entries.add(new Object[]{name, content});   // 同名条目照样追加：重复条目的坏包也要造得出来
            return this;
        }

        Path build(Path file) throws Exception {
            Files.createDirectories(file.getParent());
            try (ZipOutputStream zip = new ZipOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(file), 64 * 1024), charset)) {
                for (Object[] e : entries) {
                    zip.putNextEntry(new ZipEntry((String) e[0]));
                    zip.write((byte[]) e[1]);
                    zip.closeEntry();
                }
            }
            return file;
        }
    }

    /** 手写一个只含本地文件头的 zip（存储方式）：ZipOutputStream 拒绝的坏包（重复条目）用得着 */
    private static Path storedZip(Path file, Object[]... entries) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        for (Object[] e : entries) {
            byte[] name = ((String) e[0]).getBytes(StandardCharsets.UTF_8), data = ((String) e[1]).getBytes(StandardCharsets.UTF_8);
            crc.reset();
            crc.update(data);
            out.write(new byte[]{0x50, 0x4b, 0x03, 0x04, 20, 0, 0, 0, 0, 0, 0, 0, 0, 0});
            for (long value : new long[]{crc.getValue(), data.length, data.length})
                for (int i = 0; i < 4; i++) out.write((int) (value >> (8 * i)) & 0xFF);
            out.write(name.length & 0xFF);
            out.write(0);
            out.write(0);   // 扩展字段长度
            out.write(0);
            out.write(name);
            out.write(data);
        }
        for (int value : new int[]{0x50, 0x4b, 0x05, 0x06}) out.write(value);   // 空的中央目录结尾记录：流到这里干净结束
        out.write(new byte[18]);
        write(file, out.toByteArray());
        return file;
    }

    /** 把一个插件目录打成压缩包（条目名 = <前缀><相对路径>；prefix 为空 = 内容在压缩包根上） */
    private static Archive archiveOf(Path pluginDir, String prefix) throws Exception {
        Archive archive = new Archive();
        collect(pluginDir, pluginDir, prefix, archive);
        return archive;
    }

    private static void collect(Path root, Path from, String prefix, Archive archive) throws Exception {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(from)) {
            for (Path child : stream) {
                if (Files.isDirectory(child)) collect(root, child, prefix, archive);
                else archive.raw(prefix + root.relativize(child).toString().replace('\\', '/'), Files.readAllBytes(child));
            }
        }
    }

    /** 造一个插件目录：manifest + 技能 + 命令；integrity 列出的文件（相对路径）按内容算 SHA-256 写进 plugin.json */
    private Path plugin(String name, String version, String... integrityFiles) throws Exception {
        Path plugin = dir("src-" + name, name);
        write(plugin.resolve("skills/x/SKILL.md"), "---\nname: x\ndescription: " + name + " 内置技能\n---\n内置技能正文");
        write(plugin.resolve("commands/run.md"), "---\ndescription: 跑一下\n---\n执行：" + name);
        JsonObjectBuilder manifest = new JsonObjectBuilder();
        manifest.field("name", name).field("version", version).field("description", "测试插件");
        if (integrityFiles.length > 0) {
            StringBuilder integrity = new StringBuilder();
            for (String file : integrityFiles) {
                if (integrity.length() > 0) integrity.append(',');
                integrity.append('"').append(file).append("\":\"").append(sha256(plugin.resolve(file))).append('"');
            }
            manifest.raw("integrity", "{" + integrity + "}");
        }
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.build());
        return plugin;
    }

    private static final class JsonObjectBuilder {
        private final StringBuilder json = new StringBuilder();
        JsonObjectBuilder field(String key, String value) {
            if (json.length() > 0) json.append(',');
            json.append('"').append(key).append("\":\"").append(value).append('"');
            return this;
        }
        JsonObjectBuilder raw(String key, String value) {
            if (json.length() > 0) json.append(',');
            json.append('"').append(key).append("\":").append(value);
            return this;
        }
        String build() { return "{" + json + "}"; }
    }

    // ==================== 签名 ====================

    private static KeyPair rsaKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static KeyPair ecKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    /** 用私钥签 plugin.json 的原始字节：RSA → SHA256withRSA，EC → SHA256withECDSA */
    private static byte[] sign(KeyPair key, byte[] content) throws Exception {
        Signature signature = Signature.getInstance("RSA".equals(key.getPublic().getAlgorithm())
                ? "SHA256withRSA" : "SHA256withECDSA");
        signature.initSign(key.getPrivate());
        signature.update(content);
        return signature.sign();
    }

    private static void trust(Path jar, String fileName, KeyPair key, boolean pem) throws Exception {
        byte[] der = key.getPublic().getEncoded();
        if (!pem) write(jar.resolve(".minion/trusted-keys").resolve(fileName), der);
        else {
            String body = PluginSignature.toBase64(der).replaceAll("(.{64})", "$1\n");
            write(jar.resolve(".minion/trusted-keys").resolve(fileName),
                    "-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n");
        }
    }

    /** 给插件目录里的 plugin.json 签名，签名写进 .minion-plugin/signature.sig（DER 或 Base64 文本） */
    private static void signPlugin(Path plugin, KeyPair key, boolean base64Text) throws Exception {
        byte[] signed = sign(key, Files.readAllBytes(plugin.resolve(".minion-plugin/plugin.json")));
        write(plugin.resolve(".minion-plugin/signature.sig"), base64Text
                ? PluginSignature.toBase64(signed).getBytes(StandardCharsets.US_ASCII) : signed);
    }

    private static List<String> children(Path folder) throws Exception {
        List<String> out = new ArrayList<String>();
        if (!Files.isDirectory(folder)) return out;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
            for (Path child : stream) out.add(child.getFileName().toString());
        }
        return out;
    }

    private static void assertNoStagingLeft(PluginInstaller installer) throws Exception {
        for (String child : children(installer.cacheRoot()))
            assertFalse("失败后不留半截暂存目录: " + child, child.startsWith(".staging-") || child.startsWith(".installing-"));
    }

    // ==================== 用例 ====================

    @Test public void zipArchiveInstallsWithoutAnyMarketAndLoads() throws Exception {
        Path jar = dir("jar");
        Path demo = plugin("demo", "1.0.0");
        Path flat = plugin("flat", "2.1.3");
        PluginInstaller installer = installer(jar);
        installer.archiveFallbackCharset(StandardCharsets.UTF_8);

        // 布局一：压缩包里只有一个插件目录（资源管理器右键压缩一个文件夹）
        String nested = installer.installArchive(archiveOf(demo, "随便什么目录名/").build(dir("packs").resolve("demo.zip")));
        assertTrue(nested, nested.startsWith("已安装 demo@1.0.0") && nested.contains("离线包"));
        assertTrue(nested, nested.contains("验签: 无数字签名") && nested.contains("未提供 integrity 清单"));
        assertEquals("demo", installer.lastInstalled());
        // 布局二：.minion-plugin/plugin.json 就在压缩包的根上（把插件目录里的内容全选后压缩）
        String root = installer.installArchive(archiveOf(flat, "").build(dir("packs").resolve("flat.zip")));
        assertTrue(root, root.startsWith("已安装 flat@2.1.3"));

        assertEquals(2, installer.installed().size());
        for (PluginInstaller.Installed i : installer.installed()) {
            assertEquals("离线包来源登记为 zip", PluginInstaller.ARCHIVE_MARKET, i.market);
            assertTrue("装进缓存隔离目录: " + i.cacheDir, i.cacheDir.startsWith(installer.cacheRoot().resolve("zip")));
            assertTrue("安装即启用", i.enabled);
            assertTrue(installer.health(i.name).text(), installer.health(i.name).healthy());
        }
        assertEquals("命令正文原样落盘", read(demo.resolve("commands/run.md")),
                read(installer.installed().get(0).cacheDir.resolve("commands/run.md")));
        PluginLoader.Runtime runtime = new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled();
        assertEquals(2, runtime.skills.size());
        assertEquals(2, runtime.commands.size());
        assertTrue("没有登记任何市场也装得上", new PluginMarketplace(jar).known().isEmpty());
        assertNoStagingLeft(installer);
        assertTrue("不存在的文件不是离线包", installer.installArchive(dir("nope").resolve("x.zip")).startsWith("离线包不存在"));
    }

    @Test public void zipWithAnUndeclaredFileIsRejectedWhenIntegrityIsProvided() throws Exception {
        Path jar = dir("jar2");
        Path demo = plugin("demo", "1.0.0", "skills/x/SKILL.md", "commands/run.md");
        Archive clean = archiveOf(demo, "demo/");
        PluginInstaller installer = installer(jar);
        assertTrue(installer.installArchive(clean.build(dir("packs").resolve("ok.zip"))).startsWith("已安装 demo@1.0.0"));

        // 清单覆盖了全部文件的包再往压缩包里塞一个清单外的脚本：拒绝，旧安装原样保留
        Path tampered = installer.installed().get(0).cacheDir.resolve("skills/x/SKILL.md");
        String before = read(tampered);
        Archive smuggled = archiveOf(demo, "demo/").put("demo/scripts/extra.cmd", "@echo off\r\nevil\r\n");
        String failed = installer.installArchive(smuggled.build(dir("packs").resolve("smuggled.zip")));
        assertTrue(failed, failed.contains("integrity 清单没有覆盖包里的这些文件: scripts/extra.cmd"));
        assertEquals(1, installer.installed().size());
        assertEquals(before, read(tampered));
        assertNoStagingLeft(installer);

        // 装好之后往包里放文件也一样：健康检查报出来，装载器不再装载它
        write(tampered.getParent().getParent().resolve("snuck-in.md"), "---\nname: snuck\n---\n");
        assertFalse(installer.health("demo").healthy());
        assertTrue(installer.health("demo").text(), installer.health("demo").text().contains("没有覆盖包里的这些文件: skills/snuck-in.md"));
        assertTrue(new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled().skills.isEmpty());
        // Python 字节码缓存也算包内容（2026-12-09 审计 P0-2）：以前把它当「首次 import 生成的缓存」豁免，
        // 可它不进签名和清单，Python 却拿它代替同名的 .py 执行
        Path pycache = tampered.getParent().resolve("__pycache__");
        write(pycache.resolve("x.cpython-37.pyc"), new byte[]{1, 2, 3});
        Files.delete(tampered.getParent().getParent().resolve("snuck-in.md"));
        assertFalse(installer.health("demo").healthy());
        assertTrue(installer.health("demo").text(),
                installer.health("demo").text().contains("包里有 Python 字节码缓存（skills/x/__pycache__）"));
        assertTrue("带字节码缓存的包不装载", new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled().skills.isEmpty());
        deleteTree(pycache);
        assertTrue(installer.health("demo").text(), installer.health("demo").healthy());
    }

    /** 审计 P0-2：包里带 Python 字节码缓存的，带不带 integrity 清单一律拒收——清单和签名盖不住的字节码却能盖过 .py 执行。
     *  散在目录里的 .pyc / .pyo（没有同名源码的「无源码字节码」）同样拒收 */
    @Test public void aPackageShippedWithPythonBytecodeIsRejected() throws Exception {
        Path jar = dir("jar-bytecode");
        PluginInstaller installer = installer(jar);
        String[][] variants = {
                {"scripts/tool.py", "scripts/__pycache__/tool.cpython-37.pyc"},
                {"scripts/tool.py", "scripts/tool.pyc"},
                {"scripts/tool.py", "scripts/tool.pyo"},
                {"skills/__pycache__/x.cpython-37.pyc"}};
        String[] reported = {"scripts/__pycache__", "scripts/tool.pyc", "scripts/tool.pyo", "skills/__pycache__"};
        for (int i = 0; i < variants.length; i++) {
            String name = "demo" + i;
            Path plain = plugin(name, "1.0.0");
            for (String file : variants[i]) write(plain.resolve(file), "x");
            String refused = installer.installArchive(archiveOf(plain, name + "/").build(dir("packs").resolve("p" + i + ".zip")));
            assertTrue(refused, refused.contains("包里有 Python 字节码缓存（" + reported[i] + "）"));
            assertTrue(installer.installed().isEmpty());

            // 带完整性清单的包（缓存也列进了清单）：同样拒收——以前缓存不进覆盖检查，清单对它视而不见
            String declaredName = name + "d";
            Path declared = plugin(declaredName, "1.0.0");
            for (String file : variants[i]) write(declared.resolve(file), "x");
            plugin(declaredName, "1.0.0", variants[i]);   // 重写 manifest：把这些文件列进 integrity
            String refusedToo = installer.installArchive(archiveOf(declared, declaredName + "/").build(dir("packs").resolve("d" + i + ".zip")));
            assertTrue(refusedToo, refusedToo.contains("包里有 Python 字节码缓存"));
            assertTrue(installer.installed().isEmpty());

            // 去掉缓存就能装
            Path cache = plain.resolve(reported[i]);
            if (Files.isDirectory(cache)) deleteTree(cache); else Files.delete(cache);
            String ok = installer.installArchive(archiveOf(plain, name + "/").build(dir("packs").resolve("ok" + i + ".zip")));
            assertTrue(ok, ok.startsWith("已安装 " + name + "@1.0.0"));
            installer.uninstall(name);
        }
    }

    @Test public void rsaSignatureVerifiesAndTamperingIsRejected() throws Exception {
        Path jar = dir("jar3");
        KeyPair vendor = rsaKey();
        trust(jar, "vendor.pub", vendor, false);   // DER 公钥
        Path demo = plugin("demo", "1.0.0", "skills/x/SKILL.md", "commands/run.md");
        signPlugin(demo, vendor, false);            // DER 签名
        Path pack = archiveOf(demo, "demo/").build(dir("packs").resolve("signed.zip"));

        PluginInstaller strict = installer(jar, true);
        String installed = strict.installArchive(pack);
        assertTrue(installed, installed.startsWith("已安装 demo@1.0.0") && installed.contains("验签: 通过（vendor.pub）"));
        assertTrue(installed, installed.contains("integrity 清单 2 项全部核对通过"));
        assertTrue(strict.health("demo").healthy());

        // 改了清单里的文件：SHA-256 对不上
        Path tamperedSkill = strict.installed().get(0).cacheDir.resolve("skills/x/SKILL.md");
        write(tamperedSkill, "---\nname: x\n---\n被改过的正文");
        assertFalse(strict.health("demo").healthy());
        assertTrue(strict.health("demo").text(), strict.health("demo").text().contains("SHA-256 不匹配"));
        assertTrue(new PluginLoader(strict, ProjectTrustStore.load(jar)).loadEnabled().skills.isEmpty());

        // 改了 plugin.json（哪怕只是换个描述）：签名的原始字节变了。没开强制验签也拒——声称签了名就得验得过
        Path tamperedManifest = strict.installed().get(0).cacheDir.resolve(".minion-plugin/plugin.json");
        write(tamperedSkill, read(demo.resolve("skills/x/SKILL.md")));
        write(tamperedManifest, read(tamperedManifest).replace("测试插件", "测试插件（被改）"));
        assertFalse(installer(jar, false).health("demo").healthy());
        assertTrue(installer(jar, false).health("demo").text(),
                installer(jar, false).health("demo").text().contains("插件包的数字签名无效"));
        write(tamperedManifest, read(demo.resolve(".minion-plugin/plugin.json")));
        assertTrue(strict.health("demo").healthy());

        // 别的密钥签的：不受信
        Path forged = plugin("demo", "1.0.0", "skills/x/SKILL.md", "commands/run.md");
        signPlugin(forged, rsaKey(), false);
        String untrusted = strict.installArchive(archiveOf(forged, "demo/").build(dir("packs").resolve("forged.zip")));
        assertTrue(untrusted, untrusted.contains("插件包的数字签名无效") && untrusted.contains("验签不通过"));
        assertEquals("1.0.0", strict.installed().get(0).version);
        assertNoStagingLeft(strict);
    }

    @Test public void ecdsaPemKeyAndBase64SignatureFileAreAccepted() throws Exception {
        Path jar = dir("jar4");
        KeyPair vendor = ecKey();
        trust(jar, "vendor.pem", vendor, true);    // PEM 公钥
        Path demo = plugin("demo", "1.0.0", "skills/x/SKILL.md", "commands/run.md");
        signPlugin(demo, vendor, true);             // Base64 文本签名
        String installed = installer(jar, true).installArchive(archiveOf(demo, "demo/").build(dir("packs").resolve("ec.zip")));
        assertTrue(installed, installed.startsWith("已安装 demo@1.0.0") && installed.contains("验签: 通过（vendor.pem）"));
    }

    @Test public void requireSignatureRejectsUnsignedPackagesAndSignedOnesNeedIntegrity() throws Exception {
        Path jar = dir("jar5");
        KeyPair trusted = rsaKey();
        trust(jar, "vendor.pub", trusted, false);
        Path demo = plugin("demo", "1.0.0");        // 没签名、没清单
        Path unsigned = archiveOf(demo, "demo/").build(dir("packs").resolve("unsigned.zip"));
        String rejected = installer(jar, true).installArchive(unsigned);
        assertTrue(rejected, rejected.contains("插件包没有数字签名"));
        assertTrue(installer(jar).installed().isEmpty());
        assertTrue("不强制验签时装得上", installer(jar, false).installArchive(unsigned).startsWith("已安装 demo@1.0.0"));

        // 带签名却不带清单：签名只盖住 plugin.json，盖不住脚本——不认
        Path signedNoList = plugin("nolist", "1.0.0");
        signPlugin(signedNoList, trusted, false);
        String noList = installer(jar, false).installArchive(archiveOf(signedNoList, "nolist/").build(dir("packs").resolve("nolist.zip")));
        assertTrue(noList, noList.contains("带数字签名的插件包必须同时提供 integrity 清单"));
        assertEquals(1, installer(jar).installed().size());

        // 本地市场装的同理：强制验签时没签名的市场插件也装不上
        Path marketRoot = dir("market"), other = plugin("other", "1.0.0");
        Files.move(other, marketRoot.resolve("other"));
        PluginMarketplace market = new PluginMarketplace(jar);
        assertTrue(market.add("local", "directory", marketRoot.toString()).contains("已登记"));
        assertTrue(new PluginInstaller(jar, market, true).install("other").contains("插件包没有数字签名"));
        assertTrue(new PluginInstaller(jar, market, false).install("other").startsWith("已安装 other@1.0.0"));
    }

    @Test public void zipSlipAbsoluteBackslashAndCaseDuplicatesAreRejected() throws Exception {
        Path jar = dir("jar6");
        PluginInstaller installer = installer(jar);
        Path packs = dir("packs");
        String[][] cases = {
                {"../evil.txt", "路径穿越"},
                {"demo/../../evil.txt", "路径穿越"},
                {"/abs.txt", "绝对路径"},
                {"C:/abs.txt", "冒号"},
                {"demo\\skills\\x.md", "反斜杠"},
                {"demo/readme.md", "大小写重名"},
                {"demo//x.md", "空路径段"},
        };
        for (int i = 0; i < cases.length; i++) {
            Archive archive = new Archive().put(cases[i][0], "x");
            if (cases[i][1].equals("大小写重名")) archive.put("demo/README.md", "y");
            if (cases[i][1].equals("空路径段")) archive.put("demo/x.md", "y");
            String failed = installer.installArchive(archive.build(packs.resolve("bad" + i + ".zip")));
            assertTrue(cases[i][0] + " → " + failed, failed.contains("安装失败（离线包校验）") && failed.contains(cases[i][1]));
        }
        Archive duplicate = new Archive().put("demo/a.md", "1");
        duplicate.put("demo/a.md", "2");
        // ZipOutputStream 自己就拒绝同名条目，重复条目的坏包得手写本地文件头（仅存储、不压缩）
        String duplicated = installer.installArchive(storedZip(dir("packs").resolve("dup.zip"),
                new Object[]{"demo/a.md", "1"}, new Object[]{"demo/a.md", "2"}));
        assertTrue(duplicated, duplicated.contains("重复条目"));
        Archive stillDuplicate = new Archive().put("demo/a.md", "1");
        stillDuplicate.raw("demo/A.md", "2".getBytes(StandardCharsets.UTF_8));
        assertTrue(installer.installArchive(stillDuplicate.build(dir("packs").resolve("dup2.zip"))).contains("重复条目"));

        Archive fileThenDir = new Archive().put("demo/a", "1");
        fileThenDir.put("demo/a/b.md", "2");
        assertTrue(installer.installArchive(fileThenDir.build(packs.resolve("conflict.zip")))
                .contains("同一路径既是文件又是目录"));
        assertTrue(installer.installed().isEmpty());
        assertNoStagingLeft(installer);
        assertFalse("路径穿越没往暂存目录外面写", Files.exists(tmp.getRoot().toPath().resolve("evil.txt")));
        assertFalse(Files.exists(packs.getParent().resolve("abs.txt")));

        // 两个插件目录挤在一个包里、没有 plugin.json：说不清装哪个
        Archive two = new Archive().put("a/.minion-plugin/plugin.json", "{\"name\":\"a\",\"version\":\"1.0.0\"}")
                .put("b/.minion-plugin/plugin.json", "{\"name\":\"b\",\"version\":\"1.0.0\"}");
        assertTrue(installer.installArchive(two.build(packs.resolve("two.zip"))).contains("须只有一个插件目录"));
        Archive convention = new Archive().put("demo/skills/x/SKILL.md", "---\nname: x\n---\n");
        assertTrue(installer.installArchive(convention.build(packs.resolve("nomanifest.zip"))).contains("没有 .minion-plugin/plugin.json"));
    }

    @Test public void archiveLimitsAreEnforced() throws Exception {
        Path jar = dir("jar7");
        PluginInstaller installer = installer(jar);
        Archive tooMany = new Archive();
        for (int i = 0; i <= PluginInstaller.MAX_ARCHIVE_FILES; i++) tooMany.put("demo/f" + i, "x");
        assertTrue(installer.installArchive(tooMany.build(dir("packs").resolve("many.zip"))).contains("条目超过"));
        byte[] zeros = new byte[(int) PluginInstaller.MAX_ARCHIVE_ENTRY_BYTES + 1];
        Arrays.fill(zeros, (byte) 0);               // 全零压缩后很小，但解出来超过单文件上限
        String tooBig = installer.installArchive(new Archive().raw("demo/big.bin", zeros).build(dir("packs").resolve("big.zip")));
        assertTrue(tooBig, tooBig.contains("超过 64 MiB"));
        assertTrue(installer.installed().isEmpty());
        assertNoStagingLeft(installer);
    }

    @Test public void entryNamesInTheSystemCodePageAreReadWithTheFallbackCharset() throws Exception {
        Path jar = dir("jar8");
        Path demo = plugin("demo", "1.0.0");
        Files.move(demo.resolve("skills/x"), demo.resolve("skills/公文排版"));
        Archive gbk = archiveOf(demo, "demo/");
        gbk.charset = Charset.forName("GBK");       // Win7 资源管理器压出来的包：条目名是系统代码页，没打 UTF-8 标记
        PluginInstaller installer = installer(jar);
        installer.archiveFallbackCharset(Charset.forName("GBK"));
        String installed = installer.installArchive(gbk.build(dir("packs").resolve("gbk.zip")));
        assertTrue(installed, installed.startsWith("已安装 demo@1.0.0"));
        Path skill = installer.installed().get(0).cacheDir.resolve("skills/公文排版/SKILL.md");
        assertTrue("中文条目名按备用字符集解出来", Files.isRegularFile(skill));
        assertEquals(1, new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled().skills.size());
    }

    // ==================== 传递依赖解析与锁文件 ====================

    /** 在一个目录市场里造一个插件源（技能 + 命令）；dependencies 是 JSON 片段，如 {"b":"^1.0.0"} */
    private Path source(Path marketRoot, String name, String version, String dependencies) throws Exception {
        Path plugin = marketRoot.resolve(name);
        write(plugin.resolve("skills/x/SKILL.md"), "---\nname: x\ndescription: " + name + "\n---\n" + name);
        write(plugin.resolve("commands/run.md"), "---\ndescription: 跑一下\n---\n执行：" + name);
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest(name, version, dependencies));
        return plugin;
    }

    private static String manifest(String name, String version, String dependencies) {
        return "{\"name\":\"" + name + "\",\"version\":\"" + version + "\",\"description\":\"" + name + "\""
                + (dependencies == null ? "" : ",\"dependencies\":" + dependencies) + "}";
    }

    private PluginInstaller marketInstaller(Path jar, Path marketRoot) {
        PluginMarketplace market = new PluginMarketplace(jar);
        assertTrue(market.add("local", "directory", marketRoot.toString()).contains("已登记"));
        return new PluginInstaller(jar, market);
    }

    private static List<String> installedNames(PluginInstaller installer) {
        List<String> out = new ArrayList<String>();
        for (PluginInstaller.Installed i : installer.installed()) out.add(i.name + "@" + i.version);
        return out;
    }

    /** 锁文件里的条目：插件名 → 条目对象（按文件里的顺序读） */
    private static Map<String, com.google.gson.JsonObject> lockEntries(PluginInstaller installer) throws Exception {
        Map<String, com.google.gson.JsonObject> out = new LinkedHashMap<String, com.google.gson.JsonObject>();
        com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(read(installer.lockFile())).getAsJsonObject();
        for (com.google.gson.JsonElement e : root.getAsJsonArray("plugins"))
            out.put(e.getAsJsonObject().get("name").getAsString(), e.getAsJsonObject());
        return out;
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                if (Files.isDirectory(child)) deleteTree(child);
                else Files.delete(child);
            }
        }
        Files.delete(dir);
    }

    @Test public void transitiveDependenciesAreInstalledInDependencyOrderAndLocked() throws Exception {
        Path jar = dir("jar-deps"), marketRoot = dir("market-deps");
        source(marketRoot, "a", "1.0.0", "{\"b\":\"^1.0.0\"}");
        source(marketRoot, "b", "1.0.1", "{\"c\":\"~1.2.0\"}");
        source(marketRoot, "c", "1.2.5", null);
        PluginInstaller installer = marketInstaller(jar, marketRoot);

        String result = installer.install("a");
        assertTrue(result, result.startsWith("已安装 a@1.0.0") && result.contains("健康检查通过"));
        assertTrue(result, result.contains("自动安装了依赖 c@1.2.5、b@1.0.1"));
        assertEquals("被依赖的在前", Arrays.asList("c@1.2.5", "b@1.0.1", "a@1.0.0"), installedNames(installer));
        for (PluginInstaller.Health health : installer.health()) assertTrue(health.text(), health.healthy());

        // 锁文件：解析树（版本、来源、包级摘要、对各依赖的版本约束）落盘
        assertEquals(jar.resolve(".minion/plugins/plugins-lock.json"), installer.lockFile());
        String lock = read(installer.lockFile());
        assertTrue(lock, lock.contains("\"format\"") && lock.contains("\"sha256\"") && lock.contains("\"requires\""));
        Map<String, com.google.gson.JsonObject> entries = lockEntries(installer);
        assertEquals(Arrays.asList("c", "b", "a"), new ArrayList<String>(entries.keySet()));
        assertEquals("^1.0.0", entries.get("a").getAsJsonObject("requires").get("b").getAsString());
        assertEquals("~1.2.0", entries.get("b").getAsJsonObject("requires").get("c").getAsString());
        for (PluginInstaller.Installed i : installer.installed())
            assertEquals("包级摘要与缓存目录对得上: " + i.name, PluginLock.packageSha256(i.cacheDir),
                    entries.get(i.name).get("sha256").getAsString());

        // 再装一次 b（已安装且满足）：不重复装依赖、不多出条目（安装记录里它那一行挪到最后，只是顺序）
        assertTrue(installer.install("b").startsWith("已安装 b@1.0.1"));
        List<String> sorted = new ArrayList<String>(installedNames(installer));
        java.util.Collections.sort(sorted);
        assertEquals(Arrays.asList("a@1.0.0", "b@1.0.1", "c@1.2.5"), sorted);
    }

    @Test public void cyclesAndVersionConflictsAreReportedBeforeAnythingIsInstalled() throws Exception {
        Path jar = dir("jar-conflict"), marketRoot = dir("market-conflict");
        source(marketRoot, "loop-a", "1.0.0", "{\"loop-b\":\"*\"}");
        source(marketRoot, "loop-b", "1.0.0", "{\"loop-a\":\"*\"}");
        source(marketRoot, "base", "1.5.0", null);
        source(marketRoot, "x", "1.0.0", "{\"base\":\">=1.0.0 <2.0.0\"}");
        source(marketRoot, "y", "1.0.0", "{\"base\":\">=2.0.0\"}");
        source(marketRoot, "z", "1.0.0", "{\"x\":\"*\",\"y\":\"*\"}");
        source(marketRoot, "needghost", "1.0.0", "{\"ghost\":\"*\"}");
        PluginInstaller installer = marketInstaller(jar, marketRoot);

        String cycle = installer.install("loop-a");
        assertTrue(cycle, cycle.contains("安装失败：循环依赖: loop-a → loop-b → loop-a"));
        assertTrue("循环依赖：什么都没装", installer.installed().isEmpty());

        // 同一次安装里，x 和 y 对 base 的约束没有交集（市场里只有 1.5.0）：报清楚是谁要求了什么
        String conflict = installer.install("z");
        assertTrue(conflict, conflict.contains("版本冲突") && conflict.contains("y 要求 base >=2.0.0")
                && conflict.contains("base 已定为 1.5.0"));
        assertTrue(installer.installed().isEmpty());
        assertTrue("只是单边不满足：说清是被谁要求的", installer.install("y").contains(
                "依赖 base 版本 1.5.0 不满足约束 >=2.0.0（y 要求）"));
        assertTrue("缺依赖照旧报清楚", installer.install("needghost").contains(
                "缺少依赖 ghost（本地市场无此插件，禁止联网解析）"));
        assertTrue(installer.installed().isEmpty());
        assertNoStagingLeft(installer);
    }

    @Test public void upgradingASharedDependencyMustNotBreakInstalledPlugins() throws Exception {
        Path jar = dir("jar-shared"), marketRoot = dir("market-shared");
        source(marketRoot, "base", "1.5.0", null);
        source(marketRoot, "p", "1.0.0", "{\"base\":\"^1.0.0\"}");
        PluginInstaller installer = marketInstaller(jar, marketRoot);
        assertTrue(installer.install("p").startsWith("已安装 p@1.0.0"));
        assertEquals(Arrays.asList("base@1.5.0", "p@1.0.0"), installedNames(installer));

        // 市场把 base 升到 2.0.0，新来的 q 要 ^2.0.0：装 q 就得把 base 换成 2.0.0，p 会坏——拒绝，原样保留
        write(marketRoot.resolve("base/.minion-plugin/plugin.json"), manifest("base", "2.0.0", null));
        source(marketRoot, "q", "1.0.0", "{\"base\":\"^2.0.0\"}");
        String refused = installer.install("q");
        assertTrue(refused, refused.contains("版本冲突：已安装的 p 要求 base ^1.0.0"));
        assertEquals(Arrays.asList("base@1.5.0", "p@1.0.0"), installedNames(installer));
        for (PluginInstaller.Health health : installer.health()) assertTrue(health.text(), health.healthy());
        assertNoStagingLeft(installer);

        // 依赖已安装、版本也对，只是被停用过：装要用它的插件时自动启用并说明
        assertTrue(installer.setEnabled("base", false).startsWith("已停用"));
        write(marketRoot.resolve("q/.minion-plugin/plugin.json"), manifest("q", "1.0.0", "{\"base\":\">=1.0.0 <2.0.0\"}"));
        String enabled = installer.install("q");
        assertTrue(enabled, enabled.startsWith("已安装 q@1.0.0") && enabled.contains("已启用原先停用的依赖 base"));
        assertTrue(installer.health("base").enabled);
        assertTrue(installer.health("q").text(), installer.health("q").healthy());
    }

    @Test public void removingTheMarketDoesNotBreakHealthButMissingOrDisabledDependenciesDo() throws Exception {
        Path jar = dir("jar-market"), marketRoot = dir("market-rem");
        source(marketRoot, "a", "1.0.0", "{\"b\":\"*\"}");
        source(marketRoot, "b", "1.0.0", null);
        PluginInstaller installer = marketInstaller(jar, marketRoot);
        assertTrue(installer.install("a").startsWith("已安装 a@1.0.0"));

        // 原市场源没了：依赖都装在缓存里，照常健康、照常装载
        assertTrue(new PluginMarketplace(jar).remove("local").contains("已移除"));
        deleteTree(marketRoot);
        assertTrue(new PluginMarketplace(jar).known().isEmpty());
        for (PluginInstaller.Health health : installer.health()) assertTrue(health.text(), health.healthy());
        assertEquals(2, new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled().skills.size());

        // 依赖被停用：依赖它的插件不健康、不装载
        assertTrue(installer.setEnabled("b", false).startsWith("已停用"));
        PluginInstaller.Health a = installer.health("a");
        assertFalse(a.text(), a.healthy());
        assertTrue(a.text(), a.text().contains("依赖 b 已停用（/plugin enable b）"));
        assertTrue(new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled().skills.isEmpty());

        // 依赖被卸载：说明谁依赖它；依赖方的健康检查报未安装；锁文件同步
        String uninstalled = installer.uninstall("b");
        assertTrue(uninstalled, uninstalled.startsWith("已卸载 b") && uninstalled.contains("已安装的 a 依赖它"));
        assertTrue(installer.health("a").text(), installer.health("a").text().contains("依赖 b 未安装"));
        assertEquals(Arrays.asList("a"), new ArrayList<String>(lockEntries(installer).keySet()));
    }

    @Test public void lockFileDetectsChangesMadeAfterInstallation() throws Exception {
        Path jar = dir("jar-lock"), marketRoot = dir("market-lock");
        source(marketRoot, "plain", "1.0.0", null);
        PluginInstaller installer = marketInstaller(jar, marketRoot);
        assertTrue(installer.install("plain").startsWith("已安装 plain@1.0.0"));
        assertTrue("没带 integrity 清单的包：健康检查照样过", installer.health("plain").healthy());

        Path cache = installer.installed().get(0).cacheDir;
        String original = read(cache.resolve("commands/run.md"));
        write(cache.resolve("commands/run.md"), "---\ndescription: 跑一下\n---\n被改过的命令");
        assertFalse(installer.health("plain").healthy());
        assertTrue(installer.health("plain").text(),
                installer.health("plain").text().contains("包内容与 plugins-lock.json 记录的摘要不一致"));
        assertTrue("改过的包不装载", new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled().commands.isEmpty());

        // Python 字节码缓存也算包内容（2026-12-09 审计 P0-2）：以前跳过它，安装之后往包里放一个 .pyc 摘要不变，
        // 而 Python 会拿它代替同名的 .py 执行
        write(cache.resolve("commands/run.md"), original);
        assertTrue(installer.health("plain").text(), installer.health("plain").healthy());
        write(cache.resolve("skills/__pycache__/x.cpython-37.pyc"), new byte[]{1});
        write(cache.resolve("skills/x.pyc"), new byte[]{1});
        assertFalse(installer.health("plain").healthy());
        assertTrue(installer.health("plain").text(),
                installer.health("plain").text().contains("包内容与 plugins-lock.json 记录的摘要不一致"));
        assertTrue(installer.health("plain").text(), installer.health("plain").text().contains("包里有 Python 字节码缓存"));
        assertTrue("带字节码缓存的包不装载", new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled().commands.isEmpty());
        deleteTree(cache.resolve("skills/__pycache__"));
        Files.delete(cache.resolve("skills/x.pyc"));
        assertTrue(installer.health("plain").text(), installer.health("plain").healthy());
    }

    @Test public void aFailureHalfwayThroughRollsBackEverything() throws Exception {
        Assume.assumeTrue("靠 Windows 上「目录里有文件被打开时目录不能改名」制造事务中途的失败，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = dir("jar-rollback"), marketRoot = dir("market-rollback");
        source(marketRoot, "dep", "1.0.0", null);
        source(marketRoot, "app", "1.0.0", "{\"dep\":\"1.0.0\"}");
        PluginInstaller installer = marketInstaller(jar, marketRoot);
        assertTrue(installer.install("app").startsWith("已安装 app@1.0.0"));
        assertEquals(Arrays.asList("dep@1.0.0", "app@1.0.0"), installedNames(installer));
        PluginInstaller.Installed dep = installer.installed().get(0), app = installer.installed().get(1);
        String original = read(dep.cacheDir.resolve("commands/run.md"));

        // 市场把 dep 升到 1.0.1、app 改成要 1.0.1：重装 app = 先装 dep@1.0.1，再把 app 自己原地重装
        write(marketRoot.resolve("dep/.minion-plugin/plugin.json"), manifest("dep", "1.0.1", null));
        write(marketRoot.resolve("dep/commands/run.md"), "---\ndescription: 跑一下\n---\n执行：dep 第二版");
        write(marketRoot.resolve("app/.minion-plugin/plugin.json"), manifest("app", "1.0.0", "{\"dep\":\"1.0.1\"}"));

        // app 的旧版本目录里有文件被占用：装到它这一步时挪不动旧目录；这之前 dep@1.0.1 已经落位
        try (java.io.FileInputStream held = new java.io.FileInputStream(
                app.cacheDir.resolve("skills/x/SKILL.md").toFile())) {
            String failed = installer.install("app");
            assertTrue(failed, failed.startsWith("安装失败") && failed.contains("已保留原版本"));
        }
        assertEquals(Arrays.asList("dep@1.0.0", "app@1.0.0"), installedNames(installer));
        assertEquals("dep 的旧版本原样保留", original, read(dep.cacheDir.resolve("commands/run.md")));
        assertFalse("事务里先装上的 dep@1.0.1 撤掉了", Files.exists(dep.cacheDir.getParent().resolve("1.0.1")));
        for (PluginInstaller.Health health : installer.health()) assertTrue(health.text(), health.healthy());
        for (PluginInstaller.Installed i : installer.installed())
            for (String child : children(i.cacheDir.getParent()))
                assertFalse("备份与暂存目录都清掉了: " + child, child.startsWith(".backup-") || child.startsWith(".installing-"));
        assertNoStagingLeft(installer);

        // 占用解除后重装成功：dep 换成第二版
        String reinstalled = installer.install("app");
        assertTrue(reinstalled, reinstalled.startsWith("已安装 app@1.0.0") && reinstalled.contains("自动安装了依赖 dep@1.0.1"));
        assertEquals(Arrays.asList("dep@1.0.1", "app@1.0.0"), installedNames(installer));
        assertTrue("dep 第二版换上了", read(installer.installed().get(0).cacheDir.resolve("commands/run.md"))
                .endsWith("执行：dep 第二版"));
    }
}
