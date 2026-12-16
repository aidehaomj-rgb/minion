package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.*;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR18 / P3-4：带浏览器授权的计划任务回合是真的主循环（{@link AgentLoop} + 工具执行器），模型是桩。
 * 核的是：没有授权时浏览器工具根本到不了；只读授权看得、动不了；操作授权才动得了；回合结束什么都不留下来。
 * 无人值守做不到的三件事——Chrome 没在运行（附着模式）、浏览器停下来等人、危险点击没人点头——这一轮按失败记，原因写进账本，
 * 全程不弹确认卡。不要 Chrome：多数用例的浏览器工具是替身，要连浏览器的两个用例用连不上的端口 / 不存在的 chrome.exe。
 */
public class BrowserAutomationGrantLoopTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private AgentLoop loop;
    private BrowserManager manager;
    private Path root, wsDir;
    private Workspace ws;
    private final List<String> trace = Collections.synchronizedList(new ArrayList<String>());
    private int configs;

    /** 记下确认门问过什么；一律同意——所以「问过几次」说明有没有弹卡 */
    private static class SayingYes implements ConfirmUi {
        final List<String> asked = new ArrayList<String>();
        @Override public Decision ask(String message) { asked.add(message); return Decision.APPROVE; }
    }
    private SayingYes ui;
    private ConfirmGate gate;

    @After public void close() {
        if (loop != null) { loop.interrupt(); loop.shutdown(); }
        if (manager != null) manager.shutdown();
    }

    private static JsonObject json(String text) { return new JsonParser().parse(text).getAsJsonObject(); }

    private static ToolCall call(String name, String args) {
        ToolCall call = new ToolCall();
        call.id = UUID.randomUUID().toString();
        call.name = name;
        call.arguments = args;
        return call;
    }

    private static LocalJobs.Job job(String... grants) {
        LocalJobs.Job job = new LocalJobs.Job();
        job.title = "每日报表"; job.prompt = "运行站点流程 oa-leave-export month=上一个自然月"; job.kind = "cron"; job.cron = "0 8 * * *";
        job.grants = new ArrayList<String>(Arrays.asList(grants));
        return job;
    }

    /** 只是看看的任务（指令里没有「导出 / 下载」这类字样）：模型说完一句普通的话，这一回合自己就算正常结束 */
    private static LocalJobs.Job lookingJob(String... grants) {
        LocalJobs.Job job = job(grants);
        job.prompt = "打开请假台账的页面看一眼，汇报有没有要补的记录";
        return job;
    }

    private static final String UNATTENDED = "（无人值守）";

    /** 真的 BrowserActionTool 的子类——执行器照样把它当成本会话那一个浏览器工具——只是不要 Chrome：执行了就记一笔（带上这次调用是不是无人值守的） */
    private class Recording extends BrowserActionTool {
        private final String[] outputs;
        private int next;
        Recording() { this((String[]) null); }
        /** 挂在一个浏览器会话上（回合结束时按它的暂停状态判断要不要人），执行仍然是替身 */
        Recording(BrowserManager owner) { super(owner, ws); this.outputs = null; }
        /** 按次序回给定的话（都算没做成）；都回过之后一直回最后一句 */
        Recording(String... failures) { super((BrowserSession) null); this.outputs = failures; }
        @Override public ToolResult execute(JsonObject args) {
            String action = args.has("action") ? args.get("action").getAsString() : "";
            trace.add("BrowserAction " + action + (BrowserUnattended.on() ? UNATTENDED : ""));
            if (outputs == null) return ToolResult.success("{\"ok\":true,\"action\":\"" + action + "\"}");
            return ToolResult.error(outputs[Math.min(next++, outputs.length - 1)]);
        }
    }

    private void workspace() throws Exception {
        root = tmp.newFolder("project").toPath();
        wsDir = tmp.newFolder("ws").toPath();
        ws = new Workspace(wsDir.toString());
        ui = new SayingYes();
        gate = new ConfirmGate(Config.load(tmp.newFolder("cfg-" + configs++).toPath()), ui);
    }

    private AgentLoop loopWith(FakeLlmClient llm, Tool... tools) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        for (Tool tool : tools) registry.register(tool);
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null), gate, new RecordingUi(), null, ws, Session.create(root.toString(), "fake"));
        loop.roundLimit = 6;
        return loop;
    }

    /** 最近一个自动化回合在账本里的那一行（按创建时刻取最新的） */
    private static RuntimeJobRegistry.JobRecord automation(AgentLoop loop) {
        RuntimeJobRegistry.JobRecord newest = null;
        for (RuntimeJobRegistry.JobRecord candidate : loop.peekRuntimeJobs().list())
            if (AgentLoop.AUTOMATION_JOB_KIND.equals(candidate.kind)
                    && (newest == null || candidate.createdAt > newest.createdAt
                        || (candidate.createdAt == newest.createdAt && candidate.revision > newest.revision))) newest = candidate;
        return newest;
    }

    /** 模型拿到的第 n 个工具结果（从 0 起） */
    private String toolResult(int n) {
        int seen = 0;
        for (Message message : loop.messages())
            if (message.role == Message.Role.TOOL) {
                if (seen == n) return message.content;
                seen++;
            }
        fail("模型应当已经拿到第 " + n + " 个工具结果");
        return null;
    }

    /** 和生产一样：白名单就是这项任务的 allowedTools（账本只认只读工具，浏览器工具靠授权放开） */
    private void runScheduled(LocalJobs.Job job) {
        loop.runScheduledTurn(job.prompt, true, new HashSet<String>(job.allowedTools), new String[]{"job-1", job.title}, job);
    }

    private static void assertFailedBecause(RuntimeJobRegistry.JobRecord record, String... words) {
        assertNotNull("回合本身登记过", record);
        assertEquals("模型只是说了句做不了，账本不能记成跑完——" + record.detail, RuntimeJobRegistry.Status.FAILED, record.status);
        assertTrue(record.detail, record.detail.contains("浏览器要人工处理") && record.detail.contains("计划任务转为暂停"));
        for (String word : words) assertTrue(record.detail, record.detail.contains(word));
    }

    // ---------- 授权范围在真循环里 ----------

    @Test public void withoutABrowserGrantNothingReachesTheBrowser() throws Exception {
        workspace();
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"status\"}")), null);
        llm.addTurn("完了。");
        loopWith(llm, new Recording(), new BatchStandIns.Browser(trace));
        runScheduled(job());
        assertTrue("没有授权：工具一次都没执行 " + trace, trace.isEmpty());
        assertTrue(toolResult(0), toolResult(0).contains("计划任务不允许此工具动作"));
        RuntimeJobRegistry.JobRecord record = automation(loop);
        assertNotNull("回合本身登记过", record);
        assertFalse("不算被浏览器挡住", loop.scheduledTurnBlocked());
        // 这一轮做没做成和浏览器无关：账本的说明里不该出现浏览器（唯一一次浏览器调用在门口就被拦下了，根本没执行）
        assertFalse("账本说明里没有浏览器：" + record.detail, record.detail.contains("浏览器"));
        assertFalse("回合结束不在无人值守作用域里", BrowserUnattended.on());
    }

    @Test public void aReadOnlyJobMayLookButNotClick() throws Exception {
        workspace();
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Arrays.asList(call("Browser", "{\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}"),
                call("BrowserAction", "{\"action\":\"ax_snapshot\"}")), null);
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"click\",\"selector\":\"#query\"}")), null);
        llm.addTurn("看完了。");
        loopWith(llm, new Recording(), new BatchStandIns.Browser(trace));
        runScheduled(job("browser.read"));
        assertEquals("打开和看快照执行了（带浏览器授权的回合里是无人值守的调用），点击没有",
                Arrays.asList("Browser open", "BrowserAction ax_snapshot" + UNATTENDED), trace);
        assertTrue(toolResult(2), toolResult(2).contains("计划任务不允许此工具动作"));
        assertEquals(RuntimeJobRegistry.Status.COMPLETED, automation(loop).status);
        assertFalse(loop.scheduledTurnBlocked());
        assertEquals("授权范围内的事不弹卡", 0, ui.asked.size());
    }

    @Test public void aWriteJobMayClick() throws Exception {
        workspace();
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"click\",\"selector\":\"#query\"}")), null);
        llm.addTurn("点过了。");
        loopWith(llm, new Recording());
        runScheduled(job("browser.read", "browser.write"));
        assertEquals(Collections.singletonList("BrowserAction click" + UNATTENDED), trace);
        assertTrue(toolResult(0), toolResult(0).contains("\"ok\":true"));
        assertEquals(RuntimeJobRegistry.Status.COMPLETED, automation(loop).status);
    }

    @Test public void afterTheScheduledTurnNothingIsLeftBehind() throws Exception {
        workspace();
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"click\",\"selector\":\"#query\"}")), null);
        llm.addTurn("点过了。");
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"status\"}")), null);
        llm.addTurn("看过了。");
        loopWith(llm, new Recording());
        runScheduled(job("browser.read", "browser.write"));
        assertEquals("计划任务回合里：点击执行了，是无人值守的调用", Collections.singletonList("BrowserAction click" + UNATTENDED), trace);

        // 同一个循环接着跑普通回合：没有授权、不在计划任务里、也不再是无人值守的调用，浏览器工具照常可用
        trace.clear();
        loop.runUserTurn("现在看一眼");
        assertEquals(Collections.singletonList("BrowserAction status"), trace);
        assertTrue(toolResult(1), toolResult(1).contains("\"ok\":true"));
        assertFalse(BrowserUnattended.on());
    }

    // ---------- 无人值守做不到的：按失败记、写清原因、不弹卡 ----------

    @Test public void whenChromeIsNotRunningInAttachModeTheJobIsRecordedAsFailed_andNothingIsLaunched() throws Exception {
        workspace();
        int port;
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        config.attach = true;            // 附着模式：没有可附着的 Chrome 就报错，不启动
        config.port = port;
        config.timeoutMs = 3000;
        manager = new BrowserManager(config);
        BrowserTabHandle handle = new BrowserTabHandle();
        BrowserActionTool action = new BrowserActionTool(manager, ws, handle, gate);
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"ax_snapshot\"}")), null);
        llm.addTurn("浏览器没有在运行，这一轮做不了。");
        loopWith(llm, action);
        runScheduled(job("browser.read"));

        String result = toolResult(0);
        assertTrue(result, result.contains("浏览器启动失败") && result.contains("没有可附着的 Chrome"));
        assertFailedBecause(automation(loop), "浏览器启动失败");
        assertTrue(loop.scheduledTurnBlocked());
        assertTrue(loop.scheduledTurnBlocker(), loop.scheduledTurnBlocker().contains("浏览器启动失败"));
        assertEquals("全程不弹确认卡", 0, ui.asked.size());
        assertFalse("连接失败之后页签句柄没有绑上（下一次调用还会去连，不会假装连着）", handle.bound());
    }

    /** 一个连不上的浏览器会话，按需先让它停下来等人（像真实回合里 BR9 碰到登录页那样） */
    private BrowserSession pausedSession(String reason) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        BrowserSession session = new BrowserSession(new ChromeLauncher(tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString(),
                port, null, true, 3000, true), new CdpClient(10000, 3000));
        if (reason != null) session.reliability().pause(reason);
        return session;
    }

    @Test public void whenTheBrowserStopsForAHumanTheJobIsRecordedAsFailed() throws Exception {
        workspace();
        manager = BrowserManager.ofSession(pausedSession("测试：当前在登录页，需要人工登录"));
        BrowserActionTool action = new BrowserActionTool(manager, ws, null, gate);
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"ax_snapshot\"}")), null);
        llm.addTurn("浏览器停在登录页，需要人工登录。");
        loopWith(llm, action);
        runScheduled(job("browser.read", "browser.write"));

        assertTrue(toolResult(0), toolResult(0).startsWith("waiting_user: 测试：当前在登录页"));
        assertFailedBecause(automation(loop), "需要人工登录");
        assertTrue(loop.scheduledTurnBlocker(), loop.scheduledTurnBlocker().contains("需要人工登录")
                && !loop.scheduledTurnBlocker().contains("禁止自动重放"));
        assertEquals("没有人可问：不弹卡", 0, ui.asked.size());
    }

    @Test public void whenTheBrowserIsStillWaitingForAHumanAtTheEndOfTheTurnTheJobIsRecordedAsFailed_evenIfNoCallFailed() throws Exception {
        workspace();
        manager = BrowserManager.ofSession(pausedSession("测试：当前在登录页，需要人工登录"));
        Recording lookOnly = new Recording(manager);
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"status\"}")), null);
        llm.addTurn("浏览器暂停了。");
        loopWith(llm, lookOnly);
        runScheduled(lookingJob("browser.read"));
        // 这一次调用是成功的（替身），这一回合自己也是正常结束的：按失败记的唯一依据是回合结束时浏览器还停在「等人」上
        assertEquals(Collections.singletonList("BrowserAction status" + UNATTENDED), trace);
        assertTrue(toolResult(0), toolResult(0).contains("\"ok\":true"));
        assertTrue("这一回合自己是正常结束的（不是因为回合没完成才记失败）", loop.lastTurnSucceeded());
        assertFailedBecause(automation(loop), "需要人工登录");

        // 浏览器还停着，但下一回合不代表带浏览器授权的任务（也没碰浏览器）：上一次的原因不带进去
        llm.addTurn("这次不用浏览器。");
        runScheduled(job());
        RuntimeJobRegistry.JobRecord later = automation(loop);
        assertFalse("上一次的原因不带进下一回合", loop.scheduledTurnBlocked());
        assertFalse("账本说明里没有上一次的原因：" + later.detail,
                later.detail.contains("需要人工登录") || later.detail.contains("浏览器停下来等人") || later.detail.contains("浏览器要人工处理"));
        assertEquals("不替用户解除暂停：浏览器还停在等人上", "waiting_user",
                manager.session().latchState().get("status").getAsString());
    }

    @Test public void theFirstReasonIsTheOneKept() throws Exception {
        workspace();
        Recording scripted = new Recording("waiting_user: 测试：先停下来等人；禁止自动重放，请执行 BrowserAction status / resume 核对",
                "危险动作未执行：在 http://oa/list 点击「删除」");
        FakeLlmClient llm = new FakeLlmClient();
        // 两次调用分在两轮里：先后是定的（同一轮里的几次调用可能是并行执行的）
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"ax_snapshot\"}")), null);
        llm.addTurnWithTools(Collections.singletonList(call("BrowserAction", "{\"action\":\"click\",\"selector\":\"#del\"}")), null);
        llm.addTurn("做不了。");
        loopWith(llm, scripted);
        runScheduled(job("browser.read", "browser.write"));
        assertEquals("第一次是停下来等人，第二次是危险点击没人点头",
                Arrays.asList("BrowserAction ax_snapshot" + UNATTENDED, "BrowserAction click" + UNATTENDED), trace);
        String blocker = loop.scheduledTurnBlocker();
        assertNotNull("被挡的原因应当记下第一个（没有记下就是没认出来）", blocker);
        assertTrue(blocker, blocker.startsWith("浏览器停下来等人处理：测试：先停下来等人"));
        assertFailedBecause(automation(loop), "先停下来等人");
        assertFalse("后一个原因没有盖掉前一个：" + blocker, blocker.contains("危险动作"));
    }

    @Test public void aDangerousClickInAnUnattendedTurnNeverPopsACard() throws Exception {
        workspace();
        BrowserDanger.Hit hit = new BrowserDanger.Hit("删除", "删除", false);
        JsonObject confirmed = json("{\"action\":\"click\",\"userConfirmed\":true}");
        String url = "http://oa.example/list";
        // 平时（有人在）：弹卡，由用户决定
        BrowserDanger.guard(url, hit, confirmed, gate, "browser.dangerousPatterns");
        assertEquals("弹了一张卡", 1, ui.asked.size());

        // 计划任务回合里：带没带 userConfirmed 都不弹卡，也都不执行
        try {
            BrowserUnattended.within(() -> { BrowserDanger.guard(url, hit, confirmed, gate, "browser.dangerousPatterns"); return null; });
            fail("无人值守时危险点击不该执行");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().startsWith("危险动作被拒绝")
                    && refused.getMessage().contains("计划任务无人值守") && refused.getMessage().contains("删除"));
        }
        assertEquals("没有再弹卡", 1, ui.asked.size());
        try {
            BrowserUnattended.within(() -> { BrowserDanger.guard(url, hit, json("{\"action\":\"click\"}"), gate, "browser.dangerousPatterns"); return null; });
            fail("没人点头不该执行");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().startsWith("危险动作未执行")
                    && refused.getMessage().contains("计划任务里没有人可问") && refused.getMessage().contains("userConfirmed=true"));
        }
        assertEquals(1, ui.asked.size());
        // 出了作用域一切照旧
        BrowserDanger.guard(url, hit, confirmed, gate, "browser.dangerousPatterns");
        assertEquals(2, ui.asked.size());

        // 会话处在「自动批准 / 完全授权」：规则本来就放行、不用问，无人值守时也放行（和批量作业同一个口径）
        assertTrue(gate.setSessionPermissionMode("full"));
        BrowserUnattended.within(() -> { BrowserDanger.guard(url, hit, confirmed, gate, "browser.dangerousPatterns"); return null; });
        assertEquals("免确认模式不弹卡", 2, ui.asked.size());
    }

    @Test public void blockerIsOnlyTheThingsAHumanOrAChromeCouldFix() {
        assertNull("普通的动作失败不算：模型自己会想办法", BrowserUnattended.blockerOf("元素没找到：#query"));
        assertNull(BrowserUnattended.blockerOf(null));
        assertNull(BrowserUnattended.blockerOf(""));
        String launch = BrowserUnattended.blockerOf("浏览器启动失败: 端口 1 上没有可附着的 Chrome");
        assertNotNull(launch);
        assertTrue(launch, launch.contains("浏览器启动失败"));
        String notReady = BrowserUnattended.blockerOf(BrowserManager.NOT_READY);
        assertNotNull(notReady);
        assertTrue(notReady, notReady.contains("浏览器未就绪"));
        String paused = BrowserUnattended.blockerOf("waiting_user: 当前在登录页；禁止自动重放，请执行 BrowserAction status / resume 核对");
        assertNotNull("闩锁那一句要认得出来", paused);
        assertTrue(paused, paused.contains("当前在登录页") && !paused.contains("禁止自动重放") && !paused.contains("waiting_user:"));
        String dialog = BrowserUnattended.blockerOf("{\"status\":\"waiting_user\",\"dialog\":{\"type\":\"confirm\",\"message\":\"确定？\"}}");
        assertNotNull(dialog);
        assertTrue(dialog, dialog.contains("浏览器停下来等人") && dialog.contains("确定？"));
        String danger = BrowserUnattended.blockerOf("危险动作未执行：在 http://oa 点击「删除」");
        assertNotNull(danger);
        assertTrue(danger, danger.contains("点击「删除」"));
        String inFlow = BrowserUnattended.blockerOf("{\"status\":\"failed\",\"step\":2,\"error\":\"危险动作被拒绝：在 http://oa 点击「删除」\",\"ok\":false}");
        assertNotNull("流程里的一步没做成：从报告里也认得出来", inFlow);
        assertTrue(inFlow, inFlow.contains("危险动作被拒绝") && inFlow.contains("（流程里的一步）"));
        String paginate = BrowserUnattended.blockerOf("paginate 未执行：翻页按钮 .next 命中 browser.dangerousPatterns 的字样「删除」");
        assertNotNull(paginate);
        assertTrue(paginate, paginate.contains("翻页按钮"));
        String longOne = BrowserUnattended.blockerOf("浏览器启动失败: " + repeat('x', 2000));
        assertTrue("长的话截短：" + longOne.length(), longOne.length() < 400);
        String twoLines = BrowserUnattended.blockerOf("浏览器启动失败: 第一行\n第二行");
        assertTrue("写进账本的只有一行：" + twoLines, twoLines.indexOf('\n') < 0 && twoLines.contains("第一行") && twoLines.contains("第二行"));
    }

    @Test public void latchProblemNamesWhyTheBrowserIsWaiting() throws Exception {
        workspace();
        BrowserActionTool paused = new BrowserActionTool(BrowserManager.ofSession(pausedSession("测试：需要人工登录")), ws, null, gate);
        assertTrue(paused.latchProblem(), paused.latchProblem().startsWith("浏览器停下来等人处理：") && paused.latchProblem().contains("需要人工登录"));
        // 结果不确定的那种暂停：把动作也说出来
        int port;
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        BrowserSession uncertain = new BrowserSession(new ChromeLauncher(tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString(),
                port, null, true, 3000, true), new CdpClient(10000, 3000));
        uncertain.reliability().beginUncertain("click");
        BrowserActionTool onUncertain = new BrowserActionTool(BrowserManager.ofSession(uncertain), ws, null, gate);
        assertTrue(onUncertain.latchProblem(), onUncertain.latchProblem().contains("结果不确定的动作：click"));
        assertNull("没有停着的浏览器不要人", new BrowserActionTool(BrowserManager.ofSession(pausedSession(null)), ws, null, gate).latchProblem());
        assertNull("没有配置浏览器：没有什么可看的", new BrowserActionTool((BrowserSession) null).latchProblem());
    }

    private static String repeat(char c, int n) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < n; i++) out.append(c);
        return out.toString();
    }
}
