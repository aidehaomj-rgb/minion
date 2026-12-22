package com.minion.core.agent;

import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** A2：Esc 中断 → scrubHalfTurn 前捕获 → wire 合法 → 宿主事实注入 → 重启与防重复注入水位。 */
public class RecoveryHalfTurnInjectionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();

    @After public void tearDown() {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
    }

    private AgentLoop newLoop(Path root, FakeLlmClient llm) {
        Workspace ws = new Workspace(root.toString());
        ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")),
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, ws, Session.create(ws.workDir(), "fake"));
        loops.add(loop);
        return loop;
    }

    private static ToolCall call(String id, String name, String args) {
        ToolCall c = new ToolCall();
        c.id = id; c.name = name; c.arguments = args;
        return c;
    }

    @Test public void escInterruptCapturesThreeToolStatesAndInjectsOnceWithValidWire() throws Exception {
        Path root = tmp.newFolder("ws-half").toPath();
        Path sessionsDir = tmp.newFolder("sessions-half").toPath();
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = newLoop(root, llm);
        SessionStore store = new SessionStore(sessionsDir);
        loop.setSessionStore(store);
        loop.p0Recovery.setRunningProcessProvider(new ActionLedger.RunningProcessProvider() {
            @Override public List<String> runningProcessHandles() {
                return Arrays.asList("pid=4321 runId=job-77 (long-export)", "pid=9001 runId=job-88");
            }
        });

        String sessionId = loop.session().id;
        String taskId = loop.session().taskState.id;
        long rev = loop.session().taskState.revision();
        ActionLedger ledger = loop.actionLedger();

        // 前一轮完整正常 assistant（含 reasoningContent），校验清洗与注入都不破坏它
        Message user1 = Message.user("先问个好"); user1.userAuthored = true;
        Message prevAssistant = Message.user("占位");
        prevAssistant.role = Message.Role.ASSISTANT;
        prevAssistant.content = "你好，准备就绪";
        prevAssistant.reasoningContent = "prior-reasoning-must-stay";
        loop.session().messages.add(user1);
        loop.session().messages.add(prevAssistant);

        // 预记意图：tc-1 与 tc-2 已派发（tc-2 回执丢失），tc-3 仅在 assistant 中声明
        ActionEvent intent1 = ledger.recordIntent(sessionId, taskId, "tc-1", rev, loop.p0Recovery.grantRef(),
                "form_submit", "{\"form\":\"A\",\"password\":\"s3cr3t-A\"}", false, false);
        assertNotNull(intent1);
        ledger.markDispatched(intent1.getActionId());
        ActionEvent intent2 = ledger.recordIntent(sessionId, taskId, "tc-2", rev, loop.p0Recovery.grantRef(),
                "form_submit", "{\"form\":\"B\"}", false, false);
        assertNotNull(intent2);
        ledger.markDispatched(intent2.getActionId());

        Message half = new Message();
        half.role = Message.Role.ASSISTANT;
        half.content = null;
        half.reasoningContent = "half-turn-reasoning";
        half.taskId = taskId;
        half.toolCalls = Arrays.asList(
                call("tc-1", "form_submit", "{\"form\":\"A\"}"),
                call("tc-2", "form_submit", "{\"form\":\"B\"}"),
                call("tc-3", "form_submit", "{\"form\":\"C\"}"));
        Message okResult = Message.toolResult("tc-1", "form_submit",
                "{\"ticket\":\"T-100\",\"password\":\"topsecretvalue\"}", true);
        loop.session().messages.add(half);
        loop.session().messages.add(okResult);
        store.save(loop.session());

        // Esc 中断 → 中断收尾清洗（走生产钩子）
        loop.interrupt();
        loop.scrubHalfTurn();

        // 1) wire 历史完全满足 API 400 防护规则，前一条 assistant 的 reasoningContent 原样保留
        WireValidator.assertWireValid(loop.session().messages);
        assertEquals(2, loop.session().messages.size());
        assertEquals("prior-reasoning-must-stay", loop.session().messages.get(1).reasoningContent);
        assertFalse("被洗掉的半轮 reasoningContent 不得拼入保留消息",
                loop.session().messages.get(1).content.contains("half-turn-reasoning"));

        // 2) 三个 actionId 的状态各归其位；复用原 actionId 不重生成
        ActionEvent a1 = latestForToolCall(ledger, sessionId, "tc-1");
        ActionEvent a2 = latestForToolCall(ledger, sessionId, "tc-2");
        ActionEvent a3 = latestForToolCall(ledger, sessionId, "tc-3");
        assertNotNull(a1); assertNotNull(a2); assertNotNull(a3);
        assertEquals(ActionStatus.OBSERVED, a1.getStatus());
        assertEquals(ActionStatus.UNKNOWN, a2.getStatus());
        assertEquals(ActionStatus.NOT_SENT, a3.getStatus());
        assertEquals(intent1.getActionId(), a1.getActionId());
        assertEquals(intent2.getActionId(), a2.getActionId());
        assertTrue(a1.getReceiptDigest().length() == 64);
        assertTrue(a1.getSummary().contains("T-100"));
        assertFalse("密码必须脱敏", a1.getSummary().contains("topsecretvalue"));
        assertTrue(a1.getSummary().contains("<redacted>"));

        // 3) 构造请求时注入一次，三段清晰且可断言；commitNow=false 时不推进水位（未发出不丢提示）
        List<Message> request = new ArrayList<Message>(loop.session().messages);
        RecoverySupport.HostFacts pending = RecoverySupport.injectHostFacts(ledger, sessionId, request,
                rev, loop.p0Recovery.grantRef(), true, false);
        assertFalse(pending.text.isEmpty());
        assertTrue(pending.text.contains("<minion_host_facts>"));
        assertTrue(pending.text.contains("已确认结果摘要"));
        assertTrue(pending.text.contains("未知副作用清单"));
        assertTrue(pending.text.contains("仍在运行进程句柄列表"));
        assertTrue(pending.text.contains(a1.getActionId()));
        assertTrue(pending.text.contains(a2.getActionId()));
        assertTrue(pending.text.contains(a3.getActionId()));
        assertTrue(pending.text.contains("pid=4321 runId=job-77"));
        assertTrue(pending.text.contains("pid=9001 runId=job-88"));
        assertTrue(pending.text.contains("不得盲目重放非幂等操作，先只读核对票据/实际状态"));
        assertFalse(pending.text.contains("topsecretvalue"));
        assertEquals("注入只改请求副本，不改会话原消息", "先问个好", request.get(0).content);
        assertFalse(loop.session().messages.get(0).content.contains("minion_host_facts"));
        WireValidator.assertWireValid(request);

        // 未 commit 前仍算未汇报（模拟构造了请求但未发出）
        assertTrue(RecoverySupport.buildHostFacts(ledger, sessionId, rev, loop.p0Recovery.grantRef(), true)
                .text.contains("<minion_host_facts>"));
        // commit 后不再重复注入；重启（新建 ActionLedger）后水位仍在
        RecoverySupport.markHostFactsReported(ledger, pending);
        ActionLedger restartedLedger = new ActionLedger(ledger.filePath(), sessionId);
        assertEquals("", RecoverySupport.buildHostFacts(restartedLedger, sessionId, rev,
                loop.p0Recovery.grantRef(), true).text);

        // 4) 授权或修订变化时写明「授权已变更，禁止自动重发」
        ActionEvent lateBatch = ledger.appendTransition(a2.getActionId(), ActionStatus.UNKNOWN, null, null,
                "新一批未确认事实", Collections.singletonMap("reportGroup", "manual-batch-2"), true);
        assertNotNull(lateBatch);
        RecoverySupport.HostFacts fenced = RecoverySupport.buildHostFacts(restartedLedger, sessionId,
                rev + 1, loop.p0Recovery.grantRef(), false);
        assertTrue(fenced.text.contains("授权已变更，禁止自动重发"));
    }

    private static ActionEvent latestForToolCall(ActionLedger ledger, String sessionId, String callId) throws Exception {
        ActionEvent found = null;
        for (ActionEvent e : ledger.eventsForSession(sessionId)) {
            if (callId.equals(e.getAttributes().get("toolCallId"))) {
                ActionEvent latest = ledger.latest(sessionId, e.getActionId());
                if (latest != null) found = latest;
            }
        }
        return found;
    }

    private static ActionEvent latestOf(ActionLedger ledger, String sessionId, String actionId) throws Exception {
        return ledger.latest(sessionId, actionId);
    }

    @Test public void restartBeforeInjectionStillInjectsOnceAndReliabilityBridgeClearsUncertain() throws Exception {
        Path root = tmp.newFolder("ws-restart").toPath();
        Path sessionsDir = tmp.newFolder("sessions-restart").toPath();
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = newLoop(root, llm);
        SessionStore store = new SessionStore(sessionsDir);
        loop.setSessionStore(store);
        String sid = loop.session().id;
        String taskId = loop.session().taskState.id;
        long rev = loop.session().taskState.revision();

        Message am = new Message();
        am.role = Message.Role.ASSISTANT;
        am.taskId = taskId;
        am.toolCalls = Collections.singletonList(call("rc-1", "form_submit", "{\"x\":1}"));
        loop.session().messages.add(am);
        store.save(loop.session());

        // ReliabilityService 有一条不确定未决步骤（如崩溃前 started/uncertain）
        com.google.gson.JsonObject stepArgs = new com.google.gson.JsonObject();
        stepArgs.addProperty("x", 1);
        loop.reliability().start(taskId, "root", "form_submit", stepArgs, true);
        assertEquals(1, loop.reliability().unresolved(taskId).size());

        loop.scrubHalfTurn(); // 生产钩子捕获未汇报事实，但尚未注入给模型
        ActionEvent captured = latestForToolCall(loop.actionLedger(), sid, "rc-1");
        assertNotNull(captured);

        // 模拟进程重启：新 AgentLoop 加载磁盘上的 Session，ledger 用同一目录新实例
        Session saved = store.load(sid);
        AgentLoop loop2 = newLoop(root, new FakeLlmClient());
        loop2.setSessionStore(new SessionStore(sessionsDir));
        loop2.restoreSession(saved);
        WireValidator.assertWireValid(loop2.session().messages);

        ActionLedger ledger2 = loop2.actionLedger();
        RecoverySupport.HostFacts hf = RecoverySupport.buildHostFacts(ledger2, sid, rev, "same-grant", true);
        assertTrue("重启后未汇报事实仍能注入", hf.text.contains(captured.getActionId()));

        // 模拟已恢复核验通过（A3 结果走 reportable 事件进入注入链），并触发 ReliabilityService 桥接
        ledger2.recordVerified(captured.getActionId(), "T-rc1", "digest-rc1", "票据已核实，此前已生效");
        assertEquals("核验通过后桥接清理 ReliabilityService 未决步骤",
                0, loop2.reliability().unresolved(taskId).size());

        // 现在最新态已是 VERIFIED，应归入已确认结果摘要（含 ticketId），随后消费一次不再重复
        List<Message> req = new ArrayList<Message>(loop2.session().messages);
        RecoverySupport.HostFacts injected = RecoverySupport.injectHostFacts(ledger2, sid, req,
                rev, "same-grant", true, true);
        assertTrue(injected.text.contains("一、已确认结果摘要"));
        assertTrue(injected.text.contains("ticketId=T-rc1"));
        assertTrue(injected.text.contains(captured.getActionId()));
        assertFalse(injected.text.contains("不得盲目重放非幂等操作，先只读核对票据/实际状态）\n- actionId=" + captured.getActionId()));
        WireValidator.assertWireValid(req);

        // 再次重启也不重复注入已消费批次
        ActionLedger ledger3 = new ActionLedger(ledger2.filePath(), sid);
        assertEquals("", RecoverySupport.buildHostFacts(ledger3, sid, rev, "same-grant", true).text);
    }

    @Test public void nextRealAgentLoopTurnInjectsInDynamicControlAndAdvancesWatermarkAfterSend() throws Exception {
        Path root = tmp.newFolder("ws-real-turn").toPath();
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = newLoop(root, llm);
        loop.p0Recovery.setRunningProcessProvider(new ActionLedger.RunningProcessProvider() {
            @Override public List<String> runningProcessHandles() {
                return Collections.singletonList("pid=777 runId=bg-export");
            }
        });
        String sid = loop.session().id;
        String taskId = loop.session().taskState.id;
        long rev = loop.session().taskState.revision();

        Message am = new Message();
        am.role = Message.Role.ASSISTANT;
        am.content = null;
        am.reasoningContent = "cut-reasoning";
        am.taskId = taskId;
        am.toolCalls = Arrays.asList(
                call("real-tc-1", "Bash", "{\"command\":\"curl -X POST form\"}"),
                call("real-tc-2", "Bash", "{\"command\":\"curl -X POST form2\"}"));
        Message done = Message.toolResult("real-tc-1", "Bash", "表单已提交 ticket=T-88", true);
        loop.session().messages.add(am);
        loop.session().messages.add(done);

        loop.interrupt();
        loop.scrubHalfTurn();
        WireValidator.assertWireValid(loop.session().messages);
        ActionEvent captured = latestForToolCall(loop.actionLedger(), sid, "real-tc-1");
        assertNotNull(captured);
        assertEquals(ActionStatus.OBSERVED, captured.getStatus());

        // 清除中断标记后用 FakeLlmClient 真正跑下一轮模型请求（走 runTurn 尾部 dynamicControl + TurnRecoveryHandler）
        loop.interrupted = false;
        llm.addTurn("已核对宿主动作账本事实并给出最终说明。");
        loop.runUserTurn("基于刚才中断的现场给出说明");

        assertFalse("下一轮模型请求确实发出", llm.requests.isEmpty());
        List<Message> firstSent = llm.requests.get(0).messages;
        String body = messageTextOf(firstSent);
        assertTrue("模型实际收到的消息里包含宿主事实块", body.contains("<minion_host_facts>"));
        assertTrue(body.contains(captured.getActionId()));
        assertTrue(body.contains("pid=777 runId=bg-export"));
        assertTrue(body.contains("T-88"));
        WireValidator.assertWireValid(firstSent);
        assertTrue("TurnRecoveryHandler 在请求正常交给模型后推进水位落盘",
                RecoverySupport.buildHostFacts(loop.actionLedger(), sid, loop.p0Recovery.currentRevision(),
                        loop.p0Recovery.grantRef(), true).text.isEmpty());
    }

    private static String messageTextOf(List<Message> ms) {
        StringBuilder sb = new StringBuilder();
        for (Message m : ms) if (m != null && m.content != null) sb.append(m.content).append('\n');
        return sb.toString();
    }

    @Test public void disabledLedgerSwitchSkipsCaptureAndInjectionInAgentLoop() throws Exception {
        Path root = tmp.newFolder("ws-disabled").toPath();
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = newLoop(root, llm);
        loop.confirmGate.config().set("recovery.ledger.enabled", "false");
        Message am = new Message();
        am.role = Message.Role.ASSISTANT;
        am.toolCalls = Collections.singletonList(call("d-1", "Write", "{\"path\":\"x.txt\"}"));
        loop.session().messages.add(am);
        loop.scrubHalfTurn();
        WireValidator.assertWireValid(loop.session().messages);
        assertTrue("开关关闭时 scrubHalfTurn 不记新账本", loop.actionLedger().eventsForSession(loop.session().id).isEmpty());
        StringBuilder dyn = new StringBuilder("base");
        loop.p0Recovery.appendHostFactsControl(dyn);
        assertEquals("base", dyn.toString());
    }
}
