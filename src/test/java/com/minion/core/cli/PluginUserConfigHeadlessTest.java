package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.plugins.PluginConfigStore;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginLoader;
import com.minion.core.plugins.PluginManifest;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.plugins.PluginUserConfig;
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
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16：无界面入口怎么对待用户配置不齐的插件——{@code minion -p} 在第一次模型请求之前明确失败（退出码 1，stderr 说缺什么、
 * 怎么补），不带着缺了的插件去问模型；补齐之后同一条命令跑通；停用这个插件之后不再拦。
 * {@code --plugin-dir} 的插件同样整包不装载，reload_plugins 的回报里单独说一遍。
 * SDK 双向模式只通知（init 之后一帧 system，subtype plugin_config_missing）、不掐断会话；SDK 的 reload_plugins 做健康检查时，
 * 打开密钥库的模式跟着配置走（{@code secret.store.v2=false} 的应急回退不能被它按 v2 打开）。
 */
public class PluginUserConfigHeadlessTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SKILL = "带用户配置的插件的技能说明Z";
    private static final String SCHEMA = "{\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true}}";

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 带用户配置（必填的敏感项 apiKey）的插件源目录：一个技能 */
    private static Path plugin(Path root, String name) throws Exception {
        Path plugin = root.resolve(name);
        write(plugin.resolve(".minion-plugin/plugin.json"), "{\"name\":\"" + name + "\",\"version\":\"1.0.0\",\"description\":\""
                + name + "\",\"userConfig\":" + SCHEMA + "}");
        write(plugin.resolve("skills/" + name + "-skill/SKILL.md"),
                "---\nname: " + name + "-skill\ndescription: " + SKILL + "\n---\n正文\n");
        return plugin;
    }

    /** home 当程序目录：配置 + 指向假模型的 model.json + 已启用的插件 demo */
    private static void prepareHome(Path home, String modelUrl) throws Exception {
        Files.write(home.resolve("config.properties"), "model.thinking=false\n".getBytes(StandardCharsets.UTF_8));
        String modelJson = "{\"models\":[{\"displayName\":\"内网配置\",\"url\":\"" + modelUrl
                + "\",\"apiKey\":\"test\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"内网配置\",\"defaultModelName\":\"内网配置\"}";
        Files.write(home.resolve("model.json"), modelJson.getBytes(StandardCharsets.UTF_8));
        Path market = Files.createDirectories(home.resolve("market-src"));
        plugin(market, "demo");
        PluginMarketplace source = new PluginMarketplace(home);
        source.add("local", "directory", market.toString());
        assertTrue(new PluginInstaller(home, source).install("demo").startsWith("已安装 demo@1.0.0"));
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

    private static PluginUserConfig schema(Path dir) throws Exception {
        return PluginManifest.load(dir).userConfigSchema();
    }

    @Test public void printModeFailsFastWhileAnEnabledPluginLacksItsRequiredConfig() throws Exception {
        List<String> bodies = new ArrayList<String>();
        MockWebServer server = finishingModel(bodies);
        String previousDir = System.getProperty("user.dir");
        try {
            Path home = tmp.newFolder("home").toPath();
            prepareHome(home, server.url("/chat/completions").toString());
            System.setProperty("user.dir", tmp.newFolder("work").toPath().toString());
            String[] argv = {"-p", "用插件", "--output-format", "json"};

            // 缺必填的 apiKey：没有发起任何模型请求就退出，说清楚缺什么、怎么补
            Run blocked = run(argv, home);
            assertEquals(1, blocked.code);
            assertTrue("没有发起模型请求", bodies.isEmpty());
            assertTrue(blocked.err, blocked.err.contains("[minion] 已启用的插件没有装载，本次运行没有发起模型请求: "));
            assertTrue(blocked.err, blocked.err.contains("插件 demo 缺少必填配置: apiKey"));
            assertTrue(blocked.err, blocked.err.contains("/plugin disable demo"));

            // 用无界面的子命令把密钥补上（等同设置页 / minion plugin config set … < 文件）→ 同一条命令跑通，插件的技能进了系统提示
            PluginConfigStore.create(home, true).set("demo", schema(home.resolve("market-src").resolve("demo")), "apiKey", "from-stdin");
            assertEquals(0, run(argv, home).code);
            assertEquals(1, bodies.size());
            assertTrue("补齐之后插件的技能进了系统提示", bodies.get(0).contains(SKILL));

            // 不打算配置、把这个插件停掉：不再拦，按没有这个插件运行
            assertTrue(new PluginInstaller(home, new PluginMarketplace(home)).setEnabled("demo", false).startsWith("已停用"));
            bodies.clear();
            assertEquals(0, run(argv, home).code);
            assertEquals(1, bodies.size());
            assertFalse(bodies.get(0).contains(SKILL));
        } finally {
            System.setProperty("user.dir", previousDir);
            server.shutdown();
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

    @Test public void pluginDirPluginsAreWithheldWholeAndReloadPluginsSaysWhy() throws Exception {
        Path home = tmp.newFolder("home-p").toPath(), work = tmp.newFolder("work-p").toPath();
        prepareHome(home, "http://127.0.0.1:1/none");
        // 已安装的 demo 先停用：这一次只看 --plugin-dir 的
        assertTrue(new PluginInstaller(home, new PluginMarketplace(home)).setEnabled("demo", false).startsWith("已停用"));
        Path extra = tmp.newFolder("extra-p").toPath();
        Path plugin = plugin(extra, "alpha");
        Config config = Config.load(home);
        AgentLoop loop = loop(config, work);
        Workspace workspace = new Workspace(work.toString());
        HeadlessPlugins plugins = HeadlessPlugins.attach(config, home, java.util.Collections.singletonList(extra.toString()),
                loop.registry(), workspace, new ConfirmGate(config, new HeadlessConfirmUi(true)), null);

        PluginLoader.Runtime withheld = plugins.apply(loop, workspace, work, null, null);
        assertFalse("--plugin-dir 的插件缺必填配置：技能不装", hasSkill(loop, "alpha-skill"));
        assertEquals(1, withheld.unconfiguredPlugins.size());
        assertTrue(withheld.unconfiguredPlugins.get(0), withheld.unconfiguredPlugins.get(0).contains("插件 alpha 缺少必填配置: apiKey"));
        String described = HeadlessPlugins.describe(withheld);
        assertTrue(described, described.contains("这些已启用的插件因为用户配置不齐没有装载: 插件 alpha 缺少必填配置: apiKey"));

        // 补齐后重载（SDK 的 reload_plugins 走同一条）：装上了
        PluginConfigStore.create(home, true).set("alpha", schema(plugin), "apiKey", "from-stdin");
        PluginLoader.Runtime loaded = plugins.apply(loop, workspace, work, null, null);
        assertTrue(hasSkill(loop, "alpha-skill"));
        assertTrue(loaded.unconfiguredPlugins.isEmpty());
        assertFalse(HeadlessPlugins.describe(loaded).contains("用户配置不齐"));
    }

    /** SDK 双向模式是长驻会话：缺配置的插件不装载，但不掐断——init 之后发一帧 system（subtype plugin_config_missing）
     *  说明缺什么，用户这一轮照常跑；补填之后 reload_plugins 就恢复 */
    @Test public void sdkDuplexNotifiesAndCarriesOnWhileAnEnabledPluginLacksItsConfig() throws Exception {
        List<String> bodies = new ArrayList<String>();
        MockWebServer server = finishingModel(bodies);
        InputStream originalIn = System.in;
        String previousDir = System.getProperty("user.dir");
        Path home = tmp.newFolder("home-sdk").toPath(), work = tmp.newFolder("work-sdk").toPath();
        prepareHome(home, server.url("/chat/completions").toString());
        SdkDuplexTest.ScriptedStdin in = new SdkDuplexTest.ScriptedStdin();
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        java.util.concurrent.atomic.AtomicReference<Throwable> driverFailure =
                new java.util.concurrent.atomic.AtomicReference<Throwable>();
        try {
            System.setIn(in);
            System.setProperty("user.dir", work.toString());
            Thread driver = new Thread(() -> {
                try {
                    in.send("{\"type\":\"initialize\",\"protocolVersion\":1}");
                    in.send("{\"type\":\"user\",\"content\":\"用插件\"}");
                    // 等这一轮的结果帧出来再断开（有上限的等待，不睡固定时间）
                    long deadline = System.currentTimeMillis() + 20000;
                    while (System.currentTimeMillis() < deadline && occurrences(captured.toString("UTF-8"), "\"type\":\"result\"") < 1)
                        Thread.sleep(20);
                } catch (Throwable failure) {
                    driverFailure.set(failure);
                } finally {
                    in.finish();                                       // 宿主断开
                }
            }, "wp16-sdk-driver");
            driver.start();
            int exit = new HeadlessRunner(MinionCli.parse(new String[]{
                    "--input-format", "stream-json", "--output-format", "stream-json"}),
                    home, new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true)).run();
            driver.join(30000);
            String output = captured.toString("UTF-8");
            if (driverFailure.get() != null) throw new AssertionError(output, driverFailure.get());
            assertEquals(output, 0, exit);
            assertTrue(output, output.contains("\"subtype\":\"plugin_config_missing\""));
            assertTrue(output, output.contains("插件 demo 缺少必填配置: apiKey"));
            assertEquals("只通知、不停：用户这一轮照常发了模型请求", 1, bodies.size());
            assertFalse("缺配置的插件的技能没有装", bodies.get(0).contains(SKILL));
        } finally {
            System.setIn(originalIn);
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    /** SDK 的 reload_plugins 自己 new 安装器做健康检查：密钥库的模式要跟着配置走。secret.store.v2=false 是应急回退，
     *  这里若按 v2 打开，会把旧条目迁成 GCM、建出 master.key——之后同一进程里按 legacy 读这些条目的地方就解不开了 */
    @Test public void reloadPluginsOpensTheSecretStoreTheWayTheConfigSays() throws Exception {
        Path home = tmp.newFolder("home-v").toPath(), work = tmp.newFolder("work-v").toPath();
        prepareHome(home, "http://127.0.0.1:1/none");
        Files.write(home.resolve("config.properties"), "model.thinking=false\nsecret.store.v2=false\n"
                .getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(home);
        assertFalse(config.secretStoreV2());
        PluginUserConfig schema = schema(home.resolve("market-src").resolve("demo"));
        PluginConfigStore.create(home, false).set("demo", schema, "apiKey", "legacy-value");
        Path secrets = home.resolve(".minion/secrets.json");
        byte[] before = Files.readAllBytes(secrets);
        assertFalse("应急模式写出来的是旧条目，不是 GCM", new String(before, StandardCharsets.UTF_8).contains("gcm:"));

        Map<String, SdkRequestHandler> handlers = SdkControlHandlers.build(config, home, work, null,
                ProjectTrustStore.load(home), null, null, new ReadStateStore(), null, null, null, null);
        JsonObject reloaded = handlers.get("reload_plugins").handle(new JsonObject());
        JsonArray health = reloaded.getAsJsonArray("health");
        assertEquals(health.toString(), 1, health.size());
        assertTrue(health.get(0).toString(), health.get(0).getAsJsonObject().get("healthy").getAsBoolean());
        assertArrayEquals("按配置说的模式打开：应急回退的旧条目没有被迁成 GCM", before, Files.readAllBytes(secrets));
        assertFalse("也没有建出 master.key", Files.exists(home.resolve(".minion/master.key")));
        assertEquals("legacy-value", PluginConfigStore.create(home, false).resolve("demo", schema).text("apiKey"));
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) count++;
        return count;
    }
}
