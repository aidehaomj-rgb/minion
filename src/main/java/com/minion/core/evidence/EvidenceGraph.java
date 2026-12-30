package com.minion.core.evidence;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 证据图的内存快照收集器：节点按节点号唯一保存，提供结论核验与冲突检测。
 * 只存 {@link EvidenceNode}（摘要与引用），线程安全；导出见 {@link EvidenceExport}。
 *
 * <p>核验口径：结论引用的证据必须全部在图里、全部 complete、未截断、业务回执不是「未确认 / 未知」，且没有同票同字段的跨来源冲突，
 * 才算 verified。缺证据、悬空引用、冲突、部分失败一律不通过；冲突时把各来源的值哈希并列列出，不替用户挑一个值。
 */
public final class EvidenceGraph {
    public static final int MAX_NODES = 500;

    public enum VerificationStatus { VERIFIED, PARTIAL, CONFLICTED, UNVERIFIED_NO_EVIDENCE, UNKNOWN_EVIDENCE }

    private final LinkedHashMap<String, EvidenceNode> nodes = new LinkedHashMap<String, EvidenceNode>();

    /** 加入一个节点。同一个节点号、内容相同：忽略并返回 false；内容不同：拒绝（抛异常），不静默覆盖。
     *  图满（{@link #MAX_NODES}）时同样拒绝新增并说明原因，不丢已有证据。 */
    public synchronized boolean add(EvidenceNode node) {
        if (node == null) throw new IllegalArgumentException("节点不能为空");
        EvidenceNode existing = nodes.get(node.getNodeId());
        if (existing != null) {
            if (existing.contentKey().equals(node.contentKey())) return false;
            throw new IllegalArgumentException("节点号已存在且内容不同，拒绝覆盖: " + node.getNodeId());
        }
        if (nodes.size() >= MAX_NODES)
            throw new IllegalArgumentException("证据图已满（" + MAX_NODES + " 个节点），拒绝新增节点: " + node.getNodeId());
        nodes.put(node.getNodeId(), node);
        return true;
    }

    public synchronized int size() { return nodes.size(); }

    public synchronized EvidenceNode get(String nodeId) { return nodeId == null ? null : nodes.get(nodeId); }

    /** 全部节点的不可变副本（加入顺序） */
    public synchronized List<EvidenceNode> nodesSnapshot() {
        return Collections.unmodifiableList(new ArrayList<EvidenceNode>(nodes.values()));
    }

    /** 核验一个 CLAIM 节点。节点号不在图里：UNKNOWN_EVIDENCE；在图里但不是 CLAIM：参数错误。 */
    public synchronized ClaimVerification verifyClaim(String claimNodeId) {
        EvidenceNode claim = get(claimNodeId);
        if (claim == null) {
            return new ClaimVerification(String.valueOf(claimNodeId), false, VerificationStatus.UNKNOWN_EVIDENCE,
                    Collections.singletonList("图里没有这个结论节点"), Collections.<String>emptyList());
        }
        if (claim.getKind() != EvidenceNode.Kind.CLAIM)
            throw new IllegalArgumentException("节点 " + claimNodeId + " 不是 CLAIM，不能核验");

        List<String> reasons = new ArrayList<String>();
        List<EvidenceNode> evidence = new ArrayList<EvidenceNode>();
        List<String> missing = new ArrayList<String>();
        for (String id : claim.getCitedNodeIds()) {
            EvidenceNode cited = nodes.get(id);
            if (cited == null) missing.add(id);
            else if (cited.getKind() != EvidenceNode.Kind.CLAIM) evidence.add(cited);
        }
        List<String> citedCopy = Collections.unmodifiableList(new ArrayList<String>(claim.getCitedNodeIds()));
        if (!missing.isEmpty()) {
            reasons.add("引用的证据节点不在图里: " + String.join(", ", missing));
            return new ClaimVerification(claimNodeId, false, VerificationStatus.UNVERIFIED_NO_EVIDENCE, reasons, citedCopy);
        }
        if (evidence.isEmpty()) {
            reasons.add(claim.getCitedNodeIds().isEmpty() ? "结论未引用任何证据节点" : "结论引用的都是其它结论，没有直接证据");
            return new ClaimVerification(claimNodeId, false, VerificationStatus.UNVERIFIED_NO_EVIDENCE, reasons, citedCopy);
        }

        List<EvidenceConflict> conflicts = conflictsWithin(evidence);
        if (!conflicts.isEmpty()) {
            for (EvidenceConflict conflict : conflicts) {
                StringBuilder party = new StringBuilder();
                for (EvidenceConflict.Member member : conflict.getMembers()) {
                    if (party.length() > 0) party.append("；");
                    party.append(member.getNodeId()).append("（值 ").append(member.getValueDigest()).append("，来源 ")
                            .append(member.getSourceHash()).append("）");
                }
                reasons.add("同票号同字段 " + conflict.getFieldPath() + " 的证据相互冲突: " + party);
            }
            reasons.add("需要人工核对，没有替你选用其中任何一个值");
            return new ClaimVerification(claimNodeId, false, VerificationStatus.CONFLICTED, reasons, citedCopy);
        }

        List<String> weak = new ArrayList<String>();
        for (EvidenceNode node : evidence) {
            String truth = node.getTruthStatus();
            if (node.getStatus() == EvidenceNode.Status.partial) weak.add(node.getNodeId() + "（status=partial）");
            else if (node.isTruncated()) weak.add(node.getNodeId() + "（truncated=true）");
            else if (node.getStatus() == EvidenceNode.Status.unknown) weak.add(node.getNodeId() + "（status=unknown）");
            else if ("businessUnconfirmed".equals(truth) || "unknown".equals(truth)) weak.add(node.getNodeId() + "（truthStatus=" + truth + "）");
        }
        if (!weak.isEmpty()) {
            reasons.add("存在部分失败/截断证据，不能当作完整核验通过: " + String.join(", ", weak));
            return new ClaimVerification(claimNodeId, false, VerificationStatus.PARTIAL, reasons, citedCopy);
        }
        return new ClaimVerification(claimNodeId, true, VerificationStatus.VERIFIED, reasons, citedCopy);
    }

