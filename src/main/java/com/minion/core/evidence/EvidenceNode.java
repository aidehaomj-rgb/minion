package com.minion.core.evidence;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 证据图里的一个节点：站点/字段观测、文件或子任务成果、业务结论引用。
 * 只放摘要、哈希和引用——字段值、票号正文、SQL、带密钥的地址、绝对路径都不进来（与 {@code SessionDeliverables} 同一原则）。
 * 不可变；用 {@link Builder} 构造，构造时校验并脱敏。
 */
public final class EvidenceNode {
    public enum Kind { SITE_OBSERVATION, ARTIFACT, CLAIM }
    /** 与 {@code ChildArtifactManifest.status} 的 complete / partial 对齐，多一个 unknown */
    public enum Status { complete, partial, unknown }

    private static final int SITE_KEY_LIMIT = 120;
    private static final int SOURCE_REF_LIMIT = 160;
    private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:[/\\\\].*");
    private static final Pattern SCHEME = Pattern.compile("(?i)^[a-z][a-z0-9+.-]*://.*");

    private final String nodeId;
    private final Kind kind;
    private final String siteKey;
    private final String ticketDigest;
    private final String fieldPath;
    private final String valueDigest;
    private final String sourceHash;
    private final String sourceRef;
    private final long capturedAt;
    private final Status status;
    private final long rowCount;
    private final boolean truncated;
    private final String truthStatus;
    private final List<String> citedNodeIds;

    private EvidenceNode(Builder b) {
        nodeId = required(b.nodeId, "nodeId");
        if (b.kind == null) throw new IllegalArgumentException("kind 不能为空");
        kind = b.kind;
        siteKey = sanitizeSiteKey(b.siteKey);
        ticketDigest = required(b.ticketDigest, "ticketDigest");
        fieldPath = required(b.fieldPath, "fieldPath");
        valueDigest = b.valueDigest == null || b.valueDigest.trim().isEmpty() ? null : b.valueDigest.trim();
        sourceHash = required(b.sourceHash, "sourceHash");
        sourceRef = sanitizeSourceRef(b.sourceRef);
        capturedAt = b.capturedAt;
        if (b.status == null) throw new IllegalArgumentException("status 不能为空");
        status = b.status;
        rowCount = b.rowCount;
        truncated = b.truncated;
        truthStatus = b.truthStatus == null || b.truthStatus.trim().isEmpty() ? null : b.truthStatus.trim();
        List<String> cited = new ArrayList<String>(new LinkedHashSet<String>(b.citedNodeIds));
        for (String id : cited) if (id == null || id.trim().isEmpty()) throw new IllegalArgumentException("citedNodeIds 里不能有空节点号");
        if (kind != Kind.CLAIM && !cited.isEmpty())
            throw new IllegalArgumentException("只有 CLAIM 节点可以引用证据节点（" + nodeId + " 是 " + kind + "）");
        citedNodeIds = Collections.unmodifiableList(cited);
    }

    /** 字段归一化值（去首尾空白）的 SHA-256 小写十六进制：用来比较不同来源的值是否一致，不保留值本身 */
    public static String digestValue(String value) {
        return sha256Hex(value == null ? "" : value.trim());
    }

    /** 站点标识脱敏：去掉 ? 和 # 之后的部分（查询串、片段里常带令牌）与地址里的账号信息，最多 120 字符；空的返回 null */
    public static String sanitizeSiteKey(String raw) {
        if (raw == null) return null;
        String key = raw.trim();
        if (SCHEME.matcher(key).matches()) key = key.substring(key.indexOf("://") + 3);
        int cut = key.length();
        for (char marker : new char[]{'?', '#'}) {
            int at = key.indexOf(marker);
            if (at >= 0 && at < cut) cut = at;
        }
        key = key.substring(0, cut);
        int authorityEnd = key.indexOf('/');
        int userInfo = authorityEnd < 0 ? key.indexOf('@') : key.substring(0, authorityEnd).indexOf('@');
        if (userInfo >= 0) key = key.substring(userInfo + 1);
        key = key.trim();
        if (key.length() > SITE_KEY_LIMIT) key = key.substring(0, SITE_KEY_LIMIT);
        return key.isEmpty() ? null : key;
    }

