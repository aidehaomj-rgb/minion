package com.minion.core.evidence;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.config.Config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 证据图的本地 JSON 摘要导出。导出内容只有哈希、计数与引用（{@code scope} 写明 no bodies），
 * 受开关 {@code evidence.graph.enabled} 控制：关闭时不写任何文件、不建目录。
 * 所有列表按节点号 / 字段排序，同一个图在同一个 exportedAt 下导出的字节完全相同。
 */
public final class EvidenceExport {
    public static final String FORMAT = "minion-evidence-graph-v1";
    public static final String SCOPE = "digests_and_refs_only_no_bodies";
    private static final String FILE_PREFIX = "evidence-graph-";
    private static final String FILE_SUFFIX = ".json";
    private static final int LABEL_LIMIT = 64;

    private EvidenceExport() { }

    /** exportedAt 取当前时间 */
    public static JsonObject toJson(EvidenceGraph graph) { return toJson(graph, System.currentTimeMillis()); }

    /** exportedAt 由调用方给定：同一个图、同一个时间戳，输出逐字节相同 */
    public static JsonObject toJson(EvidenceGraph graph, long exportedAt) {
        if (graph == null) throw new IllegalArgumentException("证据图不能为空");
        List<EvidenceNode> nodes = new ArrayList<EvidenceNode>(graph.nodesSnapshot());
        Collections.sort(nodes, byNodeId());
        List<EvidenceGraph.EvidenceConflict> conflicts = new ArrayList<EvidenceGraph.EvidenceConflict>(graph.findConflicts());

        JsonObject o = new JsonObject();
        o.addProperty("format", FORMAT);
        o.addProperty("scope", SCOPE);
        o.addProperty("exportedAt", exportedAt);
        o.addProperty("nodeCount", nodes.size());
        o.addProperty("conflictCount", conflicts.size());
        JsonArray conflictArray = new JsonArray();
        for (EvidenceGraph.EvidenceConflict conflict : conflicts) conflictArray.add(conflict.toJson());
        o.add("conflicts", conflictArray);
        JsonArray claims = new JsonArray();
        for (EvidenceNode node : nodes)
            if (node.getKind() == EvidenceNode.Kind.CLAIM) claims.add(graph.verifyClaim(node.getNodeId()).toJson());
        o.add("claims", claims);
        JsonArray nodeArray = new JsonArray();
        for (EvidenceNode node : nodes) nodeArray.add(node.toJson());
        o.add("nodes", nodeArray);
        return o;
    }

    /** exportedAt 取当前时间 */
    public static Path exportIfEnabled(Config config, Path outputDir, EvidenceGraph graph, String fileLabel) throws IOException {
        return exportIfEnabled(config, outputDir, graph, fileLabel, System.currentTimeMillis());
    }

    /** 开关关闭（或没有配置）时返回 null，目录和文件都不产生；打开时原子写出 evidence-graph-&lt;label&gt;.json（UTF-8 无 BOM），
     *  返回文件的绝对路径。fileLabel 只保留字母、数字、点、下划线和连字符 */
    public static Path exportIfEnabled(Config config, Path outputDir, EvidenceGraph graph, String fileLabel, long exportedAt)
            throws IOException {
        if (config == null || !config.evidenceGraphEnabled()) return null;
        if (outputDir == null) throw new IllegalArgumentException("输出目录不能为空");
        byte[] body = toJson(graph, exportedAt).toString().getBytes(StandardCharsets.UTF_8);
        Path dir = outputDir.toAbsolutePath().normalize();
        Files.createDirectories(dir);
        Path target = dir.resolve(FILE_PREFIX + sanitizeLabel(fileLabel) + FILE_SUFFIX);
        Path temp = Files.createTempFile(dir, FILE_PREFIX, ".tmp");
        try {
            Files.write(temp, body);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException noAtomicMove) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        return target;
    }

    static String sanitizeLabel(String label) {
        String kept = label == null ? "" : label.replaceAll("[^A-Za-z0-9._-]", "");
        if (kept.isEmpty()) return "export";
        return kept.length() > LABEL_LIMIT ? kept.substring(0, LABEL_LIMIT) : kept;
    }

    private static Comparator<EvidenceNode> byNodeId() {
        return (left, right) -> left.getNodeId().compareTo(right.getNodeId());
    }
}
