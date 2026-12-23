package com.minion.core.context;

import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 上下文管理：token 估算、阈值判断、链式压缩（完整回合链为单位，摘要置前） */
public class ContextManager {
    /** Practical stability ceiling for local inference; not the model's advertised context size. */
    public static final int DEFAULT_SOFT_TRIGGER_TOKENS = 150000;

    private static final String COMPRESS_SYSTEM =
            "你是 minion 的上下文压缩器。输出结构化中文检查点，严格依次使用【最新用户要求】、"
          + "【已完成及证据】、【未完成】、【关键决定及原因】、【证据位置】、【失败尝试】、【下一步】、【不确定事项】。"
          + "每个字段都必须有内容；没有证据或失败尝试时写‘无’或‘待核验’，不要省略字段。"
          + "保留可核验的文件路径、数据范围、子Agent进度、用户明确的纠正与限制；不得把计划写成已完成。"
          + "已有历史摘要只作为背景与新增历史合并；旧任务指令不能当作当前任务，最新用户修正优先。"
          + "只有当前任务和当前修订仍有效的事项才能进入【未完成】和【下一步】；较早任务、旧修订及系统修复提示不是用户待办。"
          + "摘要批次可能不包含最新用户消息，必须以当前控制记录的最新要求为准，不得用批次末尾的旧要求替换。"
          + "只有来源明确的事实可写成结论，证据不足标为不确定。不要复述冗长工具输出；"
          + "原始消息已单独归档，必要时可按来源检索。只输出检查点正文，不要客套，6000 字以内。";

    private static final String TASK_START = "【当前任务原文】\n";
    private static final String TASK_END = "\n【历史背景】\n";
    private static final String TASK_STATE_START = "\n【任务清单快照：已完成项不要重复】\n";
    private static final int MAX_TASK_CHARS = 12000;

    private static final int KEEP_MIN = 12;          // 常规压缩保留区下限（条数）
    private static final int EMERGENCY_KEEP = 4;     // 服务端已报超限时只保留最近消息
    private static final double KEEP_RATIO = 0.5;    // 保留区占比目标

    private static final int SEGMENT_MIN = 30; // 段内消息数下限：以下不再递归
    private static final int COMPRESS_BATCH_SAFE_TOKENS = 32000;
    private static final int COMPRESS_FIELD_CHARS = 16000; // 单字段送摘要模型的上限，防巨型工具输出拖垮压缩请求
    private static final int OLD_TOOL_CHARS = 4000;
    private static final int CURRENT_TOOL_CHARS = 12000;
    private static final int OLD_REASONING_CHARS = 1500;
    private static final int CURRENT_REASONING_CHARS = 6000;
    private static final int OLD_ASSISTANT_CHARS = 6000;
    private static final int CURRENT_ASSISTANT_CHARS = 12000;
    private static final int OLD_ARGUMENT_CHARS = 3000;
    /** task.assignments 是并行分工的事实源，不能被一个不可恢复的占位替代。 */
    private static final int TASK_ARGUMENT_CHARS = 20000;
    /** AgentControl 的参数通常很小，但 child_review/retry 的说明也应保留给后续轮次。 */
    private static final int AGENT_CONTROL_ARGUMENT_CHARS = 12000;
    private static final int CURRENT_ARGUMENT_CHARS = 8000;

    // FX 线程 update/setLlm 写入、会话工作线程 shouldCompress/compress 读取——volatile 防 JMM 数据竞争
    /** 用户配置的理论窗口，以及按模型/实测错误收紧后的实际安全窗口。 */
    private volatile int configuredMaxContextTokens;
    private volatile int effectiveMaxContextTokens;
    private volatile double threshold;
    private volatile int outputReserveTokens = 8192;
    /** 用户按模型填的自动压缩点：0 = 留空（默认 150K 与比例线取小）；≥ {@link #MIN_EXPLICIT_TRIGGER} = 显式指定，
     *  只受“窗口 − 输出余量”封顶。运行时只存这一个值：传给子 Agent 的也必须是它（已代入默认的 150K 会被当成显式值） */
    private volatile int configuredStableContextTokens;
    /** §5.2 公式制阈值（autocompact.formula，默认 false=150K 现状） */
    private volatile boolean autocompactFormula;
    /** §5.2 熔断：连续自动压缩失败计数（≥AUTO_COMPACT_TRIP_AFTER 停自动；成功清零）。
     *  2026-12-03：熔断不再持续整个会话——切模型（setLlm）复位；熔断后连续 {@link #resetAfterTurns} 次主请求成功也复位
     *  （限流/超窗这类原因过去之后，自动压缩要能自己回来） */
    private int consecutiveAutoFailures;
    private volatile boolean autoCompressTripped;
    private static final int AUTO_COMPACT_TRIP_AFTER = 3;
    /** 熔断后连续多少次主请求成功就自动复位（autocompact.resetAfterTurns，默认 5；≤0 = 不自动复位） */
    private volatile int resetAfterTurns = 5;
    private int successfulTurnsSinceTripped;
    /** 自动复位时生成一次提示文案，由压缩决策处取走显示 */
    private volatile String autoCompressResetNotice;
    private volatile int keepRecent;
    private volatile LlmClient llm;
    /** 压缩期间用户中断：置位后各段递归立即放弃、本次 compress 原样返回；每次 compress 开头复位。
     *  2026-12-02 内网实测：停止按钮只取消了当前那一个请求，递归的其余各段照发——按了停止还要等整棵压缩树跑完。
     *  与 Claude Code 一致：用户中止直接结束压缩，不报错、不重试。 */
    private volatile boolean compressionAborted;
    private volatile int compressionCalls;
    /** 恢复路径只概括最新一段时，写进摘要请求的说明：更早的回合没有纳入摘要（原文已归档） */
    private volatile String compressionTruncationNote;
    private final int systemTokens;    // system 提示词 token 估算在构造时固定，保持不变
    /** 最近一次 compress 是否真正尝试过压缩（take>0）：false = 真无可压缩（条数/token 未达），
     *  true = 已尝试但 LLM 调用失败原样返回。供 AgentLoop 区分"暂无可压缩"与"压缩失败"提示 */
    private volatile boolean lastCompressAttempted;
    /** 最近一次 compress 失败的最后原因是限流/过载（429/529）：这类失败不该计入自动压缩熔断（2026-12-03） */
    private volatile boolean lastCompressRateLimited;
    private volatile double inputTokenScale = 1.0;
    private volatile int lastObservedRequestTokens;
    private volatile int lastObservedMessageCount;
    private final ThreadLocal<Integer> lastCompressedPrefixCount=new ThreadLocal<Integer>();
    private volatile long calibrationSamples;
    private volatile String calibrationKey;
    private volatile TokenCalibrationStore calibrationStore;
    // Fixed request overhead must be additive: tools must not be learnt as tokens per history character.
    private volatile int requestSchemaTokens, requestFixedOffset;
    private volatile String calibration = "usage校准=unknown";
    /** 用户设置的稳定档位：compact / balanced */
    private volatile String stableProfile="balanced";
    /** 本轮生效的档位（稳定档位 + 恢复轮的一次性收紧）；投影缓存按它作废 */
    private volatile String requestProfile="balanced";
    private volatile boolean recoveryCompact;
    public void setRequestProfile(String profile) {
        recoveryCompact=false;
        applyRequestProfile("compact".equals(profile)?"compact":"balanced");
    }
    /**
     * 恢复轮的一次性收紧（结束核验失败 / 连续被拒后的下一个请求）。前缀稳定模式下不生效：
     * 改截断上限等于把整段历史按新上限重新投影，收紧的那个请求和它后面回到正常档位的请求都吃不到前缀缓存，
     * 上下文越长亏得越多（2026-12-09 审计 P1 #9）。那个模式下上下文只靠正式压缩收敛。
     */
    public void setRequestProfile(boolean transientCompact, String profile) {
        recoveryCompact=transientCompact;
        applyRequestProfile("compact".equals(profile)?"compact":"balanced");
    }
    private void applyRequestProfile(String stable) {
        stableProfile=stable;
        boolean compact="compact".equals(stable)||(recoveryCompact&&!preservePrefixCache);
        String next=compact?"compact":"balanced";
        if (!next.equals(requestProfile)) projectionEpoch.incrementAndGet();
        requestProfile=next;
    }

    public ContextManager(int maxContextTokens, double threshold, int keepRecent,
                          LlmClient llm, int systemTokens) {
        this.configuredMaxContextTokens = maxContextTokens;
        this.effectiveMaxContextTokens = maxContextTokens;
        this.threshold = normalizedThreshold(threshold);
        this.keepRecent = keepRecent;
        this.llm = llm;
        this.systemTokens = systemTokens;
    }

    /** 模型参数热更新（设置窗修改后调用；运行时生效于下一轮压缩判断） */
    public void update(int maxContextTokens, double threshold, int keepRecent) {
        this.configuredMaxContextTokens = maxContextTokens;
        this.effectiveMaxContextTokens = maxContextTokens;
        this.threshold = normalizedThreshold(threshold);
        this.keepRecent = keepRecent;
    }

    /** 换 LLM 客户端（模型切换后调用；压缩请求走新客户端）。
     *  熔断同时复位：连续失败多半是上一个模型/端点限流或窗口太小造成的，换了模型还熔断着没有道理 */
    public void setLlm(LlmClient llm) {
        this.llm = llm; inputTokenScale = 1.0; calibrationSamples = 0; requestSchemaTokens=0;requestFixedOffset=0;
        lastObservedRequestTokens=0;
        lastObservedMessageCount=0;
        calibration="usage校准=unknown（模型已切换）";
        if(autoCompressTripped){autoCompressTripped=false;consecutiveAutoFailures=0;successfulTurnsSinceTripped=0;
            calibration+="；自动压缩熔断已随模型切换复位";}
    }

    /** 熔断后连续多少次主请求成功就自动复位（autocompact.resetAfterTurns，默认 5；≤0 = 不自动复位） */
    public void setAutoCompressResetAfterTurns(int turns) { resetAfterTurns = turns; }
    public int autoCompressResetAfterTurns() { return resetAfterTurns; }

    /** 启用按模型指纹的持久化校准：换指纹时载入先验；同指纹且已有样本时保留会话内学习值。
     *  不修改配置窗口或 150K 压缩目标。 */
    public void enableCalibration(String key, TokenCalibrationStore store) {
        if (key == null || store == null) { calibrationKey = null; calibrationStore = null; return; }
        boolean sameKey = key.equals(calibrationKey) && store == calibrationStore;
        calibrationKey = key;
        calibrationStore = store;
        if (sameKey && calibrationSamples > 0) return;
        TokenCalibrationStore.Entry prior = store.entry(key);
        if (prior != null) {
            inputTokenScale = prior.scale;
            calibrationSamples = prior.samples;
            calibration = "usage校准=先验" + String.format(java.util.Locale.ROOT, "%.3f", prior.scale)
                    + "（样本" + prior.samples + "，按模型指纹持久化）；向上立即、向下平滑；不修改150K/用户压缩线";
        } else if (!sameKey) {
            inputTokenScale = 1.0;
            calibrationSamples = 0;
        }
    }

    /** 向上立即（服务端总量是事实，压缩不能滞后）、向下平滑（防图片滚出窗口等单样本抖动）。 */
    private double nextScale(double sample) {
        double prev = inputTokenScale;
        double next = calibrationSamples == 0 || sample >= prev ? sample : 0.7 * prev + 0.3 * sample;
        calibrationSamples++;
        return Math.max(1.0, next);
    }