    /** 本地引用只留相对名字：绝对路径、盘符、协议地址一律降成文件名；剩下的名字里还有冒号的拒绝；最多 160 字符 */
    static String sanitizeSourceRef(String raw) {
        if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("sourceRef 不能为空");
        String ref = raw.trim();
        if (ref.startsWith("/") || ref.startsWith("\\") || DRIVE.matcher(ref).matches() || SCHEME.matcher(ref).matches()) {
            int slash = Math.max(ref.lastIndexOf('/'), ref.lastIndexOf('\\'));
            ref = slash < 0 ? "" : ref.substring(slash + 1);
        }
        if (ref.isEmpty() || ref.indexOf(':') >= 0 || ref.equals(".") || ref.equals(".."))
            throw new IllegalArgumentException("sourceRef 不能是绝对路径或带盘符/协议的地址");
        return ref.length() > SOURCE_REF_LIMIT ? ref.substring(0, SOURCE_REF_LIMIT) : ref;
    }

    private static String required(String value, String name) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(name + " 不能为空");
        return value.trim();
    }

    static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    public String getNodeId() { return nodeId; }
    public Kind getKind() { return kind; }
    /** 没有站点信息时为 null */
    public String getSiteKey() { return siteKey; }
    public String getTicketDigest() { return ticketDigest; }
    public String getFieldPath() { return fieldPath; }
    /** 只记存在性、没有可比对的值时为 null */
    public String getValueDigest() { return valueDigest; }
    public String getSourceHash() { return sourceHash; }
    public String getSourceRef() { return sourceRef; }
    public long getCapturedAt() { return capturedAt; }
    public Status getStatus() { return status; }
    public long getRowCount() { return rowCount; }
    public boolean isTruncated() { return truncated; }
    /** 业务回执的结论（{@code BusinessTruthReceipt.Status.name()}）；没有回执时为 null */
    public String getTruthStatus() { return truthStatus; }
    public List<String> getCitedNodeIds() { return citedNodeIds; }

    /** 键名固定；没有的值（siteKey、valueDigest、truthStatus）整个键都不写，同一节点每次输出相同 */
    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("nodeId", nodeId);
        o.addProperty("kind", kind.name());
        if (siteKey != null) o.addProperty("siteKey", siteKey);
        o.addProperty("ticketDigest", ticketDigest);
        o.addProperty("fieldPath", fieldPath);
        if (valueDigest != null) o.addProperty("valueDigest", valueDigest);
        o.addProperty("sourceHash", sourceHash);
        o.addProperty("sourceRef", sourceRef);
        o.addProperty("capturedAt", capturedAt);
        o.addProperty("status", status.name());
        o.addProperty("rowCount", rowCount);
        o.addProperty("truncated", truncated);
        if (truthStatus != null) o.addProperty("truthStatus", truthStatus);
        JsonArray cited = new JsonArray();
        for (String id : citedNodeIds) cited.add(id);
        o.add("citedNodeIds", cited);
        return o;
    }

    /** 全部内容的 JSON 文本：图用它判断「同一个节点号、内容是否相同」 */
    public String contentKey() { return toJson().toString(); }

    @Override public boolean equals(Object other) { return other instanceof EvidenceNode && ((EvidenceNode) other).nodeId.equals(nodeId); }
    @Override public int hashCode() { return nodeId.hashCode(); }
    @Override public String toString() { return kind + ":" + nodeId; }

    public static final class Builder {
        private String nodeId, siteKey, ticketDigest, fieldPath, valueDigest, sourceHash, sourceRef, truthStatus;
        private Kind kind = Kind.SITE_OBSERVATION;
        private Status status = Status.unknown;
        private long capturedAt, rowCount;
        private boolean truncated;
        private final List<String> citedNodeIds = new ArrayList<String>();

        public Builder nodeId(String value) { nodeId = value; return this; }
        public Builder kind(Kind value) { kind = value; return this; }
        public Builder siteKey(String value) { siteKey = value; return this; }
        public Builder ticketDigest(String value) { ticketDigest = value; return this; }
        public Builder fieldPath(String value) { fieldPath = value; return this; }
        public Builder valueDigest(String value) { valueDigest = value; return this; }
        public Builder sourceHash(String value) { sourceHash = value; return this; }
        public Builder sourceRef(String value) { sourceRef = value; return this; }
        public Builder capturedAt(long value) { capturedAt = value; return this; }
        public Builder status(Status value) { status = value; return this; }
        public Builder rowCount(long value) { rowCount = value; return this; }
        public Builder truncated(boolean value) { truncated = value; return this; }
        public Builder truthStatus(String value) { truthStatus = value; return this; }
        /** 引用的证据节点号（只有 CLAIM 节点可以用；重复的只留一个） */
        public Builder cite(String... nodeIds) {
            if (nodeIds != null) for (String id : nodeIds) if (id != null) citedNodeIds.add(id);
            return this;
        }
        public EvidenceNode build() { return new EvidenceNode(this); }
    }
}
