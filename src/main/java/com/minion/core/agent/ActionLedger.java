package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.action.ActionEventStore;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 宿主侧动作账本（P0-A1）：包装 E0 {@link ActionEventStore}（append-only JSONL），
 * 记录非幂等/写动作的意图预记、派发、回执观察、回执丢失、只读票据核验与中断批次现场。
 * <p>不改变会话 wire 消息；状态只用 E0 {@link ActionStatus}，人工核对等维度放 {@code attributes}。</p>
 */
public class ActionLedger {
    /** 仍在运行的后台进程句柄来源（生产适配 RuntimeJobRegistry，测试可注入替身）。 */
    public interface RunningProcessProvider {
        List<String> runningProcessHandles();
    }

    /** 账本核验通过后桥接清理已有控制面（如 ReliabilityService）的 pending/uncertain 记录。 */
    public interface PendingBridge {
        void onVerified(ActionEvent verifiedEvent);
    }

    /** 账本文件默认位置：{@code <workspace>/.minion/action-ledger/<sessionId>.jsonl}。 */
    public static Path defaultLedgerFile(Path workspaceDir, String sessionId) {
        String safe = safeName(sessionId);
        return workspaceDir.toAbsolutePath().normalize().resolve(".minion")
                .resolve("action-ledger").resolve(safe + ".jsonl");
    }

