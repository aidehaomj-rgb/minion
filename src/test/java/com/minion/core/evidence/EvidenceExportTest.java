package com.minion.core.evidence;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 组合 2 第一批：证据图 JSON 摘要导出、开关与原子写 */
public class EvidenceExportTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Config config;
    private Path out;

    @Before public void setUp() throws Exception {
        config = Config.load(tmp.newFolder("cfg").toPath());
        out = tmp.getRoot().toPath().resolve("evidence-out");
    }

    private static EvidenceNode observation(String id, String value, String site, String sourceHash) {
        return new EvidenceNode.Builder().nodeId(id).siteKey(site).ticketDigest(EvidenceNode.digestValue("ticket-1"))
                .fieldPath("originCountry").valueDigest(value).sourceHash(sourceHash).sourceRef("page.html")
                .capturedAt(10L).status(EvidenceNode.Status.complete).build();
    }

    private static EvidenceGraph twoSiteGraph() {
        String value = EvidenceNode.digestValue("CN");
        EvidenceGraph graph = new EvidenceGraph();
        graph.add(observation("o-b", value, "b.example", "s2"));
        graph.add(new EvidenceNode.Builder().nodeId("c1").kind(EvidenceNode.Kind.CLAIM).ticketDigest(EvidenceNode.digestValue("ticket-1"))
                .fieldPath("conclusion").sourceHash("claim-src").sourceRef("conclusion.md").cite("o-a", "o-b").build());
        graph.add(observation("o-a", value, "a.example", "s1"));
        return graph;
    }

    @Test public void withTheSwitchOffNothingIsWrittenAndNoDirectoryIsCreated() throws Exception {
        config.set("evidence.graph.enabled", "false");

        assertNull(EvidenceExport.exportIfEnabled(config, out, twoSiteGraph(), "run1"));
        assertFalse("开关关闭时不建目录", Files.exists(out));

        assertNull("没有配置对象同样不写", EvidenceExport.exportIfEnabled(null, out, twoSiteGraph(), "run1"));
        assertFalse(Files.exists(out));
    }

    @Test public void theSwitchIsOnByDefaultAndWritesReadableJsonWithoutLeavingTempFiles() throws Exception {
        assertTrue(config.evidenceGraphEnabled());

        Path file = EvidenceExport.exportIfEnabled(config, out, twoSiteGraph(), "run1", 77L);

        assertEquals(out.toAbsolutePath().normalize().resolve("evidence-graph-run1.json"), file);
        byte[] bytes = Files.readAllBytes(file);
        assertEquals("UTF-8 无 BOM", '{', bytes[0]);
        JsonObject json = new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("minion-evidence-graph-v1", json.get("format").getAsString());
        assertEquals("digests_and_refs_only_no_bodies", json.get("scope").getAsString());
        assertEquals(77L, json.get("exportedAt").getAsLong());
        assertEquals(3, json.get("nodeCount").getAsInt());
        assertEquals(0, json.get("conflictCount").getAsInt());
        assertEquals(0, json.getAsJsonArray("conflicts").size());
        assertEquals("[format, scope, exportedAt, nodeCount, conflictCount, conflicts, claims, nodes]", json.keySet().toString());
        assertEquals(1, json.getAsJsonArray("claims").size());
        JsonObject claim = json.getAsJsonArray("claims").get(0).getAsJsonObject();
        assertEquals("c1", claim.get("claimNodeId").getAsString());
        assertTrue(claim.get("verified").getAsBoolean());
        assertEquals("VERIFIED", claim.get("status").getAsString());
        assertEquals("[c1, o-a, o-b]", nodes(json).toString());

        List<String> left = new ArrayList<String>();
        for (Path p : Files.newDirectoryStream(out)) left.add(p.getFileName().toString());
        assertEquals("同目录不留 .tmp", java.util.Collections.singletonList("evidence-graph-run1.json"), left);
    }

    @Test public void theSameGraphExportsToIdenticalBytesEveryTime() throws Exception {
        String first = EvidenceExport.toJson(twoSiteGraph(), 5L).toString();
        assertEquals(first, EvidenceExport.toJson(twoSiteGraph(), 5L).toString());
        assertTrue("冲突组按票号与字段排序", EvidenceExport.toJson(conflictGraph(), 5L).toString()
                .equals(EvidenceExport.toJson(reverse(conflictGraph()), 5L).toString()));

        Path one = EvidenceExport.exportIfEnabled(config, out, twoSiteGraph(), "same", 5L);
        byte[] bytes = Files.readAllBytes(one);
        Path two = EvidenceExport.exportIfEnabled(config, out, reverse(twoSiteGraph()), "same", 5L);
        assertArrayEquals(bytes, Files.readAllBytes(two));
        assertEquals("再次导出覆盖同名文件而不是另存", one, two);
        assertEquals(first, new String(Files.readAllBytes(two), StandardCharsets.UTF_8));
    }

    @Test public void conflictsAndUnverifiedClaimsAppearInTheExport() {
        JsonObject json = EvidenceExport.toJson(conflictGraph(), 5L);

        assertEquals(1, json.get("conflictCount").getAsInt());
        JsonObject conflict = json.getAsJsonArray("conflicts").get(0).getAsJsonObject();
        assertEquals("[o-a, o-b]", members(conflict).toString());
        assertEquals(EvidenceNode.digestValue("CN"), conflict.getAsJsonArray("nodes").get(0).getAsJsonObject().get("valueDigest").getAsString());
        assertEquals(EvidenceNode.digestValue("VN"), conflict.getAsJsonArray("nodes").get(1).getAsJsonObject().get("valueDigest").getAsString());
        assertEquals("s1", conflict.getAsJsonArray("nodes").get(0).getAsJsonObject().get("sourceHash").getAsString());
        assertEquals("s2", conflict.getAsJsonArray("nodes").get(1).getAsJsonObject().get("sourceHash").getAsString());
        JsonObject claim = json.getAsJsonArray("claims").get(0).getAsJsonObject();
        assertFalse(claim.get("verified").getAsBoolean());
        assertEquals("CONFLICTED", claim.get("status").getAsString());
        assertEquals("引用按结论自己的顺序保留", "[o-b, o-a]", cited(claim).toString());
    }

    @Test public void theFileLabelCannotCarryPathSeparatorsOrOddCharacters() throws Exception {
        Path file = EvidenceExport.exportIfEnabled(config, out, twoSiteGraph(), "..\\..\\/evil 名字*", 1L);

        assertEquals("evidence-graph-....evil.json", file.getFileName().toString());
        assertEquals(out.toAbsolutePath().normalize(), file.getParent());
        assertEquals("evidence-graph-export.json", EvidenceExport.exportIfEnabled(config, out, twoSiteGraph(), "名字", 1L).getFileName().toString());
        assertEquals("evidence-graph-export.json", EvidenceExport.exportIfEnabled(config, out, twoSiteGraph(), null, 1L).getFileName().toString());
        assertEquals(64, EvidenceExport.sanitizeLabel(repeat('x', 100)).length());

        Path outside = tmp.getRoot().toPath().resolve("evidence-graph-....evil.json");
        assertFalse("不能写到输出目录之外", Files.exists(outside));
    }

    @Test public void badArgumentsAreReportedInsteadOfWritingSomething() throws Exception {
        try { EvidenceExport.exportIfEnabled(config, null, twoSiteGraph(), "x"); fail("没有输出目录"); }
        catch (IllegalArgumentException expected) { }
        try { EvidenceExport.exportIfEnabled(config, out, null, "x"); fail("没有证据图"); }
        catch (IllegalArgumentException expected) { }
        try { EvidenceExport.toJson(null); fail("没有证据图"); }
        catch (IllegalArgumentException expected) { }
        assertFalse(Files.exists(out));
        assertTrue("空图也能导出", EvidenceExport.toJson(new EvidenceGraph(), 1L).getAsJsonArray("nodes").size() == 0);
    }

    private static EvidenceGraph conflictGraph() {
        EvidenceGraph graph = new EvidenceGraph();
        graph.add(observation("o-a", EvidenceNode.digestValue("CN"), "a.example", "s1"));
        graph.add(observation("o-b", EvidenceNode.digestValue("VN"), "b.example", "s2"));
        graph.add(new EvidenceNode.Builder().nodeId("c1").kind(EvidenceNode.Kind.CLAIM).ticketDigest(EvidenceNode.digestValue("ticket-1"))
                .fieldPath("originCountry").sourceHash("claim-src").sourceRef("conclusion.md").cite("o-b", "o-a").build());
        return graph;
    }

    /** 把一个图的全部节点按相反顺序放进新图：导出不能依赖加入顺序 */
    private static EvidenceGraph reverse(EvidenceGraph graph) {
        List<EvidenceNode> nodes = new ArrayList<EvidenceNode>(graph.nodesSnapshot());
        java.util.Collections.reverse(nodes);
        EvidenceGraph reversed = new EvidenceGraph();
        for (EvidenceNode node : nodes) reversed.add(node);
        return reversed;
    }

    private static List<String> nodes(JsonObject json) {
        List<String> ids = new ArrayList<String>();
        for (com.google.gson.JsonElement e : json.getAsJsonArray("nodes")) ids.add(e.getAsJsonObject().get("nodeId").getAsString());
        return ids;
    }

    private static List<String> members(JsonObject conflict) {
        List<String> ids = new ArrayList<String>();
        for (com.google.gson.JsonElement e : conflict.getAsJsonArray("nodes")) ids.add(e.getAsJsonObject().get("nodeId").getAsString());
        return ids;
    }

    private static List<String> cited(JsonObject claim) {
        List<String> ids = new ArrayList<String>();
        for (com.google.gson.JsonElement e : claim.getAsJsonArray("citedNodeIds")) ids.add(e.getAsString());
        return ids;
    }

    @Test public void ioFailuresSurfaceAsIOExceptions() throws Exception {
        Path fileAsDir = tmp.newFile("blocker").toPath();
        try { EvidenceExport.exportIfEnabled(config, fileAsDir, twoSiteGraph(), "x", 1L); fail("目录位置被文件占着"); }
        catch (IOException expected) { }
        for (Path p : Files.newDirectoryStream(fileAsDir.getParent())) assertFalse("失败后不留临时文件: " + p, p.getFileName().toString().endsWith(".tmp"));
    }

    private static String repeat(char c, int times) {
        char[] chars = new char[times];
        java.util.Arrays.fill(chars, c);
        return new String(chars);
    }

}
