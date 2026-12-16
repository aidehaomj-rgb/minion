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
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16：声明了 userConfig 的插件在安装器 / 装载器上的生命周期——缺必填项整包不装载、补齐才装载；
 * 声明不合规装不上；密钥轮换不用重新批准、改成读别的配置项要；配置跟着插件名走，升级、回退、卸载之后各是什么样；
 * 没声明 userConfig 的插件行为不变；密钥的值不出现在批准材料和信任记录里。
 */
public class PluginUserConfigLifecycleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SECRET = "s3cr3t-value-XYZ";
    private static final String PARAMETERS = "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    private static final String DECLARATION = "{\"name\":\"whoami\",\"description\":\"报上身份\",\"runtime\":\"cmd\","
            + "\"entry\":\"scripts/whoami.cmd\",\"parameters\":" + PARAMETERS + "}";

    /** 按固定字节异或的假 DPAPI（密钥库本身在 SecretStoreV2Test 里验；这里只要一个不依赖系统的实现） */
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

    private static final String SCHEMA_V1 = "{\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true},"
            + "\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\"}}";
    private static final String SCHEMA_V2 = "{\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true},"
            + "\"baseUrl\":{\"type\":\"string\",\"default\":\"http://default/\"},"
            + "\"tenant\":{\"type\":\"string\",\"required\":true}}";

    /** 带用户配置的插件源目录：一个技能、一条命令、一个读配置的脚本工具（toolBinds = 脚本工具声明里的 userConfig） */
    private Path plugin(Path market, String version, String schema, String toolBinds) throws IOException {
        Path plugin = market.resolve("demo");
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", version);
        manifest.addProperty("description", "带用户配置");
        if (schema != null) manifest.add("userConfig", JsonParser.parseString(schema));
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.toString());
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        write(plugin.resolve("commands/deploy.md"), "---\ndescription: 部署\n---\n部署\n");
        write(plugin.resolve("scripts/whoami.cmd"), "@echo off\r\necho {\"ok\":true,\"output\":\"whoami\"}\r\n");
        write(plugin.resolve("tools/whoami.json"), toolBinds == null ? DECLARATION
                : DECLARATION.substring(0, DECLARATION.length() - 1) + ",\"userConfig\":" + toolBinds + "}");
        return plugin;
    }

    private Path market(String name) throws IOException {
        return Files.createDirectories(tmp.getRoot().toPath().resolve(name));
    }

    /** 一个 jar 目录 + 不依赖系统 DPAPI 的配置存储；登记目录市场 */
    private PluginInstaller installer(Path jar, Path market) {
        PluginMarketplace marketplace = new PluginMarketplace(jar);
        marketplace.add("local", "directory", market.toString());
        return new PluginInstaller(jar, marketplace, false,
                new PluginConfigStore(jar.resolve(".minion/plugins/config"), new SecretStore(jar, true, new XorDpapi())));
    }

    private static PluginUserConfig schema(PluginInstaller installer) throws Exception {
        return PluginManifest.load(installer.installed().get(0).cacheDir).userConfigSchema();
    }

    private static PluginLoader loader(PluginInstaller installer, Path jar) {
        return new PluginLoader(installer, ProjectTrustStore.load(jar));
    }

    private static PluginLoader.Approval toolApproval(PluginLoader.Runtime runtime) {
        List<PluginLoader.Approval> found = new ArrayList<PluginLoader.Approval>();
        for (PluginLoader.Approval a : runtime.approvals)
            if (PluginLoader.Approval.KIND_TOOL.equals(a.kind)) found.add(a);
        assertEquals("脚本工具的批准项恰一条", 1, found.size());
        return found.get(0);
    }

    /** 测试直接改了缓存目录里的文件之后，把锁文件里的包级摘要刷新一遍（生产路径上装完就没人再改缓存） */
    private static void settle(PluginInstaller installer) throws Exception {
        List<PluginLock.Entry> entries = new ArrayList<PluginLock.Entry>();
        for (PluginInstaller.Installed i : installer.installed())
            entries.add(new PluginLock.Entry(i.name, i.version, i.market, PluginLock.packageSha256(i.cacheDir),
                    java.util.Collections.<String, String>emptyMap()));
        new PluginLock(installer.lockFile().getParent()).write(entries);
    }

    /** 健康检查应当报出配置问题：没报（configProblem 为 null）就直接判失败，不是等到 .contains 时抛 NullPointerException（能力补齐 WP10） */
    private static String configProblemOf(PluginInstaller installer, String name) {
        String problem = installer.health(name).configProblem;
        assertNotNull("插件 " + name + " 应当报配置问题，实际健康检查通过", problem);
        return problem;
    }

    @Test public void aPluginMissingRequiredConfigIsWithheldWholeUntilConfigured() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installer(jar, market("src"));
        plugin(market("src"), "1.0.0", SCHEMA_V1, "{\"AUDIT_TOKEN\":\"apiKey\"}");
        assertTrue(installer.install("demo"), installer.install("demo").startsWith("已安装 demo@1.0.0"));

        // 缺必填的 apiKey：健康检查说明缺什么；整包不装载——技能、命令、脚本工具一个都不给
        PluginInstaller.Health health = installer.health("demo");
        assertFalse("缺必填配置时健康检查不应当通过", health.healthy());
        assertTrue("应当报缺什么，实际: " + health.configProblem,
                health.configProblem != null && health.configProblem.startsWith("插件 demo 缺少必填配置: apiKey（"));
        PluginLoader.Runtime withheld = loader(installer, jar).loadEnabled();
        assertTrue(withheld.skills.isEmpty() && withheld.commands.isEmpty() && withheld.hooks.isEmpty()
                && withheld.mcpServers.isEmpty() && withheld.tools.isEmpty());
        assertEquals(1, withheld.unconfiguredPlugins.size());
        assertEquals(1, withheld.loadIssues.size());
        assertEquals(health.configProblem, withheld.unconfiguredPlugins.get(0));
        assertFalse("缺什么、怎么补，都不带值", health.text().contains("http://default/"));

        // 补齐（默认值不需要填）：装载
        PluginConfigStore store = installer.configStore();
        PluginUserConfig schema = schema(installer);
        store.set("demo", schema, "apiKey", SECRET);
        assertTrue(installer.health("demo").healthy());
        PluginLoader.Runtime loaded = loader(installer, jar).loadEnabled();
        assertEquals(1, loaded.skills.size());
        assertEquals(1, loaded.commands.size());
        assertEquals("没批准的脚本工具在 pendingTrust 里等着: " + loaded.loadIssues, 1, loaded.pendingApprovalsOf("demo").size());
        assertTrue(loaded.unconfiguredPlugins.isEmpty());
        assertTrue(loaded.loadIssues.isEmpty());

        // 密钥后来没了（密钥库被别的进程清了 / 换了用户）：又是整包不装载，说清楚是哪一项解不开
        store.unset("demo", schema, "apiKey");
        PluginLoader.Runtime again = loader(installer, jar).loadEnabled();
        assertTrue(again.skills.isEmpty() && again.commands.isEmpty());
        assertTrue(again.unconfiguredPlugins.get(0), again.unconfiguredPlugins.get(0).contains("缺少必填配置: apiKey"));
    }

    @Test public void anInvalidDeclarationIsRefusedAtInstall() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market("src");
        plugin(market, "1.0.0", "{\"a\":{\"type\":\"string\",\"colour\":\"red\"}}", null);
        String result = installer(jar, market).install("demo");
        assertTrue(result, result.startsWith("安装失败"));
        assertTrue(result, result.contains("userConfig.a 不认识的键 colour"));
        assertTrue("没有半截安装", new PluginInstaller(jar, new PluginMarketplace(jar)).installed().isEmpty());
    }

    @Test public void withoutAConfigStoreADeclaringPluginIsNotLoaded() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path dir = plugin(market("src"), "1.0.0", SCHEMA_V1, null);
        PluginInstaller bare = new PluginInstaller(jar, new PluginMarketplace(jar), false, (PluginConfigStore) null);
        PluginLoader.Runtime runtime = new PluginLoader(bare, ProjectTrustStore.load(jar)).loadEnabled();
        boolean viaDir = new PluginLoader(bare, ProjectTrustStore.load(jar)).loadDir(dir, runtime);
        assertFalse(viaDir);
        assertTrue(runtime.skills.isEmpty());
        assertEquals(1, runtime.unconfiguredPlugins.size());
        assertTrue(runtime.unconfiguredPlugins.get(0), runtime.unconfiguredPlugins.get(0).contains("没有接入配置存储"));
    }

    /** 不显式给模式 / 存储的构造不替调用方建密钥库：secret.store.v2=false 是应急回退，按 v2 打开会把旧条目迁成 GCM */
    @Test public void installersWithoutAConfigStoreDoNotInventOne() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginMarketplace marketplace = new PluginMarketplace(jar);
        assertNull(new PluginInstaller(jar, marketplace).configStore());
        assertNull(new PluginInstaller(jar, marketplace, false).configStore());
        assertNull(new PluginInstaller(jar, marketplace, true).configStore());
        assertFalse("没有建密钥库", Files.exists(jar.resolve(".minion/secrets.json")));
        assertFalse("没有建配置目录", Files.exists(jar.resolve(".minion/plugins/config")));
        assertNotNull("显式给了模式才建", new PluginInstaller(jar, marketplace, false, true).configStore());
        assertNotNull("直接给存储也行", new PluginInstaller(jar, marketplace, false,
                new PluginConfigStore(jar.resolve(".minion/plugins/config"), new SecretStore(jar, true, new XorDpapi()))).configStore());
    }

    @Test public void secretRotationKeepsTheApprovalButReadingAnotherItemNeedsANewOne() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installer(jar, market("src"));
        plugin(market("src"), "1.0.0", SCHEMA_V1, "{\"AUDIT_TOKEN\":\"apiKey\"}");
        installer.install("demo");
        PluginConfigStore store = installer.configStore();
        PluginUserConfig schema = schema(installer);
        store.set("demo", schema, "apiKey", SECRET);
        ProjectTrustStore trust = ProjectTrustStore.load(jar);

        PluginLoader.Approval pending = toolApproval(loader(installer, jar).loadEnabled());
        assertFalse("批准材料里没有值", pending.detail.contains(SECRET));
        assertTrue("但写明哪个变量读哪个配置项", pending.detail.contains("AUDIT_TOKEN←apiKey"));
        assertTrue("写明是从插件的用户配置读取、值不显示",
                pending.detail.contains("从插件用户配置读取（值不显示）: AUDIT_TOKEN←apiKey"));
        assertFalse("默认值也不进批准材料", pending.detail.contains("http://default/"));
        trust.approve(pending.spec);
        assertEquals(1, loader(installer, jar).loadEnabled().tools.size());

        // 轮换：引用没变，指纹里只有引用——不用重新批准
        store.set("demo", schema, "apiKey", "rotated-value-222");
        PluginLoader.Runtime rotated = loader(installer, jar).loadEnabled();
        assertEquals(1, rotated.tools.size());
        assertTrue(rotated.pendingTrust.toString(), rotated.pendingTrust.isEmpty());

        // 脚本改成读另一个配置项：等于换了脚本能看到的东西，旧批准不作数
        Path cache = installer.installed().get(0).cacheDir;
        write(cache.resolve("tools/whoami.json"), DECLARATION.substring(0, DECLARATION.length() - 1)
                + ",\"userConfig\":{\"AUDIT_TOKEN\":\"baseUrl\"}}");
        settle(installer);
        PluginLoader.Runtime rebound = loader(installer, jar).loadEnabled();
        assertEquals("读别的配置项：待重新批准", 0, rebound.tools.size());
        assertEquals(1, rebound.pendingApprovalsOf("demo").size());
        assertTrue(rebound.pendingTrust.get(0), rebound.pendingTrust.get(0).contains("AUDIT_TOKEN←baseUrl"));
        assertTrue(rebound.pendingTrust.get(0),
                rebound.pendingTrust.get(0).contains("从插件用户配置读取（值不显示）: AUDIT_TOKEN←baseUrl"));
    }

    @Test public void configSurvivesUpgradeAndRollbackAndIsDroppedOnlyByChoice() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market("src");
        plugin(market, "1.0.0", SCHEMA_V1, null);
        PluginInstaller installer = installer(jar, market);
        installer.install("demo");
        PluginConfigStore store = installer.configStore();
        store.set("demo", schema(installer), "apiKey", SECRET);
        store.set("demo", schema(installer), "baseUrl", "http://intranet.example/");
        assertEquals(1, loader(installer, jar).loadEnabled().skills.size());

        // 升级到新版本：多了一个必填项 tenant——旧值都在，但缺新项，新版本整包不装载
        plugin(market, "1.1.0", SCHEMA_V2, null);
        assertTrue(installer.install("demo"), installer.install("demo").startsWith("已安装 demo@1.1.0"));
        assertTrue(configProblemOf(installer, "demo").contains("缺少必填配置: tenant"));
        assertTrue(loader(installer, jar).loadEnabled().skills.isEmpty());
        PluginUserConfig v2 = schema(installer);
        assertEquals("旧版本的值还在，新版本接着用", "http://intranet.example/",
                store.stored("demo").values.get("baseUrl").getAsString());
        store.set("demo", v2, "tenant", "acme");
        assertEquals(1, loader(installer, jar).loadEnabled().skills.size());

        // 回退：旧版本不认识 tenant，留着不动、不报错，原来的值照常
        assertTrue(installer.rollback("demo").startsWith("已回退 demo: 1.1.0 → 1.0.0"));
        PluginUserConfig v1 = schema(installer);
        PluginLoader.Runtime rolledBack = loader(installer, jar).loadEnabled();
        assertEquals(1, rolledBack.skills.size());
        assertNull(store.resolve("demo", v1).text("tenant"));
        assertEquals("acme", store.stored("demo").values.get("tenant").getAsString());

        // 卸载：配置与密钥都保留（重装可以恢复）；要抹掉得自己选
        String uninstalled = installer.uninstall("demo");
        assertTrue(uninstalled, uninstalled.contains("/plugin config purge demo"));
        assertTrue(Files.isRegularFile(store.file("demo")));
        assertEquals(SECRET, store.resolve("demo", v1).text("apiKey"));
        assertTrue(store.purge("demo", v1).contains("密钥 1 条"));
        assertFalse(Files.exists(store.file("demo")));
        try {
            store.resolve("demo", v1);
            fail("抹掉之后密钥没了");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("缺少必填配置: apiKey"));
        }
    }

    @Test public void aPluginWithoutUserConfigBehavesAsBefore() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market("src");
        plugin(market, "1.0.0", null, null);
        PluginInstaller installer = installer(jar, market);
        assertTrue(installer.install("demo").startsWith("已安装 demo@1.0.0"));
        assertTrue(installer.health("demo").healthy());
        assertNull(installer.health("demo").configProblem);
        PluginLoader.Runtime runtime = loader(installer, jar).loadEnabled();
        assertEquals(1, runtime.skills.size());
        assertEquals(1, runtime.commands.size());
        assertTrue(runtime.unconfiguredPlugins.isEmpty());
        assertTrue(runtime.loadIssues.toString(), runtime.loadIssues.isEmpty());
        assertFalse("没有配置文件，连配置目录都不建", Files.exists(jar.resolve(".minion/plugins/config")));

        // 脚本工具读了 manifest 里没声明的配置项：只跳过这一项工具，说清原因
        plugin(market, "1.1.0", null, "{\"AUDIT_TOKEN\":\"apiKey\"}");
        installer.install("demo");
        PluginLoader.Runtime skipped = loader(installer, jar).loadEnabled();
        assertEquals(1, skipped.skills.size());
        assertTrue(skipped.tools.isEmpty());
        assertFalse("应当有一条装载问题，实际没有: " + skipped.loadIssues, skipped.loadIssues.isEmpty());
        assertTrue(skipped.loadIssues.toString(), skipped.loadIssues.get(0).contains("它读取的用户配置项 apiKey 没有在 manifest 的 userConfig 里声明"));
    }

    @Test public void theSecretValueAppearsInNoFileUnderTheJarDirectory() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market("src");
        plugin(market, "1.0.0", SCHEMA_V1, "{\"AUDIT_TOKEN\":\"apiKey\"}");
        PluginInstaller installer = installer(jar, market);
        installer.install("demo");
        installer.configStore().set("demo", schema(installer), "apiKey", SECRET);
        ProjectTrustStore trust = ProjectTrustStore.load(jar);
        PluginLoader.Runtime held = loader(installer, jar).loadEnabled();
        for (PluginLoader.Approval approval : held.approvals) {
            assertFalse(approval.detail, approval.detail.contains(SECRET));
            trust.approve(approval.spec);
        }
        for (PluginLoader.Approval approval : loader(installer, jar).loadEnabled().approvals)
            assertFalse(approval.detail, approval.detail.contains(SECRET));
        // 密钥库的文件里是密文，配置文件里是引用，信任记录里是「读哪个配置项」
        List<Path> files = new ArrayList<Path>();
        Files.walkFileTree(jar, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                files.add(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        assertTrue(files.size() > 3);
        for (Path file : files)
            assertFalse("明文出现在 " + jar.relativize(file), new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains(SECRET));
    }
}
