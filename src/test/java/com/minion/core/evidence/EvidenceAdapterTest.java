package com.minion.core.evidence;

import com.google.gson.JsonObject;
import com.minion.core.agent.ChildArtifactManifest;
import com.minion.core.tools.browser.BusinessTruthReceipt;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/** 组合 2 第一批：成果清单与业务回执到证据节点的只读适配，以及值不泄漏 */
public class EvidenceAdapterTest {
    private static final String SECRET = "SECRET_BODY_12345_某企业报关明细";

    private static ChildArtifactManifest artifact(String status, boolean truncated) {
        ChildArtifactManifest m = new ChildArtifactManifest();
        m.schemaVersion = 1;
        m.taskId = "t1"; m.stepId = "s1"; m.childId = "c1"; m.kind = "table"; m.attempt = 1;
        m.siteId = "customs.example/decl?token=abc";
        m.sourceType = "site"; m.sourceLabel = "报关单页面";
        m.queryDigest = "query-digest-1";
        m.artifactPath = "D:/work/out/结果.xlsx";
        m.sha256 = "file-sha-1";
        m.status = status;
        m.rowCount = 42; m.createdAt = 1700000000000L;
        m.truncated = truncated;
        return m;
    }

    private static BusinessTruthReceipt receipt(boolean confirmed, BusinessTruthReceipt.Status status, String businessId) {
        return new BusinessTruthReceipt(confirmed, status, "act-1", "decl-1", "declare", "req-1", businessId, 200, "ACCEPTED", "", 1700000000001L);
    }

    @Test public void aPartialTruncatedArtifactStaysPartialAndLosesItsDirectory() {
        EvidenceNode node = EvidenceGraphs.fromArtifact(artifact("partial", true));

        assertEquals(EvidenceNode.Kind.ARTIFACT, node.getKind());
        assertEquals(EvidenceNode.Status.partial, node.getStatus());
        assertTrue(node.isTruncated());
        assertEquals(42L, node.getRowCount());
        assertEquals(1700000000000L, node.getCapturedAt());
        assertEquals("file-sha-1", node.getSourceHash());
        assertEquals("结果.xlsx", node.getSourceRef());
        assertEquals("query-digest-1", node.getTicketDigest());
        assertEquals("artifact:table", node.getFieldPath());
        assertEquals("customs.example/decl", node.getSiteKey());
        assertNull("文件级成果没有可比对的字段值", node.getValueDigest());
        assertNull(node.getTruthStatus());

        assertEquals(EvidenceNode.Status.partial, EvidenceGraphs.fromArtifact(artifact("complete", true)).getStatus());
        assertEquals(EvidenceNode.Status.partial, EvidenceGraphs.fromArtifact(artifact("partial", false)).getStatus());
        assertEquals(EvidenceNode.Status.complete, EvidenceGraphs.fromArtifact(artifact("complete", false)).getStatus());
        assertEquals(EvidenceNode.Status.unknown, EvidenceGraphs.fromArtifact(artifact(null, false)).getStatus());

        EvidenceGraph graph = new EvidenceGraph();
        graph.add(node);
        graph.add(new EvidenceNode.Builder().nodeId("claim").kind(EvidenceNode.Kind.CLAIM).ticketDigest(node.getTicketDigest())
                .fieldPath("artifact:table").sourceHash("c").sourceRef("c.md").cite(node.getNodeId()).build());
        assertFalse("引用部分失败成果的结论不能通过", graph.verifyClaim("claim").isVerified());
    }

    @Test public void anArtifactWithoutAFileHashIsRejectedAndMissingBitsGetStableFallbacks() {
        ChildArtifactManifest noHash = artifact("complete", false);
        noHash.sha256 = " ";
        try { EvidenceGraphs.fromArtifact(noHash); fail("没有文件哈希的成果不能当证据"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("sha256")); }
        try { EvidenceGraphs.fromArtifact(null); fail(); } catch (IllegalArgumentException expected) { }

        ChildArtifactManifest bare = artifact("complete", false);
        bare.artifactPath = "";
        bare.queryDigest = null;
        bare.siteId = null;
        bare.kind = null;
        EvidenceNode node = EvidenceGraphs.fromArtifact(bare);
        assertEquals("artifact", node.getSourceRef());
        assertEquals(EvidenceNode.digestValue("artifact-without-query:file-sha-1"), node.getTicketDigest());
        assertEquals(64, node.getTicketDigest().length());
        assertEquals("站点标识取不到时用来源说明", "报关单页面", node.getSiteKey());
        assertEquals("artifact:unknown", node.getFieldPath());

        ChildArtifactManifest driveOnly = artifact("complete", false);
        driveOnly.artifactPath = "D:\\";
        assertEquals("artifact", EvidenceGraphs.fromArtifact(driveOnly).getSourceRef());
        assertEquals("同一个文件每次得到同一个节点号", node.getNodeId(), EvidenceGraphs.fromArtifact(bare).getNodeId());
        bare.sourceLabel = null;
        assertNull("站点与来源说明都没有就没有站点", EvidenceGraphs.fromArtifact(bare).getSiteKey());
    }