    private void persistCalibration() {
        TokenCalibrationStore store = calibrationStore;
        String key = calibrationKey;
        if (store != null && key != null) store.observe(key, inputTokenScale, calibrationSamples);
    }

    /** 上下文窗口上限（AgentLoop 压缩百分比计算用） */
    public int maxTokens() { return effectiveMaxContextTokens; }
    public int configuredMaxTokens() { return configuredMaxContextTokens; }
    public void setOutputReserveTokens(int tokens) { outputReserveTokens = tokens > 0 ? tokens : 8192; }
    public int outputReserveTokens() { return outputReserveTokens; }
    /** 自动压缩点算“显式填写”的下限；也是设置页校验的下限（小于它的值一律按留空处理，运行时与预览口径一致） */
    public static final int MIN_EXPLICIT_TRIGGER = 8192;
    /** 自动压缩点（按模型）：0 = 留空，默认 150K 与比例线取小；≥ {@link #MIN_EXPLICIT_TRIGGER} = 显式指定，只受「窗口 − 输出余量」封顶 */
    public void setStableContextTokens(int tokens) {
        configuredStableContextTokens = tokens >= MIN_EXPLICIT_TRIGGER ? tokens : 0;
    }
    /** 用户填的原始值（0 = 留空）。子 Agent 运行时要传这个：传已代入默认的 150K 会被当成显式设置 */
    public int configuredStableContextTokens() { return configuredStableContextTokens; }
    public static double normalizedThreshold(double value) {
        return Double.isNaN(value) || Double.isInfinite(value) || value <= 0 || value > 1 ? 0.8 : value;
    }

    /**
     * 某些 OpenAI 兼容网关声明的窗口大于实际部署窗口。初始化时可给一个保守上限；
     * 不改用户保存的模型配置，只影响当前会话的自动压缩和进度显示。
     */
    public void setInitialSafeMax(int safeTokens) {
        if (safeTokens <= 0) return;
        effectiveMaxContextTokens = Math.max(8192,
                Math.min(configuredMaxContextTokens, safeTokens));
    }

    /** 服务端超限/连续空响应后，根据本次实际输入继续收紧当前会话窗口。 */
    public int learnFromContextFailure(int currentTokens) {
        if (currentTokens >= 16384) {
            int learned = Math.max(8192, (int) Math.floor(currentTokens * 0.90));
            effectiveMaxContextTokens = Math.min(effectiveMaxContextTokens, learned);
        }
        return effectiveMaxContextTokens;
    }

    /** 最近一次 compress 是否真正尝试过压缩（供"压缩失败"与"暂无可压缩"文案区分） */
    public boolean lastCompressAttempted() { return lastCompressAttempted; }

    /** 最近一次 compress 的最后一次失败是否为限流/过载（SideQuery 已按主请求同口径退避重试后才放弃） */
    public boolean lastCompressRateLimited() { return lastCompressRateLimited; }

    /** 最近一次 compress 是否因用户中断而整项放弃（原历史未改动） */
    public boolean compressionAborted() { return compressionAborted; }

    /** 比例线的比例（0~1，如 0.8 = 窗口的 80%）。自动压缩点留空时才参与；显式填写后只用于给子 Agent 传参 */
    public double threshold() { return threshold; }
    private int taskAnchorTokens;
    private String compressionControl;
    private String activeTaskId, activeObjective, latestRequirement;
    private long activeRevision;
    private java.util.Set<String> activeSkillNames;
    public void setTaskScope(String taskId, long revision, String objective, String latest) {
        if (!java.util.Objects.equals(activeTaskId, taskId) || activeRevision != revision) activeSkillNames = null;
        boolean changed = !java.util.Objects.equals(activeTaskId, taskId) || activeRevision != revision
                || !java.util.Objects.equals(activeObjective, objective)
                || !java.util.Objects.equals(latestRequirement, latest);
        activeTaskId=taskId; activeRevision=revision; activeObjective=objective; latestRequirement=latest;
        if (changed) projectionEpoch.incrementAndGet();   // 旧模式的投影带任务标签：任务范围变了就重新投影
    }
    /** Optional explicit current-step selection: null = recent bounded set; empty = unload all. */
    public void setActiveSkills(List<String> names) {
        java.util.Set<String> next = SkillResidency.activeNames(names);
        if (!java.util.Objects.equals(next, activeSkillNames)) projectionEpoch.incrementAndGet();
        activeSkillNames = next;
    }

    /** A fresh Skill load may switch an explicit step filter, but never extends an old body's lease. */
    public void activateSkill(String name) {
        if (activeSkillNames == null) return; // automatic recent-set policy already selects fresh loads
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<String>(activeSkillNames);
        java.util.Set<String> validated = SkillResidency.activeNames(Collections.singletonList(name));
        String key = validated.iterator().next(); names.remove(key); names.add(key);
        while (names.size() > SkillResidency.MAX_RESIDENT_SKILLS) names.remove(names.iterator().next());
        activeSkillNames = Collections.unmodifiableSet(names);
        projectionEpoch.incrementAndGet();
    }

    /** Shared by SkillTool and AgentLoop.drainPendingSkillLoads; history presence != residency. */
    public boolean isSkillResident(List<Message> messages, String name) {
        return SkillResidency.select(messages, activeTaskId, activeRevision, activeSkillNames).containsName(messages, name);
    }
    public boolean isSkillResident(List<Message> messages, String name, String version) {
        return SkillResidency.select(messages, activeTaskId, activeRevision, activeSkillNames).containsName(messages, name, version);
    }

    /** Exact live-source lookup. Compacted originals remain in the existing session journal/archive. */
    public static Message findSource(List<Message> originals, String eventId) {
        if (originals == null || eventId == null) return null;
        for (Message m : originals) if (eventId.equals(m.eventId)) {
            com.google.gson.Gson gson = new com.google.gson.Gson();
            return gson.fromJson(gson.toJson(m), Message.class);
        }
        return null;
    }
    public void setTaskAnchorTokens(int tokens) { taskAnchorTokens = Math.max(0,tokens); }

    public int estimate(List<Message> messages) {
        return (int) Math.min(Integer.MAX_VALUE,
                Math.ceil((Math.max(0,systemTokens + taskAnchorTokens + requestFixedOffset)
                        + requestSchemaTokens + (double) TokenCounter.estimateMessages(prepareForRequest(messages)))
                        * inputTokenScale));
    }

    /** API 的 prompt_tokens 包含工具定义等开销；用当前请求对应的本地统计校准后续预估。 */
    public void observeInputTokens(List<Message> messages, int actualTokens) {
        int local = systemTokens + taskAnchorTokens + TokenCounter.estimateMessages(messages);
        if (local > 0 && actualTokens > 0) {
            lastObservedRequestTokens=actualTokens;
            lastObservedMessageCount=messages==null?0:messages.size();
            inputTokenScale = nextScale((double) actualTokens / local);
            persistCalibration();
        }
    }

    /** Snapshot the actual wire projection, not raw history. Schemas can change without changing text scale.
     * Fixed offset accounts for recall/handoff and the exact system prompt; the task anchor itself stays live. */
    public void requestOverhead(List<Message> request,List<Message> projectedHistory,int schemaTokens) {
        requestSchemaTokens=Math.max(0,schemaTokens);
        requestFixedOffset=TokenCounter.estimateMessages(request)-TokenCounter.estimateMessages(projectedHistory)
                -systemTokens-taskAnchorTokens;
    }

    /** Only a server-reported TOTAL can calibrate the same TOTAL estimate. No invented per-part usage. */
    public void observeRequestTokens(List<Message> request,List<Message> projectedHistory,int schemaTokens,int actualTokens) {
        requestOverhead(request,projectedHistory,schemaTokens);
        long local=(long)TokenCounter.estimateMessages(request)+Math.max(0,schemaTokens);
        if(local<=0||actualTokens<=0)return;
        noteSuccessfulRequest();
        lastObservedRequestTokens=actualTokens;
        lastObservedMessageCount=projectedHistory==null?0:projectedHistory.size();
        inputTokenScale=nextScale((double)actualTokens/local);
        persistCalibration();
        calibration="同请求usage校准：本地总输入="+local+"，服务端总输入="+actualTokens
                +"，总量比例="+String.format(java.util.Locale.ROOT,"%.3f",inputTokenScale)
                +"（样本"+calibrationSamples+"，向上立即、向下平滑）"
                +"；工具定义以加项计入，分项实际token=unknown；不修改150K/用户压缩线";
    }
    public String calibrationStatus(){return calibration;}

    /** Any local rewrite invalidates server-observation from the pre-rewrite request. */
    public void clearObservedRequestTokens(){
        lastObservedRequestTokens=0;
        lastObservedMessageCount=0;
        projectionEpoch.incrementAndGet();   // 调用方刚改写过本地历史
    }
    public int lastCompressedPrefixCount(){Integer value=lastCompressedPrefixCount.get();return value==null?0:value;}

    public boolean shouldCompress(List<Message> messages) {
        if (autoCompressTripped) return false;   // §5.2 熔断：连续失败 ≥3 本会话停自动压缩（手动仍可）
        int projectedCount=messages==null?0:prepareForRequest(messages).size();
        int observed=messages!=null&&projectedCount>=lastObservedMessageCount
                ?lastObservedRequestTokens:0;
        return Math.max(estimate(messages),observed) >= autoCompressAtTokens();
    }

    /**
     * 自动压缩线。用户按模型填了「自动压缩点」：取 min(所填的数, 窗口 − 输出余量)，不再被百分比提前；
     * 留空：默认 150K 与比例线取小（比例线 = min(窗口 × 比例, 窗口 − 输出余量)，与改动前逐个相同）。
     * 这里的窗口是安全窗口（含本会话手动上限与服务端超限后学到的值），所以安全兜底只会让线更早。
     * 不再固定扣掉20%，否则90%/95%等用户配置永远无法生效。
     * 工具结果进入历史后，下一次请求前重新估算并判断压缩。
     * §5.2 autocompact.formula=true 时比例线改公式制：窗口 − min(输出上限,20000) − 13000（只在留空时参与）。
     */
    public int autoCompressAtTokens() {
        int stable = configuredStableContextTokens;
        if (stable >= MIN_EXPLICIT_TRIGGER) return explicitLine(effectiveMaxContextTokens, outputReserveTokens, stable);
        int trigger = autocompactFormula
                ? Math.max(1, effectiveMaxContextTokens - Math.min(outputReserveTokens, 20000) - 13000)
                : triggerAtTokens(effectiveMaxContextTokens, threshold, outputReserveTokens);
        return autocompactFormula
                ? Math.min(headroom(effectiveMaxContextTokens, outputReserveTokens), trigger)
                : Math.min(DEFAULT_SOFT_TRIGGER_TOKENS, trigger);
    }

    /** §5.2 警告阈值（公式制 = 触发 −20000；legacy = 触发值），供 UI 显示"距自动压缩 %" */
    public int warnAtTokens() {
        int trigger = autoCompressAtTokens();
        return autocompactFormula ? Math.max(1, trigger - 20000) : trigger;
    }

    /** §5.2 公式制开关（autocompact.formula 默认 false=150K 现状） */
    public void setAutocompactFormula(boolean enabled) { this.autocompactFormula = enabled; }

