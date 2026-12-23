package com.minion.core.p2;

import com.google.gson.JsonObject;
import com.minion.core.action.ActionEvent;
import com.minion.core.agent.ActionLedger;
import com.minion.core.tools.ToolResult;

import java.util.Collections;
import java.util.UUID;

/**
 * 声明式批次与 P0 ActionLedger 的桥：只调用 ActionLedger 公开 API（recordIntentWithId / markDispatched /
 * markNotSent / resolvePreflightRefusal / recordReceiptObserved / recordReceiptLost / latest），不改账本键逻辑。
 * 账本写入失败只降级为本地回执字段，绝不打断或重放非幂等动作。
 */
public final class BatchStepLedger {
    private final ActionLedger ledger;
    private final String sessionId, turnId, runId;
    private final long taskRevision;
    private final boolean ledgerOn;

    public BatchStepLedger(ActionLedger ledger, String sessionId, long taskRevision) {
        this.ledger = ledger;
        this.sessionId = sessionId == null || sessionId.trim().isEmpty() ? "p2-batch" : sessionId;
        this.turnId = "p2-batch-turn";
        this.taskRevision = taskRevision;
        this.runId = UUID.randomUUID().toString();
        this.ledgerOn = ledger != null && ledger.isEnabled();
    }

    public ActionLedger ledger() { return ledger; }
    public String sessionId() { return sessionId; }

    public String actionId(int stepIndex, String stepId) {
        String suffix = ":step:" + (stepIndex + 1) + (stepId == null || stepId.isEmpty() ? "" : ":" + stepId);
        return ActionLedger.actionIdFor(sessionId, turnId, runId + suffix);
    }

    /** 写动作派发前记意图并标派发（已发边界）；只读步不记非幂等账本。 */
    public boolean beforeWrite(String actionId, String toolName, JsonObject args) {
        if (!ledgerOn) return false;
        try {
            String raw = args == null ? "" : args.toString();
            String target = raw.length() <= 240 ? raw : raw.substring(0, 240);
            ledger.recordIntentWithId(sessionId, actionId, taskRevision, "p2-batch", toolName, target,
                    false, false, actionId, turnId);
            ledger.markDispatched(actionId, false);
            return true;
        } catch (Exception e) { return false; }
    }

    /** 未发出的写动作（跳过后续写 / 中止后续步）在账本落 NOT_SENT，回执与账本一致可查。 */
    public void markNotSent(String actionId, String toolName, JsonObject args, String reason, boolean writeStep) {
        if (!ledgerOn || !writeStep || actionId == null) return;
        try {
            String raw = args == null ? "" : args.toString();
            String target = raw.length() <= 240 ? raw : raw.substring(0, 240);
            ledger.recordIntentWithId(sessionId, actionId, taskRevision, "p2-batch", toolName, target,
                    false, false, actionId, turnId);
            ledger.markNotSent(actionId, reason == null ? "未发出" : reason, Collections.<String, String>emptyMap());
        } catch (Exception ignored) { }
    }

    /** 工具返回后按 P0 规则落账本：成功回执 OBSERVED（若后续 expect 不满足仍为已发）、noSideEffect NOT_SENT、其余 UNKNOWN；静置未确认改记 UNKNOWN。 */
    public void afterResult(String actionId, ToolResult result, boolean settled) {
        if (!ledgerOn || actionId == null) return;
        try {
            if (result == null) ledger.recordReceiptLost(actionId, "工具执行未返回结果");
            else if (!result.ok && result.noSideEffect) ledger.resolvePreflightRefusal(actionId, result);
            else if (!result.ok) ledger.recordReceiptLost(actionId, "工具返回失败且未证明无副作用");
            else if (!settled) ledger.recordReceiptLost(actionId, "动作后状态/静置未确认，发送后效果未知");
            else ledger.recordReceiptObserved(actionId, brief(result.output), false);
        } catch (Exception ignored) { }
    }

    public String actionStatusWire(String actionId, String fallback) {
        if (ledgerOn && actionId != null) {
            try {
                ActionEvent ev = ledger.latest(sessionId, actionId);
                if (ev != null && ev.getStatus() != null) return ev.getStatus().getWire();
            } catch (Exception ignored) { }
        }
        return fallback == null ? "unknown" : fallback;
    }

    public static String sendStatusFromWire(String actionStatusWire) {
        if ("not_sent".equals(actionStatusWire)) return "not_sent";
        if ("observed".equals(actionStatusWire) || "verified".equals(actionStatusWire)) return "sent";
        return "unknown";
    }

    private static String brief(String s) {
        if (s == null) return "";
        String one = s.replace('\n', ' ').replace('\r', ' ');
        return one.length() <= 300 ? one : one.substring(0, 300) + "…";
    }
}
