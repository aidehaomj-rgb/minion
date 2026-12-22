package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.tools.ToolResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 浏览器动作闭环纯逻辑与只读回读组装（P0-B B1）。
 * 不改 AgentLoop、不绕过 BrowserSession 锁 / BrowserReliability 闩锁 / ConfirmGate / 接管保护；
 * 只在写动作返回上追加独立 closedLoop 结构块（原 JSON 键与原前缀文本不动），并通过可选监听器发出 E0 ActionEvent。
 */
public final class BrowserClosedLoopSupport {
    public static final String READBACK_VERIFIED = "verified";
    public static final String READBACK_UNCERTAIN = "uncertain";
    public static final String READBACK_NOT_SENT = "not_sent";

    private static final Pattern TICKET_PATTERN = Pattern.compile(
            "(?:回执号|票据号|业务单号|流水号|单号|ticket[_ ]?(?:id|no)?|receipt[_ ]?(?:id|no)|biz[_ ]?(?:id|no))"
                    + "\\s*[:：#=]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{3,31})", Pattern.CASE_INSENSITIVE);

    private BrowserClosedLoopSupport() { }

    public static boolean isClosedLoopWriteAction(String action) {
        if (action == null) return false;
        String a = action.trim().toLowerCase(java.util.Locale.ROOT);
        return "click".equals(a) || "type".equals(a) || "select".equals(a) || "select_option".equals(a)
                || "check".equals(a) || "uncheck".equals(a) || "clear".equals(a);
    }

    /** 跨页签保护：绑定目标页签非空且与当前目标页签不一致时返回中文拒绝原因，否则返回 null。 */
    public static String crossTabProblem(String expectedTargetId, String actualTargetId) {
        String expected = expectedTargetId == null ? "" : expectedTargetId.trim();
        if (expected.isEmpty()) return null;
        String actual = actualTargetId == null ? "" : actualTargetId;
        if (expected.equals(actual)) return null;
        return "跨页签保护：目标页签已变化（绑定目标页签 " + expected + "，当前页签 " + (actual.isEmpty() ? "空" : actual)
                + "），未发出动作";
    }

    /** 观察代数过期判定：绑定了观察代数（>0）且与当前代数不一致。 */
    public static String staleEpochProblem(long boundEpoch, long currentEpoch) {
        if (boundEpoch <= 0 || boundEpoch == currentEpoch) return null;
        return "观察标识已过期（绑定 observationEpoch=" + boundEpoch + "，当前=" + currentEpoch + "），未发出动作";
    }

    public static final class ReobserveDecision {
        public final boolean allowed;
        public final int candidateCount;
        public final String reason;

        ReobserveDecision(boolean allowed, int candidateCount, String reason) {
            this.allowed = allowed;
            this.candidateCount = candidateCount;
            this.reason = reason == null ? "" : reason;
        }
    }

    /** 重观察候选纯判定：恰好 1 个候选、未禁用、frame 匹配、站点策略放行才允许换绑执行。 */
    public static ReobserveDecision decideReobserve(int candidateCount, boolean disabled, boolean frameMatches, boolean siteAllowed) {
        if (!siteAllowed) return new ReobserveDecision(false, candidateCount, "站点策略不允许当前页面，拒绝重观察写入");
        if (!frameMatches) return new ReobserveDecision(false, candidateCount, "重观察目标 frame 与原动作不一致，拒绝跨 frame 猜测写入");
        if (candidateCount != 1)
            return new ReobserveDecision(false, candidateCount, "重观察候选数=" + candidateCount + "（要求恰好 1 个，绝不盲点第一个）");
        if (disabled) return new ReobserveDecision(false, candidateCount, "重观察目标处于 disabled 状态，拒绝写入");
        return new ReobserveDecision(true, 1, "唯一候选且未禁用，可换绑新 ref 执行");
    }

    public static boolean valueMatches(boolean append, boolean contentEditable, String expected, String actual) {
        String want = expected == null ? "" : expected;
        String got = actual == null ? "" : actual;
        if (append) return got.endsWith(want);
        if (got.equals(want)) return true;
        return contentEditable && got.trim().equals(want.trim());
    }

