package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static com.minion.core.agent.ProgressFact.*;
import static org.junit.Assert.*;

/**
 * WP21 §10.6：每一次续接都答得上「哪一个新事实使这次请求可能产生不同结果」。前半是进展账本身（纯逻辑），
 * 后半在真的 AgentLoop 上看它记出来的东西进了出口记录和轨迹。
 */
public class ProgressFactTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    // ==================== 进展账 ====================

    /** 每次续接归到一个最具体的原因；优先级：用户新补充 > 新证据 > 核验器故障恢复 > Hook 新理由 > 子 Agent 返回 > 回复有变化 > 无新事实 */
    @Test public void everyContinuationIsExplainedByTheMostSpecificNewFact() {
        ProgressFact.Ledger ledger = new ProgressFact.Ledger();
        assertEquals("这一轮里第一次出现新证据（版本从 0 到 2）", NEW_EVIDENCE, ledger.record("回复甲", 2, 1, null, null));
        assertEquals("同一份回复、同一份证据：白跑", NONE, ledger.record("回复甲", 2, 1, null, null));
        assertEquals("回复本身变了", CANDIDATE_CHANGED, ledger.record("回复乙", 2, 1, null, null));
        assertEquals("用户给了补充：任务修订前进", USER_CONTEXT, ledger.record("回复甲", 2, 2, null, null));
        assertEquals("核验器临时故障的有界恢复", REVIEWER_RECOVERY, ledger.record("回复甲", 2, 2, REVIEWER_RECOVERY, null));
        assertEquals("有新证据时，新证据比恢复更具体", NEW_EVIDENCE, ledger.record("回复甲", 3, 2, REVIEWER_RECOVERY, null));
        assertEquals("Hook 给了没出现过的理由", HOOK_CONTEXT, ledger.record("回复甲", 3, 2, null, "缺单元测试"));
        assertEquals("同一个 Hook 理由再来，没有别的新事实", NONE, ledger.record("回复甲", 3, 2, null, "缺单元测试"));
        assertEquals("等到了子 Agent 返回", CHILD_PROGRESS, ledger.record("回复甲", 3, 2, CHILD_PROGRESS, null));
        assertEquals("有新证据时，新证据比子 Agent 返回更具体", NEW_EVIDENCE, ledger.record("回复甲", 4, 2, CHILD_PROGRESS, null));
        assertEquals(10, ledger.continuations());
        assertEquals(2, ledger.withoutAnyNewFact());
        assertEquals("用户新补充 1、新证据 3、核验器故障恢复 1、Hook 新理由 1、子 Agent 返回 1、回复有变化 1、无新事实 2", ledger.summary());
        assertEquals("e4/r2/c10", ledger.version());
    }

    /** 一次都没续接过：没有进展版本、没有摘要；空白差异不算回复变了；空回复按空串算 */
    @Test public void anUntouchedLedgerHasNothingToReport() {
        ProgressFact.Ledger ledger = new ProgressFact.Ledger();
        assertEquals(0, ledger.continuations());
        assertEquals(0, ledger.withoutAnyNewFact());
        assertEquals("", ledger.summary());
        assertNull(ledger.version());
        assertEquals(NONE, ledger.record("  回复  ", 0, 3, null, null));
        assertEquals("只差空白：不算回复变了", NONE, ledger.record("回复", 0, 3, null, null));
        assertEquals(NONE, ledger.record(null, 0, 3, null, null));
        assertEquals("拿不到回复原文的那一次不覆盖基线：再拿回同一份回复也不算变了", NONE, ledger.record("回复", 0, 3, null, null));
        assertEquals("无新事实 4", ledger.summary());
        assertEquals("e0/r3/c4", ledger.version());
        assertEquals(HOOK_CONTEXT, ledger.record("", 0, 3, null, "Check   again"));
        assertEquals("Hook 理由只差空白和大小写：不算新理由", NONE, ledger.record("", 0, 3, null, "check again"));
        assertEquals("换了个理由才算新的", HOOK_CONTEXT, ledger.record("", 0, 3, null, "check again!"));
    }

    // ==================== 真的 AgentLoop ====================

    private FakeLlmClient llm;
    private AgentLoop loop;
    private Path root;
    private static final String INTERIM = "阶段结果已返回。" + AgentLoop.TASK_COMPLETE_MARKER;

    @Before public void setup() {
        root = tmp.getRoot().toPath();
        llm = new FakeLlmClient();
        Workspace ws = new Workspace(root.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        registry.register(new ReadTool(ws));
        Session session = Session.create(ws.workDir(), "fake");
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                TraceRecorder.attach(new AgentUi() { }, ws, session, null), null, ws, session);
        loop.requestExecutionMode(ExecutionMode.GOAL);
    }

    @After public void cleanup() { loop.shutdown(); }

    /** 有待办没勾、回复每次都一样、也没有新证据：每一次续跑都是白跑——出口记录和轨迹里都看得见 */
    @Test public void repeatedIdenticalRepliesAreRecordedAsContinuationsWithoutAnyNewFact() throws Exception {
        for (int i = 0; i < 6; i++) llm.addTurn(INTERIM);
        loop.session().taskState.begin("完成整表", false);
        loop.session().todos.replace(Collections.singletonList(new TodoList.TodoItem("汇总整表", false)));
        loop.runUserTurn("继续执行");
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("no_progress", loop.session().taskState.pauseCode);
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals("无新事实 3", terminal.continueReasons);
        assertEquals("e0/r1/c3", terminal.progressVersion);
        JsonObject decision = terminal.summary();
        assertEquals("无新事实 3", decision.get("continue_reasons").getAsString());
        assertEquals("e0/r1/c3", decision.get("progress_version").getAsString());

        List<JsonObject> stops = trace("stop"), exits = trace("stop_decision");
        assertEquals("门禁判了四次「继续」，每次一行", 4, stops.size());
        for (int i = 0; i < 3; i++) {
            assertEquals("continue", stops.get(i).get("status").getAsString());
            assertEquals("none", stops.get(i).get("continue_reason").getAsString());
            assertEquals(0, stops.get(i).get("evidence_version").getAsLong());
        }
        assertEquals("第 4 次判定没有续跑（无进展预算用完），所以没有续接依据", "", stops.get(3).get("continue_reason").getAsString());
        assertEquals(1, exits.size());
        String text = TraceTimeline.load(root, loop.session().id).runs.get(0).events
                .get(traceLines().indexOf(stops.get(0))).summary();
        assertTrue(text, text.endsWith("续接依据 无新事实（证据版本 0）"));
    }

    /** 中间真的干了活（新证据）：那一次续跑的原因是「新证据」，不是白跑 */
    @Test public void aContinuationAfterRealWorkIsRecordedAsNewEvidence() throws Exception {
        llm.addTurn(INTERIM);
        ToolCall call = new ToolCall(); call.id = "work"; call.name = "example"; call.arguments = "{\"text\":\"核验产物\"}";
        llm.addTurnWithTools(Collections.singletonList(call), null);
        for (int i = 0; i < 4; i++) llm.addTurn(INTERIM);
        loop.session().taskState.begin("完成整表", false);
        loop.session().todos.replace(Collections.singletonList(new TodoList.TodoItem("汇总整表", false)));
        loop.runUserTurn("继续执行");
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("no_progress", loop.session().taskState.pauseCode);
        // 新证据让无进展计数重新起算：比没有新证据时多续跑了一轮（「真实进展延长」），但白跑的几次照样记成白跑
        assertEquals("新证据 1、无新事实 3", loop.terminalDecision().continueReasons);
        assertEquals("e1/r1/c4", loop.terminalDecision().progressVersion);
        List<JsonObject> stops = trace("stop");
        assertEquals("none", stops.get(0).get("continue_reason").getAsString());
        assertEquals("new_evidence", stops.get(1).get("continue_reason").getAsString());
        assertEquals(1, stops.get(1).get("evidence_version").getAsLong());
        assertEquals("none", stops.get(2).get("continue_reason").getAsString());
        assertEquals("none", stops.get(3).get("continue_reason").getAsString());
        assertEquals("", stops.get(4).get("continue_reason").getAsString());
    }

    /** 什么都没续接的一轮：出口记录里没有进展版本，续接摘要是空的 */
    @Test public void aTurnWithoutAnyContinuationCarriesNoProgressVersion() {
        llm.addTurn("最终答案：42。已完成全部核对。");
        loop.runUserTurn("计算 6×7");
        assertTrue(loop.lastTurnSucceeded());
        assertNull(loop.terminalDecision().progressVersion);
        assertEquals("", loop.terminalDecision().continueReasons);
    }

    private List<JsonObject> trace(String type) throws Exception {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject line : traceLines())
            if (type.equals(line.get("e").getAsString())) out.add(line);
        return out;
    }

    private List<JsonObject> traceLines() throws Exception {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (String line : Files.readAllLines(SessionTrace.file(root, loop.session().id), StandardCharsets.UTF_8)) {
            if (!line.trim().isEmpty()) out.add(new JsonParser().parseString(line).getAsJsonObject());
        }
        return out;
    }
}
