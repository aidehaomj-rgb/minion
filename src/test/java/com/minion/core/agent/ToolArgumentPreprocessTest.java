package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArgumentPreprocess;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class ToolArgumentPreprocessTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<MockWebServer> servers = new ArrayList<MockWebServer>();
    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();

    @After public void tearDown() throws Exception {
        for (AgentLoop loop : loops) try { loop.shutdown(); } catch (Exception ignored) { }
        for (MockWebServer s : servers) try { s.shutdown(); } catch (Exception ignored) { }
    }

    private static final class FlagTool implements Tool {
        boolean validateSawBoolean, highRiskSawBoolean;
        int executeCalls;
        public String name() { return "FlagTool"; }
        public String description() { return "参数预处理顺序测试工具"; }
        public JsonObject schema() {
            JsonObject s = SchemaGenerator.objectSchema("flag tool", new String[]{"flag", "count", "ratio"}, new String[]{"flag"});
            JsonObject props = s.getAsJsonObject("properties");
            props.getAsJsonObject("flag").addProperty("type", "boolean");
            props.getAsJsonObject("count").addProperty("type", "integer");
            props.getAsJsonObject("ratio").addProperty("type", "number");
            return s;
        }
        @Override public ValidationResult validateInput(JsonObject args) {
            if (!args.has("flag") || !args.get("flag").isJsonPrimitive() || !args.get("flag").getAsJsonPrimitive().isBoolean())
                return ValidationResult.invalid("flag 必须是 boolean 基本类型");
            if (args.has("count") && (args.get("count").isJsonNull() || !args.get("count").isJsonPrimitive()
                    || !args.get("count").getAsJsonPrimitive().isNumber()))
                return ValidationResult.invalid("count 必须是数字");
            validateSawBoolean = true;
            return ValidationResult.ok();
        }
        @Override public boolean isHighRisk(JsonObject args) {
            highRiskSawBoolean = args.has("flag") && args.get("flag").isJsonPrimitive()
                    && args.get("flag").getAsJsonPrimitive().isBoolean();
            return true;
        }
        public ToolResult execute(JsonObject args) {
            executeCalls++;
            return ToolResult.success("executed flag=" + args.get("flag").getAsBoolean());
        }
    }

    @Test public void scalarConversionRulesStrictlyFollowSchema() {
        JsonObject schema = SchemaGenerator.objectSchema("s",
                new String[]{"b", "badB", "i", "fInt", "overflow", "n", "nan", "mode", "arr", "obj", "nullable", "undeclared"},
                new String[0]);
        JsonObject props = schema.getAsJsonObject("properties");
        props.getAsJsonObject("b").addProperty("type", "boolean");
        props.getAsJsonObject("badB").addProperty("type", "boolean");
        props.getAsJsonObject("i").addProperty("type", "integer");
        props.getAsJsonObject("fInt").addProperty("type", "integer");
        props.getAsJsonObject("overflow").addProperty("type", "integer");
        props.getAsJsonObject("n").addProperty("type", "number");
        props.getAsJsonObject("nan").addProperty("type", "number");
        JsonObject mode = new JsonObject();
        mode.addProperty("type", "boolean");
        JsonArray en = new JsonArray(); en.add("true"); en.add("false");
        mode.add("enum", en);
        props.add("mode", mode);
        props.getAsJsonObject("arr").addProperty("type", "boolean");
        props.getAsJsonObject("obj").addProperty("type", "number");
        props.getAsJsonObject("nullable").addProperty("type", "boolean");

        JsonObject args = new JsonObject();
        args.addProperty("b", "  YeS ");
        args.addProperty("badB", "maybe");
        args.addProperty("i", " -12 ");
        args.addProperty("fInt", "3.5");
        args.addProperty("overflow", "999999999999999999999999");
        args.addProperty("n", " 3.5e2 ");
        args.addProperty("nan", "NaN");
        args.addProperty("mode", "true"); // 字符串 enum 不转
        JsonArray arr = new JsonArray(); arr.add("true"); args.add("arr", arr);
        JsonObject obj = new JsonObject(); obj.addProperty("x", 1); args.add("obj", obj);
        args.add("nullable", com.google.gson.JsonNull.INSTANCE);
        args.addProperty("undeclared", "true");

        JsonObject out = ToolArgumentPreprocess.apply(schema, args, true);
        assertTrue(out.get("b").getAsJsonPrimitive().isBoolean() && out.get("b").getAsBoolean());
        assertEquals("maybe", out.get("badB").getAsString());
        assertTrue(out.get("i").isJsonPrimitive() && out.get("i").getAsJsonPrimitive().isNumber());
        assertEquals(-12L, out.get("i").getAsLong());
        assertEquals("3.5", out.get("fInt").getAsString()); // 非整数不转 integer
        assertEquals("999999999999999999999999", out.get("overflow").getAsString()); // 溢出保留原字符串
        assertEquals(350.0, out.get("n").getAsDouble(), 1e-9);
        assertEquals("NaN", out.get("nan").getAsString());
        assertTrue(out.get("mode").getAsJsonPrimitive().isString()); // enum 跳过
        assertTrue(out.get("arr").isJsonArray());
        assertTrue(out.get("obj").isJsonObject());
        assertTrue(out.get("nullable").isJsonNull());
        assertEquals("true", out.get("undeclared").getAsString());
        // 不原地修改入参
        assertEquals("  YeS ", args.get("b").getAsString());
        assertTrue(args.get("b").isJsonPrimitive() && args.get("b").getAsJsonPrimitive().isString());
        assertFalse(out == args);

        // 各布尔真假别名覆盖
        for (String t : new String[]{"true", "1", "yes", "on", "TRUE", " On "})
            assertTrue(t, ToolArgumentPreprocess.apply(schema, jsonOf("b", t), true).get("b").getAsBoolean());
        for (String f : new String[]{"false", "0", "no", "off", "FALSE", " Off "})
            assertFalse(f, ToolArgumentPreprocess.apply(schema, jsonOf("b", f), true).get("b").getAsBoolean());

        // 开关关闭时不转换
        JsonObject off = ToolArgumentPreprocess.apply(schema, jsonOf("b", "true"), false);
        assertTrue(off.get("b").getAsJsonPrimitive().isString());
    }

    @Test public void toolExecutorOrderPreprocessBeforeValidateRiskAndExecute() throws Exception {
        Path root = tmp.newFolder("ws1").toPath();
        Config cfg = Config.load(tmp.newFolder("cfg1").toPath());
        FlagTool ft = new FlagTool();
        AgentLoop loop = newLoop(root, cfg, ft, null);

        JsonObject in = new JsonObject();
        in.addProperty("flag", "true");
        in.addProperty("count", "7");
        in.addProperty("ratio", "0.5");
        ToolResult r = loop.executeSdkTool("FlagTool", in);
        assertTrue("完整 ToolExecutor 链路下 validateInput 应已通过并执行: " + r.output, r.ok);
        assertTrue(ft.validateSawBoolean);
        assertTrue("isHighRisk 拿到的也必须是同一预处理后的 args", ft.highRiskSawBoolean);
        assertEquals(1, ft.executeCalls);

        // 开关 false 回退：字符串 flag 在 validateInput 被拒，execute 不运行
        FlagTool ftOff = new FlagTool();
        Config cfgOff = Config.load(tmp.newFolder("cfg2").toPath());
        cfgOff.set("tools.toolArgs.coerceScalars.enabled", "false");
        AgentLoop loopOff = newLoop(root, cfgOff, ftOff, null);
        ToolResult r2 = loopOff.executeSdkTool("FlagTool", in);
        assertFalse(r2.ok);
        assertTrue(r2.output, r2.output.contains("参数无效"));
        assertEquals(0, ftOff.executeCalls);
        assertFalse(ftOff.highRiskSawBoolean); // validateInput 失败在权限/isHighRisk 之前就拦下
    }

    @Test public void browserActionNonScalarArraysStayFailClosedAcrossAllThreeLayers() throws Exception {
        BrowserActionTool browser = new BrowserActionTool((BrowserSession) null);
        JsonObject args = JsonParser.parseString("{\"action\":\"type\",\"submit\":[\"true\"],\"value\":\"hi\"}").getAsJsonObject();
        JsonObject pre = ToolArgumentPreprocess.apply(browser, args, true);
        assertTrue(pre.get("submit").isJsonArray()); // 数组不转换

        assertFalse(browser.validateInput(pre).ok);
        assertTrue("非标量 submit 在 isHighRisk 必须 fail-closed 按高危", browser.isHighRisk(pre));
        ToolResult directExec = browser.execute(pre);
        assertFalse(directExec.ok);
        assertTrue(directExec.output.contains("标量"));

        // 经完整 ToolExecutor 链路同样被拦下且返回无副作用错误
        Path root = tmp.newFolder("ws-browser").toPath();
        Config cfg = Config.load(tmp.newFolder("cfg-browser").toPath());
        AgentLoop loop = newLoop(root, cfg, browser, browser);
        ToolResult r = loop.executeSdkTool("BrowserAction", args);
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("参数无效") || r.output.contains("参数类型错误"));

        // 字符串 "true" 转 boolean 后：validateInput 通过，isHighRisk 对 type(submit=true) 判高危（顺序在权限判定之前）
        JsonObject strBool = JsonParser.parseString("{\"action\":\"type\",\"submit\":\"true\"}").getAsJsonObject();
        JsonObject preStr = ToolArgumentPreprocess.apply(browser, strBool, true);
        assertTrue(preStr.get("submit").getAsJsonPrimitive().isBoolean());
        assertTrue(browser.validateInput(preStr).ok);
        assertTrue(browser.isHighRisk(preStr));
    }

    private static JsonObject jsonOf(String k, String v) {
        JsonObject o = new JsonObject(); o.addProperty(k, v); return o;
    }

    private AgentLoop newLoop(Path root, Config cfg, Tool extra, Tool extra2) throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        server.enqueue(new MockResponse().setBody("data: [DONE]\n\n"));
        servers.add(server);
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "test-key", "deepseek-test", true, "high", "deepseek");
        Workspace ws = new Workspace(root.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.register(extra);
        if (extra2 != null) registry.register(extra2);
        ContextManager context = new ContextManager(900000, .9, 50, client, 0);
        ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(client, registry, new SystemPromptBuilder(null), gate, new AgentUi() {
            @Override public void onWarning(String s) { }
            @Override public void onError(String s) { }
        }, context, ws, Session.create(ws.workDir(), "deepseek-test"));
        loop.retryPolicy = new RetryPolicy(0, 0, 0, 200);
        loops.add(loop);
        return loop;
    }
}
