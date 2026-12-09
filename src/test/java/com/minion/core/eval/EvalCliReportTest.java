package com.minion.core.eval;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * 评测的套件、报告与基线对比（Win7 内网适配开发文档 T3 / T6）。{@code --run} 那条用本机脚本化的协议模拟
 * 起真实的子进程跑完整链路（套件 → 子进程 → 轨迹 → 断言 → results.json → 基线对比），
 * 只证明评测机制可用，不能代替内网机上的真实模型结果。
 */
public class EvalCliReportTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    /** 所有断言类型：套件里的断言写错类型名时整条用例只会得到一个“未知断言类型”的失败，跑之前先在这里拦住 */
    private static final Set<String> KNOWN = new HashSet<String>(Arrays.asList(
            "file_exists", "file_sha256", "file_contains", "file_not_contains", "file_equals", "file_min_chars",
            "max_tool_calls", "max_duration_ms", "final_state", "forbidden_tool", "min_final_chars", "no_premature_stop",
            "min_model_requests", "request_finish", "no_failed_requests", "tool_batch", "parallel_reads",
            "sub_agents", "parallel_sub_agents", "compaction",
            // 2026-12-07 技能金样例加的三种；2026-12-06 W18 的办公流水线用例用到的 office_contains
            "final_contains", "required_tool", "skill_hit", "office_contains"));

    @Test public void bundledSuitesResolveByNameAndUnknownNamesAreRejected() throws Exception {
        for (String name : EvalCli.BUNDLED_SUITES) {
            Path suite = EvalCli.resolveSuite(Paths.get(name));
            assertTrue(name, Files.isDirectory(suite));
            assertFalse("按名字找到的套件里有用例", EvalCli.findCases(suite).isEmpty());
        }
        try {
            EvalCli.resolveSuite(Paths.get("no-such-suite"));
            fail("不存在的套件名要报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("no-such-suite"));
        }
    }

    @Test public void bundledSuitesLoadWithMachineCheckableAssertionsAndFixtures() throws Exception {
        Set<String> smokeIds = new HashSet<String>();
        int benchCases = 0;
        for (String name : EvalCli.BUNDLED_SUITES) {
            List<String> ids = new ArrayList<String>();
            for (Path file : EvalCli.findCases(EvalCli.resolveSuite(Paths.get(name)))) {
                EvalCase evalCase = EvalCase.load(file);
                ids.add(evalCase.id);
                assertEquals("用例目录名就是 id: " + file, file.getParent().getFileName().toString(), evalCase.id);
                assertFalse(file.toString(), evalCase.prompt.trim().isEmpty());
                assertFalse("没有断言的用例等于没有通过条件: " + evalCase.id, evalCase.assertions.isEmpty());
                assertTrue("用例要能跑批: " + evalCase.id, Files.isDirectory(evalCase.fixtureRoot()));
                for (java.util.Map<String, Object> assertion : evalCase.assertions)
                    assertTrue(evalCase.id + " 里有未知断言类型 " + assertion,
                            KNOWN.contains(String.valueOf(assertion.get("type"))));
                if ("intranet-smoke".equals(name)) smokeIds.add(evalCase.id);
                else benchCases++;
            }
            assertEquals("id 不能重复（轨迹与 fixture 都按 id 命名）: " + ids, ids.size(), new HashSet<String>(ids).size());
        }
        // 开发文档 T3 列的五条可自动化的用例；第六条“崩溃后重启续跑”只能在界面里做
        assertTrue(smokeIds.containsAll(Arrays.asList("single-tool", "two-read-tools", "two-subagents", "output-length", "compaction")));
        assertTrue("离线评测集至少 10 条（开发文档 T6 验收标准）: " + benchCases, benchCases >= 10);
    }

    @Test public void baselineComparisonListsRegressionsAndFixesWithDeltas() throws Exception {
        Path suite = tmp.newFolder("suite").toPath();
        Files.createDirectories(suite.resolve("kept"));
        Files.write(suite.resolve("kept/case.yaml"), "id: kept\nprompt: x\nassertions: []\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(suite.resolve("regressed"));
        Files.write(suite.resolve("regressed/case.yaml"), "id: regressed\nprompt: x\nassertions: []\n".getBytes(StandardCharsets.UTF_8));
        Path traces = tmp.newFolder("traces").toPath();
        Files.write(traces.resolve("kept.jsonl"), ("{\"type\":\"request\",\"agent\":\"root\",\"finish_reason\":\"stop\",\"ok\":true,"
                + "\"input_tokens\":100,\"output_tokens\":20,\"duration_ms\":500,\"first_delta_ms\":80}\n"
                + "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"duration_ms\":3000}\n").getBytes(StandardCharsets.UTF_8));
        // 子进程自己报了错：这一条判失败
        Files.write(traces.resolve("regressed.jsonl"), ("{\"type\":\"result\",\"subtype\":\"error_max_turns\",\"is_error\":true,"
                + "\"duration_ms\":9000}\n").getBytes(StandardCharsets.UTF_8));
        // 子进程的 stderr（EvalCli 收进 <用例>.err.log）：失败用例的报告要带上它的末尾
        StringBuilder errLog = new StringBuilder();
        for (int i = 1; i <= 20; i++) errLog.append("诊断行 ").append(i).append('\n');
        errLog.append("[minion] 警告: 请求失败（连接超时），自动重试第 3 次\n");
        Files.write(traces.resolve("regressed.err.log"), errLog.toString().getBytes(StandardCharsets.UTF_8));
        Path baseline = tmp.newFile("baseline.json").toPath();
        // 基线里 kept 失败、regressed 通过：本次结果反过来，于是一条修复、一条回归
        Files.write(baseline, ("{\"cases\":[{\"id\":\"kept\",\"passed\":false,\"durationMs\":5000,\"tokens\":200},"
                + "{\"id\":\"regressed\",\"passed\":true,\"durationMs\":1000,\"tokens\":50}]}").getBytes(StandardCharsets.UTF_8));
        Path out = tmp.newFolder("out").toPath();
        PrintStream original = System.out, originalErr = System.err;
        ByteArrayOutputStream console = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(console, true, "UTF-8"));
        System.setErr(new PrintStream(err, true, "UTF-8"));
        int exit;
        try {
            exit = EvalCli.run(new String[]{"--suite", suite.toString(), "--trace-a",
                    traces.toString(), "--out", out.toString(), "--baseline", baseline.toString()});
        } finally {
            System.setOut(original);
            System.setErr(originalErr);
        }
        assertTrue("控制台：\n" + console.toString("UTF-8") + "\nstderr：\n" + err.toString("UTF-8"),
                Files.exists(out.resolve("summary.md")));
        assertEquals("有用例失败时退出码 1", 1, exit);
        String summary = new String(Files.readAllBytes(out.resolve("summary.md")), StandardCharsets.UTF_8);
        assertTrue(summary, summary.contains("回归（基线通过、本次失败）：regressed"));
        assertTrue(summary, summary.contains("修复（基线失败、本次通过）：kept"));
        assertTrue("失败用例附 stderr 末尾 12 行: " + summary,
                summary.contains("日志片段（`regressed.err.log` 末尾 12 行）") && summary.contains("自动重试第 3 次"));
        assertFalse("更早的行不进报告（只留末尾 12 行）: " + summary, summary.contains("诊断行 1\n"));
        assertFalse("通过的用例不附日志: " + summary, summary.contains("kept.err.log"));
        assertTrue("报告里写用户给的套件路径: " + summary, summary.contains("套件：`" + suite.toString() + "`"));
        assertTrue("耗时与 token 的差值带符号: " + summary, summary.contains("| -2.0 | -80 |") && summary.contains("| 8.0 | -50 |"));
        JsonObject results = new JsonParser().parseString(new String(Files.readAllBytes(out.resolve("results.json")),
                StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(2, results.get("total").getAsInt());
        assertEquals(1, results.get("passed").getAsInt());
        assertEquals(0.5, results.get("successRate").getAsDouble(), 1e-9);
        assertEquals("kept", results.getAsJsonArray("cases").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(1, results.getAsJsonArray("cases").get(0).getAsJsonObject().getAsJsonObject("metrics")
                .get("requests").getAsInt());
        assertEquals("没有基线的用例写 null，不编造对比", true, results.get("baseline").getAsJsonPrimitive().isString());
        // 旧版 results.json（只有 aPassed / durationA）不参与对比，但不报错
        Files.write(baseline, "{\"cases\":[{\"id\":\"kept\",\"aPassed\":true,\"durationA\":5000}]}"
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(1, EvalCli.run(new String[]{"--suite", suite.toString(), "--trace-a", traces.toString(),
                "--out", out.toString(), "--baseline", baseline.toString()}));
        assertTrue(new String(Files.readAllBytes(out.resolve("summary.md")), StandardCharsets.UTF_8).contains("有基线的 0 条"));
    }

    /** 模型：第 1 步读 a.txt，第 2 步把第一行写进 first-line.txt，之后回复“已写入” */
    private static final class SingleToolModel extends Dispatcher {
        @Override public MockResponse dispatch(RecordedRequest request) {
            com.google.gson.JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
            com.google.gson.JsonArray messages = body.getAsJsonArray("messages");
            if (messages.get(0).getAsJsonObject().get("content").getAsString().startsWith(com.minion.core.agent.StopGate.SYSTEM)) {
                // 结束核验是独立的只读请求（非流式）：按 StopGate.parse 的要求回执——任务 / 票据 / 版本原样带回，
                // 证据引用一条成功的工具收据
                com.google.gson.JsonObject data = JsonParser.parseString(
                        messages.get(1).getAsJsonObject().get("content").getAsString()).getAsJsonObject();
                com.google.gson.JsonObject answer = new com.google.gson.JsonObject();
                for (String key : new String[]{"taskId", "ticket", "version"}) answer.add(key, data.get(key));
                answer.addProperty("status", "completed");
                answer.addProperty("kind", "task");
                answer.addProperty("reason", "脚本核验：文件已写入");
                answer.addProperty("nextStep", "");
                com.google.gson.JsonArray refs = new com.google.gson.JsonArray();
                refs.add("reply");
                for (com.google.gson.JsonElement item : data.getAsJsonArray("receipts")) {
                    com.google.gson.JsonObject receipt = item.getAsJsonObject();
                    if (receipt.get("ok").getAsBoolean()) { refs.add(receipt.get("ref")); break; }
                }
                answer.add("evidence", refs);
                com.google.gson.JsonObject message = new com.google.gson.JsonObject();
                message.addProperty("role", "assistant");
                message.addProperty("content", answer.toString());
                com.google.gson.JsonObject choice = new com.google.gson.JsonObject();
                choice.addProperty("index", 0);
                choice.add("message", message);
                choice.addProperty("finish_reason", "stop");
                com.google.gson.JsonArray choices = new com.google.gson.JsonArray();
                choices.add(choice);
                com.google.gson.JsonObject envelope = new com.google.gson.JsonObject();
                envelope.add("choices", choices);
                return new MockResponse().setHeader("Content-Type", "application/json").setBody(envelope.toString());
            }
            int assistantTurns = 0;
            for (com.google.gson.JsonElement element : body.getAsJsonArray("messages"))
                if ("assistant".equals(element.getAsJsonObject().get("role").getAsString())) assistantTurns++;
            com.google.gson.JsonObject delta = new com.google.gson.JsonObject();
            String finish = "stop";
            if (assistantTurns == 0 || assistantTurns == 1) {
                com.google.gson.JsonArray calls = new com.google.gson.JsonArray();
                com.google.gson.JsonObject call = new com.google.gson.JsonObject();
                call.addProperty("index", 0);
                call.addProperty("id", "call-" + System.nanoTime());
                call.addProperty("type", "function");
                com.google.gson.JsonObject function = new com.google.gson.JsonObject();
                if (assistantTurns == 0) {
                    function.addProperty("name", "Read");
                    function.addProperty("arguments", "{\"path\":\"a.txt\"}");
                } else {
                    function.addProperty("name", "Write");
                    function.addProperty("arguments", "{\"path\":\"first-line.txt\",\"content\":\"报关单号 2026-118\"}");
                }
                call.add("function", function);
                calls.add(call);
                delta.add("tool_calls", calls);
                finish = "tool_calls";
            } else delta.addProperty("content", "已写入。" + com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
            String text = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                    + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":15}}\n\ndata: [DONE]\n\n";
            return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(text);
        }
    }

    @Test public void runSpawnsTheHeadlessChildPerCaseAndReportsRequestsTokensAndBaseline() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new SingleToolModel());
        server.start();
        try {
            Path suite = tmp.newFolder("suite").toPath();
            Files.write(suite.resolve("case.yaml"), ("id: single\nprompt: 读取 a.txt 并写入 first-line.txt\n"
                    + "assertions:\n  - {type: final_state, value: completed}\n  - {type: no_failed_requests}\n"
                    + "  - {type: min_model_requests, limit: 3}\n  - {type: file_contains, path: first-line.txt, "
                    + "contains: '报关单号 2026-118'}\n").getBytes(StandardCharsets.UTF_8));
            Files.write(suite.resolve("a.txt"), "报关单号 2026-118\n品名：电路板\n".getBytes(StandardCharsets.UTF_8));
            Path out = tmp.newFolder("out").toPath();
            // 子进程的 --config 只作用于它自己。类路径运行时“jar 目录”是本工作区的 target/（Config.jarDir()），
            // 里面的 config.properties 不能被改写——2026-12-06 的第一版就是在这里用 Config.set 写回了用户的配置
            Path adjacent = com.minion.core.config.Config.jarDir().resolve(com.minion.core.config.Config.EXTERNAL_FILE_NAME);
            byte[] adjacentBefore = Files.exists(adjacent) ? Files.readAllBytes(adjacent) : null;
            String[] common = {"--suite", suite.toString(), "--run", "--out", out.toString(),
                    "--config", "model.url=" + server.url("/chat/completions"), "--config", "model.key=test-key",
                    "--config", "model.thinking=false", "--config", "model.name=test-model"};
            PrintStream original = System.out;
            ByteArrayOutputStream console = new ByteArrayOutputStream();
            System.setOut(new PrintStream(console, true, "UTF-8"));
            int exit;
            try {
                exit = EvalCli.run(common);
            } finally {
                System.setOut(original);
            }
            Path errLog = out.resolve("traces/single.err.log");
            String stderr = Files.exists(errLog) ? new String(Files.readAllBytes(errLog), StandardCharsets.UTF_8) : "(无 stderr 文件)";
            String report = Files.exists(out.resolve("summary.md"))
                    ? new String(Files.readAllBytes(out.resolve("summary.md")), StandardCharsets.UTF_8) : "(没有 summary.md)";
            assertEquals("真实子进程跑完的用例应通过；报告：\n" + report + "\nstderr：\n" + stderr, 0, exit);
            if (adjacentBefore != null) assertArrayEquals("--config 不能改写 jar 同目录的 config.properties",
                    adjacentBefore, Files.readAllBytes(adjacent));
            JsonObject results = new JsonParser().parseString(new String(Files.readAllBytes(out.resolve("results.json")),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject item = results.getAsJsonArray("cases").get(0).getAsJsonObject();
            assertTrue(item.get("passed").getAsBoolean());
            JsonObject metrics = item.getAsJsonObject("metrics");
            assertEquals("读、写、回复共 3 次请求", 3, metrics.get("requests").getAsInt());
            assertEquals(360, metrics.get("inputTokens").getAsInt());
            assertEquals(2, metrics.getAsJsonObject("finishReasons").get("tool_calls").getAsInt());
            assertEquals(1, metrics.getAsJsonObject("finishReasons").get("stop").getAsInt());
            assertTrue(results.get("model").getAsString().startsWith("test-model"));
            String summary = new String(Files.readAllBytes(out.resolve("summary.md")), StandardCharsets.UTF_8);
            assertTrue(summary, summary.contains("| single | ") && summary.contains("| 3 | {tool_calls=2, stop=1} | 360/45 |"));
            assertEquals("用例的 --config 只作用于子进程，fixture 的拷贝里才有产物", true,
                    Files.isRegularFile(out.resolve("fixtures/single/first-line.txt")));

            // 第二次运行拿第一次的 results.json 当基线：没有回归
            Path second = tmp.newFolder("second").toPath();
            System.setOut(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"));
            try {
                assertEquals(0, EvalCli.run(new String[]{"--suite", suite.toString(), "--run", "--out", second.toString(),
                        "--config", "model.url=" + server.url("/chat/completions"), "--config", "model.key=test-key",
                        "--config", "model.thinking=false", "--config", "model.name=test-model",
                        "--baseline", out.resolve("results.json").toString()}));
            } finally {
                System.setOut(original);
            }
            String compared = new String(Files.readAllBytes(second.resolve("summary.md")), StandardCharsets.UTF_8);
            assertTrue(compared, compared.contains("回归（基线通过、本次失败）：无") && compared.contains("有基线的 1 条"));
        } finally {
            server.shutdown();
        }
    }

    @Test public void probeNeedsRunAndBadConfigSyntaxIsRejectedBeforeAnyCaseRuns() throws Exception {
        PrintStream original = System.err;
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(stderr, true, "UTF-8"));
        try {
            assertEquals(1, EvalCli.run(new String[]{"--trace-a", "x", "--probe"}));
            assertEquals(1, EvalCli.run(new String[]{"--suite", "x", "--run", "--config", "model.name"}));
        } finally {
            System.setErr(original);
        }
        String messages = stderr.toString("UTF-8");
        assertTrue(messages, messages.contains("--probe 需要同时给 --run"));
        assertTrue(messages, messages.contains("--config 需要 key=value: model.name"));
    }
}