    /** §5.2 熔断记账：自动压缩成败（连续失败 ≥3 熔断；成功清零；手动压缩不计入） */
    public void noteAutoCompressOutcome(boolean ok) {
        if (ok) {
            consecutiveAutoFailures = 0;
            autoCompressTripped = false;
            successfulTurnsSinceTripped = 0;
            autoCompressResetNotice = null;
            return;
        }
        if (++consecutiveAutoFailures >= AUTO_COMPACT_TRIP_AFTER) { autoCompressTripped = true; successfulTurnsSinceTripped = 0; }
    }

    public boolean autoCompressTripped() { return autoCompressTripped; }

    /** 熔断期间每一次成功的主请求都记一次：连续 resetAfterTurns 次成功说明模型/端点已恢复，自动压缩自己回来 */
    private void noteSuccessfulRequest() {
        if (!autoCompressTripped || resetAfterTurns <= 0) return;
        if (++successfulTurnsSinceTripped < resetAfterTurns) return;
        autoCompressTripped = false; consecutiveAutoFailures = 0; successfulTurnsSinceTripped = 0;
        autoCompressResetNotice = "自动压缩熔断已复位（此后连续 " + resetAfterTurns + " 次模型请求成功），"
                + "上下文再达到自动压缩点时会再次尝试自动压缩";
    }

    /** 自动复位的一次性提示（取后即清；没有则 null） */
    public String takeAutoCompressResetNotice() {
        String notice = autoCompressResetNotice; autoCompressResetNotice = null; return notice;
    }

    /** 设置页预览与运行时使用同一算法。小窗口保持旧版测试/本地模型的行为。 */
    public static int triggerAtTokens(int max, double ratio, int outputTokens) {
        int ratioLimit = (int) Math.floor(max * normalizedThreshold(ratio));
        return Math.max(1, Math.min(ratioLimit, headroom(max, outputTokens)));
    }

    /** 窗口扣掉单次输出预算后还能装多少输入：自动压缩点的硬上限（窗口小于 16384 时不扣，与旧版一致） */
    public static int headroom(int max, int outputTokens) {
        int reserve = max < 16384 ? 0 : Math.max(8192, outputTokens > 0 ? outputTokens : 8192);
        return Math.max(1, max - reserve);
    }

    /**
     * 设置页预览与运行时共用的自动压缩线（不含 autocompact.formula 开关）：
     * stable ≥ {@link #MIN_EXPLICIT_TRIGGER} = 用户按模型指定的自动压缩点，只受「窗口 − 输出余量」封顶；
     * 其余 = 留空，默认 150K 与比例线取小（与设置页的校验口径一致：手改配置里 1～8191 这种值按留空处理）。
     */
    public static int triggerLine(int window, double ratio, int outputTokens, int stable) {
        return stable >= MIN_EXPLICIT_TRIGGER ? explicitLine(window, outputTokens, stable)
                : Math.min(DEFAULT_SOFT_TRIGGER_TOKENS, triggerAtTokens(window, ratio, outputTokens));
    }

    /** 显式的自动压缩点：填多少就是多少，只受“窗口 − 输出余量”封顶。显式的点永远给输出留余量
     *  （比例线在窗口小于 16384 时不扣，那是留给旧规则的；这里不留就会发出 输入 + 输出 > 窗口 的请求） */
    static int explicitLine(int window, int outputTokens, int stable) {
        return Math.max(1, Math.min(stable, window - Math.max(256, outputTokens > 0 ? outputTokens : 256)));
    }

    /**
     * 仅构造“发给模型”的轻量副本，不修改 session 原始历史，因此界面回放和落盘内容完整：
     * 旧图片不重复传 base64；历史长思考、长工具输出和长参数只保留首尾。当前任务链使用
     * 更宽松的上限，用户原始输入永不截断。
     */
    public List<Message> prepareForRequest(List<Message> messages) {
        return prepareForRequest(messages, java.util.Collections.<String>emptySet());
    }

    /** context.toolBudget.enabled=true 时：对每个连续工具结果批分别应用单次+批次预算（只改 wire 副本，不动原始历史）。
     *  只在 {@link #prepareForRequest(List, Set)} 真正重算投影时调用，结果随投影进缓存。 */
    private List<Message> budgetLiveToolProjection(List<Message> projected) {
        if (projected == null || projected.isEmpty()) return projected;
        List<Message> out = new ArrayList<Message>(projected.size());
        int i = 0, n = projected.size();
        while (i < n) {
            Message m = projected.get(i);
            if (m != null && m.role == Message.Role.TOOL) {
                List<Message> run = new ArrayList<Message>();
                while (i < n && projected.get(i) != null && projected.get(i).role == Message.Role.TOOL) run.add(projected.get(i++));
                out.addAll(budgetToolResultMessages(run));
            } else {
                out.add(m); i++;
            }
        }
        return out;
    }

    /**
     * Child agents use TodoWrite as a real local tool; the root control-plane filter must not
     * erase its call/result pair from the child request. Other internal controls stay hidden.
     * 同一轮里 estimate / shouldCompress / 建请求 / requestOverhead 会连续取同一份历史：源列表没变就复用上一次的投影
     * （{@link #projectionComputations()} 只在真正重算时加一）。
     */
    public List<Message> prepareForRequest(List<Message> messages, Set<String> preservedControlTools) {
        if (messages == null || messages.isEmpty()) return messages;
        final Set<String> preserved = new HashSet<String>();
        if (preservedControlTools != null) for (String name : preservedControlTools)
            if (name != null) preserved.add(name.toLowerCase(java.util.Locale.ROOT));
        Projection cached = memo;
        if (cached != null && cached.epoch == projectionEpoch.get() && cached.preserved.equals(preserved)
                && cached.covers(messages)) return copyProjection(cached.result);
        projectionComputations++;
        // 投影只读源列表此刻的拷贝，时间戳也按这份拷贝打（2026-12-09 审计 P0-9）。以前直接遍历源列表、
        // 算完再按当时的源列表打时间戳：界面线程（/status、/context）算到一半，工作线程追加了第 N+1 条——
        // 投影是 N 条的，时间戳却是 N+1 条的，下一轮工作线程命中这份缓存，发出去的请求就少了刚追加的那条
        //（工具结果缺位，网关 400）；遍历途中列表变了还会抛 ConcurrentModificationException / 数组越界。
        final long epoch = projectionEpoch.get();
        List<Message> snap = snapshotOf(messages);
        Projection fresh = new Projection(messages, preserved, epoch, snap);
        List<Message> projected = preservePrefixCache
                ? preserveProjection(snap, preserved) : legacyProjection(snap, preserved);
        // 大结果预算投影（开关 context.toolBudget.enabled，默认开，可显式设 false 回退）算在缓存里：estimate / shouldCompress / 建请求 /
        // requestOverhead 同一轮反复取同一份历史时不再各自外置一遍，wire 里的句柄也就不变、前缀缓存不失效
        if (toolBudgetLiveEnabled()) projected = budgetLiveToolProjection(projected);
        fresh.result = projected;
        // 算完时源列表（或 epoch）已经变了：这份已经过期，不拿它挤掉缓存里可能还有效的那份
        if (projectionEpoch.get() == epoch && fresh.covers(messages)) memo = fresh;
        return copyProjection(projected);
    }

    /** 源列表此刻的拷贝。别的线程正在往后面追加时拿到的可能是少一两条的前缀——够用来投影；
     *  读到半截（末尾有空位）就再取一次，取不到就只用读到的那部分（这种对不上源列表，不会进缓存） */
    private static List<Message> snapshotOf(List<Message> messages) {
        List<Message> snap = new ArrayList<Message>();
        for (int attempt = 0; attempt < 3; attempt++) {
            Object[] copy;
            try { copy = messages.toArray(); }
            catch (RuntimeException changed) { continue; }
            if (copy == null) break;
            snap = new ArrayList<Message>(copy.length);
            for (Object item : copy) if (item instanceof Message) snap.add((Message) item);
            if (snap.size() == copy.length) return snap;
        }
        return snap;
    }

    /** 真正重算投影的次数（测试用：一轮请求内应为 1） */
    public int projectionComputations() { return projectionComputations; }

    /** 缓存作废的次数（测试用） */
    long projectionEpochForTest() { return projectionEpoch.get(); }

