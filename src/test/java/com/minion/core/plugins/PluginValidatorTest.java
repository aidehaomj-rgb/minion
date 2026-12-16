package com.minion.core.plugins;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP18：作者用的包体检（{@link PluginValidator}）——golden 包通过；离线包走安装器同一个解压例程；
 * 打包脚本的规矩逐条对齐；装载时会跳过的问题照实报；验签与强制验签照配置来；敏感值不进输出；
 * 必填的用户配置用占位值代填只为让空跑走得过去；跑完不留东西、不碰程序目录。
 */
public class PluginValidatorTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path jar;
    private Path scratch;

    @Before public void setUp() throws IOException {
        jar = tmp.newFolder("jar").toPath();
        scratch = tmp.newFolder("scratch").toPath();
    }

    private PluginInstaller installer(boolean requireSignature) {
        return new PluginInstaller(jar, new PluginMarketplace(jar), requireSignature);
    }

    private PluginValidator.Report validate(Path target, boolean requireSignature) {
        return PluginValidator.validate(installer(requireSignature), true, target, scratch);
    }

    private Path golden(String folder) throws IOException {
        return GoldenPlugin.sealed(tmp.newFolder(folder).toPath().resolve(GoldenPlugin.NAME));
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean has(Iterable<String> lines, String needle) {
        for (String line : lines) if (line.contains(needle)) return true;
        return false;
    }

    private static String joined(Iterable<String> lines) {
        StringBuilder out = new StringBuilder();
        for (String line : lines) out.append(line).append(" | ");
        return out.toString();
    }

    private interface Mutation { void run(Path plugin) throws Exception; }

    /** 拷一份 golden、改坏、再封上清单（清单和改坏之后的内容一致，报出来的就只是改坏的那一处） */
    private String errorsAfter(String folder, Mutation mutation) throws Exception {
        Path plugin = GoldenPlugin.copy(tmp.newFolder(folder).toPath().resolve(GoldenPlugin.NAME));
        mutation.run(plugin);
        GoldenPlugin.seal(plugin);
        return joined(validate(plugin, false).errors());
    }

    private static final String DECLARATION = "{\"name\":\"stamp\",\"description\":\"d\",\"runtime\":\"cmd\",\"entry\":\"scripts/stamp.cmd\","
            + "\"readOnly\":true,\"parameters\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}}";

    @Test public void theGoldenPackagePassesAndTheReportSaysWhatItDeclares() throws Exception {
        Path golden = golden("g");
        PluginValidator.Report report = validate(golden, false);
        assertTrue(report.text(), report.valid());
        assertTrue(report.text(), report.loaded);
        assertEquals(GoldenPlugin.NAME, report.name);
        assertEquals(GoldenPlugin.VERSION, report.version);
        assertTrue(report.text(), report.text().startsWith("插件 golden-demo@1.0.0：体检通过"));
        assertTrue("报告里有包级摘要，就是装机后记进锁文件的那一个（验收报告、机器之间核对用）",
                has(report.facts(), "包级 SHA-256（装机后记进 plugins-lock.json 的那一个）: " + PluginLock.packageSha256(golden)));
        assertTrue(report.text(), has(report.notices(), "没有数字签名：integrity 清单只证明包里的内容和清单一致，不证明是谁发布的"));
        assertTrue(report.text(), has(report.notices(), "plugins.requireSignature=false，现在不强制验签"));
        assertFalse("封了清单就不再提醒没有清单", has(report.notices(), "没有 integrity 清单"));
        assertTrue(report.text(), has(report.facts(), "空跑装载：装得上——技能 1、命令 1、子代理定义 1"));
        assertTrue(report.text(), has(report.facts(), "按插件 API \"1\" 写的"));
        assertTrue(report.text(), has(report.facts(), "要的宿主版本 minionVersion: \">=2.4.0\""));
        assertTrue(report.text(), has(report.facts(), "权限声明：读取范围: workspace；写入范围: workspace；执行本地命令: 是；联网: 无；MCP: 否"));
        assertTrue(report.text(), has(report.facts(), "声明了 pluginData：装载时发放数据目录"));
        assertTrue(report.text(), has(report.facts(), "可执行能力 2 项（权限声明之外），装上去之后要先批准："));
        assertTrue(report.text(), has(report.facts(), "脚本工具") && has(report.facts(), "stamp"));
        assertTrue(report.text(), has(report.facts(), "Hook SessionStart"));
        assertFalse("没声明用户配置就不提", has(report.notices(), "声明了用户配置"));
        assertFalse("程序目录里什么都不建：安装、数据目录都没碰",
                Files.exists(jar.resolve(".minion/plugins")) || Files.exists(jar.resolve(".minion/trust.json")));
    }

    @Test public void aZipIsCheckedThroughTheInstallersOwnExtraction() throws Exception {
        Path plugin = golden("g");
        Path zip = GoldenPlugin.zip(plugin, tmp.getRoot().toPath().resolve("golden-demo-1.0.0.zip"));
        PluginValidator.Report fromZip = validate(zip, false);
        PluginValidator.Report fromDir = validate(plugin, false);
        assertTrue(fromZip.text(), fromZip.valid() && fromZip.loaded);
        assertEquals(GoldenPlugin.NAME, fromZip.name);
        assertTrue(fromZip.text(), has(fromZip.facts(), "离线包 golden-demo-1.0.0.zip（解压后"));
        assertEquals("离线包和目录的结论一样（差的那一行只是说它是离线包）",
                joined(fromDir.errors()) + joined(fromDir.notices()), joined(fromZip.errors()) + joined(fromZip.notices()));
        assertTrue(fromZip.text(), has(fromZip.facts(), "空跑装载：装得上——技能 1、命令 1、子代理定义 1"));
        assertTrue("离线包和目录的包级摘要一样（解压出来的内容和目录里的是同一份）",
                has(fromZip.facts(), "包级 SHA-256（装机后记进 plugins-lock.json 的那一个）: " + PluginLock.packageSha256(plugin)));
    }

    @Test public void aZipWithATravellingEntryIsRefusedByTheSharedExtraction() throws Exception {
        Path zip = tmp.getRoot().toPath().resolve("evil.zip");
        try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(zip))) {
            archive.putNextEntry(new ZipEntry(GoldenPlugin.NAME + "/.minion-plugin/plugin.json"));
            archive.write(("{\"name\":\"" + GoldenPlugin.NAME + "\",\"version\":\"1.0.0\",\"description\":\"d\"}").getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.putNextEntry(new ZipEntry(GoldenPlugin.NAME + "/../evil.txt"));
            archive.write("x".getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
        }
        PluginValidator.Report report = validate(zip, false);
        assertFalse(report.text(), report.valid());
        assertTrue(report.text(), has(report.errors(), "压缩包条目 golden-demo/../evil.txt 含 . 或 .. 路径段（路径穿越）"));
    }

    @Test public void theBuildScriptsRulesAreMirroredOneByOne() throws Exception {
        Path renamed = GoldenPlugin.sealed(tmp.newFolder("renamed").toPath().resolve("other-name"));
        PluginValidator.Report renameReport = validate(renamed, false);
        assertTrue(renameReport.text(),
                has(renameReport.errors(), "manifest 的 name（golden-demo）与目录名（other-name）不一致"));

        assertTrue(errorsAfter("v", p -> GoldenPlugin.withManifest(p, "version", "1.0")).contains("版本号须是 X.Y.Z"));
        assertTrue(errorsAfter("v2", p -> GoldenPlugin.withManifest(p, "version", "1.0.0+build")).contains("版本号须是 X.Y.Z"));
        assertTrue(errorsAfter("v3", p -> GoldenPlugin.withManifest(p, "version", "01.0.0")).contains("版本号须是 X.Y.Z"));
        assertTrue("打包脚本认的预发布写法通过",
                !errorsAfter("v4", p -> GoldenPlugin.withManifest(p, "version", "1.0.0-rc.1")).contains("版本号须是 X.Y.Z"));

        assertTrue(errorsAfter("t1", p -> write(p.resolve("tools/stamp.json"), DECLARATION.replace("\"stamp\"", "\"1bad\"")))
                .contains("tools/stamp.json：name 须以字母开头"));
        assertTrue(errorsAfter("t2", p -> write(p.resolve("tools/stamp.json"), DECLARATION.replace("\"cmd\"", "\"ruby\"")))
                .contains("runtime 只支持 python / cmd / powershell / bash（现在是 ruby）"));
        assertTrue(errorsAfter("t3", p -> write(p.resolve("tools/stamp.json"), DECLARATION.replace("scripts/stamp.cmd", "../outside.cmd")))
                .contains("入口脚本不存在，或不在包目录里（entry: ../outside.cmd）"));
        assertTrue(errorsAfter("t4", p -> write(p.resolve("tools/stamp.json"),
                DECLARATION.replaceAll("\"properties\":\\{\"name\":\\{\"type\":\"string\"}\\},\"required\":\\[\"name\"\\]", "\"properties\":[]")))
                .contains("parameters 须是带 properties 的 JSON Schema 对象"));
        assertTrue(errorsAfter("t5", p -> write(p.resolve("tools/stamp.json"), DECLARATION.replace("\"required\":[\"name\"]", "\"required\":[\"nope\"]")))
                .contains("required 里的 nope 没有在 properties 里声明"));
        assertTrue(errorsAfter("t6", p -> write(p.resolve("tools/stamp.json"), DECLARATION.replace("\"readOnly\":true", "\"readOnly\":false")))
                .contains("非只读工具（readOnly: false）必须 highRisk=true"));
        assertTrue("非只读 + highRisk=true 是打包脚本认的写法",
                !errorsAfter("t7", p -> write(p.resolve("tools/stamp.json"),
                        DECLARATION.replace("\"readOnly\":true", "\"readOnly\":false,\"highRisk\":true"))).contains("highRisk=true"));

        assertTrue(errorsAfter("s", p -> write(p.resolve("skills/greet/SKILL.md"), "---\nname: greet\n---\n正文\n"))
                .contains("skills/greet/SKILL.md 的 frontmatter 缺少 description:"));
        assertTrue(errorsAfter("s2", p -> write(p.resolve("skills/greet/SKILL.md"), "没有 frontmatter 的正文\n"))
                .contains("skills/greet/SKILL.md 的 frontmatter 不完整"));
        assertTrue("技能目录下面再嵌一层的技能也查", errorsAfter("s3", p -> write(p.resolve("skills/team/nested/SKILL.md"), "---\nname: nested\n---\n正文\n"))
                .contains("skills/team/nested/SKILL.md 的 frontmatter 缺少 description:"));
        assertTrue(errorsAfter("c", p -> write(p.resolve("commands/hello.md"), "---\nargument-hint: [名字]\n---\n正文\n"))
                .contains("commands/hello.md 的 frontmatter 缺少 description:"));
        assertTrue(errorsAfter("a", p -> write(p.resolve("agents/reviewer.md"), "---\ndescription: d\n---\n正文\n"))
                .contains("agents/reviewer.md 的 frontmatter 缺少 name:"));

        final String many = errorsAfter("many", p -> {
            for (int i = 1; i <= PluginValidator.MAX_TOOL_DECLARATIONS + 1; i++)
                write(p.resolve("tools/t" + String.format("%02d", i) + ".json"), DECLARATION.replace("\"stamp\"", "\"t" + i + "\""));
        });
        assertTrue(many, many.contains("tools/ 下的脚本工具声明超过 16 个（18 个）")
                && many.contains("一个插件最多声明 16 个脚本工具"));
    }

    /** golden 第一版把参数占位符写成了 ${ARGUMENTS}：minion 只认 $ARGUMENTS，写错的占位符会原样发给模型——体检要报出来 */
    @Test public void aCommandWhoseArgumentPlaceholderIsMisspeltIsReported() throws Exception {
        assertTrue("golden 自己的命令用的是 $ARGUMENTS",
                new String(Files.readAllBytes(golden("placeholder").resolve("commands/hello.md")), StandardCharsets.UTF_8)
                        .contains("$ARGUMENTS 问好"));
        assertTrue(errorsAfter("misspelt", p -> write(p.resolve("commands/hello.md"),
                "---\ndescription: d\n---\n向 ${ARGUMENTS} 问好。\n"))
                .contains("commands/hello.md：参数占位符写成了 ${ARGUMENTS}——minion 只认 $ARGUMENTS"));
        assertFalse("技能、子代理的正文不受这一条管（那里本来就不替换参数）",
                errorsAfter("not-a-command", p -> write(p.resolve("agents/reviewer.md"),
                        "---\nname: reviewer\ndescription: d\n---\n看 ${ARGUMENTS}\n")).contains("参数占位符"));
    }

    /** 依赖：先查声明的写法，再用安装器同一个解析器对着这台机器的已安装插件和登记的市场解一遍——只读，不安装 */
    @Test public void dependenciesAreCheckedByShapeThenResolvedAgainstThisMachineWithoutInstalling() throws Exception {
        // 写法：名字不是安全目录段、版本要求写得不对；写法不对就不去解析
        final String bad = errorsAfter("dep-bad", p -> GoldenPlugin.withManifestMember(p, "dependencies",
                "{\"-nope\":\"1.0.0\",\"helper\":\"abc\"}"));
        assertTrue(bad, bad.contains("dependencies 里的 -nope：插件名须为安全目录段")
                && bad.contains("dependencies 里 helper 的版本要求写得不对（现在是 abc）"));
        assertFalse(bad, bad.contains("依赖解析不出来"));

        // 这台机器上没有这个依赖 / 自己依赖自己：都是「在这里装不上」
        assertTrue(errorsAfter("dep-missing", p -> GoldenPlugin.withManifestMember(p, "dependencies", "{\"helper\":\"^1.0.0\"}"))
                .contains("依赖解析不出来（装机之前要先解决）：缺少依赖 helper（本地市场无此插件，禁止联网解析）"));
        assertTrue(errorsAfter("dep-cycle", p -> GoldenPlugin.withManifestMember(p, "dependencies", "{\"golden-demo\":\"*\"}"))
                .contains("依赖解析不出来（装机之前要先解决）：循环依赖"));

        // 市场里有：解析得出来，说清装的时候要一起装它；体检不安装
        Path helper = GoldenPlugin.copy(tmp.newFolder("dep-ok").toPath().resolve("helper"));
        GoldenPlugin.withManifest(helper, "name", "helper");
        GoldenPlugin.seal(helper);
        Path withDep = GoldenPlugin.copy(tmp.newFolder("dep-with").toPath().resolve(GoldenPlugin.NAME));
        GoldenPlugin.withManifestMember(withDep, "dependencies", "{\"helper\":\"^1.0.0\"}");
        GoldenPlugin.seal(withDep);
        Path jar = tmp.newFolder("dep-jar").toPath();
        PluginMarketplace marketplace = new PluginMarketplace(jar);
        assertEquals("已登记市场 local（directory）", marketplace.add("local", "directory", helper.getParent().toString()));
        PluginValidator.Report found =
                PluginValidator.validate(new PluginInstaller(jar, marketplace, false), true, withDep, scratch);
        assertTrue(found.text(), found.valid() && found.loaded);
        assertTrue(found.text(), has(found.facts(), "依赖 1 项，在这台机器上解析得出来：装的时候要一起装 helper@1.0.0"));
        assertFalse("体检不安装依赖（市场登记目录是登记市场时建的，和体检无关）",
                !new PluginInstaller(jar, marketplace).installed().isEmpty()
                        || Files.exists(jar.resolve(".minion/plugins/cache")) || Files.exists(jar.resolve(".minion/plugins/data")));

        // 已安装且版本满足：沿用；安装记录一个字节都没动
        String installed = new PluginInstaller(jar, marketplace).install("helper");
        assertTrue(installed, installed.startsWith("已安装 helper@1.0.0"));
        Path lock = jar.resolve(".minion").resolve("plugins").resolve("plugins-lock.json");
        assertTrue("装完有锁文件", Files.isRegularFile(lock));
        byte[] before = Files.readAllBytes(lock);
        PluginValidator.Report reused =
                PluginValidator.validate(new PluginInstaller(jar, marketplace, false), true, withDep, scratch);
        assertTrue(reused.text(), reused.valid());
        assertTrue(reused.text(), has(reused.facts(), "依赖 1 项，在这台机器上解析得出来：沿用已安装的 helper"));
        assertArrayEquals("体检不动安装记录", before, Files.readAllBytes(lock));
        assertEquals(1, new PluginInstaller(jar, marketplace).installed().size());
    }

    @Test public void whatTheLoaderWouldSkipIsReportedAsWell() throws Exception {
        assertTrue(errorsAfter("h", p -> write(p.resolve("hooks/hooks.json"), "{\"hooks\": {\"No such Event\": []}}"))
                .contains("hooks/hooks.json 无效"));
        assertTrue(errorsAfter("e", p -> write(p.resolve("tools/stamp.json"), DECLARATION.replace("\"readOnly\":true",
                "\"readOnly\":true,\"env\":{\"MINION_HOME\":\"required\"}"))).contains("已跳过"));
        assertTrue(errorsAfter("l", p -> GoldenPlugin.withManifestMember(p, "lspServers", "{\"java\":\"jdtls\"}"))
                .contains("[plugin.unsupported] 插件 golden-demo 声明了 lspServers（java）"));
        assertTrue(errorsAfter("cmd", p -> write(p.resolve("commands/with space.md"), "---\ndescription: d\n---\n正文\n"))
                .contains("命令 with space.md 已跳过：名字不能为空，也不能含空白、冒号或斜杠"));
        assertTrue("改了封上清单之后的文件：清单对不上也是不合格",
                has(validate(changedAfterSealing(), false).errors(), "SHA-256 不匹配: skills/greet/SKILL.md"));
    }

    private Path changedAfterSealing() throws IOException {
        Path plugin = golden("changed");
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 改过了\n---\n正文\n");
        return plugin;
    }

    @Test public void signingIsReportedAndEnforcedTheWayTheConfigSays() throws Exception {
        KeyPair pair = keyPair();
        Path signed = golden("signed");
        sign(pair.getPrivate(), signed);
        trust(pair.getPublic(), "vendor.pub");

        PluginValidator.Report verified = validate(signed, false);
        assertTrue(verified.text(), verified.valid());
        assertTrue(verified.text(), has(verified.facts(), "数字签名验过了（公钥 vendor.pub）"));
        assertFalse(verified.text(), has(verified.notices(), "没有数字签名"));

        Path unsigned = golden("unsigned");
        PluginValidator.Report strict = validate(unsigned, true);
        assertTrue("强制验签的时候没签名装不上", has(strict.errors(), "插件包没有数字签名"));
        assertFalse("空跑的结论和包校验是同一个口径（沙箱里也按这台机器的强制验签）: " + strict.text(), strict.loaded);
        PluginValidator.Report lenient = validate(unsigned, false);
        assertTrue(lenient.text(), lenient.valid());
        assertTrue(lenient.text(), has(lenient.notices(), "plugins.requireSignature=false，现在不强制验签"));

        Path tampered = golden("tampered");
        sign(pair.getPrivate(), tampered);
        write(tampered.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 改过了\n---\n正文\n");
        PluginValidator.Report tamperReport = validate(tampered, false);
        assertFalse(tamperReport.text(), tamperReport.valid());
        assertTrue(tamperReport.text(), has(tamperReport.errors(), "SHA-256 不匹配: skills/greet/SKILL.md"));
        // 同一条不合格只报一遍：用包校验自己的话，不再套一层装载器的复述（「X（目录）不予装载：…」）
        assertEquals("不合格的条数", 1, tamperReport.errors().size());
        assertFalse(tamperReport.text(), tamperReport.text().contains("不予装载"));
        assertTrue(tamperReport.text(), has(tamperReport.facts(), "空跑装载：没装上——技能 0、命令 0、子代理定义 0"));
        assertFalse(tamperReport.text(), tamperReport.loaded);

        Path foreign = golden("foreign");
        KeyPair other = keyPair();
        sign(other.getPrivate(), foreign);
        PluginValidator.Report unknownKey = validate(foreign, false);
        assertFalse("签了名却没有一把受信公钥验得过：按被篡改处理，不管强不强制验签", unknownKey.valid());
        assertTrue(unknownKey.text(), has(unknownKey.errors(), "插件包的数字签名无效"));
    }

    @Test public void sensitiveValuesNeverReachTheReport() throws Exception {
        Path plugin = GoldenPlugin.copy(tmp.newFolder("secret").toPath().resolve(GoldenPlugin.NAME));
        GoldenPlugin.withManifestMember(plugin, "userConfig", "{\"baseUrl\":{\"type\":\"string\",\"required\":true},"
                + "\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true}}");
        GoldenPlugin.withManifestMember(plugin, "mcpServers", "{\"golden\":{\"command\":\"cmd\",\"args\":[\"/c\",\"echo\"],"
                + "\"env\":{\"GOLDEN_TOKEN\":\"TOPSECRET-LITERAL-9f3a\",\"PLAIN\":\"visible-value-7b\"}}}");
        GoldenPlugin.withManifestMember(plugin, "permissions", "{\"fsRead\":[\"workspace\"],\"fsWrite\":[\"workspace\"],\"exec\":true,\"mcp\":true}");
        GoldenPlugin.seal(plugin);

        PluginValidator.Report report = validate(plugin, false);
        assertTrue(report.text(), report.valid() && report.loaded);
        String text = report.text();
        assertFalse("MCP env 里的字面值不出现", text.contains("TOPSECRET-LITERAL-9f3a") || text.contains("visible-value-7b"));
        assertTrue("变量名出现", text.contains("GOLDEN_TOKEN"));
        assertTrue(text, has(report.notices(), "声明了用户配置 2 项（必填 2、敏感 1）：baseUrl（string，必填）、apiKey（string，必填，敏感）"));
        assertTrue(text, has(report.facts(), "体检时给 2 个必填配置项代填了占位值"));
        assertTrue("声明了 userConfig 的包也空跑到了脚本工具和 MCP", has(report.facts(), "可执行能力") && text.contains("MCP"));
    }

    @Test public void aRequiredValueNobodyCanGuessStopsTheDryRunAndSaysSo() throws Exception {
        Path plugin = GoldenPlugin.copy(tmp.newFolder("unguessable").toPath().resolve(GoldenPlugin.NAME));
        GoldenPlugin.withManifestMember(plugin, "userConfig", "{\"code\":{\"type\":\"string\",\"required\":true,\"pattern\":\"^v[0-9]+$\"}}");
        GoldenPlugin.seal(plugin);
        PluginValidator.Report report = validate(plugin, false);
        assertFalse(report.text(), report.valid());
        assertFalse(report.text(), report.loaded);
        assertTrue(report.text(), has(report.errors(), "空跑没装上——用户配置不齐，或必填项在体检里代填不了: 插件 golden-demo 缺少必填配置: code"));
        assertTrue(report.text(), has(report.facts(), "空跑装载：没装上——技能 0、命令 0、子代理定义 0"));
    }

    /** 没封清单的包照样装得上，但体检要提醒：文件不在任何清单的覆盖之下，装上去之后被改了也看不出来 */
    @Test public void anUnsealedPackageIsValidButIsToldItHasNoIntegrityList() throws Exception {
        PluginValidator.Report report =
                validate(GoldenPlugin.copy(tmp.newFolder("unsealed").toPath().resolve(GoldenPlugin.NAME)), false);
        assertTrue(report.text(), report.valid() && report.loaded);
        assertTrue(report.text(), has(report.notices(), "没有 integrity 清单：包里的文件不在任何清单的覆盖之下"));
        assertTrue("没签名的提醒也还在", has(report.notices(), "没有数字签名"));
    }

    @Test public void nothingIsLeftBehindAndTheRealInstallationIsUntouched() throws Exception {
        Path plugin = golden("g");
        KeyPair pair = keyPair();
        sign(pair.getPrivate(), plugin);
        trust(pair.getPublic(), "vendor.pub");
        PluginValidator.Report report = validate(plugin, false);
        assertTrue(report.text(), report.valid() && report.loaded);
        try (java.nio.file.DirectoryStream<Path> left = Files.newDirectoryStream(scratch)) {
            for (Path path : left) fail("体检跑完还留着临时目录: " + path);
        }
        assertFalse(Files.exists(jar.resolve(".minion/plugins")));
        assertEquals("程序目录的受信公钥只有带进去的那一把", "vendor.pub",
                jar.resolve(".minion/trusted-keys").toFile().list()[0]);
    }

    @Test public void aMissingOrBrokenTargetIsReportedNotThrown() throws Exception {
        PluginValidator.Report missing = validate(tmp.getRoot().toPath().resolve("no-such-dir"), false);
        assertFalse(missing.valid());
        assertTrue(missing.text(), has(missing.errors(), "找不到插件目录或离线包"));

        Path broken = tmp.newFolder("broken").toPath().resolve(GoldenPlugin.NAME);
        write(broken.resolve(".minion-plugin/plugin.json"), "{ 不是 JSON");
        PluginValidator.Report report = validate(broken, false);
        assertFalse(report.valid());
        assertTrue(report.text(), has(report.errors(), "manifest 读不出来"));

        Path empty = tmp.newFolder("empty-zip").toPath().resolve("empty.zip");
        try (ZipOutputStream ignored = new ZipOutputStream(Files.newOutputStream(empty))) { }
        PluginValidator.Report zip = validate(empty, false);
        assertFalse(zip.valid());
        assertTrue(zip.text(), has(zip.errors(), "压缩包里须只有一个插件目录"));
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, new SecureRandom());
        return generator.generateKeyPair();
    }

    private static void sign(PrivateKey key, Path plugin) throws Exception {
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(Files.readAllBytes(plugin.resolve(".minion-plugin/plugin.json")));
        Files.write(plugin.resolve(".minion-plugin/signature.sig"), signature.sign());
    }

    /** 受信公钥放程序目录的 trusted-keys（X.509 DER；openssl pkey -pubout 导出来的就是这一种） */
    private void trust(PublicKey key, String fileName) throws IOException {
        Path dir = jar.resolve(".minion").resolve("trusted-keys");
        Files.createDirectories(dir);
        Files.write(dir.resolve(fileName), key.getEncoded());
    }
}
