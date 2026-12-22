package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.Tool;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * P1-1（2026-12-22 审查返工）：动作账本的状态只往前走。{@code markNotSent} 不再把已经带着派发 / 回执证据的记录改回 NOT_SENT；
 * 工具在写前预检就拒绝的那一次，经生产装配的 {@code ToolExecutor}（{@code RecoverySupport.afterToolExecution}）落成 NOT_SENT，
 * 可能已发出的失败停在 UNKNOWN。
 */
public class ActionLedgerMonotonicTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();
    private int loopsBuilt;

    @After public void tearDown() {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
    }

    private static Map<String, String> attrs(String... pairs) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (int i = 0; i < pairs.length; i += 2) out.put(pairs[i], pairs[i + 1]);
        return out;
    }

    private ActionLedger ledger(String name) throws Exception {
        return new ActionLedger(tmp.newFolder(name).toPath(), "sess-" + name, true, null);
    }

    private ActionEvent latest(ActionLedger ledger, ActionEvent ev) throws Exception {
        return ledger.latest(ev.getSessionId(), ev.getActionId());
    }

    @Test public void markNotSentRefusesToDowngradeRecordsThatAlreadyCarryDispatchOrReceiptEvidence() throws Exception {
        ActionLedger ledger = ledger("mono");
        String sid = "sess-mono";

        // 1) 在途占位：执行前 markDispatched 写下的 UNKNOWN + dispatched=true。一句 markNotSent 不能把它改口成「没发出」
        ActionEvent inflight = ledger.recordIntent(sid, "t", "call-inflight", 1L, "g", "BrowserAction", "#a", false, false);
        ledger.markDispatched(inflight.getActionId(), false);
        assertEquals(ActionStatus.UNKNOWN, latest(ledger, inflight).getStatus());
        int written = ledger.eventsForSession(sid).size();
        ActionEvent refused = ledger.markNotSent(inflight.getActionId(), "看着像是没发出", null);
        assertEquals("UNKNOWN（在途）不许改回 NOT_SENT", ActionStatus.UNKNOWN, latest(ledger, inflight).getStatus());
        assertEquals("被拒绝时不追加事件", written, ledger.eventsForSession(sid).size());
        assertEquals("被拒绝时原样交回已有的那一条", latest(ledger, inflight).getEventId(), refused.getEventId());

        // 2) 回执丢失的 UNKNOWN：超时 / 断连 / 写后失败都不等于未发送
        ActionEvent lost = ledger.recordIntent(sid, "t", "call-lost", 1L, "g", "BrowserAction", "#b", false, false);
        ledger.markDispatched(lost.getActionId(), false);
        ledger.recordReceiptLost(lost.getActionId(), "文字没有写进");
        ledger.markNotSent(lost.getActionId(), "报错里写着未执行", null);
        assertEquals(ActionStatus.UNKNOWN, latest(ledger, lost).getStatus());
        assertEquals("receipt_lost", latest(ledger, lost).getAttributes().get("deliveryEvidence"));

        // 3) OBSERVED：回执都观察到了，更不能倒退
        ActionEvent observed = ledger.recordIntent(sid, "t", "call-observed", 1L, "g", "BrowserAction", "#c", false, false);
        ledger.recordReceiptObserved(observed.getActionId(), "工具正常回执", false);
        ledger.markNotSent(observed.getActionId(), "改口", null);
        assertEquals(ActionStatus.OBSERVED, latest(ledger, observed).getStatus());

        // 4) 状态还是 NOT_SENT、但属性里已经记了 dispatched=true：同样拒绝
        ActionEvent dispatched = ledger.recordIntent(sid, "t", "call-dispatched", 1L, "g", "BrowserAction", "#d", false, false);
        ledger.appendTransition(dispatched.getActionId(), ActionStatus.NOT_SENT, null, null, "已交给执行器",
                attrs("dispatched", "true"), false);
        ledger.markNotSent(dispatched.getActionId(), "改口", null);
        assertEquals("还没被改写", ActionStatus.NOT_SENT, latest(ledger, dispatched).getStatus());
        assertEquals("已交给执行器", latest(ledger, dispatched).getSummary());

        // 5) VERIFIED：原本就拒绝
        ActionEvent verified = ledger.recordIntent(sid, "t", "call-verified", 1L, "g", "BrowserAction", "#e", false, false);
        ledger.recordVerified(verified.getActionId(), "TKT-1", "dig", "票据已核实");
        ledger.markNotSent(verified.getActionId(), "改口", null);
        assertEquals(ActionStatus.VERIFIED, latest(ledger, verified).getStatus());

        // 6) 对照：只预记了意图、没交给执行器的，markNotSent 照旧（给意图补一句原因）
        ActionEvent intent = ledger.recordIntent(sid, "t", "call-intent", 1L, "g", "BrowserAction", "#f", false, false);
        ActionEvent annotated = ledger.markNotSent(intent.getActionId(), "投递前取消", null);
        assertEquals(ActionStatus.NOT_SENT, annotated.getStatus());
        assertEquals("投递前取消", latest(ledger, intent).getSummary());
    }

    /** 照给定的结果回的写工具（非只读）：账本的两个挂载点都为它跑一遍 */
    private static final class ScriptedWrite implements Tool {
        private final ToolResult result;
        ScriptedWrite(ToolResult result) { this.result = result; }
        @Override public String name() { return "ScriptedWrite"; }
        @Override public String description() { return "测试用：照给定的结果回"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) { return result; }
    }

    private AgentLoop loopFor(ToolResult result) throws Exception {
        Path root = tmp.newFolder("ws-" + (++loopsBuilt)).toPath();
        Workspace ws = new Workspace(root.toString());
        ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ScriptedWrite(result));
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, ws, Session.create(ws.workDir(), "fake"));
        loops.add(loop);
        return loop;
    }

    /** 这一轮调用在账本里的最新一条（按 toolCallId 找） */
    private static ActionEvent recordOf(AgentLoop loop, String callId) throws Exception {
        for (ActionEvent e : loop.actionLedger().latestByActionId(loop.session().id).values())
            if (callId.equals(e.getAttributes().get("toolCallId"))) return e;
        throw new AssertionError("账本里没有这次调用: " + callId);
    }

    @Test public void preflightRefusalSettlesTheInFlightRecordWhileAPossiblyDispatchedFailureStaysUnknown() throws Exception {
        // 写前预检拒绝（结果自带 noSideEffect）：在途占位落成 NOT_SENT，派发标记随之撤掉
        AgentLoop refusedLoop = loopFor(ToolResult.errorWithoutSideEffects("危险动作未执行：在 http://oa/ 点击「删除」"));
        ToolResult refused = P0LedgerToolRun.run(refusedLoop, "call-preflight", "ScriptedWrite", new JsonObject());
        assertFalse(refused.ok);
        ActionEvent notSent = recordOf(refusedLoop, "call-preflight");
        assertEquals(ActionStatus.NOT_SENT, notSent.getStatus());
        assertEquals("false", notSent.getAttributes().get("dispatched"));
        assertEquals("tool_preflight_refused", notSent.getAttributes().get("deliveryEvidence"));

        // 已发出之后的失败（报错文字里带「未执行」也一样）：没有 noSideEffect 就是 UNKNOWN，之后谁来 markNotSent 都不改口
        AgentLoop failedLoop = loopFor(ToolResult.error("文字没有写进这块可编辑区域（回读是空的）；只试了一次，没有重试"));
        ToolResult failed = P0LedgerToolRun.run(failedLoop, "call-dispatched", "ScriptedWrite", new JsonObject());
        assertFalse(failed.ok);
        ActionEvent unknown = recordOf(failedLoop, "call-dispatched");
        assertEquals(ActionStatus.UNKNOWN, unknown.getStatus());
        assertEquals("receipt_lost", unknown.getAttributes().get("deliveryEvidence"));
        failedLoop.actionLedger().markNotSent(unknown.getActionId(), "报错里写着没有重试", null);
        assertEquals(ActionStatus.UNKNOWN, recordOf(failedLoop, "call-dispatched").getStatus());

        // 工具交不回结果（execute 回了 null，执行器把它包成失败结果）：没有 noSideEffect 就是 UNKNOWN
        AgentLoop lostLoop = loopFor(null);
        ToolResult noResult = P0LedgerToolRun.run(lostLoop, "call-null", "ScriptedWrite", new JsonObject());
        assertNotNull(noResult);
        assertFalse(noResult.ok);
        assertFalse(noResult.noSideEffect);
        assertEquals(ActionStatus.UNKNOWN, recordOf(lostLoop, "call-null").getStatus());

        // 结果不带 noSideEffect 时，写前拒绝的那条入口什么都不动：在途占位原样留着，不会被当成没发出
        ActionLedger ledger = lostLoop.actionLedger();
        ActionEvent inFlight = recordOf(lostLoop, "call-null");
        ActionEvent untouched = ledger.resolvePreflightRefusal(inFlight.getActionId(), ToolResult.error("可能已发出"));
        assertEquals(ActionStatus.UNKNOWN, untouched.getStatus());
        assertEquals("在途记录的事件原样交回", inFlight.getEventId(), untouched.getEventId());
        ActionEvent withoutResult = ledger.resolvePreflightRefusal(inFlight.getActionId(), null);
        assertEquals("没有工具结果同样什么都不动", inFlight.getEventId(), withoutResult.getEventId());
    }
}
