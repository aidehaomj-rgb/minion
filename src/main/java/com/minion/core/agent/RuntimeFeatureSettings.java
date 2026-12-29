package com.minion.core.agent;

import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.SideQuery;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 运行时要写到会话上的配置（2026-12-13 WP2）：GUI（RuntimeConfigurer）与无界面（HeadlessRunner，-p 与 stream-json SDK）
 * 共用这一份。以前只有界面应用它们，无界面只应用了前缀缓存、schema 路由、根任务额度、子 Agent 轮次等几项，
 * 其余停在 {@link AgentLoop} / {@link ContextManager} 的硬编码默认上——同一份 config.properties 在两个运行面效果不同。
 *
 * <p>这里只放「读配置 → 写到会话」的纯赋值，不带任何界面依赖。需要会话管理器状态的接线（模型降级链、成本单价、
 * 能力档案、子 Agent 运行时工厂、内联 shell 执行器）不在这里，仍由各自的装配方做。
 * 新增「读配置 → 写会话」的开关请加进构造器与 {@link #apply}，两个运行面就都带上它；
 * {@code RuntimeSurfaceParityTest} 不允许两个装配方再各自给这些字段直接赋值。
 *
 * <p>无界面这一轮暂不应用的键见 {@link #HEADLESS_HELD_BACK}。
 */
public final class RuntimeFeatureSettings {
    /** {@link AgentLoop} 里 toolsParallelMetadataDriven 的硬编码默认（按工具名判定并行） */
    static final boolean LEGACY_TOOLS_PARALLEL_METADATA_DRIVEN = false;

    /**
     * 无界面暂不应用的键（有意保留的运行面差异，等真实模型基线门禁（WP0）过了再放开）：
     * <ul>
     *   <li>{@code tools.parallel.metadataDriven}：出厂值 true。无界面一直是按工具名判定的旧调度；
     *       改成按工具自述的元数据判定后，只读 Bash 这类工具会与读工具并行执行。冒烟与评测都跑在无界面上，
     *       在真实模型上量过时延与通过率之前，不在 CLI / SDK 换调度。</li>
     * </ul>
     */
    public static final Set<String> HEADLESS_HELD_BACK = Collections.unmodifiableSet(
            new LinkedHashSet<String>(Arrays.asList("tools.parallel.metadataDriven")));

    public final int childRoundLimit, childMaxEmptyRounds;
    public final boolean episodeMemoryEnabled, llmRecallEnabled;
    /** WP6：记忆精排那一次侧路请求的整次墙钟超时与输出上限（数值，不是开关；只在 llmRecallEnabled 时起作用） */
    public final long llmRecallTimeoutMs;
    public final int llmRecallMaxTokens;
    public final RetryPolicy retryPolicy;
    public final boolean llmAutoContinue;
    public final int llmEscalatedMaxTokens;
    public final int llmMaxContinueRecovery;
    public final boolean budgetEnabled, toolsParallelMetadataDriven, coordinatorMode, childWorktreeSelfTest;
    public final int childConcurrency;
    public final long sidequeryRateLimitBudgetMs, childMaxTokensPerRun, childReadLockWaitMs;
    public final boolean admissionEnabled, childPermissionBubble;
    public final int childTranscriptSnapshotEvery;
    public final long runMaxTokens, runMaxWallMillis, runMaxRequests, runMaxChildren, runMaxManualRetries;
    public final long worktreeTimeoutMs;
    public final int checkpointMaxEntries;
    public final boolean sessionMemoryCompactEnabled, toolSummaryEnabled, microcompactEnabled, compactRestoreEnabled;
    /** 组合 A P0-3：自动压缩「刚压完又被撑满」保护（compaction.refillGuard.enabled，默认 true） */
    public final boolean compactionRefillGuardEnabled;
    public final int microcompactIdleMinutes;
    public final boolean autocompactFormula, toolResultsBudgetEnabled, preservePrefixCache, schemaRouterEnabled;
    public final long autocompactResetAfterTurns;
    public final int toolResultsBudgetChars;
    public final boolean costTrackingEnabled, cacheBreakDetectEnabled;
    /** WP13：子 Agent 返回时主 Agent 空闲，自动续接没做完的任务（agent.resumeOnChildReturn，默认关：只做 opt-in） */
    public final boolean resumeOnChildReturn;
    /** WP13：子 Agent 无进展提醒 off / ui / model，首次阈值与最大间隔（分钟）；默认关 */
    public final String noProgressReminder;
    public final long noProgressReminderFirstMinutes, noProgressReminderMaxMinutes;
    /** 内网浏览器方案 BR12：主 Agent 是否被提示把网页上的多步操作派给 browser 子 Agent（browser.subagent.auto，默认开；只在浏览器插件启用后起作用） */
    public final boolean browserSubagentAuto;
    /** 这一份设置里被 {@link #HEADLESS_HELD_BACK} 扣下、沿用旧默认的键（界面的一份恒为空） */
    public final Set<String> heldBack;

    private RuntimeFeatureSettings(Config c, Set<String> heldBack) {
        this.heldBack = heldBack;
        childRoundLimit = c.childRoundLimit();
        childMaxEmptyRounds = c.childMaxEmptyRounds();
        episodeMemoryEnabled = c.episodeMemoryEnabled();
        llmRecallEnabled = c.memoryLlmRecallEnabled();
        llmRecallTimeoutMs = c.memoryLlmRecallTimeoutMs();
        llmRecallMaxTokens = c.memoryLlmRecallMaxTokens();
        retryPolicy = RetryPolicy.fromProfile(c);
        llmAutoContinue = c.llmAutoContinueEnabled();
        llmEscalatedMaxTokens = c.llmEscalatedMaxTokens();
        llmMaxContinueRecovery = c.llmMaxContinueRecovery();
        budgetEnabled = c.budgetEnabled();
        toolsParallelMetadataDriven = heldBack.contains("tools.parallel.metadataDriven")
                ? LEGACY_TOOLS_PARALLEL_METADATA_DRIVEN : c.toolsParallelMetadataDriven();
        coordinatorMode = c.agentCoordinatorMode();
        childConcurrency = c.childConcurrency();
        childWorktreeSelfTest = c.childWorktreeSelfTest();
        sidequeryRateLimitBudgetMs = c.sidequeryRateLimitBudgetMs();
        childMaxTokensPerRun = c.childMaxTokensPerRun();
        admissionEnabled = c.agentAdmissionEnabled();
        childReadLockWaitMs = c.childReadLockWaitMs();
        childPermissionBubble = c.childPermissionBubble();
        childTranscriptSnapshotEvery = c.childTranscriptSnapshotEvery();
        runMaxTokens = c.runBudgetMaxTokens();
        runMaxWallMillis = c.runBudgetMaxWallMillis();
        runMaxRequests = c.runBudgetMaxRequests();
        runMaxChildren = c.runBudgetMaxChildren();
        runMaxManualRetries = c.runBudgetMaxManualRetries();
        worktreeTimeoutMs = c.worktreeTimeoutMs();
        checkpointMaxEntries = c.checkpointMaxEntries();
        sessionMemoryCompactEnabled = c.compactSessionMemoryEnabled();
        toolSummaryEnabled = c.toolSummaryEnabled();
        microcompactEnabled = c.microcompactEnabled();
        microcompactIdleMinutes = c.microcompactIdleMinutes();
        compactRestoreEnabled = c.compactRestoreEnabled();
        compactionRefillGuardEnabled = c.compactionRefillGuardEnabled();
        autocompactFormula = c.autocompactFormula();
        toolResultsBudgetEnabled = c.toolResultsBudgetEnabled();
        toolResultsBudgetChars = c.toolResultsBudgetChars();
        preservePrefixCache = c.preservePrefixCache();
        autocompactResetAfterTurns = c.autocompactResetAfterTurns();
        schemaRouterEnabled = c.toolsSchemaRouterEnabled();
        costTrackingEnabled = c.costTrackingEnabled();
        cacheBreakDetectEnabled = c.cacheBreakDetectEnabled();
        resumeOnChildReturn = c.resumeOnChildReturn();
        noProgressReminder = c.noProgressReminder();
        noProgressReminderFirstMinutes = c.noProgressReminderFirstMinutes();
        noProgressReminderMaxMinutes = c.noProgressReminderMaxMinutes();
        browserSubagentAuto = c.browserSubagentAuto();
    }

    /** 界面用的一份：配置是什么就是什么 */
    public static RuntimeFeatureSettings from(Config config) {
        return new RuntimeFeatureSettings(config, Collections.<String>emptySet());
    }

    /** 无界面用的一份：与界面相同，只扣下 {@link #HEADLESS_HELD_BACK} 里的键（沿用 AgentLoop 的旧默认） */
    public static RuntimeFeatureSettings forHeadless(Config config) {
        return new RuntimeFeatureSettings(config, HEADLESS_HELD_BACK);
    }

    /**
     * 写到会话上。其中 CheckpointStore 的保留条数与 worktree 超时是进程级静态值（与界面原来的做法相同）。
     * 调用方先用当前空间的 settings 分层链装配好 Config，再构造这一份设置。
     */
    public void apply(AgentLoop loop) {
        loop.setChildRoundLimit(childRoundLimit);
        loop.setChildMaxEmptyRounds(childMaxEmptyRounds);
        loop.setEpisodeMemoryEnabled(episodeMemoryEnabled);
        loop.setLlmRecallEnabled(llmRecallEnabled);
        // WP6：精排请求整次墙钟超时 + 输出上限，到点保留词法结果（不进 SideQuery 的限流等待）
        loop.configureLlmRecall(llmRecallTimeoutMs, llmRecallMaxTokens);
        loop.retryPolicy = retryPolicy;
        loop.llmAutoContinue = llmAutoContinue;
        loop.llmEscalatedMaxTokens = llmEscalatedMaxTokens;
        loop.llmMaxContinueRecovery = llmMaxContinueRecovery;
        loop.budgetEnabled = budgetEnabled;
        loop.toolsParallelMetadataDriven = toolsParallelMetadataDriven;
        loop.coordinatorMode = coordinatorMode;
        loop.childConcurrency = childConcurrency;
        loop.childWorktreeSelfTest = childWorktreeSelfTest;
        // 侧路（压缩摘要 / 标题 / 空闲整理）遇限流：与主请求同一套退避，在预算内等；预算用尽才放弃且不计入熔断
        // （记忆精排的那次请求不走侧路通道，见下面 configureLlmRecall）
        SideQuery.configureRateLimitRetry(loop.retryPolicy, sidequeryRateLimitBudgetMs);
        loop.childMaxTokensPerRun = childMaxTokensPerRun;
        loop.admissionEnabled = admissionEnabled;
        loop.childReadLockWaitMs = childReadLockWaitMs;
        loop.childPermissionBubble = childPermissionBubble;
        loop.childTranscriptSnapshotEvery = childTranscriptSnapshotEvery;
        loop.runBudget = AgentRunBudget.of(runMaxTokens, runMaxWallMillis, runMaxRequests, runMaxChildren, runMaxManualRetries);
        ChildTaskIsolation.setWorktreeTimeoutMs(worktreeTimeoutMs);
        CheckpointStore.retain(checkpointMaxEntries);
        loop.sessionMemoryCompactEnabled = sessionMemoryCompactEnabled;
        loop.toolSummaryEnabled = toolSummaryEnabled;
        // §5.1/5.2/5.3 上下文体系（默认值=V68 现状；microcompact 默认关、公式制默认关、恢复默认开）
        loop.microcompactEnabled = microcompactEnabled;
        loop.microcompactIdleMinutes = microcompactIdleMinutes;
        loop.compactRestoreEnabled = compactRestoreEnabled;
        // 组合 A P0-3：连续 3 次「压缩后 3 轮内又被撑满」就挂起本会话的自动压缩（默认开；false = 接线前逻辑）
        loop.compactionRefillGuardEnabled = compactionRefillGuardEnabled;
        // §1.1 成本统计/缓存检测开关
        loop.costTrackingEnabled = costTrackingEnabled;
        loop.cacheBreakDetectEnabled = cacheBreakDetectEnabled;
        // tools 数组稳定：关掉按任务关键词裁剪重型工具 schema（tools.schemaRouter.enabled，默认关）
        loop.setSchemaRouterEnabled(schemaRouterEnabled);
        // WP13 子 Agent 通知与安全恢复（两项默认关）：返回后自动续接空闲会话、无进展提醒
        loop.resumeOnChildReturn = resumeOnChildReturn;
        loop.configureNoProgressReminder(noProgressReminder, noProgressReminderFirstMinutes, noProgressReminderMaxMinutes);
        // 内网浏览器方案 BR12：主 Agent 的「派 browser 子 Agent」规则（只在浏览器插件启用后起作用）
        loop.browserSubagentAuto = browserSubagentAuto;
    }

    /** 上下文管理器上的几项（会话没有上下文管理器时什么都不做） */
    public void applyContext(ContextManager cm) {
        if (cm == null) return;
        cm.setAutoCompressResetAfterTurns((int) autocompactResetAfterTurns);   // 熔断后连续 N 次成功自动复位
        cm.setAutocompactFormula(autocompactFormula);
        // §5.6 工具结果预算（默认 false；请求副本折叠旧超限结果，会话原文不动）
        cm.setToolResultBudget(toolResultsBudgetEnabled, toolResultsBudgetChars);
        // 2026-12-07 内网模型提速：发出去的历史不再被原地改写（context.preservePrefixCache，默认开）
        cm.setPreservePrefixCache(preservePrefixCache);
    }

    /** 根任务额度；{@code tokenOverride >= 0} 时只换 token 一项（无界面的 --max-budget） */
    public AgentRunBudget runBudget(long tokenOverride) {
        return AgentRunBudget.of(tokenOverride >= 0 ? tokenOverride : runMaxTokens, runMaxWallMillis, runMaxRequests,
                runMaxChildren, runMaxManualRetries);
    }
}
