package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.mcp.McpServer;
import com.minion.core.security.ProjectTrustStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W6：PluginLoader 对 hooks / mcpServers 的信任复核——
 * 复核开着：没批准的不进 hooks / mcpServers、逐条记入 pendingTrust；批准后才放行，脚本变了重新变成待批准；
 * 没有信任库可用 = 一律待批准；trust.store.v2=false = 放行但明示。单条畸形声明只跳过它自己。
 */
public class PluginLoaderTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String STAMP_V1 = "@echo off\r\nrem stamp v1\r\n";
    private static final String SERVE_V1 = "@echo off\r\nrem serve v1\r\n";

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 造插件源目录：skills + commands + 一条 hook（跑 hooks/stamp.cmd）；清单的其余字段由调用方补 */
    private Path plugin(Consumer<JsonObject> manifest) throws Exception {
        Path plugin = tmp.newFolder("market").toPath().resolve("demo");
        JsonObject m = new JsonObject();
        m.addProperty("name", "demo");
        m.addProperty("version", "1.0.0");
        m.addProperty("description", "loader");
        if (manifest != null) manifest.accept(m);
        write(plugin.resolve(".minion-plugin/plugin.json"), m.toString());
        write(plugin.resolve("skills/x/SKILL.md"), "---\nname: x\ndescription: x\n---\n正文\n");
        write(plugin.resolve("commands/deploy.md"),
                "---\ndescription: 部署\nargument-hint: <环境>\n---\n部署到 $ARGUMENTS\n");
        write(plugin.resolve("hooks/stamp.cmd"), STAMP_V1);
        write(plugin.resolve("hooks/hooks.json"), "{\"hooks\":{\"Stop\":[{\"matcher\":\"\",\"hooks\":[{\"type\":\"command\","
                + "\"command\":\"hooks/stamp.cmd\"}]}]}}");
        return plugin;
    }

    /** 登记目录市场并安装 demo */
    private PluginInstaller installed(Path plugin, Path jar) throws Exception {
        PluginMarketplace marketplace = new PluginMarketplace(jar);
        assertEquals("已登记市场 local（directory）", marketplace.add("local", "directory", plugin.getParent().toString()));
        PluginInstaller installer = new PluginInstaller(jar, marketplace);
        String result = installer.install("demo");
        assertTrue(result, result.startsWith("已安装 demo@1.0.0"));
        return installer;
    }

    private static Path cacheDir(PluginInstaller installer) {
        assertEquals(1, installer.installed().size());
        return installer.installed().get(0).cacheDir;
    }

    /** 测试直接往缓存目录里写文件之后，把锁文件里的包级摘要刷新一遍（生产路径上装完就没人再改缓存，改了就该报） */
    private static void settle(PluginInstaller installer) throws Exception {
        List<PluginLock.Entry> entries = new ArrayList<PluginLock.Entry>();
        for (PluginInstaller.Installed i : installer.installed())
            entries.add(new PluginLock.Entry(i.name, i.version, i.market, PluginLock.packageSha256(i.cacheDir),
                    java.util.Collections.<String, String>emptyMap()));
        new PluginLock(installer.lockFile().getParent()).write(entries);
    }

    private static JsonObject servers(String id, JsonObject server) {
        JsonObject all = new JsonObject();
        all.add(id, server);
        return all;
    }

    /** stdio 服务器：cmd /c &lt;scriptArg&gt;；带两个环境变量（一个占位、一个像令牌） */
    private static JsonObject stdio(String scriptArg) {
        JsonObject server = new JsonObject();
        server.addProperty("command", "cmd");
        JsonArray args = new JsonArray();
        args.add("/c");
        args.add(scriptArg);
        server.add("args", args);
        JsonObject env = new JsonObject();
        env.addProperty("NOTE", "demo");
        env.addProperty("API_TOKEN", "secret-value-xyz");
        server.add("env", env);
        return server;
    }

    private static JsonObject remote() {
        JsonObject server = new JsonObject();
        server.addProperty("type", "http");
        server.addProperty("url", "https://mcp.intranet/api");
        JsonObject headers = new JsonObject();
        headers.addProperty("Authorization", "Bearer secret-token-value");
        server.add("headers", headers);
        return server;
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    private static PluginLoader.Approval approvalOf(PluginLoader.Runtime runtime, String kind) {
        List<PluginLoader.Approval> found = new ArrayList<PluginLoader.Approval>();
        for (PluginLoader.Approval a : runtime.approvals) if (a.kind.equals(kind)) found.add(a);
        assertEquals(kind + " 的批准项恰一条", 1, found.size());
        return found.get(0);
    }

    @Test public void unapprovedExecutablesAreHeldInPendingTrustUntilApproved() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("mcpServers", servers("tools", stdio("${CLAUDE_PLUGIN_ROOT}/scripts/serve.cmd"))));
        write(plugin.resolve("scripts/serve.cmd"), SERVE_V1);
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);

        // 没批准：资料级能力照常，可执行能力一条都不放行，逐条说明
        PluginLoader.Runtime held = new PluginLoader(installer, store).loadEnabled();
        assertEquals(1, held.skills.size());
        assertEquals(1, held.commands.size());
        assertTrue(held.loadIssues.toString(), held.loadIssues.isEmpty());
        assertTrue("没批准的 hook 不进 hooks", held.hooks.isEmpty());
        assertTrue("没批准的 MCP 不进 mcpServers", held.mcpServers.isEmpty());
        assertEquals(2, held.pendingApprovalsOf("demo").size());
        assertTrue(held.hasExecutables("demo"));
        assertFalse(held.hasExecutables("other"));
        assertEquals(2, held.pendingTrust.size());
        assertTrue(held.pendingTrust.get(0), held.pendingTrust.get(0).contains("Hook Stop"));
        assertTrue(held.pendingTrust.get(0), held.pendingTrust.get(0).contains("stamp.cmd"));
        assertTrue(held.pendingTrust.get(0), held.pendingTrust.get(0).contains("/plugin approve demo"));
        PluginLoader.Approval mcp = approvalOf(held, PluginLoader.Approval.KIND_MCP);
        assertEquals("MCP 服务 tools", mcp.label);
        assertTrue(mcp.detail, mcp.detail.contains("API_TOKEN"));
        assertFalse("清单里只列环境变量的名字，不列值", mcp.detail.contains("secret-value-xyz"));
        assertTrue(mcp.detail, mcp.detail.contains("serve.cmd"));

        // 批准两条 → 放行
        for (PluginLoader.Approval approval : held.approvals) store.approve(approval.spec);
        PluginLoader.Runtime approved = new PluginLoader(installer, store).loadEnabled();
        assertTrue(approved.pendingTrust.toString(), approved.pendingTrust.isEmpty());
        assertEquals(0, approved.pendingApprovalsOf("demo").size());
        assertEquals("hooks/stamp.cmd", approved.hooks.get(0).command());
        assertEquals("Stop", approved.hooks.get(0).event());
        Path cache = cacheDir(installer);
        PluginLoader.ManagedMcp managed = approved.mcpServers.get(0);
        assertEquals("plugin:demo:tools", managed.server.name);
        assertEquals(McpServer.STDIO, managed.server.transport);
        assertTrue(managed.server.enabled);
        assertEquals("${CLAUDE_PLUGIN_ROOT} 换成缓存里的插件目录",
                Arrays.asList("/c", cache.toString() + "/scripts/serve.cmd"), managed.server.args);
        assertEquals("secret-value-xyz", managed.server.env.get("API_TOKEN"));
        assertEquals("脚本内容进指纹", "serve.cmd",
                managed.spec.referencedScripts.get(0).getFileName().toString());
        assertSame("连接前再核一次用的就是这份信任库", store, managed.trustStore);

        // 批准后 hook 脚本变了：这一条重新变成待批准，MCP 那条不受影响
        write(cache.resolve("hooks/stamp.cmd"), "@echo off\r\nrem stamp v2\r\n");
        settle(installer);
        PluginLoader.Runtime changed = new PluginLoader(installer, store).loadEnabled();
        assertTrue(changed.hooks.isEmpty());
        assertEquals(1, changed.mcpServers.size());
        assertEquals(1, changed.pendingTrust.size());
        assertTrue(changed.pendingTrust.get(0), changed.pendingTrust.get(0).contains("Hook Stop"));

        // 脚本改回原样：指纹对上，旧批准继续有效，不用再批一次
        write(cache.resolve("hooks/stamp.cmd"), STAMP_V1);
        settle(installer);
        assertEquals(1, new PluginLoader(installer, store).loadEnabled().hooks.size());

        // 反过来：MCP 的脚本变了，只有 MCP 那条失效
        write(cache.resolve("scripts/serve.cmd"), "@echo off\r\nrem serve v2\r\n");
        settle(installer);
        PluginLoader.Runtime other = new PluginLoader(installer, store).loadEnabled();
        assertEquals(1, other.hooks.size());
        assertTrue(other.mcpServers.isEmpty());
        assertEquals(1, other.pendingTrust.size());
        assertTrue(other.pendingTrust.get(0), other.pendingTrust.get(0).contains("MCP 服务 tools"));
    }

    /** 没有信任库可用（null）：什么都没法批准，可执行能力一律待批准，且不冒充「已复核」 */
    @Test public void withoutATrustStoreNothingExecutableGetsThrough() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("mcpServers", servers("tools", stdio("scripts/serve.cmd"))));
        write(plugin.resolve("scripts/serve.cmd"), SERVE_V1);
        PluginLoader.Runtime runtime = new PluginLoader(installed(plugin, jar), null).loadEnabled();
        assertTrue(runtime.hooks.isEmpty());
        assertTrue(runtime.mcpServers.isEmpty());
        assertEquals(2, runtime.pendingTrust.size());
        assertEquals(2, runtime.pendingApprovalsOf("demo").size());
        assertTrue("复核开着就不该出现「未经复核即启用」的告示", runtime.trustNotices.isEmpty());
    }

    /** trust.store.v2=false：照其余可执行配置的口径放行，但在 trustNotices 里逐条写明没有复核过，连接前也不再复核 */
    @Test public void trustReviewOffEnablesExecutablesLoudly() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("mcpServers", servers("tools", stdio("scripts/serve.cmd"))));
        write(plugin.resolve("scripts/serve.cmd"), SERVE_V1);
        PluginLoader.Runtime runtime = new PluginLoader(installed(plugin, jar),
                ProjectTrustStore.load(jar), false).loadEnabled();
        assertEquals(1, runtime.hooks.size());
        assertEquals(1, runtime.mcpServers.size());
        assertTrue(runtime.pendingTrust.isEmpty());
        assertEquals(2, runtime.trustNotices.size());
        assertTrue(runtime.trustNotices.get(0), runtime.trustNotices.get(0).contains("Hook Stop"));
        assertTrue(runtime.trustNotices.get(1), runtime.trustNotices.get(1).contains("MCP 服务 tools"));
        for (String notice : runtime.trustNotices)
            assertTrue(notice, notice.contains("trust.store.v2=false") && notice.contains("未经复核"));
        assertNull("复核关闭：不带信任库，连接前那道复核一并跳过", runtime.mcpServers.get(0).trustStore);
    }

    /** 远程 MCP 没有本地子进程，但地址与请求头同样纳入批准；清单里只列请求头的名字 */
    @Test public void remoteServerApprovalCoversUrlAndHeaders() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("mcpServers", servers("remote", remote())));
        ProjectTrustStore store = ProjectTrustStore.load(jar);
        PluginInstaller installer = installed(plugin, jar);
        PluginLoader.Approval approval = approvalOf(
                new PluginLoader(installer, store).loadEnabled(), PluginLoader.Approval.KIND_MCP);
        assertFalse(approval.approved);
        assertEquals("plugin:demo:mcp:remote", approval.spec.id);
        assertEquals("https://mcp.intranet/api", approval.spec.command);
        assertEquals("Bearer secret-token-value", approval.spec.env.get("Authorization"));
        assertTrue(approval.detail, approval.detail.contains("Authorization"));
        assertFalse("请求头的值不出现在清单里", approval.detail.contains("secret-token-value"));

        store.approve(approval.spec);
        PluginLoader.ManagedMcp managed = new PluginLoader(installer, store).loadEnabled().mcpServers.get(0);
        assertEquals("plugin:demo:remote", managed.server.name);
        assertEquals("http 写法归一成 streamable", McpServer.STREAMABLE, managed.server.transport);
        assertEquals("https://mcp.intranet/api", managed.server.url);
        assertEquals("Bearer secret-token-value", managed.server.headers.get("Authorization"));
        assertTrue("远程服务器没有本地脚本", managed.spec.referencedScripts.isEmpty());
    }

    /**
     * 单条畸形的 mcpServers 声明只跳过它自己。以前读 command 时拿到的是整个对象，一条畸形就让整个装载抛异常，
     * 所有插件的技能、命令一起装不上。
     */
    @Test public void malformedServerEntriesAreSkippedWithoutFailingTheLoad() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        JsonObject all = new JsonObject();
        all.add("bad name!", stdio("scripts/serve.cmd"));
        all.add("nocmd", new JsonObject());
        JsonObject numeric = new JsonObject();
        numeric.addProperty("command", "cmd");
        JsonArray numbers = new JsonArray();
        numbers.add(new JsonPrimitive(1));
        numbers.add(new JsonPrimitive(2));
        numeric.add("args", numbers);
        all.add("weirdargs", numeric);
        JsonObject numbered = stdio("scripts/serve.cmd");
        JsonObject env = new JsonObject();
        env.addProperty("API_TOKEN", 12345);
        numbered.add("env", env);
        all.add("numenv", numbered);
        all.add("ok", stdio("scripts/serve.cmd"));
        Path plugin = plugin(m -> m.add("mcpServers", all));
        write(plugin.resolve("scripts/serve.cmd"), SERVE_V1);
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);

        PluginLoader.Runtime runtime = new PluginLoader(installer, store).loadEnabled();
        assertEquals(runtime.loadIssues.toString(), 4, runtime.loadIssues.size());
        assertTrue(runtime.loadIssues.get(0), runtime.loadIssues.get(0).contains("bad name!"));
        assertTrue(runtime.loadIssues.get(1), runtime.loadIssues.get(1).contains("nocmd"));
        assertTrue("env 的值不是字符串：不悄悄转成 \"12345\"（" + runtime.loadIssues.get(2) + "）",
                runtime.loadIssues.get(2).contains("numenv"));
        assertTrue("args 里的数字：不悄悄转成 \"1\" \"2\"（" + runtime.loadIssues.get(3) + "）",
                runtime.loadIssues.get(3).contains("weirdargs"));
        assertEquals("好的那条照常复核", 2, runtime.pendingTrust.size());
        assertTrue(runtime.pendingTrust.get(1), runtime.pendingTrust.get(1).contains("MCP 服务 ok"));
        assertEquals("资料级能力不受影响", 1, runtime.skills.size());
        assertEquals(1, runtime.commands.size());

        store.approve(approvalOf(runtime, PluginLoader.Approval.KIND_MCP).spec);
        PluginLoader.Runtime approved = new PluginLoader(installer, store).loadEnabled();
        assertEquals(1, approved.mcpServers.size());
        assertEquals("ok", approved.mcpServers.get(0).serverId);
    }

    /** hooks.json 坏了（不是 JSON / 事件名不认识）：这个插件的 hook 一条都不接并说明原因；技能、命令、MCP 照常 */
    @Test public void invalidHooksJsonDisablesOnlyTheHooks() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("mcpServers", servers("tools", stdio("scripts/serve.cmd"))));
        write(plugin.resolve("scripts/serve.cmd"), SERVE_V1);
        write(plugin.resolve("hooks/hooks.json"), "{not json");
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);

        String[] invalid = {"{not json", "{\"hooks\":{\"Nope\":[]}}", "{\"hooks\":{\"Stop\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"\"}]}]}}"};
        for (String content : invalid) {
            write(cacheDir(installer).resolve("hooks/hooks.json"), content);
            settle(installer);
            PluginLoader.Runtime runtime = new PluginLoader(installer, store).loadEnabled();
            assertTrue(runtime.hooks.isEmpty());
            assertEquals(runtime.loadIssues.toString(), 1, runtime.loadIssues.size());
            assertTrue(runtime.loadIssues.get(0), runtime.loadIssues.get(0).contains("hooks/hooks.json 无效"));
            assertEquals("hook 一条都不登记，只剩 MCP", 1, runtime.approvals.size());
            assertEquals(PluginLoader.Approval.KIND_MCP, runtime.approvals.get(0).kind);
            assertEquals(1, runtime.skills.size());
            assertEquals(1, runtime.commands.size());
        }
    }

    /** 文件名当不了命令的（带空白 / 冒号）跳过并说明；CRLF 文件的正文不带 \r。（lsp / statusLine 的声明从能力补齐 WP17 起按不支持拒绝，见下一个用例） */
    @Test public void unusableCommandFilesAreSkipped() throws Exception {
        // 规则本身（冒号 / 斜杠在 Windows 上造不出这样的文件名，所以规则直接测）
        assertFalse(PluginLoader.validCommandName(null));
        assertFalse(PluginLoader.validCommandName(""));
        assertFalse(PluginLoader.validCommandName("bad name"));
        assertFalse(PluginLoader.validCommandName("a:b"));
        assertFalse(PluginLoader.validCommandName("a/b"));
        assertFalse(PluginLoader.validCommandName("a\\b"));
        assertFalse(PluginLoader.validCommandName(repeat('x', 65)));
        assertTrue(PluginLoader.validCommandName("deploy"));
        assertTrue(PluginLoader.validCommandName("code-review.v2_测试"));

        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> { });
        write(plugin.resolve("commands/bad name.md"), "x");
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (!windows) write(plugin.resolve("commands/a:b.md"), "y");   // Windows 的文件名里没有冒号
        write(plugin.resolve("commands/release.md"), "---\r\ndescription: 发布\r\n---\r\n发布到 $ARGUMENTS\r\n");
        PluginLoader.Runtime runtime = new PluginLoader(installed(plugin, jar), ProjectTrustStore.load(jar)).loadEnabled();

        List<String> names = new ArrayList<String>();
        for (PluginLoader.PluginCommand c : runtime.commands) names.add(c.name);
        assertEquals(Arrays.asList("deploy", "release"), names);
        PluginLoader.PluginCommand deploy = runtime.commands.get(0);
        assertEquals("demo:deploy", deploy.qualified());
        assertEquals("部署", deploy.description);
        assertEquals("<环境>", deploy.argumentHint);
        assertEquals("部署到 $ARGUMENTS", deploy.promptBody);
        assertEquals("发布到 $ARGUMENTS", runtime.commands.get(1).promptBody);
        assertEquals(runtime.loadIssues.toString(), windows ? 1 : 2, runtime.loadIssues.size());
        assertTrue(runtime.loadIssues.toString(), String.join(" | ", runtime.loadIssues).contains("bad name.md 已跳过"));
        if (!windows) assertTrue(runtime.loadIssues.toString(), String.join(" | ", runtime.loadIssues).contains("a:b.md 已跳过"));
    }

    /**
     * 能力补齐 WP17：声明了 lspServers / statusLine（这个 minion 没有执行接线的扩展点）的包按不支持明确拒绝——
     * 装不上、直接装载目录也不装载。以前是装上是健康的、装载了、只在清单里列一句「不支持」。
     */
    @Test public void lspAndStatusLineDeclarationsAreRejectedAsUnsupported() throws Exception {
        Path jar = tmp.newFolder("jar-unsupported").toPath();
        Path plugin = plugin(m -> {
            m.addProperty("statusLine", "echo hi");
            JsonObject lsp = new JsonObject();
            lsp.addProperty("java", "jdtls");
            m.add("lspServers", lsp);
        });
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar));
        PluginLoader.Runtime direct = new PluginLoader.Runtime();
        assertFalse("直接装载目录：不装载", new PluginLoader(installer, ProjectTrustStore.load(jar)).loadDir(plugin, direct));
        assertTrue("技能、命令都不给", direct.skills.isEmpty() && direct.commands.isEmpty());
        String issues = String.join(" | ", direct.loadIssues);
        assertTrue(issues, issues.contains("[plugin.unsupported] 插件 demo 声明了 lspServers（java）"));
        assertTrue(issues, issues.contains("[plugin.unsupported] 插件 demo 声明了 statusLine"));

        new PluginMarketplace(jar).add("local", "directory", plugin.getParent().toString());
        String refused = installer.install("demo");
        assertFalse(refused, refused.startsWith("已安装"));
        assertTrue(refused, refused.contains("[plugin.unsupported]") && refused.contains("已保留原版本"));
        assertTrue("没有装上", installer.installed().isEmpty());
    }

    private static String tool(String name, String entry) {
        return "{\"name\":\"" + name + "\",\"description\":\"d\",\"runtime\":\"cmd\",\"entry\":\"" + entry + "\","
                + "\"parameters\":{\"type\":\"object\",\"properties\":{}}}";
    }

    /** WP15：声明的必填环境变量在宿主里没有值——健康检查不通过、整个插件不装载（和别的健康问题同一个口径），报告里点名缺哪个（只有名字）；
     *  不经过安装器的目录（--plugin-dir）没有健康检查这一步：只跳过那一个工具，批准清单里不出现它 */
    @Test public void aToolWhoseRequiredVariableIsMissingFailsTheHealthCheckOrIsSkipped() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = tmp.newFolder("market").toPath().resolve("demo");
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", "1.0.0");
        manifest.addProperty("description", "loader");
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.toString());
        write(plugin.resolve("scripts/stamp.cmd"), "@echo off\r\n");
        JsonObject fine = JsonParser.parseString(tool("stamp", "scripts/stamp.cmd")).getAsJsonObject();
        fine.add("env", JsonParser.parseString("{\"PATH\":\"required\",\"WP15_TEST_MISSING_VARIABLE\":\"optional\"}"));
        write(plugin.resolve("tools/stamp.json"), fine.toString());
        JsonObject broken = JsonParser.parseString(tool("broken", "scripts/stamp.cmd")).getAsJsonObject();
        broken.add("env", JsonParser.parseString("{\"WP15_TEST_MISSING_VARIABLE\":\"required\"}"));
        write(plugin.resolve("tools/broken.json"), broken.toString());
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);

        PluginInstaller.Health health = installer.health("demo");
        assertFalse(health.text(), health.healthy());
        assertTrue(health.text(), health.text().contains(
                "plugin_demo_broken 的必填环境变量 WP15_TEST_MISSING_VARIABLE 在宿主环境里没有值"));
        PluginLoader.Runtime held = new PluginLoader(installer, store).loadEnabled();
        assertEquals("健康检查不过的插件整个不装载", 1, held.loadIssues.size());
        assertTrue(held.loadIssues.get(0), held.loadIssues.get(0).contains("WP15_TEST_MISSING_VARIABLE 在宿主环境里没有值"));
        assertTrue(held.tools.isEmpty() && held.pendingApprovalsOf("demo").isEmpty());

        PluginLoader.Runtime extra = new PluginLoader.Runtime();
        assertTrue(new PluginLoader(installer, store).loadDir(plugin, extra));
        assertEquals(extra.loadIssues.toString(), 1, extra.loadIssues.size());
        assertTrue(extra.loadIssues.get(0), extra.loadIssues.get(0).contains(
                "plugin_demo_broken 已跳过：声明的必填环境变量 WP15_TEST_MISSING_VARIABLE 在宿主环境里没有值"));
        List<PluginLoader.Approval> pendingTools = new ArrayList<PluginLoader.Approval>();
        for (PluginLoader.Approval a : extra.pendingApprovalsOf("demo"))
            if (PluginLoader.Approval.KIND_TOOL.equals(a.kind)) pendingTools.add(a);
        assertEquals("缺必填变量的不进批准清单", 1, pendingTools.size());
        assertTrue(pendingTools.get(0).detail, pendingTools.get(0).detail.contains(
                "从宿主环境读取（值不显示）: PATH（必填）、WP15_TEST_MISSING_VARIABLE（可选）"));
        for (PluginLoader.Approval a : pendingTools) store.approve(a.spec);
        PluginLoader.Runtime approved = new PluginLoader.Runtime();
        assertTrue(new PluginLoader(installer, store).loadDir(plugin, approved));
        assertEquals("批准了也只有能跑的那一个", 1, approved.tools.size());
        assertEquals("plugin_demo_stamp", approved.tools.get(0).toolName);
    }

    /** W7：包根 tools/ 与技能目录 tools/ 里的脚本工具声明同样走信任复核；坏声明只跳过自己；一个插件最多 16 个 */
    @Test public void scriptToolsAreReviewedLikeOtherExecutables() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = tmp.newFolder("market").toPath().resolve("demo");
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", "1.0.0");
        manifest.addProperty("description", "loader");
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.toString());
        write(plugin.resolve("scripts/stamp.cmd"), "@echo off\r\n");
        write(plugin.resolve("tools/stamp.json"), tool("stamp", "scripts/stamp.cmd"));
        write(plugin.resolve("skills/doc/SKILL.md"), "---\nname: doc\ndescription: 文档\n---\n正文\n");
        write(plugin.resolve("skills/doc/scripts/count.cmd"), "@echo off\r\n");
        write(plugin.resolve("skills/doc/tools/count.json"), tool("count", "scripts/count.cmd"));
        write(plugin.resolve("tools/bad.json"), "{");
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);

        PluginLoader.Runtime held = new PluginLoader(installer, store).loadEnabled();
        assertTrue("没批准的脚本工具不进 Runtime.tools", held.tools.isEmpty());
        List<PluginLoader.Approval> pendingTools = new ArrayList<PluginLoader.Approval>();
        for (PluginLoader.Approval a : held.pendingApprovalsOf("demo"))
            if (PluginLoader.Approval.KIND_TOOL.equals(a.kind)) pendingTools.add(a);
        assertEquals("包根的与技能目录里的都算这个插件的", 2, pendingTools.size());
        assertTrue(held.pendingTrust.get(0), held.pendingTrust.get(0).contains("脚本工具 plugin_demo_stamp 未获批准"));
        assertTrue(held.pendingTrust.get(0), held.pendingTrust.get(0).contains("运行时: cmd；脚本: scripts/stamp.cmd"));
        assertEquals(held.loadIssues.toString(), 1, held.loadIssues.size());
        assertTrue(held.loadIssues.get(0), held.loadIssues.get(0).contains("tools/bad.json 已跳过"));

        for (PluginLoader.Approval a : pendingTools) store.approve(a.spec);
        PluginLoader.Runtime approved = new PluginLoader(installer, store).loadEnabled();
        assertEquals(2, approved.tools.size());
        assertEquals("包根 tools/ 在前，技能目录 tools/ 在后", "plugin_demo_stamp", approved.tools.get(0).toolName);
        assertEquals("plugin_demo_count", approved.tools.get(1).toolName);
        assertEquals("demo", approved.tools.get(1).ownerKey());
        assertEquals("plugin:demo:tool:count", approved.tools.get(1).trustId());
        assertTrue(approved.pendingTrust.toString(), approved.pendingTrust.isEmpty());

        // 一个插件最多 16 个：多出来的不装载并说明（新脚本放在另一个目录，不动已批准工具的脚本目录）
        Path cache = cacheDir(installer);
        for (int i = 0; i < 20; i++) {
            write(cache.resolve("more/t" + i + ".cmd"), "@echo off\r\n");
            write(cache.resolve("tools/t" + i + ".json"), tool("t" + i, "more/t" + i + ".cmd"));
        }
        settle(installer);
        PluginLoader.Runtime capped = new PluginLoader(installer, store).loadEnabled();
        // 排在第 17 位之后的（t15..t19 与技能里的 count）不装载并说明；没批准的本来就不进 tools，所以只剩 stamp
        List<String> live = new ArrayList<String>();
        for (ScriptToolDeclaration d : capped.tools) live.add(d.toolName);
        assertEquals(Arrays.asList("plugin_demo_stamp"), live);
        int over = 0;
        boolean countCapped = false;
        for (String issue : capped.loadIssues)
            if (issue.contains("最多声明 16 个脚本工具")) {
                over++;
                if (issue.contains("plugin_demo_count")) countCapped = true;
            }
        assertEquals(6, over);
        assertTrue("已批准的 count 排到上限之外也不装载", countCapped);
    }

    // ==================== W8：权限声明 ====================

    private static final String DECLARED =
            "{'fsRead':['workspace'],'fsWrite':[],'exec':true,'network':[],'mcp':false}".replace('\'', '"');

    /** 换掉缓存里的 plugin.json（改 permissions 等），并刷新锁文件摘要 */
    private static void rewriteManifest(PluginInstaller installer, String manifestJson) throws Exception {
        write(cacheDir(installer).resolve(".minion-plugin/plugin.json"), manifestJson);
        settle(installer);
    }

    @Test public void thePermissionDeclarationIsApprovedFirstAndGatesEveryExecutable() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("permissions", JsonParser.parseString(DECLARED)));
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);

        PluginLoader.Runtime held = new PluginLoader(installer, store).loadEnabled();
        PluginLoader.Approval permission = held.permissionsOf("demo");
        assertNotNull(permission);
        assertEquals(PluginLoader.Approval.KIND_PERMISSIONS, permission.kind);
        assertEquals("权限声明排在批准清单第一项", permission, held.approvals.get(0));
        assertEquals("读取范围: workspace；写入范围: 无；执行本地命令: 是；联网: 无；MCP: 否", permission.detail);
        assertFalse(permission.approved);
        assertEquals("plugin:demo:permissions", permission.spec.id);
        assertTrue("声明本身不算可执行能力，插件的 Hook 算", held.hasExecutables("demo"));
        assertTrue(held.pendingTrust.toString(), held.pendingTrust.get(0).startsWith("demo 的权限声明未获批准，它的可执行能力一并搁置"));
        assertTrue("权限声明没批准：Hook 自己的指纹对得上也不启用", held.hooks.isEmpty());

        // 只批准 Hook 那一条：还是不启用，并说明要先看权限声明
        store.approve(approvalOf(held, PluginLoader.Approval.KIND_HOOK).spec);
        PluginLoader.Runtime half = new PluginLoader(installer, store).loadEnabled();
        assertTrue(half.hooks.isEmpty());
        assertTrue(half.pendingTrust.toString(), half.pendingTrust.get(1).contains("先看上面的「权限声明」"));

        // 批准权限声明：Hook 放行（它自己的批准还在）
        store.approve(permission.spec);
        PluginLoader.Runtime live = new PluginLoader(installer, store).loadEnabled();
        assertEquals(1, live.hooks.size());
        assertTrue(live.permissionsOf("demo").approved);
        assertTrue(live.pendingTrust.toString(), live.pendingTrust.isEmpty());

        // 权限扩大（多了联网）：声明这条记录对不上，整个插件的可执行能力一起变回待批准
        String manifest = new String(Files.readAllBytes(cacheDir(installer).resolve(".minion-plugin/plugin.json")),
                StandardCharsets.UTF_8);
        rewriteManifest(installer, manifest.replace("\"network\":[]", "\"network\":[\"intranet\"]"));
        PluginLoader.Runtime widened = new PluginLoader(installer, store).loadEnabled();
        assertTrue("权限扩大后 Hook 重新待批准", widened.hooks.isEmpty());
        assertFalse(widened.permissionsOf("demo").approved);
        assertTrue(widened.permissionsOf("demo").detail, widened.permissionsOf("demo").detail.contains("联网: intranet"));
        assertEquals(2, widened.pendingTrust.size());
        store.approve(widened.permissionsOf("demo").spec);
        assertEquals("重新批准权限声明后，Hook 自己的批准仍然有效", 1,
                new PluginLoader(installer, store).loadEnabled().hooks.size());
    }

    @Test public void entriesThatContradictThePermissionDeclarationAreSkipped() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("permissions", JsonParser.parseString(
                "{\"fsRead\":[\"workspace\"],\"fsWrite\":[],\"exec\":false,\"network\":[],\"mcp\":false}")));
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);
        Path cache = cacheDir(installer);
        write(cache.resolve("tools/w.json"), tool("w", "hooks/stamp.cmd"));
        write(cache.resolve("tools/r.json"), tool("r", "hooks/stamp.cmd").replace("{\"name\"", "{\"readOnly\":true,\"name\""));
        settle(installer);

        PluginLoader.Runtime runtime = new PluginLoader(installer, store).loadEnabled();
        String issues = String.join("\n", runtime.loadIssues);
        assertTrue(issues, issues.contains("声明了 exec:false（不启动本地命令），却带有 1 条 Hook：已跳过"));
        assertTrue(issues, issues.contains("的脚本工具 plugin_demo_r 已跳过：声明了 exec:false（不启动本地命令）"));
        assertTrue(issues, issues.contains("的脚本工具 plugin_demo_w 已跳过：声明了 exec:false（不启动本地命令）"));
        assertEquals("互相矛盾的条目不进批准清单：只剩权限声明",
                java.util.Collections.singletonList(PluginLoader.Approval.KIND_PERMISSIONS), kinds(runtime));
        assertEquals("资料级能力照常", 1, runtime.skills.size());

        // exec:true、fsWrite 为空：不声明只读的脚本工具自相矛盾；只读的那个照常走复核
        rewriteManifest(installer, "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"loader\","
                + "\"permissions\":{\"fsRead\":[\"workspace\"],\"fsWrite\":[],\"exec\":true,\"network\":[],\"mcp\":true}}");
        PluginLoader.Runtime writes = new PluginLoader(installer, store).loadEnabled();
        assertTrue(String.join("\n", writes.loadIssues),
                String.join("\n", writes.loadIssues).contains("的脚本工具 plugin_demo_w 已跳过：声明了 fsWrite 为空（不写文件）"));
        assertEquals(java.util.Arrays.asList(PluginLoader.Approval.KIND_PERMISSIONS, PluginLoader.Approval.KIND_HOOK,
                PluginLoader.Approval.KIND_TOOL), kinds(writes));

        // exec:false 却有要启动子进程的 MCP；network 为空却有远程 MCP
        rewriteManifest(installer, "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"loader\","
                + "\"permissions\":{\"fsRead\":[\"workspace\"],\"fsWrite\":[\"workspace\"],\"exec\":false,\"network\":[],\"mcp\":true},"
                + "\"mcpServers\":{\"local\":" + stdio("scripts/serve.cmd") + ",\"remote\":" + remote() + "}}");
        PluginLoader.Runtime mcp = new PluginLoader(installer, store).loadEnabled();
        String mcpIssues = String.join("\n", mcp.loadIssues);
        assertTrue(mcpIssues, mcpIssues.contains("的 MCP 服务 local 已跳过：声明了 exec:false（不启动本地命令），MCP 服务却要启动本地子进程"));
        assertTrue(mcpIssues, mcpIssues.contains("的 MCP 服务 remote 已跳过：声明了 network 为空（不联网），MCP 服务却是远程传输"));
        assertTrue(mcp.mcpServers.isEmpty());

        // mcp:false 却声明了 MCP
        rewriteManifest(installer, "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"loader\","
                + "\"permissions\":{\"fsRead\":[\"workspace\"],\"fsWrite\":[],\"exec\":true,\"network\":[\"intranet\"],\"mcp\":false},"
                + "\"mcpServers\":{\"remote\":" + remote() + "}}");
        PluginLoader.Runtime noMcp = new PluginLoader(installer, store).loadEnabled();
        assertTrue(String.join("\n", noMcp.loadIssues),
                String.join("\n", noMcp.loadIssues).contains("的 MCP 服务 remote 已跳过：声明了 mcp:false，却声明了 MCP 服务"));
        assertTrue(noMcp.mcpServers.isEmpty());
    }

    private static List<String> kinds(PluginLoader.Runtime runtime) {
        List<String> out = new ArrayList<String>();
        for (PluginLoader.Approval a : runtime.approvals) out.add(a.kind);
        return out;
    }

    @Test public void aMalformedPermissionDeclarationHoldsEverything() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Path plugin = plugin(m -> m.add("permissions", JsonParser.parseString("{\"fsRead\":\"workspace\"}")));
        PluginInstaller installer = installed(plugin, jar);
        ProjectTrustStore store = ProjectTrustStore.load(jar);

        PluginLoader.Runtime runtime = new PluginLoader(installer, store).loadEnabled();
        assertTrue(String.join("\n", runtime.loadIssues), String.join("\n", runtime.loadIssues)
                .contains("permissions 声明无效，它的可执行能力一律不启用: fsRead 须是字符串数组"));
        assertTrue("声明无效：登记不出权限声明记录", runtime.permissionsOf("demo") == null);
        assertTrue(runtime.hooks.isEmpty());
        assertTrue(runtime.pendingTrust.toString(), runtime.pendingTrust.get(0).contains("权限声明无效或还没批准"));
        store.approve(approvalOf(runtime, PluginLoader.Approval.KIND_HOOK).spec);
        assertTrue("给 Hook 自己的批准也救不回来", new PluginLoader(installer, store).loadEnabled().hooks.isEmpty());

        // 各种写错的地方都说清楚
        String[][] bad = {
                {"[]", "permissions 须是 JSON 对象"},
                {"{\"root\":true}", "不认识的键 root"},
                {"{\"exec\":\"yes\"}", "exec 须是 true 或 false"},
                {"{\"network\":[1]}", "network 里的每一项须是字符串"},
                {"{\"fsWrite\":\"workspace\"}", "fsWrite 须是字符串数组"},
                {"{\"fsRead\":[\"a\\\"b\"]}", "范围名不合规矩"},
        };
        for (String[] c : bad) {
            try {
                PluginPermissions.parse(JsonParser.parseString(c[0]));
                fail(c[0] + " 应当被拒绝");
            } catch (java.io.IOException expected) {
                assertTrue(c[0] + " → " + expected.getMessage(), expected.getMessage().contains(c[1]));
            }
        }
        // 没写的键 = 未表态（不作限制）；范围名去重排序后进指纹
        PluginPermissions partial = PluginPermissions.parse(JsonParser.parseString(
                "{\"fsRead\":[\"b\",\"a\",\"a\"],\"mcp\":true}"));
        assertNull(partial.exec);
        assertFalse(partial.forbidsExec());
        assertEquals(java.util.Arrays.asList("a", "b"), partial.fsRead);
        assertTrue(partial.summary(), partial.summary().contains("执行本地命令: 未表态") && partial.summary().contains("MCP: 是"));
        PluginPermissions reordered = PluginPermissions.parse(JsonParser.parseString(
                "{\"mcp\":true,\"fsRead\":[\"a\",\"b\"]}"));
        assertEquals("键的顺序、重复项不影响指纹", partial.spec(plugin, "demo").fingerprint(),
                reordered.spec(plugin, "demo").fingerprint());
        assertNull("没声明 permissions", PluginPermissions.parse(null));
        assertNull(PluginPermissions.parse(JsonParser.parseString("null")));
    }

    /** 没声明 permissions 的插件：没有权限声明记录，其余行为与 W6 / W7 相同 */
    @Test public void aPluginWithoutPermissionsBehavesAsBefore() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginInstaller installer = installed(plugin(null), jar);
        PluginLoader.Runtime runtime = new PluginLoader(installer, ProjectTrustStore.load(jar)).loadEnabled();
        assertNull(runtime.permissionsOf("demo"));
        assertEquals(java.util.Arrays.asList(PluginLoader.Approval.KIND_HOOK), kinds(runtime));
        assertNull("脚本工具没有权限声明记录可复核", runtime.tools.isEmpty() ? null : runtime.tools.get(0).permissionSpec);
    }
}