    /** 全图冲突：同票号同字段下，来自不同来源（sourceHash 不同）的证据出现了两个以上的值哈希 */
    public synchronized List<EvidenceConflict> findConflicts() {
        return Collections.unmodifiableList(conflictsWithin(new ArrayList<EvidenceNode>(nodes.values())));
    }

    private static List<EvidenceConflict> conflictsWithin(List<EvidenceNode> candidates) {
        Map<String, List<EvidenceNode>> groups = new LinkedHashMap<String, List<EvidenceNode>>();
        for (EvidenceNode node : candidates) {
            if (node.getKind() == EvidenceNode.Kind.CLAIM || node.getValueDigest() == null) continue;
            String key = node.getTicketDigest() + "\n" + node.getFieldPath();
            List<EvidenceNode> group = groups.get(key);
            if (group == null) { group = new ArrayList<EvidenceNode>(); groups.put(key, group); }
            group.add(node);
        }
        List<EvidenceConflict> found = new ArrayList<EvidenceConflict>();
        for (List<EvidenceNode> group : groups.values()) {
            TreeSet<String> values = new TreeSet<String>(), sources = new TreeSet<String>();
            for (EvidenceNode node : group) { values.add(node.getValueDigest()); sources.add(node.getSourceHash()); }
            if (values.size() < 2 || sources.size() < 2) continue;
            List<EvidenceNode> sorted = new ArrayList<EvidenceNode>(group);
            Collections.sort(sorted, (left, right) -> left.getNodeId().compareTo(right.getNodeId()));
            List<EvidenceConflict.Member> members = new ArrayList<EvidenceConflict.Member>();
            for (EvidenceNode node : sorted)
                members.add(new EvidenceConflict.Member(node.getNodeId(), node.getValueDigest(), node.getSourceHash()));
            found.add(new EvidenceConflict(sorted.get(0).getTicketDigest(), sorted.get(0).getFieldPath(), members));
        }
        Collections.sort(found, (left, right) -> {
            int byTicket = left.getTicketDigest().compareTo(right.getTicketDigest());
            return byTicket != 0 ? byTicket : left.getFieldPath().compareTo(right.getFieldPath());
        });
        return found;
    }

    /** 结论核验结果 */
    public static final class ClaimVerification {
        private final String claimNodeId;
        private final boolean verified;
        private final VerificationStatus status;
        private final List<String> reasons;
        private final List<String> citedNodeIds;

        ClaimVerification(String claimNodeId, boolean verified, VerificationStatus status, List<String> reasons, List<String> citedNodeIds) {
            this.claimNodeId = claimNodeId;
            this.verified = verified;
            this.status = status;
            this.reasons = Collections.unmodifiableList(new ArrayList<String>(reasons));
            this.citedNodeIds = citedNodeIds;
        }

        public String getClaimNodeId() { return claimNodeId; }
        public boolean isVerified() { return verified; }
        public VerificationStatus getStatus() { return status; }
        public List<String> getReasons() { return reasons; }
        public List<String> getCitedNodeIds() { return citedNodeIds; }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("claimNodeId", claimNodeId);
            o.addProperty("verified", verified);
            o.addProperty("status", status.name());
            JsonArray why = new JsonArray();
            for (String reason : reasons) why.add(reason);
            o.add("reasons", why);
            JsonArray cited = new JsonArray();
            for (String id : citedNodeIds) cited.add(id);
            o.add("citedNodeIds", cited);
            return o;
        }
    }

    /** 一组同票号同字段的冲突证据：各来源的值哈希与来源哈希并列保留，不合并成一个值 */
    public static final class EvidenceConflict {
        private final String ticketDigest;
        private final String fieldPath;
        private final List<Member> members;

        EvidenceConflict(String ticketDigest, String fieldPath, List<Member> members) {
            this.ticketDigest = ticketDigest;
            this.fieldPath = fieldPath;
            this.members = Collections.unmodifiableList(new ArrayList<Member>(members));
        }

        public String getTicketDigest() { return ticketDigest; }
        public String getFieldPath() { return fieldPath; }
        /** 按节点号排序 */
        public List<Member> getMembers() { return members; }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("ticketDigest", ticketDigest);
            o.addProperty("fieldPath", fieldPath);
            JsonArray array = new JsonArray();
            for (Member member : members) array.add(member.toJson());
            o.add("nodes", array);
            return o;
        }

        public static final class Member {
            private final String nodeId, valueDigest, sourceHash;

            Member(String nodeId, String valueDigest, String sourceHash) {
                this.nodeId = nodeId;
                this.valueDigest = valueDigest;
                this.sourceHash = sourceHash;
            }

            public String getNodeId() { return nodeId; }
            public String getValueDigest() { return valueDigest; }
            public String getSourceHash() { return sourceHash; }

            JsonObject toJson() {
                JsonObject o = new JsonObject();
                o.addProperty("nodeId", nodeId);
                o.addProperty("valueDigest", valueDigest);
                o.addProperty("sourceHash", sourceHash);
                return o;
            }
        }
    }
}