    /** 从回执文本提取业务单号/票据号（找不到返回 null，不伪造）。 */
    public static String extractTicket(String text) {
        if (text == null || text.isEmpty()) return null;
        Matcher m = TICKET_PATTERN.matcher(text);
        if (m.find()) {
            String id = m.group(1);
            return id != null && id.length() >= 4 ? id : null;
        }
        return null;
    }

    /** 动作闭环结果（不可变）：readback 三态标签与 E0 ActionStatus 的映射固定为 verified→VERIFIED、not_sent→NOT_SENT、uncertain→UNKNOWN/OBSERVED。 */
    public static final class Outcome {
        public final String readback;
        public final ActionStatus status;
        public final String summary;
        public final String ticketId;
        public final boolean reobserved;
        public final int candidateCount;

        public Outcome(String readback, ActionStatus status, String summary, String ticketId, boolean reobserved, int candidateCount) {
            this.readback = readback;
            this.status = status == null ? ActionStatus.UNKNOWN : status;
            this.summary = summary == null ? "" : summary;
            this.ticketId = ticketId == null ? "" : ticketId;
            this.reobserved = reobserved;
            this.candidateCount = candidateCount;
        }

        public static Outcome notSent(String summary) {
            return new Outcome(READBACK_NOT_SENT, ActionStatus.NOT_SENT, summary, null, false, -1);
        }

        public static Outcome verified(String summary, String ticketId) {
            return new Outcome(READBACK_VERIFIED, ActionStatus.VERIFIED, summary, ticketId, false, -1);
        }

        public static Outcome uncertain(ActionStatus status, String summary) {
            return new Outcome(READBACK_UNCERTAIN, status == null ? ActionStatus.UNKNOWN : status, summary, null, false, -1);
        }

        public Outcome withReobserve(boolean reobservedNow, int candidates) {
            return new Outcome(readback, status, summary, ticketId, reobservedNow, candidates);
        }

        public JsonObject toJson(String targetId, String frame, long observationEpoch) {
            JsonObject o = new JsonObject();
            o.addProperty("readback", readback);
            o.addProperty("status", status.wire());
            o.addProperty("summary", (reobserved ? "已重新观察后执行；" : "") + summary);
            if (!ticketId.isEmpty()) o.addProperty("ticketId", ticketId);
            o.addProperty("targetId", targetId == null ? "" : targetId);
            o.addProperty("frame", frame == null ? "" : frame);
            o.addProperty("observationEpoch", observationEpoch);
            if (reobserved) o.addProperty("reobserved", true);
            if (candidateCount >= 0) o.addProperty("candidateCount", candidateCount);
            return o;
        }

        public ActionEvent toActionEvent(String actionId, long taskRevision, String sessionId, String toolName,
                                         String target, boolean idempotent, String targetId, String frame, long observationEpoch) {
            Map<String, String> attributes = new LinkedHashMap<String, String>();
            attributes.put("targetId", targetId == null ? "" : targetId);
            attributes.put("frame", frame == null ? "" : frame);
            attributes.put("readback", readback);
            attributes.put("actionStatus", status.wire());
            attributes.put("observationEpoch", Long.toString(observationEpoch));
            attributes.put("reobserved", Boolean.toString(reobserved));
            if (candidateCount >= 0) attributes.put("candidateCount", Integer.toString(candidateCount));
            String summaryText = (reobserved ? "已重新观察后执行；" : "") + summary;
            return ActionEvent.builder(actionId == null || actionId.trim().isEmpty() ? UUID.randomUUID().toString() : actionId)
                    .taskRevision(taskRevision)
                    .sessionId(sessionId == null ? "" : sessionId)
                    .toolName(toolName == null ? "BrowserAction" : toolName)
                    .target(target == null ? "" : target)
                    .idempotent(idempotent)
                    .status(status)
                    .ticketId(ticketId)
                    .summary(summaryText)
                    .attributes(attributes)
                    .build();
        }
    }

