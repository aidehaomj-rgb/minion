package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 路线图 T16 / 第三批 D3：意图守卫的接线。默认 OFF 时零行为变化（特征化）；HINT 只提示不拦截；
 * GATE 在用户澄清或明示“直接做”之前拦住有副作用的工具；定时回合与续接不触发。
 */
public class IntentGuardWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private AgentLoop loop;
    @After public void close() { if (loop != null) loop.shutdown(); }

    /** 主模型桩的替身：意图检查走 quickComplete（记录调用次数与收到的输入），正式回合按脚本出牌。 */
    private static final class GuardedClient implements LlmClient {
        final FakeLlmClient peer = new FakeLlmClient();
        final List<String> asked = new ArrayList<String>();
        String verdict;                     // null=模拟超时
        GuardedClient verdict(String json) { verdict = json; return this; }
        @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis) throws LlmException {
            asked.add(messages.get(messages.size() - 1).content);
            if (verdict == null) throw new LlmException(LlmException.Type.TIMEOUT, "timeout", false);
            return verdict;
        }
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) throws LlmException {
            peer.streamChat(messages, tools, handler);
        }
        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return peer.completeChat(messages, systemPrompt);
        }
        @Override public com.minion.core.llm.StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            return peer.reviewStop(input, systemPrompt);
        }
    }

    private static final String AMBIGUOUS = "```json\n{\"ambiguous\":true,\"complex\":false,\"missing\":[\"目标模块\"],"
            + "\"questions\":[\"是改登录模块还是注册模块？\"],\"reason\":\"对象不明\"}\n```";
    private static final String CLEAR = "{\"ambiguous\":false,\"complex\":false,\"missing\":[],\"questions\":[],\"reason\":\"\"}";

    private static ToolCall call(String name, String args) {
        ToolCall c = new ToolCall(); c.id = "call-" + name; c.name = name; c.arguments = args; return c;
    }

    private AgentLoop newLoop(GuardedClient llm) {
        Config config = Config.load(tmp.getRoot().toPath());
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.WriteTool(ws, null, null,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE))));
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi(), null, ws,
                Session.create(tmp.getRoot().getPath(), "fake"));
        loop.roundLimit = 8;
        return loop;
    }

    private static String path(java.nio.file.Path root) {
        return root.resolve("note.md").toString().replace("\\", "\\\\");
    }

    @Test public void offByDefaultNeverAsksTheModel() {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        llm.peer.addTurn("好的。");
        newLoop(llm).runUserTurn("帮我优化一下登录流程");
        assertTrue("OFF 时不应有任何意图检查调用", llm.asked.isEmpty());
        assertFalse(loop.intentGateArmed());
    }

    @Test public void clearOrUnreadableVerdictsChangeNothing() {
        for (String verdict : new String[] { CLEAR, "这不是 JSON", null }) {
            GuardedClient llm = new GuardedClient().verdict(verdict);
            llm.peer.addTurn("好的。");
            newLoop(llm).configureIntentGuard("HINT", 3000);
            loop.runUserTurn("帮我优化一下登录流程");
            assertFalse(loop.intentGateArmed());
            assertEquals(1, llm.asked.size());
            assertFalse("没有歧义时不注入提示", llm.peer.requests.get(0).messages.stream()
                    .anyMatch(m -> m.content != null && m.content.contains("[意图检查]")));
            loop.shutdown(); loop = null;
        }
    }

    @Test public void requestsWithAPathOrOnlyReadVerbsSkipTheModel() {
        for (String input : new String[] {"修改 src/main/java/App.java 里的空指针", "看一下这个函数是做什么的", "你好", "谢谢", "/plan 改造登录", "npm run build && git status" }) {
            GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
            llm.peer.addTurn("好的。");
            newLoop(llm).configureIntentGuard("GATE", 3000);
            loop.runUserTurn(input);
            assertEquals("「" + input + "」不应调模型", 0, llm.asked.size());
            assertFalse(loop.intentGateArmed());
            loop.shutdown(); loop = null;
        }
    }

    @Test public void hintModeTellsTheModelToClarifyButNeverBlocksTools() throws Exception {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        java.nio.file.Path file = tmp.getRoot().toPath().resolve("note.md");
        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", "{\"path\":\"" + path(tmp.getRoot().toPath()) + "\",\"content\":\"x\"}")), null);
        llm.peer.addTurn("已完成。");
        newLoop(llm).configureIntentGuard("HINT", 3000);
        loop.runUserTurn("帮我优化一下登录流程");
        assertFalse("HINT 不武装拦截", loop.intentGateArmed());
        String system = llm.peer.requests.get(0).messages.get(0).content;
        String hint = llm.peer.requests.get(0).messages.stream()
                .map(m->m.content==null?"":m.content).filter(c->c.contains("[意图检查]"))
                .findFirst().orElse("");
        assertTrue(hint, hint.contains("[意图检查]") && hint.contains("目标模块") && hint.contains("AskUserQuestion"));
        assertFalse("提示只进请求，不改系统提示", system.contains("[意图检查]"));
        assertEquals("写操作照常执行", "x", read(file));
        assertEquals("每一次请求都带提示", 2, llm.peer.requests.stream()
                .filter(r -> r.messages.stream().anyMatch(m -> m.content != null && m.content.contains("[意图检查]"))).count());
    }

    @Test public void gateModeBlocksSideEffectsUntilTheUserAnswers() throws Exception {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        java.nio.file.Path file = tmp.getRoot().toPath().resolve("note.md");
        String write = "{\"path\":\"" + path(tmp.getRoot().toPath()) + "\",\"content\":\"x\"}";
        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", write)), null);   // 先写：被拦
        llm.peer.addTurnWithTools(Collections.singletonList(call("Read", "{\"path\":\"" + path(tmp.getRoot().toPath()) + "\"}")), null);   // 只读：放行
        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", write)), null);   // 再写：仍被拦
        llm.peer.addTurn("需要你确认：改登录还是注册？");
        newLoop(llm).configureIntentGuard("GATE", 3000);
        loop.runUserTurn("帮我优化一下登录流程");
        assertTrue(loop.intentGateArmed());
        List<Message> history = loop.messages();
        assertTrue(history.get(2).content, history.get(2).content.contains("意图守卫") && history.get(2).content.contains("AskUserQuestion"));
        assertFalse("被拦的写入不能落盘", java.nio.file.Files.exists(file));
        assertFalse("只读工具放行", history.get(4).content.contains("意图守卫"));
        assertTrue(history.get(6).content.contains("意图守卫"));
        // 用户在同一任务里回了话：算澄清，拦截解除
        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", write)), null);
        llm.peer.addTurn("已完成。");
        loop.runUserTurn("改登录模块");
        assertFalse(loop.intentGateArmed());
        assertEquals("x", read(file));
    }

    @Test public void answeringAskUserQuestionDisarmsTheGate() throws Exception {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        llm.peer.addTurnWithTools(Collections.singletonList(call("AskUserQuestion", "{\"question\":\"改登录还是注册？\"}")), null);
        llm.peer.addTurn("已完成。");
        RecordingUi ui = new RecordingUi();
        Config config = Config.load(tmp.getRoot().toPath());
        loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui, null,
                new Workspace(tmp.getRoot().getPath()), Session.create(tmp.getRoot().getPath(), "fake"));
        loop.roundLimit = 8;
        loop.configureIntentGuard("GATE", 3000);
        final AgentLoop running = loop;
        Thread turn = new Thread(() -> running.runUserTurn("帮我优化一下登录流程"));
        turn.start();
        long until = System.currentTimeMillis() + 20000;
        while (ui.asksStarted.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10);
        assertFalse("提问工具本身不被拦，模型应能发起提问", ui.asksStarted.isEmpty());
        assertTrue("用户回答之前拦截仍在", running.intentGateArmed());
        assertTrue(running.answerAskUser("登录模块"));
        turn.join(30000);
        assertFalse("用户回答后拦截解除", running.intentGateArmed());
        assertFalse(turn.isAlive());
    }

    @Test public void anExplicitGoAheadOrASteeringSupplementDisarmsTheGate() {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        llm.peer.addTurn("先说明方案。");
        newLoop(llm).configureIntentGuard("GATE", 3000);
        loop.runUserTurn("帮我优化一下登录流程，直接做不用问");
        assertFalse("用户已明示直接做：不武装", loop.intentGateArmed());
        loop.runUserTurn("帮我优化一下注册流程");
        assertTrue(loop.intentGateArmed());
        loop.offerSteering("就按你的理解做", null);
        assertFalse("运行中的用户补充算澄清", loop.intentGateArmed());
    }

    @Test public void complexButClearTasksOnlyGetAHintEvenInGateMode() {
        GuardedClient llm = new GuardedClient().verdict(
                "{\"ambiguous\":false,\"complex\":true,\"missing\":[],\"questions\":[],\"reason\":\"跨模块\"}");
        llm.peer.addTurn("好的。");
        newLoop(llm).configureIntentGuard("GATE", 3000);
        loop.runUserTurn("帮我设计一版报表中心的重构方案");
        assertFalse(loop.intentGateArmed());
        assertTrue(llm.peer.requests.get(0).messages.get(llm.peer.requests.get(0).messages.size() - 1).content.contains("跨多个文件或多个阶段"));
    }

    @Test public void scheduledTurnsNeverConsultTheGuard() {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        llm.peer.addTurn("好的。");
        newLoop(llm).configureIntentGuard("GATE", 3000);
        loop.runScheduledTurn("帮我优化一下登录流程", true, Collections.<String>emptySet());
        assertTrue(llm.asked.isEmpty());
        assertFalse(loop.intentGateArmed());
    }

    @Test public void anAnswerServedFromTheQaLedgerAlsoDisarmsTheGate() throws Exception {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        java.nio.file.Path file = tmp.getRoot().toPath().resolve("note.md");
        String write = "{\"path\":\"" + path(tmp.getRoot().toPath()) + "\",\"content\":\"x\"}";
        llm.peer.addTurnWithTools(Collections.singletonList(call("AskUserQuestion", "{\"question\":\"改登录还是注册？\"}")), null);
        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", write)), null);
        llm.peer.addTurn("已完成。");
        newLoop(llm).configureIntentGuard("GATE", 3000);
        loop.configureQaLedger(true);                                         // 默认开启：问过的问题直接复用缓存答案，不挂起也不经 answerAskUser
        loop.session().taskState.recordQa("改登录还是注册？", "登录模块", null);
        loop.runUserTurn("帮我优化一下登录流程");
        assertFalse("提问拿到了答案（哪怕来自台账缓存）就算用户已澄清", loop.intentGateArmed());
        assertEquals("x", read(file));
    }

    @Test public void aPlanTurnGetsTheHintButIsNeverGatedOrSuggestedAgain() throws Exception {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        java.nio.file.Path root = tmp.getRoot().toPath();
        Config config = Config.load(root);
        com.minion.core.tools.confirm.ConfirmGate gate =
                new com.minion.core.tools.confirm.ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.WriteTool(new Workspace(root.toString()), null, null, gate));
        final List<IntentGuardNotice> notices = new ArrayList<IntentGuardNotice>();
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(root + "/project.md"), gate, new RecordingUi() {
            @Override public void onIntentGuard(IntentGuardNotice notice) { notices.add(notice); }
        }, null, new Workspace(root.toString()), Session.create(root.toString(), "fake"));
        loop.roundLimit = 10;
        loop.configureIntentGuard("GATE", 3000);
        java.nio.file.Path plan = com.minion.core.tools.PlanModeTools.planFile(root.toString(), loop.session().id);
        JsonObject planArgs = new JsonObject(); planArgs.addProperty("path", plan.toString()); planArgs.addProperty("content", "# 计划");
        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", planArgs.toString())), null);
        llm.peer.addTurnWithTools(Collections.singletonList(call("ExitPlanMode", "{}")), null);
        llm.peer.addTurn("计划：先确认范围，再修改。");
        loop.requestExecutionMode(ExecutionMode.PLAN);
        loop.runUserTurn("帮我优化一下登录流程");

        assertEquals(1, llm.asked.size());
        assertFalse("计划回合本来就在只读规划：不武装闸门（否则会拦住写计划文件与 ExitPlanMode）", loop.intentGateArmed());
        List<Message> first = llm.peer.requests.get(0).messages;
        assertTrue("提示照给模型", first.stream().anyMatch(m->m.content!=null&&m.content.contains("[意图检查]")));
        assertTrue("已经在计划模式：不再弹建议条", notices.isEmpty());
        assertEquals("# 计划", read(plan));
        assertTrue(loop.messages().get(4).content, loop.messages().get(4).content.contains("计划如下"));
    }

    @Test public void whateverTheUserTypesNextReleasesTheGateWithoutBeingJudgedAgain() throws Exception {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        java.nio.file.Path file = tmp.getRoot().toPath().resolve("note.md");
        String write = "{\"path\":\"" + path(tmp.getRoot().toPath()) + "\",\"content\":\"x\"}";
        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", write)), null);
        llm.peer.addTurn("需要你确认：改登录还是注册？");
        newLoop(llm).configureIntentGuard("GATE", 3000);
        loop.runUserTurn("帮我优化一下登录流程");
        assertTrue(loop.intentGateArmed());

        llm.peer.addTurnWithTools(Collections.singletonList(call("Write", write)), null);
        llm.peer.addTurn("已完成。");
        loop.runUserTurn("就改登录那一块，顺便把注册也优化一下");     // 听着像个新需求，其实是用户对提问的回答
        assertEquals("闸门武装期间用户的下一句话不再送检", 1, llm.asked.size());
        assertFalse("也不能被这条回答重新武装", loop.intentGateArmed());
        assertEquals("x", read(file));
    }

    @Test public void followUpsThatStayInTheSameTaskNeverAskTheModel() {
        GuardedClient llm = new GuardedClient().verdict(AMBIGUOUS);
        llm.peer.addTurn("好的。");
        newLoop(llm).configureIntentGuard("GATE", 3000);
        loop.runUserTurn("帮我优化一下登录流程");
        assertEquals(1, llm.asked.size());
        loop.runUserTurn("继续");
        assertEquals("沿用到原任务的续接不送检", 1, llm.asked.size());
    }

    @Test public void configAndFlagsAreRegisteredWithSafeDefaults() throws Exception {
        java.nio.file.Path root = tmp.newFolder("cfg").toPath();
        Config config = Config.load(root);
        assertEquals("OFF", config.intentGuardMode());
        assertEquals(3000, config.intentGuardTimeoutMs());
        config.set("intent.guard.mode", "hint");
        assertEquals("HINT", config.intentGuardMode());
        config.set("intent.guard.mode", "nonsense");
        assertEquals("非法值回落 OFF", "OFF", config.intentGuardMode());
        config.set("intent.guard.timeoutMs", "99999");
        assertEquals("超时夹在 3 秒以内", 3000, config.intentGuardTimeoutMs());
        config.set("intent.guard.timeoutMs", "10");
        assertEquals(500, config.intentGuardTimeoutMs());
        config.set("intent.guard.timeoutMs", "abc");
        assertEquals(3000, config.intentGuardTimeoutMs());
        assertTrue(com.minion.core.config.FeatureFlags.known("intent.guard.mode"));
        assertTrue(com.minion.core.config.FeatureFlags.known("intent.guard.timeoutMs"));
        assertEquals(Arrays.asList(IntentGuard.Mode.HINT, IntentGuard.Mode.GATE, IntentGuard.Mode.OFF),
                Arrays.asList(IntentGuard.mode("Hint"), IntentGuard.mode(" gate "), IntentGuard.mode("")));
    }

    private static String read(java.nio.file.Path file) throws Exception {
        return new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8);
    }
}
