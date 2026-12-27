package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.Usage;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.FileReceiptSupport;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.dev.ArtifactVerifier;
import com.minion.core.tools.dev.ProcessTool;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

import static org.junit.Assert.*;

/** P1 总审返工测试（agent 侧）：RuntimeLedger 真实取消出口、账本关闭零分配、steer 记一次、压缩后终态估算、多文件上传 files 数组。 */
public class P1ReviewFixTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();
    private final List<String> warnings = new ArrayList<String>();
    private ProcessTool cleanupProcessTool;
    private String cleanupRunId;

    @After public void tearDown() {
        if (cleanupProcessTool != null && cleanupRunId != null) {
            try { cleanupProcessTool.execute(args("{action:'session_stop',runId:'" + cleanupRunId + "'}")); } catch (Exception ignored) { }
        }
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
    }

    private static JsonObject args(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    private static Usage usage(int in, int out) {
        Usage u = new Usage();
        u.inputTokens = in; u.outputTokens = out; u.totalTokens = in + out; u.estimated = false;
        return u;
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    private AgentLoop newLoop(String name, Config cfg, boolean withContextManager) throws Exception {
        Path root = tmp.newFolder(name).toPath();
        Workspace ws = new Workspace(root.toString());
        ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = withContextManager ? new ContextManager(100000, 0.8, 1, llm, 0) : null;
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null), gate,
                new AgentUi() { @Override public void onWarning(String message) { warnings.add(String.valueOf(message)); } },
                cm, ws, Session.create(ws.workDir(), "fake"));
        loop.session.taskState.id = "task-p1fix-" + name.replaceAll("[^A-Za-z0-9_-]", "_");
        loop.session.taskState.instructionRevision = 1L;
        loops.add(loop);
        return loop;
    }

    private static final class StubDownloadSession extends BrowserSession {
        volatile boolean sentResult = true;
        volatile String progress = "inProgress";
        volatile String lastGuid;

        StubDownloadSession() { super(null, new CdpClient(200, 200)); }

        @Override public boolean requestDownloadCancel(String guid) { lastGuid = guid; return sentResult; }
        @Override public String browserDownloadProgressState(String guid) { return progress; }
    }

    private String registerBrowserJob(AgentLoop loop, String guid) throws Exception {
        RuntimeJobRegistry jobs = loop.runtimeJobs();
        long rev = loop.session.taskState.revision();
        RuntimeJobRegistry.Handle h = jobs.register(loop.session.taskState.id, rev < 1 ? 1 : rev, 1,
                AgentLoop.BROWSER_JOB_KIND_PREFIX + "download", "报表导出.csv", "", false);
        jobs.publish(h, RuntimeJobRegistry.Status.RUNNING, guid, "", null, "下载中");
        Field f = RuntimeJobRegistry.Handle.class.getDeclaredField("jobId");
        f.setAccessible(true);
        return (String) f.get(h);
    }

    private static JsonObject receiptFromLine(String text) {
        assertNotNull(text);
        int nl = text.lastIndexOf('\n');
        assertTrue("开启时应含第二行 JSON: " + text, nl > 0);
        String jsonLine = text.substring(nl + 1).trim();
        assertTrue("第二行应带 cancelReceipt 键: " + jsonLine, jsonLine.contains("cancelReceipt"));
        JsonObject wrap = JsonParser.parseString(jsonLine).getAsJsonObject();
        return wrap.getAsJsonObject("cancelReceipt");
    }

    @Test public void runtimeLedgerBrowserCancelEntryAttachesReceiptWhenOnAndByteIdenticalWhenOff() throws Exception {
        Config loopCfg = Config.load(tmp.newFolder("cfg-b").toPath());
        AgentLoop loop = newLoop("loop-rl-b", loopCfg, false);
        StubDownloadSession fake = new StubDownloadSession();
        BrowserConfig bc = new BrowserConfig();
        bc.cancelReceiptEnabled = false;
        com.minion.core.tools.browser.BrowserActionTool bt = new com.minion.core.tools.browser.BrowserActionTool(fake);
        bt.setClosedLoopConfig(bc);
        loop.boundBrowserTool = bt;
        loop.browserDownloadCanceller = bt::requestDownloadCancel;

        // 开关关闭：三种场景都与基线字符串逐字节一致
        fake.sentResult = true; fake.progress = "inProgress";
        String j1 = registerBrowserJob(loop, "guid-on-1");
        assertEquals("已请求浏览器取消下载 报表导出.csv；浏览器回报 canceled 之前不视为已停止",
                loop.runtimeLedger.stopRuntimeJob(j1));

        fake.sentResult = false;
        String j2 = registerBrowserJob(loop, "guid-off-2");
        assertEquals("浏览器没有连着，取消请求没有送达；已登记取消请求，下载是否停下需要你核对",
                loop.runtimeLedger.stopRuntimeJob(j2));

        // 开关开启：已送达但浏览器尚未报 canceled -> requested
        bc.cancelReceiptEnabled = true;
        fake.sentResult = true; fake.progress = "inProgress";
        String j3 = registerBrowserJob(loop, "guid-sent-3");
        String out3 = loop.runtimeLedger.stopRuntimeJob(j3);
        assertTrue(out3, out3.startsWith("已请求浏览器取消下载 报表导出.csv；浏览器回报 canceled 之前不视为已停止\n"));
        JsonObject cr3 = receiptFromLine(out3);
        assertEquals("requested", cr3.get("state").getAsString());
        assertFalse(cr3.get("serverStoppedConfirmed").getAsBoolean());
        assertEquals("guid-sent-3", fake.lastGuid);

        // 开关开启：浏览器已报该 guid canceled 终态 -> localExited（非远端停止）
        fake.sentResult = true; fake.progress = "canceled";
        String j4 = registerBrowserJob(loop, "guid-cancelled-4");
        JsonObject cr4 = receiptFromLine(loop.runtimeLedger.stopRuntimeJob(j4));
        assertEquals("localExited", cr4.get("state").getAsString());
        assertTrue(cr4.get("localExited").getAsBoolean());
        assertFalse(cr4.get("serverStoppedConfirmed").getAsBoolean());

        // 开关开启：sent=false 未送达 -> unknown 且保留未送达中文前缀
        fake.sentResult = false; fake.progress = "inProgress";
        String j5 = registerBrowserJob(loop, "guid-unsent-5");
        String out5 = loop.runtimeLedger.stopRuntimeJob(j5);
        assertTrue(out5, out5.startsWith("浏览器没有连着，取消请求没有送达"));
        JsonObject cr5 = receiptFromLine(out5);
        assertEquals("unknown", cr5.get("state").getAsString());
        assertFalse(cr5.get("serverStoppedConfirmed").getAsBoolean());

        // manager/session 为空的安全处理（boundBrowserTool 置 null 后开启态回 unknown 不抛异常）
        loop.boundBrowserTool = null;
        assertFalse(loop.browserCancelReceiptEnabled());
    }

    @Test public void runtimeLedgerProcessStopEntryProducesCancelReceiptFromProcessBranch() throws Exception {
        Config loopCfg = Config.load(tmp.newFolder("cfg-p").toPath());
        AgentLoop loop = newLoop("loop-rl-p", loopCfg, false);
        ProcessTool pt = new ProcessTool(new Workspace(loop.workspace.workDir()), loop.runtimeJobs());
        loop.boundProcessTool = pt;
        cleanupProcessTool = pt;

        String runId = "p1fix-proc-off-" + System.nanoTime();
        JsonObject start = new JsonObject();
        start.addProperty("action", "session_start");
        start.addProperty("command", "ping -n 20 127.0.0.1");
        start.addProperty("runId", runId);
        ToolResult started = pt.execute(start);
        assertTrue(started.output, started.ok);
        cleanupRunId = runId;

        JsonObject st = args(pt.execute(args("{action:'session_status',runId:'" + runId + "'}")).output.toString());
        String jobId = st.get("jobId").getAsString();

        String offOut = loop.runtimeLedger.stopRuntimeJob(jobId);
        assertFalse("ProcessTool 开关关闭时 RuntimeLedger process 分支不含 cancelReceipt: " + offOut, offOut.contains("cancelReceipt"));

        // 再起一个开 ProcessTool 开关的子进程验证 cancelReceipt 透传
        String runId2 = "p1fix-proc-on-" + System.nanoTime();
        JsonObject start2 = new JsonObject();
        start2.addProperty("action", "session_start");
        start2.addProperty("command", "ping -n 20 127.0.0.1");
        start2.addProperty("runId", runId2);
        assertTrue(pt.execute(start2).ok);
        JsonObject st2 = args(pt.execute(args("{action:'session_status',runId:'" + runId2 + "'}")).output.toString());
        String jobId2 = st2.get("jobId").getAsString();
        cleanupRunId = runId2;

        pt.setCancelReceiptEnabled(true);
        String onOut = loop.runtimeLedger.stopRuntimeJob(jobId2);
        assertTrue(onOut, onOut.contains("cancelReceipt"));
        JsonObject parsed = JsonParser.parseString(onOut.substring(onOut.indexOf('{'))).getAsJsonObject();
        JsonObject cr = parsed.getAsJsonObject("cancelReceipt");
        assertTrue(cr.has("state"));
        assertFalse(cr.get("serverStoppedConfirmed").getAsBoolean());
        assertTrue(cr.has("hint"));
    }

    @Test public void costHooksOffDoNotAllocateLedgerAndCompactionSkipsEstimate() throws Exception {
        Config loopCfg = Config.load(tmp.newFolder("cfg-off").toPath());
        assertFalse(loopCfg.costLedgerEnabled());
        AgentLoop loop = newLoop("loop-cost-off", loopCfg, true);
        loop.appendLive(Message.toolResult("t1", "Bash", "默认关不应记账的工具输出", true));
        assertNull("开关关闭时 appendLive 不得分配 costLedger", loop.session.existingCostLedger());

        List<Message> before = new ArrayList<Message>();
        for (int i = 0; i < 5; i++) before.add(Message.assistant(repeat('前', 800) + i));
        List<Message> compacted = new ArrayList<Message>();
        compacted.add(Message.assistant("摘要"));
        loop.adoptCompaction(before, compacted);
        assertNull("开关关闭时压缩钩子不得分配 costLedger", loop.session.existingCostLedger());
    }

    private Object invokeClassifyStream(AgentLoop loop, Object mr) throws Exception {
        Class<?> soClass = Class.forName("com.minion.core.agent.AgentLoop$StreamOutcome");
        java.lang.reflect.Constructor<?> soc = soClass.getDeclaredConstructor();
        soc.setAccessible(true);
        Object so = soc.newInstance();
        Method m = AgentLoop.class.getDeclaredMethod("classifyStreamOutcome", soClass,
                Class.forName("com.minion.core.agent.AgentLoop$ModelResponse"), boolean.class, java.util.Map.class,
                int.class, int.class, int.class, int.class, int.class, int.class, boolean.class, int.class,
                String.class, String.class, String.class, boolean.class, boolean.class);
        m.setAccessible(true);
        try {
            return m.invoke(loop, so, mr, false, new HashMap<String, Integer>(),
                    0, 0, 0, 0, 0, 0, false, 0, "", "", "", false, false);
        } catch (InvocationTargetException e) {
            throw new AssertionError("classifyStreamOutcome 抛错: " + e.getCause(), e.getCause());
        }
    }

    private Object newModelResponse(String finish, Usage u) throws Exception {
        Class<?> mrClass = Class.forName("com.minion.core.agent.AgentLoop$ModelResponse");
        java.lang.reflect.Constructor<?> mrc = mrClass.getDeclaredConstructor();
        mrc.setAccessible(true);
        Object mr = mrc.newInstance();
        Field content = mrClass.getDeclaredField("content");
        content.setAccessible(true); content.set(mr, new StringBuilder("被引导截断的半截正文"));
        Field thinking = mrClass.getDeclaredField("thinking");
        thinking.setAccessible(true); thinking.set(mr, new StringBuilder(""));
        Field fFinish = mrClass.getDeclaredField("finish");
        fFinish.setAccessible(true); fFinish.set(mr, finish);
        Field fUsage = mrClass.getDeclaredField("usage");
        fUsage.setAccessible(true); fUsage.set(mr, u);
        return mr;
    }

    @Test public void steerTruncatedUsageRecordedExactlyOnceAndOffSwitchSkips() throws Exception {
        Config offCfg = Config.load(tmp.newFolder("cfg-steer-off").toPath());
        AgentLoop offLoop = newLoop("loop-steer-off", offCfg, false);
        offLoop.steerSignal.incrementAndGet();
        invokeClassifyStream(offLoop, newModelResponse("incomplete", usage(90, 9)));
        assertNull("开关关闭时 steer 分支不得分配或记账", offLoop.session.existingCostLedger());

        Config onCfg = Config.load(tmp.newFolder("cfg-steer-on").toPath());
        onCfg.set("cost.ledger.enabled", "true");
        AgentLoop onLoop = newLoop("loop-steer-on", onCfg, false);
        onLoop.steerSignal.incrementAndGet();
        Object res = invokeClassifyStream(onLoop, newModelResponse("incomplete", usage(120, 12)));
        Field exitF = res.getClass().getDeclaredField("exit");
        exitF.setAccessible(true);
        assertEquals("RESTART_ROUND", ((Enum<?>) exitF.get(res)).name());
        JsonObject afterSteer = onLoop.session.existingCostLedger().toJson(0);
        assertEquals("steer 截断 usage 必须恰好记 1 次而不是 0 或 2", 1, afterSteer.get("requests").getAsLong());
        assertEquals(120, afterSteer.get("apiInputTokens").getAsLong());

        // 主路径与 steer 分支互斥：同一 loop 紧接着一轮正常完成 usage 也只再记 1 次（总 2 次）
        onLoop.steerRoundBaseline = onLoop.steerSignal.get();
        Object res2 = invokeClassifyStream(onLoop, newModelResponse("stop", usage(30, 4)));
        Field exitF2 = res2.getClass().getDeclaredField("exit");
        exitF2.setAccessible(true);
        assertNotEquals("RESTART_ROUND", ((Enum<?>) exitF2.get(res2)).name());
        JsonObject afterBoth = onLoop.session.existingCostLedger().toJson(0);
        assertEquals(2, afterBoth.get("requests").getAsLong());
        assertEquals(150, afterBoth.get("apiInputTokens").getAsLong());
    }

    @Test public void compactionSavedTokensMeasuredAfterAdoptionOnFinalHistory() throws Exception {
        Config onCfg = Config.load(tmp.newFolder("cfg-comp-on").toPath());
        onCfg.set("cost.ledger.enabled", "true");
        AgentLoop loop = newLoop("loop-comp-on", onCfg, true);
        loop.session.taskState.objective = "季度报表核对锚点";
        loop.session.messages = new ArrayList<Message>();

        List<Message> before = new ArrayList<Message>();
        for (int i = 0; i < 6; i++) before.add(Message.assistant(repeat('背', 1500) + "第" + i + "段"));
        Message userAnchor = Message.user("季度报表核对锚点\n" + repeat('原', 1200));
        before.add(userAnchor);
        long beforeEst = TokenCounter.estimateMessages(before);

        String summaryText = "【最新用户要求】\n季度报表核对锚点\n【已完成及证据】\n已读取报表\n【未完成】\n核对尾页\n"
                + "【关键决定及原因】\n保持口径\n【证据位置】\nlocal://sheet\n【失败尝试】\n无\n【下一步】\n继续核对\n【不确定事项】\n无";
        Message sm = Message.assistant(summaryText);
        sm.summary = true;
        List<Message> compacted = new ArrayList<Message>();
        compacted.add(sm);

        boolean adopted = loop.adoptCompaction(before, compacted);
        assertTrue("压缩应被真实采纳: adopted=" + adopted + " messages=" + loop.session.messages.size() + " warnings=" + warnings, adopted);
        long finalAfterEst = TokenCounter.estimateMessages(loop.session.messages);
        long expectedSaved = Math.max(0L, beforeEst - finalAfterEst);
        assertTrue("正差节省应为正数", expectedSaved > 0);

        JsonObject j = loop.session.existingCostLedger().toJson(0);
        assertEquals(1, j.get("compactions").getAsLong());
        assertEquals("compactionSavedTokens 必须按采纳后最终 session.messages 估算（含锚点回填），不能按回填前 compacted 估算偏高",
                expectedSaved, j.get("compactionSavedTokens").getAsLong());
    }

    @Test public void multiFileUploadReceiptHashesEachIndependentlyWithSizeLimitAndFilesArray() throws Exception {
        Path ws = tmp.newFolder("multi-ws").toPath();
        Path f1 = ws.resolve("a.txt"), f2 = ws.resolve("b.txt"), big = ws.resolve("big.bin");
        Files.write(f1, "alpha-content".getBytes(StandardCharsets.UTF_8));
        Files.write(f2, "beta-different-content".getBytes(StandardCharsets.UTF_8));
        byte[] bigBytes = new byte[1024 * 1024 + 500];
        bigBytes[0] = 7; bigBytes[bigBytes.length - 1] = 9;
        Files.write(big, bigBytes);

        JsonObject multi = FileReceiptSupport.uploadReceipt(Arrays.asList(f1, f2, big), ws, 1, p -> true);
        assertEquals(3, multi.get("fileCount").getAsLong());
        assertEquals(2, multi.get("hashFileCount").getAsLong());
        assertEquals("", multi.get("sha256").getAsString());
        assertEquals("see_files_array", multi.get("reason").getAsString());
        com.google.gson.JsonArray arr = multi.getAsJsonArray("files");
        assertEquals(3, arr.size());
        JsonObject i0 = arr.get(0).getAsJsonObject(), i1 = arr.get(1).getAsJsonObject(), i2 = arr.get(2).getAsJsonObject();
        assertEquals(ArtifactVerifier.sha256(f1), i0.get("sha256").getAsString());
        assertEquals(ArtifactVerifier.sha256(f2), i1.get("sha256").getAsString());
        assertNotEquals(i0.get("sha256").getAsString(), i1.get("sha256").getAsString());
        assertFalse(i0.get("hashSkipped").getAsBoolean());
        assertFalse(i1.get("hashSkipped").getAsBoolean());
        assertTrue(i2.get("hashSkipped").getAsBoolean());
        assertEquals("", i2.get("sha256").getAsString());
        assertEquals("size_limit", i2.get("reason").getAsString());

        // 单文件兼容：顶层 sha256 等于该文件哈希，files 数组同样 1 项
        JsonObject single = FileReceiptSupport.uploadReceipt(Arrays.asList(f1), ws, 1, p -> true);
        assertEquals(ArtifactVerifier.sha256(f1), single.get("sha256").getAsString());
        assertEquals(1, single.get("hashFileCount").getAsLong());
        assertEquals(1, single.getAsJsonArray("files").size());

        // allowed 边界：每个文件独立拦截
        JsonObject deniedOne = FileReceiptSupport.uploadReceipt(Arrays.asList(f1, f2), ws, 20, p -> p.equals(f1));
        assertEquals(1, deniedOne.get("hashFileCount").getAsLong());
        assertEquals("path_not_allowed", deniedOne.getAsJsonArray("files").get(1).getAsJsonObject().get("reason").getAsString());
    }
}