    private static String text(JsonObject o, String k) {
        if (o == null || !o.has(k) || o.get(k).isJsonNull() || !o.get(k).isJsonPrimitive()) return "";
        try { return o.get(k).getAsString(); } catch (RuntimeException invalid) { return ""; }
    }

    private static JsonObject parseObject(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (!s.startsWith("{")) return null;
        try { return JsonParser.parseString(s).getAsJsonObject(); }
        catch (RuntimeException notJson) { return null; }
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) if (v != null && !v.isEmpty()) return v;
        return "";
    }

    private static String ticketFrom(JsonObject... nodes) {
        for (JsonObject n : nodes) {
            if (n == null) continue;
            String direct = firstNonEmpty(text(n, "ticketId"), text(n, "ticketNo"), text(n, "receiptNo"));
            if (!direct.isEmpty()) return direct;
            String fromText = extractTicket(text(n, "text")) ;
            if (fromText != null) return fromText;
        }
        return null;
    }

    /**
     * 浏览器写动作闭环收尾：在会话锁内调用。
     * result.ok 保持原语义（新闭环预检拒绝除外，其为 NOT_SENT + noSideEffect）；postActionReadback 开启时做只读回读并核对；
     * closedLoopDiagnostics 开启时追加 closedLoop JSON 块并向 listener 发 ActionEvent。任何读回异常都按 uncertain/UNKNOWN 如实标注，绝不自动重发。
     */
    public static ToolResult finish(BrowserSession session, String action, JsonObject args, ToolResult result,
                                    boolean postActionReadback, boolean closedLoopDiagnostics,
                                    java.util.function.Consumer<ActionEvent> listener, String sessionId, long taskRevision,
                                    boolean reobserved, int reobservedCandidates, String boundTargetId) {
        if (result == null || !isClosedLoopWriteAction(action) || !closedLoopDiagnostics)
            return result;
        String targetId = firstNonEmpty(text(args, "targetId"), boundTargetId, session == null ? "" : session.currentTabId());
        String frame = text(args, "frameSelector");
        long epoch = session == null ? 0 : session.observationEpoch();
        JsonObject receipt = parseObject(result.output);
        String receiptFrame = text(receipt, "frame");
        if (frame.isEmpty() && !receiptFrame.isEmpty()) frame = receiptFrame;

        Outcome outcome;
        if (!result.ok) {
            outcome = classifyFailure(session, result.output, result.noSideEffect);
            if (reobserved) outcome = outcome.withReobserve(true, reobservedCandidates);
        } else {
            String statusText = text(receipt, "status");
            boolean alreadySatisfied = "already_satisfied".equals(statusText)
                    || (receipt != null && receipt.has("actionExecuted") && !boolValue(receipt, "actionExecuted") && !statusText.isEmpty());
            if (alreadySatisfied) {
                outcome = Outcome.verified("回读目标已处于期望状态（already_satisfied，未重复发出写动作）",
                        ticketFrom(receipt == null ? null : receipt.getAsJsonObject("receipt"), receipt));
            } else if (!postActionReadback) {
                outcome = new Outcome(READBACK_UNCERTAIN, ActionStatus.OBSERVED,
                        "动作已发出且宿主收到返回（动作后读回开关已关闭，业务效果未独立回读）", null, false, -1);
            } else {
                outcome = readbackOk(session, action, args, receipt, targetId, frame);
            }
            if (reobserved) outcome = outcome.withReobserve(true, reobservedCandidates < 0 ? 1 : reobservedCandidates);
        }

        if (reobservedCandidates >= 0)
            outcome = new Outcome(outcome.readback, outcome.status, outcome.summary, outcome.ticketId, outcome.reobserved, reobservedCandidates);
        String actionId = text(args, "actionId");
        if (actionId.isEmpty()) actionId = UUID.randomUUID().toString();
        String targetLabel = firstNonEmpty(text(args, "selector"), text(args, "ref"), targetId);
        ActionEvent event = outcome.toActionEvent(actionId, taskRevision, sessionId, "BrowserAction", targetLabel,
                "clear".equals(action) || "check".equals(action) || "uncheck".equals(action),
                targetId, frame, epoch);

        boolean notSent = outcome.status == ActionStatus.NOT_SENT;
        boolean noSideEffect = notSent || result.noSideEffect;
        if (result.ok) noSideEffect = result.noSideEffect;   // 成功结果保持基线 noSideEffect=false

        if (!closedLoopDiagnostics) return result;

        ToolResult out;
        JsonObject cl = outcome.toJson(targetId, frame, epoch);
        if (receipt != null && result.output.trim().endsWith("}")) {
            JsonObject merged = receipt.deepCopy();
            merged.add("closedLoop", cl);
            out = rebuild(result, merged.toString(), noSideEffect);
        } else {
            String base = result.output == null ? "" : result.output;
            out = rebuild(result, base + "\n[closedLoop] " + cl.toString(), noSideEffect);
        }
        if (listener != null) {
            try { listener.accept(event); } catch (RuntimeException ignored) { }
        }
        return out;
    }

    private static ToolResult rebuild(ToolResult base, String output, boolean noSideEffect) {
        ToolResult out = base.ok ? ToolResult.success(output)
                : noSideEffect ? ToolResult.errorWithoutSideEffects(output) : ToolResult.error(output);
        out.images = base.images;
        out.artifacts = base.artifacts;
        return out;
    }

    private static boolean boolValue(JsonObject o, String k) {
        return o != null && o.has(k) && !o.get(k).isJsonNull() && o.get(k).isJsonPrimitive() && o.get(k).getAsBoolean();
    }

    /** 失败结果的三态归类：门禁/接管/参数/stale/跨页签拒绝 → NOT_SENT；超时/断连/闩锁不确定/弹窗打断 → UNKNOWN；已发出待确认 → OBSERVED。 */
    public static Outcome classifyFailure(BrowserSession session, String output, boolean noSideEffectFlag) {
        String msg = output == null ? "" : output;
        boolean uncertainLatch = false;
        boolean waitingUser = false;
        boolean takeover = false;
        if (session != null) {
            try {
                JsonObject latch = session.latchState();
                uncertainLatch = !text(latch, "uncertainAction").isEmpty();
                waitingUser = "waiting_user".equals(text(latch, "status"));
                takeover = boolValue(latch, "userTakeover");
            } catch (RuntimeException ignored) { }
        }
        if (uncertainLatch) {
            return new Outcome(READBACK_UNCERTAIN, ActionStatus.UNKNOWN,
                    "可能已发出（动作后结果不确定，已挂既有不确定闩锁，禁止自动重发，需人工核对后 resume）", null, false, -1);
        }
        if (takeover || waitingUser) return Outcome.notSent("未发出（人工接管或暂停闸口拦截，动作未派发）");
        if (msg.contains("\"status\":\"waiting_user\"") || msg.contains("waiting_user")) {
            if (msg.contains("interruptedAction") || msg.contains("dialog")) {
                return new Outcome(READBACK_UNCERTAIN, ActionStatus.OBSERVED,
                        "动作可能已发出并被页面弹窗打断（按 dialogPolicy 处理，处理后用回执核对，不自动重发）", null, false, -1);
            }
            return Outcome.notSent("未发出（等待人工状态拦截，动作未派发）");
        }
        if (noSideEffectFlag || msg.contains("跨页签保护") || msg.contains("观察标识已过期")
                || msg.contains("stale_ax_snapshot") || msg.contains("stale_page")
                || msg.contains("ref 不存在") || msg.contains("ref 仅支持") || msg.contains("需要 selector")
                || msg.contains("需要 ax_snapshot") || msg.contains("AX 动作明确未执行") || msg.contains("文字没有写进")
                || msg.contains("重观察") || msg.contains("未执行")) {
            return Outcome.notSent("未发出（预检/参数/版本或目标校验拒绝：" + shorten(msg) + "）");
        }
        return new Outcome(READBACK_UNCERTAIN, ActionStatus.UNKNOWN,
                "可能已发出（动作发出后超时、连接中断或回执异常，未自动重发）：" + shorten(msg), null, false, -1);
    }

    private static String shorten(String s) {
        String clean = s.replace('\n', ' ').replace('\r', ' ');
        return clean.length() <= 160 ? clean : clean.substring(0, 160) + "…";
    }

    private static Outcome readbackOk(BrowserSession session, String action, JsonObject args, JsonObject receipt,
                                      String targetId, String frame) {
        if ("click".equals(action)) {
            JsonObject receiptNode = receipt != null && receipt.has("receipt") && receipt.get("receipt").isJsonObject()
                    ? receipt.getAsJsonObject("receipt") : null;
            JsonObject afterProbe = receipt != null && receipt.get("after") != null && receipt.get("after").isJsonObject()
                    ? receipt.getAsJsonObject("after") : null;
            String expectedText = text(args, "receiptText");
            boolean matched = receiptNode != null && BrowserReliability.matches(receiptNode, expectedText)
                    || afterProbe != null && BrowserReliability.matches(afterProbe, expectedText);
            String beforeUrl = receipt == null ? "" : text(receipt.getAsJsonObject("beforePage"), "url");
            String afterUrl = firstNonEmpty(text(receipt.getAsJsonObject("afterPage"), "url"), text(afterProbe, "url"));
            String url = firstNonEmpty(afterUrl, session == null ? "" : session.currentPageUrl());
            String ticket = ticketFrom(receiptNode, afterProbe, receipt);
            if (matched) {
                return new Outcome(READBACK_VERIFIED, ActionStatus.VERIFIED,
                        "点击已发出且业务回执元素读回匹配（当前地址=" + shorten(url) + "）", ticket, false, -1);
            }
            if (!afterUrl.isEmpty() && !beforeUrl.isEmpty() && !afterUrl.equals(beforeUrl)) {
                return new Outcome(READBACK_VERIFIED, ActionStatus.VERIFIED, "点击已发出且页面地址发生预期导航（" + beforeUrl + " → " + afterUrl + "）", ticket, false, -1);
            }
            return new Outcome(READBACK_UNCERTAIN, ActionStatus.OBSERVED,
                    "点击已发出（已观察到执行返回），页面回执未确认，业务效果待确认（地址=" + shorten(url) + "）", null, false, -1);
        }

        String expected = args != null && args.has("value") && args.get("value").isJsonPrimitive() ? args.get("value").getAsString() : "";
        String selector = text(args, "selector");
        String ref = firstNonEmpty(text(receipt, "ref"), text(args, "ref"));
        JsonObject probe = null;
        boolean fromSelector = selector != null && !selector.isEmpty();
        String probeNote = "";
        try {
            if (fromSelector && session != null) probe = session.reliability().probe(selector, frame, false);
            else if (session != null && !ref.isEmpty()) probe = session.readbackRefNode(ref);
        } catch (Exception probeFailure) {
            probeNote = probeFailure.getMessage() == null ? probeFailure.getClass().getSimpleName() : probeFailure.getMessage();
        }

        if (fromSelector && probe != null && probe.has("matches")) {
            int matches = probe.get("matches").isJsonPrimitive() ? probe.get("matches").getAsInt() : 0;
            if (matches != 1)
                return new Outcome(READBACK_UNCERTAIN, ActionStatus.UNKNOWN,
                        "动作已发出，但读回探针匹配数=" + matches + "（非唯一，无法确认本次写入落点，未自动重发）", null, false, -1);
        }
        if (probe == null || (probe.has("found") && !boolValue(probe, "found"))) {
            if (!probeNote.isEmpty())
                return new Outcome(READBACK_UNCERTAIN, ActionStatus.UNKNOWN,
                        "动作已返回，但独立回读探针失败（" + shorten(probeNote) + "），无法确认业务效果，未自动重发", null, false, -1);
            probe = fallbackReceiptProbe(action, receipt);
        }
        if (probe == null)
            return new Outcome(READBACK_UNCERTAIN, ActionStatus.OBSERVED,
                    "动作已发出（宿主回执 passed），但目标节点读回不可用，业务效果待确认", null, false, -1);

        boolean password = boolValue(probe, "password") || "password".equalsIgnoreCase(text(probe, "inputType")) || "password".equalsIgnoreCase(text(probe, "type"));
        String actual = text(probe, "value");
        String inputType = text(probe, "inputType");
        boolean contentEditable = boolValue(probe, "contentEditable");
        Boolean checked = probe.has("checked") && !probe.get("checked").isJsonNull() && probe.get("checked").isJsonPrimitive()
                ? probe.get("checked").getAsBoolean() : null;

        if (password) {
            boolean nonEmpty = probe.has("nonEmpty") && probe.get("nonEmpty").isJsonPrimitive() ? boolValue(probe, "nonEmpty") : !actual.isEmpty();
            boolean expectNonEmpty = !"clear".equals(action);
            return passwordReadbackOutcome(nonEmpty, "clear".equals(action) ? false : expectNonEmpty);
        }

        boolean ok;
        String detail;
        if ("check".equals(action) || "uncheck".equals(action)) {
            boolean want = "check".equals(action);
            ok = checked != null && checked == want;
            detail = "checked 回读=" + checked + "（期望 " + want + "）";
        } else if ("select".equals(action) || "select_option".equals(action)) {
            String optionValue = receipt != null && receipt.get("option") != null && receipt.get("option").isJsonObject()
                    ? text(receipt.getAsJsonObject("option"), "value") : "";
            ok = !expected.isEmpty() ? expected.equals(actual) || expected.equals(optionValue) : !actual.isEmpty();
            detail = "选中值回读长度=" + actual.length() + "（期望长度=" + expected.length() + "）";
        } else {
            boolean append = "append".equalsIgnoreCase(text(args, "mode"));
            ok = valueMatches(append, contentEditable, expected, actual);
            if ("clear".equals(action)) ok = actual.isEmpty();
            detail = (contentEditable ? "contenteditable 文本" : "value") + "回读长度=" + actual.length() + "、期望长度=" + expected.length()
                    + (append ? "（append）" : "") + "，一致=" + ok;
        }
        if (ok) return Outcome.verified(detail, ticketFrom(receipt));
        return new Outcome(READBACK_UNCERTAIN, ActionStatus.UNKNOWN,
                "动作已发出，但业务读回与预期不一致（" + detail + "；未自动重发，未将不一致标成已验证）", null, false, -1);
    }

    /** 密码框回读纯判定：只按非空布尔判定，摘要与事件绝不出现密码明文（expected 参数只参与长度期望判断，调用方无需传明文）。 */
    public static Outcome passwordReadbackOutcome(boolean nonEmpty, boolean expectNonEmpty) {
        String detail = "密码框仅回读非空状态（nonEmpty=" + nonEmpty + "），不回显密码值";
        if (nonEmpty == expectNonEmpty) return Outcome.verified(detail, null);
        return new Outcome(READBACK_UNCERTAIN, ActionStatus.UNKNOWN, detail + "，与预期非空状态不一致（未自动重发）", null, false, -1);
    }

    private static JsonObject fallbackReceiptProbe(String action, JsonObject receipt) {
        if (receipt == null) return null;
        JsonObject p = new JsonObject();
        JsonObject executed = receipt.getAsJsonObject("executedNode");
        if (receipt.has("value") && receipt.get("value").isJsonPrimitive()) {
            String v = text(receipt, "value");
            p.addProperty("value", "***".equals(v) ? "***" : v);
            p.addProperty("password", "***".equals(v));
        } else if (executed != null && executed.has("value")) {
            p.addProperty("value", text(executed, "value"));
            p.addProperty("password", false);
        } else if (receipt.has("checked")) {
            p.add("checked", receipt.get("checked"));
            return p;
        } else {
            return null;
        }
        if (executed != null && executed.has("matches")) p.addProperty("contentEditable", false);
        return p;
    }
}
