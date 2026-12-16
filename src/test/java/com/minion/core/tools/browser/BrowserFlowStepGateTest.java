package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 流程里的每一步执行之前先过门禁（内网浏览器方案 BR16）：{@link BrowserFlowStepGate}。
 *
 * <p>门禁是谁给的、怎么裁决在 {@code com.minion.core.agent.BrowserFlowStepGateLoopTest}（走真的工具执行器）；这里核的是执行器这一头：
 * 每一步都拿它自己的工具和替换过变量的参数去问、问完才执行；拦下的那一步就停在那一步，后面不做；改写过的参数就是这一步执行的参数；
 * 失败截图同样要问；没有门禁的时候和以前一样。三个步骤工具是替身（记一笔、不连 Chrome），所以不要 Chrome。</p>
 */
public class BrowserFlowStepGateTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private BrowserActionTool tool;
    private BrowserFlowStore store;
    private final List<String> trace = new ArrayList<String>();
    private RecordingGate gate;

    @Before public void setUp() throws Exception {
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();   // 用例里没有一步真的去连
        manager = new BrowserManager(config);
        Path ws = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(ws);
        BrowserSiteStore sites = new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"), sites);
        manager.setSites(sites);
        manager.setFlows(store);
        tool = new BrowserActionTool(manager, new Workspace(ws.toString()), new BrowserTabHandle(),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)));
        tool.bindFlowTools(new FlowStepStandIns.Browser(trace), new FlowStepStandIns.Shot(trace), new FlowStepStandIns.Debug(trace));
        BrowserFlow flow = BrowserFlow.of("g", "门禁用例");
        BrowserFlow.Input month = new BrowserFlow.Input();
        month.name = "month";
        flow.inputs.add(month);
        flow.steps.add(step("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}"));
        flow.steps.add(step("{\"tool\":\"BrowserScreenshot\",\"path\":\"shot-${month}.png\"}"));
        flow.steps.add(step("{\"tool\":\"BrowserDebug\",\"action\":\"page\"}"));
        store.save(flow);
        BrowserFlow pageOnly = BrowserFlow.of("h", "只碰页面");
        pageOnly.steps.add(step("{\"action\":\"status\"}"));
        store.save(pageOnly);
        gate = new RecordingGate(trace);
    }

    @After public void tearDown() {
        if (manager != null) manager.shutdown();
        assertNull("用例跑完门禁不能留在测试线程上", BrowserFlowStepGate.current());
    }

    /** 门禁的替身：每一步记一笔；可以按工具拦下（给一句话），或者把某个工具那一步的参数整个换掉 */
    private static final class RecordingGate implements BrowserFlowStepGate {
        private final List<String> trace;
        String refuseTool, refuseText, rewriteTool;
        JsonObject rewritten;
        RecordingGate(List<String> trace) { this.trace = trace; }
        @Override public ToolResult review(Tool tool, JsonObject[] argsInOut) {
            trace.add("review " + tool.name() + " " + argsInOut[0]);
            if (tool.name().equals(refuseTool)) return ToolResult.errorWithoutSideEffects(refuseText);
            if (tool.name().equals(rewriteTool)) argsInOut[0] = rewritten;
            return null;
        }
    }

    private static JsonObject step(String text) { return new JsonParser().parse(text).getAsJsonObject(); }
    private static JsonObject json(String text) { return new JsonParser().parse(text).getAsJsonObject(); }

    /** 在门禁之下跑一遍（像执行器包住外层调用那样）；不给门禁就是直接调 */
    private ToolResult run(BrowserFlowStepGate stepGate, String flowId) throws Exception {
        JsonObject inputs = new JsonObject();
        inputs.addProperty("month", "01");
        JsonObject call = new JsonObject();
        call.addProperty("action", "flow_run");
        call.addProperty("flowId", flowId);
        if ("g".equals(flowId)) call.add("inputs", inputs);   // 只有 g 声明了参数
        if (stepGate == null) return tool.execute(call);
        return BrowserFlowStepGate.around(tool, stepGate, () -> tool.execute(call));
    }

    private static JsonObject report(ToolResult result) {
        assertTrue("流程的报告应当是一份 JSON：" + result.output, result.output.trim().startsWith("{"));
        return json(result.output);
    }

    private static String text(JsonObject o, String key) { return o.get(key).getAsString(); }

    private static int count(List<String> lines, String prefix) {
        int n = 0;
        for (String line : lines) if (line.startsWith(prefix)) n++;
        return n;
    }

    /** 名字还叫 STATUS（改用例时顺手起的名字）：这一步是 Browser 的 open（Browser 这个工具只认 open / refresh / back） */
    private static final String STATUS = "{\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}";
    private static final String SHOT = "{\"path\":\"shot-01.png\"}";
    private static final String DEBUG = "{\"action\":\"page\"}";

    @Test public void everyStepIsAskedBeforeItRuns_withItsOwnToolAndTheFilledArguments() throws Exception {
        JsonObject report = report(run(gate, "g"));
        assertEquals("completed", text(report, "status"));
        assertEquals(Arrays.asList(
                "review Browser " + STATUS, "run Browser " + STATUS,
                "review BrowserScreenshot " + SHOT, "run BrowserScreenshot " + SHOT,     // ${month} 已经换成 01
                "review BrowserDebug " + DEBUG, "run BrowserDebug " + DEBUG), trace);
    }

    @Test public void aRefusedStepStopsTheFlowThere_withTheGatesWords_andNothingAfterItRuns() throws Exception {
        gate.refuseTool = "BrowserScreenshot";
        gate.refuseText = "Hook 阻断（PreToolUse）: 不许截图";
        JsonObject report = report(run(gate, "g"));
        assertEquals("failed", text(report, "status"));
        assertEquals("停在第 2 步", 2, report.get("step").getAsInt());
        assertEquals(gate.refuseText, text(report, "error"));
        assertFalse(report.toString(), report.get("steps").getAsJsonArray().get(1).getAsJsonObject().get("ok").getAsBoolean());
        assertEquals(Arrays.asList("review Browser " + STATUS, "run Browser " + STATUS, "review BrowserScreenshot " + SHOT),
                trace.subList(0, 3));
        assertEquals("只多出失败截图那一问；后面那一步既没有问、也没有跑", 4, trace.size());
        assertTrue(trace.get(3), trace.get(3).startsWith("review BrowserScreenshot {\"path\":\"browser-flows/"));
        assertEquals(0, count(trace, "run BrowserScreenshot"));
        assertEquals(0, count(trace, "BrowserDebug"));
    }

    /** browser-flows 目录不存在，或者里面一个子目录都没有 */
    private boolean noOutputDirectoryLeft() throws IOException {
        Path parent = tool.workspaceOf().cwd().resolve("browser-flows");
        if (!Files.isDirectory(parent)) return true;
        try (java.nio.file.DirectoryStream<Path> kids = Files.newDirectoryStream(parent)) { return !kids.iterator().hasNext(); }
    }

    @Test public void theFailureScreenshotAsksTheGateToo_andNoEmptyDirectoryIsLeftBehind() throws Exception {
        gate.refuseTool = "BrowserScreenshot";
        gate.refuseText = "用户拒绝了该操作（BrowserScreenshot → shot-01.png）";
        JsonObject report = report(run(gate, "g"));
        assertEquals(gate.refuseText, text(report, "screenshotProblem"));
        assertFalse(report.toString(), report.has("screenshot"));
        assertEquals("截图工具一次都没有执行", 0, count(trace, "run BrowserScreenshot"));
        assertEquals("问了两回：步骤一回、失败截图一回", 2, count(trace, "review BrowserScreenshot"));
        assertTrue("失败截图被拦下时不该留下空目录", noOutputDirectoryLeft());
    }

    @Test public void argumentsTheGateRewritesAreWhatTheStepRuns() throws Exception {
        gate.rewriteTool = "BrowserDebug";
        gate.rewritten = step("{\"action\":\"console\"}");
        JsonObject report = report(run(gate, "g"));
        assertEquals("completed", text(report, "status"));
        assertEquals(Arrays.asList("review BrowserDebug " + DEBUG, "run BrowserDebug {\"action\":\"console\"}"),
                trace.subList(trace.size() - 2, trace.size()));
    }

    @Test public void aBrowserActionStepIsRefusedBeforeTheToolRuns() throws Exception {
        gate.refuseTool = "BrowserAction";
        gate.refuseText = "当前为计划/审查只读回合；BrowserAction 的此动作不会执行";
        JsonObject report = report(run(gate, "h"));
        assertEquals("failed", text(report, "status"));
        assertEquals(gate.refuseText, text(report, "error"));
        assertTrue(trace.toString(), trace.get(0).equals("review BrowserAction {\"action\":\"status\"}"));
        // 这一步要是执行了，就会去连那个不存在的浏览器，报的就不是门禁这句话（或者干脆算成功）——上面两句断言盯的就是这个
    }

    @Test public void withoutAGateTheFlowRunsAsBefore() throws Exception {
        assertNull(BrowserFlowStepGate.current());
        JsonObject report = report(run(null, "g"));
        assertEquals("completed", text(report, "status"));
        assertEquals("没有门禁就一问都没有", Arrays.asList("run Browser " + STATUS, "run BrowserScreenshot " + SHOT, "run BrowserDebug " + DEBUG), trace);
        trace.clear();
        gate.refuseTool = "Browser";
        gate.refuseText = "x";
        assertEquals("没有绑上的门禁拦不了任何东西", "completed", text(report(run(null, "g")), "status"));
    }

    @Test public void aroundBindsTheGateOnlyForTheBrowserActionCall_andAlwaysClearsIt() throws Exception {
        assertNull(BrowserFlowStepGate.current());
        String seen = BrowserFlowStepGate.around(tool, gate, () -> {
            assertSame("外层调用期间门禁就在这条线程上", gate, BrowserFlowStepGate.current());
            return "a";
        });
        assertEquals("a", seen);
        assertNull("跑完就清", BrowserFlowStepGate.current());
        try {
            BrowserFlowStepGate.around(tool, gate, () -> { throw new IOException("boom"); });
            fail("异常要原样抛出");
        } catch (IOException expected) {
            assertEquals("boom", expected.getMessage());
        }
        assertNull("抛异常也清", BrowserFlowStepGate.current());
        Tool other = new FlowStepStandIns.Browser(trace);   // 别的浏览器工具：不是 BrowserAction，不绑
        BrowserFlowStepGate.around(other, gate, () -> {
            assertNull("不是 BrowserAction 的调用不绑", BrowserFlowStepGate.current());
            return null;
        });
        BrowserFlowStepGate.around(tool, null, () -> {
            assertNull("没有门禁就不绑", BrowserFlowStepGate.current());
            return null;
        });
        final BrowserFlowStepGate inner = (stepTool, argsInOut) -> null;
        final boolean[] nested = new boolean[2];
        BrowserFlowStepGate.around(tool, gate, () -> {
            BrowserFlowStepGate.around(tool, inner, () -> { nested[0] = BrowserFlowStepGate.current() == inner; return null; });
            nested[1] = BrowserFlowStepGate.current() == gate;
            return null;
        });
        assertTrue("套一层：里层是里层的、出来回到外层的", nested[0] && nested[1]);
        assertNull(BrowserFlowStepGate.current());
    }
}
