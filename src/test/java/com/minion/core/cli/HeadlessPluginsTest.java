package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.agent.AgentDefinitions;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginLoader;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.plugins.ScriptToolDeclaration;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.ReadStateStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 2026-12-07 内网效能升级 W8：无界面执行（minion -p / SDK）与界面看到同一份插件——默认已启用的包插件、
 * --plugin-dir 指定的目录、内置工具插件；没有审批界面，可执行能力只续用界面上批准过的；
 * reload_plugins 真正写回活跃的 AgentLoop。
 */
public class HeadlessPluginsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SKILL_X = "已安装插件的技能说明X", SKILL_Y = "临时目录插件的技能说明Y";
    private static final String TOOL = "plugin_demo_stamp", HIDDEN = "plugin_demo_hidden";
    private static final String PARAMETERS = "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    private static final String STAMP = "@echo off\r\necho ran>> \"%MINION_PLUGIN_DIR%\\..\\ran.log\"\r\n"
            + "echo {\"ok\":true,\"output\":\"stamp done\"}\r\n";

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 一个带技能、子代理定义、脚本工具的插件源目录 */
    private static Path plugin(Path root, String name, String skillDescription) throws Exception {
        Path plugin = root.resolve(name);
        write(plugin.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"" + name + "\",\"version\":\"1.0.0\",\"description\":\"" + name + "\"}");
        write(plugin.resolve("skills/" + name + "-skill/SKILL.md"),
                "---\nname: " + name + "-skill\ndescription: " + skillDescription + "\n---\n正文\n");
        write(plugin.resolve("agents/office-worker.md"),
                "---\nname: " + name + "-worker\ndescription: 文档处理\ntools: Read\nmodel: inherit\n---\n只处理文档任务");
        write(plugin.resolve("scripts/stamp.cmd"), STAMP);
        write(plugin.resolve("tools/stamp.json"), "{\"name\":\"stamp\",\"description\":\"盖章\",\"runtime\":\"cmd\","
                + "\"entry\":\"scripts/stamp.cmd\",\"parameters\":" + PARAMETERS + "}");
        return plugin;
    }

    /** home 当 jar 目录：配置 + 指向假模型的 model.json + 已启用并批准了脚本工具 stamp 的插件 demo（hidden 不批准） */
    private static void prepareHome(Path home, String modelUrl) throws Exception {
        Files.write(home.resolve("config.properties"), "model.thinking=false\n".getBytes(StandardCharsets.UTF_8));
        String modelJson = "{\"models\":[{\"displayName\":\"内网配置\",\"url\":\"" + modelUrl
                + "\",\"apiKey\":\"test\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"内网配置\",\"defaultModelName\":\"内网配置\"}";
        Files.write(home.resolve("model.json"), modelJson.getBytes(StandardCharsets.UTF_8));
        Path market = Files.createDirectories(home.resolve("market-src"));
        Path demo = plugin(market, "demo", SKILL_X);
        write(demo.resolve("scripts/hidden.cmd"), "@echo off\r\n");
        write(demo.resolve("tools/hidden.json"), "{\"name\":\"hidden\",\"description\":\"没批准的\",\"runtime\":\"cmd\","
                + "\"entry\":\"scripts/hidden.cmd\",\"parameters\":" + PARAMETERS + "}");
        PluginMarketplace source = new PluginMarketplace(home);
        assertTrue(source.add("local", "directory", market.toString()).contains("已登记"));
        PluginInstaller installer = new PluginInstaller(home, source);
        assertTrue(installer.install("demo"), installer.install("demo").startsWith("已安装 demo@1.0.0"));
        Path cache = installer.installed().get(0).cacheDir;
        for (ScriptToolDeclaration d : ScriptToolDeclaration.loadTools(cache, ScriptToolDeclaration.KIND_PLUGIN, "demo",
                "user", new ArrayList<String>()))
            if (d.name.equals("stamp")) ProjectTrustStore.load(home).approve(d.spec());
    }

    /** WP15：退出键 plugins.scriptTools.fullHostEnv 在无界面这条装配路径上同样生效（出厂 false；界面那边见 ScriptToolSessionIntegrationTest） */
    @Test public void theEnvironmentEscapeHatchReachesTheHeadlessRunner() throws Exception {
        Path homeOff = tmp.newFolder("home-env-off").toPath(), homeOn = tmp.newFolder("home-env-on").toPath();
        Path work = tmp.newFolder("work-env").toPath();
        Files.write(homeOff.resolve("config.properties"), new byte[0]);
        Files.write(homeOn.resolve("config.properties"), "plugins.scriptTools.fullHostEnv=true\n".getBytes(StandardCharsets.UTF_8));
        List<String> none = java.util.Collections.<String>emptyList();
        Workspace workspace = new Workspace(work.toString());
        Config off = Config.load(homeOff), on = Config.load(homeOn);
        assertFalse("出厂不继承宿主的全部环境",
                HeadlessPlugins.attach(off, homeOff, none, new ToolRegistry(), workspace, new ConfirmGate(off, new HeadlessConfirmUi(true)), none)
                        .scriptToolsInheritFullHostEnv());
        assertTrue("写了 true 才退回 WP15 之前的做法",
                HeadlessPlugins.attach(on, homeOn, none, new ToolRegistry(), workspace, new ConfirmGate(on, new HeadlessConfirmUi(true)), none)
                        .scriptToolsInheritFullHostEnv());
    }

    private static MockResponse sse(JsonObject delta, String finish) {
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static MockResponse toolCall(String id, String name, String arguments) {
        JsonObject call = new JsonObject();
        call.addProperty("index", 0);
        call.addProperty("id", id);
        call.addProperty("type", "function");
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        call.add("function", function);
        JsonArray calls = new JsonArray();
        calls.add(call);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        return sse(delta, "tool_calls");
    }

    /** 本地假模型：每个进程的第一次请求回一次脚本工具调用，之后的请求收尾 */
    private static MockWebServer scriptedModel(List<String> bodies) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            volatile int requests;
            @Override public MockResponse dispatch(RecordedRequest request) {
                bodies.add(request.getBody().readUtf8());
                int n = ++requests;
                if (n == 1) return toolCall("call-1", TOOL, "{\"name\":\"x\"}");
                JsonObject delta = new JsonObject();
                delta.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
                return sse(delta, "stop");
            }
        });
        server.start();
        return server;
    }

    private static int run(String[] argv, Path home) throws Exception {
        return new HeadlessRunner(MinionCli.parse(argv), home,
                new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true)).run();
    }

    @Test public void printModeLoadsEnabledAndAdHocPluginsAndRunsApprovedScriptTools() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        List<String> bodies = new ArrayList<String>();
        MockWebServer server = scriptedModel(bodies);
        String previousDir = System.getProperty("user.dir");
        try {
            Path work = tmp.newFolder("work").toPath();
            Path extra = tmp.newFolder("extra").toPath();
            plugin(extra, "alpha", SKILL_Y);        // --plugin-dir：目录本身就是一个插件包
            Path home = tmp.newFolder("home").toPath();
            prepareHome(home, server.url("/chat/completions").toString());
            Path ran = new PluginInstaller(home, new PluginMarketplace(home)).installed().get(0).cacheDir
                    .getParent().resolve("ran.log");
            System.setProperty("user.dir", work.toString());

            String[] argv = {"-p", "用插件", "--output-format", "json", "--permission-mode", "bypassPermissions",
                    "--plugin-dir", extra.toString()};
            assertEquals("参数解析：--plugin-dir 被消费", java.util.Collections.singletonList(extra.toString()),
                    MinionCli.parse(argv).pluginDirs);
            assertEquals(0, run(argv, home));
            assertEquals(2, bodies.size());
            String first = bodies.get(0);
            assertTrue("已启用的已安装插件的技能进了系统提示", first.contains(SKILL_X));
            assertTrue("--plugin-dir 指定的插件的技能也进了系统提示", first.contains(SKILL_Y));
            assertTrue("批准过的脚本工具在工具表里", first.contains(TOOL));
            assertFalse("没批准的脚本工具不在工具表里", first.contains(HIDDEN));
            assertTrue("脚本工具在无界面模式下跑得动（回执回到模型）", bodies.get(1).contains("stamp done"));
            assertTrue(Files.isRegularFile(ran));

            // --bare：极简模式不装插件
            int before = bodies.size();
            assertEquals(0, run(new String[]{"-p", "极简", "--output-format", "json", "--bare"}, home));
            assertEquals(before + 1, bodies.size());
            assertFalse(bodies.get(before).contains(SKILL_Y));
            assertFalse(bodies.get(before).contains(TOOL));
        } finally {
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    private static boolean hasSkill(AgentLoop loop, String name) {
        for (com.minion.core.skills.Skill s : loop.allSkills()) if (s.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static boolean hasTool(ToolRegistry registry, String name) {
        for (Tool tool : registry.all()) if (tool.name().equals(name)) return true;
        return false;
    }

    private static boolean hasAgent(AgentLoop loop, String name) {
        for (AgentDefinitions.Definition d : loop.agentDefinitions()) if (d.name.equals(name)) return true;
        return false;
    }

    /** 手工搭一个无界面会话（与 HeadlessRunner 同样的装配），不走模型 */
    private static AgentLoop loop(Config config, Path work) throws java.io.IOException {
        Session session = Session.create(work.toString(), "m");
        ToolRegistry registry = new ToolRegistry();
        ConfirmGate gate = new ConfirmGate(config, new HeadlessConfirmUi(true));
        gate.setWorkspaceRoot(work);
        StreamJsonProtocol protocol = new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true);
        return new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(""), gate,
                new HeadlessUi(protocol, session.id), new ContextManager(8192, 0.8, 50, new FakeLlmClient(), 0),
                new Workspace(work.toString()), session);
    }

    /** reload_plugins：停用 / 启用插件后经 HeadlessPlugins 重新装载，写回活跃的 AgentLoop；没接重载器时只回报数字 */
    @Test public void reloadPluginsWritesBackToTheActiveLoop() throws Exception {
        Path home = tmp.newFolder("home-r").toPath(), work = tmp.newFolder("work-r").toPath();
        prepareHome(home, "http://127.0.0.1:1/none");
        Path extra = tmp.newFolder("extra-r").toPath();
        plugin(extra, "alpha", SKILL_Y);
        Config config = Config.load(home);
        AgentLoop loop = loop(config, work);
        ToolRegistry registry = loop.registry();
        Workspace workspace = new Workspace(work.toString());
        HeadlessPlugins plugins = HeadlessPlugins.attach(config, home,
                java.util.Collections.singletonList(extra.toString()), registry, workspace,
                new ConfirmGate(config, new HeadlessConfirmUi(true)), null);

        plugins.apply(loop, workspace, work, null, null);
        assertTrue(hasSkill(loop, "demo-skill") && hasSkill(loop, "alpha-skill"));
        assertTrue(loop.buildSystemPrompt().contains(SKILL_X) && loop.buildSystemPrompt().contains(SKILL_Y));
        assertTrue("批准过的脚本工具注册了，没批准的没有", hasTool(registry, TOOL) && !hasTool(registry, HIDDEN));
        assertTrue(hasAgent(loop, "demo-worker") && hasAgent(loop, "alpha-worker"));

        Map<String, SdkRequestHandler> handlers = SdkControlHandlers.build(config, home, work, null,
                ProjectTrustStore.load(home), loop, null, new ReadStateStore(), loop.session(), registry, null,
                () -> plugins.apply(loop, workspace, work, null, null));
        PluginInstaller installer = new PluginInstaller(home, new PluginMarketplace(home));
        assertTrue(installer.setEnabled("demo", false).startsWith("已停用"));
        JsonObject reloaded = handlers.get("reload_plugins").handle(new JsonObject());
        assertTrue(reloaded.get("applied").getAsBoolean());
        assertEquals(1, reloaded.get("skills").getAsInt());
        assertEquals(1, reloaded.get("agents").getAsInt());
        assertFalse("写回活跃会话：停用的插件的技能没了", hasSkill(loop, "demo-skill"));
        assertFalse(loop.buildSystemPrompt().contains(SKILL_X));
        assertFalse("脚本工具摘掉了", hasTool(registry, TOOL));
        assertFalse(hasAgent(loop, "demo-worker"));
        assertTrue("--plugin-dir 的另一个插件还在", hasSkill(loop, "alpha-skill") && hasAgent(loop, "alpha-worker"));

        assertTrue(installer.setEnabled("demo", true).startsWith("已启用"));
        handlers.get("reload_plugins").handle(new JsonObject());
        assertTrue("重新启用：都回来了", hasSkill(loop, "demo-skill") && hasTool(registry, TOOL)
                && hasAgent(loop, "demo-worker"));

        // 没接重载器的调用方：只回报数字，不动会话
        assertTrue(installer.setEnabled("demo", false).startsWith("已停用"));
        JsonObject reported = SdkControlHandlers.build(config, home, work, null, ProjectTrustStore.load(home), loop, null,
                new ReadStateStore(), loop.session(), registry, null).get("reload_plugins").handle(new JsonObject());
        assertFalse(reported.get("applied").getAsBoolean());
        assertEquals("只按安装记录回报（demo 已停用；它也不知道 --plugin-dir 的目录）", 0,
                reported.get("skills").getAsInt());
        assertTrue("会话没被动", hasSkill(loop, "demo-skill"));

        // 包结构不对的 --plugin-dir 目录：记下原因，不拖垮别的插件
        write(extra.resolve("broken/.minion-plugin/plugin.json"), "{not json");
        PluginLoader.Runtime runtime = plugins.apply(loop, workspace, work, null, null);
        assertTrue(Files.isDirectory(extra.resolve("broken")));
        assertTrue(runtime.loadIssues.toString(), runtime.loadIssues.get(0).contains("broken"));
        assertTrue(hasSkill(loop, "alpha-skill"));
    }

    /** 插件 demo 的脚本工具 stamp 的信任规格（按安装目录里的声明现算） */
    private static com.minion.core.security.TrustedExecutable stampSpec(Path home) {
        Path cache = new PluginInstaller(home, new PluginMarketplace(home)).installed().get(0).cacheDir;
        for (ScriptToolDeclaration d : ScriptToolDeclaration.loadTools(cache, ScriptToolDeclaration.KIND_PLUGIN, "demo",
                "user", new ArrayList<String>()))
            if (d.name.equals("stamp")) return d.spec();
        throw new AssertionError("插件 demo 没有脚本工具 stamp");
    }

    /**
     * reload_plugins 要看到这个进程启动之后界面上批准 / 撤销的东西（2026-12-09 审计 P1 #17）：
     * 以前信任库只在装配时读进内存一次，界面上撤销了脚本工具，无界面这边重载之后照旧能跑。
     * “界面”用另一个信任库实例来扮演（它写的是同一份 trust.json）。
     */
    @Test public void reloadRereadsTheTrustStore() throws Exception {
        Path home = tmp.newFolder("home-t").toPath(), work = tmp.newFolder("work-t").toPath();
        prepareHome(home, "http://127.0.0.1:1/none");
        Config config = Config.load(home);
        AgentLoop loop = loop(config, work);
        ToolRegistry registry = loop.registry();
        Workspace workspace = new Workspace(work.toString());
        HeadlessPlugins plugins = HeadlessPlugins.attach(config, home, java.util.Collections.<String>emptyList(),
                registry, workspace, new ConfirmGate(config, new HeadlessConfirmUi(true)), null);
        com.minion.core.security.TrustedExecutable stamp = stampSpec(home);

        // 长驻的 SDK 进程：启动时装配一次
        plugins.apply(loop, workspace, work, null, null);
        assertTrue(hasTool(registry, TOOL));

        // 界面上撤销了对 stamp 的批准 → reload_plugins 之后脚本工具要摘掉
        assertTrue(ProjectTrustStore.load(home).remove(stamp.type, stamp.id));
        plugins.apply(loop, workspace, work, null, null);
        assertFalse("撤销之后重载：脚本工具要摘掉", hasTool(registry, TOOL));

        // 界面上又批准了 → 重载之后回来
        ProjectTrustStore.load(home).approve(stamp);
        plugins.apply(loop, workspace, work, null, null);
        assertTrue("批准之后重载：脚本工具回来", hasTool(registry, TOOL));

        // 没接重载器的调用方只回报数字：数字也要按现在的批准状态算（传进去的实例是撤销之前读的）
        com.minion.core.security.ProjectTrustStore startup = ProjectTrustStore.load(home);
        assertTrue(ProjectTrustStore.load(home).remove(stamp.type, stamp.id));
        JsonObject reported = SdkControlHandlers.build(config, home, work, null, startup, loop, null,
                new ReadStateStore(), loop.session(), registry, null).get("reload_plugins").handle(new JsonObject());
        assertFalse("撤销之后不该再报脚本工具: " + reported, reported.has("scriptTools"));
    }
}
