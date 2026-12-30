package com.minion.core.evidence;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 组合 2 第一批：证据图的结论核验、冲突检测、节点去重与上限 */
public class EvidenceGraphTest {
    private static final String TICKET = EvidenceNode.digestValue("ticket-1");

    private static EvidenceNode observation(String id, String site, String value, String sourceHash) {
        return observation(id, site, value, sourceHash, EvidenceNode.Status.complete);
    }

    private static EvidenceNode observation(String id, String site, String value, String sourceHash, EvidenceNode.Status status) {
        return observationBuilder(id, site, value, sourceHash, status).build();
    }

    private static EvidenceNode.Builder observationBuilder(String id, String site, String value, String sourceHash,
                                                           EvidenceNode.Status status) {
        return new EvidenceNode.Builder().nodeId(id).kind(EvidenceNode.Kind.SITE_OBSERVATION).siteKey(site)
                .ticketDigest(TICKET).fieldPath("originCountry").valueDigest(value).sourceHash(sourceHash)
                .sourceRef("page-" + id + ".html").capturedAt(1000L).status(status);
    }

    private static EvidenceNode claim(String id, String... cited) {
        return new EvidenceNode.Builder().nodeId(id).kind(EvidenceNode.Kind.CLAIM).ticketDigest(TICKET)
                .fieldPath("originCountry").sourceHash("claim-source-" + id).sourceRef("conclusion.md")
                .cite(cited).build();
    }

    private static EvidenceGraph graphWith(EvidenceNode... nodes) {
        EvidenceGraph graph = new EvidenceGraph();
        for (EvidenceNode node : nodes) graph.add(node);
        return graph;
    }

    @Test public void aClaimWithoutCitationsIsNeverVerified() {
        EvidenceGraph.ClaimVerification result = graphWith(claim("c1"), observation("o1", "a.example", "CN", "s1"))
                .verifyClaim("c1");

        assertFalse(result.isVerified());
        assertEquals(EvidenceGraph.VerificationStatus.UNVERIFIED_NO_EVIDENCE, result.getStatus());
        assertTrue(result.getReasons().toString(), result.getReasons().get(0).contains("未引用任何证据节点"));
    }

    @Test public void aClaimCitingANodeThatIsNotInTheGraphIsNotVerified() {
        EvidenceGraph.ClaimVerification result = graphWith(claim("c1", "o1", "missing-9"), observation("o1", "a.example", "CN", "s1"))
                .verifyClaim("c1");

        assertFalse(result.isVerified());
        assertEquals(EvidenceGraph.VerificationStatus.UNVERIFIED_NO_EVIDENCE, result.getStatus());
        assertTrue(result.getReasons().toString(), result.getReasons().get(0).contains("missing-9"));
        assertEquals(Arrays.asList("o1", "missing-9"), result.getCitedNodeIds());
    }

    @Test public void anUnknownClaimIdIsReportedAsSuchAndANonClaimNodeIsAUsageError() {
        EvidenceGraph graph = graphWith(claim("c1", "o1"), observation("o1", "a.example", "CN", "s1"));

        EvidenceGraph.ClaimVerification result = graph.verifyClaim("no-such-claim");
        assertFalse(result.isVerified());
        assertEquals(EvidenceGraph.VerificationStatus.UNKNOWN_EVIDENCE, result.getStatus());
        try { graph.verifyClaim("o1"); fail("不是 CLAIM 的节点不能核验"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("不是 CLAIM")); }
    }

    @Test public void completeUntruncatedConsistentEvidenceVerifiesTheClaim() {
        String value = EvidenceNode.digestValue(" CN ");

        EvidenceGraph.ClaimVerification result = graphWith(
                claim("c1", "o1", "o2"),
                observation("o1", "a.example", value, "s1"),
                observation("o2", "b.example", value, "s2")).verifyClaim("c1");

        assertTrue(result.getReasons().toString(), result.isVerified());
        assertEquals(EvidenceGraph.VerificationStatus.VERIFIED, result.getStatus());
        assertTrue(result.getReasons().isEmpty());
        assertEquals(EvidenceNode.digestValue("CN"), value);
        assertEquals(64, value.length());
    }

    @Test public void partialTruncatedOrUnconfirmedEvidenceIsNeverACompleteVerification() {
        String value = EvidenceNode.digestValue("CN");
        String[][] cases = {
                {"partial 状态", "partial", "false", "businessConfirmed"},
                {"被截断", "complete", "true", "businessConfirmed"},
                {"状态未知", "unknown", "false", "businessConfirmed"},
                {"业务未确认", "complete", "false", "businessUnconfirmed"},
                {"业务结论未知", "complete", "false", "unknown"},
        };
        for (String[] one : cases) {
            EvidenceNode.Builder weak = observationBuilder("o1", "a.example", value, "s1", EvidenceNode.Status.valueOf(one[1]))
                    .truncated(Boolean.parseBoolean(one[2])).truthStatus(one[3]);
            EvidenceGraph.ClaimVerification result = graphWith(claim("c1", "o1", "o2"), weak.build(),
                    observation("o2", "b.example", value, "s2")).verifyClaim("c1");

            assertFalse(one[0], result.isVerified());
            assertEquals(one[0], EvidenceGraph.VerificationStatus.PARTIAL, result.getStatus());
            assertTrue(one[0], result.getReasons().get(0).contains("部分失败"));
            assertEquals("证据引用要保留供查看", Arrays.asList("o1", "o2"), result.getCitedNodeIds());
        }
    }

