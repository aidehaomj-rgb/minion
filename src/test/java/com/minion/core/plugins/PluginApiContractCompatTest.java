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

import static org.junit.Assert.*;

/**
 * 能力补齐 WP17：插件 API 契约在几条边上的表现——宿主太新（插件写明了不支持的更高版本）、依赖不兼容时整次安装都不装、
 * 装着的不兼容插件不部分加载；以及「升级失败保留旧版、回滚后配置和数据仍可读」里秘密引用这一半
 * （{@code PluginApiContractTest} 管安装 / 离线包 / 启用 / 回退的主线，规则本身见 {@link PluginApiContractRulesTest}）。
 *
 * <p>这个类也只用 WP17 之前的接口：契约那几项在旧代码上必须是断言失败；
 * 「回退后秘密引用和配置值仍可读」「升级后多了一个必填项：装得上、补齐之前不装载、回退恢复」是行为不变的守卫，在旧代码上应当是绿的。
 */
public class PluginApiContractCompatTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String HOST = com.minion.core.BuildInfo.VERSION;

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

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** 插件源目录：一个技能；manifestExtra 是 manifest 里多出来的字段（以逗号开头） */
    private static Path plugin(Path market, String name, String version, String manifestExtra) throws IOException {
        Path plugin = market.resolve(name);
        write(plugin.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"" + name + "\",\"version\":\"" + version + "\",\"description\":\"" + name + "\"" + manifestExtra + "}");
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        return plugin;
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

    @Test public void aPluginThatCannotRunOnAHostThisNewIsRefused() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        String[] parts = HOST.split("\\.");
        plugin(market, "oldie", "1.0.0", ",\"minionVersion\":\"<" + parts[0] + "." + parts[1] + "\"");
        PluginInstaller installer = installer(jar, market, false);
        String result = installer.install("oldie");
        assertTrue(result, result.equals("安装失败：[plugin.host-version] 插件 oldie 要 minion <" + parts[0] + "." + parts[1] + "，这里是 " + HOST
                + "：换旧一点的 minion，或装这个插件的新版本；已保留原版本"));
        assertTrue("没有装上", installer.installed().isEmpty());
    }

    @Test public void aDependencyThatNeedsANewerHostBlocksTheInstallAndNothingIsInstalled() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        plugin(market, "base", "1.0.0", ",\"dependencies\":{\"helper\":\"^1.0.0\"}");
        plugin(market, "helper", "1.0.0", ",\"minionVersion\":\"^999\"");
        PluginInstaller installer = installer(jar, market, false);
        String result = installer.install("base");
        assertTrue(result, result.equals("安装失败：[plugin.host-version] 插件 helper 要 minion ^999，这里是 " + HOST
                + "：换新一点的 minion，或装这个插件的旧版本；已保留原版本"));
        assertTrue("依赖它的插件也没有装（不部分安装）", installer.installed().isEmpty());
    }

    @Test public void aDependencyWrittenForAnotherApiBlocksTheInstallToo() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        plugin(market, "base", "1.0.0", ",\"dependencies\":{\"helper\":\"^1.0.0\"}");
        plugin(market, "helper", "1.0.0", ",\"apiVersion\":\"2\"");
        PluginInstaller installer = installer(jar, market, false);
        String result = installer.install("base");
        assertTrue(result, result.equals("安装失败：[plugin.api-version] 插件 helper 按 minion 插件 API 2 写的，这个 minion 实现的是 API 1"
                + "：换新一点的 minion，或装这个插件的旧版本；已保留原版本"));
        assertTrue(installer.installed().isEmpty());
    }

    @Test public void anInstalledPluginThatBecameIncompatibleIsNotPartiallyLoaded() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        plugin(market, "demo", "1.0.0", "");
        PluginInstaller installer = installer(jar, market, false);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        assertEquals(1, skills(installer, trust));
        // 装上之后包被换过：现在带着这个 minion 没有执行接线的声明
        Path manifest = installer.installed().get(0).cacheDir.resolve(".minion-plugin/plugin.json");
        JsonObject edited = JsonParser.parseString(read(manifest)).getAsJsonObject();
        edited.addProperty("statusLine", "echo hi");
        write(manifest, edited.toString());

        PluginLoader.Runtime withheld = new PluginLoader(installer, trust).loadEnabled();
        assertTrue("不兼容的插件整包不装载：技能也不给", withheld.skills.isEmpty());
        boolean described = false;
        for (String issue : withheld.loadIssues)
            if (issue.startsWith("demo@1.0.0 [启用] 异常：[plugin.unsupported] 插件 demo 声明了 statusLine")) described = true;
        assertTrue("装载问题里带着错误码说清是哪一条: " + withheld.loadIssues, described);
        assertTrue("不会再记成「不支持的能力」悄悄跳过", withheld.unsupportedCapabilities.isEmpty());
    }

    @Test public void rollbackKeepsSecretsAndValuesReadable() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        plugin(market, "demo", "1.0.0", ",\"userConfig\":" + SCHEMA_V1);
        PluginInstaller installer = installer(jar, market, true);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        PluginUserConfig schema1 = PluginManifest.load(installer.installed().get(0).cacheDir).userConfigSchema();
        installer.configStore().set("demo", schema1, "baseUrl", "http://intranet.example/");
        installer.configStore().set("demo", schema1, "apiKey", "s3cret-from-stdin");
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        approveEverything(installer, trust);
        assertEquals(1, skills(installer, trust));

        plugin(market, "demo", "1.1.0", ",\"userConfig\":" + SCHEMA_V2);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.1.0"));
        approveEverything(installer, trust);
        assertEquals(1, skills(installer, trust));

        String rolled = installer.rollback("demo");
        assertTrue(rolled, rolled.startsWith("已回退 demo: 1.1.0 → 1.0.0"));
        assertEquals("秘密引用仍然指得回去：敏感项的值读得出来", "s3cret-from-stdin",
                installer.configStore().resolve("demo", schema1).text("apiKey"));
        assertEquals("http://intranet.example/", installer.configStore().resolve("demo", schema1).text("baseUrl"));
        assertEquals("回退后的版本照常装载", 1, skills(installer, trust));
    }

    @Test public void anUpgradeWithANewRequiredFieldInstallsButStaysUnconfiguredUntilRollback() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        plugin(market, "demo", "1.0.0", ",\"userConfig\":" + SCHEMA_V1);
        PluginInstaller installer = installer(jar, market, true);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        PluginUserConfig schema1 = PluginManifest.load(installer.installed().get(0).cacheDir).userConfigSchema();
        installer.configStore().set("demo", schema1, "baseUrl", "http://intranet.example/");
        installer.configStore().set("demo", schema1, "apiKey", "s3cret-from-stdin");
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        approveEverything(installer, trust);
        assertEquals(1, skills(installer, trust));

        // 升级后的版本多了一个必填项（没有默认值）：包本身合规、装得上；补齐之前整包不装载
        plugin(market, "demo", "1.1.0", ",\"userConfig\":" + SCHEMA_V2_REQUIRED);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.1.0"));
        PluginInstaller.Health health = installer.health("demo");
        assertFalse(health.text(), health.healthy());
        assertTrue(health.configProblem, health.configProblem.contains("缺少必填配置: tenant"));
        PluginLoader.Runtime withheld = new PluginLoader(installer, trust).loadEnabled();
        assertTrue(withheld.skills.isEmpty());
        assertEquals(1, withheld.unconfiguredPlugins.size());
        assertTrue(withheld.unconfiguredPlugins.get(0), withheld.unconfiguredPlugins.get(0).contains("缺少必填配置: tenant"));

        // 回退：旧版本不要求这一项，配置和秘密都还在
        String rolled = installer.rollback("demo");
        assertTrue(rolled, rolled.startsWith("已回退 demo: 1.1.0 → 1.0.0"));
        assertTrue(installer.health("demo").text(), installer.health("demo").healthy());
        assertEquals(1, skills(installer, trust));
        assertEquals("s3cret-from-stdin", installer.configStore().resolve("demo", schema1).text("apiKey"));
    }

    private static final String SCHEMA_V1 = "{\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\"},"
            + "\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true}}";
    private static final String SCHEMA_V2 = "{\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\"},"
            + "\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true},"
            + "\"tenant\":{\"type\":\"string\",\"default\":\"t\"}}";
    private static final String SCHEMA_V2_REQUIRED = "{\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\"},"
            + "\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true},"
            + "\"tenant\":{\"type\":\"string\",\"required\":true}}";
}
