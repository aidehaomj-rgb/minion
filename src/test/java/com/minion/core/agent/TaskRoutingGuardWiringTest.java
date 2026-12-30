package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.HandoffLedger;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 2.4.46 组合 1：任务级模型路由在 {@link AgentLoop} 额度切换层的接线（夹具同 {@link QuotaFailureHandlingTest}）。
 *
 * <p>① 路由打开、白名单不含备用模型：额度不足也不换到它；② 白名单含备用模型、未超上限：换过去、账本多一条、{@code /handoff} 查得到；
 * ③ 到达切换上限后不再换；④ 新的用户根任务把切换次数从头计；⑤ 换模型重建请求时，已完成的一条写工具调用与结果原样保留，写工具只执行了一次。
 */
public class TaskRoutingGuardWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final LlmException QUOTA = LlmException.of(429,
            "{\"error\":{\"type\":\"insufficient_user_quota\",\"code\":\"insufficient_quota\"}}");
    private static final String ERROR_SWITCH_ON =
            "当前模型额度或余额不足（HTTP 429），已停止重试；降级链上没有可用的下一个模型，请手动切换模型（/model）";

    private RecordingUi ui;
    private Field logFileField;
    private Path previousLogFile;

    @Before public void redirectDiagnosticLog() throws Exception {
        logFileField = DiagnosticLog.class.getDeclaredField("file");
        logFileField.setAccessible(true);
        previousLogFile = DiagnosticLog.file();
        DiagnosticLog.initialize(tmp.newFolder("diag").toPath());
    }

    @After public void restoreDiagnosticLog() throws Exception {
        logFileField.set(null, previousLogFile);
    }

    private static final class WriteCounter implements Tool {
        final AtomicInteger executions = new AtomicInteger();
        @Override public String name() { return "Write"; }
        @Override public String description() { return "测试写工具"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) {
            executions.incrementAndGet();
            return ToolResult.success("写好了");
        }
    }

    private AgentLoop loopWith(FakeLlmClient llm, Session s, ToolRegistry registry) {
        Config config = Config.load(tmp.getRoot().toPath());
        ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null, new Workspace(tmp.getRoot().getPath()), s);
        loop.roundLimit = 10;
        loop.retryPolicy = new RetryPolicy(1, 0, 2, 60_000, 1.0, 0);
        return loop;
    }

    private static FakeLlmClient quotaAlways() {
        FakeLlmClient client = new FakeLlmClient();
        for (int i = 0; i < 5; i++) client.addTurnThrow(QUOTA);
        return client;
    }

    private static void wireChain(AgentLoop loop, List<String> switches, FakeLlmClient backup, FakeLlmClient third) {
        loop.setQuotaFallbackEnabled(true);
        loop.setModelFallback("backup-model,third-model", next -> {
            switches.add(next);
            loop.setLlm("backup-model".equals(next) ? backup : third);
            return next;
        });
    }

    private static String handoffText(AgentLoop loop) {
        return new com.minion.gui.command.CommandDispatcher()
                .handoff((h, argument) -> loop.handoffText()).dispatch(null, "/handoff");
    }

    private static int deniedLines() throws Exception {
        int n = 0;
        for (String line : DiagnosticLog.tail(500)) if (line.contains("model-task-routing-denied")) n++;
        return n;
    }

    @Test public void routingOnRejectsABackupModelOutsideTheWhitelist() throws Exception {
        FakeLlmClient main = quotaAlways();
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("不该被问到");
        FakeLlmClient third = new FakeLlmClient();
        third.addTurn("第三个模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s, new ToolRegistry());
        List<String> switches = new ArrayList<String>();
        wireChain(loop, switches, backup, third);
        loop.setTaskRouting(true, 3, "third-model,other-model", false);

        loop.runUserTurn("干活");

        assertEquals("白名单不含备用模型：跳过它，换到白名单里的第三个模型",
                java.util.Arrays.asList("third-model"), switches);
        assertEquals("备用模型一次都没被请求", 0, backup.requests.size());
        assertEquals(1, main.requests.size());
        assertEquals("third-model", s.modelOverride);
        assertTrue("链上还有白名单内的模型，换了就不报错：" + ui.errors, ui.errors.isEmpty());
        assertEquals("只记下被拒绝的那一个候选", 1, deniedLines());
        String line = "";
        for (String candidate : DiagnosticLog.tail(500)) if (candidate.contains("model-task-routing-denied")) line = candidate;
        assertTrue(line, line.contains("candidate=backup-model") && line.contains("reason=not_in_whitelist"));
        assertEquals("被拒绝的候选不进账本，通过的才记", 1, loop.handoffLedger().snapshot().total());
        assertEquals("third-model", loop.handoffLedger().snapshot().entries().get(0).toModel);

        // 链上只有白名单外的模型时：额度不足也不换到它，报的仍是原来那句可读的话
        List<String> none = new ArrayList<String>();
        AgentLoop blocked = loopWith(quotaAlways(), Session.create(tmp.getRoot().getPath(), "main-model"), new ToolRegistry());
        RecordingUi blockedUi = ui;
        FakeLlmClient outside = new FakeLlmClient();
        outside.addTurn("不该被问到");
        wireChain(blocked, none, outside, outside);
        blocked.setModelFallback("backup-model", next -> { none.add(next); blocked.setLlm(outside); return next; });
        blocked.setTaskRouting(true, 3, "third-model", false);

        blocked.runUserTurn("干活");

        assertEquals("没有白名单内的候选：不换", java.util.Collections.<String>emptyList(), none);
        assertEquals(0, outside.requests.size());
        assertEquals("报的还是原来那句可读的话", java.util.Collections.singletonList(ERROR_SWITCH_ON), blockedUi.errors);
        assertTrue("什么都没换：账本是空的", blocked.handoffLedger().snapshot().entries().isEmpty());
    }

    @Test public void routingOnSwitchesToAWhitelistedBackupAndTheHandoffCommandShowsIt() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("diag-allowed").toPath());
        FakeLlmClient main = quotaAlways();
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s, new ToolRegistry());
        List<String> switches = new ArrayList<String>();
        wireChain(loop, switches, backup, backup);
        loop.setTaskRouting(true, 3, " Backup-Model ", false);

        String before = handoffText(loop);
        assertTrue(before, before.contains("model.taskRouting.enabled = true"));
        assertTrue(before, before.contains("model.quotaFallback.enabled = true"));
        assertTrue(before, before.contains("model.taskRouting.maxSwitches = 3"));
        assertTrue(before, before.contains("model.taskRouting.whitelist = Backup-Model"));
        assertTrue("还没切换过：账本是空的", before.contains("还没有自动换过模型"));

        loop.runUserTurn("干活");

        assertEquals("忽略大小写与首尾空白后命中白名单：换到备用模型", java.util.Arrays.asList("backup-model"), switches);
        assertEquals(1, backup.requests.size());
        assertEquals("backup-model", s.modelOverride);
        assertTrue("换成了就不报错：" + ui.errors, ui.errors.isEmpty());
        assertTrue(hasNote(loop, "备用模型完成"));

        HandoffLedger.Snapshot ledger = loop.handoffLedger().snapshot();
        assertEquals("账本多一条", 1, ledger.total());
        assertEquals(1, ledger.entries().size());
        HandoffLedger.Entry entry = ledger.entries().get(0);
        assertEquals("main-model", entry.fromModel);
        assertEquals("backup-model", entry.toModel);
        assertEquals("quota", entry.reason);
        assertEquals(429, entry.httpCode);
        assertEquals(s.taskState.id, entry.rootTaskId);
        assertEquals(1, loop.taskRoutingSwitches());

        String handoff = handoffText(loop);
        assertTrue(handoff, handoff.contains("main-model → backup-model"));
        assertTrue(handoff, handoff.contains("原因=额度不足"));
        assertTrue(handoff, handoff.contains("本根任务已切换 1 次"));
        assertEquals("通过的候选不记拒绝诊断", 0, deniedLines());
    }

    @Test public void noMoreSwitchesOnceTheLimitIsReachedAndANewRootTaskCountsFromZero() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("diag-limit").toPath());
        FakeLlmClient main = quotaAlways();
        FakeLlmClient backup = quotaAlways();
        FakeLlmClient third = new FakeLlmClient();
        third.addTurn("第三个模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s, new ToolRegistry());
        List<String> switches = new ArrayList<String>();
        wireChain(loop, switches, backup, third);
        loop.setTaskRouting(true, 1, "backup-model,third-model", false);   // 每个根任务最多切 1 次

        loop.runUserTurn("干活");

        assertEquals("同一个根任务里到上限就不再换", java.util.Arrays.asList("backup-model"), switches);
        assertEquals("第三个模型没被请求", 0, third.requests.size());
        assertEquals("到上限后报一次可读的错", 1, ui.errors.size());
        assertEquals(ERROR_SWITCH_ON, ui.errors.get(0));
        assertEquals("主模型 1 次 + 备用模型 1 次", 1, backup.requests.size());
        assertEquals("本根任务已切换 1 次", 1, loop.taskRoutingSwitches());

        // 新的用户根任务：切换次数从头计，下一个在白名单里的模型又能切了
        String firstTask = s.taskState.id;
        loop.runUserTurn("新任务：把报表重新统计一遍");

        assertNotEquals("第二条消息开启了新的根任务", firstTask, s.taskState.id);
        assertEquals("新根任务里又切了一次", java.util.Arrays.asList("backup-model", "third-model"), switches);
        assertEquals("third-model", s.modelOverride);
        assertEquals(1, loop.taskRoutingSwitches());
        assertEquals("账本跨根任务累计，不清零", 2, loop.handoffLedger().snapshot().total());
        assertTrue("第三个模型在新根任务里第一次被问到，就给出了回答", hasNote(loop, "第三个模型完成"));
    }

    @Test public void routingOffKeepsTheQuotaFallbackBehaviourAndStillRecordsTheLedger() throws Exception {
        FakeLlmClient main = quotaAlways();
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s, new ToolRegistry());
        List<String> switches = new ArrayList<String>();
        wireChain(loop, switches, backup, backup);
        loop.setTaskRouting(false, 3, "", false);   // 出厂：路由关、白名单空

        loop.runUserTurn("干活");

        assertEquals("路由关着时白名单为空也照旧换", java.util.Arrays.asList("backup-model"), switches);
        assertEquals("发生的切换照样记进账本", 1, loop.handoffLedger().snapshot().total());
        assertTrue(ui.errors.isEmpty());
        assertTrue(handoffText(loop).contains("model.taskRouting.enabled = false"));
    }

    @Test public void highStakesOnStopsEveryAutomaticSwitchEvenForAWhitelistedModel() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("diag-high-stakes").toPath());
        FakeLlmClient main = quotaAlways();
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("不该被问到");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s, new ToolRegistry());
        List<String> switches = new ArrayList<String>();
        wireChain(loop, switches, backup, backup);
        loop.setTaskRouting(true, 3, "backup-model", true);   // 白名单里有备用模型，但本机任务按高风险处理

        loop.runUserTurn("干活");

        assertEquals("高风险：白名单里的模型也不自动切换", java.util.Collections.<String>emptyList(), switches);
        assertEquals(0, backup.requests.size());
        assertNull(s.modelOverride);
        assertEquals("到头还是报原来那句可读的话", java.util.Collections.singletonList(ERROR_SWITCH_ON), ui.errors);
        assertEquals("链上两个候选各记一行拒绝", 2, deniedLines());
        int highStakesLines = 0;
        for (String candidate : DiagnosticLog.tail(500))
            if (candidate.contains("model-task-routing-denied") && candidate.contains("reason=high_stakes")) highStakesLines++;
        assertEquals(2, highStakesLines);
        assertTrue(loop.handoffLedger().snapshot().entries().isEmpty());
        assertTrue("/handoff 如实显示开关", handoffText(loop).contains("model.taskRouting.highStakes = true"));
    }

    @Test public void switchingRebuildsTheRequestWithoutReplayingTheFinishedWriteTool() throws Exception {
        WriteCounter write = new WriteCounter();
        ToolRegistry registry = new ToolRegistry();
        registry.register(write);
        FakeLlmClient main = new FakeLlmClient();
        ToolCall call = new ToolCall();
        call.id = "call_write_1";
        call.name = "Write";
        call.arguments = "{\"path\":\"out.txt\"}";
        main.addTurnWithTools(new ArrayList<ToolCall>(java.util.Collections.singletonList(call)), null);
        main.addTurnThrow(QUOTA);            // 写完之后的下一次请求额度不足
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s, registry);
        List<String> switches = new ArrayList<String>();
        wireChain(loop, switches, backup, backup);
        loop.setTaskRouting(true, 3, "backup-model", false);

        loop.runUserTurn("写个文件");

        assertEquals("写工具实际只执行了一次", 1, write.executions.get());
        assertEquals(java.util.Arrays.asList("backup-model"), switches);
        assertEquals("换过去之后整请求重发一次", 1, backup.requests.size());

        List<Message> sentToBackup = backup.requests.get(0).messages;
        Message sentCall = null, sentResult = null;
        for (Message m : sentToBackup) {
            if (m.toolCalls != null && !m.toolCalls.isEmpty() && "call_write_1".equals(m.toolCalls.get(0).id)) sentCall = m;
            if ("call_write_1".equals(m.toolCallId)) sentResult = m;
        }
        assertNotNull("重建的请求里保留那条已完成的写工具调用", sentCall);
        assertEquals("Write", sentCall.toolCalls.get(0).name);
        assertEquals(call.arguments, sentCall.toolCalls.get(0).arguments);
        assertNotNull("重建的请求里保留它的 tool_result", sentResult);
        assertEquals("Write", sentResult.name);

        int inHistory = 0;
        for (Message m : loop.messages()) if ("call_write_1".equals(m.toolCallId)) inHistory++;
        assertEquals("历史里这条写调用的结果只有一份", 1, inHistory);
        assertTrue(hasNote(loop, "备用模型完成"));
    }

    private static boolean hasNote(AgentLoop loop, String fragment) {
        for (Message m : loop.messages())
            if (m.content != null && m.content.contains(fragment)) return true;
        return false;
    }
}
