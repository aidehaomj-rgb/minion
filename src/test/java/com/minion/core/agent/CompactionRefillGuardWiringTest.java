package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.config.SessionContextConfig;
import com.minion.core.context.CompactionRefillGuard;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 组合 A P0-3：{@link CompactionRefillGuard} 接进 {@link CompactionService} 的真实自动压缩决策 / 采纳路径。
 *
 * <p>前半走 {@code maybeAutoCompact}（每个模型轮次一次的自动压缩决策入口），后半走 {@link AgentLoop#runUserTurn}
 * 的生产入口（真实轮次循环 → 真实派发 → 真实压缩决策），证明：连续 3 次「压缩后 3 轮内又被撑满」之后本会话的自动压缩
 * 被挂起、只提示一次、提示不挡模型请求（对话照常继续、最后一轮成功内容原样留着）、手动 /compact 仍可用并解除挂起；
 * 失败 / 限流不算快速回填；开关关掉就是接线前的逻辑。</p>
 */
public class CompactionRefillGuardWiringTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SUMMARY =
            "【最新用户要求】当前任务\n【已完成及证据】无\n【未完成】当前任务\n【关键决定及原因】无\n【证据位置】原文\n【失败尝试】无\n【下一步】当前任务\n【不确定事项】无";

    private static int adviceCount(List<String> warnings) {
        int n = 0;
        for (String w : warnings) if (CompactionRefillGuard.ADVICE.equals(w)) n++;
        return n;
    }

    // ---------- 服务级：真实的 maybeAutoCompact 决策 / 采纳路径 ----------

    /** 可编程的上下文管理器：是否到阈值、压缩结果由测试指定；每次压缩都返回一份新的列表（与真实压缩一致）。 */
    private static final class ScriptedContext extends ContextManager {
        boolean shouldCompress, attempted = true, tripped, rateLimited;
        int autoCompressAt = 1000, compressCalls;
        List<Message> result = new ArrayList<Message>();
        final List<Boolean> outcomes = new ArrayList<Boolean>();
        ScriptedContext(LlmClient llm) {
            super(200000, .8, 2, llm, 0);
            // 本夹具测旧压缩路径：显式关闭 2.4.35 起默认开启的分层压缩与实时工具预算
            SessionContextConfig off = new SessionContextConfig();
            off.layeredCompactionEnabled = false;
            off.toolBudgetEnabled = false;
            applySessionContextConfig(off);
        }
        @Override public boolean shouldCompress(List<Message> messages) { return shouldCompress; }
        @Override public int autoCompressAtTokens() { return autoCompressAt; }
        @Override public boolean lastCompressAttempted() { return attempted; }
        @Override public boolean lastCompressRateLimited() { return rateLimited; }
        @Override public boolean autoCompressTripped() { return tripped; }
        @Override public void noteAutoCompressOutcome(boolean ok) { outcomes.add(ok); }
        @Override public List<Message> compress(List<Message> messages, String state, String objective) { return run(); }
        @Override public List<Message> compressForRecovery(List<Message> messages, String state, String objective) { return run(); }
        @Override public List<Message> compressNewestForRecovery(List<Message> messages, String state, String objective) { return run(); }
        private List<Message> run() {
            compressCalls++;
            return new ArrayList<Message>(result);
        }
    }

    private static final Object TOKEN = new Object();

    /** 假宿主：记下压缩服务经宿主做过的每件事；保护开关由测试翻转。 */
    private static final class FakeHost implements CompactionHost {
        final Session session;
        final LlmClient llm = new FakeLlmClient();
        final String dir;
        ContextManager contextManager;
        final List<String> warnings = new ArrayList<String>(), hooks = new ArrayList<String>();
        final List<Boolean> compressing = new ArrayList<Boolean>();
        final AgentUi ui = new AgentUi() { @Override public void onWarning(String message) { warnings.add(message); } };
        final SessionHooks sessionHooks;
        int statsPushed, persisted, configured, lastIneffective = -1;
        boolean fenceValid = true, interrupted, scheduledTurn, pendingSupplements, handoffPending;
        boolean historyRetrievalPending = true, memoryRecallPending, recallsHistory, compactRestore, memoryCompact;
        boolean refillGuard = true;
        String recallText = "";
        FakeHost(String dir) throws Exception {
            this.dir = dir;
            session = Session.create(dir, "fake");
            sessionHooks = new SessionHooks(new Workspace(dir));
        }
        @Override public Session session() { return session; }
        @Override public ContextManager contextManager() { return contextManager; }
        @Override public LlmClient llmClient() { return llm; }
        @Override public AgentUi ui() { return ui; }
        @Override public Workspace workspace() { return new Workspace(dir); }
        @Override public SessionStore store() { return null; }
        @Override public Object newFenceToken() { return TOKEN; }
        @Override public boolean fenceTokenMatches(Object token) { return token == TOKEN && fenceValid; }
        @Override public Object artifactFence() { return this; }
        @Override public boolean compactRestoreEnabled() { return compactRestore; }
        @Override public boolean sessionMemoryCompactEnabled() { return memoryCompact; }
        @Override public boolean refillGuardEnabled() { return refillGuard; }
        @Override public int lastIneffectiveAutoCompressTokens() { return lastIneffective; }
        @Override public void setLastIneffectiveAutoCompressTokens(int tokens) { lastIneffective = tokens; }
        @Override public boolean historyRetrievalPending() { return historyRetrievalPending; }
        @Override public void setHistoryRetrievalPending(boolean pending) { historyRetrievalPending = pending; }
        @Override public boolean memoryRecallPending() { return memoryRecallPending; }
        @Override public void setMemoryRecallPending(boolean pending) { memoryRecallPending = pending; }
        @Override public String recallUserText() { return recallText; }
        @Override public boolean explicitHistoryRecall(String text) { return recallsHistory; }
        @Override public void setCompactionHandoffPending(boolean pending) { handoffPending = pending; }
        @Override public String runCcHook(String event, JsonObject payload) { hooks.add(event); return null; }
        @Override public SessionHooks sessionHooks() { return sessionHooks; }
        @Override public JsonObject hookMetadata() { return new JsonObject(); }
        @Override public void persistSession() { persisted++; }
        @Override public void appendLive(Message message) { warnings.add("appendLive:" + message.role); }
        @Override public boolean scheduledTurn() { return scheduledTurn; }
        @Override public boolean interrupted() { return interrupted; }
        @Override public boolean hasPendingSupplements() { return pendingSupplements; }
        @Override public void configureTaskContext() { configured++; }
        @Override public void notifyCompressing(boolean active) { compressing.add(active); }
        @Override public void pushContextStats() { statsPushed++; }
    }

    private static Message summary() {
        Message m = Message.assistant(SUMMARY); m.summary = true; return m;
    }
    private static Message big() {
        char[] c = new char[30000]; Arrays.fill(c, '字'); return Message.assistant(new String(c));
    }

    /** 一段带任务锚点的历史 + 可编程上下文管理器（默认压缩成一条摘要）。 */
    private FakeHost host() throws Exception {
        FakeHost h = new FakeHost(tmp.getRoot().getPath());
        ScriptedContext context = new ScriptedContext(h.llmClient());
        context.result = new ArrayList<Message>(Collections.singletonList(summary()));
        h.contextManager = context;
        h.session.taskState.begin("当前任务", true);
        h.session.messages.add(Message.realUser("当前任务"));
        h.session.messages.add(Message.assistant("第一轮回复"));
        return h;
    }
    private static ScriptedContext context(FakeHost h) { return (ScriptedContext) h.contextManager; }

    /** 连续 4 轮都到阈值并被采纳：第 4 次采纳（= 第 3 次快速回填）时挂起，只提示一次。 */
    private static void trip(FakeHost h, CompactionService service) {
        for (int i = 0; i < 4; i++) assertFalse(service.maybeAutoCompact(5000 + i * 1100));
    }

    @Test public void threeRapidRefillsSuspendAutoCompactionWithoutTouchingHistory() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        CompactionService service = new CompactionService(h);
        for (int i = 0; i < 3; i++) {
            assertFalse(service.maybeAutoCompact(5000 + i * 1100));
            assertEquals("前 3 次采纳（含 2 次快速回填）不挂起：" + h.warnings, 0, adviceCount(h.warnings));
        }
        assertEquals(3, context(h).compressCalls);

        assertFalse("第 4 次采纳 = 第 3 次快速回填：照常采纳、随后挂起", service.maybeAutoCompact(8300));
        assertEquals(4, context(h).compressCalls);
        assertEquals("挂起提示只出现一次", 1, adviceCount(h.warnings));
        assertEquals(Collections.nCopies(4, Boolean.TRUE), context(h).outcomes);

        // 挂起之后：不再尝试压缩、不碰历史、不碰压缩前归档（没有新的归档 / 持久化 / Hook / 压缩提示）
        List<Message> live = h.session.messages;
        h.session.messages.add(Message.assistant("挂起前的最后一轮成功回复"));
        int persisted = h.persisted, hooks = h.hooks.size(), compressing = h.compressing.size(),
                stats = h.statsPushed, outcomes = context(h).outcomes.size();
        for (int i = 0; i < 5; i++) {
            assertFalse("挂起后不要求重进本轮，也不挡这一轮", service.maybeAutoCompact(9000 + i * 1100));
        }
        assertEquals("挂起后不再调压缩", 4, context(h).compressCalls);
        assertSame("历史列表原样", live, h.session.messages);
        assertEquals("最后一轮成功内容还在", 1, countContent(h.session.messages, "挂起前的最后一轮成功回复"));
        assertEquals(persisted, h.persisted);
        assertEquals(hooks, h.hooks.size());
        assertEquals(compressing, h.compressing.size());
        assertEquals(stats, h.statsPushed);
        assertEquals(outcomes, context(h).outcomes.size());
        assertEquals("提示不重复", 1, adviceCount(h.warnings));
    }

    private static int countContent(List<Message> messages, String content) {
        int n = 0;
        for (Message m : messages) if (content.equals(m.content)) n++;
        return n;
    }

    @Test public void manualCompactStillWorksAfterSuspensionAndRearmsAutoCompaction() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        CompactionService service = new CompactionService(h);
        trip(h, service);
        assertEquals(1, adviceCount(h.warnings));
        assertEquals(4, context(h).compressCalls);

        service.compactNow();                                               // 用户显式 /compact
        assertEquals("手动压缩照常可用", 5, context(h).compressCalls);
        assertTrue(h.warnings.toString(), containsPrefix(h.warnings, "已压缩上下文（"));
        assertEquals("手动压缩不再给挂起提示", 1, adviceCount(h.warnings));

        assertFalse(service.maybeAutoCompact(9000));                        // 显式重置后自动压缩恢复
        assertEquals("重置后自动压缩重新可用", 6, context(h).compressCalls);
        assertEquals("重置后第一次采纳不是快速回填", 1, adviceCount(h.warnings));
        assertFalse(service.maybeAutoCompact(10100));
        assertFalse(service.maybeAutoCompact(11200));
        assertEquals("重置后要再连续 3 次快速回填才再挂起", 1, adviceCount(h.warnings));
    }

    private static boolean containsPrefix(List<String> warnings, String prefix) {
        for (String w : warnings) if (w.startsWith(prefix)) return true;
        return false;
    }

    @Test public void failedAndRateLimitedAttemptsAreNotRapidRefills() throws Exception {
        FakeHost h = host();
        ScriptedContext context = context(h);
        context.shouldCompress = true;
        CompactionService service = new CompactionService(h);

        assertFalse(service.maybeAutoCompact(5000));                        // 轮 1：采纳
        assertEquals(1, context.compressCalls);

        // 轮 2~4：429/529 限流导致压缩没压小——不算快速回填，也不进熔断
        context.result = new ArrayList<Message>(Collections.singletonList(big()));
        context.rateLimited = true;
        for (int i = 0; i < 3; i++) assertFalse(service.maybeAutoCompact(6100 + i * 1100));
        assertEquals("限流失败不记熔断：只有轮 1 那次成功", Collections.singletonList(Boolean.TRUE), context.outcomes);
        assertEquals(0, adviceCount(h.warnings));

        // 轮 5：隔了 4 轮才再成功——不是快速回填
        context.result = new ArrayList<Message>(Collections.singletonList(summary()));
        context.rateLimited = false;
        assertFalse(service.maybeAutoCompact(9400));
        assertEquals(0, adviceCount(h.warnings));

        // 轮 6~8：连续 3 次快速回填才挂起
        assertFalse(service.maybeAutoCompact(10500));
        assertFalse(service.maybeAutoCompact(11600));
        assertEquals(0, adviceCount(h.warnings));
        assertFalse(service.maybeAutoCompact(12700));
        assertEquals(1, adviceCount(h.warnings));
        assertEquals("限流失败一次都没进熔断：5 次采纳全记成功", Collections.nCopies(5, Boolean.TRUE), context.outcomes);
    }

    @Test public void nonRapidCompactionAndNormalProgressBreakTheConsecutiveCount() throws Exception {
        FakeHost h = host();
        ScriptedContext context = context(h);
        context.shouldCompress = true;
        CompactionService service = new CompactionService(h);

        for (int i = 0; i < 3; i++) assertFalse(service.maybeAutoCompact(5000 + i * 1100));   // 轮 1~3：快速 1、2
        context.shouldCompress = false;
        for (int i = 0; i < 4; i++) assertFalse(service.maybeAutoCompact(8300 + i * 1100));   // 轮 4~7：正常推进
        assertEquals("没到阈值就不压缩", 3, context.compressCalls);
        context.shouldCompress = true;
        for (int i = 0; i < 3; i++) assertFalse(service.maybeAutoCompact(12700 + i * 1100));  // 轮 8~10：重新数 0、1、2
        assertEquals(6, context.compressCalls);
        assertEquals("正常推进打断连续计数：不会挂起", 0, adviceCount(h.warnings));

        // 间隔超过 3 轮的压缩同样打断连续计数
        context.shouldCompress = false;
        for (int i = 0; i < 4; i++) assertFalse(service.maybeAutoCompact(16000 + i * 1100));  // 轮 11~14
        context.shouldCompress = true;
        for (int i = 0; i < 2; i++) assertFalse(service.maybeAutoCompact(20400 + i * 1100));  // 轮 15~16：0、1
        assertEquals("慢压缩之后只再快两次，不挂起", 0, adviceCount(h.warnings));
        assertEquals(8, context.compressCalls);
    }

    @Test public void guardSwitchOffKeepsTheOldBehaviour() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        h.refillGuard = false;                                              // compaction.refillGuard.enabled=false
        CompactionService service = new CompactionService(h);
        for (int i = 0; i < 6; i++) assertFalse(service.maybeAutoCompact(5000 + i * 1100));
        assertEquals("关掉开关：每一轮都照旧压缩", 6, context(h).compressCalls);
        assertEquals(0, adviceCount(h.warnings));
    }

    @Test public void aNewSessionStartsWithACleanGuard() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        trip(h, new CompactionService(h));
        assertEquals(1, adviceCount(h.warnings));
        // 新会话 = 新的压缩服务实例（新会话的守卫状态不继承）
        CompactionService next = new CompactionService(h);
        assertFalse(next.maybeAutoCompact(9000));
        assertEquals(5, context(h).compressCalls);
        assertEquals(1, adviceCount(h.warnings));
    }

    // ---------- 生产入口：AgentLoop.runUserTurn 的真实轮次循环 ----------

    /** 每一轮都判定「到阈值」的上下文管理器；压缩产出带任务锚点的结构化摘要（每次一份新列表）。 */
    private static final class AlwaysCompactContext extends ContextManager {
        int compressCalls;
        AlwaysCompactContext() { super(200000, .8, 2, new FakeLlmClient(), 0); }
        @Override public boolean layeredCompactionEnabled() { return false; }
        @Override public boolean shouldCompress(List<Message> messages) { return true; }
        @Override public int autoCompressAtTokens() { return 2000; }
        @Override public int estimate(List<Message> messages) {
            int n = messages.size();
            for (Message m : messages) if (m.summary) return 1000 + 100 * n;
            return 5000 + 100 * n;
        }
        @Override public List<Message> compress(List<Message> messages, String state, String objective) { return summaryOf(objective); }
        @Override public List<Message> compressForRecovery(List<Message> messages, String state, String objective) { return summaryOf(objective); }
        @Override public List<Message> compressNewestForRecovery(List<Message> messages, String state, String objective) { return summaryOf(objective); }
        private List<Message> summaryOf(String objective) {
            compressCalls++;
            String anchor = objective == null || objective.trim().isEmpty() ? "当前任务" : objective;
            Message m = Message.assistant(SUMMARY.replace("当前任务", anchor));
            m.summary = true;
            List<Message> out = new ArrayList<Message>();
            out.add(m);
            return out;
        }
    }

    private static Tool fakeReadTool() {
        return new Tool() {
            @Override public String name() { return "RefillFakeRead"; }
            @Override public String description() { return "组合 A P0-3 测试用只读工具"; }
            @Override public JsonObject schema() {
                return com.minion.core.tools.SchemaGenerator.objectSchema("组合 A P0-3 测试用只读工具", new String[]{"key"}, new String[0]);
            }
            @Override public boolean isReadOnly(JsonObject args) { return true; }
            @Override public boolean isConcurrencySafe(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) {
                return ToolResult.success("read-" + (args.has("key") ? args.get("key").getAsString() : "?"));
            }
        };
    }

    private static final String INPUT = "把这份长任务继续做完";

    private AgentLoop loopWith(Config config, FakeLlmClient llm, AlwaysCompactContext cm, List<String> warnings) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(fakeReadTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, new AgentUi() { @Override public void onWarning(String message) { warnings.add(message); } },
                cm, ws, Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 12;
        return loop;
    }

    private static void scriptToolRounds(FakeLlmClient llm, int rounds) {
        for (int i = 0; i < rounds; i++) {
            ToolCall tc = new ToolCall();
            tc.id = "call-" + i; tc.name = "RefillFakeRead"; tc.arguments = "{\"key\":\"k" + i + "\"}";
            llm.addTurnWithTools(Collections.singletonList(tc), null);
        }
        llm.addTurn("最终答复：长任务已做完");
        for (int i = 0; i < 5; i++) llm.stopStatuses.add("completed");   // 收尾核验固定放行，避免脚本外的继续轮
    }

    @Test public void agentLoopKeepsTalkingAfterTheGuardSuspendsAutoCompaction() throws Exception {
        Config config = Config.load(tmp.newFolder("cfg").toPath());           // 出厂默认：保护开启
        assertTrue("出厂默认 compaction.refillGuard.enabled=true", config.compactionRefillGuardEnabled());
        FakeLlmClient llm = new FakeLlmClient();
        scriptToolRounds(llm, 7);
        AlwaysCompactContext cm = new AlwaysCompactContext();
        List<String> warnings = new ArrayList<String>();
        AgentLoop loop = loopWith(config, llm, cm, warnings);
        try {
            RuntimeFeatureSettings.from(config).apply(loop);
            assertTrue("配置经 RuntimeFeatureSettings 写到会话", loop.compactionRefillGuardEnabled);
            loop.runUserTurn(INPUT);

            assertEquals("7 个工具轮 + 1 个答复轮，提示不挡模型请求", 8, llm.requests.size());
            assertEquals("第 4 轮挂起后不再自动压缩", 4, cm.compressCalls);
            assertEquals("挂起提示只出现一次：" + warnings, 1, adviceCount(warnings));
            assertEquals("最后一轮成功内容原样留在历史里", 1, countContent(loop.session().messages, "最终答复：长任务已做完"));
            List<String> toolResults = new ArrayList<String>();
            for (Message m : loop.session().messages) if (m.toolCallId != null) toolResults.add(m.content);
            assertTrue("挂起后的工具回执没有被丢掉：" + toolResults, toolResults.contains("read-k4"));
            assertTrue("挂起后的工具回执没有被丢掉：" + toolResults, toolResults.contains("read-k6"));

            loop.compactNow();                                               // 手动 /compact 仍可用
            assertEquals(5, cm.compressCalls);
            assertEquals(1, adviceCount(warnings));
        } finally {
            loop.shutdown();
        }
    }

    @Test public void runtimeFeatureSettingsSwitchOffRestoresOldAutoCompaction() throws Exception {
        Config config = Config.load(tmp.newFolder("cfg-off").toPath());
        config.set("compaction.refillGuard.enabled", "false");
        assertFalse(config.compactionRefillGuardEnabled());
        FakeLlmClient llm = new FakeLlmClient();
        scriptToolRounds(llm, 6);
        AlwaysCompactContext cm = new AlwaysCompactContext();
        List<String> warnings = new ArrayList<String>();
        AgentLoop loop = loopWith(config, llm, cm, warnings);
        try {
            RuntimeFeatureSettings.from(config).apply(loop);
            assertFalse(loop.compactionRefillGuardEnabled);
            loop.runUserTurn(INPUT);
            assertEquals(7, llm.requests.size());
            assertEquals("关掉开关：6 个工具轮 + 1 个答复轮，每一轮都照旧自动压缩", 7, cm.compressCalls);
            assertEquals(0, adviceCount(warnings));
        } finally {
            loop.shutdown();
        }
    }
}
