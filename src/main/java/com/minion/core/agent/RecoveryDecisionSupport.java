package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.security.permission.PermissionContext;
import com.minion.core.tools.confirm.ConfirmGate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * P0-A3 非幂等重试与恢复决策引擎。
 * <p>硬原则：超时/断连/进程退出绝不推断为未发送；恢复先核对当前授权与 taskRevision，
 * 再查业务只读票据；查到票据转 VERIFIED 且 0 自动 POST；查询不可用或已发出但查不到票据均转人工核对；
 * 只有双路证据确认 NOT_SENT 且合同允许时才做有界（默认 1 次）自动重试并立即回票核验。</p>
 */
public class RecoveryDecisionSupport {

    // ==================== 可插拔接口与值对象 ====================

    public interface TicketQuerier {
        /** 只读票据查询；任何异常都应收敛为 UNAVAILABLE，绝不抛异常或把故障当 NOT_FOUND。 */
        TicketQuery query(String actionId, long taskRevision);
    }

    public static final class TicketQuery {
        public enum Kind { FOUND, NOT_FOUND, UNAVAILABLE }
        public final Kind kind;
        public final String ticketId;
        public final long ticketTaskRevision;
        public final String receiptDigest;
        public final String detail;
        public final int httpStatus;

        private TicketQuery(Kind kind, String ticketId, long ticketTaskRevision, String receiptDigest,
                            String detail, int httpStatus) {
            this.kind = kind;
            this.ticketId = ticketId == null ? "" : ticketId;
            this.ticketTaskRevision = ticketTaskRevision;
            this.receiptDigest = receiptDigest == null ? "" : receiptDigest;
            this.detail = detail == null ? "" : detail;
            this.httpStatus = httpStatus;
        }
        public static TicketQuery found(String ticketId, long rev, String raw, int status) {
            return new TicketQuery(Kind.FOUND, ticketId, rev, StopGate.digest(raw), "查到票据 " + ticketId, status);
        }
        public static TicketQuery notFound(String actionId, String raw, int status) {
            return new TicketQuery(Kind.NOT_FOUND, "", -1L, StopGate.digest(raw), "未查到票据 found:false", status);
        }
        public static TicketQuery unavailable(String detail) {
            return new TicketQuery(Kind.UNAVAILABLE, "", -1L, "", detail, -1);
        }
    }

    /** 基于 JDK HttpURLConnection 的通用 HTTP 只读票据查询（强制 Proxy.NO_PROXY，不跟随重定向）。 */
    public static class HttpTicketQuerier implements TicketQuerier {
        private final String endpointBase;
        private final int timeoutMs;

        public HttpTicketQuerier(String endpointBase, int timeoutMs) {
            if (endpointBase == null || endpointBase.trim().isEmpty())
                throw new IllegalArgumentException("票据查询地址不能为空");
            this.endpointBase = endpointBase.trim();
            this.timeoutMs = Math.max(50, timeoutMs);
        }

        public HttpTicketQuerier(String endpointBase, Config cfg) {
            this(endpointBase, cfg != null ? cfg.recoveryTicketQueryTimeoutMs() : 800);
        }

