package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.hooks.HookSystem;
import com.minion.core.mcp.EnvDumpMcpServer;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16 第 5 条：与版本缓存分开的插件数据目录怎么交到插件手里。
 *
 * <p>插件在 manifest 里写 {@code "pluginData": true} 才发放（阶段 3 的出口：没有一次性默认开启）；没写、写 false 的插件一切照旧。
 * 发放的数据目录是 {@code <程序目录>/.minion/plugins/data/<插件名>}，经环境变量 {@code MINION_PLUGIN_DATA} 交给插件的脚本工具、
 * Hook 和 stdio MCP 服务；升级、回退、卸载都不动它；数据目录不可用（别人的标记、超过上限……）时整包不装载。
 *
 * <p>这个类只用改动之前就有的接口，所以能拿到旧代码上跑：每一项在那里的失败都必须是断言失败。
 */
public class PluginDataWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 把拿到的数据目录写进 env-dump.txt，并在数据目录里写一个状态文件（没拿到变量就什么都不写） */
    private static final String DUMP_SCRIPT = "@echo off\r\n"
            + "if defined MINION_PLUGIN_DATA (\r\n"
            + "  > \"%MINION_PLUGIN_DATA%\\state.txt\" echo written-by-tool\r\n"
            + "  >> env-dump.txt echo DATA=[%MINION_PLUGIN_DATA%]\r\n"
            + ") else (\r\n"
            + "  >> env-dump.txt echo DATA=[]\r\n"
            + ")\r\n"
            + "echo {\"ok\":true,\"output\":\"dumped\"}\r\n";
    private static final String DECLARATION = "{\"name\":\"state\",\"description\":\"把状态写进数据目录\",\"runtime\":\"cmd\","
            + "\"entry\":\"scripts/state.cmd\",\"parameters\":{\"type\":\"object\",\"properties\":{}}}";

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static JsonObject manifest(String version, String pluginData, String mcp) {
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", version);
        manifest.addProperty("description", "带持久数据的插件");
        if (pluginData != null) manifest.add("pluginData", JsonParser.parseString(pluginData));
        if (mcp != null) manifest.add("mcpServers", JsonParser.parseString(mcp));
        return manifest;
    }

    /** 造插件源目录：一个技能、一个脚本工具；pluginData = manifest 里 pluginData 的写法（null = 不写）；
     *  hookOut = Hook 把拿到的数据目录写到哪个文件（null = 不带 Hook）；mcp = mcpServers 的写法 */
    private static Path plugin(Path market, String version, String pluginData, String hookOut, String mcp) throws IOException {
        Path plugin = market.resolve("demo");
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest(version, pluginData, mcp).toString());
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        write(plugin.resolve("scripts/state.cmd"), DUMP_SCRIPT);
        write(plugin.resolve("tools/state.json"), DECLARATION);
        if (hookOut != null) {
            JsonObject hook = new JsonObject();
            hook.addProperty("type", "command");
            hook.addProperty("command", "${CLAUDE_PLUGIN_ROOT}\\hooks\\mark.cmd");
            hook.addProperty("timeout", 10_000);
            JsonArray hooks = new JsonArray();
            hooks.add(hook);
            JsonArray groups = new JsonArray();
            JsonObject group = new JsonObject();
            group.addProperty("matcher", "");
            group.add("hooks", hooks);
            groups.add(group);
            JsonObject events = new JsonObject();
            events.add(HookSystem.STOP, groups);
            JsonObject root = new JsonObject();
            root.add("hooks", events);
            write(plugin.resolve("hooks/hooks.json"), root.toString());
            write(plugin.resolve("hooks/mark.cmd"), "@echo off\r\n>> \"" + hookOut + "\" echo [%MINION_PLUGIN_DATA%]\r\n");
        }
        return plugin;
    }

    private static final String LOCAL_MCP = "{\"local\":{\"command\":\"cmd\",\"args\":[\"/c\",\"echo hi\"]}}";

    private static final class Fixture {
        final Path jar, market, work, hookOut;
        final PluginInstaller installer;
        final ProjectTrustStore trust;

        Fixture(TemporaryFolder tmp, String pluginData, boolean withHook, String mcp) throws IOException {
            jar = tmp.newFolder("jar").toPath();
            market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
            work = tmp.newFolder("work").toPath();
            hookOut = withHook
                    ? Paths.get(System.getProperty("java.io.tmpdir"), "wp16b-hook-" + System.nanoTime() + ".txt") : null;
            plugin(market, "1.0.0", pluginData, withHook ? hookOut.toString() : null, mcp);
            installer = new PluginInstaller(jar, new PluginMarketplace(jar), false);
            new PluginMarketplace(jar).add("local", "directory", market.toString());
            String installed = installer.install("demo");
            assertTrue(installed, installed.startsWith("已安装 demo@1.0.0"));
            trust = ProjectTrustStore.load(jar);
        }

        PluginLoader.Runtime load() {
            return new PluginLoader(installer, trust).loadEnabled();
        }

        void approveEverything() {
            for (PluginLoader.Approval a : load().approvals) trust.approve(a.spec);
        }

        Path dataDir() { return jar.resolve(".minion/plugins/data/demo"); }
        Path cacheDir() { return installer.installed().get(0).cacheDir; }
    }

    private ToolResult runTool(Fixture f, PluginLoader.Runtime runtime) throws Exception {
        assertEquals("脚本工具装载上了", 1, runtime.tools.size());
        ScriptToolDeclaration d = runtime.tools.get(0);
        Map<String, String> host = new HashMap<String, String>(System.getenv());
        ScriptToolRunner runner = new ScriptToolRunner(new PythonRuntime(""), BashTool::findGitBashPublic, false, () -> host);
        ScriptPluginTool tool = new ScriptPluginTool(d, f.trust, false, runner, new Workspace(f.work.toString()), f.work);
        JsonObject args = new JsonObject();
        args.addProperty("name", "x");
        return tool.execute(args);
    }

    private static String dumpOf(Fixture f) throws IOException {
        return read(f.work.resolve("env-dump.txt"));
    }

    private static String dataPath(Fixture f) {
        return f.dataDir().toAbsolutePath().normalize().toString();
    }

    /** 包目录里的全部文件（相对路径，正斜杠） */
    private static List<String> packageFiles(Path dir) throws IOException {
        final Path root = dir.toAbsolutePath().normalize();
        final List<String> out = new ArrayList<String>();
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                out.add(root.relativize(file).toString().replace('\\', '/'));
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        java.util.Collections.sort(out);
        return out;
    }

    private static boolean waitFor(Path file) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(file)) return true;
            Thread.sleep(100);
        }
        return Files.exists(file);
    }

    private static boolean await(long millis, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    // ==================== 脚本工具 ====================

    @Test public void aScriptToolOfAPluginThatDeclaresDataGetsTheDirectoryInItsEnvironment() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, "true", false, null);
        f.approveEverything();
        PluginLoader.Runtime runtime = f.load();
        assertEquals("声明了数据目录的插件照常装载", 1, runtime.skills.size());
        ToolResult result = runTool(f, runtime);
        assertTrue(result.output, result.output.contains("dumped"));

        Path data = f.dataDir();
        assertTrue("脚本拿到的是数据目录的绝对路径: " + dumpOf(f), dumpOf(f).contains("DATA=[" + dataPath(f) + "]"));
        assertTrue("数据目录建在版本缓存的旁边", Files.isDirectory(data));
        assertFalse("不在版本缓存里", data.startsWith(f.cacheDir()));
        assertEquals("written-by-tool", read(data.resolve("state.txt")).trim());
        JsonObject marker = JsonParser.parseString(read(data.resolve(".minion-plugin-data.json"))).getAsJsonObject();
        assertEquals("demo", marker.get("plugin").getAsString());
        assertEquals("[\"1.0.0\"]", marker.get("versions").toString());
        assertEquals("版本缓存里没有多出任何文件（状态不写进只读的缓存）",
                java.util.Arrays.asList(".minion-plugin/plugin.json", "scripts/state.cmd", "skills/greet/SKILL.md",
                        "tools/state.json"), packageFiles(f.cacheDir()));
        assertTrue("缓存摘要仍然对得上", f.installer.health("demo").healthy());
    }

    @Test public void theSameDirectoryIsKeptAcrossAnUpgradeAndARollbackIsNoted() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, "true", false, null);
        f.approveEverything();
        runTool(f, f.load());
        Path data = f.dataDir();
        assertTrue("工具已经在数据目录里写了状态", Files.isRegularFile(data.resolve("state.txt")));

        // 市场里出了新版本：升级
        write(f.market.resolve("demo/.minion-plugin/plugin.json"), manifest("1.1.0", "true", null).toString());
        String upgraded = f.installer.install("demo");
        assertTrue(upgraded, upgraded.startsWith("已安装 demo@1.1.0"));
        f.approveEverything();   // 缓存目录换了：脚本要重新批准
        ToolResult again = runTool(f, f.load());
        assertTrue(again.output, again.output.contains("dumped"));
        assertTrue("升级之后还是同一个数据目录", dumpOf(f).contains("DATA=[" + dataPath(f) + "]"));
        assertEquals("升级前写的数据还在", "written-by-tool", read(data.resolve("state.txt")).trim());
        assertEquals("[\"1.1.0\",\"1.0.0\"]",
                JsonParser.parseString(read(data.resolve(".minion-plugin-data.json"))).getAsJsonObject()
                        .get("versions").toString());

        // 回退到旧版本：数据目录不动，提醒一句它被新版本用过
        String rollback = f.installer.rollback("demo");
        assertTrue(rollback, rollback.startsWith("已回退 demo: 1.1.0 → 1.0.0"));
        assertTrue("回退时提醒数据目录被新版本用过: " + rollback,
                rollback.contains("数据目录曾被插件 1.1.0 用过，现在装的是 1.0.0"));
        assertTrue(f.installer.health("demo").text(),
                f.installer.health("demo").text().contains("数据目录曾被插件 1.1.0 用过，现在装的是 1.0.0"));
        assertEquals("回退之后数据目录原样还在", "written-by-tool", read(data.resolve("state.txt")).trim());
    }

    @Test public void aPluginWithoutTheDeclarationIsUnchanged() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, null, false, null);
        f.approveEverything();
        ToolResult result = runTool(f, f.load());
        assertTrue(result.output, result.output.contains("dumped"));
        assertTrue("没声明就没有这个变量: " + dumpOf(f), dumpOf(f).contains("DATA=[]"));
        assertFalse("也没建数据根", Files.exists(f.jar.resolve(".minion").resolve("plugins").resolve("data")));
    }

    @Test public void pluginDataFalseIsTheSameAsNotDeclaringIt() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, "false", false, null);
        f.approveEverything();
        ToolResult result = runTool(f, f.load());
        assertTrue(result.output, result.output.contains("dumped"));
        assertTrue("写 false 等于没声明: " + dumpOf(f), dumpOf(f).contains("DATA=[]"));
        assertFalse(Files.exists(f.jar.resolve(".minion").resolve("plugins").resolve("data")));
    }

    // ==================== Hook ====================

    @Test public void pluginHooksRunWithTheDataDirectory() throws Exception {
        Assume.assumeTrue("Hook 用 cmd 脚本，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, "true", true, null);
        try {
            f.approveEverything();
            PluginLoader.Runtime runtime = f.load();
            assertEquals(1, runtime.hooks.size());
            assertEquals("批准之后挂上了数据目录", Paths.get(dataPath(f)), runtime.hooks.get(0).dataDir());
            HookSystem system = new HookSystem(f.work);
            system.attachPluginHooks(runtime.hooks);
            assertEquals(1, system.run(HookSystem.STOP, "", null).executed);
            assertTrue("hook 把它拿到的数据目录写出来了", waitFor(f.hookOut));
            assertEquals("[" + dataPath(f) + "]", read(f.hookOut).trim());
        } finally {
            Files.deleteIfExists(f.hookOut);
        }
    }

    @Test public void hooksOfAPluginWithoutTheDeclarationSeeNoVariable() throws Exception {
        Assume.assumeTrue("Hook 用 cmd 脚本，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, null, true, null);
        try {
            f.approveEverything();
            HookSystem system = new HookSystem(f.work);
            system.attachPluginHooks(f.load().hooks);
            assertEquals(1, system.run(HookSystem.STOP, "", null).executed);
            assertTrue(waitFor(f.hookOut));
            assertEquals("[]", read(f.hookOut).trim());
        } finally {
            Files.deleteIfExists(f.hookOut);
        }
    }

    // ==================== MCP ====================

    @Test public void aStdioServerOfThePluginCarriesTheDirectoryInTheLaunchOverlayNotInTheFingerprint() throws Exception {
        Fixture f = new Fixture(tmp, "true", false, LOCAL_MCP);
        f.approveEverything();
        PluginLoader.ManagedMcp managed = f.load().mcpServers.get(0);
        assertNotNull("声明了数据目录的插件，它的 stdio 服务有叠层", managed.overlay);
        assertEquals(dataPath(f), managed.overlay.env.get("MINION_PLUGIN_DATA"));
        assertEquals(1, managed.overlay.env.size());
        assertTrue(managed.overlay.headers.isEmpty());
        assertFalse("值不进信任指纹（换目录不用重新批准）", managed.spec.env.containsKey("MINION_PLUGIN_DATA"));
        assertFalse("登记对象里也没有", managed.server.env.containsKey("MINION_PLUGIN_DATA"));
    }

    @Test public void aStdioServerOfAPluginWithoutTheDeclarationHasNoOverlay() throws Exception {
        Fixture f = new Fixture(tmp, null, false, LOCAL_MCP);
        f.approveEverything();
        assertNull(f.load().mcpServers.get(0).overlay);
    }

    @Test public void aRemoteServerGetsNoLaunchEnvironmentAndItsApprovalMaterialDoesNotPromiseOne() throws Exception {
        Fixture f = new Fixture(tmp, "true", false, "{\"remote\":{\"type\":\"http\",\"url\":\"https://mcp.intranet/api\"}}");
        PluginLoader.Approval pending = f.load().approvals.get(0);
        assertFalse("远程服务没有本地子进程：批准材料不提数据目录: " + pending.detail,
                pending.detail.contains("MINION_PLUGIN_DATA"));
        f.approveEverything();
        assertNull("远程服务没有本地子进程", f.load().mcpServers.get(0).overlay);
    }

    @Test public void theServerProcessSeesTheDirectoryWhenItStarts() throws Exception {
        Assume.assumeTrue("要起 java 子进程，只在 Windows 上跑", windows());
        Path dump = tmp.getRoot().toPath().resolve("mcp-env.txt");
        JsonObject server = new JsonObject();
        server.addProperty("command", System.getProperty("java.home") + "/bin/java");
        JsonArray args = new JsonArray();
        args.add("-cp");
        args.add(System.getProperty("java.class.path"));
        args.add(EnvDumpMcpServer.class.getName());
        args.add("MINION_PLUGIN_DATA");
        server.add("args", args);
        JsonObject env = new JsonObject();
        env.addProperty(EnvDumpMcpServer.DUMP_ENV, dump.toString());
        server.add("env", env);
        JsonObject servers = new JsonObject();
        servers.add("dump", server);
        Fixture f = new Fixture(tmp, "true", false, servers.toString());
        f.approveEverything();
        PluginLoader.ManagedMcp managed = f.load().mcpServers.get(0);

        McpManager mcp = new McpManager(McpStore.load(f.jar));
        try {
            assertNull(mcp.registerManaged(managed.server, managed.spec, managed.trustStore, managed.permissionSpec,
                    managed.overlay));
            mcp.ensureConnectedAsync(managed.server.name);
            assertTrue("托管服务器连上", await(60_000, () -> {
                McpServer s = server(mcp, managed.server.name);
                return s != null && s.state == McpServer.State.CONNECTED;
            }));
            assertTrue(read(dump), read(dump).contains("MINION_PLUGIN_DATA=" + dataPath(f)));
        } finally {
            mcp.shutdown();
        }
    }

    private static McpServer server(McpManager mcp, String name) {
        for (McpServer s : mcp.allServers()) if (s.name.equals(name)) return s;
        return null;
    }

    // ==================== 声明不合规、数据目录不可用 ====================

    @Test public void aMalformedDeclarationIsRejectedAtInstall() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path market = Files.createDirectories(tmp.getRoot().toPath().resolve("src"));
        plugin(market, "1.0.0", "\"yes\"", null, null);
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar), false);
        new PluginMarketplace(jar).add("local", "directory", market.toString());
        String result = installer.install("demo");
        assertFalse(result, result.startsWith("已安装"));
        assertTrue(result, result.contains("pluginData"));
        assertTrue(installer.installed().isEmpty());
    }

    @Test public void aMalformedDeclarationStopsLoading() throws Exception {
        // 旧宿主装上的包（那时还不认这个键）：新宿主不装载它，并说清楚是哪一条
        Path dir = plugin(Files.createDirectories(tmp.getRoot().toPath().resolve("src")), "1.0.0", "1", null, null);
        PluginInstaller installer = new PluginInstaller(tmp.newFolder("jar").toPath(),
                new PluginMarketplace(tmp.newFolder("jar2").toPath()), false);
        PluginLoader.Runtime runtime = new PluginLoader.Runtime();
        assertFalse(new PluginLoader(installer, ProjectTrustStore.load(tmp.newFolder("jar3").toPath()))
                .loadDir(dir, runtime));
        assertTrue(runtime.loadIssues.toString(), runtime.loadIssues.toString().contains("pluginData"));
        assertTrue(runtime.skills.isEmpty());
    }

    @Test public void anUnusableDataDirectoryStopsTheWholePlugin() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, "true", false, null);
        f.approveEverything();
        assertEquals(1, f.load().skills.size());
        // 数据目录里的标记属于别的插件（目录被拷贝或改名了）：不发放，整包不装载
        Path marker = f.dataDir().resolve(".minion-plugin-data.json");
        write(marker, "{\"plugin\":\"someone-else\",\"format\":1,\"versions\":[\"9.9.9\"]}");
        PluginInstaller.Health health = f.installer.health("demo");
        assertFalse(health.healthy());
        assertTrue(health.text(), health.text().contains("标记属于插件「someone-else」，不是 demo"));
        PluginLoader.Runtime runtime = f.load();
        assertTrue(runtime.loadIssues.toString(), runtime.loadIssues.toString().contains("标记属于插件「someone-else」"));
        assertTrue("整包不装载：技能、脚本工具一样都不给", runtime.skills.isEmpty() && runtime.tools.isEmpty());
        assertEquals("别人的标记原样留着", "{\"plugin\":\"someone-else\",\"format\":1,\"versions\":[\"9.9.9\"]}", read(marker));
    }

    // ==================== 审批材料与卸载 ====================

    @Test public void theApprovalMaterialMentionsTheDirectory() throws Exception {
        Fixture f = new Fixture(tmp, "true", true, LOCAL_MCP);
        PluginLoader.Runtime pending = f.load();
        assertEquals("Hook、MCP 服务、脚本工具各一项", 3, pending.approvals.size());
        for (PluginLoader.Approval a : pending.approvals)
            assertTrue(a.label + " 的批准材料: " + a.detail, a.detail.contains("MINION_PLUGIN_DATA"));
        assertTrue(pending.pendingTrust.toString(), pending.pendingTrust.toString().contains("MINION_PLUGIN_DATA"));
    }

    @Test public void theApprovalMaterialOfAPluginWithoutTheDeclarationDoesNotMentionIt() throws Exception {
        Fixture f = new Fixture(tmp, null, true, LOCAL_MCP);
        PluginLoader.Runtime pending = f.load();
        assertEquals(3, pending.approvals.size());
        for (PluginLoader.Approval a : pending.approvals)
            assertFalse(a.detail, a.detail.contains("MINION_PLUGIN_DATA"));
    }

    @Test public void uninstallKeepsTheDataDirectoryAndSaysHowToPurgeIt() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Fixture f = new Fixture(tmp, "true", false, null);
        f.approveEverything();
        runTool(f, f.load());
        String uninstalled = f.installer.uninstall("demo");
        assertTrue(uninstalled, uninstalled.startsWith("已卸载 demo"));
        assertTrue("卸载不删数据目录", Files.isRegularFile(f.dataDir().resolve("state.txt")));
        assertTrue("说明里指向清除命令: " + uninstalled, uninstalled.contains("/plugin data purge demo"));
    }
}
