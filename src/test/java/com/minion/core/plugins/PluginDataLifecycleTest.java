package com.minion.core.plugins;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16 第 5 条：插件数据目录的生命周期——超过上限时整包不装载、清掉之后恢复；超过警戒线只是提醒；这里没接数据目录时
 * 声明了 pluginData 的插件不装载；状态写进了只读的版本缓存时健康检查指明该写到哪里。接线（脚本 / Hook / MCP 怎么拿到它）
 * 见 {@link PluginDataWiringTest}，数据根本身见 {@link PluginDataStoreTest}。
 */
public class PluginDataLifecycleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void write(Path file, String content) throws IOException {
        write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void write(Path file, byte[] content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content);
    }

    /** 声明了 pluginData 的插件源目录：一个技能、一个脚本工具 */
    private Path market() throws IOException {
        Path plugin = Files.createDirectories(tmp.getRoot().toPath().resolve("src")).resolve("demo");
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", "1.0.0");
        manifest.addProperty("description", "带持久数据");
        manifest.addProperty("pluginData", true);
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.toString());
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        write(plugin.resolve("scripts/state.cmd"), "@echo off\r\necho {\"ok\":true,\"output\":\"x\"}\r\n");
        write(plugin.resolve("tools/state.json"), "{\"name\":\"state\",\"description\":\"x\",\"runtime\":\"cmd\","
                + "\"entry\":\"scripts/state.cmd\",\"parameters\":{\"type\":\"object\",\"properties\":{}}}");
        return plugin.getParent();
    }

    /** jar 目录 + 登记了本地目录市场的安装器；数据目录的存储由调用方给 */
    private PluginInstaller installer(Path jar, Path market, PluginDataStore dataStore) throws IOException {
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar), false, null, dataStore);
        new PluginMarketplace(jar).add("local", "directory", market.toString());
        return installer;
    }

    private static Path dataRoot(Path jar) {
        return jar.resolve(".minion/plugins/data");
    }

    @Test public void aPluginOverTheLimitIsNotLoadedAndComesBackAfterPurge() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = market();
        PluginInstaller installer = installer(jar, market, new PluginDataStore(dataRoot(jar), 10, 200, 1000));
        String installed = installer.install("demo");
        assertTrue(installed, installed.startsWith("已安装 demo@1.0.0"));
        // 数据目录里堆了超过上限的东西（目录是先有的：这里没有标记）
        write(dataRoot(jar).resolve("demo/state.bin"), new byte[300]);
        com.minion.core.security.ProjectTrustStore trust = com.minion.core.security.ProjectTrustStore.load(jar);

        PluginInstaller.Health blocked = installer.health("demo");
        assertFalse("数据目录超过上限：不健康", blocked.healthy());
        assertTrue(blocked.text(), blocked.text().contains("超过上限"));
        PluginLoader.Runtime withheld = new PluginLoader(installer, trust).loadEnabled();
        assertTrue(withheld.loadIssues.toString(), withheld.loadIssues.toString().contains("超过上限"));
        assertTrue("整包不装载：技能、脚本工具一样都不给", withheld.skills.isEmpty() && withheld.tools.isEmpty());
        assertFalse("不合格的时候宿主不往里写任何东西（连标记都不建）",
                Files.exists(dataRoot(jar).resolve("demo/.minion-plugin-data.json")));
        assertEquals("插件自己的文件原样留着", 300, Files.size(dataRoot(jar).resolve("demo/state.bin")));

        assertTrue(installer.dataStore().purge("demo"));
        assertTrue("清掉之后恢复", installer.health("demo").healthy());
        for (PluginLoader.Approval a : new PluginLoader(installer, trust).loadEnabled().approvals) trust.approve(a.spec);
        PluginLoader.Runtime back = new PluginLoader(installer, trust).loadEnabled();
        assertEquals(1, back.skills.size());
        assertEquals(1, back.tools.size());
        Path data = dataRoot(jar).resolve("demo");
        assertTrue(Files.isRegularFile(data.resolve(".minion-plugin-data.json")));
        assertEquals("装载的时候重新发放了", data.toAbsolutePath().normalize(), back.tools.get(0).pluginData);
    }

    @Test public void aDataDirectoryOverTheWarnLineIsOnlyANote() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installer(jar, market(), new PluginDataStore(dataRoot(jar), 150, 1 << 20, 1000));
        installer.install("demo");
        com.minion.core.security.ProjectTrustStore trust = com.minion.core.security.ProjectTrustStore.load(jar);
        for (PluginLoader.Approval a : new PluginLoader(installer, trust).loadEnabled().approvals) trust.approve(a.spec);
        assertEquals(1, new PluginLoader(installer, trust).loadEnabled().skills.size());
        Path marker = dataRoot(jar).resolve("demo/.minion-plugin-data.json");
        assertTrue("标记自己不到警戒线", Files.size(marker) < 150);
        assertTrue(installer.health("demo").notes.isEmpty());

        write(marker.getParent().resolve("state.bin"), new byte[(int) (150 - Files.size(marker) + 1)]);
        PluginInstaller.Health health = installer.health("demo");
        assertTrue(health.healthy());
        assertEquals(1, health.notes.size());
        assertTrue(health.notes.get(0), health.notes.get(0).contains("超过警戒线"));
        assertTrue(health.text(), health.text().contains("提醒：数据目录"));
        assertEquals("提醒不算不健康：照常装载", 1, new PluginLoader(installer, trust).loadEnabled().skills.size());
    }

    @Test public void withoutAStorePluginsThatDeclareDataAreNotLoaded() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installer(jar, market(), null);
        installer.install("demo");
        PluginInstaller.Health health = installer.health("demo");
        assertFalse(health.healthy());
        assertTrue(health.text(), health.text().contains("声明了 pluginData，但这里没有接入数据目录存储，不装载"));
        com.minion.core.security.ProjectTrustStore trust = com.minion.core.security.ProjectTrustStore.load(jar);
        PluginLoader.Runtime runtime = new PluginLoader(installer, trust).loadEnabled();
        assertTrue(runtime.skills.isEmpty());
        assertFalse(Files.exists(dataRoot(jar)));

        // 不经过安装记录的那条路（Headless 的 --plugin-dir）也一样
        PluginLoader.Runtime direct = new PluginLoader.Runtime();
        assertFalse(new PluginLoader(installer, trust).loadDir(installer.installed().get(0).cacheDir, direct));
        assertTrue(direct.loadIssues.toString(), direct.loadIssues.toString().contains("没有接入数据目录存储，不装载"));
    }

    @Test public void loadingADirectoryDirectlyAlsoRefusesAnUnusableDataDirectory() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installer(jar, market(), PluginDataStore.create(jar));
        installer.install("demo");
        write(dataRoot(jar).resolve("demo/.minion-plugin-data.json"), "{\"plugin\":\"someone-else\",\"format\":1,\"versions\":[]}");
        com.minion.core.security.ProjectTrustStore trust = com.minion.core.security.ProjectTrustStore.load(jar);
        PluginLoader.Runtime direct = new PluginLoader.Runtime();
        assertFalse(new PluginLoader(installer, trust).loadDir(installer.installed().get(0).cacheDir, direct));
        assertTrue(direct.loadIssues.toString(), direct.loadIssues.toString().contains("标记属于插件「someone-else」，不是 demo"));
        assertTrue("整包不装载", direct.skills.isEmpty() && direct.tools.isEmpty());
    }

    @Test public void stateWrittenIntoTheVersionCacheIsReportedWithAPointerToTheDataDirectory() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installer(jar, market(), PluginDataStore.create(jar));
        installer.install("demo");
        assertTrue(installer.health("demo").healthy());
        Path cache = installer.installed().get(0).cacheDir;
        write(cache.resolve("state.txt"), "a plugin wrote this into its read-only cache directory");
        PluginInstaller.Health health = installer.health("demo");
        assertFalse(health.healthy());
        assertTrue(health.text(), health.text().contains("包内容与 plugins-lock.json 记录的摘要不一致"));
        assertTrue(health.text(), health.text().contains("MINION_PLUGIN_DATA"));
    }

    @Test public void theManifestFlagIsReadFromPluginJson() throws Exception {
        Path dir = market().resolve("demo");
        assertTrue(PluginManifest.load(dir).persistentData);
        JsonObject manifest = JsonParser.parseString(new String(Files.readAllBytes(dir.resolve(".minion-plugin/plugin.json")),
                StandardCharsets.UTF_8)).getAsJsonObject();
        List<String> issues = new java.util.ArrayList<String>();
        for (String value : new String[]{"false", "null", "1", "\"true\"", "[]", "{}"}) {
            manifest.add("pluginData", JsonParser.parseString(value));
            write(dir.resolve(".minion-plugin/plugin.json"), manifest.toString());
            PluginManifest loaded = PluginManifest.load(dir);
            assertFalse("pluginData 写 " + value + " 不算声明", loaded.persistentData);
            issues = PluginPackageVerifier.verify(loaded, null, false);
            if ("false".equals(value) || "null".equals(value))
                assertFalse("pluginData 写 " + value + " 是合规的（等于不声明）: " + issues, issues.toString().contains("pluginData"));
            else
                assertTrue("pluginData 写 " + value + " 不合规", issues.toString().contains("pluginData 须是布尔值"));
        }
        manifest.remove("pluginData");
        write(dir.resolve(".minion-plugin/plugin.json"), manifest.toString());
        assertFalse(PluginManifest.load(dir).persistentData);
    }

    @Test public void listingAndDetailAreSharedByTheGuiAndTheCli() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installer(jar, market(), PluginDataStore.create(jar));
        installer.install("demo");
        PluginDataStore store = installer.dataStore();
        assertEquals(jar.resolve(".minion/plugins/data").toAbsolutePath().normalize(), store.root());
        assertTrue(store.listing(java.util.Collections.<String>emptySet()).contains("没有"));
        assertTrue(store.detail("demo", true).contains("没有数据目录"));

        Path data = store.provision("demo", "1.0.0");
        store.provision("gone", "0.9.0");
        write(data.resolve("state.bin"), new byte[2048]);
        String listing = store.listing(java.util.Collections.singleton("demo"));
        assertTrue(listing, listing.contains(store.root().toString()));
        assertTrue(listing, listing.matches("(?s).*\\bdemo\\s+已安装\\s+\\S.*"));
        assertTrue(listing, listing.matches("(?s).*\\bgone\\s+未安装\\s+\\S.*"));
        assertTrue(listing, listing.contains("；可用"));
        String detail = store.detail("demo", true);
        assertTrue(detail, detail.contains(data.toAbsolutePath().normalize().toString()));
        assertTrue(detail, detail.contains("布局格式 1"));
        assertTrue(detail, detail.contains("用过的插件版本 1.0.0"));
        assertTrue(detail, detail.contains("MINION_PLUGIN_DATA"));
        assertTrue("卸载了的插件照实说", store.detail("gone", false).contains("（未安装"));
        assertTrue(store.purgedMessage("demo").contains(data.toAbsolutePath().normalize().toString()));
        assertEquals("插件 demo 本来就没有数据目录", PluginDataStore.nothingToPurge("demo"));
    }
}
