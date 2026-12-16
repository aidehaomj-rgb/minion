package com.minion.core.plugins;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP19：三个内网插件包在开发机上的验收（开发说明 WP19 第 1、4、5 条里这台机器上做得成的部分）。
 * 三个包在 {@code plugins/} 下——那是没入库的用户文件，所以这一组只在它存在的开发机上跑，干净检出上跳过。
 * 这一组只读 {@code plugins/}：签名、篡改、打包都在临时目录里的副本上做，不改原包。
 * 做的是：体检通过、清单里的 SHA-256 逐个文件核对、打成离线包隔离导入、锁文件里的包级摘要、
 * 临时密钥的签发演练（强制验签下签过的装得上、被改过的和没签的装不上）。
 * 没做的：Win7 + 8u222、真实内网模型、企业真实密钥、Maven 离线仓库（见验收报告）。
 */
public class IntranetPackagesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    static final String[] PACKAGES = {"intranet-office-workflows", "intranet-repo-audit", "offline-java-toolkit"};

    /** plugins/ 目录（测试的工作目录是仓库根） */
    public static Path pluginsDir() {
        return Paths.get("plugins");
    }

    /** 三个包不齐就跳过整项（干净检出上没有它们） */
    public static void assumePackages() {
        StringBuilder missing = new StringBuilder();
        for (String name : PACKAGES)
            if (!Files.isRegularFile(pluginsDir().resolve(name).resolve(".minion-plugin").resolve("plugin.json")))
                missing.append(' ').append(name);
        Assume.assumeTrue("plugins/ 下没有这三个内网包（它是没入库的用户文件，这一组只在有它的开发机上跑）:" + missing,
                missing.length() == 0);
    }

    static JsonObject manifestOf(Path plugin) throws IOException {
        return JsonParser.parseString(new String(Files.readAllBytes(
                plugin.resolve(".minion-plugin").resolve("plugin.json")), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    /** 拷一份包到 dest（不改原包） */
    public static Path copyOf(Path plugin, Path dest) throws IOException {
        final List<Path> files = new ArrayList<Path>();
        Files.walkFileTree(plugin, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        for (Path file : files) {
            Path target = dest.resolve(plugin.relativize(file).toString());
            Files.createDirectories(target.getParent());
            Files.copy(file, target);
        }
        return dest;
    }

    private static PluginInstaller installer(Path jar, boolean requireSignature) {
        return new PluginInstaller(jar, new PluginMarketplace(jar), requireSignature);
    }

    private static PluginInstaller.Installed named(List<PluginInstaller.Installed> installed, String name) {
        for (PluginInstaller.Installed i : installed) if (i.name.equals(name)) return i;
        return null;
    }

    @Test public void eachRealPackagePassesTheValidatorAndEveryListedHashMatches() throws Exception {
        assumePackages();
        Path scratch = tmp.newFolder("scratch").toPath();
        String[] expected = {"空跑装载：装得上——技能 3、命令 3、子代理定义 1", "可执行能力 2 项（权限声明之外）",
                "可执行能力 4 项（权限声明之外）"};
        for (int i = 0; i < PACKAGES.length; i++) {
            String name = PACKAGES[i];
            Path plugin = pluginsDir().resolve(name);
            // 清单里的 SHA-256 逐个文件独立算一遍
            JsonObject integrity = manifestOf(plugin).getAsJsonObject("integrity");
            assertTrue(name, integrity != null && integrity.size() > 0);
            for (Map.Entry<String, JsonElement> entry : integrity.entrySet())
                assertEquals(name + ": " + entry.getKey(), entry.getValue().getAsString(),
                        GoldenPlugin.sha256(plugin.resolve(entry.getKey())));

            Path jar = tmp.newFolder("jar-" + name).toPath();
            PluginValidator.Report report = PluginValidator.validate(installer(jar, false), true, plugin, scratch);
            assertTrue(report.text(), report.valid() && report.loaded);
            assertEquals(name, report.name);
            assertEquals("1.0.0", report.version);
            assertTrue(report.text(), report.text().contains(expected[i]));
            assertTrue("报告里有包级摘要（验收报告记的就是它）" + report.text(),
                    report.text().contains("包级 SHA-256（装机后记进 plugins-lock.json 的那一个）: " + PluginLock.packageSha256(plugin)));
            assertTrue("三个包都没声明 apiVersion：体检提醒它按旧包对待" + report.text(),
                    report.text().contains("没声明 apiVersion（按旧包对待）"));
            assertTrue("三个包都没有签名：体检说清 integrity 不证明是谁发布的" + report.text(),
                    report.text().contains("没有数字签名：integrity 清单只证明包里的内容和清单一致，不证明是谁发布的"));
        }
    }

    @Test public void eachRealPackageImportsFromAZipInIsolationAndTheLockRecordsItsDigest() throws Exception {
        assumePackages();
        for (String name : PACKAGES) {
            Path source = pluginsDir().resolve(name);
            Path copy = copyOf(source, tmp.newFolder("src-" + name).toPath().resolve(name));
            Path zip = GoldenPlugin.zip(copy, tmp.getRoot().toPath().resolve("zips").resolve(name + "-1.0.0.zip"));
            Path jar = tmp.newFolder("jar-" + name).toPath();
            PluginInstaller installer = installer(jar, false);

            String result = installer.installArchive(zip);
            JsonObject integrity = manifestOf(source).getAsJsonObject("integrity");
            assertTrue(result, result.startsWith("已安装 " + name + "@1.0.0（离线包 "));
            assertTrue(result, result.contains("；integrity 清单 " + integrity.size() + " 项全部核对通过"));
            assertEquals(1, installer.installed().size());
            PluginInstaller.Installed installed = named(installer.installed(), name);
            assertEquals(name, installed.name);
            assertEquals("1.0.0", installed.version);
            assertTrue(installed.enabled);

            // 装进去的每个文件和源包里的是同一份内容；锁文件里的包级摘要 = 源包目录的摘要
            for (Map.Entry<String, JsonElement> entry : integrity.entrySet())
                assertEquals(name + " 装进去的 " + entry.getKey(), entry.getValue().getAsString(),
                        GoldenPlugin.sha256(installed.cacheDir.resolve(entry.getKey())));
            Map<String, PluginLock.Entry> lock = new PluginLock(jar.resolve(".minion").resolve("plugins")).read();
            PluginLock.Entry entry = lock.get(name);
            assertNotNull("锁文件里有它", entry);
            assertEquals("1.0.0", entry.version);
            assertEquals("锁文件里的包级摘要和源包目录的一致", PluginLock.packageSha256(source), entry.sha256);
            assertEquals("这台机器上只装了它，锁文件里就只有它", 1, lock.size());
        }
    }

    /** 验收报告里记的包级摘要就是这三个包现在的（包改了之后报告要重写，这一项守着） */
    @Test public void theAcceptanceReportListsTheDigestsOfTheRealPackages() throws Exception {
        assumePackages();
        String report = new String(Files.readAllBytes(
                Paths.get("docs", "superpowers", "specs", "2026-12-13-内网插件包验收报告.md")), StandardCharsets.UTF_8);
        for (String name : PACKAGES)
            assertTrue("验收报告里 " + name + " 的包级摘要对不上（包改了之后要重写报告）",
                    report.contains("| `" + name + "` | " + PluginManifest.load(pluginsDir().resolve(name)).version
                            + " | `" + PluginLock.packageSha256(pluginsDir().resolve(name)) + "` |"));
    }

    @Test public void signingRehearsalWithAThrowawayKey() throws Exception {
        assumePackages();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, new SecureRandom());
        KeyPair pair = generator.generateKeyPair();

        Path work = tmp.newFolder("work").toPath();
        Path signedZip = work.resolve("signed.zip"), unsignedZip = work.resolve("unsigned.zip"), tamperedZip = work.resolve("tampered.zip"),
                manifestZip = work.resolve("manifest-edited.zip");
        Path source = pluginsDir().resolve("intranet-repo-audit");
        JsonObject integrity = manifestOf(source).getAsJsonObject("integrity");

        // 管理员签发（开发机上的演练：临时密钥，不是企业的钥）：先封好清单，再签 plugin.json
        Path signed = copyOf(source, work.resolve("signed").resolve("intranet-repo-audit"));
        byte[] manifest = Files.readAllBytes(signed.resolve(".minion-plugin").resolve("plugin.json"));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate());
        signer.update(manifest);
        Files.write(signed.resolve(".minion-plugin").resolve("signature.sig"), signer.sign());
        GoldenPlugin.zip(signed, signedZip);

        Path unsigned = copyOf(source, work.resolve("unsigned").resolve("intranet-repo-audit"));
        GoldenPlugin.zip(unsigned, unsignedZip);

        Path tampered = copyOf(signed, work.resolve("tampered").resolve("intranet-repo-audit"));
        Files.write(tampered.resolve("scripts/release_audit.sh"),
                "echo 改过了\r\n".getBytes(StandardCharsets.UTF_8));
        GoldenPlugin.zip(tampered, tamperedZip);

        Path manifestEdited = copyOf(signed, work.resolve("manifest-edited").resolve("intranet-repo-audit"));
        JsonObject edited = manifestOf(manifestEdited);
        edited.addProperty("description", "签完之后又改了说明");
        Files.write(manifestEdited.resolve(".minion-plugin").resolve("plugin.json"),
                edited.toString().getBytes(StandardCharsets.UTF_8));
        GoldenPlugin.zip(manifestEdited, manifestZip);

        // 没下发公钥的机器：签了名却没有一把受信公钥验得过——按被篡改处理，强不强制验签都装不上（公钥撤销之后就是这个效果）
        Path blind = tmp.newFolder("jar-blind").toPath();
        String refusedStrict = installer(blind, true).installArchive(signedZip);
        String refusedLenient = installer(blind, false).installArchive(signedZip);
        for (String refused : new String[]{refusedStrict, refusedLenient})
            assertTrue(refused, refused.startsWith("安装失败（离线包校验）: ") && refused.contains("插件包的数字签名无效"));
        assertTrue("被拒的那两次一个都没装上", installer(blind, false).installed().isEmpty());

        // 下发公钥的机器：强制验签下签过的装得上，并且说清是验过的
        Path trusting = tmp.newFolder("jar-trusting").toPath();
        Path keys = Files.createDirectories(trusting.resolve(".minion").resolve("trusted-keys"));
        Files.write(keys.resolve("vendor-test.pub"), pair.getPublic().getEncoded());
        String accepted = installer(trusting, true).installArchive(signedZip);
        assertTrue(accepted, accepted.startsWith("已安装 intranet-repo-audit@1.0.0（离线包 ") && accepted.contains("验签: 通过（"));
        // 不把没签名的 ZIP 当成签过名的包：强制验签下装不上
        String unsignedResult = installer(trusting, true).installArchive(unsignedZip);
        assertTrue(unsignedResult, unsignedResult.startsWith("安装失败（离线包校验）: ") && unsignedResult.contains("插件包没有数字签名"));
        // 被改过的（签名盖不住的那个文件被改：清单对不上）
        String tamperedResult = installer(trusting, true).installArchive(tamperedZip);
        assertTrue(tamperedResult, tamperedResult.startsWith("安装失败（离线包校验）: ") && tamperedResult.contains("SHA-256 不匹配: scripts/release_audit.sh"));
        // 签完之后又改了 plugin.json：签名验不过
        String editedResult = installer(trusting, true).installArchive(manifestZip);
        assertTrue(editedResult, editedResult.startsWith("安装失败（离线包校验）: ") && editedResult.contains("插件包的数字签名无效"));
        assertEquals("被拒的那几次一个都没装上", 1, installer(trusting, true).installed().size());
        // 源包没被这一组动过
        assertEquals(integrity.get("scripts/release_audit.sh").getAsString(),
                GoldenPlugin.sha256(source.resolve("scripts/release_audit.sh")));
        assertFalse(Files.exists(source.resolve(".minion-plugin/signature.sig")));
    }
}
