package com.minion.core.agent;

import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.RoleRoutedLlmClient;
import com.minion.core.llm.Usage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * P0-A4 StopGate 按 provider capability 三路由：本地事实核验（LOCAL_FACT）/ 隔离 reviewer（ISOLATED_REVIEW）/
 * 人工核对（MANUAL_CHECK，细分码 manual_capability_unsupported）。
 * <p>挂载在 {@link TurnDriver#evaluateStop(StopGate.Snapshot)}：返回 null（LEGACY）时原样执行 2.4.32 的
 * {@link StopGate#evaluate}，因此非 SFM 的 {@code auto} 与 {@code routing.enabled=false} 完全走旧路径。</p>
 */
public final class StopGateCapabilitySupport {
    public static final String LOCAL_FACT = "LOCAL_FACT";
    public static final String ISOLATED_REVIEW = "ISOLATED_REVIEW";
    public static final String MANUAL_CHECK = "MANUAL_CHECK";
    public static final String LEGACY = "LEGACY";
    public static final String MANUAL_REASON_CODE = "manual_capability_unsupported";

    private StopGateCapabilitySupport() { }

    public static final class RoutingInput {
        public String provider = "";
        public boolean routingEnabled = true;
        public String isolatedReviewMode = "auto";
        public String sfmIsolatedUrl = "";
        public long sfmReviewTimeoutMs = 30000L;
        public String sfmIsolatedModel = "sfm-isolated-review";
        public String sfmIsolatedApiKey = "";
        public LlmClient isolatedReviewer;
        public LlmClient defaultReviewClient;
        public StopGate.Snapshot snapshot;
        public String candidate = "";
        public List<StopGate.Receipt> turnReceipts = Collections.emptyList();
        public boolean prematureMidRunNarration;
        /** 子 Agent 交付是否已确认：纯回答本地兜底必需，默认 false（参数不全宁可人工核对也不误报 completed）。 */
        public boolean childDeliveryConfirmed;
        /** 模型是否以正常 stop 结束本轮：locallyCompleted 与纯回答本地兜底均需满足。 */
        public boolean isStopFinish = true;
        public ActionLedger ledger;
        public String sessionId;
        public java.util.function.Consumer<Usage> usageConsumer;
        public java.util.function.BooleanSupplier cancelled;

        public RoutingInput snapshot(StopGate.Snapshot s, String visibleCandidate) {
            this.snapshot = s;
            this.candidate = visibleCandidate == null ? "" : visibleCandidate;
            return this;
        }
    }

    public static final class RouteResult {
        public final String route;
        public final StopGate.Decision decision;
        public final String reasonCode;
        public final String routeReason;
        public final List<String> gaps;

        RouteResult(String route, StopGate.Decision decision, String reasonCode, String routeReason, List<String> gaps) {
            this.route = route;
            this.decision = decision;
            this.reasonCode = reasonCode == null ? "" : reasonCode;
            this.routeReason = routeReason == null ? "" : routeReason;
            this.gaps = gaps == null ? Collections.<String>emptyList() : Collections.unmodifiableList(new ArrayList<String>(gaps));
        }
    }

    public static boolean supportsIsolatedReview(String provider, String mode) {
        String m = mode == null ? "auto" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        if ("true".equals(m)) return true;
        if ("false".equals(m)) return false;
        return !"sfm-agent".equalsIgnoreCase(provider == null ? "" : provider);
    }

    public static RouteResult route(RoutingInput in) {
        if (in == null || in.snapshot == null || !in.routingEnabled)
            return new RouteResult(LEGACY, null, "", "routing disabled", null);
        StopGate.Snapshot s = in.snapshot;
        String provider = in.provider == null ? "" : in.provider;
        boolean isSfm = "sfm-agent".equalsIgnoreCase(provider);
        String mode = in.isolatedReviewMode == null ? "auto" : in.isolatedReviewMode.trim();
        boolean isolatedSupported = supportsIsolatedReview(provider, mode);

        // 非 SFM + auto 完全保留 2.4.32 旧路径（不额外改 source / reason，保证既有测试零漂移）。
        if (isolatedSupported && !isSfm && "auto".equalsIgnoreCase(mode))
            return new RouteResult(LEGACY, null, "", "non-sfm auto keeps legacy StopGate path", null);

        // 1) 本地确定性事实：localBlock（控制面欠账 / 产物哈希不符）与本地强证据完成。
        StopGate.Decision block = StopGate.localBlock(s);
        if (block != null) {
            block.reason = "[" + LOCAL_FACT + "] " + block.reason;
            return new RouteResult(LOCAL_FACT, block, "LOCAL_FACT",
                    LOCAL_FACT + ": 本地控制面事实需先补齐（不送隔离 reviewer）", null);
        }
        boolean noUncertain = s.uncertainSteps == null || s.uncertainSteps.size() == 0;
        // P2-4：所有本地判 completed 的出口统一前置「无结果未知步骤 + 正常 stop 收尾」，与 AgentLoop 完成门禁口径对齐。
        StopGate.Decision localDone = noUncertain && in.isStopFinish
                ? StopGate.locallyCompleted(s, s.localProof) : null;
        if (localDone != null) {
            localDone.reason = "[" + LOCAL_FACT + "] " + localDone.reason;
            return new RouteResult(LOCAL_FACT, localDone, "LOCAL_FACT",
                    LOCAL_FACT + ": 本地强证据（localProof）满足当前修订交付", null);
        }
        // 账本 VERIFIED 回执也受 provesCurrentRevision 修订 fence 约束（规约 16，不另造口径）。
        if (noUncertain && in.isStopFinish && ledgerStrongLocalProof(in, s, visible(in))) {
            StopGate.Decision d = DecisionFactory.completedLocal(s);
            d.reason = "[" + LOCAL_FACT + "] 当前修订下账本已核验回执与本地交付物事实满足完成条件，未送远端 reviewer";
            return new RouteResult(LOCAL_FACT, d, "LOCAL_FACT",
                    LOCAL_FACT + ": 动作账本 VERIFIED 回执通过 provesCurrentRevision + deliverablesSatisfied", null);
        }

        // 2) 隔离 reviewer：capability 支持且本地强证据不足 -> 走原 StopGate.evaluate（保留超时与 review_unknown 语义）。
        if (isolatedSupported) {
            StopGate.Decision reviewed = runIsolatedReview(in, s);
            if (reviewed != null) {
                if (reviewed.reason == null || !reviewed.reason.startsWith("[" + ISOLATED_REVIEW + "]"))
                    reviewed.reason = "[" + ISOLATED_REVIEW + "] " + reviewed.reason;
                return new RouteResult(ISOLATED_REVIEW, reviewed, ISOLATED_REVIEW,
                        ISOLATED_REVIEW + ": provider capability 支持隔离复核，走 reviewStop 隔离核验", null);
            }
            // reviewLlm 为 null 时落入下方人工核对并写明缺隔离端点。
        }

        // 3) 纯回答合理本地出口（对齐 pureAnswerMayCompleteLocally 语义，真实传本轮守卫值，不给动过副作用的任务放行）。
        String visible = visible(in);
        if (noUncertain && in.isStopFinish && StopGate.pureAnswerMayCompleteLocally(s, visible, in.turnReceipts == null
                ? Collections.<StopGate.Receipt>emptyList() : in.turnReceipts, in.prematureMidRunNarration,
                in.childDeliveryConfirmed)) {
            StopGate.Decision d = DecisionFactory.completedLocal(s);
            d.kind = "answer";
            d.source = "local_answer_fallback";
            d.reason = "[" + LOCAL_FACT + "] 当前 provider 不支持隔离复核，但本轮是纯回答且 deliverablesSatisfied 通过，按本地回答完成";
            return new RouteResult(LOCAL_FACT, d, "LOCAL_FACT",
                    LOCAL_FACT + ": 纯回答本地兜底（pureAnswerMayCompleteLocally）", null);
        }

        // 4) 人工核对：不重试注定失败的 reviewStop，不误报 completed，列清具体缺项与人工步骤。
        List<String> gaps = collectGaps(in, s, isolatedSupported, visible);
        StringBuilder reason = new StringBuilder("[").append(MANUAL_CHECK).append("] ")
                .append(MANUAL_REASON_CODE).append("（manual_review）：本地强证据不足且隔离 reviewer 不可用。")
                .append("具体缺项：").append(String.join("；", gaps)).append("。")
                .append("建议人工核对步骤：1) 对照缺项只读检查目标文件、业务票据与实际副作用；")
                .append("2) 人工确认后用只读工具在当前修订下复核补证，或通过人工核对入口登记结论；确认前不标记 completed。");
        StopGate.Decision d = StopGate.Decision.unknown(s, reason.toString());
        d.kind = s.contract.action ? "task" : "answer";
        d.source = MANUAL_REASON_CODE;
        d.nextStep = "按上述缺项清单人工核对并补齐当前修订证据后再核验（不会自动调用本 provider 不支持的 reviewStop）";
        d.recoverableReviewFailure = false;
        d.reviewUnavailable = false;
        d.valid = true;
        return new RouteResult(MANUAL_CHECK, d, MANUAL_REASON_CODE,
                MANUAL_CHECK + ": " + MANUAL_REASON_CODE + "（缺 " + gaps.size() + " 项）", gaps);
    }

    private static String visible(RoutingInput in) {
        String c = in.candidate;
        if ((c == null || c.isEmpty()) && in.snapshot != null) c = candidateFromInput(in.snapshot.input);
        return StopGate.visibleCandidate(c);
    }

    static String candidateFromInput(String input) {
        try {
            String c = JsonParser.parseString(input).getAsJsonObject().get("candidate").getAsString();
            return c == null ? "" : c;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static boolean ledgerStrongLocalProof(RoutingInput in, StopGate.Snapshot s, String visible) {
        if (in.ledger == null || in.sessionId == null || !in.ledger.isEnabled()) return false;
        if (s.contract.mutation == false && s.contract.action == false) return false;
        if (!s.deliverablesSatisfied(visible) || !s.missingDeliverables().isEmpty()) return false;
        if (!s.blocking.isEmpty() || !s.outputArtifactProblem.isEmpty() || s.explicitNextAction
                || (s.uncertainSteps != null && s.uncertainSteps.size() > 0)) return false;
        if (ReplyHeuristics.looksLikeInterimAnswer(visible) || TurnRecoveryHandler.looksLikeInterruptedReply(visible)) return false;
        boolean hasStrong = false;
        try {
            Map<String, ActionEvent> latest = in.ledger.latestByActionId(in.sessionId);
            for (ActionEvent e : latest.values()) {
                if (e.getStatus() != ActionStatus.VERIFIED) continue;
                boolean mutation = Boolean.parseBoolean(e.getAttributes().get("mutation"));
                StopGate.Receipt r = new StopGate.Receipt("ledger:" + e.getActionId(), e.getToolName(),
                        e.getTarget(), com.minion.core.tools.ToolResult.success(e.getSummary()), mutation);
                r.revision = e.getTaskRevision();
                // 规约 16：统一经 Snapshot#provesCurrentRevision 判定修订口径
                if (!s.provesCurrentRevision(r)) continue;
                if (!mutation && s.contract.mutation) continue;
                hasStrong = true;
                break;
            }
        } catch (Exception e) {
            return false;
        }
        return hasStrong;
    }

    private static StopGate.Decision runIsolatedReview(RoutingInput in, StopGate.Snapshot s) {
        LlmClient client = in.isolatedReviewer;
        boolean closeAfter = false;
        if (client == null && in.sfmIsolatedUrl != null && !in.sfmIsolatedUrl.trim().isEmpty()) {
            // DeepSeekClient:831 对 provider=sfm-agent 硬抛不支持；对配置了隔离能力的 SFM 适配网关，
            // 用非 SFM 的 OpenAI 非流式 reviewStop 协议（stream=false）向其隔离端点发请求。
            DeepSeekClient c = new DeepSeekClient(in.sfmIsolatedUrl.trim(), in.sfmIsolatedApiKey == null ? "" : in.sfmIsolatedApiKey,
                    in.sfmIsolatedModel == null || in.sfmIsolatedModel.isEmpty() ? "sfm-isolated-review" : in.sfmIsolatedModel,
                    false, null, "openai");
            c.setStopReviewTimeoutMs(in.sfmReviewTimeoutMs);
            client = c;
            closeAfter = true;
        }
        if (client == null && in.defaultReviewClient != null) {
            String rp = in.defaultReviewClient.providerName();
            if (rp == null || !"sfm-agent".equalsIgnoreCase(rp)) client = in.defaultReviewClient;
        }
        if (client == null) return null;
        try {
            return StopGate.evaluate(client, s, in.usageConsumer,
                    in.cancelled != null ? in.cancelled : new java.util.function.BooleanSupplier() {
                        @Override public boolean getAsBoolean() { return Thread.currentThread().isInterrupted(); }
                    });
        } finally {
            if (closeAfter) try { client.close(); } catch (RuntimeException ignored) { }
        }
    }

    private static List<String> collectGaps(RoutingInput in, StopGate.Snapshot s, boolean isolatedSupported, String visible) {
        List<String> gaps = new ArrayList<String>();
        String p = in.provider == null || in.provider.isEmpty() ? "未知" : in.provider;
        if (!isolatedSupported)
            gaps.add("当前 provider " + p + " 不支持隔离复核（reviewStop 被拒），已停止远端复核重试");
        else
            gaps.add("未提供可用的隔离 reviewer 端点或 model.role.review 非 SFM 复核模型");
        if (s.contract.mutation) {
            boolean hasReceipt = s.hasSuccessfulMutation() || ledgerMutationProved(in, s);
            if (!hasReceipt) gaps.add("缺少当前修订（instructionRevision=" + s.instructionRevision
                    + "）下能经 provesCurrentRevision 核验的文件写入回执");
        }
        for (String md : s.missingDeliverables()) {
            if (md.startsWith("文件 ")) gaps.add("缺少对文件 " + md.substring(3) + " 的写入回执");
            else if (md.startsWith("测试")) gaps.add("缺少测试通过证据：" + md);
            else gaps.add(md);
        }
        if (s.contract.action && !s.contract.mutation && !s.hasApplicableSuccessfulWork(in.turnReceipts)) {
            gaps.add("缺少当前修订下的成功操作工具回执");
        }
        if (s.uncertainSteps != null && s.uncertainSteps.size() > 0)
            gaps.add("存在 " + s.uncertainSteps.size() + " 项结果未知的步骤，需人工核对副作用");
        if (s.explicitNextAction)
            gaps.add("回复仍声明后续执行步骤，不能当作最终交付");
        if (gaps.isEmpty()) gaps.add("本地证据链不完整（缺少可独立核验的完成回执）");
        return gaps;
    }

    private static boolean ledgerMutationProved(RoutingInput in, StopGate.Snapshot s) {
        if (in.ledger == null || in.sessionId == null || !in.ledger.isEnabled()) return false;
        try {
            for (ActionEvent e : in.ledger.latestByActionId(in.sessionId).values()) {
                if (e.getStatus() != ActionStatus.VERIFIED) continue;
                StopGate.Receipt r = new StopGate.Receipt("ledger:" + e.getActionId(), e.getToolName(),
                        e.getTarget(), com.minion.core.tools.ToolResult.success(e.getSummary()), true);
                r.revision = e.getTaskRevision();
                if (s.provesCurrentRevision(r)) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private static final class DecisionFactory {
        static StopGate.Decision completedLocal(StopGate.Snapshot s) {
            StopGate.Decision d = StopGate.Decision.unknown(s, "");
            d.status = "completed";
            d.kind = s.contract.action ? "task" : "answer";
            d.source = "local_evidence";
            d.valid = true;
            d.evidence.add("reply");
            return d;
        }
    }

    // ==================== TurnDriver 挂载适配 ====================

    /** 在 {@code TurnDriver.evaluateStop} 调用：返回 null 表示回退原 2.4.32 路径；非 null 直接返回路由判定。 */
    public static StopGate.Decision routeRootReview(AgentLoop loop, StopGate.Snapshot snapshot) {
        if (loop == null || snapshot == null) return null;
        Config cfg = loop.confirmGate != null ? loop.confirmGate.config() : null;
        if (cfg == null || !cfg.stopgateCapabilityRoutingEnabled()) return null;
        RoutingInput in = new RoutingInput();
        in.provider = providerOf(loop.llm, loop.session);
        in.routingEnabled = true;
        in.isolatedReviewMode = cfg.stopgateCapabilityIsolatedReview();
        in.sfmIsolatedUrl = cfg.stopgateCapabilitySfmIsolatedUrl();
        in.snapshot = snapshot;
        in.candidate = candidateFromInput(snapshot.input);
        // P2-4：读取完成门禁写入 loop 的本轮真实守卫值；字段未写入（直接 evaluateStop）时按快照与保守口径兜底，绝不硬编码 true。
        in.turnReceipts = loop.p0TurnReceipts != null ? loop.p0TurnReceipts : snapshot.receiptsAll;
        in.isStopFinish = loop.p0IsStopFinish == null || loop.p0IsStopFinish.booleanValue();
        in.prematureMidRunNarration = loop.p0PrematureMidRunNarration != null
                ? loop.p0PrematureMidRunNarration.booleanValue() : true;
        in.childDeliveryConfirmed = loop.p0ChildDeliveryConfirmed != null
                ? loop.p0ChildDeliveryConfirmed.booleanValue() : snapshot.reviewedChildren == 0;
        if ("true".equalsIgnoreCase(in.isolatedReviewMode) || "auto".equalsIgnoreCase(in.isolatedReviewMode)) {
            try { in.defaultReviewClient = loop.llm.forRole(RoleRoutedLlmClient.REVIEW); }
            catch (RuntimeException ignored) { }
        }
        if (cfg.recoveryLedgerEnabled()) {
            try {
                in.ledger = loop.actionLedger();
                in.sessionId = loop.session.id;
            } catch (RuntimeException ignored) { }
        }
        in.usageConsumer = loop.session.usage::record;
        in.cancelled = () -> loop.interrupted || Thread.currentThread().isInterrupted();
        RouteResult r = route(in);
        DiagnosticLog.info("stop-gate-capability", "route=" + r.route + " provider=" + in.provider
                + " detail=" + r.routeReason);
        return r.decision;
    }

    static String providerOf(LlmClient llm, Session session) {
        String p = llm != null ? llm.providerName() : null;
        if (p != null && !p.isEmpty()) return p;
        if (session != null && session.runtimeModelConfig != null && session.runtimeModelConfig.provider != null)
            return session.runtimeModelConfig.provider;
        return "";
    }
}
