package com.minion.core.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.*;

public class EvalRepeatTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void aggregateCountsEveryAttemptAndKeepsRawEvidence() throws Exception {
        Path out = tmp.newFolder("repeat-report").toPath();
        writeRun(out, 1,
                item("alpha", true, 1000, 100, 2),
                item("beta", false, 3000, 300, 4));
        writeRun(out, 2,
                item("alpha", false, 3000, 300, 6),
                item("beta", true, 5000, 500, 8));
        Path baseline = tmp.newFile("baseline.json").toPath();
        Files.write(baseline, ("{\"cases\":[{\"id\":\"alpha\",\"passed\":false},"
                + "{\"id\":\"beta\",\"passed\":true}]}").getBytes(StandardCharsets.UTF_8));

        assertEquals("没有一例在两轮中都通过", 1, EvalRepeat.aggregate(out, 2, baseline));
        JsonObject root = read(out.resolve("results.json"));
        assertEquals("minion.eval-repeat.v1", root.get("type").getAsString());
        assertEquals(2, root.get("total").getAsInt());
        assertEquals(0, root.get("passed").getAsInt());
        assertEquals(4, root.get("totalRuns").getAsInt());
        assertEquals(2, root.get("passedRuns").getAsInt());
        assertEquals(0.5, root.get("attemptSuccessRate").getAsDouble(), 1e-9);
        JsonArray cases = root.getAsJsonArray("cases");
        JsonObject alpha = cases.get(0).getAsJsonObject();
        assertEquals(2, alpha.get("repeat").getAsInt());
        assertEquals(1, alpha.get("passedRuns").getAsInt());
        assertFalse(alpha.get("passed").getAsBoolean());
        assertTrue(alpha.get("firstAttemptPassed").getAsBoolean());
        assertEquals(1000, alpha.get("p50DurationMs").getAsLong());
        assertEquals(3000, alpha.get("p95DurationMs").getAsLong());
        assertEquals(4.0, alpha.get("averageRequests").getAsDouble(), 1e-9);
        assertEquals(0, alpha.get("manualInterventions").getAsInt());
        assertEquals(2, alpha.getAsJsonArray("attempts").size());
        assertEquals(2, alpha.getAsJsonArray("attempts").get(1).getAsJsonObject().get("attempt").getAsInt());

        String summary = new String(Files.readAllBytes(out.resolve("summary.md")), StandardCharsets.UTF_8);
        assertTrue(summary, summary.contains("全部尝试通过率：2/4"));
        assertTrue(summary, summary.contains("回归：beta"));
        assertTrue(summary, summary.contains("run-N/"));
    }

    @Test public void missingAttemptCannotBecomeAStablePass() throws Exception {
        Path out = tmp.newFolder("missing-report").toPath();
        writeRun(out, 1, item("only", true, 1000, 100, 2));
        assertEquals(1, EvalRepeat.aggregate(out, 2, null));
        JsonObject only = read(out.resolve("results.json")).getAsJsonArray("cases").get(0).getAsJsonObject();
        assertEquals(1, only.get("completedReports").getAsInt());
        assertEquals(1, only.get("passedRuns").getAsInt());
        assertFalse(only.get("passed").getAsBoolean());
        assertEquals(0.5, only.get("successRate").getAsDouble(), 1e-9);
    }

    @Test public void repeatRequiresRealRunAndRejectsBadCounts() throws Exception {
        PrintStream original = System.err;
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        System.setErr(new PrintStream(errors, true, "UTF-8"));
        try {
            assertEquals(1, EvalCli.run(new String[]{"--suite", "x", "--trace-a", "x", "--repeat", "2"}));
            assertEquals(1, EvalCli.run(new String[]{"--suite", "x", "--run", "--repeat", "0"}));
            assertEquals(1, EvalCli.run(new String[]{"--suite", "x", "--run", "--repeat", "21"}));
        } finally { System.setErr(original); }
        String text = errors.toString("UTF-8");
        assertTrue(text, text.contains("--repeat 需要同时给 --run"));
        assertTrue(text, text.contains("--repeat 必须大于 0"));
        assertTrue(text, text.contains("--repeat 不能超过 20"));
    }

    @Test public void percentilesUseNearestRank() {
        assertEquals(2000, EvalRepeat.percentile(Arrays.asList(3000L, 1000L, 2000L), 50));
        assertEquals(3000, EvalRepeat.percentile(Arrays.asList(3000L, 1000L, 2000L), 95));
        assertEquals(0, EvalRepeat.percentile(Arrays.<Long>asList(), 95));
    }

    private static JsonObject item(String id, boolean passed, long duration, long tokens, long requests) {
        JsonObject item = new JsonObject();
        item.addProperty("id", id);
        item.addProperty("category", "quality");
        item.addProperty("passed", passed);
        item.addProperty("durationMs", duration);
        item.addProperty("tokens", tokens);
        JsonObject metrics = new JsonObject();
        metrics.addProperty("requests", requests);
        item.add("metrics", metrics);
        return item;
    }

    private static void writeRun(Path out, int attempt, JsonObject... items) throws Exception {
        JsonObject root = new JsonObject();
        root.addProperty("suite", "offline-test");
        root.addProperty("model", "intranet-test-model");
        JsonArray cases = new JsonArray();
        for (JsonObject item : items) cases.add(item);
        root.add("cases", cases);
        Path dir = Files.createDirectories(out.resolve("run-" + attempt));
        Files.write(dir.resolve("results.json"), root.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static JsonObject read(Path file) throws Exception {
        return JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
    }
}
