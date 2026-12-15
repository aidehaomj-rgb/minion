package com.minion.core.agent;

import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.SideQuery;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 运行时设置（2026-12-13 WP2）：界面与无界面共用同一份「读配置 → 写到会话」。
 * 这里核对每一项都真的写到了会话上，以及两个运行面之间的差异只有登记过的那一处。
 */
public class RuntimeFeatureSettingsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 每个键都给一个与出厂值不同的值 */
    private static final String OVERRIDES = "agent.child.roundLimit=7\n"
            + "agent.child.maxEmptyRounds=4\n"
            + "memory.episodes.enabled=false\n"
            + "memory.llmRecall.enabled=true\n"
            + "memory.llmRecall.timeoutMs=2500\n"
            + "memory.llmRecall.maxTokens=128\n"
            + "retry.profile=cc\n"
            + "llm.autoContinue.enabled=false\n"
            + "llm.escalatedMaxTokens=12345\n"
            + "llm.maxContinueRecovery=3\n"
            + "budget.enabled=false\n"
            + "tools.parallel.metadataDriven=true\n"
            + "agent.coordinatorMode=true\n"
            + "agent.childConcurrency=3\n"
            + "agent.child.worktreeSelfTest=false\n"
            + "sidequery.rateLimitBudgetMs=9999\n"
            + "agent.child.maxTokensPerRun=123456\n"
            + "agent.admission.enabled=false\n"
            + "agent.child.readLockWaitMs=3000\n"
            + "agent.child.permissionBubble=false\n"
            + "agent.child.transcript.snapshotEvery=5\n"
            + "agent.run.maxTokens=111\n"
            + "agent.run.maxWallMillis=1000\n"
            + "agent.run.maxRequests=50\n"
            + "agent.run.maxChildren=5\n"
            + "agent.run.maxManualRetries=2\n"
            + "agent.worktree.timeoutMs=90000\n"
            + "checkpoint.maxEntries=55\n"
            + "compact.sessionMemory.enabled=true\n"
            + "toolSummary.enabled=true\n"
            + "microcompact.enabled=true\n"
            + "microcompact.idleMinutes=9\n"
            + "compact.restore.enabled=false\n"
            + "autocompact.formula=true\n"
            + "toolResults.budget.enabled=true\n"
            + "toolResults.budget.chars=1500\n"
            + "autocompact.resetAfterTurns=2\n"
            + "context.preservePrefixCache=false\n"
            + "tools.schemaRouter.enabled=true\n"
            + "cost.tracking.enabled=false\n"
            + "cost.cachebreak.detect=false\n"
            + "agent.resumeOnChildReturn=true\n"
            + "agent.noProgressReminder=model\n"
            + "agent.noProgressReminder.firstMinutes=7\n"
            + "agent.noProgressReminder.maxMinutes=90\n"
            + "browser.subagent.auto=false\n";

    private Config config(String external) throws IOException {
        Path dir = tmp.newFolder().toPath();
        if (external != null) Files.write(dir.resolve("config.properties"), external.getBytes(StandardCharsets.UTF_8));
        return Config.load(dir);
    }

    private AgentLoop loop() throws IOException {
        Path work = tmp.newFolder().toPath();
        Session session = Session.create(work.toString(), "m");
        return new AgentLoop(new FakeLlmClient(), new ToolRegistry(), new SystemPromptBuilder(""),
                new ConfirmGate(config(null), new com.minion.core.cli.HeadlessConfirmUi(true)), new AgentUi() { },
                new ContextManager(8192, 0.8, 50, new FakeLlmClient(), 0), new Workspace(work.toString()), session);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void assertSettingsWritten(AgentLoop loop, RuntimeFeatureSettings s) throws Exception {
        assertEquals(s.childRoundLimit, loop.childRoundLimit);
        assertEquals(s.childMaxEmptyRounds, loop.childMaxEmptyRounds);
        assertEquals(s.episodeMemoryEnabled, loop.episodeMemoryEnabled);
        assertEquals(s.llmRecallEnabled, loop.llmRecallEnabled);
        // WP6：精排请求的整次墙钟超时与输出上限
        assertEquals(s.llmRecallTimeoutMs, loop.llmRecallTimeoutMs());
        assertEquals(s.llmRecallMaxTokens, loop.llmRecallMaxTokens());
        assertSame(s.retryPolicy, loop.retryPolicy);
        assertEquals(s.llmAutoContinue, loop.llmAutoContinue);
        assertEquals(s.llmEscalatedMaxTokens, loop.llmEscalatedMaxTokens);
        assertEquals(s.llmMaxContinueRecovery, loop.llmMaxContinueRecovery);
        assertEquals(s.budgetEnabled, loop.budgetEnabled);
        assertEquals(s.toolsParallelMetadataDriven, loop.toolsParallelMetadataDriven);
        assertEquals(s.coordinatorMode, loop.coordinatorMode);
        assertEquals(s.childConcurrency, loop.childConcurrency);
        assertEquals(s.childWorktreeSelfTest, loop.childWorktreeSelfTest);
        assertEquals(s.childMaxTokensPerRun, loop.childMaxTokensPerRun);
        assertEquals(s.admissionEnabled, loop.admissionEnabled);
        assertEquals(s.childReadLockWaitMs, loop.childReadLockWaitMs);
        assertEquals(s.childPermissionBubble, loop.childPermissionBubble);
        assertEquals(s.childTranscriptSnapshotEvery, loop.childTranscriptSnapshotEvery);
        assertEquals(s.runMaxChildren, loop.runBudget.maxChildren());
        assertEquals(s.runMaxManualRetries, loop.runBudget.maxManualRetries());
        assertEquals(s.sessionMemoryCompactEnabled, loop.sessionMemoryCompactEnabled);
        assertEquals(s.toolSummaryEnabled, loop.toolSummaryEnabled);
        assertEquals(s.microcompactEnabled, loop.microcompactEnabled);
        assertEquals(s.microcompactIdleMinutes, loop.microcompactIdleMinutes);
        assertEquals(s.compactRestoreEnabled, loop.compactRestoreEnabled);
        assertEquals(s.costTrackingEnabled, loop.costTrackingEnabled);
        assertEquals(s.cacheBreakDetectEnabled, loop.cacheBreakDetectEnabled);
        assertEquals(s.schemaRouterEnabled, loop.schemaRouterEnabled());
        // WP13：空闲续接与无进展提醒（配置里的阈值换算成毫秒写到提醒逻辑上；off = 没有提醒逻辑、也没有节拍）
        assertEquals(s.resumeOnChildReturn, loop.resumeOnChildReturn);
        assertEquals(s.noProgressReminder, loop.activeNoProgressReminder() == null ? "off"
                : loop.noProgressReminderToModel() ? "model" : "ui");
        if (loop.activeNoProgressReminder() != null) {
            assertEquals(s.noProgressReminderFirstMinutes * 60_000L, loop.activeNoProgressReminder().firstMillis());
            assertEquals(Math.max(s.noProgressReminderFirstMinutes, s.noProgressReminderMaxMinutes) * 60_000L,
                    loop.activeNoProgressReminder().maxMillis());
        }
        assertEquals(loop.activeNoProgressReminder() != null, loop.noProgressCheckScheduled());
        // 内网浏览器方案 BR12：主 Agent 的「派 browser 子 Agent」规则开关
        assertEquals(s.browserSubagentAuto, loop.browserSubagentAuto);
    }

    private static void assertContextWritten(ContextManager cm, RuntimeFeatureSettings s) throws Exception {
        assertEquals(s.autocompactResetAfterTurns, cm.autoCompressResetAfterTurns());
        assertEquals(s.autocompactFormula, field(cm, "autocompactFormula"));
        assertEquals(s.toolResultsBudgetEnabled, field(cm, "toolResultBudgetEnabled"));
        assertEquals(Math.max(500, s.toolResultsBudgetChars), field(cm, "toolResultBudgetChars"));
        assertEquals(s.preservePrefixCache, cm.preservePrefixCache());
    }

    /** 每一项都从配置读到、并写到了会话与上下文管理器上（包括进程级的三项：检查点保留条数、worktree 超时、侧路限流预算） */
    @Test public void everyConfiguredValueReachesTheSession() throws Exception {
        int retain = CheckpointStore.retain();
        long sideBudget = SideQuery.rateLimitBudgetMs();
        AgentLoop loop = loop();
        try {
            Config config = config(OVERRIDES);
            RuntimeFeatureSettings gui = RuntimeFeatureSettings.from(config);
            assertTrue("界面不扣任何键", gui.heldBack.isEmpty());
            assertEquals("cc 复刻策略", 10, gui.retryPolicy.maxAttempts);
            gui.apply(loop);
            gui.applyContext(loop.contextManager());
            assertSettingsWritten(loop, gui);
            assertContextWritten(loop.contextManager(), gui);
            assertEquals(55, CheckpointStore.retain());
            assertEquals(9999L, SideQuery.rateLimitBudgetMs());
        } finally {
            loop.shutdown();
            CheckpointStore.retain(retain);
            SideQuery.configureRateLimitRetry(RetryPolicy.transientErrors(), sideBudget);
            ChildTaskIsolation.setWorktreeTimeoutMs(120000L);
        }
    }

    /** 两个运行面之间只有登记过的差异：无界面扣下 tools.parallel.metadataDriven（沿用按工具名判定的旧调度），其余逐项相同 */
    @Test public void headlessAndGuiDifferOnlyByTheRegisteredHoldBack() throws Exception {
        Config config = config(OVERRIDES);
        RuntimeFeatureSettings gui = RuntimeFeatureSettings.from(config), headless = RuntimeFeatureSettings.forHeadless(config);
        assertEquals(com.minion.core.agent.RuntimeFeatureSettings.HEADLESS_HELD_BACK, headless.heldBack);
        assertTrue(RuntimeFeatureSettings.HEADLESS_HELD_BACK.contains("tools.parallel.metadataDriven"));
        assertTrue("界面按配置：元数据驱动并行", gui.toolsParallelMetadataDriven);
        assertFalse("无界面沿用旧调度", headless.toolsParallelMetadataDriven);

        int retain = CheckpointStore.retain();
        long sideBudget = SideQuery.rateLimitBudgetMs();
        AgentLoop guiLoop = loop(), headlessLoop = loop();
        try {
            gui.apply(guiLoop);
            headless.apply(headlessLoop);
            assertSettingsWritten(headlessLoop, headless);
            assertEquals(gui.childConcurrency, headlessLoop.childConcurrency);
            assertEquals(gui.childMaxTokensPerRun, headlessLoop.childMaxTokensPerRun);
            assertEquals("出厂的子 Agent 并行度与 token 兜底在无界面同样生效", 3, headlessLoop.childConcurrency);
            assertEquals(123456L, headlessLoop.childMaxTokensPerRun);
            assertTrue(guiLoop.toolsParallelMetadataDriven);
            assertFalse(headlessLoop.toolsParallelMetadataDriven);
            // WP13 的两项不在扣下清单里：无界面按同一份配置生效
            assertTrue(headlessLoop.resumeOnChildReturn);
            assertEquals("model", headlessLoop.activeNoProgressReminder() == null ? "off"
                    : headlessLoop.noProgressReminderToModel() ? "model" : "ui");
            assertEquals(7 * 60_000L, headlessLoop.activeNoProgressReminder().firstMillis());
        } finally {
            guiLoop.shutdown();
            headlessLoop.shutdown();
            CheckpointStore.retain(retain);
            SideQuery.configureRateLimitRetry(RetryPolicy.transientErrors(), sideBudget);
            ChildTaskIsolation.setWorktreeTimeoutMs(120000L);
        }
    }

    /** WP13 两项默认关：出厂配置应用上去，空闲不自动续接、没有无进展提醒（也没有节拍线程） */
    @Test public void factoryConfigLeavesChildReturnResumeAndNoProgressReminderOff() throws Exception {
        RuntimeFeatureSettings factory = RuntimeFeatureSettings.from(config(null));
        assertEquals("off", factory.noProgressReminder);
        assertEquals(15L, factory.noProgressReminderFirstMinutes);
        assertEquals(240L, factory.noProgressReminderMaxMinutes);
        assertFalse(factory.resumeOnChildReturn);
        AgentLoop applied = loop();
        try {
            factory.apply(applied);
            assertSettingsWritten(applied, factory);
            assertFalse(applied.resumeOnChildReturn);
            assertNull(applied.activeNoProgressReminder());
            assertFalse(applied.noProgressCheckScheduled());
        } finally {
            applied.shutdown();
        }
    }

    /** 出厂配置下，无界面相对以前多出来的三项（都是收紧）：子 Agent 并行度 4 → 2、单次 token 上限 不限 → 300 万；
     *  其余各项的硬编码默认本来就等于出厂值，应用前后不变 */
    @Test public void factoryConfigOnlyTightensTwoHeadlessDefaults() throws Exception {
        RuntimeFeatureSettings factory = RuntimeFeatureSettings.forHeadless(config(null));
        AgentLoop fresh = loop();                       // 硬编码默认
        AgentLoop applied = loop();
        factory.apply(applied);
        assertEquals("AgentLoop 的硬编码默认", 4, fresh.childConcurrency);
        assertEquals(2, applied.childConcurrency);
        assertEquals(0L, fresh.childMaxTokensPerRun);
        assertEquals(3_000_000L, applied.childMaxTokensPerRun);
        assertEquals(fresh.llmMaxContinueRecovery, applied.llmMaxContinueRecovery);
        assertEquals(fresh.budgetEnabled, applied.budgetEnabled);
        assertEquals(fresh.childWorktreeSelfTest, applied.childWorktreeSelfTest);
        assertEquals(fresh.admissionEnabled, applied.admissionEnabled);
        assertEquals(fresh.childReadLockWaitMs, applied.childReadLockWaitMs);
        assertEquals(fresh.childPermissionBubble, applied.childPermissionBubble);
        assertEquals(fresh.childTranscriptSnapshotEvery, applied.childTranscriptSnapshotEvery);
        assertEquals(fresh.sessionMemoryCompactEnabled, applied.sessionMemoryCompactEnabled);
        assertEquals(fresh.toolSummaryEnabled, applied.toolSummaryEnabled);
        assertEquals(fresh.microcompactEnabled, applied.microcompactEnabled);
        assertEquals(fresh.microcompactIdleMinutes, applied.microcompactIdleMinutes);
        assertEquals(fresh.compactRestoreEnabled, applied.compactRestoreEnabled);
        assertEquals(fresh.llmAutoContinue, applied.llmAutoContinue);
        assertEquals(fresh.llmEscalatedMaxTokens, applied.llmEscalatedMaxTokens);
        assertEquals(fresh.costTrackingEnabled, applied.costTrackingEnabled);
        assertEquals(fresh.cacheBreakDetectEnabled, applied.cacheBreakDetectEnabled);
        assertEquals(fresh.toolsParallelMetadataDriven, applied.toolsParallelMetadataDriven);
        assertEquals(fresh.llmRecallTimeoutMs(), applied.llmRecallTimeoutMs());
        assertEquals(fresh.llmRecallMaxTokens(), applied.llmRecallMaxTokens());
        assertEquals("BR12 的开关出厂是开：硬编码默认与出厂值相同", fresh.browserSubagentAuto, applied.browserSubagentAuto);
        assertTrue(applied.browserSubagentAuto);
        ChildTaskIsolation.setWorktreeTimeoutMs(120000L);
    }

    /** WP6：精排超时夹 500..30000 毫秒、输出上限夹 64..1024 token；写坏了用出厂值（5000 / 256） */
    @Test public void theRerankBudgetIsClampedAndFallsBackToTheFactoryValues() throws Exception {
        RuntimeFeatureSettings low = RuntimeFeatureSettings.from(config("memory.llmRecall.timeoutMs=10\nmemory.llmRecall.maxTokens=1\n"));
        assertEquals(500L, low.llmRecallTimeoutMs);
        assertEquals(64, low.llmRecallMaxTokens);
        RuntimeFeatureSettings high = RuntimeFeatureSettings.from(config("memory.llmRecall.timeoutMs=999999999\nmemory.llmRecall.maxTokens=999999\n"));
        assertEquals(30000L, high.llmRecallTimeoutMs);
        assertEquals(1024, high.llmRecallMaxTokens);
        RuntimeFeatureSettings factory = RuntimeFeatureSettings.from(config(null));
        assertEquals(5000L, factory.llmRecallTimeoutMs);
        assertEquals(256, factory.llmRecallMaxTokens);
        RuntimeFeatureSettings broken = RuntimeFeatureSettings.from(config("memory.llmRecall.timeoutMs=abc\nmemory.llmRecall.maxTokens=\n"));
        assertEquals("写坏了按出厂值", factory.llmRecallTimeoutMs, broken.llmRecallTimeoutMs);
        assertEquals(factory.llmRecallMaxTokens, broken.llmRecallMaxTokens);
    }

    /** --max-budget 只换根任务的 token 额度，其余四项仍是配置值；不给（<0）时用配置的 token 额度 */
    @Test public void tokenOverrideOnlyReplacesTheTokenBudget() throws Exception {
        RuntimeFeatureSettings s = RuntimeFeatureSettings.from(config(OVERRIDES));
        assertEquals(5L, s.runBudget(999999L).maxChildren());
        assertEquals(2L, s.runBudget(999999L).maxManualRetries());
        assertEquals(s.runBudget(-1L).maxChildren(), s.runBudget(1L).maxChildren());
    }

    /**
     * 能力补齐 WP7：两种上下文策略（A 前缀稳定 / B 有界历史）经界面与无界面两个装配方落到上下文管理器上之后，
     * 表现必须一样——A 不折叠（哪怕配置里开了预算），B 折叠保护窗外的超预算结果；这两个键都不在无界面扣下的名单里。
     * SDK 双向模式与 -p 同在 HeadlessRunner 里走 forHeadless + applyContext，不是另一条装配路径
     */
    @Test public void bothContextStrategiesReachTheContextManagerTheSameWayOnBothSurfaces() throws Exception {
        String bounded = "context.preservePrefixCache=false\ntoolResults.budget.enabled=true\ntoolResults.budget.chars=1500\n";
        String masked = "toolResults.budget.enabled=true\n";   // 出厂的前缀稳定没动：预算开着也不生效
        for (RuntimeFeatureSettings settings : new RuntimeFeatureSettings[]{
                RuntimeFeatureSettings.from(config(bounded)), RuntimeFeatureSettings.forHeadless(config(bounded))}) {
            assertFalse(settings.heldBack.contains("context.preservePrefixCache"));
            assertFalse(settings.heldBack.contains("toolResults.budget.enabled"));
            ContextManager cm = new ContextManager(131072, 0.8, 10, new FakeLlmClient(), 0);
            settings.applyContext(cm);
            assertFalse(cm.preservePrefixCache());
            assertTrue("B：保护窗外的超预算结果折叠", folded(cm));
        }
        for (RuntimeFeatureSettings settings : new RuntimeFeatureSettings[]{
                RuntimeFeatureSettings.from(config(masked)), RuntimeFeatureSettings.forHeadless(config(masked))}) {
            ContextManager cm = new ContextManager(131072, 0.8, 10, new FakeLlmClient(), 0);
            settings.applyContext(cm);
            assertTrue("配置里预算开着", settings.toolResultsBudgetEnabled);
            assertTrue(cm.preservePrefixCache());
            assertFalse("A：预算被前缀稳定压住，不折叠", folded(cm));
        }
    }

    /** 一段有一处旧的超预算工具结果（3000 字符）的历史：第 2 个工具结果在保护窗（最近 12 条）之外 */
    private static boolean folded(ContextManager cm) {
        java.util.List<com.minion.core.llm.Message> source = new java.util.ArrayList<com.minion.core.llm.Message>();
        source.add(com.minion.core.llm.Message.user("开始"));
        for (int i = 0; i < 15; i++) {
            com.minion.core.llm.Message assistant = com.minion.core.llm.Message.assistant("步骤 " + i);
            assistant.toolCalls = new java.util.ArrayList<>();
            source.add(assistant);
            source.add(com.minion.core.llm.Message.toolResult("id" + i, "Read", "内容" + i));
        }
        source.add(com.minion.core.llm.Message.user("继续"));
        StringBuilder big = new StringBuilder("BIG:");
        for (int i = 0; i < 3000; i++) big.append('x');
        source.get(4).content = big.toString();
        for (com.minion.core.llm.Message m : cm.prepareForRequest(new java.util.ArrayList<>(source)))
            if (m.role == com.minion.core.llm.Message.Role.TOOL && m.content.contains("超预算已折叠")) return true;
        return false;
    }
}
