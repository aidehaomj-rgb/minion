package com.minion.core.evidence;

import com.minion.core.agent.ChildArtifactManifest;
import com.minion.core.tools.browser.BusinessTruthReceipt;

/**
 * 把既有的成果清单和业务回执映射成证据节点（只读适配：不改原对象，也不改它们的 JSON 键）。
 * 映射出来的节点只含摘要、哈希与引用；传入的字段值只用来算哈希，算完即弃。
 */
public final class EvidenceGraphs {
    private EvidenceGraphs() { }

    /** 文件或子任务成果 → ARTIFACT 节点。sourceHash 取清单里的文件哈希；ticketDigest 取 queryDigest，
     *  清单没有查询摘要时用「文件哈希」算出的固定占位摘要（同一个文件每次相同）。没有可比对的字段值，valueDigest 为 null */
    public static EvidenceNode fromArtifact(ChildArtifactManifest m) {
        if (m == null) throw new IllegalArgumentException("成果清单不能为空");
        if (m.sha256 == null || m.sha256.trim().isEmpty())
            throw new IllegalArgumentException("成果清单缺少文件哈希 sha256，不能作为证据");
        String sha = m.sha256.trim();
        String kind = m.kind == null || m.kind.trim().isEmpty() ? "unknown" : m.kind.trim();
        String ticket = m.queryDigest == null || m.queryDigest.trim().isEmpty()
                ? EvidenceNode.digestValue("artifact-without-query:" + sha) : m.queryDigest.trim();
        EvidenceNode.Status status = m.truncated || "partial".equals(m.status) ? EvidenceNode.Status.partial
                : "complete".equals(m.status) ? EvidenceNode.Status.complete : EvidenceNode.Status.unknown;
        return new EvidenceNode.Builder()
                .nodeId("artifact:" + kind + ":" + sha)
                .kind(EvidenceNode.Kind.ARTIFACT)
                .siteKey(firstNonEmpty(m.siteId, m.sourceLabel))
                .ticketDigest(ticket)
                .fieldPath("artifact:" + kind)
                .sourceHash(sha)
                .sourceRef(artifactRef(m.artifactPath))
                .capturedAt(m.createdAt)
                .status(status)
                .rowCount(m.rowCount)
                .truncated(m.truncated)
                .build();
    }

    /** 业务回执 → SITE_OBSERVATION 节点。sourceHash 是回执按固定键序拼接后的 SHA-256；ticketDigest 是 businessId
     *  （没有则 requestId）的摘要；valueToHashOrNull 非空时算出 valueDigest，原值不保留。
     *  节点号由回执哈希和字段路径组成：同一份回执的每个字段各是一个节点 */
    public static EvidenceNode fromBusinessReceipt(BusinessTruthReceipt r, String fieldPath, String valueToHashOrNull) {
        if (r == null) throw new IllegalArgumentException("业务回执不能为空");
        if (fieldPath == null || fieldPath.trim().isEmpty()) throw new IllegalArgumentException("fieldPath 不能为空");
        String sourceHash = EvidenceNode.sha256Hex(canonical(r));
        String ticket = firstNonEmpty(r.businessId, r.requestId);
        EvidenceNode.Status status = r.isSuccess() ? EvidenceNode.Status.complete
                : r.truthStatus == BusinessTruthReceipt.Status.unknown ? EvidenceNode.Status.unknown : EvidenceNode.Status.partial;
        return new EvidenceNode.Builder()
                .nodeId("receipt:" + sourceHash + ":" + fieldPath.trim())
                .kind(EvidenceNode.Kind.SITE_OBSERVATION)
                .ticketDigest(ticket == null ? EvidenceNode.digestValue("receipt-without-ticket:" + sourceHash)
                        : EvidenceNode.digestValue(ticket))
                .fieldPath(fieldPath)
                .valueDigest(valueToHashOrNull == null || valueToHashOrNull.trim().isEmpty() ? null
                        : EvidenceNode.digestValue(valueToHashOrNull))
                .sourceHash(sourceHash)
                .sourceRef("business-truth-receipt")
                .capturedAt(r.capturedAt)
                .status(status)
                .truthStatus(r.truthStatus.name())
                .build();
    }

    /** 回执的规范化文本：键序固定，每个值带长度，值里出现分隔符也不会让两份不同的回执得到同一个哈希 */
    private static String canonical(BusinessTruthReceipt r) {
        StringBuilder text = new StringBuilder();
        for (String value : new String[]{String.valueOf(r.confirmed), r.truthStatus.name(), r.actionId, r.targetId, r.action,
                r.requestId, r.businessId, String.valueOf(r.httpStatus), r.serverState, r.degradeReason, String.valueOf(r.capturedAt)}) {
            String safe = value == null ? "" : value;
            text.append(safe.length()).append(':').append(safe).append('|');
        }
        return text.toString();
    }

    /** 成果文件只留文件名；取不出来（没有路径、路径非法、只剩盘符之类）时统一记 artifact */
    private static String artifactRef(String artifactPath) {
        try {
            String name = artifactPath == null || artifactPath.trim().isEmpty() ? null
                    : java.nio.file.Paths.get(artifactPath.trim().replace('\\', '/')).getFileName().toString();
            return EvidenceNode.sanitizeSourceRef(name);
        } catch (RuntimeException unusable) {
            return "artifact";
        }
    }

    private static String firstNonEmpty(String first, String second) {
        if (first != null && !first.trim().isEmpty()) return first;
        return second != null && !second.trim().isEmpty() ? second : null;
    }
}