        @Override public TicketQuery query(String actionId, long taskRevision) {
            HttpURLConnection conn = null;
            try {
                String url;
                if (endpointBase.contains("{actionId}"))
                    url = endpointBase.replace("{actionId}", URLEncoder.encode(actionId, "UTF-8"));
                else
                    url = endpointBase + (endpointBase.contains("?") ? "&" : "?")
                            + "actionId=" + URLEncoder.encode(actionId, "UTF-8");
                url += (url.contains("?") ? "&" : "?") + "taskRevision=" + taskRevision;
                conn = (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setUseCaches(false);
                conn.setRequestProperty("Connection", "close");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    if (code != 404) {
                        readQuietly(conn, code);
                        return TicketQuery.unavailable("查询端点 HTTP " + code + "（不可用）");
                    }
                }
                String body = readBody(conn, code);
                JsonObject o;
                try {
                    o = JsonParser.parseString(body).getAsJsonObject();
                } catch (RuntimeException badJson) {
                    return TicketQuery.unavailable("票据查询响应非合法 JSON（HTTP " + code + "）");
                }
                if (!o.has("found") || !o.get("found").isJsonPrimitive()) {
                    return TicketQuery.unavailable("票据查询响应缺少 found 字段");
                }
                if (o.get("found").getAsBoolean()) {
                    String ticketId = o.has("ticketId") && o.get("ticketId").isJsonPrimitive()
                            ? o.get("ticketId").getAsString() : "";
                    if (ticketId.isEmpty()) return TicketQuery.unavailable("票据响应 found=true 但 ticketId 为空");
                    long rev = o.has("taskRevision") && o.get("taskRevision").isJsonPrimitive()
                            ? o.get("taskRevision").getAsLong() : -1L;
                    return TicketQuery.found(ticketId, rev, body, code);
                }
                return TicketQuery.notFound(actionId, body, code);
            } catch (Exception e) {
                return TicketQuery.unavailable("查询异常（按不可用处理）: " + e.getClass().getSimpleName()
                        + ": " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private static void readQuietly(HttpURLConnection conn, int code) {
            try { readBody(conn, code); } catch (Exception ignored) { }
        }

        private static String readBody(HttpURLConnection conn, int code) throws IOException {
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) return "";
            try {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] tmp = new byte[2048];
                int n;
                while ((n = in.read(tmp)) >= 0) {
                    buf.write(tmp, 0, n);
                    if (buf.size() > 65536) break;
                }
                return new String(buf.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                in.close();
            }
        }
    }

    public interface AuthorizationChecker {
        AuthDecision check(ActionEvent action);
    }

    public static final class AuthDecision {
        public final boolean allowed;
        public final String reasonCode;
        public final String detail;
        private AuthDecision(boolean allowed, String reasonCode, String detail) {
            this.allowed = allowed;
            this.reasonCode = reasonCode == null ? "" : reasonCode;
            this.detail = detail == null ? "" : detail;
        }
        public static AuthDecision allow() { return new AuthDecision(true, "", ""); }
        public static AuthDecision deny(String reasonCode, String detail) {
            String code = "TASK_REVISION_CHANGED".equals(reasonCode) ? "TASK_REVISION_CHANGED" : "AUTH_REVOKED";
            return new AuthDecision(false, code, detail);
        }
    }

    /** 生产会话授权核对：核对会话权限模式（PLAN 只读撤回即拒）、grantRef 指纹、业务授权开关与当前 taskRevision。 */
    public static class SessionAuthorizationChecker implements AuthorizationChecker {
        private final ConfirmGate confirmGate;
        private final Supplier<Long> currentTaskRevision;
        private final Supplier<String> currentGrantRef;
        private final Supplier<Boolean> businessGrantValid;

        public SessionAuthorizationChecker(ConfirmGate confirmGate, Supplier<Long> currentTaskRevision,
                                           Supplier<String> currentGrantRef, Supplier<Boolean> businessGrantValid) {
            this.confirmGate = confirmGate;
            this.currentTaskRevision = currentTaskRevision;
            this.currentGrantRef = currentGrantRef;
            this.businessGrantValid = businessGrantValid;
        }

        @Override public AuthDecision check(ActionEvent action) {
            if (action == null) return AuthDecision.deny("AUTH_REVOKED", "动作记录为空");
            if (confirmGate != null && confirmGate.effectiveMode() == PermissionContext.Mode.PLAN)
                return AuthDecision.deny("AUTH_REVOKED", "会话已切换为 PLAN 只读权限模式，写授权已撤回");
            if (businessGrantValid != null && Boolean.FALSE.equals(businessGrantValid.get()))
                return AuthDecision.deny("AUTH_REVOKED", "业务授权已被撤销");
            if (currentGrantRef != null) {
                String cur = currentGrantRef.get();
                if (cur != null && !cur.isEmpty() && !action.getGrantRef().isEmpty() && !cur.equals(action.getGrantRef()))
                    return AuthDecision.deny("AUTH_REVOKED", "授权指纹已变化（grantRef 不匹配），原授权不再有效");
            }
            if (currentTaskRevision != null) {
                Long cur = currentTaskRevision.get();
                if (cur != null && cur.longValue() != action.getTaskRevision())
                    return AuthDecision.deny("TASK_REVISION_CHANGED",
                            "任务修订号已不一致（记录 " + action.getTaskRevision() + "，当前 " + cur + "）");
            }
            return AuthDecision.allow();
        }
    }

    public interface DeliveryEvidence {
        DeliverySnapshot inspect(String actionId);
    }

    public static final class DeliverySnapshot {
        public final int clientDispatchedCount;
        public final boolean clientCancelledBeforeSend;
        public final int serverArrivalCount;      // -1 = 服务端入口证据不可得
        public final boolean serverEvidenceAvailable;

        public DeliverySnapshot(int clientDispatchedCount, boolean clientCancelledBeforeSend,
                                int serverArrivalCount, boolean serverEvidenceAvailable) {
            this.clientDispatchedCount = clientDispatchedCount;
            this.clientCancelledBeforeSend = clientCancelledBeforeSend;
            this.serverArrivalCount = serverArrivalCount;
            this.serverEvidenceAvailable = serverEvidenceAvailable;
        }

        public static DeliverySnapshot unknown() { return new DeliverySnapshot(0, false, -1, false); }

        /** 双路证据共同确认未投递：客户端投递 0 次且有投递前取消或服务端入口 0 到达佐证，且服务端到达数为 0/未知时不能冲突。 */
        public boolean provesNotDispatched() {
            if (clientDispatchedCount != 0) return false;
            if (serverEvidenceAvailable && serverArrivalCount != 0) return false;
            return clientCancelledBeforeSend || (serverEvidenceAvailable && serverArrivalCount == 0);
        }
    }

    /** 有界自动重试的执行体（宿主工具真实 POST 调用）；抛异常视为回执未确认，紧接着仍走只读票据闭环。 */
    public interface RetryExecutor {
        void execute(ActionEvent intent) throws Exception;
    }

    public static final class RecoveryOutcome {
        public final String actionId;
        public final ActionStatus status;
        public final long taskRevision;
        public final String ticketId;
        public final String reasonCode;
        public final String reason;
        public final boolean manualCheck;
        public final String manualCheckEntry;
        public final int autoPostCount;

        RecoveryOutcome(String actionId, ActionStatus status, long taskRevision, String ticketId,
                        String reasonCode, String reason, boolean manualCheck, String manualCheckEntry,
                        int autoPostCount) {
            this.actionId = actionId;
            this.status = status == null ? ActionStatus.UNKNOWN : status;
            this.taskRevision = taskRevision;
            this.ticketId = ticketId == null ? "" : ticketId;
            this.reasonCode = reasonCode == null ? "" : reasonCode;
            this.reason = reason == null ? "" : reason;
            this.manualCheck = manualCheck;
            this.manualCheckEntry = manualCheckEntry == null ? "" : manualCheckEntry;
            this.autoPostCount = autoPostCount;
        }

        public boolean isVerified() { return status == ActionStatus.VERIFIED; }
    }

    public static String manualCheckEntry(String sessionId, String actionId) {
        return "manualCheck://session/" + (sessionId == null ? "" : sessionId) + "/action/" + actionId
                + "（会话内恢复面板人工核对入口，或核对业务流水后用 verify_step 登记结论）";
    }

    // ==================== 决策引擎 ====================

    private final ActionLedger ledger;
    private final TicketQuerier ticketQuerier;
    private final AuthorizationChecker authorizationChecker;
    private final DeliveryEvidence deliveryEvidence;
    private final RetryExecutor retryExecutor;
    private final int maxAutoRetryAttempts;

    public RecoveryDecisionSupport(ActionLedger ledger, TicketQuerier ticketQuerier,
                                   AuthorizationChecker authorizationChecker,
                                   DeliveryEvidence deliveryEvidence,
                                   RetryExecutor retryExecutor,
                                   int maxAutoRetryAttempts) {
        this.ledger = ledger;
        this.ticketQuerier = ticketQuerier;
        this.authorizationChecker = authorizationChecker;
        this.deliveryEvidence = deliveryEvidence;
        this.retryExecutor = retryExecutor;
        this.maxAutoRetryAttempts = Math.max(0, maxAutoRetryAttempts);
    }

    /** 按 Config 读取 recovery.autoRetry.maxAttempts 上限构造恢复引擎。 */
    public RecoveryDecisionSupport(ActionLedger ledger, Config cfg, TicketQuerier ticketQuerier,
                                   AuthorizationChecker authorizationChecker,
                                   DeliveryEvidence deliveryEvidence, RetryExecutor retryExecutor) {
        this(ledger, ticketQuerier, authorizationChecker, deliveryEvidence, retryExecutor,
                cfg != null ? cfg.recoveryAutoRetryMaxAttempts() : 1);
    }

    /** 按 actionId 分桶的固定数量可重入锁池（避免 String.intern 永久驻留与锁对象无限增长）。 */
    private static final ReentrantLock[] RECOVER_LOCKS = new ReentrantLock[256];
    static {
        for (int i = 0; i < RECOVER_LOCKS.length; i++) RECOVER_LOCKS[i] = new ReentrantLock();
    }

    private static ReentrantLock recoverLock(String sessionId, String actionId) {
        String key = String.valueOf(sessionId) + '\n' + String.valueOf(actionId);
        int h = key.hashCode();
        return RECOVER_LOCKS[(h ^ (h >>> 16)) & (RECOVER_LOCKS.length - 1)];
    }

    /**
     * 对单个非幂等动作执行恢复判定：同一 actionId 的「读最新态 → 票据/投递核对 → 计数与重试」整段在分桶可重入锁内串行化，
     * 进入锁内再读最新状态，避免两个并发 recover 都按旧的 NOT_SENT 快照重复派发。
     */
    public RecoveryOutcome recover(String sessionId, String actionId) {
        ReentrantLock lock = recoverLock(sessionId, actionId);
        lock.lock();
        try {
            return recoverLocked(sessionId, actionId);
        } finally {
            lock.unlock();
        }
    }

    private RecoveryOutcome recoverLocked(String sessionId, String actionId) {
        try {
            ActionEvent cur = ledger.latest(sessionId, actionId);
            if (cur == null)
                return new RecoveryOutcome(actionId, ActionStatus.UNKNOWN, 0L, "",
                        "ACTION_NOT_IN_LEDGER", "账本中未找到该 actionId", true,
                        manualCheckEntry(sessionId, actionId), 0);

            // 步骤 2（本地已验证记录防重复恢复自身重复）优先短路：直接关联已有结果，0 POST。
            if (cur.getStatus() == ActionStatus.VERIFIED) {
                return new RecoveryOutcome(actionId, ActionStatus.VERIFIED, cur.getTaskRevision(), cur.getTicketId(),
                        "ALREADY_VERIFIED", "本地账本已有已核验记录，直接关联原结果（票据 " + cur.getTicketId() + "），不重复执行",
                        false, "", 0);
            }

            // 步骤 1：授权与 taskRevision 前置核对。
            AuthDecision auth = authorizationChecker != null ? authorizationChecker.check(cur) : AuthDecision.allow();
            if (auth == null || !auth.allowed) {
                String code = auth != null ? auth.reasonCode : "AUTH_REVOKED";
                String detail = auth != null ? auth.detail : "授权核对未通过";
                String entry = manualCheckEntry(sessionId, actionId);
                Map<String, String> attrs = manualAttrs(code, entry);
                ledger.appendTransition(actionId, cur.getStatus(), null, null,
                        cur.getSummary() + "；恢复禁止自动重试/重发：" + detail, attrs, true);
                return new RecoveryOutcome(actionId, cur.getStatus(), cur.getTaskRevision(), "",
                        code, detail + "（保持非完成状态，禁止自动重发）", true, entry, 0);
            }

            // 步骤 3：业务只读票据查询。
            TicketQuery tq = ticketQuerier != null ? ticketQuerier.query(actionId, cur.getTaskRevision())
                    : TicketQuery.unavailable("未配置票据查询端点");
            if (tq == null) tq = TicketQuery.unavailable("票据查询返回空");

            if (tq.kind == TicketQuery.Kind.FOUND) {
                if (!ticketRevisionMatches(tq, cur.getTaskRevision())) {
                    String entry = manualCheckEntry(sessionId, actionId);
                    String msg = "查到票据但票据 taskRevision（" + tq.ticketTaskRevision + "）与当前动作 taskRevision（"
                            + cur.getTaskRevision() + "）不一致或缺失，拒绝误标 VERIFIED，转人工核对";
                    ledger.appendTransition(actionId, ActionStatus.UNKNOWN, null, null, msg,
                            manualAttrs("TICKET_REVISION_MISMATCH", entry), true);
                    return new RecoveryOutcome(actionId, ActionStatus.UNKNOWN, cur.getTaskRevision(), "",
                            "TICKET_REVISION_MISMATCH", msg, true, entry, 0);
                }
                Map<String, String> attrs = new LinkedHashMap<String, String>();
                attrs.put("reasonCode", "TICKET_CONFIRMED");
                attrs.put("manualCheck", "false");
                ledger.recordVerified(actionId, tq.ticketId, tq.receiptDigest,
                        "只读票据核对确认此前已生效（票据 " + tq.ticketId + "），不重复执行", attrs);
                return new RecoveryOutcome(actionId, ActionStatus.VERIFIED, cur.getTaskRevision(), tq.ticketId,
                        "TICKET_CONFIRMED", "此前已生效，票据 " + tq.ticketId + " 已核实，不重复执行", false, "", 0);
            }

            if (tq.kind == TicketQuery.Kind.UNAVAILABLE) {
                String entry = manualCheckEntry(sessionId, actionId);
                Map<String, String> attrs = manualAttrs("QUERY_UNAVAILABLE", entry);
                ledger.appendTransition(actionId, ActionStatus.UNKNOWN, null, null,
                        "票据查询端点不可用（" + tq.detail + "），保持未知并转人工核对，绝不自动重发", attrs, true);
                return new RecoveryOutcome(actionId, ActionStatus.UNKNOWN, cur.getTaskRevision(), "",
                        "QUERY_UNAVAILABLE", "查询端点不可用，保持 UNKNOWN，零自动 POST、零误报完成", true, entry, 0);
            }

            // 查询正常返回 found:false：先看是否满足「双路证据确认未发送」。
            DeliverySnapshot ds = deliveryEvidence != null ? deliveryEvidence.inspect(actionId) : null;
            boolean intentNeverDispatched = cur.getStatus() == ActionStatus.NOT_SENT
                    && !"true".equals(cur.getAttributes().get("dispatched"));
            boolean provenNotSent = intentNeverDispatched && ds != null && ds.provesNotDispatched();

            if (!provenNotSent) {
                String entry = manualCheckEntry(sessionId, actionId);
                boolean dispatchedEvidence = cur.getStatus() != ActionStatus.NOT_SENT
                        || (ds != null && (ds.clientDispatchedCount > 0 || ds.serverArrivalCount > 0));
                String code = dispatchedEvidence ? "DISPATCHED_NOT_FOUND" : "NOT_SENT_EVIDENCE_INCOMPLETE";
                String msg = dispatchedEvidence
                        ? "已发出但未查到票据，需人工核对业务流水（0 自动重发）"
                        : "未查到票据但投递/入口证据不足以证明未发送，转人工核对而非盲目重放";
                ledger.appendTransition(actionId, ActionStatus.UNKNOWN, null, null, msg, manualAttrs(code, entry), true);
                return new RecoveryOutcome(actionId, ActionStatus.UNKNOWN, cur.getTaskRevision(), "",
                        code, msg, true, entry, 0);
            }

            // 确认未发送（NOT_SENT + 双路证据 + 授权有效 + 修订未变）：再看合同与重试上限。
            boolean contractOk = "true".equals(cur.getAttributes().get("contractRetryAllowed"));
            int attemptsDone = intAttr(cur, "autoRetryAttempts");
            if (!contractOk) {
                String entry = manualCheckEntry(sessionId, actionId);
                String msg = "合同不允许自动重试（contractRetryAllowed=false），保持未发出且不自动重发";
                ledger.appendTransition(actionId, ActionStatus.NOT_SENT, null, null, msg,
                        manualAttrs("CONTRACT_RETRY_DENIED", entry), true);
                return new RecoveryOutcome(actionId, ActionStatus.NOT_SENT, cur.getTaskRevision(), "",
                        "CONTRACT_RETRY_DENIED", msg, true, entry, 0);
            }
            if (retryExecutor == null || attemptsDone >= maxAutoRetryAttempts) {
                String entry = manualCheckEntry(sessionId, actionId);
                String code = retryExecutor == null ? "NO_RETRY_EXECUTOR" : "MAX_RETRY_ATTEMPTS_REACHED";
                String msg = retryExecutor == null ? "未配置重试执行器，转人工处理" : "已达自动重试上限（" + maxAutoRetryAttempts + " 次），不再重发";
                ledger.appendTransition(actionId, ActionStatus.NOT_SENT, null, null, msg,
                        manualAttrs(code, entry), true);
                return new RecoveryOutcome(actionId, ActionStatus.NOT_SENT, cur.getTaskRevision(), "",
                        code, msg, true, entry, 0);
            }

            // 有界自动重试：复用原 actionId 与原 taskRevision（markDispatched 从 prev.toBuilder 继承）。
            ledger.markDispatched(actionId, true);
            String retryError = "";
            try {
                retryExecutor.execute(cur);
            } catch (Exception e) {
                retryError = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            TicketQuery after = ticketQuerier.query(actionId, cur.getTaskRevision());
            if (after != null && after.kind == TicketQuery.Kind.FOUND
                    && !ticketRevisionMatches(after, cur.getTaskRevision())) {
                String entry = manualCheckEntry(sessionId, actionId);
                String msg = "自动重试后查到的票据修订不匹配（票据 " + after.ticketTaskRevision + "，动作 "
                        + cur.getTaskRevision() + "），保持未知并转人工核对，不标 VERIFIED";
                ledger.appendTransition(actionId, ActionStatus.UNKNOWN, null, null, msg,
                        manualAttrs("TICKET_REVISION_MISMATCH", entry), true);
                return new RecoveryOutcome(actionId, ActionStatus.UNKNOWN, cur.getTaskRevision(), "",
                        "TICKET_REVISION_MISMATCH", msg, true, entry, 1);
            }
            if (after != null && after.kind == TicketQuery.Kind.FOUND) {
                Map<String, String> attrs = new LinkedHashMap<String, String>();
                attrs.put("reasonCode", "AUTO_RETRY_VERIFIED");
                attrs.put("manualCheck", "false");
                ledger.recordVerified(actionId, after.ticketId, after.receiptDigest,
                        "确认未发出后自动重试并经票据核验生效（票据 " + after.ticketId + "，actionId 与原修订未变）", attrs);
                return new RecoveryOutcome(actionId, ActionStatus.VERIFIED, cur.getTaskRevision(), after.ticketId,
                        "AUTO_RETRY_VERIFIED", "确认未发出后有界重试 1 次成功，票据核验通过", false, "", 1);
            }
            String entry = manualCheckEntry(sessionId, actionId);
            String detail = "自动重试后票据核验仍未通过（" + (after == null ? "空结果" : after.detail)
                    + (retryError.isEmpty() ? "" : "；重试异常 " + retryError) + "），保持未知并转人工核对，不继续重发";
            ledger.appendTransition(actionId, ActionStatus.UNKNOWN, null, null, detail,
                    manualAttrs("RETRY_NOT_VERIFIED", entry), true);
            return new RecoveryOutcome(actionId, ActionStatus.UNKNOWN, cur.getTaskRevision(), "",
                    "RETRY_NOT_VERIFIED", detail, true, entry, 1);
        } catch (Exception ledgerFailure) {
            return new RecoveryOutcome(actionId, ActionStatus.UNKNOWN, 0L, "",
                    "LEDGER_IO_FAILURE", "账本读写异常（按未完成处理）: " + ledgerFailure.getMessage(),
                    true, manualCheckEntry(sessionId, actionId), 0);
        }
    }

    /** 批量恢复某会话所有非 VERIFIED 动作（幂等：已 VERIFIED 的会被跳过或原样关联）。 */
    public List<RecoveryOutcome> recoverAll(String sessionId) {
        List<RecoveryOutcome> out = new java.util.ArrayList<RecoveryOutcome>();
        try {
            for (ActionEvent e : ledger.latestByActionId(sessionId).values()) {
                if (e.getStatus() != ActionStatus.VERIFIED) out.add(recover(sessionId, e.getActionId()));
            }
        } catch (IOException ignored) { }
        return out;
    }

    private static Map<String, String> manualAttrs(String reasonCode, String entry) {
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.put("reasonCode", reasonCode);
        attrs.put("manualCheck", "true");
        attrs.put("manualCheckEntry", entry);
        return attrs;
    }

    /** 票据修订核对：票据带修订号时必须与动作修订相等；票据缺修订号时仅允许本身无正修订号的兼容动作放行。 */
    private static boolean ticketRevisionMatches(TicketQuery tq, long actionTaskRevision) {
        if (tq.ticketTaskRevision < 0L) return actionTaskRevision <= 0L;
        return tq.ticketTaskRevision == actionTaskRevision;
    }

    private static int intAttr(ActionEvent e, String key) {
        try { return Integer.parseInt(e.getAttributes().getOrDefault(key, "0")); }
        catch (RuntimeException nfe) { return 0; }
    }
}
