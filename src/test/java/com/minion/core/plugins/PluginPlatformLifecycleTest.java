package com.minion.core.plugins;

import com.minion.core.security.ProjectTrustStore;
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
        // Python 首次 import 生成的缓存不算包内容
        write(tampered.getParent().resolve("__pycache__/x.cpython-37.pyc"), new byte[]{1, 2, 3});
        Files.delete(tampered.getParent().getParent().resolve("snuck-in.md"));
        assertTrue(installer.health("demo").text(), installer.health("demo").healthy());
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
}