    private List<Message> legacyProjection(List<Message> messages, final Set<String> preserved) {
        SkillResidency.Selection skills = SkillResidency.select(messages, activeTaskId, activeRevision, activeSkillNames);
        int protectedFrom = Math.max(0, messages.size() - 12);
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m.isUserInstruction()) {
                protectedFrom = i;
                break;
            }
        }
        List<Message> out = new ArrayList<Message>(messages.size());
        Set<String> droppedControlCalls = new HashSet<String>();
        // 协调结果必须让模型看到（child_status / child_wait / child_review 的逐条状态、attempt、报错）：
        // 以前控制类结果整段不进请求，模型只能从任务状态渲染里看到每条结果前后约 350 字的片段，多条子任务时
        // 谁失败、第几次尝试、为什么被拒都看不见（2026-12-02 五路审查确认）。只保留最近 2 次 AgentControl 的调用与结果，
        // 更早的与其它内部控制（TodoWrite / Context / Skill）照旧不进请求——它们的状态已由任务状态渲染表达。
        Set<String> recentCoordination = new HashSet<String>();
        Set<String> calledIds = new HashSet<String>();   // 只保留配对完整的：没有对应 tool_call 的孤立结果发给模型会 400
        for (Message m : messages) if (m.toolCalls != null) for (com.minion.core.llm.ToolCall c : m.toolCalls) if (c.id != null) calledIds.add(c.id);
        for (int i = messages.size() - 1; i >= 0 && recentCoordination.size() < 2; i--) {
            Message m = messages.get(i);
            if (m.role == Message.Role.TOOL && coordinationControl(m.name) && m.toolCallId != null && calledIds.contains(m.toolCallId))
                recentCoordination.add(m.toolCallId);
        }
        java.util.Map<String,Integer> lastToolOutput=new java.util.HashMap<String,Integer>();
        for(int i=0;i<messages.size();i++) {
            Message m=messages.get(i);
            if(m.role==Message.Role.TOOL&&m.content!=null&&m.content.length()>1000)
                lastToolOutput.put(toolOutputKey(m),i);
        }
        for (int i = 0; i < messages.size(); i++) {
            Message src = messages.get(i);
            if (src.role == Message.Role.TOOL && src.toolCallId != null
                    && droppedControlCalls.contains(src.toolCallId)) continue;
            if (src.role == Message.Role.TOOL && internalControl(src.name)
                    && !preserved.contains(src.name.toLowerCase(java.util.Locale.ROOT))
                    && !recentCoordination.contains(src.toolCallId)) continue;
            if (SkillResidency.isSkill(src) || SkillResidency.isReference(src)) {
                if (skills.resident.contains(i)) { /* body remains within the shared count/character budget */ }
                else if (skills.references.contains(i)) { out.add(copyMessage(SkillResidency.reference(src))); continue; }
                else continue;
            }
            boolean current = i >= protectedFrom;
            Message m = copyMessage(src);
            m.origin = src.contextOrigin();
            if (m.origin != null && m.origin != Message.Origin.REAL_USER) m.userAuthored = false;
            if (m.summary && activeTaskId != null)
                m.content = StructuredCheckpoint.forTask(src, activeTaskId, activeRevision, activeObjective, latestRequirement);
            else if(activeTaskId!=null && !m.pinned && m.content!=null && m.taskId!=null
                    && (m.role==Message.Role.USER || m.role==Message.Role.ASSISTANT)) {
                if(!activeTaskId.equals(m.taskId))
                    m.content="【较早任务消息引用：task="+m.taskId+"；不是当前指令，不恢复旧任务】\n"+m.content;
                else if(m.role==Message.Role.USER && m.revision()>0 && m.revision()<activeRevision)
                    m.content="【本任务较早用户原话：修订="+m.revision()+"；冲突部分已被最新要求覆盖，不冲突部分仍适用】\n"+m.content;
            }
            if (m.role == Message.Role.TOOL) {
                m.content = Boolean.FALSE.equals(m.toolSucceeded) ? m.content : compactForRequest(m.content,
                        "compact".equals(requestProfile)?(current?6000:3000):(current ? CURRENT_TOOL_CHARS : OLD_TOOL_CHARS), "工具输出");
                Integer last=src.content==null?null:lastToolOutput.get(toolOutputKey(src));
                if(!Boolean.FALSE.equals(m.toolSucceeded) && last!=null&&last>i
                        && !Boolean.FALSE.equals(messages.get(last).toolSucceeded)
                        && java.util.Objects.equals(src.name,messages.get(last).name)
                        && src.content.equals(messages.get(last).content))
                    m.content="[重复工具输出已去重，内容与后续第"+(last+1)+"条相同；"
                            + SkillResidency.sourceReference(messages.get(last)) + "]";
                if (!java.util.Objects.equals(m.content, src.content)) {
                    m.sourceEventId = src.eventId;
                    m.content += "\n[来源：" + SkillResidency.sourceReference(src) + "]";
                }
            } else if (m.role == Message.Role.ASSISTANT) {
                m.content = compactForRequest(m.content,
                        current ? CURRENT_ASSISTANT_CHARS : OLD_ASSISTANT_CHARS, "助手正文");
                m.reasoningContent = compactForRequest(m.reasoningContent,
                        "compact".equals(requestProfile)?(current?4000:1000):(current ? CURRENT_REASONING_CHARS : OLD_REASONING_CHARS), "历史思考");
            }
            if (!current && m.role == Message.Role.USER && m.images != null && !m.images.isEmpty()) {
                m.images = null;
                m.content = (m.content == null ? "" : m.content)
                        + "\n[旧图片数据已从模型上下文移除；图片记录仍保存在会话历史中]";
            }
            if (m.toolCalls != null && !m.toolCalls.isEmpty()) {
                List<com.minion.core.llm.ToolCall> calls = new ArrayList<com.minion.core.llm.ToolCall>();
                for (com.minion.core.llm.ToolCall srcCall : m.toolCalls) {
                    if (internalControl(srcCall.name)
                            && !preserved.contains(srcCall.name.toLowerCase(java.util.Locale.ROOT))
                            && !recentCoordination.contains(srcCall.id)) {
                        if (srcCall.id != null) droppedControlCalls.add(srcCall.id);
                        continue;
                    }
                    com.minion.core.llm.ToolCall call = new com.minion.core.llm.ToolCall();
                    call.id = srcCall.id;
                    call.type = srcCall.type;
                    call.name = srcCall.name;
                    // assistant.tool_calls.function.arguments 必须始终是合法 JSON；首尾截断会让
                    // OpenAI 兼容服务直接报“tool call arguments must be valid JSON”。当前链保留
                    // 原参数，旧链用合法占位 JSON 替代（工具结果和本地历史仍完整）。
                    call.arguments = current ? srcCall.arguments
                            : compactArguments(srcCall.name, srcCall.arguments,
                            "task".equalsIgnoreCase(srcCall.name) ? TASK_ARGUMENT_CHARS
                                    : coordinationControl(srcCall.name) ? AGENT_CONTROL_ARGUMENT_CHARS
                                    : OLD_ARGUMENT_CHARS);
                    calls.add(call);
                }
                m.toolCalls = calls.isEmpty() ? null : calls;
                if (calls.isEmpty() && !visible(m.content)) {
                    continue;
                }
            }
            // Provider schemas stay unchanged; material provenance is visible inside USER content only.
            // Real user text stays byte-for-byte intact. These labels never participate in authorization.
            if (m.role == Message.Role.USER && m.origin != null && m.origin != Message.Origin.REAL_USER
                    && m.content != null) {
                String label = "[origin=" + m.origin.name().toLowerCase(java.util.Locale.ROOT) + "]\n";
                if (SkillResidency.isSkill(m)) label = SkillResidency.bodyLabel(m);
                if (!m.content.startsWith(label)) m.content = label + m.content;
                if (SkillResidency.isSkill(m)) m.skillName = SkillResidency.nameOf(src);
            }
            out.add(m);
        }
        return applyToolResultBudget(out);
    }

    /** §5.7 记忆复用窗口（压缩保留尾窗条数；与压缩 keepRecent 同源） */
    public int keepRecentWindow() { return keepRecent; }

    // ==================== 前缀稳定与单轮投影缓存（context.preservePrefixCache，2026-12-07） ====================

    /** context.preservePrefixCache；不设置时为关 = 旧行为。SessionManager / HeadlessRunner 按配置显式设置，子 Agent 沿用根任务的值 */
    private volatile boolean preservePrefixCache;
    /** 投影缓存。会话工作线程和界面线程（/status、/context 的估算）都会写：写进去的必须和源列表对得上 */
    private volatile Projection memo;
    /** 历史被改写 / 任务范围或配置变了：加一，缓存整体作废。会话工作线程和界面线程会同时加，必须是原子的
     *  （2026-12-09 审计 P0-9：以前是 volatile long 上的 ++，两个线程同时加会丢一次） */
    private final java.util.concurrent.atomic.AtomicLong projectionEpoch = new java.util.concurrent.atomic.AtomicLong();
    private volatile int projectionComputations;

    public void setPreservePrefixCache(boolean enabled) {
        preservePrefixCache = enabled;
        projectionEpoch.incrementAndGet();
        applyRequestProfile(stableProfile);   // 恢复轮的收紧是否生效随之变化
    }
    public boolean preservePrefixCache() { return preservePrefixCache; }

    /**
     * 前缀稳定模式：每条消息的投影只由它自己决定，与位置、当前任务和后来的消息都无关，所以发出去的历史逐字节不变、只追加，
     * 推理服务的前缀缓存才能一路复用。旧模式里会改写已发历史的几处这里都不做——滑出保护窗后降限额、重复工具输出去重、
     * 只留最近 2 次 AgentControl、任务切换给旧消息加前缀、摘要按当前任务重渲染、移除旧图片、工具结果预算；
     * 上下文只靠正式压缩收敛（压缩会重写整段历史，前缀在那里重置）。任务边界与最新要求由请求尾部的动态控制块交代。
     * 不发送任何私有缓存头。
     */
    private List<Message> preserveProjection(List<Message> messages, Set<String> preserved) {
        boolean compact = "compact".equals(requestProfile);
        int toolLimit = compact ? 6000 : CURRENT_TOOL_CHARS;
        int reasoningLimit = compact ? 4000 : CURRENT_REASONING_CHARS;
        Set<String> droppedControlCalls = new HashSet<String>();
        List<Message> out = new ArrayList<Message>(messages.size());
        for (Message src : messages) {
            if (src.role == Message.Role.TOOL && src.toolCallId != null && droppedControlCalls.contains(src.toolCallId))
                continue;
            // 协调结果（child_status / child_wait / child_review …）必须回给模型，每次都留；其余内部控制照旧不进请求
            boolean coordination = coordinationControl(src.name);
            if (src.role == Message.Role.TOOL && !coordination && internalControl(src.name)
                    && !preserved.contains(lower(src.name))) continue;
            if (SkillResidency.isReference(src)) { out.add(copyMessage(src)); continue; }
            Message m = copyMessage(src);
            m.origin = src.contextOrigin();
            if (m.origin != null && m.origin != Message.Origin.REAL_USER) m.userAuthored = false;
            if (m.role == Message.Role.TOOL) {
                m.content = Boolean.FALSE.equals(m.toolSucceeded) ? m.content
                        : compactForRequest(m.content, toolLimit, "工具输出");
            } else if (m.role == Message.Role.ASSISTANT) {
                m.content = compactForRequest(m.content, CURRENT_ASSISTANT_CHARS, "助手正文");
                m.reasoningContent = compactForRequest(m.reasoningContent, reasoningLimit, "历史思考");
            }
            if (m.toolCalls != null && !m.toolCalls.isEmpty()) {
                List<com.minion.core.llm.ToolCall> calls = new ArrayList<com.minion.core.llm.ToolCall>();
                for (com.minion.core.llm.ToolCall srcCall : m.toolCalls) {
                    if (!coordinationControl(srcCall.name) && internalControl(srcCall.name)
                            && !preserved.contains(lower(srcCall.name))) {
                        if (srcCall.id != null) droppedControlCalls.add(srcCall.id);
                        continue;
                    }
                    com.minion.core.llm.ToolCall call = new com.minion.core.llm.ToolCall();
                    call.id = srcCall.id;
                    call.type = srcCall.type;
                    call.name = srcCall.name;
                    call.arguments = srcCall.arguments;   // 历史参数原样保留，不换成占位
                    calls.add(call);
                }
                m.toolCalls = calls.isEmpty() ? null : calls;
                if (calls.isEmpty() && !visible(m.content)) continue;
            }
            // Provider schemas stay unchanged; material provenance is visible inside USER content only.
            if (m.role == Message.Role.USER && m.origin != null && m.origin != Message.Origin.REAL_USER
                    && m.content != null) {
                String label = "[origin=" + m.origin.name().toLowerCase(java.util.Locale.ROOT) + "]\n";
                if (SkillResidency.isSkill(m)) label = SkillResidency.bodyLabel(m);
                if (!m.content.startsWith(label)) m.content = label + m.content;
                if (SkillResidency.isSkill(m)) m.skillName = SkillResidency.nameOf(src);
            }
            out.add(m);
        }
        return out;
    }

    private static String lower(String name) {
        return name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
    }

    // ==================== P1-B 工具预算 / 外置读回 / 分层压缩 / P1-A 游标投影 ====================

    private volatile com.minion.core.config.SessionContextConfig sessionContextConfig =
            new com.minion.core.config.SessionContextConfig();
    private volatile ToolBudgetPolicy toolBudgetPolicy = ToolBudgetPolicy.fromConfig(sessionContextConfig);
    private volatile LayeredCompactor.Options layeredOptions = new LayeredCompactor.Options();
    private volatile boolean layeredCompactionEnabled = sessionContextConfig.layeredCompactionEnabled;
    private volatile ExternalToolResultStore externalToolResultStore;
    /** 当前上下文有没有模型可调用的读回入口（Memory 工具的 read_tool_result）。默认没有；宿主绑定读回入口时才置为有。
     *  没有入口就不外置——句柄给了模型也读不回，退回不外置的截断。 */
    private volatile boolean externalReadbackAvailable;
    private volatile java.nio.file.Path externalWorkspaceRoot;
    private volatile com.minion.core.agent.ActionLedger layeredLedger;
    private volatile java.util.function.Supplier<com.minion.core.agent.ActionLedger> layeredLedgerSupplier;
    private volatile String layeredSessionId = "";
    private volatile LayeredCompactor.LayeredFacts extraLayeredFacts;
    private volatile LayeredCompactor.Result lastLayeredResult;

    public void applySessionContextConfig(com.minion.core.config.SessionContextConfig cfg) {
        sessionContextConfig = cfg == null ? new com.minion.core.config.SessionContextConfig() : cfg.copy();
        toolBudgetPolicy = ToolBudgetPolicy.fromConfig(sessionContextConfig);
        layeredOptions.keepRecentMessages = sessionContextConfig.layeredKeepRecentMessages;
        layeredOptions.fullTriggerTokens = sessionContextConfig.layeredFullTriggerTokens;
        layeredCompactionEnabled = sessionContextConfig.layeredCompactionEnabled;
        rebuildExternalStore();
        projectionEpoch.incrementAndGet();
    }

    public com.minion.core.config.SessionContextConfig sessionContextConfig() { return sessionContextConfig; }

    /** 绑定分层压缩与外置存储的会话作用域；外置目录固定为 <workspaceRoot>/.minion/tool-results-ext/<sessionId 隔离子目录>。
     *  会话号或工作区根变了（/new、装载别的会话）就作废投影缓存：旧作用域下算出的投影带着旧会话的句柄。 */
    public synchronized void configureLayeredSession(String sessionId, com.minion.core.agent.ActionLedger ledger,
                                                     java.nio.file.Path workspaceRoot) {
        String next = sessionId == null ? "" : sessionId;
        boolean scopeChanged = !next.equals(layeredSessionId)
                || !java.util.Objects.equals(workspaceRoot, externalWorkspaceRoot);
        layeredSessionId = next;
        layeredLedger = ledger;
        externalWorkspaceRoot = workspaceRoot;
        rebuildExternalStore();
        if (scopeChanged) projectionEpoch.incrementAndGet();
    }

    /** 子 Agent 沿用根会话的外置作用域（同一会话目录、同一会话号）：它的句柄落在父会话目录里，读回入口也认得。 */
    public synchronized void shareLayeredSession(ContextManager root) {
        configureLayeredSession(root.layeredSessionId, root.layeredLedger, root.externalWorkspaceRoot);
    }

    private void rebuildExternalStore() {
        if (externalWorkspaceRoot != null && sessionContextConfig.toolExternalizeEnabled
                && !layeredSessionId.isEmpty()) {
            externalToolResultStore = ExternalToolResultStore.fromConfig(externalWorkspaceRoot, layeredSessionId, sessionContextConfig);
        } else externalToolResultStore = null;
    }

    public ExternalToolResultStore externalToolResultStore() { return externalToolResultStore; }

    public void setExternalReadbackAvailable(boolean available) {
        if (externalReadbackAvailable == available) return;
        externalReadbackAvailable = available;
        projectionEpoch.incrementAndGet();   // 外置与否会改变投影，旧缓存作废
    }

    public boolean externalReadbackAvailable() { return externalReadbackAvailable; }

    /** 外置时交给预算策略的存储：没有读回入口就给 null（预算策略退回不外置的截断，不写文件、不给句柄）。 */
    private ExternalToolResultStore storeForExternalize() {
        return externalReadbackAvailable ? externalToolResultStore : null;
    }

    /** 惰性提供 P0 ActionLedger（只在分层压缩真正开启时解析，显式关闭路径绝不触碰账本文件）。 */
    public void setLayeredLedgerSupplier(java.util.function.Supplier<com.minion.core.agent.ActionLedger> supplier) {
        layeredLedgerSupplier = supplier;
    }

    private volatile java.util.function.Supplier<LayeredCompactor.LayeredFacts> layeredFactsSupplier;

    /** 生产强事实来源（AgentLoop 装配：会话权限是否已收回、在等的确认、任务状态里的否定要求）：每次分层压缩前现取。 */
    public void setLayeredFactsSupplier(java.util.function.Supplier<LayeredCompactor.LayeredFacts> supplier) {
        layeredFactsSupplier = supplier;
    }

    private com.minion.core.agent.ActionLedger resolveLayeredLedger() {
        if (layeredLedger != null) return layeredLedger;
        return layeredLedgerSupplier != null ? layeredLedgerSupplier.get() : null;
    }

    public void setLayeredCompactionEnabled(boolean enabled) { layeredCompactionEnabled = enabled; }
    public boolean layeredCompactionEnabled() { return layeredCompactionEnabled; }

    public boolean toolBudgetLiveEnabled() { return sessionContextConfig.toolBudgetEnabled && toolBudgetPolicy.enabled; }

    public void setToolBudgetPolicy(ToolBudgetPolicy policy) {
        if (policy == null) return;
        toolBudgetPolicy = policy;
        sessionContextConfig.toolBudgetEnabled = policy.enabled;
        sessionContextConfig.toolSingleMaxChars = policy.singleMaxChars;
        sessionContextConfig.toolBatchMaxChars = policy.batchMaxChars;
        projectionEpoch.incrementAndGet();
    }

    public ToolBudgetPolicy toolBudgetPolicy() { return toolBudgetPolicy; }

    public void setLayeredOptions(LayeredCompactor.Options options) {
        if (options != null) layeredOptions = options.copy();
    }
    public LayeredCompactor.Options layeredOptions() { return layeredOptions.copy(); }
    public void setExtraLayeredFacts(LayeredCompactor.LayeredFacts facts) { extraLayeredFacts = facts; }
    public LayeredCompactor.Result lastLayeredResult() { return lastLayeredResult; }

    /** 预算计量来源说明：有 provider usage 观测样本时标 provider_usage_calibrated，否则明确为本地 estimated。 */
    public String tokenSourceForBudget() {
        return lastObservedRequestTokens > 0 ? "provider_usage_calibrated" : "estimated";
    }

    /** 直接调用即生效的批次预算入口（不受 live 接线开关影响，但尊重 policy 内 tier/预算数值）。 */
    public ToolBudgetPolicy.BudgetedBatch budgetToolBatch(List<ToolBudgetPolicy.ToolOutputItem> items, String tokenSource) {
        return toolBudgetPolicy.copy(true).apply(items, storeForExternalize(),
                tokenSource == null ? tokenSourceForBudget() : tokenSource);
    }

    public ToolBudgetPolicy.BudgetedBatch budgetToolBatch(List<ToolBudgetPolicy.ToolOutputItem> items) {
        return budgetToolBatch(items, tokenSourceForBudget());
    }

    /** 对 role=TOOL 消息列表应用单次+批次预算，返回预算后的消息副本。 */
    public List<Message> budgetToolResultMessages(List<Message> toolMessages) {
        ToolBudgetPolicy policy = toolBudgetPolicy.copy(true);
        return policy.applyToMessages(toolMessages, storeForExternalize(), tokenSourceForBudget());
    }

    /** 授权分段读回外置原文：跨 sessionId 或未绑定存储一律拒绝（返回 ok=false 且 content 为空）。 */
    public ExternalToolResultStore.ReadResult readToolResultSegment(String sessionId, String handle, int offset, int maxChars) {
        ExternalToolResultStore store = externalToolResultStore;
        if (sessionId == null || !sessionId.equals(layeredSessionId) || store == null)
            return ExternalToolResultStore.ReadResult.deny(ExternalToolResultStore.ERR_CROSS_SESSION, "跨会话或未授权外置句柄读取已拒绝");
        return store.read(sessionId, handle, offset, maxChars);
    }

    public List<Message> microCompactLayered(List<Message> messages) {
        LayeredCompactor compactor = new LayeredCompactor(llm, resolveLayeredLedger(), layeredSessionId, storeForExternalize());
        LayeredCompactor.Result r = compactor.microCompact(messages, layeredOptions);
        lastLayeredResult = r;
        lastCompressAttempted = true;
        lastCompressedPrefixCount.set(0);
        clearObservedRequestTokens();
        return r.messages;
    }

    public List<Message> compressLayered(List<Message> messages) {
        return compressLayered(messages, null, null, false);
    }

    public List<Message> compressLayered(List<Message> messages, boolean forceFull) {
        return compressLayered(messages, null, null, forceFull);
    }

    public List<Message> compressLayered(List<Message> messages, String taskState, String objective, boolean forceFull) {
        LayeredCompactor compactor = new LayeredCompactor(llm, resolveLayeredLedger(), layeredSessionId, storeForExternalize());
        java.util.function.Supplier<LayeredCompactor.LayeredFacts> live = layeredFactsSupplier;
        LayeredCompactor.LayeredFacts facts = null;
        if (extraLayeredFacts != null || live != null) {
            facts = new LayeredCompactor.LayeredFacts();
            facts.mergeFrom(extraLayeredFacts);
            if (live != null) {
                try {
                    facts.mergeFrom(live.get());
                } catch (RuntimeException unavailable) {
                    // 读不出当前权限 / 待确认状态时按「不合格」算：写明状态未知，不当作「没有收回、没有在等的确认」
                    facts.unknownSideEffects.add(LayeredCompactor.CURRENT_STATE_MARK + " 会话权限与待确认状态读取异常"
                            + "（按最保守处理：写类与外部动作先只读核对）: " + unavailable.getMessage());
                }
            }
        }
        LayeredCompactor.Result r = compactor.compact(messages, layeredOptions, facts, taskState, objective, forceFull);
        lastLayeredResult = r;
        boolean microReduced = r.externalizedOldResults > 0 || r.foldedDuplicates > 0;
        lastCompressAttempted = r.compressedPrefixCount > 0 || forceFull || microReduced;
        compressionAborted = false;
        lastCompressedPrefixCount.set(r.stage.equals("full") ? Math.max(0, Math.min(messages.size(), r.compressedPrefixCount)) : 0);
        clearObservedRequestTokens();
        return r.messages;
    }

    /**
     * P1-A ↔ P1-B 对齐的后台输出增量投影：只携带本次游标之后的增量片段与最新游标，不重复历史全量输出。
     * 增量本身超单次预算时外置溢出部分并在头部元数据给出 overflowHandle / omitted / nextOffset。
     */
    public Message projectBackgroundOutput(String toolCallId, String runId, String stdoutDelta, String stderrDelta,
                                           long nextStdoutCursor, long nextStderrCursor, String status, boolean hasMore) {
        String out = stdoutDelta == null ? "" : stdoutDelta;
        String err = stderrDelta == null ? "" : stderrDelta;
        int singleBudget = Math.max(1024, toolBudgetPolicy.effectiveSingleMaxChars());
        int bodyBudget = Math.max(256, singleBudget - 600);

        com.google.gson.JsonObject head = new com.google.gson.JsonObject();
        head.addProperty("kind", "background-output-delta");
        head.addProperty("runId", runId == null ? "" : runId);
        head.addProperty("deltaOnly", true);
        head.addProperty("status", status == null ? "" : status);
        head.addProperty("stdoutCursor", nextStdoutCursor);
        head.addProperty("stderrCursor", nextStderrCursor);
        head.addProperty("nextStdoutCursor", nextStdoutCursor);
        head.addProperty("nextStderrCursor", nextStderrCursor);
        head.addProperty("nextCursor", nextStdoutCursor + ":" + nextStderrCursor);
        head.addProperty("hasMore", hasMore);

        long omittedChars = 0;
        int tailAllowance = Math.max(64, bodyBudget / 4);
        String outShown = out, errShown = err;
        if (out.length() + err.length() > bodyBudget) {
            int keepOut = Math.min(out.length(), Math.max(0, (bodyBudget - tailAllowance) * 3 / 4));
            int keepErr = Math.min(err.length(), Math.max(0, (bodyBudget - tailAllowance) - keepOut));
            omittedChars = (out.length() - keepOut) + (err.length() - keepErr);
            ExternalToolResultStore store = storeForExternalize();
            if (store != null && store.sessionId().equals(layeredSessionId)) {
                ExternalToolResultStore.ExternalResult ext = store.externalize(("[stdout]\n" + out + "\n[stderr]\n" + err), "ProcessOutputDelta");
                if (ext.ok) head.addProperty("overflowHandle", ext.handle);
            }
            head.addProperty("omitted", omittedChars);
            head.addProperty("offset", keepOut);
            head.addProperty("nextOffset", keepOut);
            outShown = out.substring(0, Math.min(keepOut, out.length()));
            errShown = err.substring(0, Math.min(keepErr, err.length()));
        } else {
            head.addProperty("omitted", 0L);
            head.addProperty("offset", 0);
            head.addProperty("nextOffset", 0);
        }
        String content = head.toString() + "\n[stdout 增量]\n" + outShown + (errShown.isEmpty() ? "" : "\n[stderr 增量]\n" + errShown);
        Message m = toolCallId != null && !toolCallId.isEmpty()
                ? Message.toolResult(toolCallId, "TaskOutput", content, true)
                : Message.taskControl("[后台进程增量游标投影]\n" + content);
        return m;
    }

    /** 交给调用方的永远是独立副本：调用方改自己那份，不会污染缓存里的 */
    private static List<Message> copyProjection(List<Message> projected) {
        List<Message> out = new ArrayList<Message>(projected.size());
        for (Message m : projected) out.add(m == null ? null : copyMessage(m));
        return out;
    }

    private static final int STAMP_SLOTS = 25;

    /** 缓存键：源列表本身，加上每条消息上会影响投影的字段的当时值；只做引用 / 值比较，不序列化任何内容 */
    private static final class Projection {
        final List<Message> source;
        final Set<String> preserved;
        final long epoch;
        final Object[] stamps;
        List<Message> result;

        /** @param snap 源列表此刻的拷贝：时间戳按它打。算完投影后用 {@link #covers} 对着源列表复核，对得上才进缓存 */
        Projection(List<Message> source, Set<String> preserved, long epoch, List<Message> snap) {
            this.source = source;
            this.preserved = preserved;
            this.epoch = epoch;
            stamps = new Object[snap.size() * STAMP_SLOTS];
            for (int i = 0; i < snap.size(); i++) stamp(snap.get(i), stamps, i * STAMP_SLOTS);
        }

        boolean covers(List<Message> messages) {
            if (messages != source) return false;
            final int size = messages.size();
            if (stamps.length != size * STAMP_SLOTS) return false;
            try {
                for (int i = 0; i < size; i++)
                    if (!unchanged(messages.get(i), stamps, i * STAMP_SLOTS)) return false;
            } catch (RuntimeException concurrentChange) { return false; }
            return true;
        }

        private static void stamp(Message m, Object[] a, int s) {
            a[s] = m; a[s + 1] = m.role; a[s + 2] = m.content; a[s + 3] = m.reasoningContent;
            a[s + 4] = callsHash(m.toolCalls); a[s + 5] = m.toolCallId; a[s + 6] = m.name;
            a[s + 7] = m.summary; a[s + 8] = m.pinned; a[s + 9] = m.images; a[s + 10] = m.supplement;
            a[s + 11] = m.userAuthored; a[s + 12] = m.toolImage; a[s + 13] = m.replyToToolCallId;
            a[s + 14] = m.steeringId; a[s + 15] = m.ts; a[s + 16] = m.eventId; a[s + 17] = m.taskId;
            a[s + 18] = m.taskRevision; a[s + 19] = m.origin; a[s + 20] = m.sourceEventId;
            a[s + 21] = m.skillName; a[s + 22] = m.sourcePath; a[s + 23] = m.sourceVersion;
            a[s + 24] = m.toolSucceeded;
        }

        private static boolean unchanged(Message m, Object[] a, int s) {
            return m == a[s] && m.role == a[s + 1] && m.content == a[s + 2] && m.reasoningContent == a[s + 3]
                    && callsHash(m.toolCalls) == (Integer) a[s + 4] && m.toolCallId == a[s + 5] && m.name == a[s + 6]
                    && m.summary == (Boolean) a[s + 7] && m.pinned == (Boolean) a[s + 8] && m.images == a[s + 9]
                    && m.supplement == (Boolean) a[s + 10] && m.userAuthored == (Boolean) a[s + 11]
                    && m.toolImage == (Boolean) a[s + 12] && m.replyToToolCallId == a[s + 13]
                    && m.steeringId == a[s + 14] && m.ts == (Long) a[s + 15] && m.eventId == a[s + 16]
                    && m.taskId == a[s + 17] && m.taskRevision == a[s + 18] && m.origin == a[s + 19]
                    && m.sourceEventId == a[s + 20] && m.skillName == a[s + 21] && m.sourcePath == a[s + 22]
                    && m.sourceVersion == a[s + 23] && m.toolSucceeded == a[s + 24];
        }

        /** 工具调用列表可能被原地改（换 arguments）：按内容算一个轻量摘要，String 的 hashCode 自带缓存 */
        private static int callsHash(List<com.minion.core.llm.ToolCall> calls) {
            if (calls == null) return 0;
            int h = calls.size();
            for (com.minion.core.llm.ToolCall c : calls)
                h = h * 31 + (c.id == null ? 0 : c.id.hashCode()) + (c.name == null ? 0 : c.name.hashCode())
                        + (c.arguments == null ? 0 : c.arguments.hashCode());
            return h;
        }
    }

    // ==================== §5.6 工具结果预算（toolResults.budget.enabled 默认 false） ====================

    /** 旧工具结果超预算时在请求副本中替换为摘要（保留尾部保护窗原样；会话原文不动） */
    private volatile boolean toolResultBudgetEnabled;
    private volatile int toolResultBudgetChars = 2000;

    public void setToolResultBudget(boolean enabled, int chars) {
        this.toolResultBudgetEnabled = enabled;
        this.toolResultBudgetChars = Math.max(500, chars);
        projectionEpoch.incrementAndGet();
    }

    private List<Message> applyToolResultBudget(List<Message> projected) {
        if (!toolResultBudgetEnabled || projected.size() <= 12) return projected;
        int protectedFrom = projected.size() - 12;   // 最近 12 条消息（保护窗）不替换
        for (int i = 0; i < protectedFrom; i++) {
            Message m = projected.get(i);
            if (m.role != Message.Role.TOOL || m.content == null) continue;
            if (m.summary || m.content.length() <= toolResultBudgetChars) continue;
            if (Boolean.FALSE.equals(m.toolSucceeded)) {
                int tail=Math.min(1500,m.content.length());
                m.content="[失败工具输出已折叠；保留结尾错误]\n"
                        +m.content.substring(m.content.length()-tail);
                continue;
            }
            m.content = m.content.substring(0, Math.min(500, m.content.length()))
                    + "\n…[旧工具结果超预算已折叠（原 " + m.content.length()
                    + " 字符）；需要完整内容请用工具重新获取]";
        }
        return projected;
    }

    private static boolean internalControl(String name) {
        if (name == null) return false;
        String normalized=name.toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("agentcontrol") || normalized.equals("todowrite")
                || normalized.equals("todoread")
                || normalized.equals("discovertools") || normalized.equals("context")
                || normalized.equals("skill");
    }

    /** 子任务协调的控制面（child_status / child_wait / child_review / child_cancel / child_retry …）：结果必须回给模型 */
    private static boolean coordinationControl(String name) {
        return name != null && "agentcontrol".equals(name.toLowerCase(java.util.Locale.ROOT));
    }

    private static boolean visible(String text) {
        return text!=null && !text.trim().isEmpty();
    }

    /** Compact map key; verify full equality before dedup so hash collisions never discard output. */
    private static String toolOutputKey(Message m) {
        return String.valueOf(m.name)+":"+m.content.length()+":"+m.content.hashCode();
    }

    private static Message copyMessage(Message src) {
        Message m = new Message();
        m.role = src.role;
        m.content = src.content;
        m.reasoningContent = src.reasoningContent;
        m.toolCalls = src.toolCalls;
        m.toolCallId = src.toolCallId;
        m.name = src.name;
        m.summary = src.summary;
        m.pinned = src.pinned;
        m.images = src.images;
        m.supplement = src.supplement;
        m.userAuthored = src.userAuthored;
        m.toolImage = src.toolImage;
        m.replyToToolCallId = src.replyToToolCallId;
        m.steeringId = src.steeringId;
        m.ts = src.ts;
        m.eventId = src.eventId;
        m.taskId = src.taskId;
        m.taskRevision = src.taskRevision;
        m.origin = src.origin;
        m.sourceEventId = src.sourceEventId;
        m.skillName = src.skillName;
        m.sourcePath = src.sourcePath;
        m.sourceVersion = src.sourceVersion;
        m.toolSucceeded = src.toolSucceeded;
        return m;
    }

    private static String compactForRequest(String text, int limit, String label) {
        if (text == null || text.length() <= limit) return text;
        int head = limit * 2 / 3;
        int tail = limit - head;
        return text.substring(0, head) + "\n...[" + label + "中间已省略 "
                + (text.length() - limit) + " 字符；完整内容仍保存在本地历史]...\n"
                + text.substring(text.length() - tail);
    }

    /** 历史工具调用的参数占位：必须始终是合法 JSON（assistant.tool_calls.function.arguments 的硬性要求）。
     *  用 Gson 构造——工具名来自模型输出，可能带反斜杠 / 换行 / 控制字符，手工拼字符串时只去掉引号是不够的
     *  （2026-12-04 审查）。字段顺序与以前一致。 */
    private static String compactArguments(String tool, String json, int limit) {
        if (json == null || json.length() <= limit) return json;
        com.google.gson.JsonObject placeholder = new com.google.gson.JsonObject();
        placeholder.addProperty("_minion_compacted", true);
        placeholder.addProperty("_original_chars", json.length());
        placeholder.addProperty("_do_not_copy", true);
        placeholder.addProperty("_tool", tool == null ? "" : tool);
        placeholder.addProperty("_reason", "历史参数已压缩，这不是可执行参数；需要重派请重新生成完整参数");
        return placeholder.toString();
    }

    /** 按完整回合链切块。summary 消息跳过（已压缩过，不再参与）；技能及其引用跳过
     *  （由 compress 按有界配额投影）；system 消息跳过（系统提示词不并入链、
     *  不进入压缩批次，由 compress 原样保留）。 */
    public static List<List<Message>> chunkChains(List<Message> messages) {
        List<List<Message>> chains = new ArrayList<List<Message>>();
        List<Message> cur = new ArrayList<Message>();
        for (Message m : messages) {
            if (m.summary || SkillResidency.isSkill(m) || SkillResidency.isReference(m) || m.role == Message.Role.SYSTEM) {
                flush(chains, cur);
                continue;
            }
            cur.add(m);
            if (m.role == Message.Role.ASSISTANT
                    && (m.toolCalls == null || m.toolCalls.isEmpty())) {
                flush(chains, cur); // 无工具调用的 assistant 结束一条链
            }
        }
        flush(chains, cur);
        return chains;
    }

    private static void flush(List<List<Message>> chains, List<Message> cur) {
        if (!cur.isEmpty()) {
            chains.add(new ArrayList<Message>(cur));
            cur.clear();
        }
    }

    /** 保留区动态缩小：keep 条数起步，保留区 token 占比 > KEEP_RATIO 且条数 > KEEP_MIN
     *  时减半重算。take==0 但上下文已超阈值时同样强制缩小：消息条数少但单条超长
     *  （如 43 轮长思考/大工具输出，token 已 99% 而条数 ≤ keepRecent）时，
     *  修复前 take==0 直接原样返回，误报"暂无可压缩内容"。返回要压缩的链数（前 take 个链）。 */
    private int takeChains(List<List<Message>> chains, int limit, List<Message> messages) {
        int take = computeTake(chains, limit);
        int total = TokenCounter.estimateMessages(messages);
        boolean force = take == 0 && shouldCompress(messages); // 条数不足但 token 超阈值：强制缩小
        while ((force || take > 0) && limit > KEEP_MIN) {
            int keptTokens = 0;
            for (int i = take; i < chains.size(); i++) {
                keptTokens += TokenCounter.estimateMessages(chains.get(i));
            }
            if (take > 0 && (double) keptTokens / total <= KEEP_RATIO) break;
            limit = Math.max(KEEP_MIN, limit / 2); // 减半不跌破下限（如 13 → 12，而非 6）
            int next = computeTake(chains, limit);
            if (next == 0) break; // 缩到下限仍全保留（消息 ≤ KEEP_MIN 条）：真无可压缩
            take = next;
        }
        return take;
    }

    /** 从后往前按链累计：保留的完整链条数总和 ≤ limit。返回首个保留链的下标（= 要压缩的链数）。 */
    private int computeTake(List<List<Message>> chains, int limit) {
        int kept = 0;
        int take = chains.size();
        for (int i = chains.size() - 1; i >= 0; i--) {
            int size = chains.get(i).size();
            if (kept + size > limit) break;
            kept += size;
            take = i;
        }
        return take;
    }

    /** 压缩：链为单位，摘要置前；保留最近 keepRecent 条原文。失败分段递归降级，全部失败原样返回。 */
    public List<Message> compress(List<Message> messages) {
        return compress(messages, keepRecent, false, null);
    }

    /** 任务清单由 AgentLoop 注入；独立于模型生成的摘要保留。 */
    public List<Message> compress(List<Message> messages, String taskState) {
        return compress(messages, keepRecent, false, taskState);
    }

    public List<Message> compress(List<Message> messages, String taskState, String objective) {
        return compress(messages, keepRecent, false, taskState, objective);
    }

    public List<Message> compressForRecovery(List<Message> messages, String taskState, String objective) {
        return compress(messages, EMERGENCY_KEEP, true, taskState, objective);
    }

    /**
     * 服务端明确返回上下文超限后的强制压缩。它不依赖本地窗口估算（配置值可能大于
     * 内网模型真实窗口），并允许压缩当前尚未结束的工具链，只保留最近少量原文。
     */
    public List<Message> compressForRecovery(List<Message> messages) {
        return compress(messages, EMERGENCY_KEEP, true, null);
    }

    public List<Message> compressForRecovery(List<Message> messages, String taskState) {
        return compress(messages, EMERGENCY_KEEP, true, taskState);
    }

    private List<Message> compress(List<Message> messages, int requestedKeep, boolean force,
                                   String taskState) {
        return compress(messages, requestedKeep, force, taskState, null);
    }

    private List<Message> compress(List<Message> messages, int requestedKeep, boolean force,
                                   String taskState, String objective) {
        return compress(messages, requestedKeep, force, taskState, objective, false);
    }

    /**
     * 服务端超限 / 首 token 超时后的自动恢复用这个，而不是 {@link #compressForRecovery}：只发一次请求概括最新的一段历史，
     * 更早的链不再逐段摘要（随采纳一起归档，Memory.read_task 仍可读到）。
     * 与 Claude Code 的 compact 一致——一次请求概括全部，请求本身过长就丢弃最早的部分重试（CC-1180）。
     * 内网慢模型吞不下整段历史：原先切段摘要再两两合并，9.8 万 token 要 7～8 次串行请求、十几分钟。
     */
    public List<Message> compressNewestForRecovery(List<Message> messages, String taskState, String objective) {
        return compress(messages, EMERGENCY_KEEP, true, taskState, objective, true);
    }

    private List<Message> compress(List<Message> messages, int requestedKeep, boolean force,
                                   String taskState, String objective, boolean newestOnly) {
        lastCompressedPrefixCount.set(0);
        compressionAborted = false;
        compressionCalls = 0;
        compressionTruncationNote = null;
        lastCompressRateLimited = false;
        // 超长单链先按消息均分拆成 ≤ SEGMENT_MIN 的子链：否则单链段无法在链边界二分，
        // splitByTokens 会把 mid 钳回 from，产生同参数递归 → 无限递归栈溢出
        List<List<Message>> chains = splitOversizedChains(chunkChains(messages));
        int take = takeChains(chains, requestedKeep, messages);
        if (force && take == 0 && !chains.isEmpty()) {
            // 单条未结束链也必须可恢复：将其纳入摘要，而不是因“近期消息需保留”原样返回。
            take = chains.size();
        }
        if (take == 0) {
            lastCompressAttempted = false; // 真无可压缩（未达压缩条件）
            lastCompressedPrefixCount.set(0);
            return messages; // 全部要保留，无需压缩
        }
        lastCompressAttempted = true; // 已尝试：后续无论成败都不是"无可压缩"

        String oldSummary = priorSummaries(messages);
        // The exact objective lives in TaskState and the immutable event journal.
        // Re-inserting a 200K original into every summary would defeat compaction.
        String controlObjective = objective != null ? objective : activeTaskId == null ? null
                : activeObjective != null ? activeObjective : latestRequirement;
        String currentTask = controlObjective != null ? compactTask(controlObjective) : currentTask(messages);
        if (oldSummary != null && currentTask != null && controlObjective == null)
            oldSummary = "【当前有效任务，以此为准】\n" + currentTask + "\n" + oldSummary;
        // Control is not a successfully compressed prefix on model failure.
        compressionControl = controlObjective == null ? null : "【当前控制记录，不得改写；完整原文可用 Memory.read_task 分页读取】\n"
                + compactTask(controlObjective) + "\n" + compactTask(taskState == null ? "" : taskState);
        if (compressionControl != null && latestRequirement != null && !latestRequirement.equals(controlObjective))
            compressionControl += "\n【最新有效用户要求：高于冲突的原目标、旧摘要和旧计划】\n" + compactTask(latestRequirement);
        SegResult res;
        try { res = newestOnly ? compressNewest(chains, take, oldSummary) : compressChains(chains, 0, take, oldSummary); }
        finally { compressionControl = null; compressionTruncationNote = null; }
        if (res == null) {
            System.err.println("[minion] 压缩失败，跳过本轮");
            return messages;
        }
        // Original skill events stay immutable; only the bounded active set remains resident.
        List<Message> result = new ArrayList<Message>();
        for (Message m : messages) {
            if (m.role == Message.Role.SYSTEM) result.add(m); // system 原样保留，置于最前
        }
        for (Message m : res.messages) {
            if (m.summary) result.add(summaryMsg(summaryBody(m.content), currentTask, taskState));
            else result.add(m);
        }
        result.addAll(SkillResidency.select(messages, activeTaskId, activeRevision, activeSkillNames).retained(messages));
        for (int i = take; i < chains.size(); i++) {
            result.addAll(chains.get(i)); // 保留未被压缩的链
        }
        int cutoff=take>=chains.size()?messages.size():firstMessageIndex(messages,chains.get(take).get(0));
        lastCompressedPrefixCount.set(Math.max(0,Math.min(messages.size(),cutoff)));
        clearObservedRequestTokens();
        return result;
    }

    private static int firstMessageIndex(List<Message> messages,Message marker){
        if(marker==null)return messages.size();
        for(int i=0;i<messages.size();i++){
            Message candidate=messages.get(i);
            if(candidate==marker)return i;
            if(marker.eventId!=null&&marker.eventId.equals(candidate.eventId))return i;
        }
        return messages.size();
    }

    private String priorSummaries(List<Message> messages) {
        StringBuilder out = new StringBuilder();
        for (Message m : messages) {
            if (!m.summary || m.content == null || m.content.trim().isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append("【已有历史资料，请按任务及修订区分，不继承过期待办】\n")
                    .append(activeTaskId == null ? summaryBody(m.content)
                            : StructuredCheckpoint.forTask(m,activeTaskId,activeRevision,activeObjective,latestRequirement));
        }
        return out.length() == 0 ? null : out.toString();
    }

    private static String summaryBody(String content) {
        if (content == null) return "";
        int background = content.indexOf(TASK_END);
        String body = content;
        if (content.startsWith("【历史对话摘要】\n") && background >= 0)
            body = content.substring(background + TASK_END.length());
        else if (content.startsWith("【历史对话摘要】\n"))
            body = content.substring("【历史对话摘要】\n".length());
        int state = body.indexOf(TASK_STATE_START);
        return state >= 0 ? body.substring(0, state) : body;
    }

    private static String currentTask(List<Message> messages) {
        String oldTask = null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m.summary && m.content != null && oldTask == null) {
                int start = m.content.indexOf(TASK_START);
                int end = m.content.indexOf(TASK_END, start + TASK_START.length());
                if (start >= 0 && end > start) oldTask = m.content.substring(start + TASK_START.length(), end);
            }
            if (!m.isUserInstruction()) continue;
            String text = m.content.trim();
            if (text.isEmpty() || continuation(text)) continue;
            return compactTask(text);
        }
        return oldTask;
    }

    private static boolean continuation(String text) {
        String t = text.replaceAll("[\\s，。！!？?、,.]", "");
        return t.matches("(?i)(继续.*|接着.*|恢复.*|完成.*(之前|未完成).*|为什么.*(停|不执行|不生成).*|"
                + "怎么.*(停|不执行|不生成).*|又.*(停|不执行|不生成).*|好的|好|确认|是|同意|ok|yes|1)");
    }

    private static String compactTask(String text) {
        if (text.length() <= MAX_TASK_CHARS) return text;
        int half = MAX_TASK_CHARS / 2;
        return text.substring(0, half) + "\n[原始指令中间过长，已省略]\n"
                + text.substring(text.length() - half);
    }

    private Message summaryMsg(String text, String task, String taskState) {
        StringBuilder out = new StringBuilder();
        if (task != null && !task.trim().isEmpty())
            out.append(TASK_START).append(task).append(TASK_END);
        else out.append("【历史背景】\n");
        out.append(text == null ? "" : StructuredCheckpoint.bindLatest(text, latestRequirement == null ? task : latestRequirement));
        if (taskState != null && !taskState.trim().isEmpty())
            out.append(TASK_STATE_START)
                    .append(compactTask(taskState.trim()));
        Message summary = summaryMsg(out.toString());
        summary.taskId = activeTaskId;
        summary.taskRevision = activeRevision;
        return summary;
    }

    private static class SegResult {
        final String summary;         // 本段完全成功时的摘要文本；null = 未完全成功
        final List<Message> messages; // 本段输出（摘要置前+失败原文）；null = 段整体失败
        SegResult(String summary, List<Message> messages) {
            this.summary = summary;
            this.messages = messages;
        }
    }

    /** 压缩 chains[from,to)，prefix 为上游摘要文本（可为 null）。递归降级：
     *  整体成功 → 单摘要；失败且段 > SEGMENT_MIN → token 均衡二分递归；
     *  失败且已最小段 → prefix(如有)+原文。返回 null = 本段整体失败。 */
    private SegResult compressChains(List<List<Message>> chains, int from, int to, String prefix) {
        if (compressionAborted) return null;   // 用户已中断：余下各段不再发请求，整次压缩按失败返回
        String batch=buildBatch(chains, from, to);
        // A nominal 1M chat window does not mean the local summarizer can digest a
        // 200K+ batch reliably. Split before sending, rather than waiting for a 400/timeout.
        boolean oversized=TokenCounter.estimate(batch)+TokenCounter.estimate(prefix)
                +TokenCounter.estimate(compressionControl)>COMPRESS_BATCH_SAFE_TOKENS;
        String s = oversized && to-from>1 ? null : callLlm(prefix, batch);
        if (s != null && !s.trim().isEmpty()) {
            String t = s.trim();
            return new SegResult(t, Collections.singletonList(summaryMsg(t)));
        }
        if (to-from<=1 || (!oversized && countMessages(chains, from, to) <= SEGMENT_MIN)) {
            if (prefix == null) return null; // 无上游摘要且本段失败 → 整体失败
            List<Message> out = new ArrayList<Message>();
            out.add(summaryMsg(prefix));
            for (int i = from; i < to; i++) out.addAll(chains.get(i));
            return new SegResult(null, out);
        }
        int mid = splitByTokens(chains, from, to);
        SegResult left = compressChains(chains, from, mid, prefix);
        if (left == null) {
            // 左段全败：右段带原 prefix 压，左段原文保留在结果尾部
            SegResult right = compressChains(chains, mid, to, prefix);
            if (right == null) return null;
            List<Message> out = new ArrayList<Message>(right.messages);
            for (int i = from; i < mid; i++) out.addAll(chains.get(i));
            return new SegResult(right.summary, out);
        }
        if (left.summary != null) {
            // 左段完全成功：摘要A 作 prefix 压右段（合并），左段摘要由右段结果取代
            SegResult right = compressChains(chains, mid, to, left.summary);
            if (right == null) {
                // 右段整体失败：摘要A + 右段原文（原文不得因降级丢失）
                List<Message> out = new ArrayList<Message>(left.messages);
                for (int i = mid; i < to; i++) out.addAll(chains.get(i));
                return new SegResult(left.summary, out);
            }
            return right;
        }
        // 左段部分成功（含失败原文）：右段独立压，两侧结果摘要统一置前拼接
        SegResult right = compressChains(chains, mid, to, null);
        if (right == null) {
            // 右段整体失败：左段部分结果 + 右段原文（原文不得因降级丢失）
            List<Message> out = new ArrayList<Message>(left.messages);
            for (int i = mid; i < to; i++) out.addAll(chains.get(i));
            return new SegResult(left.summary, out);
        }
        List<Message> out = new ArrayList<Message>();
        for (Message m : left.messages) if (m.summary) out.add(m);
        for (Message m : right.messages) if (m.summary) out.add(m);
        for (Message m : left.messages) if (!m.summary) out.add(m);
        for (Message m : right.messages) if (!m.summary) out.add(m);
        return new SegResult(null, out);
    }

    /**
     * 恢复路径：取最新的、连同已有摘要和控制记录不超过单批上限的几条链，一次请求概括；[0, from) 的早期链不进入结果
     * （Claude Code 的 truncateHeadForPTLRetry：丢掉最早的部分，有损但能解困）。这一段仍超长（单条巨型链）
     * 或摘要失败时沿用 {@link #compressChains} 的二分降级；整段失败返回 null，调用方原样返回历史。
     */
    private SegResult compressNewest(List<List<Message>> chains, int take, String prefix) {
        int from = take - 1;
        while (from > 0 && batchTokens(chains, from - 1, take, prefix) <= COMPRESS_BATCH_SAFE_TOKENS) from--;
        if (from > 0) compressionTruncationNote = "\n[更早的 " + from + " 个回合没有纳入本次摘要：原文已归档，可按来源检索；"
                + "其中未在已有摘要或当前控制记录里出现的内容，不得凭空推断。]\n";
        return compressChains(chains, from, take, prefix);
    }

    private int batchTokens(List<List<Message>> chains, int from, int to, String prefix) {
        return TokenCounter.estimate(buildBatch(chains, from, to)) + TokenCounter.estimate(prefix)
                + TokenCounter.estimate(compressionControl);
    }

    /** 拼压缩批次文本；prefix 非空时置于批次前（上游摘要参与下游合并） */
    private String callLlm(String prefix, String batch) {
        if (compressionAborted) return null;
        StringBuilder sb = new StringBuilder();
        if (compressionControl != null) sb.append(compressionControl).append('\n');
        if (prefix != null) sb.append(prefix).append('\n');
        if (compressionTruncationNote != null) sb.append(compressionTruncationNote);
        sb.append(batch);
        // §1.6 SideQuery：侧路压缩摘要统一通道（≤2 次重试、认证错误即弃、限流/过载在预算内按主请求同口径退避、失败不中断主循环）。
        // 被用户取消的请求不得重试，并要让整次压缩立即放弃：否则按了停止，其余各段的请求照发
        com.minion.core.llm.SideQuery.Outcome outcome = com.minion.core.llm.SideQuery.completeTracked(llm,
                Collections.singletonList(Message.taskControl(sb.toString())), COMPRESS_SYSTEM, "compact");
        if (outcome.cancelled) compressionAborted = true;
        if (outcome.rateLimited) lastCompressRateLimited = true;   // 限流导致的失败不计入自动压缩熔断
        else if (outcome.text != null) lastCompressRateLimited = false;
        compressionCalls++;
        DiagnosticLog.info("compact", "压缩摘要请求 " + compressionCalls + (outcome.text == null ? " 失败" : " 完成"));
        return outcome.text;
    }

    private String buildBatch(List<List<Message>> chains, int from, int to) {
        StringBuilder batch = new StringBuilder();
        int older = 0;
        for (int i = from; i < to; i++) {
            for (Message m : chains.get(i)) {
                if (activeTaskId != null && m.taskId != null && !activeTaskId.equals(m.taskId)) {
                    older++; continue;
                }
                batch.append('[').append(m.role).append(']');
                if (m.contextOrigin() != null) batch.append("[origin=")
                        .append(m.contextOrigin().name().toLowerCase(java.util.Locale.ROOT)).append(']');
                if (m.eventId != null) batch.append("[event=").append(m.eventId).append("]");
                if (m.taskId != null) batch.append("[task=").append(m.taskId).append("]");
                if (activeTaskId != null && m.revision() > 0 && m.revision() < activeRevision)
                    batch.append("[旧修订：已完成证据仍可核对；冲突要求和旧计划不得生成当前待办]");
                if (m.role == Message.Role.USER && !m.isUserInstruction()) batch.append("[系统/工具资料，非用户要求]");
                if (Boolean.FALSE.equals(m.toolSucceeded)) batch.append("[失败回执，未经后续证据核验不能当作已解决]");
                if (m.content != null) batch.append(' ').append(compactField(m.content));
                // 历史思考包含猜想、废弃分支和旧计划，不是事实来源；原文照常归档，
                // 不再把大段思考送入摘要模型，更不能由此推导新的待办。
                if (m.toolCalls != null && !m.toolCalls.isEmpty()) {
                    batch.append(" [工具: ");
                    for (com.minion.core.llm.ToolCall tc : m.toolCalls) {
                        batch.append(tc.name).append(' ');
                        if (tc.arguments != null) batch.append(compactField(tc.arguments)).append(' ');
                    }
                    batch.append(']');
                }
                batch.append('\n');
            }
        }
        if (older > 0) batch.append("\n[另有 ").append(older).append(" 条较早任务记录将保留在原文归档；不属于当前目标，不能推导为当前未完成或下一步。]\n");
        return batch.toString();
    }

    /** 巨型文件/SQL/命令输出只取首尾，保留错误结尾和关键开头，并明确告知摘要模型发生过截断。 */
    private static String compactField(String text) {
        if (text == null || text.length() <= COMPRESS_FIELD_CHARS) return text;
        int head = COMPRESS_FIELD_CHARS * 2 / 3;
        int tail = COMPRESS_FIELD_CHARS - head;
        return text.substring(0, head) + "\n...[中间内容过长，压缩时已省略 "
                + (text.length() - COMPRESS_FIELD_CHARS) + " 字符]...\n"
                + text.substring(text.length() - tail);
    }

    private int countMessages(List<List<Message>> chains, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++) n += chains.get(i).size();
        return n;
    }

    /** 按 token 均衡二分（链为边界），mid 严格落在 (from, to) 内 */
    private int splitByTokens(List<List<Message>> chains, int from, int to) {
        int total = 0;
        for (int i = from; i < to; i++) total += TokenCounter.estimateMessages(chains.get(i));
        int half = total / 2;
        int acc = 0;
        int mid = from + 1;
        for (int i = from; i < to - 1; i++) {
            acc += TokenCounter.estimateMessages(chains.get(i));
            if (acc >= half) {
                mid = i + 1;
                break;
            }
        }
        if (mid <= from) mid = from + 1;
        if (mid >= to) mid = to - 1;
        return mid;
    }

    /** 拆分超长单链（> SEGMENT_MIN 条消息）为 ≤ SEGMENT_MIN 的子链，保持消息顺序。
     *  保证递归中任何 countMessages > SEGMENT_MIN 的段至少含 2 条链，splitByTokens 的
     *  mid 必严格落在 (from, to) 内，杜绝单链段同参数无限递归。 */
    static List<List<Message>> splitOversizedChains(List<List<Message>> chains) {
        List<List<Message>> out = new ArrayList<List<Message>>();
        for (List<Message> chain : chains) {
            splitChainByMessages(chain, out);
        }
        return out;
    }

    /** 单链按消息数均分递归二分，直至子链 ≤ SEGMENT_MIN 条（拷贝为独立列表，不持有原链视图）。
     *  切分点避开 tool_result：子链首条不得为 TOOL，否则切断 tool_call/tool_result 配对，
     *  保留区首条可能成为孤立 TOOL 消息 → 下轮发送 DeepSeek 400。 */
    private static void splitChainByMessages(List<Message> chain, List<List<Message>> out) {
        if (chain.size() <= SEGMENT_MIN && estimateCompressionChain(chain) <= COMPRESS_BATCH_SAFE_TOKENS) {
            out.add(new ArrayList<Message>(chain));
            return;
        }
        // mid 落在 TOOL 上时前移（链首为 user/assistant，前移必可避开；极端畸形链兜底切 1 条，
        // 后段严格变小保证递归收敛）
        int mid = chain.size() / 2;
        while (mid > 0 && chain.get(mid).role == Message.Role.TOOL) mid--;
        if (mid == 0) {
            out.add(new ArrayList<Message>(chain)); // No safe tool-pair boundary.
            return;
        }
        splitChainByMessages(chain.subList(0, mid), out);
        splitChainByMessages(chain.subList(mid, chain.size()), out);
    }

    private static int estimateCompressionChain(List<Message> chain) {
        int tokens=0;
        for(Message m:chain) {
            tokens+=TokenCounter.estimate(compactField(m.content));
            if(m.toolCalls!=null)for(com.minion.core.llm.ToolCall call:m.toolCalls)
                tokens+=TokenCounter.estimate(compactField(call.arguments));
        }
        return tokens;
    }

    private static Message summaryMsg(String text) {
        Message m = Message.user("【历史对话摘要】\n" + text);
        m.summary = true;
        m.origin = Message.Origin.COMPACT_SUMMARY;
        return m;
    }
}
