package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ModelCapabilityProfile;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.Usage;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * C3 真实 HTTP 请求体验证：接住 DeepSeekClient 发往 loopback MockWebServer 的 /chat/completions JSON，
 * 直接核对 body.tools 数组（不只看内部列表）。
 */
public class ToolSchemaVisibilityHttpTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String MODEL = "deepseek-v4-flash-0731";

    private static final class Fixture {
        MockWebServer server;
        DeepSeekClient client;
        AgentLoop loop;
        Config cfg;
        ToolRegistry registry;
        final List<JsonObject> streamBodies = new ArrayList<JsonObject>();
    }

    private final List<Fixture> fixtures = new ArrayList<Fixture>();

    @After public void tearDown() {
        for (Fixture f : fixtures) {
            try { f.loop.shutdown(); } catch (Exception ignored) { }
            try { f.client.close(); } catch (Exception ignored) { }
            try { f.server.shutdown(); } catch (Exception ignored) { }
        }
        fixtures.clear();
    }

    private static final class StubTool implements Tool {
        final String name, propName;
        final String resultText;
        StubTool(String name, String propName, String resultText) { this.name = name; this.propName = propName; this.resultText = resultText; }
        public String name() { return name; }
        public String description() { return name + " 测试工具说明"; }
        public JsonObject schema() {
            JsonObject s = SchemaGenerator.objectSchema(name + " schema", new String[]{propName}, new String[]{propName});
            s.getAsJsonObject("properties").getAsJsonObject(propName).addProperty("description", "参数 " + propName);
            return s;
        }
        public ToolResult execute(JsonObject args) { return ToolResult.success(resultText); }
    }

    private Fixture fixture(String... configKv) throws Exception {
        Path root = tmp.newFolder("ws").toPath();
        Path cfgDir = tmp.newFolder("cfg").toPath();
        Config cfg = Config.load(cfgDir);
        for (int i = 0; i + 1 < configKv.length; i += 2) cfg.set(configKv[i], configKv[i + 1]);

        Fixture f = new Fixture();
        MockWebServer server = new MockWebServer();
        server.start();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath() == null ? "" : request.getPath();
                String body = request.getBody().clone().readUtf8();
                if (path.endsWith("/chat/completions")) {
                    JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
                    if (obj.has("stream") && obj.get("stream").getAsBoolean()) f.streamBodies.add(obj);
                }
                return sseText("ok");
            }
        });

        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "test-key", MODEL, true, "high", "deepseek");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new StubTool("Read", "path", "read-ok"));
        registry.register(new StubTool("Excel", "sheetName", "excel-ok"));
        registry.register(new StubTool("BrowserBatch", "flowName", "bb-ok"));
        registry.register(new StubTool("CustomLocal", "queryText", "custom-ok"));

        Workspace ws = new Workspace(root.toString());
        ContextManager context = new ContextManager(900000, .9, 50, client, 0);
        ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(client, registry, new SystemPromptBuilder(null), gate, new AgentUi() {
            @Override public void onWarning(String s) { }
            @Override public void onError(String s) { }
        }, context, ws, Session.create(ws.workDir(), MODEL));
        loop.retryPolicy = new RetryPolicy(0, 0, 0, 200);
        loop.setSchemaRouterEnabled(false);

        f.server = server; f.client = client; f.loop = loop; f.cfg = cfg; f.registry = registry;
        fixtures.add(f);
        return f;
    }

    private static MockResponse sseText(String text) {
        JsonObject delta = new JsonObject(); delta.addProperty("content", text);
        JsonObject choice = new JsonObject(); choice.add("delta", delta); choice.addProperty("finish_reason", "stop");
        JsonArray choices = new JsonArray(); choices.add(choice);
        JsonObject root = new JsonObject(); root.add("choices", choices);
        return new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: " + root.toString() + "\n\ndata: [DONE]\n\n");
    }

    private static void sendOne(Fixture f) throws Exception {
        final List<String> errors = new ArrayList<String>();
        f.loop.streamChat(Arrays.asList(Message.user("测试请求")), new StreamHandler() {
            @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
            @Override public void onError(com.minion.core.llm.LlmException e) { errors.add(e.getMessage()); }
        }, true, false);
        assertTrue("HTTP 流式请求不应出错: " + errors, errors.isEmpty());
    }

    private static Set<String> toolNames(JsonObject body) {
        Set<String> names = new HashSet<String>();
        for (com.google.gson.JsonElement el : body.getAsJsonArray("tools")) {
            names.add(el.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
        }
        return names;
    }

    private static JsonObject toolByName(JsonObject body, String name) {
        for (com.google.gson.JsonElement el : body.getAsJsonArray("tools")) {
            JsonObject o = el.getAsJsonObject();
            if (name.equals(o.getAsJsonObject("function").get("name").getAsString())) return o;
        }
        return null;
    }

    private static String asJsonArrayText(List<JsonObject> list) {
        JsonArray arr = new JsonArray();
        for (JsonObject o : list) arr.add(o);
        return arr.toString();
    }

    @Test public void compatDefaultSendsFullToolsByteIdenticalAcrossRequests() throws Exception {
        Fixture f = fixture(); // 默认 tools.progressive.enabled=false
        assertFalse(ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        sendOne(f);
        sendOne(f);
        assertEquals(2, f.streamBodies.size());
        String expectedFull = asJsonArrayText(f.registry.schemas());
        String t0 = f.streamBodies.get(0).getAsJsonArray("tools").toString();
        String t1 = f.streamBodies.get(1).getAsJsonArray("tools").toString();
        assertEquals(expectedFull, t0);
        assertEquals(expectedFull, t1);
        assertTrue(toolNames(f.streamBodies.get(0)).contains("Excel"));
        assertTrue(toolNames(f.streamBodies.get(0)).contains("BrowserBatch"));
        assertEquals("compat", ToolSchemaVisibilitySupport.lastMode(f.loop));
        assertEquals(1, ToolSchemaVisibilitySupport.toolsStableCount(f.loop));
    }

    @Test public void progressiveDiscoversAndInjectsFullSchemaNextRequestWithCacheStats() throws Exception {
        Fixture f = fixture("tools.progressive.enabled", "true", "tools.progressive.modelTiers", "ALL",
                "tools.progressive.supportsToolReference", "true");
        // 兼容优先验证：即使 schemaRouterEnabled=true，progressive 开启也走 support 类协调
        f.loop.setSchemaRouterEnabled(true);
        int fullCount = f.registry.schemas().size();
        int countBefore = f.registry.schemas().size();

        sendOne(f);
        sendOne(f);
        assertEquals(2, f.streamBodies.size());
        Set<String> firstNames = toolNames(f.streamBodies.get(0));
        assertTrue(firstNames.contains("Read"));
        assertTrue(firstNames.contains("DiscoverTools"));
        assertTrue(firstNames.contains("CustomLocal")); // 非重型常规工具常驻
        assertFalse("未选择的重型工具 Excel 不应在首次 tools 中", firstNames.contains("Excel"));
        assertFalse("未选择的重型工具 BrowserBatch 不应在首次 tools 中", firstNames.contains("BrowserBatch"));
        assertEquals("连续两次未变化时 tools 完全相同", f.streamBodies.get(0).getAsJsonArray("tools").toString(),
                f.streamBodies.get(1).getAsJsonArray("tools").toString());
        assertEquals(2, ToolSchemaVisibilitySupport.requestCount(f.loop));
        assertEquals(0, ToolSchemaVisibilitySupport.toolsChangedCount(f.loop));
        assertEquals(1, ToolSchemaVisibilitySupport.toolsStableCount(f.loop));
        String stableHash = ToolSchemaVisibilitySupport.lastToolsHash(f.loop);
        assertTrue(stableHash.matches("[0-9a-f]{64}"));

        // 模型/测试显式触发 DiscoverTools 选择 Excel
        JsonObject dArgs = new JsonObject(); dArgs.addProperty("names", "Excel");
        ToolResult dr = f.loop.executeSdkTool("DiscoverTools", dArgs);
        assertTrue(dr.output, dr.ok);
        assertTrue(dr.output, dr.output.contains("tool_reference")); // supportsToolReference=true 档

        sendOne(f);
        assertEquals(3, f.streamBodies.size());
        JsonObject thirdToolsOwner = f.streamBodies.get(2);
        Set<String> thirdNames = toolNames(thirdToolsOwner);
        assertTrue("DiscoverTools 选择后下一请求 tools 必须真实多出 Excel", thirdNames.contains("Excel"));
        assertFalse("未选中的其它重型工具 BrowserBatch 仍不在 tools 中", thirdNames.contains("BrowserBatch"));

        JsonObject excelSent = toolByName(thirdToolsOwner, "Excel");
        JsonObject excelInRegistry = null;
        for (JsonObject s : f.registry.schemas())
            if ("Excel".equals(s.getAsJsonObject("function").get("name").getAsString())) excelInRegistry = s;
        assertNotNull(excelInRegistry);
        assertEquals("下发的 Excel 必须是完整 schema", excelInRegistry, excelSent);

        // ToolRegistry 未删工具；未下发 schema 的已注册工具仍能按名被 ToolExecutor 执行
        assertEquals(countBefore, f.registry.schemas().size());
        assertEquals(fullCount, f.registry.schemas().size());
        assertNotNull(f.registry.get("BrowserBatch"));
        ToolResult direct = f.loop.executeSdkTool("BrowserBatch", new JsonObject());
        assertTrue("未注入 schema 的已注册工具仍应按名可执行", direct.ok);

        // 缓存统计：新增工具引起 toolsHash 变化，未变轮次计数保持
        assertEquals(1, ToolSchemaVisibilitySupport.toolsChangedCount(f.loop));
        assertEquals(1, ToolSchemaVisibilitySupport.toolsStableCount(f.loop));
        assertTrue(ToolSchemaVisibilitySupport.growthChangeCount(f.loop) >= 1);
        assertNotEquals(stableHash, ToolSchemaVisibilitySupport.lastToolsHash(f.loop));
        assertTrue(ToolSchemaVisibilitySupport.lastSavedChars(f.loop) > 0);

        // 支持引用档不带参数摘要段；下面单独测不支持引用档
    }

    @Test public void progressiveTextAnnouncementFallbackIncludesParamSummary() throws Exception {
        Fixture f = fixture("tools.progressive.enabled", "true", "tools.progressive.modelTiers", "ALL",
                "tools.progressive.supportsToolReference", "false");
        assertTrue(ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        assertFalse(ToolSchemaVisibilitySupport.supportsToolReference(f.loop));

        JsonObject dArgs = new JsonObject(); dArgs.addProperty("names", "Excel");
        ToolResult dr = f.loop.executeSdkTool("DiscoverTools", dArgs);
        assertTrue(dr.output, dr.ok);
        assertTrue(dr.output, dr.output.contains("已注入可用工具：Excel"));
        assertTrue(dr.output, dr.output.contains("参数摘要"));
        assertTrue("参数摘要里应含真实参数名 sheetName: " + dr.output, dr.output.contains("sheetName"));

        sendOne(f);
        assertTrue(toolNames(f.streamBodies.get(0)).contains("Excel"));

        // 回退开关关闭：下一次请求立即恢复全量 tools 数组且与基线逐字节一致
        f.cfg.set("tools.progressive.enabled", "false");
        assertFalse(ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        sendOne(f);
        assertEquals(2, f.streamBodies.size());
        assertEquals(asJsonArrayText(f.registry.schemas()), f.streamBodies.get(1).getAsJsonArray("tools").toString());
        assertTrue(toolNames(f.streamBodies.get(1)).contains("BrowserBatch"));
    }

    @Test public void modelTierGatingByCapabilityToolsAndModelName() throws Exception {
        Fixture f = fixture("tools.progressive.enabled", "true", "tools.progressive.modelTiers", "TOOLS");
        assertFalse("默认无探测证据时 TOOLS 档不激活渐进", ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        assertEquals("不激活时完全回基线全量", asJsonArrayText(f.registry.schemas()),
                asJsonArrayText(ToolSchemaVisibilitySupport.selectToolsForRequest(f.loop)));

        long now = System.currentTimeMillis();
        Map<ModelCapabilityProfile.Capability, ModelCapabilityProfile.State> states =
                new EnumMap<ModelCapabilityProfile.Capability, ModelCapabilityProfile.State>(ModelCapabilityProfile.Capability.class);
        states.put(ModelCapabilityProfile.Capability.TOOLS, ModelCapabilityProfile.State.SUPPORTED);
        ModelCapabilityProfile supported = new ModelCapabilityProfile("fp-test", "probe", now, now + 60000, 0, states);
        f.loop.setToolProfileSupplier(() -> supported);
        assertTrue("能力探测 TOOLS=SUPPORTED 后激活渐进", ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        List<JsonObject> selected = ToolSchemaVisibilitySupport.selectToolsForRequest(f.loop);
        assertFalse("激活后重型 Excel 暂不下发", selected.toString().contains("\"Excel\""));

        f.cfg.set("tools.progressive.modelTiers", "qwen");
        assertFalse("模型名不含 qwen 时不命中", ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        f.cfg.set("tools.progressive.modelTiers", "deepseek");
        assertTrue("模型名子串 deepseek 命中", ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        f.cfg.set("tools.progressive.modelTiers", "no-such-model-token-xyz");
        assertFalse("不匹配的 modelTiers 不启用渐进", ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
        f.cfg.set("tools.progressive.modelTiers", "");
        assertTrue("Config.get 对空串回落默认 ALL（空值视同没给）", ToolSchemaVisibilitySupport.isProgressiveActive(f.loop));
    }

    @Test public void schemaRouterEnabledLegacyModeUnchangedWhenProgressiveOff() throws Exception {
        Fixture f = fixture("tools.progressive.enabled", "false");
        f.loop.setSchemaRouterEnabled(true);
        f.loop.session.taskState.objective = "整理采购表格 excel";
        List<JsonObject> expected = f.loop.schemaRouter.select(f.registry.schemas(),
                f.loop.session.taskState.objective + "\n" + f.loop.session.taskState.latestRequirement());
        sendOne(f);
        assertEquals(asJsonArrayText(expected), f.streamBodies.get(0).getAsJsonArray("tools").toString());
    }
}