    @Test public void theSameFieldWithDifferentValuesFromDifferentSitesIsAConflictKeptSideBySide() {
        String china = EvidenceNode.digestValue("CN"), vietnam = EvidenceNode.digestValue("VN");
        EvidenceGraph graph = graphWith(
                observation("o1", "a.example", china, "s1"), observation("o2", "b.example", vietnam, "s2"),
                claim("c1", "o1", "o2"));

        List<EvidenceGraph.EvidenceConflict> conflicts = graph.findConflicts();
        assertEquals(1, conflicts.size());
        assertEquals(TICKET, conflicts.get(0).getTicketDigest());
        assertEquals("originCountry", conflicts.get(0).getFieldPath());
        assertEquals(2, conflicts.get(0).getMembers().size());
        assertEquals("o1", conflicts.get(0).getMembers().get(0).getNodeId());
        assertEquals(china, conflicts.get(0).getMembers().get(0).getValueDigest());
        assertEquals("s1", conflicts.get(0).getMembers().get(0).getSourceHash());
        assertEquals("o2", conflicts.get(0).getMembers().get(1).getNodeId());
        assertEquals(vietnam, conflicts.get(0).getMembers().get(1).getValueDigest());
        assertEquals("s2", conflicts.get(0).getMembers().get(1).getSourceHash());

        JsonObject exported = EvidenceExport.toJson(graph, 5L).getAsJsonArray("conflicts").get(0).getAsJsonObject();
        assertEquals("[ticketDigest, fieldPath, nodes]", exported.keySet().toString());
        assertEquals("[nodeId, valueDigest, sourceHash]", exported.getAsJsonArray("nodes").get(0).getAsJsonObject().keySet().toString());
        String text = exported.toString();
        assertTrue(text.contains(china) && text.contains(vietnam) && text.contains("s1") && text.contains("s2"));

        EvidenceGraph.ClaimVerification result = graph.verifyClaim("c1");
        assertFalse(result.isVerified());
        assertEquals(EvidenceGraph.VerificationStatus.CONFLICTED, result.getStatus());
        assertTrue(result.getReasons().toString(), result.getReasons().get(0).contains("o1") && result.getReasons().get(0).contains("o2"));
        assertTrue(result.getReasons().toString(), result.getReasons().get(1).contains("人工核对"));
    }

    @Test public void theSameValueFromDifferentSitesIsNotAConflictAndNeitherIsAMissingValue() {
        String value = EvidenceNode.digestValue("CN");
        EvidenceGraph agreeing = graphWith(observation("o1", "a.example", value, "s1"),
                observation("o2", "b.example", value, "s2"));
        assertTrue(agreeing.findConflicts().isEmpty());
        assertTrue(graphWith(claim("c1", "o1", "o2"), observation("o1", "a.example", value, "s1"),
                observation("o2", "b.example", value, "s2")).verifyClaim("c1").isVerified());

        assertTrue("没有值哈希的节点不参与冲突判定",
                graphWith(observationBuilder("o3", "c.example", null, "s3", EvidenceNode.Status.complete).build(),
                        observationBuilder("o4", "d.example", null, "s4", EvidenceNode.Status.complete).build()).findConflicts().isEmpty());
        assertTrue("同票号不同字段不算冲突",
                graphWith(observation("o5", "a.example", value, "s5"),
                        observationBuilder("o6", "b.example", EvidenceNode.digestValue("VN"), "s6", EvidenceNode.Status.complete)
                                .fieldPath("hsCode").build()).findConflicts().isEmpty());
        assertTrue("同一来源的两个值不算跨来源冲突",
                graphWith(observation("o7", "a.example", value, "same"),
                        observation("o8", "a.example", EvidenceNode.digestValue("VN"), "same")).findConflicts().isEmpty());
    }

    @Test public void theGraphStopsAtItsLimitInsteadOfDroppingEvidence() {
        EvidenceGraph graph = new EvidenceGraph();
        for (int i = 0; i < EvidenceGraph.MAX_NODES; i++) graph.add(observation("o" + i, "a.example", "x", "s" + i));
        assertEquals(EvidenceGraph.MAX_NODES, graph.size());

        try { graph.add(observation("extra", "a.example", "x", "s-extra")); fail("超过上限要拒绝"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("500")); }
        assertEquals(EvidenceGraph.MAX_NODES, graph.size());
    }