    @Test public void receiptStatusesMapToEvidenceStatusAndTruthStatus() {
        Object[][] cases = {
                {true, BusinessTruthReceipt.Status.businessConfirmed, EvidenceNode.Status.complete},
                {false, BusinessTruthReceipt.Status.businessConfirmed, EvidenceNode.Status.partial},
                {true, BusinessTruthReceipt.Status.businessUnconfirmed, EvidenceNode.Status.partial},
                {true, BusinessTruthReceipt.Status.uiOnly, EvidenceNode.Status.partial},
                {true, BusinessTruthReceipt.Status.unknown, EvidenceNode.Status.unknown},
        };
        for (Object[] one : cases) {
            BusinessTruthReceipt r = receipt((Boolean) one[0], (BusinessTruthReceipt.Status) one[1], "BID-7788");
            EvidenceNode node = EvidenceGraphs.fromBusinessReceipt(r, "originCountry", "CN");

            assertEquals(((BusinessTruthReceipt.Status) one[1]).name(), node.getTruthStatus());
            assertEquals(((BusinessTruthReceipt.Status) one[1]).name(), one[2], node.getStatus());
            assertEquals(EvidenceNode.Kind.SITE_OBSERVATION, node.getKind());
            assertEquals(1700000000001L, node.getCapturedAt());
            assertEquals(EvidenceNode.digestValue("CN"), node.getValueDigest());
            assertEquals(EvidenceNode.digestValue("BID-7788"), node.getTicketDigest());
            assertEquals(64, node.getSourceHash().length());
            assertEquals("originCountry", node.getFieldPath());
        }
        BusinessTruthReceipt nullStatus = new BusinessTruthReceipt(true, null, null, null, null, null, null, 0, null, null, 0);
        assertEquals("unknown", EvidenceGraphs.fromBusinessReceipt(nullStatus, "f", null).getTruthStatus());
        assertNull("没有传值就没有值哈希", EvidenceGraphs.fromBusinessReceipt(nullStatus, "f", "  ").getValueDigest());
        EvidenceNode unticketed = EvidenceGraphs.fromBusinessReceipt(nullStatus, "f", null);
        assertEquals(EvidenceNode.digestValue("receipt-without-ticket:" + unticketed.getSourceHash()), unticketed.getTicketDigest());
        assertEquals(EvidenceNode.digestValue("req-1"), EvidenceGraphs.fromBusinessReceipt(receipt(true, BusinessTruthReceipt.Status.businessConfirmed, ""), "f", null).getTicketDigest());
    }

    @Test public void theHashedValueAndThePlainTicketNumberNeverReachTheNodeOrTheExport() {
        EvidenceGraph graph = new EvidenceGraph();
        EvidenceNode node = EvidenceGraphs.fromBusinessReceipt(receipt(true, BusinessTruthReceipt.Status.businessConfirmed, "PLAIN-TICKET-5566"),
                "originCountry", SECRET);
        graph.add(node);
        graph.add(new EvidenceNode.Builder().nodeId("claim").kind(EvidenceNode.Kind.CLAIM).ticketDigest(node.getTicketDigest())
                .fieldPath("originCountry").sourceHash("c").sourceRef("D:\\notes\\结论.md").cite(node.getNodeId()).build());

        String nodeJson = node.toJson().toString();
        String export = EvidenceExport.toJson(graph, 1L).toString();
        for (String text : Arrays.asList(nodeJson, export)) {
            assertFalse(text, text.contains("SECRET_BODY_12345"));
            assertFalse(text, text.contains("某企业报关明细"));
            assertFalse("票号只存摘要", text.contains("PLAIN-TICKET-5566"));
            assertFalse("回执里的标识不进节点", text.contains("BID-7788") || text.contains("req-1") || text.contains("act-1"));
            assertFalse("不带绝对路径", text.contains("D:") || text.contains("notes") || text.contains("D:/work"));
        }
        assertEquals("结论.md", graph.get("claim").getSourceRef());
        assertEquals("没有正文可查", 64, node.getValueDigest().length());
    }

    @Test public void theSameReceiptGivesTheSameNodeAndTheOriginalReceiptJsonIsUntouched() {
        BusinessTruthReceipt r = receipt(true, BusinessTruthReceipt.Status.businessConfirmed, "BID-1");
        EvidenceNode first = EvidenceGraphs.fromBusinessReceipt(r, "hsCode", "8471");
        EvidenceNode second = EvidenceGraphs.fromBusinessReceipt(r, "hsCode", "8471");
        assertEquals(first.getNodeId(), second.getNodeId());
        assertEquals(first.contentKey(), second.contentKey());

        EvidenceGraph graph = new EvidenceGraph();
        assertTrue(graph.add(first));
        assertFalse("同一份回执、同一个字段的节点只留一个", graph.add(second));
        assertEquals(1, graph.size());
        assertTrue("同一个回执的另一个字段是另一条证据", graph.add(EvidenceGraphs.fromBusinessReceipt(r, "originCountry", "8471")));
        assertEquals(2, graph.size());
        assertFalse("回执内容变了来源哈希就变", EvidenceGraphs.fromBusinessReceipt(
                receipt(true, BusinessTruthReceipt.Status.businessConfirmed, "BID-2"), "hsCode", "8471").getSourceHash().equals(first.getSourceHash()));

        JsonObject json = r.toJson();
        assertEquals("[truthStatus, actionId, targetId, action, requestId, businessId, httpStatus, serverState, degradeReason, capturedAt]",
                json.keySet().toString());
        assertEquals("businessConfirmed", json.get("truthStatus").getAsString());
        assertEquals("BID-1", json.get("businessId").getAsString());
        assertTrue(r.isSuccess());
    }

    @Test public void badReceiptsAndFieldPathsAreRejected() {
        BusinessTruthReceipt r = receipt(true, BusinessTruthReceipt.Status.businessConfirmed, "BID-1");
        for (String path : new String[]{null, "", "  "}) {
            try { EvidenceGraphs.fromBusinessReceipt(r, path, "x"); fail("字段路径不能为空"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("fieldPath")); }
        }
        try { EvidenceGraphs.fromBusinessReceipt(null, "f", "x"); fail(); } catch (IllegalArgumentException expected) { }
    }
}
