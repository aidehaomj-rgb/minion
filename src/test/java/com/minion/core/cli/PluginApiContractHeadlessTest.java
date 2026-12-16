package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginLoader;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.ReadStateStore;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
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
 * 能力补齐 WP17，无界面与 SDK 入口级：插件 API 契约在不兼容的插件身上怎么表现出来——
 * 单次运行（print 模式）里已启用的不兼容插件整包不装载、stderr 上带着错误码说清原因，这一轮照常跑完；
 * SDK 的 {@code reload_plugins} 在 {@code loadIssues} 和 {@code health[].issues} 里报同一句带错误码的原因；
 * {@code --plugin-dir} 指过去的目录不兼容就不装载，摘要里说清是哪一条。
 * 只用 WP17 之前的接口：契约那几项在旧代码上必须是断言失败。
 */
public class PluginApiContractHeadlessTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SKILL = "契约测试用的插件的技能说明Z";

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 插件源目录：一个技能；manifestExtra 是 manifest 里多出来的字段（以逗号开头） */
    private static Path plugin(Path root, String name, String manifestExtra) throws Exception {
        Path plugin = root.resolve(name);
        write(plugin.resolve(".minion-plugin/plugin.json"), "{\"name\":\"" + name + "\",\"version\":\"1.0.0\",\"description\":\""
                + name + "\"" + manifestExtra + "}");
        write(plugin.resolve("skills/" + name + "-skill/SKILL.md"),
                "---\nname: " + name + "-skill\ndescription: " + SKILL + "\n---\n正文\n");
        return plugin;
    }

    /** home 当程序目录：配置 + 指向假模型的 model.json + 已启用的插件 demo（合规的） */
    private static void prepareHome(Path home, String modelUrl) throws Exception {
        Files.write(home.resolve("config.properties"), "model.thinking=false\n".getBytes(StandardCharsets.UTF_8));
        String modelJson = "{\"models\":[{\"displayName\":\"内网配置\",\"url\":\"" + modelUrl
                + "\",\"apiKey\":\"test\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"内网配置\",\"defaultModelName\":\"内网配置\"}";
        Files.write(home.resolve("model.json"), modelJson.getBytes(StandardCharsets.UTF_8));
        Path market = Files.createDirectories(home.resolve("market-src"));
        plugin(market, "demo", "");
        PluginMarketplace source = new PluginMarketplace(home);
        source.add("local", "directory", market.toString());
        assertTrue(new PluginInstaller(home, source).install("demo").startsWith("已安装 demo@1.0.0"));
    }

    /** 已启用的 demo 在缓存里的 manifest 现在要更新的 minion（宿主降级过，或者缓存是从新机器上拷来的） */
    private static void makeInstalledIncompatible(Path home) throws Exception {
        Path manifest = new PluginInstaller(home, new PluginMarketplace(home)).installed().get(0).cacheDir
                .resolve(".minion-plugin/plugin.json");
        JsonObject edited = JsonParser.parseString(new String(Files.readAllBytes(manifest), StandardCharsets.UTF_8)).getAsJsonObject();
        edited.addProperty("minionVersion", "999.0.0");
        write(manifest, edited.toString());
    }

    private static MockResponse sse(JsonObject delta, String finish) {
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    /** 本地假模型：记下每个请求，然后直接收尾 */
    private static MockWebServer finishingModel(final List<String> bodies) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                bodies.add(request.getBody().readUtf8());
                JsonObject delta = new JsonObject();
                delta.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
                return sse(delta, "stop");
            }
        });
        server.start();
        return server;
    }

    private static final class Run {
        final int code;
        final String err;
        Run(int code, String err) { this.code = code; this.err = err; }
    }

    private static Run run(String[] argv, Path home) throws Exception {
        PrintStream old = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, "UTF-8"));
        try {
            int code = new HeadlessRunner(MinionCli.parse(argv), home,
                    new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true)).run();
            return new Run(code, new String(err.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            System.setErr(old);
        }
    }

    /** 手工搭一个无界面会话（与 HeadlessRunner 同样的装配），不走模型 */
    private static AgentLoop loop(Config config, Path work) throws Exception {
        Session session = Session.create(work.toString(), "m");
        ToolRegistry registry = new ToolRegistry();
        ConfirmGate gate = new ConfirmGate(config, new HeadlessConfirmUi(true));
        gate.setWorkspaceRoot(work);
        StreamJsonProtocol protocol = new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true);
        return new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(""), gate,
                new HeadlessUi(protocol, session.id), new ContextManager(8192, 0.8, 50, new FakeLlmClient(), 0),
                new Workspace(work.toString()), session);
    }

    private static boolean hasSkill(AgentLoop loop, String name) {
        for (com.minion.core.skills.Skill s : loop.allSkills()) if (s.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static boolean lists(JsonArray array, String prefix) {
        for (JsonElement e : array) if (e.isJsonPrimitive() && e.getAsString().startsWith(prefix)) return true;
        return false;
    }

    @Test public void printModeReportsTheCodedReasonAndRunsWithoutTheIncompatiblePlugin() throws Exception {
        List<String> bodies = new ArrayList<String>();
        MockWebServer server = finishingModel(bodies);
        String previousDir = System.getProperty("user.dir");
        try {
            Path home = tmp.newFolder("home-p").toPath();
            prepareHome(home, server.url("/chat/completions").toString());
            makeInstalledIncompatible(home);
            System.setProperty("user.dir", tmp.newFolder("work-p").toPath().toString());

            Run run = run(new String[]{"-p", "用插件", "--output-format", "json"}, home);
            assertEquals(run.err, 0, run.code);
            assertTrue(run.err, run.err.contains("[minion] 插件装载: demo@1.0.0 [启用] 异常：[plugin.host-version] 插件 demo 要 minion 999.0.0，这里是 "
                    + com.minion.core.BuildInfo.VERSION + "：换新一点的 minion，或装这个插件的旧版本"));
            assertEquals("照常跑完这一轮", 1, bodies.size());
            assertFalse("不兼容的插件整包不装载：技能没有进系统提示", bodies.get(0).contains(SKILL));
        } finally {
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    @Test public void reloadPluginsReportsTheCodedReasonInLoadIssuesAndHealth() throws Exception {
        Path home = tmp.newFolder("home-v").toPath(), work = tmp.newFolder("work-v").toPath();
        prepareHome(home, "http://127.0.0.1:1/none");
        makeInstalledIncompatible(home);
        Config config = Config.load(home);
        Map<String, SdkRequestHandler> handlers = SdkControlHandlers.build(config, home, work, null,
                ProjectTrustStore.load(home), null, null, new ReadStateStore(), null, null, null, null);
        JsonObject reloaded = handlers.get("reload_plugins").handle(new JsonObject());
        assertEquals(reloaded.toString(), 0, reloaded.get("skills").getAsInt());
        assertTrue(reloaded.toString(), lists(reloaded.getAsJsonArray("loadIssues"),
                "demo@1.0.0 [启用] 异常：[plugin.host-version] 插件 demo 要 minion 999.0.0，这里是 " + com.minion.core.BuildInfo.VERSION));
        JsonArray health = reloaded.getAsJsonArray("health");
        assertEquals(health.toString(), 1, health.size());
        JsonObject demo = health.get(0).getAsJsonObject();
        assertFalse(demo.toString(), demo.get("healthy").getAsBoolean());
        assertTrue(demo.toString(), lists(demo.getAsJsonArray("issues"), "[plugin.host-version] 插件 demo 要 minion 999.0.0"));
    }

    @Test public void pluginDirIncompatiblePluginsAreRefusedWholeAndDescribedWithTheCode() throws Exception {
        Path home = tmp.newFolder("home-d").toPath(), work = tmp.newFolder("work-d").toPath();
        prepareHome(home, "http://127.0.0.1:1/none");
        // 已安装的 demo 先停用：这一次只看 --plugin-dir 的
        assertTrue(new PluginInstaller(home, new PluginMarketplace(home)).setEnabled("demo", false).startsWith("已停用"));
        Path extra = tmp.newFolder("extra-d").toPath();
        plugin(extra, "alpha", ",\"apiVersion\":\"2\"");
        plugin(extra, "beta", ",\"minionVersion\":\"^999\"");
        plugin(extra, "gamma", ",\"lspServers\":{\"java\":\"jdtls\"}");
        Config config = Config.load(home);
        AgentLoop loop = loop(config, work);
        Workspace workspace = new Workspace(work.toString());
        HeadlessPlugins plugins = HeadlessPlugins.attach(config, home, java.util.Collections.singletonList(extra.toString()),
                loop.registry(), workspace, new ConfirmGate(config, new HeadlessConfirmUi(true)), null);

        PluginLoader.Runtime runtime = plugins.apply(loop, workspace, work, null, null);
        for (String skill : new String[]{"alpha-skill", "beta-skill", "gamma-skill"})
            assertFalse("不兼容的 " + skill + " 整包不装载", hasSkill(loop, skill));
        String described = HeadlessPlugins.describe(runtime);
        assertTrue(described, described.contains("alpha（") && described.contains("）不予装载：[plugin.api-version] 插件 alpha 按 minion 插件 API 2 写的"));
        assertTrue(described, described.contains("beta（") && described.contains("）不予装载：[plugin.host-version] 插件 beta 要 minion ^999"));
        assertTrue(described, described.contains("gamma（") && described.contains("）不予装载：[plugin.unsupported] 插件 gamma 声明了 lspServers（java）"));
    }
}
