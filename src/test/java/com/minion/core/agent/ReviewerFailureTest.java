package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP21 §10.4「Reviewer 过严 / Reviewer 故障」，在真的 AgentLoop 上跑（模型是脚本，不出本机）：
 * ① 核验器只说「再检查一下」：有界恢复后以 review_unknown 停下，不照着它盲目续跑；
 * ② 核验器故障、任务是纯回答：按本地回答完成（local_answer_fallback），不让用户对着一个答完的问题反复点继续；
 * ③ 核验器故障、任务动过工具：保持 review_unknown，暂停原因写明「工作可能已经做完，但完成无法确认」「只重新核验、不重放」；
 * ④ 之后用户再发消息：对话里带上「只重新核验、不重放已成功的操作」的控制通知。
 */
public class ReviewerFailureTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String ANSWER = "6×7 表示 7 个 6 相加，结果是 42。";
    private FakeLlmClient llm;
    private AgentLoop loop;
    private final List<String> notices = new ArrayList<String>();

    @Before public void setup() {
        llm = new FakeLlmClient();
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        registry.register(new ReadTool(ws));
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {
                    public void onWarning(String s) { notices.add(s); }
                    public void onError(String s) { notices.add(s); }
                }, null, ws, Session.create(ws.workDir(), "fake"));
        loop.requestExecutionMode(ExecutionMode.GOAL);   // GOAL：每个停点都请核验器看一眼
    }

    @After public void cleanup() { loop.shutdown(); }

    private void tool(String id) {
        ToolCall c = new ToolCall(); c.id = id; c.name = "example"; c.arguments = "{\"text\":\"核验产物\"}";
        llm.addTurnWithTools(Collections.singletonList(c), null);
    }

    /** 核验器的回答：原样复述 taskId / ticket / version，内容按参数给 */
    private void reviewerSays(String status, String kind, String reason, String nextStep) {
        llm.onStopReview = input -> {
            JsonObject data = JsonParser.parseString(input).getAsJsonObject();
            JsonObject answer = new JsonObject();
            for (String key : new String[]{"taskId", "ticket", "version"}) answer.add(key, data.get(key));
            answer.addProperty("status", status); answer.addProperty("kind", kind);
            answer.addProperty("reason", reason); answer.addProperty("nextStep", nextStep);
            JsonArray refs = new JsonArray(); refs.add("reply"); answer.add("evidence", refs);
            llm.stopReviewRaw = answer.toString();
        };
    }

    private static boolean anyMessageContains(List<Message> messages, String text) {
        for (Message message : messages) if (message.content != null && message.content.contains(text)) return true;
        return false;
    }

    /** ① 核验器只会说「再检查一下」：两次格式恢复之后以 review_unknown 停下（以前照着它续满 4 次、以 no_progress 停下） */
    @Test public void aReviewerThatOnlySaysCheckAgainEndsAsReviewUnknownAfterBoundedRecovery() {
        reviewerSays("continue", "answer", "还需要再检查", "再检查一下");
        for (int i = 0; i < 8; i++) llm.addTurn("说明文档已经整理完成。");
        loop.runUserTurn("生成并整理说明文档");
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("review_unknown", loop.session().taskState.pauseCode);
        assertEquals("第 1 次请求 + 2 次格式恢复，不再照着「再检查一下」续跑", 3, llm.requests.size());
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.REVIEW_UNKNOWN, terminal.terminalState);
        assertEquals("malformed", terminal.reasonCode);
        assertTrue(notices.stream().anyMatch(s -> s.contains("结束核验格式故障")));
        assertEquals("review_unknown", loop.session().taskState.executionPhase());
    }

    /** ② 核验器请求失败、任务是纯回答：按本地回答完成，原因码保留「兜底」字样 */
    @Test public void anUnavailableReviewerDoesNotStrandAFinishedPureAnswer() {
        llm.stopReviewError = new LlmException(LlmException.Type.TIMEOUT, "结束核验请求失败: timeout", false);
        llm.addTurn(ANSWER);
        loop.runUserTurn("解释 6×7 是什么意思");
        assertTrue("纯回答、没有执行任何操作：不该因为核验器超时卡住，notices=" + notices, loop.lastTurnSucceeded());
        assertEquals(1, llm.requests.size());
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.COMPLETED, terminal.terminalState);
        assertEquals("local_answer_fallback", terminal.decisionSource);
        assertEquals("local_answer_fallback", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_NONE, terminal.resumePolicy);
        assertTrue(terminal.reason, terminal.reason.contains("纯回答"));
        assertTrue(notices.stream().anyMatch(s -> s.contains("不会重放操作")));
        assertEquals("completed", loop.session().taskState.status);
    }

    /** ②' 核验器一直返回格式不合法的结论、任务是纯回答：两次恢复之后同样按本地回答完成 */
    @Test public void aMalformedReviewerDoesNotStrandAFinishedPureAnswerEither() {
        llm.stopReviewRaw = "not JSON";
        for (int i = 0; i < 4; i++) llm.addTurn(ANSWER);
        loop.runUserTurn("解释 6×7 是什么意思");
        assertTrue("notices=" + notices, loop.lastTurnSucceeded());
        assertEquals("两次格式恢复之后兜底完成", 3, llm.requests.size());
        assertEquals("local_answer_fallback", loop.terminalDecision().reasonCode);
    }

    /** ③ 核验器故障、本轮动过工具：不放行。暂停原因和下一步都说清「可能已经做完，但无法确认」「只重新核验，不重放」 */
    @Test public void anUnavailableReviewerNeverCompletesATaskThatRanTools() {
        llm.stopReviewError = new LlmException(LlmException.Type.TIMEOUT, "结束核验请求失败: timeout", false);
        tool("output");
        llm.addTurn("文件已生成并核验。");
        loop.runUserTurn("生成并核对文件");
        assertFalse("动过工具的任务不凭核验器故障放行", loop.lastTurnSucceeded());
        assertEquals("review_unknown", loop.session().taskState.pauseCode);
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.REVIEW_UNKNOWN, terminal.terminalState);
        assertEquals("unavailable", terminal.reasonCode);
        assertTrue(terminal.reason, terminal.reason.contains("工作可能已经做完，但完成无法确认"));
        assertTrue(terminal.reason, terminal.reason.contains("只重新核验已有交付，不重放已成功的操作"));
        assertTrue(terminal.nextAction, terminal.nextAction.contains("不重放已成功的操作"));
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertTrue(loop.session().taskState.pauseReason.startsWith("结束核验无法确认：工作可能已经做完，但完成无法确认"));
        assertTrue(notices.stream().anyMatch(s -> s.contains("不会重放已成功的操作")));
    }

    /** ③' 目标本身是纯回答、但这一轮动过工具：核验器故障同样不放行——工具做过什么、有没有留下副作用，没有人核对过 */
    @Test public void aPureAnswerGoalThatWroteSomethingIsNotCompletedByTheReviewerFailureFallback() {
        llm.stopReviewError = new LlmException(LlmException.Type.TIMEOUT, "结束核验请求失败: timeout", false);
        tool("output");
        llm.addTurn(ANSWER);
        loop.runUserTurn("解释 6×7 是什么意思");
        assertFalse("动过工具的回合不算「没有执行任何操作」；notices=" + notices, loop.lastTurnSucceeded());
        assertEquals("review_unknown", loop.session().taskState.pauseCode);
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.REVIEW_UNKNOWN, terminal.terminalState);
        assertEquals("unavailable", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
    }

    /** ④ 上一步之后用户再发消息：模型收到的请求里带着「只重新核验、不重放」的控制通知；换个新任务时不带 */
    @Test public void theNextTurnAfterAnUnconfirmedCompletionIsToldToRecheckInsteadOfReplaying() {
        llm.stopReviewError = new LlmException(LlmException.Type.TIMEOUT, "结束核验请求失败: timeout", false);
        tool("output");
        llm.addTurn("文件已生成并核验。");
        loop.runUserTurn("生成并核对文件");
        assertEquals(TerminalDecision.REVIEW_UNKNOWN, loop.terminalDecision().terminalState);

        llm.stopReviewError = null; llm.stopStatuses.add("completed"); llm.stopKind = "task";
        tool("recheck");
        llm.addTurn("已重新核对，文件内容正确，交付完成。");
        loop.runUserTurn("继续");
        assertTrue("notices=" + notices, loop.lastTurnSucceeded());
        String note = "[系统结束核验，非新用户指令] 上一轮的完成核验没有得出结论";
        assertFalse("出问题的那一轮的请求里没有这条通知", anyMessageContains(llm.requests.get(1).messages, note));
        assertTrue("接着同一个任务的下一轮、第一个请求里就有", anyMessageContains(llm.requests.get(2).messages, note));
        assertTrue("控制通知原样带的是「只重新核验、不重放」",
                anyMessageContains(llm.requests.get(2).messages, "不重放已经成功的操作"));

        // 任务已经完成之后，同一个任务再来一轮：不再追加这条通知（历史里留着的那一条还在，但不会出现第二条）
        llm.stopKind = null;
        llm.addTurn("补充：6×7 也可以看成 6 个 7 相加。");
        loop.runUserTurn("再补充一句说明");
        assertEquals(1, occurrences(llm.requests.get(llm.requests.size() - 1).messages, note));
    }

    private static int occurrences(List<Message> messages, String text) {
        int count = 0;
        for (Message message : messages) {
            if (message.content == null) continue;
            for (int at = message.content.indexOf(text); at >= 0; at = message.content.indexOf(text, at + 1)) count++;
        }
        return count;
    }
}
