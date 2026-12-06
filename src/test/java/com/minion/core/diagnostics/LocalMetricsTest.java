package com.minion.core.diagnostics;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ModelRequestObservation;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.*;

public class LocalMetricsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void structuredMetricsAreAggregatedWithoutPersistingSensitiveContent() throws Exception {
        Path root = tmp.newFolder("metrics").toPath();
        LocalMetrics.initialize(root);
        ModelRequestObservation success = new ModelRequestObservation(
                "stop", true, "", 120, 30, 7, false, 250, 25, 2);
        success.taskId("private-task-identifier");
        LocalMetrics.recordModel(success);
        LocalMetrics.recordModel(new ModelRequestObservation(
                "error", false, "NETWORK[0]", 10, 0, 0, true, 50, -1, 0));
        LocalMetrics.recordTool("Read", 12, true);
        LocalMetrics.recordTool("Read", 24, false);

        JsonObject summary = LocalMetrics.summary();
        JsonObject model = summary.getAsJsonObject("model");
        assertEquals(2, model.get("requests").getAsInt());
        assertEquals(1, model.get("successful").getAsInt());
        assertEquals(130, model.get("input_tokens").getAsInt());
        assertEquals(167, model.get("total_tokens").getAsInt());
        assertEquals(25, model.get("average_first_delta_ms").getAsInt());
        assertEquals(150, model.get("average_duration_ms").getAsInt());
        assertEquals(1, model.getAsJsonObject("errors").get("NETWORK[0]").getAsInt());
        JsonObject tools = summary.getAsJsonObject("tools");
        assertEquals(2, tools.get("calls").getAsInt());
        assertEquals(18, tools.getAsJsonObject("by_name").getAsJsonObject("Read")
                .get("average_duration_ms").getAsInt());

        String raw = new String(Files.readAllBytes(LocalMetrics.file()), StandardCharsets.UTF_8);
        assertFalse(raw.contains("private-task-identifier"));
        assertFalse(raw.contains("prompt"));
        assertFalse(raw.contains("tool_arguments"));
        Path exported = root.resolve("report.json");
        LocalMetrics.exportTo(exported);
        String report = new String(Files.readAllBytes(exported), StandardCharsets.UTF_8);
        JsonObject parsed = JsonParser.parseString(report).getAsJsonObject();
        assertEquals("local_structured_metrics_only", parsed.get("scope").getAsString());
        assertTrue(report.contains("credentials"));
        assertFalse(report.contains("private-task-identifier"));
        assertTrue(LocalMetrics.summaryText().contains("模型请求: 2"));
    }

    @Test public void rotatesAtTwoMiBAndSkipsDamagedLines() throws Exception {
        Path root = tmp.newFolder("rotation").toPath();
        LocalMetrics.initialize(root);
        Files.createDirectories(LocalMetrics.file().getParent());
        byte[] oversized = new byte[2 * 1024 * 1024];
        Arrays.fill(oversized, (byte) 'x');
        Files.write(LocalMetrics.file(), oversized);
        LocalMetrics.recordTool("Glob", 3, true);
        assertTrue(Files.exists(LocalMetrics.file().resolveSibling("metrics.jsonl.1")));
        assertTrue(Files.size(LocalMetrics.file()) < 1024);
        assertEquals(1, LocalMetrics.summary().getAsJsonObject("tools").get("calls").getAsInt());
    }
}
