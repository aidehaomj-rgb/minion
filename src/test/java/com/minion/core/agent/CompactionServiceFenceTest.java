package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.context.ContextManager;
import com.minion.core.context.LayeredCompactor;
import com.minion.core.context.StructuredCheckpoint;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * T14-A2：压缩服务（围栏三件套 / 自动压缩决策 / 手动压缩）从 runTurn 与 AgentLoop 搬出后的独立单测——
 * 假宿主即可复跑“压缩期间归属改变则丢弃摘要”的路径与自动压缩的三种结局。
 */
public class CompactionServiceFenceTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SUMMARY =
            "【最新用户要求】当前任务\n【已完成及证据】无\n【未完成】当前任务\n【关键决定及原因】无\n【证据位置】原文\n【失败尝试】无\n【下一步】当前任务\n【不确定事项】无";

    /** 可编程的上下文管理器：是否到阈值、压缩结果、上次是否真调了模型，都由测试指定。 */
    private static final class ScriptedContext extends ContextManager {
        boolean shouldCompress, attempted = true, tripped, rateLimited;
        int autoCompressAt = 1000, compressCalls;
        Boolean lastRecovery;
        List<Message> result = new ArrayList<Message>();
        final List<Boolean> outcomes = new ArrayList<Boolean>();
        Runnable duringCompress = () -> { };
        ScriptedContext(LlmClient llm) {
            super(200000, .8, 2, llm, 0);
            // 本夹具测旧压缩路径：显式关闭 2.4.35 起默认开启的分层压缩与实时工具预算
            com.minion.core.config.SessionContextConfig off = new com.minion.core.config.SessionContextConfig();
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
        @Override public List<Message> compress(List<Message> messages, String state, String objective) { return run(false); }
        @Override public List<Message> compressForRecovery(List<Message> messages, String state, String objective) { return run(true); }
        @Override public List<Message> compressNewestForRecovery(List<Message> messages, String state, String objective) { return run(true); }
        private List<Message> run(boolean recovery) {
            compressCalls++; lastRecovery = recovery; duringCompress.run(); return result;
        }
    }

    private static final Object TOKEN = new Object();

    /** 假宿主：记下压缩服务经宿主做过的每件事；围栏是否仍有效由测试翻转。 */
    private static final class FakeHost implements CompactionHost {
        final Session session;
        final LlmClient llm = new FakeLlmClient();
        final String dir;
        ContextManager contextManager;
        final List<String> warnings = new ArrayList<String>(), hooks = new ArrayList<String>();
        final List<Integer> hookMessageCounts = new ArrayList<Integer>();
        final List<Boolean> compressing = new ArrayList<Boolean>();
        final AgentUi ui = new AgentUi() { @Override public void onWarning(String message) { warnings.add(message); } };
        final SessionHooks sessionHooks;
        int statsPushed, persisted, configured, lastIneffective = -1;
        boolean fenceValid = true, interrupted, scheduledTurn, pendingSupplements, handoffPending;
        boolean historyRetrievalPending = true, memoryRecallPending, recallsHistory, compactRestore, memoryCompact;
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
        @Override public int lastIneffectiveAutoCompressTokens() { return lastIneffective; }
        @Override public void setLastIneffectiveAutoCompressTokens(int tokens) { lastIneffective = tokens; }
        @Override public boolean historyRetrievalPending() { return historyRetrievalPending; }
        @Override public void setHistoryRetrievalPending(boolean pending) { historyRetrievalPending = pending; }
        @Override public boolean memoryRecallPending() { return memoryRecallPending; }
        @Override public void setMemoryRecallPending(boolean pending) { memoryRecallPending = pending; }
        @Override public String recallUserText() { return recallText; }
        @Override public boolean explicitHistoryRecall(String text) { return recallsHistory; }
        @Override public void setCompactionHandoffPending(boolean pending) { handoffPending = pending; }
        @Override public String runCcHook(String event, JsonObject payload) {
            hooks.add(event);
            if (payload.has("messages")) hookMessageCounts.add(payload.get("messages").getAsInt());
            return null;
        }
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

    // ---------- 围栏三件套 ----------

    @Test public void ownershipLostDuringCompressionDiscardsTheSummary() throws Exception {
        FakeHost h = host();
        List<Message> original = h.session.messages;
        CompactionService service = new CompactionService(h);
        List<Message> compacted = service.compressSnapshot(original, false);
        h.fenceValid = false;                                                 // 压缩期间任务 / 模型 / 修订 / 代次变了
        assertFalse(service.adoptCompaction(original, compacted));
        assertSame(original, h.session.messages);
        assertEquals(1, context(h).compressCalls);
        assertEquals(Boolean.FALSE, context(h).lastRecovery);                // 普通压缩，不是恢复压缩
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("旧摘要已放弃"));
        assertFalse(h.handoffPending);
    }

    @Test public void replacedContextManagerOrGrownHistoryDiscardsTheSummary() throws Exception {
        FakeHost h = host();
        List<Message> original = h.session.messages;
        CompactionService service = new CompactionService(h);
        List<Message> compacted = service.compressSnapshot(original, false);
        ScriptedContext scripted = context(h);
        h.contextManager = new ContextManager(200000, .8, 2, new FakeLlmClient(), 0);   // 压缩期间换了上下文管理器
        assertFalse(service.adoptCompaction(original, compacted));
        h.contextManager = scripted;
        original.add(Message.assistant("晚到工具事实"));                       // 条数变了，哪怕修订没变也不能采纳
        assertFalse(service.adoptCompaction(original, compacted));
        assertSame(original, h.session.messages);
    }

    @Test public void stableCompressionCommitsAndHandsOff() throws Exception {
        FakeHost h = host();
        List<Message> original = h.session.messages;
        CompactionService service = new CompactionService(h);
        List<Message> compacted = service.compressSnapshot(original, false);
        assertTrue(String.valueOf(h.warnings), service.adoptCompaction(original, compacted));
        assertNotSame(original, h.session.messages);
        assertEquals(2, h.session.messages.size());                          // 摘要 + 重新挂回的最新一条用户原话
        assertTrue(h.session.messages.get(0).summary);
        assertEquals(Message.Role.USER, h.session.messages.get(1).role);
        assertEquals("当前任务", h.session.messages.get(1).content);
        assertTrue(h.handoffPending);                                        // 下一轮请求拿到压缩交接提示
        assertEquals(1, h.persisted);
        assertEquals(Arrays.asList("PostCompact"), h.hooks);
        assertEquals(Collections.singletonList(2), h.hookMessageCounts);     // PostCompact 载荷里的消息数是压缩后的
        assertFalse(h.historyRetrievalPending);                              // 没有明确追问历史 → 压缩后不再翻旧账
        assertTrue(h.memoryRecallPending);                                   // 长期记忆与历史检索解耦，压缩后照常续接
    }

    @Test public void explicitHistoryQuestionKeepsRetrievalAcrossCompaction() throws Exception {
        FakeHost h = host();
        h.recallText = "翻一下之前那个方案的原话";
        h.recallsHistory = true;
        List<Message> original = h.session.messages;
        CompactionService service = new CompactionService(h);
        assertTrue(service.adoptCompaction(original, service.compressSnapshot(original, false)));
        assertTrue(h.historyRetrievalPending);                               // 用户明确要原文的检索权限保留
    }

    @Test public void sameListOrMissingContextManagerIsNeverAdopted() throws Exception {
        FakeHost h = host();
        List<Message> original = h.session.messages;
        CompactionService service = new CompactionService(h);
        assertFalse(service.adoptCompaction(original, original));            // 没有摘要可换
        ContextManager real = h.contextManager;
        h.contextManager = null;
        assertFalse(service.adoptCompaction(original, new ArrayList<Message>(Collections.singletonList(summary()))));
        assertSame(original, h.session.messages);
        h.contextManager = real;
    }

    @Test public void summaryWithoutTaskAnchorIsRejected() throws Exception {
        FakeHost h = host();
        h.session.messages.add(Message.realUser("继续做第二步"));              // 最新一条原话本身不含任务目标
        List<Message> original = h.session.messages;
        CompactionService service = new CompactionService(h);
        Message drift = Message.assistant(SUMMARY.replace("【最新用户要求】当前任务", "【最新用户要求】另一件事")
                .replace("【未完成】当前任务", "【未完成】另一件事").replace("【下一步】当前任务", "【下一步】另一件事"));
        drift.summary = true;
        assertFalse(service.adoptCompaction(original, new ArrayList<Message>(Collections.singletonList(drift))));
        assertSame(original, h.session.messages);
        assertTrue(String.valueOf(h.warnings), h.warnings.get(h.warnings.size() - 1).contains("未保留当前任务锚点"));
    }

    @Test public void guidanceGivenDuringTheTaskMustSurviveTheSummary() throws Exception {
        FakeHost h = host();
        h.session.taskState.addGuidance("补充要求：结果写成表格");
        List<Message> original = h.session.messages;
        CompactionService service = new CompactionService(h);
        assertFalse(service.adoptCompaction(original, service.compressSnapshot(original, false)));
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("未保留最新用户补充"));
        Message withGuidance = Message.assistant(SUMMARY + "\n用户补充：补充要求：结果写成表格");
        withGuidance.summary = true;
        context(h).result = new ArrayList<Message>(Collections.singletonList(withGuidance));
        assertTrue(service.adoptCompaction(original, service.compressSnapshot(original, false)));
    }

    // ---------- 自动压缩决策（原 runTurn P3） ----------

    @Test public void autoCompactIdleBelowThreshold() throws Exception {
        FakeHost h = host();
        CompactionService service = new CompactionService(h);
        assertFalse(service.maybeAutoCompact(500));
        assertEquals(0, context(h).compressCalls);
        assertTrue(h.compressing.isEmpty());
        assertTrue(h.hooks.isEmpty());
    }

    @Test public void autoCompactRestartsTheRoundWhenTheTicketExpiresMidCompression() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        context(h).duringCompress = () -> h.fenceValid = false;
        CompactionService service = new CompactionService(h);
        assertTrue(service.maybeAutoCompact(5000));                           // 调用方应重进本轮
        assertEquals(1, context(h).compressCalls);                           // 没有再走第二次恢复压缩
        assertTrue(context(h).outcomes.isEmpty());
        assertEquals(Arrays.asList(true, false), h.compressing);              // finally 里照常关掉压缩提示
        assertEquals(Arrays.asList("PreCompact"), h.hooks);
        assertEquals(2, h.session.messages.size());
    }

    @Test public void autoCompactAdoptsASmallerSummary() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        context(h).duringCompress = () -> h.lastIneffective = 7000;          // 上一轮留下的“上次没压动”基线
        CompactionService service = new CompactionService(h);
        assertFalse(service.maybeAutoCompact(5000));
        assertEquals(1, context(h).compressCalls);
        assertEquals(Collections.singletonList(true), context(h).outcomes);   // 熔断计数清零
        assertEquals(-1, h.lastIneffective);
        assertEquals(1, h.statsPushed);                                      // 进度圈回落
        assertEquals(2, h.session.messages.size());                          // 摘要 + 重新挂回的最新一条用户原话
        assertTrue(h.warnings.get(0).startsWith("上下文达到本地稳定性软阈值，正在自动压缩（5000/1000 token；当前安全窗口 200000）"));
    }

    @Test public void autoCompactRetriesWithRecoveryWindowThenRecordsIneffectiveness() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        context(h).result = new ArrayList<Message>(Collections.singletonList(big()));   // 压完反而更大
        CompactionService service = new CompactionService(h);
        assertFalse(service.maybeAutoCompact(5000));
        assertEquals(2, context(h).compressCalls);                           // 先普通压缩，再试更小的恢复窗口
        assertEquals(Boolean.TRUE, context(h).lastRecovery);
        assertEquals(Collections.singletonList(false), context(h).outcomes);
        assertEquals(5000, h.lastIneffective);                               // 再涨 1024 token 之前不再尝试
        assertEquals(0, h.statsPushed);
        assertEquals(2, h.session.messages.size());                          // 原历史原样保留
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("自动压缩本次未成功，将在上下文继续增长后重试"));
        assertEquals(Arrays.asList(true, false), h.compressing);
    }

    @Test public void ineffectiveBaselineSuppressesRetriesUntilContextGrows() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        h.lastIneffective = 4000;
        CompactionService service = new CompactionService(h);
        assertFalse(service.maybeAutoCompact(4000 + 1023));
        assertEquals(0, context(h).compressCalls);
        assertFalse(service.maybeAutoCompact(4000 + 1024));
        assertEquals(1, context(h).compressCalls);
    }

    @Test public void nothingToCompressAndTrippedBreakerAreWordedDifferently() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        context(h).attempted = false;                                        // 根本没调模型：没有可压缩的历史
        context(h).tripped = true;
        context(h).result = new ArrayList<Message>(Collections.singletonList(big()));
        new CompactionService(h).maybeAutoCompact(5000);
        assertTrue(h.warnings.get(h.warnings.size() - 2).contains("本会话已停用自动压缩（熔断）"));
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("暂时没有可自动压缩的历史"));
    }

    /** 2026-12-03：压缩请求因限流/过载（429/529）失败不计入熔断——内网限流时压缩会无故熔断整个会话 */
    @Test public void rateLimitedCompressionFailureDoesNotCountTowardTheBreaker() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        context(h).rateLimited = true;
        context(h).result = new ArrayList<Message>(Collections.singletonList(big()));   // 没压小
        new CompactionService(h).maybeAutoCompact(5000);
        assertTrue("限流失败不记熔断", context(h).outcomes.isEmpty());
        assertEquals("上次没压动的基线照记，上下文再涨 1024 才重试", 5000, h.lastIneffective);
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("限流/过载"));
        assertTrue(h.warnings.toString(), !h.warnings.toString().contains("已停用自动压缩"));

        // 同一场失败换成非限流：仍按熔断计数
        context(h).rateLimited = false;
        h.lastIneffective = -1;
        new CompactionService(h).maybeAutoCompact(5000);
        assertEquals(Collections.singletonList(false), context(h).outcomes);
    }

    /** 熔断自动复位后，下一次压缩决策把提示显示出来，且只显示一次（ContextManager 自己不碰界面） */
    @Test public void autoResetNoticeIsShownOnceAtTheNextDecision() throws Exception {
        FakeHost h = host();
        final ContextManager real = new ContextManager(200000, .8, 2, h.llmClient(), 0) {
            @Override public boolean shouldCompress(List<Message> messages) { return false; }
        };
        for (int i = 0; i < 3; i++) real.noteAutoCompressOutcome(false);
        assertTrue(real.autoCompressTripped());
        List<Message> history = h.session.messages;
        for (int i = 0; i < 5; i++) real.observeRequestTokens(history, history, 0, 1000);
        assertFalse(real.autoCompressTripped());
        h.contextManager = real;
        assertFalse(new CompactionService(h).maybeAutoCompact(5000));
        assertTrue(h.warnings.toString(), h.warnings.get(0).contains("熔断已复位"));
        assertFalse(new CompactionService(h).maybeAutoCompact(5000));
        assertEquals("提示只显示一次", 1, h.warnings.size());
    }

    @Test public void sessionMemoryPathFallsBackToFullCompressionWithoutCache() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        h.memoryCompact = true;                                              // 开了会话记忆辅助，但磁盘上没有缓存
        new CompactionService(h).maybeAutoCompact(5000);
        assertEquals(1, context(h).compressCalls);
        assertEquals(2, h.session.messages.size());                          // 摘要 + 重新挂回的最新一条用户原话
    }

    @Test public void sessionMemoryCacheIsReusedThroughACompactionTicket() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        h.memoryCompact = true;
        h.session.messages.add(1, big()); h.session.messages.add(2, big()); // 长历史放在被替换的前缀里
        h.session.messages.add(Message.assistant("第二轮回复"));             // 尾窗（最近 2 条）保持很短
        int keep=context(h).keepRecentWindow();
        int covered=Math.max(0,h.session.messages.size()-keep);
        new com.minion.core.context.SessionMemoryCompact(h.dir).store(
                SUMMARY + "\n【缓存记忆】初步梳理",
                com.minion.core.context.SessionMemoryCompact.hashOf(h.session.messages,covered),
                covered, "当前任务");
        new CompactionService(h).maybeAutoCompact(5000);                     // 没经 compressSnapshot：围栏票为空，不能空指针
        assertEquals("复用缓存时不再调模型压缩", 0, context(h).compressCalls);
        assertTrue(h.warnings.toString(), h.session.messages.get(0).summary && h.session.messages.get(0).content.contains("缓存记忆"));
        assertEquals(Collections.singletonList(true), context(h).outcomes);
        assertEquals(1, h.statsPushed);
    }

    @Test public void sessionMemoryCacheCannotBypassAStaleFence() throws Exception {
        FakeHost h = host();
        context(h).shouldCompress = true;
        h.memoryCompact = true;
        h.session.messages.add(1, big()); h.session.messages.add(2, big());
        h.session.messages.add(Message.assistant("第二轮回复"));
        int covered=Math.max(0,h.session.messages.size()-context(h).keepRecentWindow());
        new com.minion.core.context.SessionMemoryCompact(h.dir).store(
                SUMMARY+"\n【缓存记忆】不得提交",
                com.minion.core.context.SessionMemoryCompact.hashOf(h.session.messages,covered),
                covered,"当前任务");
        List<Message> original=h.session.messages;
        h.fenceValid=false;
        assertTrue("围栏失效时应要求调用方重进本轮",
                new CompactionService(h).maybeAutoCompact(5000));
        assertSame("缓存命中也不得绕过归属栅栏",original,h.session.messages);
        assertEquals(0,context(h).compressCalls);
        assertTrue(context(h).outcomes.isEmpty());
    }

    // ---------- 手动压缩 ----------

    @Test public void manualCompactWithoutContextManagerOnlyWarns() throws Exception {
        FakeHost h = host();
        h.contextManager = null;
        new CompactionService(h).compactNow();
        assertEquals(1, h.configured);                                       // 仍先对齐任务上下文
        assertEquals(Collections.singletonList("未启用上下文压缩"), h.warnings);
        assertTrue(h.compressing.isEmpty());
        assertEquals(0, h.statsPushed);
    }

    @Test public void manualCompactReportsShrunkContext() throws Exception {
        FakeHost h = host();
        new CompactionService(h).compactNow();
        assertEquals(Boolean.TRUE, context(h).lastRecovery);                 // 手动压缩不受自动阈值限制
        assertEquals(Arrays.asList(true, false), h.compressing);
        assertEquals(1, h.statsPushed);
        assertEquals(2, h.session.messages.size());                          // 摘要 + 重新挂回的最新一条用户原话
        assertTrue(h.warnings.get(0).startsWith("已压缩上下文（"));
        assertTrue(h.warnings.get(0).contains(" → ") && h.warnings.get(0).endsWith(" token，历史摘要已置前）"));
    }

    @Test public void manualCompactDistinguishesModelFailureFromNothingToCompact() throws Exception {
        FakeHost h = host();
        context(h).result = new ArrayList<Message>(Collections.singletonList(big()));   // 没压小：不采纳
        new CompactionService(h).compactNow();
        assertTrue(h.warnings.toString().contains("压缩失败（模型调用异常）"));   // 采纳被拒的说明在前，结论在后
        context(h).attempted = false;
        new CompactionService(h).compactNow();
        assertTrue(h.warnings.toString().contains("暂无可压缩内容"));
        assertEquals(Arrays.asList(true, false, true, false), h.compressing);
        assertEquals(2, h.statsPushed);                                      // 压没成都推送统计
        assertEquals(2, h.session.messages.size());
    }

    // ---------- 分层压缩的生产自动入口：按阈值决定微压缩还是完整摘要（P1-1） ----------

    private static String filler(int chars, char c) {
        char[] b = new char[chars]; Arrays.fill(b, c); return new String(b);
    }

    private static int countWhere(List<Message> messages, java.util.function.Predicate<Message> test) {
        int n = 0;
        for (Message m : messages) if (test.test(m)) n++;
        return n;
    }

    private static int countContent(List<Message> messages, String content) {
        return countWhere(messages, m -> content.equals(m.content));
    }

    private static int countFactBlocks(List<Message> messages) {
        return countWhere(messages, m -> m.content != null && m.content.startsWith(LayeredCompactor.FACT_BLOCK_HEADER));
    }

    /** 分层压缩开启的真实上下文管理器（窗口很小）+ 五轮大回执工具调用，回执都落在保留窗之外。 */
    private FakeHost layeredHost(int fullTriggerTokens) throws Exception {
        FakeHost h = new FakeHost(tmp.newFolder().getPath());
        ContextManager cm = new ContextManager(20000, .8, 24, h.llmClient(), 0);
        com.minion.core.config.SessionContextConfig cfg = new com.minion.core.config.SessionContextConfig();
        cfg.layeredCompactionEnabled = true;
        cfg.layeredFullTriggerTokens = fullTriggerTokens;
        cfg.layeredKeepRecentMessages = 2;
        cm.applySessionContextConfig(cfg);
        cm.configureLayeredSession(h.session.id, null, new java.io.File(h.dir).toPath());
        h.contextManager = cm;
        h.session.taskState.begin("当前任务", true);
        h.session.messages.add(Message.realUser("当前任务"));
        for (int i = 0; i < 5; i++) {
            com.minion.core.llm.ToolCall tc = new com.minion.core.llm.ToolCall();
            tc.id = "auto-" + i; tc.name = "Read"; tc.type = "function"; tc.arguments = "{}";
            Message call = Message.assistant("第 " + i + " 轮");
            call.toolCalls = new ArrayList<com.minion.core.llm.ToolCall>(Collections.singletonList(tc));
            h.session.messages.add(call);
            h.session.messages.add(Message.toolResult(tc.id, "Read", "BIG_" + i + " " + filler(30000, (char) ('a' + i)), true));
        }
        return h;
    }

    @Test public void layeredAutoCompactBelowTheFullThresholdKeepsEveryMessageAndIsAdoptable() throws Exception {
        FakeHost h = layeredHost(20000);
        ContextManager cm = (ContextManager) h.contextManager;
        List<Message> before = h.session.messages;
        int beforeTokens = cm.estimate(before);
        CompactionService service = new CompactionService(h);

        List<Message> micro = service.compressSnapshot(before, false);
        assertEquals("微压缩后不到完整摘要阈值，生产入口不该强制全量", "micro", cm.lastLayeredResult().stage);
        assertNull(StructuredCheckpoint.validate(micro));                  // 生产采纳闸要求有结构化摘要
        int afterTokens = cm.estimate(micro);
        assertTrue("after=" + afterTokens + " before=" + beforeTokens, afterTokens < beforeTokens);
        // 不删消息：用户原话与五条 tool_call / 回执都还在，且各只有一份
        assertEquals(1, countContent(micro, "当前任务"));
        List<String> declared = new ArrayList<String>(), answered = new ArrayList<String>();
        for (Message m : micro) {
            if (m.toolCalls != null) for (com.minion.core.llm.ToolCall c : m.toolCalls) declared.add(c.id);
            if (m.role == Message.Role.TOOL) answered.add(m.toolCallId);
        }
        assertEquals(java.util.Arrays.asList("auto-0", "auto-1", "auto-2", "auto-3", "auto-4"), declared);
        assertEquals(declared, answered);
        assertEquals(1, countFactBlocks(micro));
        assertEquals(1, countWhere(micro, m -> m.summary));
        for (Message m : micro)
            if ("当前任务".equals(m.content))
                assertSame("最新用户原话保留原对象，采纳时不会再挂一份", before.get(0), m);

        assertTrue(String.valueOf(h.warnings), service.adoptCompaction(before, micro));
        assertEquals("当前任务", 1, countContent(h.session.messages, "当前任务"));
        assertEquals(1, countFactBlocks(h.session.messages));
        assertTrue(cm.estimate(h.session.messages) < beforeTokens);

        // 采纳后再压一次：旧强事实块的事实已并入新块，块数与摘要数都不累积
        List<Message> again = service.compressSnapshot(h.session.messages, false);
        assertEquals("micro", cm.lastLayeredResult().stage);
        assertEquals(1, countFactBlocks(again));
        assertEquals(1, countWhere(again, m -> m.summary));
        assertEquals(1, countContent(again, "当前任务"));
    }

    @Test public void layeredAutoCompactAtTheFullThresholdUpgradesToFullSummary() throws Exception {
        FakeHost h = layeredHost(1);
        ContextManager cm = (ContextManager) h.contextManager;
        List<Message> before = h.session.messages;
        CompactionService service = new CompactionService(h);

        List<Message> full = service.compressSnapshot(before, false);
        assertEquals("full", cm.lastLayeredResult().stage);
        assertNull(StructuredCheckpoint.validate(full));
        assertTrue(service.adoptCompaction(before, full));
        assertEquals(1, countContent(h.session.messages, "当前任务"));
    }

    @Test public void layeredAutoCompactDecisionAdoptsTheMicroResultThroughTheProductionPath() throws Exception {
        FakeHost h = layeredHost(20000);
        ContextManager cm = (ContextManager) h.contextManager;
        List<Message> original = h.session.messages;
        int beforeTokens = cm.estimate(original);
        assertTrue("窗口小到会触发自动压缩: " + beforeTokens + "/" + cm.autoCompressAtTokens(), cm.shouldCompress(original));

        assertFalse(new CompactionService(h).maybeAutoCompact(beforeTokens));
        assertNotSame(original, h.session.messages);
        assertEquals("micro", cm.lastLayeredResult().stage);
        assertTrue(cm.estimate(h.session.messages) + " < " + beforeTokens, cm.estimate(h.session.messages) < beforeTokens);
        assertEquals(1, countContent(h.session.messages, "当前任务"));
        assertEquals(1, countFactBlocks(h.session.messages));
        assertTrue(h.handoffPending);
        assertTrue(h.warnings.toString().contains("正在自动压缩"));
    }
}
