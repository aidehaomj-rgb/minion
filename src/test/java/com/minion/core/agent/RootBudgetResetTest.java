package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ToolCall;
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
 * WP21 §10.5：根任务额度在 80% 左右提前提示（界面警告 + 任务面板取数 + 出口记录带余量）；
 * 额度只由「新根任务」或用户发消息续跑重置——自动化回合接着同一个任务跑、自动续接、通知续接都不重置。
 * 模型是脚本（FakeLlmClient），不出本机。
 */
public class RootBudgetResetTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String DONE = "最终答案：42。已完成全部核对。";
    private FakeLlmClient llm;
    private AgentLoop loop;
    private Session session;
    private final List<String> warnings = new ArrayList<String>();

    @Before public void setup() {
        llm = new FakeLlmClient();
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        session = Session.create(ws.workDir(), "budget");
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {
                    @Override public void onWarning(String s) { warnings.add(s); }
                    @Override public void onError(String s) { warnings.add(s); }
                }, null, ws, session);
    }

    @After public void cleanup() { loop.shutdown(); }

    private void replies(String text, int count) { for (int i = 0; i < count; i++) llm.addTurn(text); }

    private List<String> nearingNotices() {
        List<String> out = new ArrayList<String>();
        for (String warning : warnings) if (warning.contains("根任务额度已用到 80%")) out.add(warning);
        return out;
    }

    /** 80%：越线时警告一次，带上额度和当前根任务、用完之后会怎样；面板取数和出口记录都带着余量 */
    @Test public void nearingTheRootBudgetIsAnnouncedOnceBeforeTheRunStops() {
        loop.runBudget = AgentRunBudget.of(0, 0, 5, 0, 0);
        ToolCall call = new ToolCall(); call.id = "c"; call.name = "example"; call.arguments = "{\"text\":\"核验产物\"}";
        for (int i = 0; i < 8; i++) llm.addTurnWithTools(Collections.singletonList(call), null);
        loop.runUserTurn("整理项目资料");
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("task_budget", session.taskState.pauseCode);
        List<String> notices = nearingNotices();
        assertEquals("只提示一次：" + notices, 1, notices.size());
        assertTrue(notices.get(0), notices.get(0).contains("请求 4/5"));
        assertTrue(notices.get(0), notices.get(0).contains("当前根任务：整理项目资料"));
        assertTrue(notices.get(0), notices.get(0).contains("保存断点并暂停"));
        assertTrue(notices.get(0), notices.get(0).contains("不会自动扩大额度"));
        assertEquals("面板随时看得到越线的项", "请求 5/5", session.taskState.budgetNotice);
        assertEquals("请求 5/5", loop.terminalDecision().budgetRemaining);
        assertEquals("requests", loop.terminalDecision().reasonCode);
    }

    /** 没到 80% 不提示；不限额度时什么都不提示 */
    @Test public void nothingIsAnnouncedBelowTheLineOrWithoutALimit() {
        loop.runBudget = AgentRunBudget.of(0, 0, 100, 0, 0);
        replies(DONE, 1);
        loop.runUserTurn("计算 6×7");
        assertTrue(loop.lastTurnSucceeded());
        assertTrue(nearingNotices().isEmpty());
        assertNull(session.taskState.budgetNotice);

        loop.runBudget = AgentRunBudget.unlimited();
        replies(DONE, 1);
        loop.runUserTurn("再算一次");
        assertTrue(loop.lastTurnSucceeded());
        assertTrue(nearingNotices().isEmpty());
    }

    /** 用户发消息续跑 = 额度重开：重新提示一遍 */
    @Test public void aUserMessageReopensTheBudgetAndTheNoticeComesBack() {
        loop.runBudget = AgentRunBudget.of(0, 0, 2, 0, 0);
        ToolCall call = new ToolCall(); call.id = "c"; call.name = "example"; call.arguments = "{\"text\":\"核验产物\"}";
        for (int i = 0; i < 6; i++) llm.addTurnWithTools(Collections.singletonList(call), null);
        loop.runUserTurn("整理项目资料");
        assertEquals("task_budget", session.taskState.pauseCode);
        assertEquals(1, nearingNotices().size());
        assertEquals("请求 2/2", session.taskState.budgetNotice);
        int before = llm.requests.size();

        loop.runUserTurn("继续");                   // 用户明确续跑：额度重开，提示清掉
        assertEquals("额度重开后照常发请求", before + 2, llm.requests.size());
        assertEquals("重开之后的这一次运行再提示一次", 2, nearingNotices().size());
        assertTrue(nearingNotices().get(1), nearingNotices().get(1).contains("请求 2/2"));
    }

    /** 自动化回合接着同一个任务跑：不重置额度（以前每次触发都重新拿到整份额度） */
    @Test public void aScheduledTurnContinuingTheSameTaskDoesNotReopenTheBudget() {
        loop.runBudget = AgentRunBudget.of(0, 0, 3, 0, 0);
        replies(DONE, 4);
        loop.runUserTurn("计算 6×7");                                   // 第 1 次请求
        assertTrue(loop.lastTurnSucceeded());
        loop.runScheduledTurn("继续", false, Collections.<String>emptySet(), new String[]{"job-1", "每日跟进"});   // 第 2 次：同一个任务
        assertTrue(loop.lastTurnSucceeded());
        loop.runScheduledTurn("继续", false, Collections.<String>emptySet(), new String[]{"job-1", "每日跟进"});   // 第 3 次：同一个任务
        assertTrue(loop.lastTurnSucceeded());
        assertEquals(3, llm.requests.size());

        loop.runScheduledTurn("继续", false, Collections.<String>emptySet(), new String[]{"job-1", "每日跟进"});   // 额度已用完：不重置
        assertFalse("自动化续同一个任务不能重新拿到额度", loop.lastTurnSucceeded());
        assertEquals("task_budget", session.taskState.pauseCode);
        assertEquals("没有再发模型请求", 3, llm.requests.size());
        assertEquals("requests", loop.terminalDecision().reasonCode);

        loop.runUserTurn("继续");                                        // 用户发消息：重置
        assertTrue("notices=" + warnings, loop.lastTurnSucceeded());
        assertEquals(4, llm.requests.size());
    }

    /** 自动化回合开的是新任务：照常重置（那是另一个根任务，不该背着上一个任务的用量） */
    @Test public void aScheduledTurnThatStartsANewTaskReopensTheBudget() {
        loop.runBudget = AgentRunBudget.of(0, 0, 1, 0, 0);
        replies(DONE, 2);
        loop.runUserTurn("计算 6×7");
        assertTrue(loop.lastTurnSucceeded());
        assertEquals(1, loop.runBudget.requests());

        loop.runScheduledTurn("解释今日日报的格式", true, Collections.<String>emptySet(), new String[]{"job-2", "今日日报"});
        assertTrue("新任务是另一个根任务：额度照常重开，notices=" + warnings, loop.lastTurnSucceeded());
        assertEquals(2, llm.requests.size());
    }

    /** 自动续接不重置额度：两次续接之后额度用完，以 task_budget 停下，不会借着续接无限跑 */
    @Test public void automaticContinuationsDoNotReopenTheBudget() {
        loop.runBudget = AgentRunBudget.of(0, 0, 2, 0, 0);
        loop.roundLimit = 1;
        ToolCall call = new ToolCall(); call.id = "c"; call.name = "example"; call.arguments = "{\"text\":\"核验产物\"}";
        for (int i = 0; i < 8; i++) llm.addTurnWithTools(Collections.singletonList(call), null);
        loop.runUserTurn("整理项目资料");                                 // 第 1 次请求 → 轮数边界
        assertEquals("round_limit", session.taskState.pauseCode);
        assertTrue(loop.runContinuationTurn());                         // 第 2 次请求；再回到轮数边界之前额度已用完
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("task_budget", session.taskState.pauseCode);
        assertEquals("续接没有多拿一次额度", 2, llm.requests.size());
        assertEquals("requests", loop.terminalDecision().reasonCode);
        assertFalse("额度用尽后不再自动续接", loop.runContinuationTurn());
        assertEquals(2, llm.requests.size());
    }
}
