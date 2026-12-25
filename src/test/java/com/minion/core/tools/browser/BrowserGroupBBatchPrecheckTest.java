package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P2-1：batch / flow_run 的静态预检（macroPrecheckV2，precheckAll）和首错即停。
 * 发第一条命令之前先看每一步：动作存不存在、是不是批里不该有的动作、该带 selector 的带没带、写死的 selector 明不明显合法；
 * 有一步不合规就一步都不发。不连 Chrome：等待文字的探测由假 CDP 客户端按测试写的答。
 */
public class BrowserGroupBBatchPrecheckTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    /** 假页面上找得到的文字；别的一律找不到 */
    private static final Set<String> PRESENT = new HashSet<String>(Arrays.asList("s1-done", "s2-done", "s4-done", "s5-done"));

    /** 走直连页面端点的老路径 */
    private static class DirectLauncher extends ChromeLauncher {
        DirectLauncher() { super("", 1, Paths.get("."), false, 100); }
        @Override public String browserEndpoint() { return null; }
        @Override public String pageEndpoint() { return "ws://127.0.0.1:1/devtools/page/1"; }
    }

    /** 模拟 CDP 客户端：记下每条命令和每段脚本；等文字的探测按 PRESENT 回「找没找到」 */
    private static class WaitCdp extends CdpClient {
        final List<String> methods = new ArrayList<String>();
        final List<String> expressions = new ArrayList<String>();
        boolean connected;
        WaitCdp() { super(100, 100); }
        @Override public void connect(String wsUrl) { connected = true; }
        @Override public boolean isConnected() { return connected; }
        @Override public JsonObject command(String method, JsonObject params) {
            methods.add(method);
            if (!"Runtime.evaluate".equals(method) || params == null || !params.has("expression")) return new JsonObject();
            String expression = params.get("expression").getAsString();
            expressions.add(expression);
            if (!expression.contains("kind:'wait_text'")) return new JsonObject();
            boolean found = false;
            for (String text : PRESENT) if (expression.contains("\"" + text + "\"")) found = true;
            JsonObject scene = new JsonObject();
            scene.addProperty("kind", "wait_text");
            scene.addProperty("found", found);
            scene.addProperty("url", "http://oa/list");
            scene.addProperty("title", "t");
            scene.addProperty("pageVersion", "pv-1");
            scene.addProperty("authRequired", false);
            scene.addProperty("readyState", "complete");
            JsonObject result = new JsonObject();
            result.add("value", scene);
            JsonObject response = new JsonObject();
            response.add("result", result);
            return response;
        }
        int probesFor(String text) {
            int n = 0;
            for (String expression : expressions) if (expression.contains("\"" + text + "\"")) n++;
            return n;
        }
        void forget() { methods.clear(); expressions.clear(); }
    }

    private WaitCdp cdp;
    private BrowserConfig config;
    private BrowserActionTool tool;
    private BrowserFlowStore flows;

    @Before public void setUp() throws Exception {
        cdp = new WaitCdp();
        BrowserSession session = new BrowserSession(new DirectLauncher(), cdp);
        BrowserManager manager = BrowserManager.ofSession(session);
        config = manager.config();
        flows = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"));
        manager.setFlows(flows);
        tool = new BrowserActionTool(manager, new Workspace(tmp.newFolder("ws").toString()), null, null);
    }

    private static JsonObject step(String json) { return new JsonParser().parseString(json).getAsJsonObject(); }

    private static JsonObject wait(String value) { return step("{\"action\":\"wait_text\",\"value\":\"" + value + "\",\"timeoutMs\":300}"); }

    private static JsonObject batch(JsonObject... steps) {
        JsonArray array = new JsonArray();
        for (JsonObject one : steps) array.add(one);
        JsonObject args = new JsonObject();
        args.addProperty("action", "batch");
        args.add("steps", array);
        return args;
    }

    private static JsonObject report(ToolResult out) {
        return new JsonParser().parseString(out.output).getAsJsonObject();
    }

    private static List<String[]> precheck(JsonObject... steps) {
        BrowserFlow flow = new BrowserFlow();
        flow.id = "batch";
        flow.name = "一次性浏览器短批次";
        for (JsonObject one : steps) flow.steps.add(one);
        return BrowserFlowRunner.precheckProblems(BrowserFlow.normalized(flow));
    }

    // ==================== 首错即停 ====================

    /** 第 3 步必失败：第 4、5 步一条命令都没发；报告里 completedSteps=2、failedStep 是第 3 步、带着原因 */
    @Test public void theBatchStopsAtTheFirstFailureAndReportsHowFarItGot() {
        ToolResult out = tool.execute(batch(wait("s1-done"), wait("s2-done"), wait("never-shows"), wait("s4-done"), wait("s5-done")));
        assertFalse(out.output, out.ok);
        JsonObject report = report(out);
        assertEquals("failed", report.get("status").getAsString());
        assertEquals(2, report.get("completedSteps").getAsInt());
        assertEquals(3, report.get("step").getAsInt());
        assertEquals("never-shows", report.getAsJsonObject("failedStep").get("value").getAsString());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().contains("等待超时"));
        assertEquals(2, report.getAsJsonArray("notExecuted").size());
        assertEquals(4, report.getAsJsonArray("notExecuted").get(0).getAsJsonObject().get("index").getAsInt());
        assertEquals(5, report.getAsJsonArray("notExecuted").get(1).getAsJsonObject().get("index").getAsInt());
        assertTrue("第 1、2 步做了", cdp.probesFor("s1-done") >= 1 && cdp.probesFor("s2-done") >= 1);
        assertTrue("第 3 步等到超时", cdp.probesFor("never-shows") >= 1);
        assertEquals("第 4 步没有发任何命令", 0, cdp.probesFor("s4-done"));
        assertEquals("第 5 步没有发任何命令", 0, cdp.probesFor("s5-done"));
        // 都能过：全做完，completedSteps 就是步数
        cdp.forget();
        JsonObject done = report(tool.execute(batch(wait("s1-done"), wait("s2-done"), wait("s4-done"))));
        assertEquals("completed", done.get("status").getAsString());
        assertEquals(3, done.get("completedSteps").getAsInt());
        assertTrue(cdp.probesFor("s4-done") >= 1);
    }

    // ==================== 静态预检 ====================

    /** 批里有一步不合规：一步 CDP 都不发，报告说清是哪一步、为什么 */
    @Test public void precheckRefusesTheWholeBatchBeforeAnyCommandIsSent() {
        ToolResult out = tool.execute(batch(wait("s1-done"), step("{\"action\":\"clik\",\"selector\":\"#a\"}"), wait("s4-done")));
        assertFalse(out.output, out.ok);
        assertTrue("一条命令都没发，明确未执行", out.noSideEffect);
        JsonObject report = report(out);
        assertEquals("failed", report.get("status").getAsString());
        assertEquals("PRECHECK_REFUSED", report.get("failureClass").getAsString());
        assertTrue(report.get("precheck").getAsBoolean());
        assertEquals(0, report.get("completedSteps").getAsInt());
        assertEquals(2, report.get("step").getAsInt());
        assertEquals("clik", report.getAsJsonObject("failedStep").get("action").getAsString());
        assertEquals(2, report.getAsJsonArray("precheckFailedSteps").get(0).getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().contains("预检没有通过，一步都没有发出")
                && report.get("error").getAsString().contains("第 2 步") && report.get("error").getAsString().contains("clik") && report.get("error").getAsString().contains("不存在"));
        assertEquals(3, report.getAsJsonArray("notExecuted").size());
        assertEquals("一步 CDP 都没发", 0, cdp.methods.size());
        // 不合规的步骤在第 1 步也一样
        cdp.forget();
        ToolResult first = tool.execute(batch(step("{\"action\":\"type\",\"value\":\"x\"}"), wait("s1-done")));
        assertFalse(first.ok);
        assertTrue(first.output, first.output.contains("第 1 步") && first.output.contains("缺 selector"));
        assertEquals(0, cdp.methods.size());
    }

    /** 预检的规则：动作要存在；确认 / 恢复类的动作不能写进批；要指到元素的动作得有 selector 或 ref；写死的 selector 不能一眼就错 */
    @Test public void thePrecheckRules() {
        assertTrue("都能过的步骤没有问题", precheck(wait("s1-done"),
                step("{\"action\":\"type\",\"selector\":\"#a\",\"value\":\"x\"}"), step("{\"action\":\"type\",\"ref\":\"@e1\",\"value\":\"x\"}"),
                step("{\"action\":\"type\",\"selector\":\"${site.selectors.名字}\",\"value\":\"x\"}"),
                step("{\"action\":\"click\",\"selector\":\"tr:nth-child(2) > a\",\"expectedVersion\":\"${s.pageVersion}\",\"receiptSelector\":\"#ok\"}"),
                step("{\"action\":\"type\",\"selector\":\"#a, .b\",\"value\":\"x\"}"), step("{\"action\":\"type\",\"selector\":\"a[data-x='y,z']\",\"value\":\"x\"}"),
                step("{\"action\":\"type\",\"selector\":\"td:nth-child(2n+1)\",\"value\":\"x\"}"), step("{\"action\":\"press_key\",\"key\":\"Tab\"}"),
                step("{\"action\":\"ax_snapshot\"}"), step("{\"action\":\"status\"}"), step("{\"action\":\"dialog_accept\"}"),
                step("{\"action\":\"select_option\",\"selector\":\"#s\",\"value\":\"1\"}"), step("{\"action\":\"open\",\"url\":\"http://oa/\"}"),
                step("{\"tool\":\"BrowserScreenshot\",\"path\":\"a.png\"}"), step("{\"tool\":\"BrowserDebug\",\"action\":\"console\"}"),
                step("{\"tool\":\"BrowserAction\",\"action\":\"new_tab\",\"value\":\"http://oa/\"}")).isEmpty());
        for (String unknown : new String[]{"clik", "form", "snap_shot", "evaluate"})
            assertTrue(unknown, precheck(step("{\"action\":\"" + unknown + "\",\"selector\":\"#a\"}")).get(0)[1].contains("不存在"));
        for (String banned : new String[]{"site_save", "site_list", "site_get", "flow_save", "flow_list", "flow_get", "flow_run", "manual_takeover", "resume", "batch"}) {
            List<String[]> problems = precheck(step("{\"action\":\"" + banned + "\",\"siteId\":\"oa\",\"appendNote\":\"x\",\"quickNote\":true}"));
            assertEquals(banned + " 不能写进批", 1, problems.size());
            assertEquals("单步的批：问题在第 1 步", "1", problems.get(0)[0]);
            assertTrue(problems.get(0)[1], problems.get(0)[1].contains("不能写进批"));
        }
        for (String needsTarget : new String[]{"click", "type", "select", "hover", "scroll_into_view", "upload", "wait", "wait_selector", "wait_gone",
                "text", "table", "table_export", "select_option", "check", "uncheck", "clear"})
            assertTrue(needsTarget, precheck(step("{\"action\":\"" + needsTarget + "\",\"value\":\"x\"}")).get(0)[1].contains("缺 selector"));
        for (String bad : new String[]{"a > > b", "//input", "xpath://input", "input[name='x'", "> a", "a,", "a,,b", "a +", "div["})
            assertTrue(bad, precheck(step("{\"action\":\"type\",\"selector\":\"" + bad + "\",\"value\":\"x\"}")).get(0)[1].contains("不是合法的 CSS 选择器"));
        List<String[]> several = precheck(step("{\"action\":\"clik\"}"), wait("s1-done"),
                step("{\"action\":\"resume\",\"userConfirmed\":true}"), step("{\"action\":\"type\",\"value\":\"x\"}"));
        assertEquals("每一步不合规的都报", 3, several.size());
        assertEquals(Arrays.asList("1", "3", "4"), Arrays.asList(several.get(0)[0], several.get(1)[0], several.get(2)[0]));
        // 括号 / 引号里的逗号和组合符不算分隔；带 ${} 的等代入以后再说
        for (String fine : new String[]{"#a", "a b", "a>b", "a+b", "a~b", "input[type=\"checkbox\"]", ":is(a, b)", "li:nth-of-type(2n)", "${x} > ${y}", "a[href*='x,y']"})
            assertFalse(fine, BrowserFlowRunner.obviouslyInvalidSelector(fine));
        assertFalse("空的交给「缺 selector」那一条报", BrowserFlowRunner.obviouslyInvalidSelector(""));
        assertFalse(BrowserFlowRunner.obviouslyInvalidSelector(null));
    }

    /** precheckAll=false、或者 browser.macroPrecheckV2=false：只做原有的校验，不合规的步骤跑到那一步才失败（前面的步骤已经执行过） */
    @Test public void precheckAllFalseAndTheSwitchOffFallBackToTheOldValidation() {
        JsonObject args = batch(wait("s1-done"), step("{\"action\":\"clik\",\"selector\":\"#a\"}"), wait("s4-done"));
        args.addProperty("precheckAll", false);
        cdp.forget();
        JsonObject old = report(tool.execute(args));
        assertEquals("failed", old.get("status").getAsString());
        assertEquals("跑到第 2 步才失败", 2, old.get("step").getAsInt());
        assertEquals(1, old.get("completedSteps").getAsInt());
        assertTrue("第 1 步已经发出去了", cdp.probesFor("s1-done") >= 1);
        assertTrue(old.get("error").getAsString(), old.get("error").getAsString().contains("未知 action"));
        assertEquals("首错即停：第 3 步仍然没有发", 0, cdp.probesFor("s4-done"));
        assertFalse("不是预检拒的", old.has("precheck"));
        config.macroPrecheckV2 = false;
        cdp.forget();
        JsonObject switchedOff = report(tool.execute(batch(wait("s1-done"), step("{\"action\":\"clik\",\"selector\":\"#a\"}"), wait("s4-done"))));
        assertEquals("开关关着：同样是跑到那一步才失败", 2, switchedOff.get("step").getAsInt());
        assertTrue(cdp.probesFor("s1-done") >= 1);
    }

    /** flow_run 也先预检：存进去的流程里有一步动作不存在，一条命令都不发；precheckAll=false 才跑到那一步失败 */
    @Test public void flowRunPrechecksTheStoredFlowToo() throws Exception {
        BrowserFlow flow = BrowserFlow.of("f1", "测试流程");
        flow.steps.add(wait("s1-done"));
        flow.steps.add(step("{\"action\":\"clik\",\"selector\":\"#a\"}"));
        flows.save(flow);
        JsonObject args = new JsonObject();
        args.addProperty("action", "flow_run");
        args.addProperty("flowId", "f1");
        ToolResult out = tool.execute(args);
        assertFalse(out.output, out.ok);
        assertTrue("一条命令都没发，明确未执行", out.noSideEffect);
        JsonObject refused = report(out);
        assertEquals("PRECHECK_REFUSED", refused.get("failureClass").getAsString());
        assertEquals(0, refused.get("completedSteps").getAsInt());
        assertEquals(2, refused.get("step").getAsInt());
        assertTrue(refused.get("error").getAsString(), refused.get("error").getAsString().contains("第 2 步") && refused.get("error").getAsString().contains("clik"));
        assertEquals(0, cdp.methods.size());
        args.addProperty("precheckAll", false);
        JsonObject old = report(tool.execute(args));
        assertEquals(2, old.get("step").getAsInt());
        assertEquals(1, old.get("completedSteps").getAsInt());
        assertTrue(cdp.probesFor("s1-done") >= 1);
    }
}
