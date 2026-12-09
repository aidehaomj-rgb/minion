package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.PermissionExplainer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * W13 子 Agent 权限冒泡：命中确认门时挂起等用户审批、批准后继续成功、拒绝后带明确原因结束，等待期间不扣墙钟；
 * 界面不支持或开关关闭时保持原来的 fail-closed。
 */
public class SubAgentPermissionBubbleTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 会冒泡的界面：记录来源与卡片内容，决定由测试给 */
    private static final class BubbleUi implements ConfirmUi {
        final List<String[]> cards = Collections.synchronizedList(new ArrayList<String[]>());
        final CountDownLatch asked = new CountDownLatch(1);
        final LinkedBlockingQueue<Decision> decisions = new LinkedBlockingQueue<Decision>();
        volatile boolean support = true;
        @Override public Decision ask(String message) { throw new AssertionError("后台子 Agent 不该走前台询问通道"); }
        @Override public Decision askDetailed(PermissionExplainer.Explanation ex, String message) { throw new AssertionError("后台子 Agent 不该走前台询问通道"); }
        @Override public Decision askBubbled(String source, PermissionExplainer.Explanation explanation, String message) {
            cards.add(new String[]{source, message});
            asked.countDown();
            try {
                Decision d = decisions.poll(20, TimeUnit.SECONDS);
                return d == null ? Decision.REJECT : d;
            } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return Decision.REJECT; }
        }
        @Override public boolean supportsBubble() { return support; }
    }

    /** 高危工具：执行次数就是“用户到底批没批”的证据 */
    private final AtomicInteger executed = new AtomicInteger();
    private final AtomicInteger peeked = new AtomicInteger();

    /** 低危只读工具：不需要确认 */
    private Tool safe(final String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "只读查看"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isReadOnly(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) { peeked.addAndGet(1); return ToolResult.success("ok"); }
        };
    }

    private Tool tool(final String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "需要用户确认的操作"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public String riskDetail(JsonObject args) { return "改写 " + args.get("target").getAsString(); }
            @Override public ToolResult execute(JsonObject args) { executed.addAndGet(1); return ToolResult.success("ok"); }
        };
    }

    private static ToolCall call(String id, String name, String args) {
        ToolCall call = new ToolCall(); call.id = id; call.name = name; call.arguments = args; return call;
    }

    private static final class Run {
        final SubAgentLoop sub;
        final AtomicReference<String> result = new AtomicReference<String>();
        final Thread thread;
        Run(SubAgentLoop sub, java.nio.file.Path root) {
            this.sub = sub;
            // 与 AgentLoop 派发子 Agent 时一样：整个运行包在非交互作用域里
            thread = new Thread(() -> result.set(ConfirmGate.nonInteractiveWithin(root, sub::run)), "bubble-child");
            thread.start();
        }
        String done() throws Exception {
            thread.join(30000);
            assertFalse("子 Agent 应在 30 秒内结束", thread.isAlive());
            return result.get();
        }
    }

    private RecordingUi lastUi;

    private SubAgentLoop child(FakeLlmClient llm, ToolRegistry tools, ConfirmUi ui) {
        lastUi = new RecordingUi();
        return new SubAgentLoop("系统", "改写报告", tmp.getRoot().toString(), llm, tools,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui), lastUi);
    }

    /** 技能 fork 的子代理跑在主会话线程上、不在非交互作用域里：确认照常走前台卡；用户拒绝只是一次工具失败，不结束子 Agent；
     *  外层（主循环）的等用户监听器必须照样收到通知——否则根任务墙钟会在等用户时继续走 */
    @Test public void interactiveScopeKeepsTheForegroundCard_chainsTheOuterListener_doesNotEndOnRejection() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky")); tools.register(safe("peek"));
        llm.addTurnWithTools(Arrays.asList(call("k1", "risky", "{\"target\":\"report.docx\"}"), call("k2", "risky", "{\"target\":\"b.txt\"}")), null);
        llm.addTurnWithTools(Collections.singletonList(call("k3", "peek", "{\"target\":\"report.docx\"}")), null);   // 一次成功的只读动作：结束核验据此放行
        llm.addTurn("改用只读方式完成");
        final AtomicInteger foreground = new AtomicInteger(), bubbles = new AtomicInteger();
        ConfirmUi ui = new ConfirmUi() {
            @Override public Decision ask(String message) { foreground.incrementAndGet(); return Decision.REJECT; }
            @Override public Decision askDetailed(PermissionExplainer.Explanation ex, String message) { foreground.incrementAndGet(); return Decision.REJECT; }
            @Override public boolean supportsBubble() { return true; }
            @Override public Decision askBubbled(String source, PermissionExplainer.Explanation ex, String message) { bubbles.incrementAndGet(); return Decision.REJECT; }
        };
        SubAgentLoop sub = new SubAgentLoop("系统", "按技能执行", tmp.getRoot().toString(), llm, tools,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui), new RecordingUi());
        final List<Boolean> outer = new java.util.concurrent.CopyOnWriteArrayList<Boolean>();
        String result = ConfirmGate.withUserWaitListener(started -> outer.add(started), sub::run);
        assertEquals("用户拒绝只是一次工具失败：子 Agent 不因此结束", "改用只读方式完成", result);
        assertEquals("两次高危调用都走前台卡", 2, foreground.get());
        assertEquals("不在后台作用域：不走冒泡", 0, bubbles.get());
        assertEquals("外层监听器照样收到两对开始 / 结束", Arrays.asList(true, false, true, false), outer);
        assertEquals(0, executed.get());
        assertEquals("被拒绝之后子 Agent 照常继续干活", 1, peeked.get());
    }

    @Test public void approve_childSuspendsUntilUserDecidesThenSucceeds() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        TaskState state = new TaskState(); state.begin("主任务", true);
        TaskState.Child record = state.startChild("改写报告");
        SubAgentLoop sub = child(llm, tools, ui);
        sub.setExecutionScope(new Workspace(tmp.getRoot().getPath()), state, record.id, new AgentToolPolicy(false, "", null));
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue("子 Agent 命中高危操作后应把确认请求交给用户", ui.asked.await(10, TimeUnit.SECONDS));
        Thread.sleep(150);
        assertEquals("用户还没决定：高危操作不能执行", 0, executed.get());
        assertTrue("子 Agent 应挂起等待，而不是被拒绝后继续跑", run.thread.isAlive());
        assertNull(run.result.get());
        String source = ui.cards.get(0)[0];
        assertEquals("来源标记：子Agent:<子任务编号>/<角色>", "子Agent:" + record.id + "/worker", source);
        assertTrue(ui.cards.get(0)[1].contains("改写 report.docx"));
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        assertEquals("批准后继续并正常交付", "已完成", run.done());
        assertTrue(sub.succeeded());
        assertEquals(1, executed.get());
        assertEquals("一共问了用户一次", 1, sub.userWaits());
        boolean announced = false;
        for (String warning : lastUi.warnings) if (warning.contains("确认卡") && warning.contains("改写 report.docx")) announced = true;
        assertTrue("卡片提交时要在子 Agent 的界面流里说明它在等用户：" + lastUi.warnings, announced);
    }

    @Test public void sourceFallsBackToModeAndInstanceIdWithoutTaskState() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"a.txt\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        Run run = new Run(child(llm, tools, ui), tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        assertTrue("没有任务状态的子 Agent 也要有可辨认的来源：" + ui.cards.get(0)[0],
                ui.cards.get(0)[0].matches("子Agent:s[0-9a-f]+/worker"));
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        assertEquals("已完成", run.done());
    }

    @Test public void sourceUsesTheDefinitionNameAsRole() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"a.txt\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        TaskState state = new TaskState(); state.begin("主任务", true);
        TaskState.Child record = state.startChild("复核接口文档");
        state.configureChild(record.id, "review", "", "", null);
        state.children.get(0).subagentType = "doc-reviewer";   // 经 subagent_type 派发的子 Agent 记着定义名（W6）
        SubAgentLoop sub = child(llm, tools, ui);
        sub.setExecutionScope(new Workspace(tmp.getRoot().getPath()), state, record.id, new AgentToolPolicy(false, "", null));
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        assertEquals("角色优先用派发时的定义名", "子Agent:" + record.id + "/doc-reviewer", ui.cards.get(0)[0]);
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        assertEquals("已完成", run.done());
    }

    @Test public void sourceFallsBackToTheModeWhenThereIsNoDefinitionName() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"a.txt\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        TaskState state = new TaskState(); state.begin("主任务", true);
        TaskState.Child record = state.startChild("调查现状");
        state.configureChild(record.id, "explore", "", "", null);
        SubAgentLoop sub = child(llm, tools, ui);
        sub.setExecutionScope(new Workspace(tmp.getRoot().getPath()), state, record.id, new AgentToolPolicy(false, "", null));
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        assertEquals("没有定义名时角色就是模式", "子Agent:" + record.id + "/explore", ui.cards.get(0)[0]);
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        assertEquals("已完成", run.done());
    }

    @Test public void reject_endsTheChildWithAnExplicitReason_andSkipsTheRestOfTheBatch() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky")); tools.register(tool("after"));
        llm.addTurnWithTools(Arrays.asList(call("k1", "risky", "{\"target\":\"report.docx\"}"), call("k2", "after", "{\"target\":\"b.txt\"}")), null);
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(llm, tools, ui);
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        ui.decisions.offer(ConfirmUi.Decision.REJECT);
        String result = run.done();
        assertFalse(sub.succeeded());
        assertTrue("结束原因要明确说是用户拒绝、拒绝的是什么：" + result, result.contains("【用户拒绝】"));
        assertTrue(result.contains("risky：改写 report.docx"));
        assertEquals("被拒绝的操作没有执行，同批排在后面的也不再执行", 0, executed.get());
        assertEquals("拒绝后不再发模型请求，直接结束", 1, llm.requests.size());
    }

    @Test public void waitingForTheUserDoesNotConsumeTheExecutionDeadline() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(llm, tools, ui);
        sub.setExecutionTimeoutMillis(800);     // 整个执行时限 0.8 秒
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        Thread.sleep(2000);                     // 用户看了 2 秒卡才点同意：远超执行时限
        assertTrue("等用户期间不能被看门狗按执行时限打断，子 Agent 仍在等待", run.thread.isAlive());
        assertNull(run.result.get());
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        long startedDecision = System.currentTimeMillis();
        assertEquals("等用户的时间不扣执行时限：批准后照常做完", "已完成", run.done());
        assertTrue(sub.userWaitMillis() >= 1800);
        assertTrue("批准之后子 Agent 很快结束（没有被额外延长很多）", System.currentTimeMillis() - startedDecision < 5000);
    }

    @Test public void deadlineKeepsOnlyTheTimeLeftBeforeAsking_notMore() throws Exception {
        // 第 1 轮模型响应吃掉约 0.45 秒，执行时限共 0.9 秒：等用户回来只剩约 0.45 秒。
        // 最后一轮模型响应故意再拖 0.7 秒——如果等待被错误地算成“时限重置”，这里会成功；正确行为是执行超时
        final AtomicInteger modelCalls = new AtomicInteger();
        FakeLlmClient slow = new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                             StreamHandler handler) throws LlmException {
                try { Thread.sleep(modelCalls.getAndIncrement() == 0 ? 450 : 700); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new LlmException(LlmException.Type.TIMEOUT, "interrupted", false); }
                super.streamChat(messages, tools, handler);
            }
        };
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        slow.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        slow.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(slow, tools, ui);
        sub.setExecutionTimeoutMillis(900);
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        Thread.sleep(700);
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        String result = run.done();
        assertEquals("批准的高危操作执行了", 1, executed.get());
        assertTrue("等待只把剩下的时限接回去，不是重新给一份：" + result, result.contains("执行超时"));
    }

    @Test public void waitingDoesNotConsumeTheRootWallClockBudget() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(llm, tools, ui);
        AgentRunBudget budget = AgentRunBudget.of(0, 1200, 0, 0, 0);   // 根任务墙钟预算 1.2 秒（agent.run.maxWallMillis）
        sub.runBudget = budget;
        budget.beginRootRun();
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        Thread.sleep(1800);
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        assertEquals("等用户的时间不计入根任务墙钟预算：批准后照常做完", "已完成", run.done());
        assertNull(budget.exhaustedReason());
        assertTrue("预算口径里记下了等用户的时间", budget.userWaitMillis() >= 1500);
    }

    /** 2026-12-10 审计 P1 #26：主 Agent 还在干活的时候，后台子 Agent 等用户不暂停根任务的墙钟——这段时间是实实在在在消耗的 */
    @Test public void aChildWaitingWhileTheRootKeepsWorkingStillBurnsTheRootWallClock() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(llm, tools, ui);
        AgentRunBudget budget = AgentRunBudget.of(0, 1200, 0, 0, 0);   // 根任务墙钟预算 1.2 秒
        sub.runBudget = budget;
        budget.beginRootRun();
        budget.rootTurn(true);                     // 主 Agent 的回合在跑，并没有停下来等这个子 Agent
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        Thread.sleep(1800);                        // 用户想了 1.8 秒，比墙钟预算还长
        assertTrue("子 Agent 自己的执行时限不扣：它还在等", run.thread.isAlive());
        ui.decisions.offer(ConfirmUi.Decision.APPROVE);
        String result = run.done();
        assertTrue("主 Agent 一直在干活：等用户的这段时间照常计入根任务墙钟：" + result,
                result.contains("【budget】") && result.contains("根任务运行时间达到上限"));
        assertEquals("批准的那次操作执行了", 1, executed.get());
    }

    /**
     * 2026-12-10 审计 P1 #26：等用户结束时先把时限接回去、再清等待标记。反过来写，看门狗（先看标记、再看时限）
     * 可能读到「不在等了 + 等待前的旧时限」——用户想得比剩余时限久时，刚批准的子 Agent 会被判执行超时。
     * 这里按看门狗的读法反复抽查这两个值；用例跑在改动关掉的状态下会读到错配的一对。
     */
    @Test public void afterAWaitEndsTheWatchdogNeverSeesTheOldDeadline() throws Exception {
        final SubAgentLoop sub = child(new FakeLlmClient(), new ToolRegistry(), new BubbleUi());
        sub.deadlineAtMillis(System.currentTimeMillis() + 3_600_000);   // 执行时限还剩一小时
        final java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        final AtomicInteger stale = new AtomicInteger();
        Thread watchdog = new Thread(() -> {
            // 和 startExecutionWatchdog 同样的读法：先看标记，再看时限。两个值不是原子读的：时限前后各读一次、
            // 两次是同一个值才算同一轮写进去的——期间子 Agent 又开始等了的那一组不算
            while (!stop.get()) {
                long before = sub.deadlineAtMillis();
                long startedAt = sub.userWaitStartedAt();
                long after = sub.deadlineAtMillis();
                if (startedAt <= 0 && before == after && after < System.currentTimeMillis() - 60_000) stale.incrementAndGet();   // 不在等了，时限却早就过了
            }
        }, "test-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            sub.userWaiting(true);
            long expired=System.currentTimeMillis()-120_000;
            for (int i = 0; i < 20000; i++) {
                sub.deadlineAtMillis(expired-i);           // 用户想得比剩余时限久：旧时限早就过了（每轮的旧时限各不相同）
                sub.userWaiting(false);
                sub.userWaiting(true);
            }
        } finally { stop.set(true); watchdog.join(10000); }
        assertEquals("看门狗读到了「不在等 + 等待前的旧时限」", 0, stale.get());
    }

    @Test public void uiWithoutBubbleSupport_keepsFailClosedBehaviour() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("改用只读方式完成");
        BubbleUi ui = new BubbleUi();
        ui.support = false;
        SubAgentLoop sub = child(llm, tools, ui);
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertEquals("界面不支持：不弹卡，子 Agent 拿到原来的拒绝说明后照常跑完", "改用只读方式完成", run.done());
        assertTrue(ui.cards.isEmpty());
        assertEquals(0, executed.get());
        String toolResult = toolResultText(llm, 1);
        assertTrue(toolResult, toolResult.contains("后台子Agent无法交互确认"));
        assertEquals(0, sub.userWaits());
    }

    @Test public void switchOff_keepsFailClosedBehaviour() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("改用只读方式完成");
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(llm, tools, ui);
        sub.permissionBubble = false;           // agent.child.permissionBubble=false
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertEquals("改用只读方式完成", run.done());
        assertTrue("开关关闭：即使界面支持也不弹卡", ui.cards.isEmpty());
        assertEquals(0, executed.get());
        assertEquals(0, sub.userWaits());
    }

    @Test public void ruleDeny_isReportedAsPermissionRefusal_notAsUserRejection() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("按规则改用只读方式完成");
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(llm, tools, ui);
        com.google.gson.JsonArray deny = new com.google.gson.JsonArray();
        JsonObject rule = new JsonObject(); rule.addProperty("behavior", "deny"); rule.addProperty("tool", "risky");
        deny.add(rule);
        gate(sub).applySessionPermissionUpdates(deny);
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertEquals("规则拒绝不是用户拒绝：子 Agent 继续跑完", "按规则改用只读方式完成", run.done());
        assertTrue("规则拒绝不问用户", ui.cards.isEmpty());
        assertEquals(0, executed.get());
    }

    @Test public void cancelWhileWaiting_isReportedAsInterrupted_notAsUserRejection() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry(); tools.register(tool("risky"));
        llm.addTurnWithTools(Collections.singletonList(call("k1", "risky", "{\"target\":\"report.docx\"}")), null);
        llm.addTurn("已完成");
        BubbleUi ui = new BubbleUi();
        SubAgentLoop sub = child(llm, tools, ui);
        Run run = new Run(sub, tmp.getRoot().toPath());
        assertTrue(ui.asked.await(10, TimeUnit.SECONDS));
        sub.interrupt("子任务已取消（测试）");
        String result = run.done();
        assertFalse(sub.succeeded());
        assertTrue("被取消就按取消交回，不能说成用户拒绝：" + result, result.contains("子任务已取消"));
        assertFalse(result.contains("【用户拒绝】"));
        assertEquals(0, executed.get());
    }

    private static ConfirmGate gate(SubAgentLoop sub) throws Exception {
        java.lang.reflect.Field field = SubAgentLoop.class.getDeclaredField("confirmGate");
        field.setAccessible(true);
        return (ConfirmGate) field.get(sub);
    }

    /** 第 n 次模型请求里，最后一条工具结果的消息正文 */
    private static String toolResultText(FakeLlmClient llm, int requestIndex) {
        List<Message> messages = llm.requests.get(requestIndex).messages;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (message.role == Message.Role.TOOL) return String.valueOf(message.content);
        }
        return "(没有工具结果消息)";
    }
}
