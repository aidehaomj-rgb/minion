package com.minion.core.action;

import com.minion.core.diagnostics.SecretRedactor;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 宿主侧不可变动作事件值对象（Java 8）。
 * 所有字符串字段 null 安全规范化为非 null（缺省为 {@code ""}）；{@code actionId} 必须非空非空白。
 * {@code target}、{@code summary} 与 {@code attributes} 的值在构造时自动做常见凭据脱敏。
 */
public final class ActionEvent {
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"(?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|client[_-]?secret|password|passwd|pwd|authorization)\"\\s*:\\s*\")[^\"]*(\")");

    private final String eventId;
    private final String actionId;
    private final long taskRevision;
    private final String sessionId;
    private final String toolName;
    private final String target;
    private final boolean idempotent;
    private final ActionStatus status;
    private final String ticketId;
    private final String receiptDigest;
    private final String summary;
    private final String processHandle;
    private final String grantRef;
    private final long timestampMillis;
    private final Map<String, String> attributes;

    public ActionEvent(String eventId, String actionId, long taskRevision, String sessionId,
                       String toolName, String target, boolean idempotent, ActionStatus status,
                       String ticketId, String receiptDigest, String summary, String processHandle,
                       String grantRef, long timestampMillis, Map<String, String> attributes) {
        if (actionId == null || actionId.trim().isEmpty()) {
            throw new IllegalArgumentException("actionId 不能为空");
        }
        this.eventId = safe(eventId);
        this.actionId = actionId;
        this.taskRevision = taskRevision;
        this.sessionId = safe(sessionId);
        this.toolName = safe(toolName);
        this.target = redactSecrets(safe(target));
        this.idempotent = idempotent;
        this.status = status == null ? ActionStatus.UNKNOWN : status;
        this.ticketId = safe(ticketId);
        this.receiptDigest = safe(receiptDigest);
        this.summary = redactSecrets(safe(summary));
        this.processHandle = safe(processHandle);
        this.grantRef = safe(grantRef);
        this.timestampMillis = timestampMillis;
        this.attributes = immutableAttributes(attributes);
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static Map<String, String> immutableAttributes(Map<String, String> source) {
        Map<String, String> copy = new LinkedHashMap<String, String>();
        if (source != null) {
            for (Map.Entry<String, String> e : source.entrySet()) {
                if (e.getKey() == null) continue;
                String v = safe(e.getValue());
                copy.put(e.getKey(), isSensitiveKey(e.getKey()) ? (v.isEmpty() ? "" : "<redacted>") : redactSecrets(v));
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    /** 判断配置/属性键名是否属于凭据类（精确或常见复合名，忽略大小写与 _ - 分隔符）。 */
    public static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String k = key.trim().toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "");
        return k.equals("apikey") || k.equals("token") || k.equals("accesstoken") || k.equals("refreshtoken")
                || k.equals("authtoken") || k.equals("password") || k.equals("passwd") || k.equals("pwd")
                || k.equals("secret") || k.equals("clientsecret") || k.equals("authorization");
    }

    /**
     * 对文本做常见凭据正则脱敏（JSON 键值、key=value / key: value、Bearer、URL 内嵌密码）。
     */
    public static String redactSecrets(String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        Matcher m = JSON_SECRET.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + "<redacted>" + m.group(2)));
        }
        m.appendTail(sb);
        return SecretRedactor.redact(sb.toString());
    }

    public static Builder builder() {
        return new Builder();
    }

    public static Builder builder(String actionId) {
        return new Builder().actionId(actionId);
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    /** 派生新状态事件：沿用原字段，替换状态与摘要并刷新时间戳（若传入 <=0 则用当前时间）。 */
    public ActionEvent withStatus(ActionStatus newStatus, String newSummary) {
        return toBuilder().status(newStatus).summary(newSummary).timestampMillis(System.currentTimeMillis()).build();
    }

    public String getEventId() { return eventId; }
    public String getActionId() { return actionId; }
    public long getTaskRevision() { return taskRevision; }
    public String getSessionId() { return sessionId; }
    public String getToolName() { return toolName; }
    public String getTarget() { return target; }
    public boolean isIdempotent() { return idempotent; }
    public ActionStatus getStatus() { return status; }
    public String getTicketId() { return ticketId; }
    public String getReceiptDigest() { return receiptDigest; }
    public String getSummary() { return summary; }
    public String getProcessHandle() { return processHandle; }
    public String getGrantRef() { return grantRef; }
    public long getTimestampMillis() { return timestampMillis; }
    public Map<String, String> getAttributes() { return attributes; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ActionEvent)) return false;
        ActionEvent other = (ActionEvent) o;
        return taskRevision == other.taskRevision && idempotent == other.idempotent
                && timestampMillis == other.timestampMillis
                && eventId.equals(other.eventId) && actionId.equals(other.actionId)
                && sessionId.equals(other.sessionId) && toolName.equals(other.toolName)
                && target.equals(other.target) && status == other.status
                && ticketId.equals(other.ticketId) && receiptDigest.equals(other.receiptDigest)
                && summary.equals(other.summary) && processHandle.equals(other.processHandle)
                && grantRef.equals(other.grantRef) && attributes.equals(other.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(eventId, actionId, taskRevision, sessionId, toolName, target, idempotent,
                status, ticketId, receiptDigest, summary, processHandle, grantRef, timestampMillis, attributes);
    }

    @Override
    public String toString() {
        return "ActionEvent{actionId=" + actionId + ", status=" + status.wire()
                + ", taskRevision=" + taskRevision + ", ticketId=" + ticketId + "}";
    }

    /** 链式构造器。 */
    public static final class Builder {
        private String eventId = "";
        private String actionId = "";
        private long taskRevision;
        private String sessionId = "";
        private String toolName = "";
        private String target = "";
        private boolean idempotent;
        private ActionStatus status = ActionStatus.UNKNOWN;
        private String ticketId = "";
        private String receiptDigest = "";
        private String summary = "";
        private String processHandle = "";
        private String grantRef = "";
        private long timestampMillis = System.currentTimeMillis();
        private Map<String, String> attributes = new LinkedHashMap<String, String>();

        public Builder() { }

        private Builder(ActionEvent e) {
            this.eventId = e.eventId;
            this.actionId = e.actionId;
            this.taskRevision = e.taskRevision;
            this.sessionId = e.sessionId;
            this.toolName = e.toolName;
            this.target = e.target;
            this.idempotent = e.idempotent;
            this.status = e.status;
            this.ticketId = e.ticketId;
            this.receiptDigest = e.receiptDigest;
            this.summary = e.summary;
            this.processHandle = e.processHandle;
            this.grantRef = e.grantRef;
            this.timestampMillis = e.timestampMillis;
            this.attributes = new LinkedHashMap<String, String>(e.attributes);
        }

        public Builder eventId(String v) { this.eventId = v; return this; }
        public Builder actionId(String v) { this.actionId = v; return this; }
        public Builder taskRevision(long v) { this.taskRevision = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder toolName(String v) { this.toolName = v; return this; }
        public Builder target(String v) { this.target = v; return this; }
        public Builder idempotent(boolean v) { this.idempotent = v; return this; }
        public Builder status(ActionStatus v) { this.status = v; return this; }
        public Builder ticketId(String v) { this.ticketId = v; return this; }
        public Builder receiptDigest(String v) { this.receiptDigest = v; return this; }
        public Builder summary(String v) { this.summary = v; return this; }
        public Builder processHandle(String v) { this.processHandle = v; return this; }
        public Builder grantRef(String v) { this.grantRef = v; return this; }
        public Builder timestampMillis(long v) { this.timestampMillis = v; return this; }

        public Builder attribute(String key, String value) {
            if (this.attributes == null) this.attributes = new LinkedHashMap<String, String>();
            this.attributes.put(key, value);
            return this;
        }

        public Builder attributes(Map<String, String> values) {
            this.attributes = values == null ? new LinkedHashMap<String, String>()
                    : new LinkedHashMap<String, String>(values);
            return this;
        }

        public ActionEvent build() {
            return new ActionEvent(eventId, actionId, taskRevision, sessionId, toolName, target,
                    idempotent, status, ticketId, receiptDigest, summary, processHandle, grantRef,
                    timestampMillis, attributes);
        }
    }
}