    private static String safeName(String s) {
        String v = s == null || s.trim().isEmpty() ? "unknown" : s.trim();
        return v.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private final ActionEventStore store;
    private final String defaultSessionId;
    private final Path watermarkFile;
    private final PendingBridge pendingBridge;
    private volatile boolean enabled;

    public ActionLedger(Path directoryOrFile, String defaultSessionId) {
        this(directoryOrFile, defaultSessionId, true, null);
    }

    public ActionLedger(Path directoryOrFile, String defaultSessionId, boolean enabled, PendingBridge bridge) {
        this.store = new ActionEventStore(directoryOrFile);
        this.defaultSessionId = defaultSessionId;
        this.enabled = enabled;
        this.pendingBridge = bridge;
        Path f = store.filePath();
        this.watermarkFile = f.resolveSibling(f.getFileName() + ".host-facts-watermark");
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public ActionEventStore store() { return store; }
    public Path filePath() { return store.filePath(); }

    /** 稳定 actionId：由 sessionId + turnId + toolCallId 确定性生成（同一次逻辑工具调用永不重生成）。 */
    public static String actionIdFor(String sessionId, String turnId, String toolCallId) {
        String raw = String.valueOf(sessionId) + "\n" + String.valueOf(turnId) + "\n" + String.valueOf(toolCallId);
        return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** 非幂等/写类工具执行前的意图预记（status=NOT_SENT）。同 actionId 且工具/参数/修订一致时返回已有最新态。 */
    public ActionEvent recordIntent(String sessionId, String turnId, String toolCallId, long taskRevision,
                                    String grantRef, String toolName, String target,
                                    boolean idempotent, boolean allowAutoRetry) throws IOException {
        String actionId = actionIdFor(sessionId, turnId, toolCallId);
        return recordIntentWithId(sessionId, actionId, taskRevision, grantRef, toolName, target,
                idempotent, allowAutoRetry, toolCallId, turnId, paramDigestFor(target));
    }

    /** 显式指定 actionId 的意图预记（跨进程恢复同一意图且工具/参数/修订一致时复用该 actionId）。 */
    public ActionEvent recordIntentWithId(String sessionId, String actionId, long taskRevision,
                                          String grantRef, String toolName, String target,
                                          boolean idempotent, boolean allowAutoRetry,
                                          String toolCallId, String turnId) throws IOException {
        return recordIntentWithId(sessionId, actionId, taskRevision, grantRef, toolName, target,
                idempotent, allowAutoRetry, toolCallId, turnId, paramDigestFor(target));
    }

    /**
     * 带完整参数摘要的意图预记（2026-12-22 P2-3）：命中已有 actionId 时核对 toolName、规范化参数摘要与
     * taskRevision；任一不一致视为键碰撞，派生确定性的新 actionId 并记 {@code collisionFrom}，绝不复用旧 VERIFIED 吞掉新写动作。
     * 派生 id 由「原 id + 参数摘要 + 冲突序号」决定，重启后同一动作重试仍会命中同一派生 id。
     */
    public synchronized ActionEvent recordIntentWithId(String sessionId, String actionId, long taskRevision,
                                          String grantRef, String toolName, String target,
                                          boolean idempotent, boolean allowAutoRetry,
                                          String toolCallId, String turnId, String paramDigest) throws IOException {
        Map<String, ActionEvent> latest = store.latestByActionId(sessionId, -1L);
        String digest = paramDigest != null && !paramDigest.isEmpty() ? paramDigest : paramDigestFor(target);
        String candidateId = actionId;
        String collisionFrom = null;
        ActionEvent existing = latest.get(candidateId);
        for (int seq = 1; existing != null && !sameIntent(existing, toolName, taskRevision, digest); seq++) {
            if (collisionFrom == null) collisionFrom = actionId;
            candidateId = UUID.nameUUIDFromBytes((actionId + "|collision|" + digest + "|" + seq)
                    .getBytes(StandardCharsets.UTF_8)).toString();
            existing = latest.get(candidateId);
        }
        if (existing != null) return existing;
        if (!enabled) return null;
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        if (toolCallId != null) attrs.put("toolCallId", toolCallId);
        if (turnId != null) attrs.put("turnId", turnId);
        if (collisionFrom != null) attrs.put("collisionFrom", collisionFrom);
        attrs.put("paramDigest", digest);
        attrs.put("contractRetryAllowed", allowAutoRetry ? "true" : "false");
        attrs.put("deliveryEvidence", "planned_not_dispatched");
        ActionEvent ev = ActionEvent.builder(candidateId)
                .eventId(UUID.randomUUID().toString())
                .taskRevision(taskRevision)
                .sessionId(sessionId)
                .toolName(toolName)
                .target(target)
                .idempotent(idempotent)
                .status(ActionStatus.NOT_SENT)
                .grantRef(grantRef)
                .summary("意图预记：尚未派发（not_sent）")
                .attributes(attrs)
                .build();
        store.append(ev);
        return ev;
    }

    private static boolean sameIntent(ActionEvent existing, String toolName, long taskRevision, String digest) {
        if (!java.util.Objects.equals(existing.getToolName(), toolName) || existing.getTaskRevision() != taskRevision)
            return false;
        String prev = existing.getAttributes().get("paramDigest");
        if (prev == null || prev.isEmpty()) prev = paramDigestFor(existing.getTarget());
        return digest.equals(prev);
    }

    static String paramDigestFor(String target) {
        return StopGate.digest(canonicalArguments(target));
    }

    /** 进入派发（不可证明未发出）状态：写 UNKNOWN + dispatched=true；已 VERIFIED 的不降级。 */
    public ActionEvent markDispatched(String actionId) throws IOException {
        return markDispatched(actionId, false);
    }

    public ActionEvent markDispatched(String actionId, boolean autoRetryAttempt) throws IOException {
        String sessionId = resolveSession(null, actionId);
        ActionEvent prev = store.latestByActionId(sessionId, -1L).get(actionId);
        if (!enabled || prev != null && prev.getStatus() == ActionStatus.VERIFIED) return prev;
        ActionEvent.Builder b = prev != null ? prev.toBuilder() : ActionEvent.builder(actionId).sessionId(sessionId);
        int attempts = 0;
        if (prev != null) {
            try { attempts = Integer.parseInt(prev.getAttributes().getOrDefault("autoRetryAttempts", "0")); }
            catch (RuntimeException ignored) { attempts = 0; }
        }
        if (autoRetryAttempt) attempts++;
        b.eventId(UUID.randomUUID().toString())
                .timestampMillis(System.currentTimeMillis())
                .status(ActionStatus.UNKNOWN)
                .summary(autoRetryAttempt ? "自动重试已派发（第 " + attempts + " 次）" : "已派发：进入不可证明未发出状态")
                .attribute("dispatched", "true")
                .attribute("autoRetryAttempts", String.valueOf(attempts));
        ActionEvent ev = b.build();
        store.append(ev);
        return ev;
    }

    /**
     * 明确证明未执行/未发出时标记 NOT_SENT（仅限有 noSideEffect 或投递前取消证据的调用方）。
     *
     * <p>单调（2026-12-22 审查返工 P1-1）：只还停在意图上（NOT_SENT、没记派发）的记录可以改；已经是 UNKNOWN / OBSERVED / VERIFIED，
     * 或者属性里记了 {@code dispatched=true} 的，原样交回、不追加事件——账本里带着派发 / 回执证据的状态不倒退。</p>
     *
     * <p>执行前 {@link #markDispatched} 写下的那一条在途记录（UNKNOWN + dispatched=true）不在这里改口：工具在写前预检就拒绝的那一次走
     * {@link #resolvePreflightRefusal}，那一条入口自己核对工具结果上的证据。</p>
     */
    public ActionEvent markNotSent(String actionId, String reason, Map<String, String> extraAttrs) throws IOException {
        String sessionId = resolveSession(null, actionId);
        ActionEvent prev = store.latestByActionId(sessionId, -1L).get(actionId);
        if (!enabled || carriesDispatchOrReceiptEvidence(prev)) return prev;
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        if (prev != null) attrs.putAll(prev.getAttributes());
        if (extraAttrs != null) attrs.putAll(extraAttrs);
        attrs.put("deliveryEvidence", attrs.containsKey("deliveryEvidence") ? attrs.get("deliveryEvidence")
                : "client_cancelled_before_socket_open");
        ActionEvent ev = (prev != null ? prev.toBuilder() : ActionEvent.builder(actionId).sessionId(sessionId))
                .eventId(UUID.randomUUID().toString())
                .timestampMillis(System.currentTimeMillis())
                .status(ActionStatus.NOT_SENT)
                .summary(reason == null ? "确认未发出" : reason)
                .attributes(attrs)
                .build();
        store.append(ev);
        return ev;
    }

    /** 已经带着派发 / 回执证据的记录：状态不是 NOT_SENT，或者属性里记了 dispatched=true。没有记录 = 还没有证据 */
    private static boolean carriesDispatchOrReceiptEvidence(ActionEvent prev) {
        if (prev == null) return false;
        return prev.getStatus() != ActionStatus.NOT_SENT || "true".equals(prev.getAttributes().get("dispatched"));
    }

    /** 在途占位：{@link #markDispatched} 在把调用交给执行器之前写下的那一条——UNKNOWN、记了派发，之后没有任何回执 / 丢失证据落上来 */
    private static boolean inFlight(ActionEvent prev) {
        return prev != null && prev.getStatus() == ActionStatus.UNKNOWN
                && "true".equals(prev.getAttributes().get("dispatched"))
                && "planned_not_dispatched".equals(prev.getAttributes().get("deliveryEvidence"));
    }

    /**
     * 工具在写前预检就拒绝了（{@link ToolResult#noSideEffect}）：把在途占位落成 NOT_SENT。
     *
     * <p>证据只有一样——工具结果自带的 {@code noSideEffect}（按约定只有写前预检的代码会置它）；{@code refusal} 为 null 或不带这个标志时什么都不动。
     * 也只认在途占位：上面已经落了回执（OBSERVED / VERIFIED）或回执丢失（UNKNOWN + receipt_lost）的记录一律原样交回，
     * 那些是「可能已发出」的证据，不因为后来一句 noSideEffect 改口。落定后派发标记撤掉（{@code dispatched=false}）：
     * 这一条记录从此说的是「确实没发出去」。还停在意图上的记录（没交给过执行器）照 {@link #markNotSent} 补一句原因。</p>
     */
    public ActionEvent resolvePreflightRefusal(String actionId, ToolResult refusal) throws IOException {
        String sessionId = resolveSession(null, actionId);
        ActionEvent prev = store.latestByActionId(sessionId, -1L).get(actionId);
        if (!enabled || refusal == null || !refusal.noSideEffect) return prev;
        if (!inFlight(prev)) return markNotSent(actionId, "工具在写前预检拒绝，动作没有发出：" + clip(ActionEvent.redactSecrets(refusal.output), 200), null);
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.putAll(prev.getAttributes());
        attrs.put("dispatched", "false");
        attrs.put("deliveryEvidence", "tool_preflight_refused");
        ActionEvent ev = prev.toBuilder()
                .eventId(UUID.randomUUID().toString())
                .timestampMillis(System.currentTimeMillis())
                .status(ActionStatus.NOT_SENT)
                .summary("工具在写前预检拒绝，动作没有发出：" + clip(ActionEvent.redactSecrets(refusal.output), 200))
                .attributes(attrs)
                .build();
        store.append(ev);
        return ev;
    }

    /** 工具拿到回执但未独立业务核对：默认 OBSERVED，已有强本地证据 strongLocalProof=true 时 VERIFIED。 */
    public ActionEvent recordReceiptObserved(String actionId, String summary, boolean strongLocalProof) throws IOException {
        return recordReceiptObserved(actionId, summary, strongLocalProof, null);
    }

    public ActionEvent recordReceiptObserved(String actionId, String summary, boolean strongLocalProof,
                                             String ticketId) throws IOException {
        String sessionId = resolveSession(null, actionId);
        ActionEvent prev = store.latestByActionId(sessionId, -1L).get(actionId);
        if (!enabled || prev != null && prev.getStatus() == ActionStatus.VERIFIED && !strongLocalProof) return prev;
        String text = summary == null ? "" : summary;
        ActionEvent ev = (prev != null ? prev.toBuilder() : ActionEvent.builder(actionId).sessionId(sessionId))
                .eventId(UUID.randomUUID().toString())
                .timestampMillis(System.currentTimeMillis())
                .status(strongLocalProof ? ActionStatus.VERIFIED : ActionStatus.OBSERVED)
                .ticketId(ticketId != null ? ticketId : (prev != null ? prev.getTicketId() : ""))
                .receiptDigest(StopGate.digest(text))
                .summary(text)
                .build();
        store.append(ev);
        if (ev.getStatus() == ActionStatus.VERIFIED) notifyBridge(ev);
        return ev;
    }

    /** 回执丢失（超时/断连/中断）：一律 UNKNOWN，绝不因超时推断未发送。 */
    public ActionEvent recordReceiptLost(String actionId, String reason) throws IOException {
        return appendTransition(actionId, ActionStatus.UNKNOWN, null, null,
                (reason == null ? "回执未确认" : reason) + "（超时/断连/中断不等于未发送）",
                Collections.singletonMap("deliveryEvidence", "receipt_lost"), false);
    }

    /** 只读票据或强证据核验通过：VERIFIED，关联原 actionId 与原 taskRevision（沿用 prev.taskRevision）。 */
    public ActionEvent recordVerified(String actionId, String ticketId, String receiptDigest, String summary) throws IOException {
        return recordVerified(actionId, ticketId, receiptDigest, summary, null);
    }

    public ActionEvent recordVerified(String actionId, String ticketId, String receiptDigest,
                                      String summary, Map<String, String> extraAttrs) throws IOException {
        ActionEvent ev = appendTransition(actionId, ActionStatus.VERIFIED, ticketId, receiptDigest, summary, extraAttrs, true);
        if (ev != null) notifyBridge(ev);
        return ev;
    }

    /** 带扩展属性的状态推进（供恢复决策引擎写 reasonCode / manualCheck / reportGroup 等）。 */
    public synchronized ActionEvent appendTransition(String actionId, ActionStatus status, String ticketId, String receiptDigest,
                                        String summary, Map<String, String> extraAttrs,
                                        boolean reportable) throws IOException {
        String sessionId = resolveSession(null, actionId);
        ActionEvent prev = store.latestByActionId(sessionId, -1L).get(actionId);
        if (!enabled) return prev;
        Map<String, String> merged = new LinkedHashMap<String, String>();
        if (prev != null) merged.putAll(prev.getAttributes());
        if (extraAttrs != null) merged.putAll(extraAttrs);
        if (reportable) {
            String explicitGroup = extraAttrs != null ? extraAttrs.get("reportGroup") : null;
            if (explicitGroup == null || explicitGroup.isEmpty()) {
                // P2-2 幂等：未显式指定组号时，相同 status + reasonCode + ticketId 的结论不重复追加 reportable 事件；
                // 结论变化但上一组尚未汇报过则复用该未汇报组，避免每次 recoverAll 都造一个新 rec-UUID 组重复注入。
                String reasonCode = extraAttrs != null ? extraAttrs.get("reasonCode") : null;
                String prevReason = prev != null ? prev.getAttributes().get("reasonCode") : null;
                String targetTicket = ticketId != null ? ticketId : (prev != null ? prev.getTicketId() : "");
                String prevTicket = prev != null ? prev.getTicketId() : "";
                ActionStatus effectiveStatus = status == null ? ActionStatus.UNKNOWN : status;
                if (prev != null && prev.getStatus() == effectiveStatus
                        && java.util.Objects.equals(reasonCode == null ? "" : reasonCode, prevReason == null ? "" : prevReason)
                        && targetTicket.equals(prevTicket)) {
                    return prev;
                }
                String prevGroup = prev != null ? prev.getAttributes().get("reportGroup") : null;
                boolean prevGroupUnreported = prevGroup != null && !prevGroup.isEmpty()
                        && "true".equals(prev.getAttributes().get("reportable"))
                        && !readReportedGroups().contains(prevGroup);
                merged.put("reportable", "true");
                merged.put("reportGroup", prevGroupUnreported ? prevGroup : "rec-" + UUID.randomUUID());
            } else {
                merged.put("reportable", "true");
                merged.put("reportGroup", explicitGroup);
            }
        }
        ActionEvent.Builder b = (prev != null ? prev.toBuilder() : ActionEvent.builder(actionId).sessionId(sessionId))
                .eventId(UUID.randomUUID().toString())
                .timestampMillis(System.currentTimeMillis())
                .status(status == null ? ActionStatus.UNKNOWN : status)
                .summary(summary)
                .attributes(merged);
        if (ticketId != null) b.ticketId(ticketId);
        if (receiptDigest != null) b.receiptDigest(receiptDigest);
        ActionEvent ev = b.build();
        store.append(ev);
        return ev;
    }

    private void notifyBridge(ActionEvent ev) {
        if (pendingBridge == null) return;
        try { pendingBridge.onVerified(ev); } catch (Exception ignored) { }
    }

    public ActionEvent latest(String sessionId, String actionId) throws IOException {
        String s = sessionId != null ? sessionId : defaultSessionId;
        return store.latestByActionId(s, -1L).get(actionId);
    }

    public Map<String, ActionEvent> latestByActionId(String sessionId) throws IOException {
        String s = sessionId != null ? sessionId : defaultSessionId;
        return store.latestByActionId(s, -1L);
    }

    /** 读取会话全部事件（即使 enabled=false 也可读，账本向后兼容、不删文件）。 */
    public List<ActionEvent> eventsForSession(String sessionId) throws IOException {
        String s = sessionId != null ? sessionId : defaultSessionId;
        return store.forSession(s);
    }

    public List<ActionEvent> readAll() throws IOException {
        return store.readAll();
    }

    /**
     * 批次中断现场快照：从即将被 {@code scrubHalfTurn} 清洗的半轮中提取本批工具调用与已有 TOOL 结果。
     * 与 {@code SessionLifecycle.scrubHalfTurn} 相同口径定位最近一条不完整 toolCalls 的 assistant；
     * 清洗逻辑本身由调用方照旧执行，本方法只读消息并追加账本事件，不改 wire 列表。
     */
    public List<ActionEvent> captureInterruptedBatch(String sessionId, long taskRevision, String taskId,
                                                     String grantRef, List<Message> messages,
                                                     RunningProcessProvider processProvider) throws IOException {
        List<ActionEvent> written = new ArrayList<ActionEvent>();
        if (messages == null || messages.isEmpty()) return written;
        int idx = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m == null || m.role != Message.Role.ASSISTANT) continue;
            int need = m.toolCalls == null ? 0 : m.toolCalls.size();
            int have = 0;
            for (int j = i + 1; j < messages.size(); j++) {
                Message t = messages.get(j);
                if (t != null && t.role == Message.Role.TOOL) have++;
            }
            if (need > 0 && have < need) idx = i;
            break;
        }
        if (idx < 0) return written;
        Message lastAssistant = messages.get(idx);
        List<String> handles = processProvider == null ? null : processProvider.runningProcessHandles();
        String joinedHandles = joinHandles(handles);
        Map<String, Message> toolResults = new LinkedHashMap<String, Message>();
        // 批次指纹 = 会话 + 修订号 + 中断时 assistant 声明的有序工具调用（toolCallId、名字、规范化参数）+ 已经到达的工具结果。
        // 组号由它算出来：同一修订号下用户回「继续」之后再来一次中断，只要工具调用换了一批，组号就不同（2026-12-22 审查返工 P1-3：
        // 以前指纹里没有工具调用，第二批落进已汇报的旧组，宿主事实被水位整批吞掉）；同一批内容原样再扫一遍，指纹相同，才算重复。
        StringBuilder fingerprint = new StringBuilder(String.valueOf(sessionId)).append('|').append(taskRevision);
        for (int j = idx; j < messages.size(); j++) {
            Message am = messages.get(j);
            if (am == null || am.role != Message.Role.ASSISTANT || am.toolCalls == null) continue;
            for (ToolCall tc : am.toolCalls) {
                if (tc == null) continue;
                fingerprint.append("|call\u0001").append(tc.id == null ? "" : tc.id).append('\u0001')
                        .append(tc.name == null ? "" : tc.name).append('\u0001').append(canonicalArguments(tc.arguments));
            }
        }
        for (int j = idx + 1; j < messages.size(); j++) {
            Message m = messages.get(j);
            if (m != null && m.role == Message.Role.TOOL && m.toolCallId != null) {
                toolResults.put(m.toolCallId, m);
                fingerprint.append("|result\u0001").append(m.toolCallId).append('\u0001').append(m.content).append('\u0001').append(m.toolSucceeded);
            }
        }
        Map<String, ActionEvent> existingLatest = store.latestByActionId(sessionId, -1L);
        Map<String, String> actionByCallId = new LinkedHashMap<String, String>();
        for (ActionEvent e : existingLatest.values()) {
            String cid = e.getAttributes().get("toolCallId");
            if (cid != null && !cid.isEmpty()) actionByCallId.put(cid, e.getActionId());
        }
        String batchId = "batch-" + StopGate.digest(fingerprint.toString()).substring(0, 24);
        Set<String> seenCalls = new LinkedHashSet<String>();
        int seq = 0;
        for (int j = idx; j < messages.size(); j++) {
            Message am = messages.get(j);
            if (am == null || am.role != Message.Role.ASSISTANT || am.toolCalls == null) continue;
            for (ToolCall tc : am.toolCalls) {
                if (tc == null) continue;
                seq++;
                String cid = tc.id == null ? "" : tc.id;
                String turnKey = RecoverySupport.assistantTurnKey(am, j);
                String legacyTurnKey = am.taskId != null && !am.taskId.isEmpty() ? am.taskId : taskId;
                String actionId = null;
                if (!cid.isEmpty()) {
                    String exact = ActionLedger.actionIdFor(sessionId, turnKey, cid);
                    ActionEvent exactPrev = existingLatest.get(exact);
                    if (exactPrev != null && (sameToolCall(exactPrev, tc)
                            || (cid.equals(exactPrev.getAttributes().get("toolCallId"))
                                    && turnKey.equals(exactPrev.getAttributes().get("turnId"))
                                    && java.util.Objects.equals(exactPrev.getToolName(), tc.name)))) actionId = exact;
                    if (actionId == null) {
                        String legacyExact = ActionLedger.actionIdFor(sessionId, legacyTurnKey, cid);
                        ActionEvent legacyExactPrev = existingLatest.get(legacyExact);
                        if (legacyExactPrev != null && java.util.Objects.equals(legacyExactPrev.getToolName(), tc.name)
                                && sameTurnAttr(legacyExactPrev, turnKey, legacyTurnKey, taskId))
                            actionId = legacyExact;
                    }
                    if (actionId == null) {
                        String legacy = actionByCallId.get(cid);
                        ActionEvent legacyPrev = legacy != null ? existingLatest.get(legacy) : null;
                        if (legacyPrev != null && sameTurnAttr(legacyPrev, turnKey, legacyTurnKey, taskId)
                                && java.util.Objects.equals(legacyPrev.getToolName(), tc.name))
                            actionId = legacy;
                    }
                }
                if (actionId == null || actionId.isEmpty()) {
                    String legacyCandidate = ActionLedger.actionIdFor(sessionId, legacyTurnKey, cid.isEmpty() ? ("idx-" + seq) : cid);
                    ActionEvent legacyCandidatePrev = existingLatest.get(legacyCandidate);
                    String prevTurn = legacyCandidatePrev == null ? "" : legacyCandidatePrev.getAttributes().getOrDefault("turnId", "");
                    if (legacyCandidatePrev == null || turnKey.equals(prevTurn)
                            || (prevTurn.isEmpty() && sameToolCall(legacyCandidatePrev, tc)))
                        actionId = legacyCandidate;
                    else
                        actionId = ActionLedger.actionIdFor(sessionId, turnKey, cid.isEmpty() ? ("idx-" + seq) : cid);
                }
                if (!seenCalls.add(actionId)) continue;
                ActionEvent prev = existingLatest.get(actionId);
                ActionStatus status;
                String summary;
                String digest = "";
                String reasonCode;
                Map<String, String> attrs = new LinkedHashMap<String, String>();
                attrs.put("batchKind", "interrupted_batch");
                attrs.put("toolCallId", cid);
                attrs.put("turnId", turnKey);
                if (cid.isEmpty()) attrs.put("attribution", "missing_tool_call_id");
                Message r = cid.isEmpty() ? null : toolResults.get(cid);
                if (r != null) {
                    String out = r.content == null ? "" : r.content;
                    digest = StopGate.digest(out);
                    status = ActionStatus.OBSERVED;
                    reasonCode = "RECEIPT_OBSERVED_IN_BATCH";
                    summary = (Boolean.TRUE.equals(r.toolSucceeded) ? "中断前已成功回执："
                            : Boolean.FALSE.equals(r.toolSucceeded) ? "中断前失败回执：" : "中断前回执（成功标记未知）：")
                            + clip(ActionEvent.redactSecrets(out), 400);
                    attrs.put("deliveryEvidence", "tool_result_observed");
                } else if (cid.isEmpty()) {
                    status = ActionStatus.UNKNOWN;
                    reasonCode = "ATTRIBUTION_UNKNOWN";
                    summary = "toolCall 缺少 id，归属不明，按未知副作用处理";
                    attrs.put("deliveryEvidence", "unknown");
                } else if (prev != null && prev.getStatus() == ActionStatus.VERIFIED) {
                    status = ActionStatus.VERIFIED;
                    reasonCode = "ALREADY_VERIFIED";
                    summary = prev.getSummary();
                    digest = prev.getReceiptDigest();
                } else if (prev != null && ("true".equals(prev.getAttributes().get("dispatched"))
                        || prev.getStatus() == ActionStatus.OBSERVED || prev.getStatus() == ActionStatus.UNKNOWN)) {
                    status = ActionStatus.UNKNOWN;
                    reasonCode = "DISPATCHED_NO_RECEIPT";
                    summary = "已发出/已派发但中断前未收到回执，结果未知（超时或中断不等于未发送）";
                    attrs.put("deliveryEvidence", "dispatched_no_receipt");
                } else {
                    status = ActionStatus.NOT_SENT;
                    reasonCode = "DECLARED_NO_EXECUTION_EVIDENCE";
                    summary = "assistant 声明了调用但未见执行结果与派发记录（恢复时仍须核对投递/票据证据，不得盲目重放）";
                    attrs.put("deliveryEvidence", prev != null ? "intent_not_dispatched" : "assistant_declared_only");
                }
                if (prev != null && prev.getStatus() == ActionStatus.VERIFIED) status = ActionStatus.VERIFIED;
                if (isSameBatchEvent(prev, actionId, cid, batchId, status, summary)) {
                    continue; // 同一中断批次重复捕获幂等去重
                }
                attrs.put("reasonCode", reasonCode);
                ActionEvent ev = (prev != null ? prev.toBuilder() : ActionEvent.builder(actionId))
                        .eventId(UUID.randomUUID().toString())
                        .taskRevision(prev != null ? prev.getTaskRevision() : taskRevision)
                        .sessionId(sessionId)
                        .toolName(tc.name == null ? "" : tc.name)
                        .target(targetSummary(tc.arguments))
                        .status(status)
                        .ticketId(prev != null ? prev.getTicketId() : "")
                        .receiptDigest(digest)
                        .summary(summary)
                        .processHandle(joinedHandles)
                        .grantRef(prev != null && !prev.getGrantRef().isEmpty() ? prev.getGrantRef() : grantRef)
                        .timestampMillis(System.currentTimeMillis())
                        .attributes(batchAttrs(prev, attrs, batchId))
                        .build();
                store.append(ev);
                written.add(ev);
            }
        }
        return written;
    }

    /**
     * 这一条已有的事件是不是「同一个 actionId 的同一个工具调用、在同一个中断批次里、同样状态同样摘要」的那一条——只有这种才算重复捕获。
     * 除组号外同时核对 actionId 和它记的 toolCallId：别的调用的事件即使组号相同也不能拿来当这一条的幂等分支
     */
    private static boolean isSameBatchEvent(ActionEvent prev, String actionId, String toolCallId, String batchId,
                                             ActionStatus status, String summary) {
        return prev != null
                && actionId.equals(prev.getActionId())
                && batchId.equals(prev.getAttributes().get("reportGroup"))
                && "interrupted_batch".equals(prev.getAttributes().get("batchKind"))
                && toolCallId.equals(prev.getAttributes().get("toolCallId"))
                && prev.getStatus() == status
                && prev.getSummary().equals(ActionEvent.redactSecrets(summary));
    }

    /** 工具调用参数的规范形式：是 JSON 就按键名排序后紧凑输出（键的顺序、空白不同也算同一份参数）；不是 JSON 用去首尾空白的原文 */
    static String canonicalArguments(String arguments) {
        String raw = arguments == null ? "" : arguments.trim();
        if (raw.isEmpty()) return "";
        try {
            JsonElement parsed = new JsonParser().parseString(raw);
            return canonical(parsed).toString();
        } catch (RuntimeException notJson) {
            return raw;
        }
    }

    private static JsonElement canonical(JsonElement element) {
        if (element == null) return element;
        if (element.isJsonObject()) {
            JsonObject sorted = new JsonObject();
            List<String> keys = new ArrayList<String>(element.getAsJsonObject().keySet());
            Collections.sort(keys);
            for (String key : keys) sorted.add(key, canonical(element.getAsJsonObject().get(key)));
            return sorted;
        }
        if (element.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement child : element.getAsJsonArray()) out.add(canonical(child));
            return out;
        }
        return element;
    }

