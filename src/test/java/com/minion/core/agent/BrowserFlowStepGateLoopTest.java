package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserFlow;
import com.minion.core.tools.browser.BrowserFlowStore;
import com.minion.core.tools.browser.BrowserSiteStore;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.FlowStepStandIns;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 流程里的每一步走的是和模型直接调用同一道门禁（内网浏览器方案 BR16）：主 Agent 这条路是真的工具执行器
 * （{@code ToolExecutor}），模型（桩）调 {@code BrowserAction flow_run}，流程里的步骤工具是替身（记一笔、不连 Chrome）。
 *
 * <p>核的是：用户在项目设置里拒绝 / 要求确认的工具，流程里那一步和直接调用一样被拦下——拦下的话就是确认门原来那句；
 * 后台（非交互作用域）里「问 = 拒」、不弹卡；没有规则时照常执行。再读源码核对两条调用路径（主 Agent、子 Agent）都在执行点包了一层、
 * 且直接调用和流程里的每一步共用同一段裁决代码（抽出来之前它们是写在一条路径里的）。</p>
 */
public class BrowserFlowStepGateLoopTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private AgentLoop loop;
    private BrowserManager manager;
    private final List<String> trace = new ArrayList<String>();

    @After public void close() {
        if (loop != null) loop.shutdown();
        if (manager != null) manager.shutdown();
    }

    private static JsonObject json(String text) { return new JsonParser().parse(text).getAsJsonObject(); }

    /** 项目设置里的 permissions（和真实文件同一个格式） */
    private Path settings(String behavior, String... rules) throws IOException {
        JsonObject permissions = new JsonObject();
        JsonArray list = new JsonArray();
        for (String rule : rules) list.add(rule);
        permissions.add(behavior, list);
        JsonObject root = new JsonObject();
        root.add("permissions", permissions);
        Path file = tmp.getRoot().toPath().resolve(behavior + "-settings.json");
        Files.write(file, root.toString().getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private FakeConfirmUi ui;

    private ConfirmGate gate(Path projectSettings) {
        Config config = Config.load(tmp.getRoot().toPath());
        // 本类测旧批次流程的逐步门禁与失败截图：显式关闭 2.4.35 默认开启的批次扩展路径
        config.set("tools.batch.extendedSchema.enabled", "false");
        ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate g = new ConfirmGate(config, ui);
        if (projectSettings != null) g.setProjectSettings(projectSettings, tmp.getRoot().toPath().resolve("settings.local.json"));
        return g;
    }

    private BrowserActionTool actionTool(ConfirmGate gate, BrowserManager browserManager, Workspace ws) throws IOException {
        BrowserSiteStore sites = new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        BrowserFlowStore store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"), sites);
        browserManager.setSites(sites);
        browserManager.setFlows(store);
        BrowserActionTool tool = new BrowserActionTool(browserManager, ws, new BrowserTabHandle(), gate);
        tool.bindFlowTools(new FlowStepStandIns.Browser(trace), new FlowStepStandIns.Shot(trace), new FlowStepStandIns.Debug(trace));
        BrowserFlow flow = BrowserFlow.of("g", "门禁用例");
        flow.steps.add(json("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}"));
        flow.steps.add(json("{\"tool\":\"BrowserScreenshot\",\"path\":\"a.png\"}"));
        flow.steps.add(json("{\"tool\":\"BrowserDebug\",\"action\":\"page\"}"));
        store.save(flow);
        return tool;
    }

    /** 一个真的主 Agent 循环：模型（桩）先调 flow_run、再说一句完了 */
    private void loopRunningTheFlow(ConfirmGate gate, BrowserActionTool tool, Workspace ws) {
        FakeLlmClient llm = new FakeLlmClient();
        ToolCall call = new ToolCall();
        call.id = "call-1";
        call.name = "BrowserAction";
        call.arguments = "{\"action\":\"flow_run\",\"flowId\":\"g\"}";
        llm.addTurnWithTools(Collections.singletonList(call), null);
        llm.addTurn("完了。");
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"), gate,
                new RecordingUi(), null, ws, Session.create(tmp.getRoot().getPath(), "fake"));
        loop.roundLimit = 6;
    }

    /** 模型这一次拿到的工具结果（只有一次工具调用） */
    private JsonObject flowReport() {
        assertTrue("模型应当已经拿到工具结果", loop.messages().size() >= 3);
        Message toolMessage = loop.messages().get(2);
        assertEquals(Message.Role.TOOL, toolMessage.role);
        assertTrue("外层那一次调用不该被拦——拦了就不是流程的报告：" + toolMessage.content, toolMessage.content.trim().startsWith("{"));
        return json(toolMessage.content);
    }

    private static int count(List<String> lines, String prefix) {
        int n = 0;
        for (String line : lines) if (line.startsWith(prefix)) n++;
        return n;
    }

    @Test public void aToolTheUserDeniedByRuleIsRefusedInsideTheFlow_exactlyAsADirectCallWouldBe() throws Exception {
        Path wsDir = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(wsDir);
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager = new BrowserManager(config);
        ConfirmGate gate = gate(settings("deny", "BrowserScreenshot"));
        Workspace ws = new Workspace(wsDir.toString());
        BrowserActionTool tool = actionTool(gate, manager, ws);
        loopRunningTheFlow(gate, tool, ws);
        loop.runUserTurn("按流程跑一遍");
        JsonObject report = flowReport();
        assertEquals("failed", report.get("status").getAsString());
        assertEquals("停在第 2 步（截图那一步）", 2, report.get("step").getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().startsWith("用户拒绝了该操作（BrowserScreenshot"));
        assertEquals("被拒绝的工具一次都没有执行", 0, count(trace, "run BrowserScreenshot"));
        assertEquals("前面那一步照常执行了", 1, count(trace, "run Browser "));
    }

    @Test public void withoutAnyRuleTheSameStepRuns() throws Exception {
        Path wsDir = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(wsDir);
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager = new BrowserManager(config);
        ConfirmGate gate = gate(null);
        Workspace ws = new Workspace(wsDir.toString());
        BrowserActionTool tool = actionTool(gate, manager, ws);
        loopRunningTheFlow(gate, tool, ws);
        loop.runUserTurn("按流程跑一遍");
        assertEquals("completed", flowReport().get("status").getAsString());
        assertEquals("传给工具的是这一步的参数本身（不带 tool / name 这两个路由用的键）", Arrays.asList(
                "run Browser {\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}", "run BrowserScreenshot {\"path\":\"a.png\"}",
                "run BrowserDebug {\"action\":\"page\"}"), trace);
        assertEquals("没有规则就不弹卡", 0, ui.asked.size());
    }

    @Test public void onAnUnattendedGateAnAskRuleRefusesTheStepWithoutAnyCard() throws Exception {
        Path wsDir = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(wsDir);
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager = new BrowserManager(config);
        ConfirmGate gate = gate(settings("ask", "BrowserDebug"));
        Workspace ws = new Workspace(wsDir.toString());
        BrowserActionTool tool = actionTool(gate, manager, ws);
        loopRunningTheFlow(gate, tool, ws);
        // 无人值守记在确认门上（团队成员那种整条循环无人值守的做法）：工具可能在线程池里跑，线程作用域传不过去
        gate.setUnattended("", null);
        loop.runUserTurn("按流程跑一遍");
        JsonObject report = flowReport();
        assertEquals("failed", report.get("status").getAsString());
        assertEquals("停在第 3 步（诊断那一步）", 3, report.get("step").getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().startsWith("用户拒绝了该操作（BrowserDebug"));
        assertEquals(0, count(trace, "run BrowserDebug"));
        assertTrue("前面两步照常执行了（之后是失败截图那一回）：" + trace,
                trace.get(0).startsWith("run Browser {") && trace.get(1).equals("run BrowserScreenshot {\"path\":\"a.png\"}")
                        && trace.size() == 3 && trace.get(2).startsWith("run BrowserScreenshot {\"path\":\"browser-flows/"));
        assertEquals("问 = 拒，没有弹卡", 0, ui.asked.size());
    }

    @Test public void aSubAgentRunningAFlowIsGatedPerStepJustTheSame() throws Exception {
        Path wsDir = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(wsDir);
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager = new BrowserManager(config);
        ConfirmGate gate = gate(settings("deny", "BrowserScreenshot"));
        Workspace ws = new Workspace(wsDir.toString());
        BrowserActionTool tool = actionTool(gate, manager, ws);
        FakeLlmClient llm = new FakeLlmClient();
        ToolCall call = new ToolCall();
        call.id = "call-1";
        call.name = "BrowserAction";
        call.arguments = "{\"action\":\"flow_run\",\"flowId\":\"g\"}";
        llm.addTurnWithTools(Collections.singletonList(call), null);
        llm.addTurn("完了。");
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        SubAgentLoop sub = new SubAgentLoop("系统", "按流程跑一遍", wsDir.toString(), llm, registry, gate, new RecordingUi());
        sub.roundLimit = 4;
        sub.run();
        assertTrue("子 Agent 应当已经拿到工具结果", llm.requests.size() >= 2);
        JsonObject report = null;
        for (Message m : llm.requests.get(1).messages)
            if (m.role == Message.Role.TOOL && m.content != null && m.content.trim().startsWith("{")) report = json(m.content);
        assertTrue("子 Agent 拿到的应当是流程的报告（外层那一次调用没有被拦）", report != null);
        assertEquals("failed", report.get("status").getAsString());
        assertEquals("停在第 2 步（截图那一步）", 2, report.get("step").getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().startsWith("用户拒绝了该操作（BrowserScreenshot"));
        assertEquals("被拒绝的工具一次都没有执行", 0, count(trace, "run BrowserScreenshot {\"path\":\"a.png\"}"));
        assertEquals("前面那一步照常执行了", 1, count(trace, "run Browser "));
    }

    @Test public void bothCallPathsWrapTheirExecutionPointAndShareOneGate() throws Exception {
        String executor = source("src/main/java/com/minion/core/agent/ToolExecutor.java");
        assertTrue("主 Agent：执行点包一层（是 BrowserAction 才把门禁记到线程上）",
                executor.contains("BrowserFlowStepGate.around(tool, this::gateNestedToolCall,"));
        assertTrue("子 Agent：执行点同样包一层",
                source("src/main/java/com/minion/core/agent/SubAgentLoop.java").contains("BrowserFlowStepGate.around(tool,this::gateNestedToolCall,"));
        int direct = executor.indexOf("ToolResult runOneToolInScope(");
        int helpers = executor.indexOf("ToolResult preToolUseGate(");
        int nested = executor.indexOf("ToolResult gateNestedToolCall(");
        assertTrue("三个入口都在，顺序是：直接调用 → 共用的那两段 → 流程里的每一步", direct >= 0 && helpers > direct && nested > helpers);
        String directBody = executor.substring(direct, helpers);
        String nestedBody = executor.substring(nested, executor.indexOf("static long elapsedMs("));
        for (String call : new String[] {"preToolUseGate(", "permissionGate("}) {
            assertTrue("模型直接调用走 " + call, directBody.contains(call));
            assertTrue("流程里的每一步走同一个 " + call + "（不是另抄一份）", nestedBody.contains(call));
        }
        assertTrue("直接调用里不再有单独写的确认门调用（都挪进了共用的那一段）", !directBody.contains("agentLoop.confirmGate.check(tool, args)"));
    }

    private static String source(String path) throws IOException {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }
}