    @Test public void theSameNodeIdWithDifferentContentIsRejectedAndAnIdenticalRepeatIsIgnored() {
        EvidenceGraph graph = new EvidenceGraph();
        assertTrue(graph.add(observation("o1", "a.example", "x", "s1")));
        assertFalse("内容相同的重复添加不报错", graph.add(observation("o1", "a.example", "x", "s1")));
        try { graph.add(observation("o1", "a.example", "y", "s1")); fail("内容不同不能静默覆盖"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("o1")); }
        assertEquals(1, graph.size());
        assertEquals("x", graph.get("o1").getValueDigest());
        List<EvidenceNode> snapshot = graph.nodesSnapshot();
        try { snapshot.clear(); fail("快照不可修改"); } catch (UnsupportedOperationException expected) { }
        assertEquals(1, graph.nodesSnapshot().size());
        try { graph.get("o1").getCitedNodeIds().add("x"); fail("引用列表不可修改"); }
        catch (UnsupportedOperationException expected) { }
    }

    @Test public void incompleteOrLeakyNodesAreRejected() {
        String[][] blank = {{"nodeId", ""}, {"ticketDigest", " "}, {"fieldPath", ""}, {"sourceHash", null}, {"sourceRef", ""}};
        for (String[] one : blank) {
            EvidenceNode.Builder builder = observationBuilder("o1", "a.example", "x", "s1", EvidenceNode.Status.complete);
            if (one[0].equals("nodeId")) builder.nodeId(null);
            if (one[0].equals("ticketDigest")) builder.ticketDigest(null);
            if (one[0].equals("fieldPath")) builder.fieldPath(" ");
            if (one[0].equals("sourceHash")) builder.sourceHash("  ");
            if (one[0].equals("sourceRef")) builder.sourceRef(" ");
            try { builder.build(); fail(one[0] + " 为空要拒绝"); }
            catch (IllegalArgumentException expected) { assertTrue(one[0], expected.getMessage().contains(one[0])); }
        }
        try { observationBuilder("o1", "a.example", "x", "s1", EvidenceNode.Status.complete).cite("o2").build(); fail("非 CLAIM 不能带引用"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("只有 CLAIM")); }
        try { claim("c1", " ", "o1").getCitedNodeIds(); fail("引用里的空节点号要拒绝"); }
        catch (IllegalArgumentException expected) { }
        assertEquals("CLAIM 可以一个都不引用（核验时不通过）", 0, claim("c1").getCitedNodeIds().size());
        assertEquals("引用去重", Arrays.asList("o1", "o2"), claim("c1", "o1", "o2", "o1").getCitedNodeIds());
    }

    @Test public void siteKeysAndSourceRefsLoseTokensAndAbsolutePaths() {
        assertEquals("site.example/customs/decl", EvidenceNode.sanitizeSiteKey("https://site.example/customs/decl?token=abc#frag"));
        assertEquals("site.example/x", EvidenceNode.sanitizeSiteKey("https://user:pw@site.example/x?a=b"));
        assertEquals("site.example", EvidenceNode.sanitizeSiteKey(" site.example#x?y=1 "));
        assertNull(EvidenceNode.sanitizeSiteKey(" ?token=abc"));
        assertEquals(120, EvidenceNode.sanitizeSiteKey(repeat('a', 300)).length());

        EvidenceNode.Builder node = observationBuilder("o1", "x", "x", "s1", EvidenceNode.Status.complete);
        assertEquals("票.xlsx", node.sourceRef("D:\\data\\票.xlsx").build().getSourceRef());
        assertEquals("passwd", node.sourceRef("/etc/passwd").build().getSourceRef());
        assertEquals("票.xlsx", node.sourceRef("\\\\server\\share\\票.xlsx").build().getSourceRef());
        assertEquals(160, node.sourceRef(repeat('r', 400)).build().getSourceRef().length());
        assertNull("没有站点就是没有", observation("o1", "  ", "x", "s1").getSiteKey());

        assertEquals("x", node.sourceRef("http://site.example/x").build().getSourceRef());
        assertEquals("key", node.sourceRef("s3://bucket/key").build().getSourceRef());
        String[] rejected = {"C:", "D:", "a:b", "..", "/"};
        for (String ref : rejected) {
            try { node.sourceRef(ref).build(); fail("要拒绝: " + ref); }
            catch (IllegalArgumentException expected) { }
        }
        String json = node.sourceRef("D:\\data\\票.xlsx").siteKey("https://site.example/decl?token=abc").build().toJson().toString();
        assertFalse(json, json.contains("token=abc") || json.contains("D:") || json.contains("data"));
    }

    private static String repeat(char c, int times) {
        char[] chars = new char[times];
        java.util.Arrays.fill(chars, c);
        return new String(chars);
    }
}
