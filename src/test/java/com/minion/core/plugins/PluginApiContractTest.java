package com.minion.core.plugins;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.SecretStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP17：插件 API 契约在安装、离线包导入、启用、健康检查、装载、升级失败、回退这几条路上的表现——
 * 要更新的宿主、按别的 API 代写的插件都明确拒绝（错误码在原因最前面），不「装上了再失败」；
 * 升级到不兼容的版本时旧版本留着照常装载；回退之后用户配置和数据目录都还能用。
 *
 * <p>这个类只用 WP17 之前的接口，所以能拿到旧代码上跑：契约那几项在旧代码上都必须是断言失败，
 * 「按契约明写的包照常装载」「回退后配置和数据还在」是行为不变的守卫，在旧代码上应当是绿的。
 * 契约规则本身（版本约束怎么认、预发布怎么比、哪些字段算不认识）见 {@link PluginApiContractRulesTest}。
 */
public class PluginApiContractTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SCHEMA_V1 = "{\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\"}}";
    private static final String SCHEMA_V2 = "{\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\"},"
            + "\"tenant\":{\"type\":\"string\",\"default\":\"t\"}}";

    private static final class XorDpapi implements SecretStore.Dpapi {
        @Override public byte[] protect(byte[] plain) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
            return out;
        }
        @Override public byte[] unprotect(byte[] blob) { return protect(blob); }
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 打一个离线包：里面是一个插件目录（manifest + 一个技能） */
    private static Path archive(Path file, String version, String manifestExtra) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            entry(zip, "demo/.minion-plugin/plugin.json",
                    "{\"name\":\"demo\",\"version\":\"" + version + "\",\"description\":\"d\"" + manifestExtra + "}");
            entry(zip, "demo/skills/greet/SKILL.md", "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        }
        return file;
    }

    private static void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /** 缓存目录下暂存目录的个数（离线包导入失败后必须是 0） */
    private static int stagingDirs(PluginInstaller installer) throws IOException {
        int count = 0;
        Path cache = installer.cacheRoot();
        if (!Files.isDirectory(cache)) return 0;
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(cache)) {
            for (Path p : stream) if (p.getFileName().toString().startsWith(".staging-")) count++;
        }
        return count;
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** 插件源目录：一个技能；manifestExtra 是 manifest 里多出来的字段（以逗号开头） */
    private Path plugin(Path market, String version, String manifestExtra) throws IOException {
        Path plugin = market.resolve("demo");
        write(plugin.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"" + version + "\",\"description\":\"d\"" + manifestExtra + "}");
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        return plugin;
    }

    private static Path market(TemporaryFolder tmp, String name) throws IOException {
        return Files.createDirectories(tmp.getRoot().toPath().resolve(name));
    }

    private PluginInstaller installer(Path jar, Path market, boolean withConfigStore) {
        PluginInstaller installer = withConfigStore
                ? new PluginInstaller(jar, new PluginMarketplace(jar), false,
                        new PluginConfigStore(jar.resolve(".minion/plugins/config"), new SecretStore(jar, true, new XorDpapi())))
                : new PluginInstaller(jar, new PluginMarketplace(jar), false);
        new PluginMarketplace(jar).add("local", "directory", market.toString());
        return installer;
    }

    private static void approveEverything(PluginInstaller installer, ProjectTrustStore trust) {
        for (PluginLoader.Approval a : new PluginLoader(installer, trust).loadEnabled().approvals) trust.approve(a.spec);
    }

    private static int skills(PluginInstaller installer, ProjectTrustStore trust) {
        return new PluginLoader(installer, trust).loadEnabled().skills.size();
    }

    @Test public void aPluginThatNeedsANewerHostIsRefusedAndNothingIsInstalled() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        plugin(market, "1.0.0", ",\"minionVersion\":\"999.0.0\"");
        PluginInstaller installer = installer(jar, market, false);
        String result = installer.install("demo");
        assertFalse(result, result.startsWith("已安装"));
        assertTrue(result, result.contains("[plugin.host-version]") && result.contains("999.0.0") && result.contains("已保留原版本"));
        assertTrue("没有装上", installer.installed().isEmpty());
        assertFalse("动文件之前就拒了：缓存目录都没建", Files.exists(jar.resolve(".minion/plugins/cache")));
    }

    @Test public void anUpgradeThatNeedsANewerHostKeepsTheInstalledVersionAndItStillLoads() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        plugin(market, "1.0.0", "");
        PluginInstaller installer = installer(jar, market, false);
        String installed = installer.install("demo");
        assertTrue(installed, installed.startsWith("已安装 demo@1.0.0"));
        ProjectTrustStore trust = ProjectTrustStore.load(jar);

        // 市场里出了要更新的 minion 才能跑的版本
        plugin(market, "1.1.0", ",\"minionVersion\":\"^999\"");
        String refused = installer.install("demo");
        assertFalse(refused, refused.startsWith("已安装"));
        assertTrue(refused, refused.contains("[plugin.host-version]") && refused.contains("已保留原版本"));
        assertEquals("旧版本留着", "1.0.0", installer.installed().get(0).version);
        assertTrue("旧版本还是健康的", installer.health("demo").healthy());
        assertEquals("旧版本照常装载", 1, skills(installer, trust));
    }

    @Test public void aPluginWrittenForAnotherApiIsRefusedWithBothGenerationsNamed() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        plugin(market, "1.0.0", ",\"apiVersion\":\"2\"");
        PluginInstaller installer = installer(jar, market, false);
        String result = installer.install("demo");
        assertFalse(result, result.startsWith("已安装"));
        assertTrue(result, result.contains("[plugin.api-version]") && result.contains("API 2") && result.contains("API 1"));
        assertTrue(installer.installed().isEmpty());
    }

    @Test public void enablingAnInstalledButIncompatiblePluginSaysWhyItWillNotLoad() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        plugin(market, "1.0.0", "");
        PluginInstaller installer = installer(jar, market, false);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        assertEquals("健康的包：启用只说一句", "已启用 demo", installer.setEnabled("demo", true));
        // 装上之后宿主换了 / 包被换过：缓存里的 manifest 现在要更新的 minion
        Path manifest = installer.installed().get(0).cacheDir.resolve(".minion-plugin/plugin.json");
        JsonObject edited = JsonParser.parseString(read(manifest)).getAsJsonObject();
        edited.addProperty("minionVersion", "999.0.0");
        write(manifest, edited.toString());
        assertFalse(installer.health("demo").healthy());

        assertTrue(installer.setEnabled("demo", false).equals("已停用 demo"));
        String enabled = installer.setEnabled("demo", true);
        assertTrue(enabled, enabled.startsWith("已启用 demo；"));
        assertTrue(enabled, enabled.contains("[plugin.host-version]"));
    }

    @Test public void anOfflinePackageThatNeedsANewerHostIsRefusedAndLeavesNoStagingBehind() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar), false);
        Path zip = archive(tmp.getRoot().toPath().resolve("demo.zip"), "1.0.0", ",\"minionVersion\":\"^999\",\"apiVersion\":\"2\"");
        String result = installer.installArchive(zip);
        assertFalse(result, result.startsWith("已安装"));
        assertTrue("动缓存之前就拒了（离线包导入前的那一道校验）: " + result,
                result.startsWith("安装失败（离线包校验）: [plugin.host-version]"));
        assertTrue(result, result.contains("[plugin.api-version]") && result.contains("已保留原版本"));
        assertTrue("没有装上", installer.installed().isEmpty());
        assertEquals("暂存目录清掉了", 0, stagingDirs(installer));
    }

    @Test public void aPluginThatDeclaresTheContractExplicitlyLoadsLikeAnyOther() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        String major = com.minion.core.BuildInfo.VERSION.split("\\.")[0];
        plugin(market, "1.0.0", ",\"apiVersion\":\"1\",\"minionVersion\":\"" + com.minion.core.BuildInfo.VERSION
                + "\",\"author\":\"a\",\"keywords\":[\"k\"]");
        PluginInstaller installer = installer(jar, market, false);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        assertEquals(1, skills(installer, trust));
        PluginInstaller.Health health = installer.health("demo");
        assertTrue(health.text(), health.healthy() && health.notes.isEmpty());
        assertEquals("已启用 demo", installer.setEnabled("demo", true));

        // 范围写法：不比这个宿主旧、不到下一个大版本
        plugin(market, "1.1.0", ",\"apiVersion\":\"1\",\"minionVersion\":\">=" + com.minion.core.BuildInfo.VERSION + " <"
                + (Integer.parseInt(major) + 1) + "\"");
        String upgraded = installer.install("demo");
        assertTrue(upgraded, upgraded.startsWith("已安装 demo@1.1.0"));
        approveEverything(installer, trust);
        assertEquals(1, skills(installer, trust));
    }

    @Test public void aLegacyPluginWithUnknownFieldsStillLoadsAndHealthMentionsThem() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        plugin(market, "1.0.0", ",\"frobnicate\":true");
        PluginInstaller installer = installer(jar, market, false);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        assertEquals("旧包照常装载", 1, skills(installer, trust));
        PluginInstaller.Health health = installer.health("demo");
        assertTrue(health.text(), health.healthy());
        assertEquals(1, health.notes.size());
        assertEquals("插件 demo 的 manifest 里有这个 minion 不认识的字段: frobnicate"
                + "（没有声明 apiVersion，按旧包只提醒；声明 apiVersion \"1\" 之后这就是错误）", health.notes.get(0));
        assertEquals(1, installer.health().get(0).notes.size());
    }

    @Test public void rollbackToAnIncompatibleVersionIsRefusedAndTheCurrentVersionStays() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        plugin(market, "1.0.0", "");
        PluginInstaller installer = installer(jar, market, false);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        Path older = installer.installed().get(0).cacheDir;
        plugin(market, "1.1.0", "");
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.1.0"));
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        approveEverything(installer, trust);
        // 旧版本目录被换成了要更新的 minion 的包（比如从别的机器拷来的缓存）
        Path manifest = older.resolve(".minion-plugin/plugin.json");
        JsonObject edited = JsonParser.parseString(read(manifest)).getAsJsonObject();
        edited.addProperty("minionVersion", "999.0.0");
        write(manifest, edited.toString());

        String rolled = installer.rollback("demo");
        assertTrue(rolled, rolled.startsWith("回退失败（已保留当前版本）") && rolled.contains("[plugin.host-version]"));
        assertEquals("1.1.0", installer.installed().get(0).version);
        assertEquals("当前版本照常装载", 1, skills(installer, trust));
    }

    @Test public void rollbackKeepsTheUserConfigAndTheDataReadable() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market(tmp, "src");
        plugin(market, "1.0.0", ",\"userConfig\":" + SCHEMA_V1 + ",\"pluginData\":true");
        PluginInstaller installer = installer(jar, market, true);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        PluginUserConfig schema1 = PluginManifest.load(installer.installed().get(0).cacheDir).userConfigSchema();
        installer.configStore().set("demo", schema1, "baseUrl", "http://intranet.example/");
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        approveEverything(installer, trust);
        assertEquals(1, skills(installer, trust));
        Path data = jar.resolve(".minion/plugins/data/demo");
        assertTrue("装载时发放了数据目录", Files.isRegularFile(data.resolve(".minion-plugin-data.json")));

        // 升级：新版本的 userConfig 多一个带默认值的可选项
        plugin(market, "1.1.0", ",\"userConfig\":" + SCHEMA_V2 + ",\"pluginData\":true");
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.1.0"));
        approveEverything(installer, trust);
        assertEquals(1, skills(installer, trust));

        // 回退：配置和数据都还在、都能读
        String rolled = installer.rollback("demo");
        assertTrue(rolled, rolled.startsWith("已回退 demo: 1.1.0 → 1.0.0"));
        assertTrue(installer.health("demo").healthy());
        assertEquals("http://intranet.example/", installer.configStore().resolve("demo", schema1).text("baseUrl"));
        assertEquals("回退后的版本照常装载", 1, skills(installer, trust));
        String marker = read(data.resolve(".minion-plugin-data.json"));
        assertTrue(marker, marker.contains("\"1.1.0\"") && marker.contains("\"1.0.0\""));
    }
}
