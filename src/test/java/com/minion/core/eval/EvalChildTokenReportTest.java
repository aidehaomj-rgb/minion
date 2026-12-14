package com.minion.core.eval;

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

import static org.junit.Assert.*;

/**
 * 评测报告里的「子 Agent token 占比」（能力补齐 WP8 第 5 条：观察小任务有没有被过度拆分）。
 * 用离线轨迹走一遍真实的命令行入口（不起子进程、不连模型）。
 */
public class EvalChildTokenReportTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static String request(String agent, int input, int output) {
        return "{\"type\":\"request\",\"agent\":\"" + agent + "\",\"finish_reason\":\"stop\",\"ok\":true,"
                + "\"input_tokens\":" + input + ",\"output_tokens\":" + output + ",\"duration_ms\":500,\"first_delta_ms\":80}\n";
    }

    private static String child(String id, String kind) {
        return "{\"type\":\"child\",\"child_id\":\"" + id + "\",\"kind\":\"" + kind + "\",\"ts\":1000}\n";
    }

    private static final String DONE = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"duration_ms\":3000}\n";

    @Test public void theReportShowsHowMuchOfTheTokensWentToSubAgents() throws Exception {
        Path suite = tmp.newFolder("suite").toPath();
        for (String id : new String[]{"split", "single"}) {
            Files.createDirectories(suite.resolve(id));
            Files.write(suite.resolve(id + "/case.yaml"), ("id: " + id + "\nprompt: x\nassertions: []\n").getBytes(StandardCharsets.UTF_8));
        }
        Path traces = tmp.newFolder("traces").toPath();
        // split：根 1000/100，两个子 Agent 600/60 和 300/30 → 子 Agent 990 / 合计 2090 = 47%
        Files.write(traces.resolve("split.jsonl"), (child("worker-a", "START") + child("worker-b", "START")
                + request("root", 1000, 100) + request("worker-a", 600, 60) + request("worker-b", 300, 30)
                + child("worker-a", "DONE") + child("worker-b", "DONE") + DONE).getBytes(StandardCharsets.UTF_8));
        // single：没有子 Agent
        Files.write(traces.resolve("single.jsonl"), (request("root", 200, 20) + DONE).getBytes(StandardCharsets.UTF_8));
        Path out = tmp.newFolder("out").toPath();

        PrintStream original = System.out, originalErr = System.err;
        System.setOut(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"));
        System.setErr(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"));
        int exit;
        try {
            exit = EvalCli.run(new String[]{"--suite", suite.toString(), "--trace-a", traces.toString(), "--out", out.toString()});
        } finally {
            System.setOut(original);
            System.setErr(originalErr);
        }
        assertEquals(0, exit);
        String summary = new String(Files.readAllBytes(out.resolve("summary.md")), StandardCharsets.UTF_8);
        assertTrue(summary, summary.contains("子 Agent 的 token 合计 990，占全部 token 的 43%"));   // 全部用例合计：990 / (2090 + 220)
        assertTrue(summary, summary.contains("| 子Agent(峰值) | 子Agent token占比 |"));
        assertTrue("有子 Agent 的用例写占比: " + summary, summary.contains("| 2(2) | 47% |"));
        assertTrue("没有子 Agent 的用例写短横，不写 0%（0% 看起来像量过）: " + summary, summary.contains("| 0(0) | - |"));

        JsonObject cases = new JsonParser().parseString(new String(Files.readAllBytes(out.resolve("results.json")),
                StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject split = null, single = null;
        for (com.google.gson.JsonElement element : cases.getAsJsonArray("cases")) {
            JsonObject item = element.getAsJsonObject();
            if ("split".equals(item.get("id").getAsString())) split = item.getAsJsonObject("metrics");
            if ("single".equals(item.get("id").getAsString())) single = item.getAsJsonObject("metrics");
        }
        assertEquals(2, split.get("childRequests").getAsInt());
        assertEquals(900, split.get("childInputTokens").getAsLong());
        assertEquals(90, split.get("childOutputTokens").getAsLong());
        assertEquals(47, split.get("childTokenPercent").getAsInt());
        assertEquals(0, single.get("childRequests").getAsInt());
        assertEquals(0, single.get("childTokenPercent").getAsInt());
    }
}