    private static boolean sameToolCall(ActionEvent prev, ToolCall tc) {
        if (!java.util.Objects.equals(prev.getToolName(), tc.name)) return false;
        String prevDigest = prev.getAttributes().get("paramDigest");
        return prevDigest != null && !prevDigest.isEmpty()
                ? prevDigest.equals(paramDigestFor(tc.arguments))
                : canonicalArguments(prev.getTarget()).equals(canonicalArguments(targetSummary(tc.arguments)));
    }

    private static boolean sameTurnAttr(ActionEvent prev, String... allowedTurnIds) {
        String turnId = prev.getAttributes().get("turnId");
        if (turnId == null || turnId.isEmpty() || turnId.startsWith("unindexed-batch:")) return true;
        for (String allowed : allowedTurnIds) if (turnId.equals(allowed)) return true;
        return false;
    }

    private static Map<String, String> batchAttrs(ActionEvent prev, Map<String, String> attrs, String batchId) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (prev != null) out.putAll(prev.getAttributes());
        out.putAll(attrs);
        out.put("reportable", "true");
        out.put("reportGroup", batchId);
        return out;
    }

    private static String targetSummary(String arguments) {
        if (arguments == null || arguments.isEmpty()) return "";
        String redacted = ActionEvent.redactSecrets(arguments);
        return clip(redacted, 240);
    }

    private static String joinHandles(List<String> handles) {
        if (handles == null || handles.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String h : handles) {
            if (h == null || h.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(clip(ActionEvent.redactSecrets(h.trim()), 160));
            if (sb.length() >= 800) break;
        }
        return clip(sb.toString(), 800);
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private String resolveSession(String sessionId, String actionId) throws IOException {
        if (sessionId != null) return sessionId;
        if (defaultSessionId != null) return defaultSessionId;
        ActionEvent any = store.latestByActionId(null, -1L).get(actionId);
        return any != null ? any.getSessionId() : "";
    }

    // ==================== 宿主事实防重复注入水位（跨重启持久化） ====================

    private static final ConcurrentHashMap<String, Object> WATERMARK_LOCKS = new ConcurrentHashMap<String, Object>();
    private static final int MAX_REPORTED_GROUPS = 256;

    private Object watermarkLock() {
        String key = watermarkFile.toAbsolutePath().normalize().toString();
        Object l = WATERMARK_LOCKS.get(key);
        if (l == null) {
            Object fresh = new Object();
            l = WATERMARK_LOCKS.putIfAbsent(key, fresh);
            if (l == null) l = fresh;
        }
        return l;
    }

    /**
     * 水位文件的一行：组号 + 这一轮汇报时会话里已经有几个事件（covered；旧格式的行、或调用方没给时是 0）。
     * 按先来后到排，淘汰从最老的开始。
     */
    private static final class WatermarkLine {
        final String group;
        final long covered;
        WatermarkLine(String group, long covered) { this.group = group; this.covered = covered; }
    }

    /** 水位文件里的元数据行前缀：{@code @covered=N}——会话内第 1..N 个事件所在的组都汇报过了，哪怕它们的条目已被淘汰 */
    private static final String COVERED_PREFIX = "@covered=";

    /**
     * 读出水位文件。{@code floor[0]} 带回当前的覆盖线（0 = 还没有）。
     * 文件读不了时当作空的：宁可把事实再说一遍，也不因为读不到水位就不说。
     */
    private List<WatermarkLine> readWatermark(long[] floor) {
        List<WatermarkLine> lines = new ArrayList<WatermarkLine>();
        floor[0] = 0L;
        if (!Files.isRegularFile(watermarkFile)) return lines;
        try {
            for (String line : Files.readAllLines(watermarkFile, StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (s.isEmpty()) continue;
                if (s.startsWith(COVERED_PREFIX)) {
                    try { floor[0] = Math.max(floor[0], Long.parseLong(s.substring(COVERED_PREFIX.length()).trim())); }
                    catch (RuntimeException unreadable) { /* 覆盖线读不出来就不启用这一条，按没汇报处理 */ }
                    continue;
                }
                int tab = s.indexOf('\t');
                String group = tab >= 0 ? s.substring(0, tab) : s;
                long covered = 0L;
                if (tab >= 0) {
                    try { covered = Long.parseLong(s.substring(tab + 1).trim()); }
                    catch (RuntimeException unreadable) { covered = 0L; }
                }
                if (!group.isEmpty()) lines.add(new WatermarkLine(group, covered));
            }
        } catch (IOException ignored) {
            // 水位文件损坏时宁可重读一次也不崩溃；账本 JSONL 不受影响
        }
        return lines;
    }

    /** 读取已汇报过的 reportGroup 集合（没有水位文件返回空集）。 */
    public Set<String> readReportedGroups() {
        synchronized (watermarkLock()) {
            LinkedHashSet<String> out = new LinkedHashSet<String>();
            for (WatermarkLine line : readWatermark(new long[1])) out.add(line.group);
            return out;
        }
    }

    /**
     * 覆盖线：会话内序号在它之前的最新事件，所在的组汇报过了——哪怕那一轮的条目已经因为超过 256 组被淘汰、
     * 在 {@link #readReportedGroups()} 里找不到了。0 = 没有这样的记录（旧格式的水位文件）。
     * 没有它的话，条目一淘汰旧组就变回「未汇报」，几十上百个陈年动作会被整批再灌一遍（2026-12-22 审查返工 P2-7）。
     */
    public long reportedCoverageFloor() {
        synchronized (watermarkLock()) {
            long[] floor = new long[1];
            readWatermark(floor);
            return floor[0];
        }
    }

    /** 同 {@link #markGroupsReported(Collection, long)}，不带覆盖到第几个事件（条目被淘汰时不推进覆盖线）。 */
    public void markGroupsReported(Collection<String> groups) throws IOException {
        markGroupsReported(groups, 0L);
    }

    /**
     * 合并写入已汇报 reportGroup 集合并原子替换落盘（保留最近 256 组）。
     *
     * @param coveredEventCount 这一轮事实块收集时（{@code buildHostFacts}）会话里已有的事件个数：每一轮都把当时未汇报的组全收进来，
     *                          所以第 1..coveredEventCount 个事件所在的组从此都算汇报过。超过 256 组被淘汰的条目不再占水位，
     *                          但它们的 covered 留在覆盖线里（取最大），这些事件不会因为条目没了就再灌一遍
     */
    public void markGroupsReported(Collection<String> groups, long coveredEventCount) throws IOException {
        if (groups == null || groups.isEmpty()) return;
        synchronized (watermarkLock()) {
            long[] floor = new long[1];
            List<WatermarkLine> merged = readWatermark(floor);
            Set<String> present = new LinkedHashSet<String>();
            for (WatermarkLine line : merged) present.add(line.group);
            for (String group : groups) {
                if (group == null || group.trim().isEmpty() || present.contains(group)) continue;
                merged.add(new WatermarkLine(group, Math.max(0L, coveredEventCount)));
                present.add(group);
            }
            while (merged.size() > MAX_REPORTED_GROUPS) {
                WatermarkLine evicted = merged.remove(0);
                if (evicted.covered > floor[0]) floor[0] = evicted.covered;
            }
            StringBuilder text = new StringBuilder();
            if (floor[0] > 0) text.append(COVERED_PREFIX).append(floor[0]).append('\n');
            for (WatermarkLine line : merged) {
                text.append(line.group);
                if (line.covered > 0) text.append('\t').append(line.covered);
                text.append('\n');
            }
            Files.createDirectories(watermarkFile.getParent());
            Path tmp = watermarkFile.resolveSibling(watermarkFile.getFileName() + ".tmp");
            Files.write(tmp, text.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, watermarkFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, watermarkFile, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
