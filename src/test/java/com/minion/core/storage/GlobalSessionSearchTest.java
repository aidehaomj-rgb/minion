package com.minion.core.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GlobalSessionSearchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void searchesVisibleMessagesAndArtifactsButSkipsToolPayloads() throws Exception {
        Path sessions = tmp.newFolder("sessions").toPath();
        write(sessions.resolve("20261129-a.json"), session("20261129-a", "季度汇总",
                message("USER", "请生成查获记录季度汇总", 1000, null, false),
                message("ASSISTANT", "季度汇总已经完成，详见交付物", 2000, null, false),
                message("TOOL", "隐藏工具参数 FINAL_SECRET", 3000, null, false), "查获记录汇总.docx"), "查获记录汇总.docx");

        List<GlobalSessionSearch.Result> hits = new GlobalSessionSearch().search(
                Arrays.asList(new GlobalSessionSearch.Project("项目甲", sessions)), "季度汇总", 20);
        assertEquals(2, hits.size());
        assertEquals("Minion", hits.get(0).role);
        assertTrue(hits.get(0).snippet.contains("季度汇总"));
        assertTrue(hits.get(1).snippet.contains("季度汇总"));
        assertFalse(hits.toString().contains("FINAL_SECRET"));
    }

    @Test public void filtersSyntheticUserMessagesAndFindsDeliverableNames() throws Exception {
        Path sessions = tmp.newFolder("sessions").toPath();
        write(sessions.resolve("20261129-b.json"), session("20261129-b", "报告任务",
                message("USER", "内部检索注入的汇总", 1000, "history_recall", false),
                message("USER", "生成一份报告", 1100, null, false),
                message("ASSISTANT", "已完成", 1200, null, false), "月度风险报告.pdf"), "月度风险报告.pdf");

        List<GlobalSessionSearch.Result> hits = new GlobalSessionSearch().search(
                Arrays.asList(new GlobalSessionSearch.Project("项目乙", sessions)), "汇总", 20);
        assertTrue("历史检索注入不是用户原文", hits.isEmpty());

        hits = new GlobalSessionSearch().search(
                Arrays.asList(new GlobalSessionSearch.Project("项目乙", sessions)), "风险报告", 20);
        assertEquals(1, hits.size());
        assertTrue(hits.get(0).artifact);
        assertEquals("成果", hits.get(0).role);
        assertTrue(hits.get(0).anchorText.endsWith("月度风险报告.pdf"));
    }

    @Test public void mergesProjectsAndSortsByMessageTime() throws Exception {
        Path one = tmp.newFolder("one").toPath(), two = tmp.newFolder("two").toPath();
        write(one.resolve("a.json"), session("a", "旧会话",
                message("USER", "共同关键词 旧", 1000, null, false), null, null, null), null);
        write(two.resolve("b.json"), session("b", "新会话",
                message("USER", "共同关键词 新", 5000, null, false), null, null, null), null);
        List<GlobalSessionSearch.Result> hits = new GlobalSessionSearch().search(Arrays.asList(
                new GlobalSessionSearch.Project("一", one),
                new GlobalSessionSearch.Project("二", two)), "共同关键词", 20);
        assertEquals(2, hits.size());
        assertEquals("二", hits.get(0).workspaceName);
        assertEquals(5000, hits.get(0).time);
    }

    @Test public void busyProjectCannotStarveLaterProjectAndOneSessionCannotFillAllResults() throws Exception {
        Path busy = tmp.newFolder("busy").toPath(), fresh = tmp.newFolder("fresh").toPath();
        for (int session = 0; session < 8; session++) {
            JsonArray messages = new JsonArray();
            for (int i = 0; i < 20; i++)
                messages.add(message("USER", "常见词 " + session + "-" + i, 1000 + i, null, false));
            JsonObject root = session("busy-" + session, "旧会话", message("USER", "占位", 1, null, false), null, null, null);
            root.add("messages", messages);
            write(busy.resolve("busy-" + session + ".json"), root, null);
        }
        write(fresh.resolve("fresh.json"), session("fresh", "最新会话",
                message("USER", "常见词 最新项目", 9999, null, false), null, null, null), null);

        List<GlobalSessionSearch.Result> hits = new GlobalSessionSearch().search(Arrays.asList(
                new GlobalSessionSearch.Project("繁忙项目", busy),
                new GlobalSessionSearch.Project("新项目", fresh)), "常见词", 5);
        assertEquals(5, hits.size());
        assertEquals("新项目", hits.get(0).workspaceName);
        int busyCount = 0;
        for (GlobalSessionSearch.Result hit : hits) if ("繁忙项目".equals(hit.workspaceName)) busyCount++;
        assertTrue("单个旧项目不能占满结果", busyCount <= 4);
    }

    @Test public void cancellationStopsBackgroundScanAndPreservesOriginalCaseInSnippet() throws Exception {
        Path sessions = tmp.newFolder("case").toPath();
        write(sessions.resolve("case.json"), session("case", "Case Session",
                message("USER", "Quarterly-Report.PDF 已生成", 1000, null, false), null, null, null), null);
        List<GlobalSessionSearch.Result> hits = new GlobalSessionSearch().search(
                Arrays.asList(new GlobalSessionSearch.Project("项目", sessions)), "quarterly", 10);
        assertEquals(1, hits.size());
        assertTrue(hits.get(0).snippet.contains("Quarterly-Report.PDF"));

        AtomicBoolean cancelled = new AtomicBoolean(true);
        assertTrue(new GlobalSessionSearch().search(
                Arrays.asList(new GlobalSessionSearch.Project("项目", sessions)),
                "quarterly", 10, cancelled::get).isEmpty());
    }

    private static JsonObject session(String id, String title, JsonObject first, JsonObject second,
                                      JsonObject third, String artifact) {
        JsonObject session = new JsonObject();
        session.addProperty("id", id);
        session.addProperty("createdAt", "2026-11-29");
        session.addProperty("title", title);
        session.addProperty("workDir", "C:/work");
        JsonArray messages = new JsonArray();
        messages.add(first);
        if (second != null) messages.add(second);
        if (third != null) messages.add(third);
        session.add("messages", messages);
        if (artifact != null) {
            JsonArray artifacts = new JsonArray();
            JsonObject item = new JsonObject();
            item.addProperty("path", "C:/work/" + artifact);
            item.addProperty("title", artifact);
            item.addProperty("kind", "deliverable");
            item.addProperty("updatedAt", 6000);
            artifacts.add(item);
            session.add("artifacts", artifacts);
        }
        return session;
    }

    private static JsonObject message(String role, String content, long ts, String origin, boolean pinned) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        message.addProperty("ts", ts);
        if (origin != null) message.addProperty("origin", origin);
        if (pinned) message.addProperty("pinned", true);
        if ("TOOL".equals(role)) {
            JsonObject toolCalls = new JsonObject();
            toolCalls.addProperty("arguments", "FINAL_SECRET");
            message.add("toolCalls", toolCalls);
        }
        return message;
    }

    private static void write(Path file, JsonObject root, String artifact) throws Exception {
        Files.write(file, root.toString().getBytes(StandardCharsets.UTF_8));
    }
}
