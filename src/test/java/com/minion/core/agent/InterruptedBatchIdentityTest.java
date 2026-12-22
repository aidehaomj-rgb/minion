package com.minion.core.agent;

import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArgumentPreprocess;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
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
import java.util.List;

import static org.junit.Assert.*;

/**
 * P1-3 回归（2026-12-22 审查返工）：中断批次的组号（reportGroup）要认得出是哪一批工具调用。
 * 用户回「继续」不推进修订号，第二次无回执中断的工具调用换了，组号不能再和第一批相同——
 * 否则新事件落进已汇报的旧组，下一轮模型请求的宿主事实块按水位一过滤就整批消失。
 * 路径和生产一样：Esc 中断 → scrubHalfTurn（清洗前捕获现场）→ 下一轮请求尾部的宿主事实块 → 发出后推进水位。
 */
public class InterruptedBatchIdentityTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();

    @After public void tearDown() {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
    }

    private AgentLoop newLoop(String folder) throws Exception {
        Path root = tmp.newFolder(folder).toPath();
        Workspace ws = new Workspace(root.toString());
        ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), new ToolRegistry(), new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, ws, Session.create(ws.workDir(), "fake"));
        loops.add(loop);
        return loop;
    }

    private static ToolCall call(String id, String name, String args) {
        ToolCall c = new ToolCall();
        c.id = id; c.name = name; c.arguments = args;
        return c;
    }

    /** 半轮：assistant 声明了这些工具调用，结果一个都没回来 */
    private static Message unreceipted(String taskId, ToolCall... calls) {
        Message half = new Message();
        half.role = Message.Role.ASSISTANT;
        half.taskId = taskId;
        half.toolCalls = Arrays.asList(calls);
        return half;
    }

    /** 下一轮模型请求尾部会拼进去的宿主事实块（AgentLoop 走的就是这两个入口） */
    private static String hostFactsOf(AgentLoop loop) {
        StringBuilder dynamicControl = new StringBuilder();
        loop.p0Recovery.appendHostFactsControl(dynamicControl);
        return dynamicControl.toString();
    }

    private static ActionEvent latestForToolCall(ActionLedger ledger, String sessionId, String callId) throws Exception {
        ActionEvent found = null;
        for (ActionEvent e : ledger.eventsForSession(sessionId))
            if (callId.equals(e.getAttributes().get("toolCallId"))) found = ledger.latest(sessionId, e.getActionId());
        return found;
    }

    /** 一个会改东西的工具（非只读，所以走账本的执行前预记） */
    private static final Tool WRITE_TOOL = new Tool() {
        @Override public String name() { return "Bash"; }
        @Override public String description() { return "测试用"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) { throw new IllegalStateException("用例里不真的执行"); }
    };

    /** 工具开始执行之前宿主做的事：预记意图、标派发（生产入口 RecoverySupport.beforeToolExecution） */
    private static void dispatched(AgentLoop loop, ToolCall call) {
        JsonObject args;
        try { args = new JsonParser().parseString(call.arguments).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError(notJson); }
        String actionId = RecoverySupport.beforeToolExecution(loop, WRITE_TOOL, call, args, null);
        assertNotNull("执行前的预记要落进账本", actionId);
    }

    @Test public void aSecondUnreceiptedInterruptAtTheSameRevisionIsInjectedWithItsOwnActions() throws Exception {
        AgentLoop loop = newLoop("ws-same-revision");
        String sid = loop.session().id, taskId = loop.session().taskState.id;
        long revision = loop.session().taskState.revision();
        ActionLedger ledger = loop.actionLedger();

        // 第一次：两个写调用已经派发、一个结果都没到，用户按 Esc
        ToolCall firstCall1 = call("a-1", "Bash", "{\"command\":\"curl -X POST /oa/submit -d id=1\"}");
        ToolCall firstCall2 = call("a-2", "Bash", "{\"command\":\"curl -X POST /oa/submit -d id=2\"}");
        dispatched(loop, firstCall1);
        dispatched(loop, firstCall2);
        loop.session().messages.add(unreceipted(taskId, firstCall1, firstCall2));
        loop.interrupt();
        loop.scrubHalfTurn();
        ActionEvent first1 = latestForToolCall(ledger, sid, "a-1"), first2 = latestForToolCall(ledger, sid, "a-2");
        assertNotNull(first1); assertNotNull(first2);
        assertEquals(ActionStatus.UNKNOWN, first1.getStatus());
        String firstBlock = hostFactsOf(loop);
        assertTrue(firstBlock, firstBlock.contains("<minion_host_facts>"));
        assertTrue(firstBlock, firstBlock.contains(first1.getActionId()) && firstBlock.contains(first2.getActionId()));
        loop.p0Recovery.markHostFactsSent();   // 请求发出去了：水位记下这一批已汇报
        assertEquals("第一批汇报过就不再注入", "", hostFactsOf(loop));

        // 用户回「继续」：TaskState 的白名单，修订号不变
        loop.session().taskState.addGuidance("继续");
        assertEquals(revision, loop.session().taskState.revision());

        // 第二次：模型换了两个新的写调用，派发之后又是一个结果都没到就按 Esc
        ToolCall secondCall1 = call("b-1", "Bash", "{\"command\":\"curl -X POST /oa/submit -d id=3\"}");
        ToolCall secondCall2 = call("b-2", "Bash", "{\"command\":\"curl -X POST /oa/approve -d id=4\"}");
        dispatched(loop, secondCall1);
        dispatched(loop, secondCall2);
        loop.session().messages.add(unreceipted(taskId, secondCall1, secondCall2));
        loop.interrupt();
        loop.scrubHalfTurn();
        ActionEvent second1 = latestForToolCall(ledger, sid, "b-1"), second2 = latestForToolCall(ledger, sid, "b-2");
        assertNotNull(second1); assertNotNull(second2);
        assertEquals(ActionStatus.UNKNOWN, second1.getStatus());
        assertEquals(ActionStatus.UNKNOWN, second2.getStatus());
        String secondBlock = hostFactsOf(loop);
        assertTrue("同一修订号下的第二批未知副作用必须告诉模型: [" + secondBlock + "]",
                secondBlock.contains("<minion_host_facts>") && secondBlock.contains(second1.getActionId())
                        && secondBlock.contains(second2.getActionId()));
        assertNotEquals("工具调用换了一批，组号就得换", first1.getAttributes().get("reportGroup"),
                second1.getAttributes().get("reportGroup"));
        assertFalse("第一批已经汇报过，不跟着重灌", secondBlock.contains(first1.getActionId()));

        loop.p0Recovery.markHostFactsSent();
        assertEquals("", hostFactsOf(loop));
    }

    @Test public void rescanningTheSamePhysicalBatchWritesNoSecondBatchAndInjectsOnce() throws Exception {
        AgentLoop loop = newLoop("ws-rescan");
        String sid = loop.session().id, taskId = loop.session().taskState.id;
        long revision = loop.session().taskState.revision();
        ActionLedger ledger = loop.actionLedger();

        // 半轮里 c-1 的回执到了、c-2 的没到：清洗前扫一次
        ToolCall call1 = call("c-1", "Bash", "{\"command\":\"curl -X POST /oa/ping\"}"), call2 = call("c-2", "Bash", "{\"command\":\"curl -X POST /oa/submit\"}");
        dispatched(loop, call1);
        dispatched(loop, call2);
        Message half = unreceipted(taskId, call1, call2);
        Message receipt = Message.toolResult("c-1", "Bash", "pong", true);
        loop.session().messages.add(half);
        loop.session().messages.add(receipt);
        loop.interrupt();
        loop.scrubHalfTurn();
        ActionEvent observed = latestForToolCall(ledger, sid, "c-1"), lost = latestForToolCall(ledger, sid, "c-2");
        assertNotNull(observed); assertNotNull(lost);
        assertEquals(ActionStatus.OBSERVED, observed.getStatus());
        assertEquals(ActionStatus.UNKNOWN, lost.getStatus());
        int events = ledger.eventsForSession(sid).size();
        String group = lost.getAttributes().get("reportGroup");
        String block = hostFactsOf(loop);
        assertTrue(block, block.contains(lost.getActionId()));

        // 同一批（同样的半轮消息、同样的回执）再扫一遍：不生成第二个批次、不追加事件、组号不变
        List<ActionEvent> again = ledger.captureInterruptedBatch(sid, revision, taskId, loop.p0Recovery.grantRef(),
                Arrays.asList(half, receipt), loop.p0Recovery.runningProcessProvider());
        assertTrue("重复扫描不写新事件: " + again, again.isEmpty());
        assertEquals(events, ledger.eventsForSession(sid).size());
        assertEquals(group, ledger.latest(sid, lost.getActionId()).getAttributes().get("reportGroup"));

        // 汇报过之后（哪怕再扫一遍）也不再注入
        loop.p0Recovery.markHostFactsSent();
        assertTrue(ledger.captureInterruptedBatch(sid, revision, taskId, loop.p0Recovery.grantRef(),
                Arrays.asList(half, receipt), loop.p0Recovery.runningProcessProvider()).isEmpty());
        assertEquals("", hostFactsOf(loop));
    }

    private static final Tool TYPED_WRITE_TOOL = new Tool() {
        @Override public String name() { return "Bash"; }
        @Override public String description() { return "带类型参数的测试写工具"; }
        @Override public JsonObject schema() {
            JsonObject props = new JsonObject();
            JsonObject timeout = new JsonObject(); timeout.addProperty("type", "integer"); props.add("timeout", timeout);
            JsonObject background = new JsonObject(); background.addProperty("type", "boolean"); props.add("background", background);
            JsonObject schema = new JsonObject(); schema.addProperty("type", "object"); schema.add("properties", props);
            return schema;
        }
        @Override public ToolResult execute(JsonObject args) { throw new IllegalStateException("用例里不真的执行"); }
    };

    private static Message typedHalf(String taskId, ToolCall... calls) {
        Message m = Message.assistant(null);
        m.taskId = taskId;
        m.toolCalls = Arrays.asList(calls);
        return m;
    }

    @Test public void preprocessedStringParamsDispatchedIntentKeepsUnknownIdentityAndEntersHostFacts() throws Exception {
        AgentLoop loop = newLoop("ws-preprocessed-digest");
        String sid = loop.session.id;
        ActionLedger ledger = loop.actionLedger();
        ToolCall c = call("call_0", "Bash", "{\"command\":\"curl -X POST /oa/submit -d a=1\",\"timeout\":\"60000\",\"background\":\"false\"}");
        Message half = typedHalf(loop.session.taskState.id, c);
        loop.session.messages.add(half);

        JsonObject rawArgs = new JsonParser().parseString(c.arguments).getAsJsonObject();
        JsonObject preprocessed = ToolArgumentPreprocess.apply(TYPED_WRITE_TOOL, rawArgs, true);
        assertTrue("预处理必须把字符串 timeout 转成数字以复现生产场景", preprocessed.get("timeout").getAsJsonPrimitive().isNumber());
        String intentActionId = RecoverySupport.beforeToolExecution(loop, TYPED_WRITE_TOOL, c, preprocessed, null);
        assertNotNull(intentActionId);
        assertEquals(ActionStatus.UNKNOWN, ledger.latest(sid, intentActionId).getStatus());
        int eventsBeforeCapture = ledger.eventsForSession(sid).size();
        // 账本中随后再出现一条同 toolCallId（call_0）但属另一轮 assistant 的记录，复现跨轮复用 ID 现场，
        // 此时仅按 toolCallId 粗映射（actionByCallId）无法认领当前 intent，必须靠原始参数摘要或精确 turnKey 认领。
        ledger.recordIntentWithId(sid, "other-turn-action-for-call0", loop.session.taskState.revision(), "g", "Bash",
                "{\"command\":\"curl -X POST /oa/other\"}", false, false, "call_0", "assistant:other-turn");

        loop.interrupt();
        loop.scrubHalfTurn();

        ActionEvent latest = ledger.latest(sid, intentActionId);
        assertEquals("已派发未回执的原 intent 必须保持 UNKNOWN", ActionStatus.UNKNOWN, latest.getStatus());
        assertEquals("捕获必须把状态推进到原 actionId 的 DISPATCHED_NO_RECEIPT 而非另造 actionId",
                "DISPATCHED_NO_RECEIPT", latest.getAttributes().get("reasonCode"));
        boolean wroteNotSent = false;
        for (ActionEvent e : ledger.eventsForSession(sid)) {
            if ("DECLARED_NO_EXECUTION_EVIDENCE".equals(e.getAttributes().get("reasonCode"))
                    || ("interrupted_batch".equals(e.getAttributes().get("batchKind")) && e.getStatus() == ActionStatus.NOT_SENT)) {
                wroteNotSent = true;
            }
        }
        assertFalse("不得为已派发动作写出一条新的 not_sent 中断事件", wroteNotSent);
        assertTrue(ledger.eventsForSession(sid).size() > eventsBeforeCapture);
        String block = hostFactsOf(loop);
        assertTrue("宿主事实必须展示真实已派发 actionId: " + block, block.contains(intentActionId));
        assertFalse("宿主事实里不得把这次已派发动作显示成 not_sent: " + block, block.contains("not_sent"));
    }

    @Test public void twoUndispatchedBatchesAtSameRevisionGetDistinctActionIdsInHostFacts() throws Exception {
        AgentLoop loop = newLoop("ws-two-undispatched-call0");
        String sid = loop.session.id, taskId = loop.session.taskState.id;

        ToolCall c1 = call("call_0", "Bash", "{\"command\":\"write-A\"}");
        loop.session.messages.add(typedHalf(taskId, c1));
        loop.interrupt();
        loop.scrubHalfTurn();

        ToolCall c2 = call("call_0", "Bash", "{\"command\":\"write-B\"}");
        loop.session.messages.add(typedHalf(taskId, c2));
        loop.interrupt();
        loop.scrubHalfTurn();

        java.util.Map<String, ActionEvent> latestMap = ledgerLatestByActionId(loop, sid);
        assertEquals("同 revision 两批不同 assistant 的未派发 call_0 必须得到 2 个不同 actionId", 2, latestMap.size());
        String block = hostFactsOf(loop);
        assertTrue("两批宿主事实都应保留 write-A 与 write-B: " + block, block.contains("write-A") && block.contains("write-B"));
    }

    private static java.util.Map<String, ActionEvent> ledgerLatestByActionId(AgentLoop loop, String sid) throws Exception {
        return loop.actionLedger().store().latestByActionId(sid, -1L);
    }

    @Test public void legacyCandidateWithoutTurnIdAttributeDoesNotThrowNpe() throws Exception {
        AgentLoop loop = newLoop("ws-legacy-no-turnid");
        String sid = loop.session.id, taskId = loop.session.taskState.id;
        long revision = loop.session.taskState.revision();
        ActionLedger ledger = loop.actionLedger();

        ToolCall legacyCall = call("", "Bash", "{\"command\":\"curl -X POST /oa/legacy\"}");
        String legacyCandidateId = ActionLedger.actionIdFor(sid, taskId, "idx-1");
        ActionEvent old = ledger.recordIntentWithId(sid, legacyCandidateId, revision, loop.p0Recovery.grantRef(),
                "Bash", "{\"command\":\"curl -X POST /oa/legacy\"}", false, false, null, null);
        assertNotNull(old);
        assertFalse(old.getAttributes().containsKey("turnId"));

        Message half = unreceipted(taskId, legacyCall);
        loop.session.messages.add(half);
        List<ActionEvent> captured = ledger.captureInterruptedBatch(sid, revision, taskId,
                loop.p0Recovery.grantRef(), Arrays.asList(half), loop.p0Recovery.runningProcessProvider());
        assertNotNull(captured);
        assertNotNull(ledger.latest(sid, legacyCandidateId));
    }
}
