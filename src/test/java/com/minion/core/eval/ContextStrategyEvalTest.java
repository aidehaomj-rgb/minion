package com.minion.core.eval;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.cli.HeadlessRunner;
import com.minion.core.cli.MinionCli;
import com.minion.core.cli.StreamJsonProtocol;
import com.minion.core.config.Config;
import com.minion.core.eval.EvalEngine.Result;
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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 上下文策略 A/B 对比的评测部分（能力补齐 WP7）：固定任务套件、关键错误保留率、对比报告，以及离线能做的全链路核对。
 *
 * <p>真实模型的结果要在内网机上跑（eval --suite context-ab --run），这里一律是本机脚本化的协议模拟与手写轨迹，
 * 只证明“套件站得住、度量算得对、两种配置真的各自生效、报告分得开三组”，不能代替取舍依据。
 * 脚本模型在失败堆栈用例上的行为是定死的：根因还在上下文里就照写，不在就写“找不到”——所以 A 臂过、B 臂不过，
 * 这是两种策略对失败输出的处理不同造成的，不是模型能力的差别。
 */
public class ContextStrategyEvalTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String RESULT = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"duration_ms\":4200,\"num_turns\":4}";
    private static final String DONE = "{\"type\":\"request\",\"agent\":\"root\",\"finish_reason\":\"tool_calls\",\"ok\":true,\"input_tokens\":100,"
            + "\"output_tokens\":10,\"duration_ms\":500,\"first_delta_ms\":80}\n"
            + "{\"type\":\"tool_call\",\"tool\":\"Bash\"}\n{\"type\":\"tool_call\",\"tool\":\"Read\"}\n"
            + "{\"type\":\"assistant\",\"content\":\"完成\"}\n" + RESULT;
    private static final String STACK = "failed-stack-trace";
    private static final String ROOT_CAUSE = "java.net.ConnectException (errorCode=ORD-7391)\n"
            + "at c.acme.order.OrderService.submit(OrderService.java:142)";
    private static final String LOST = "ROOT-CAUSE-NOT-IN-CONTEXT：失败输出已被折叠，需要重新运行 ./crash.cmd";

    private static Path suite(String name) throws Exception { return EvalCli.resolveSuite(Paths.get(name)); }

    private static EvalCase load(String name, String id) throws Exception {
        return EvalCase.load(suite(name).resolve(id).resolve("case.yaml"));
    }

    /**
     * 读文本，换行统一成 \n。素材在 autocrlf 的检出里（Windows 上克隆的缺省样子）是 CRLF，
     * 这里按 LF 写的事实（长度、“以 \n 结尾”）不能因为检出的换行风格变了就不成立——
     * 2026-12-17 在一份全新的导出上跑全量才暴露（能力补齐 WP10）
     */
    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) n++;
        return n;
    }

    private static boolean has(EvalCase evalCase, String type) {
        for (java.util.Map<String, Object> assertion : evalCase.assertions)
            if (type.equals(String.valueOf(assertion.get("type")))) return true;
        return false;
    }

    private static Path copyTree(Path from, Path to) throws Exception {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path path : walk.collect(java.util.stream.Collectors.toList())) {
                Path dest = to.resolve(from.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(dest);
                else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return to;
    }

    private static int run(String[] args) throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        System.setOut(new PrintStream(console, true, "UTF-8"));
        try {
            return EvalCli.run(args);
        } finally {
            System.setOut(original);
        }
    }

    private static String[] with(String[] base, String... more) {
        String[] out = Arrays.copyOf(base, base.length + more.length);
        System.arraycopy(more, 0, out, base.length, more.length);
        return out;
    }

    // ==================== 套件本身 ====================

    @Test public void bothContextSuitesAreBundledAndLeaveTheStrategyToTheCommandLine() throws Exception {
        assertTrue(Arrays.asList(EvalCli.BUNDLED_SUITES).contains("context-ab"));
        assertTrue(Arrays.asList(EvalCli.BUNDLED_SUITES).contains("context-c"));
        assertTrue(EvalCli.usage().contains("--suite context-ab --run"));
        List<String> ids = new ArrayList<String>();
        for (Path file : EvalCli.findCases(suite("context-ab"))) {
            EvalCase evalCase = EvalCase.load(file);
            ids.add(evalCase.id);
            assertTrue(evalCase.category, evalCase.category.startsWith("context-ab/"));
            assertTrue("每条都以任务正常结束、没有失败请求为前提: " + evalCase.id,
                    has(evalCase, "final_state") && has(evalCase, "no_failed_requests"));
            assertTrue("每条都要有可机器判定的交付断言: " + evalCase.id, has(evalCase, "file_contains"));
            assertFalse("用例配置里不写死策略：A / B 由命令行按臂给: " + evalCase.id,
                    evalCase.config.containsKey("context.preservePrefixCache") || evalCase.config.containsKey("toolResults.budget.enabled"));
            assertFalse("A/B 套件里不碰 microcompact：它是单独的 C 变量: " + evalCase.id,
                    evalCase.config.containsKey("microcompact.enabled"));
        }
        assertEquals(Arrays.asList(STACK, "grep-wide-output", "long-compaction", "long-log-scan", "multi-round-read-write"), ids);
        List<Path> c = EvalCli.findCases(suite("context-c"));
        assertEquals("microcompact 单独一套，一条用例", 1, c.size());
        EvalCase idle = EvalCase.load(c.get(0));
        assertEquals("idle-microcompact", idle.id);
        assertTrue(idle.category.startsWith("context-c/"));
        assertFalse("开不开 microcompact 由命令行按臂给，用例配置里不写", idle.config.containsKey("microcompact.enabled"));
    }

    /** 套件的设计建立在这些事实上：素材里的答案各只出现一次、位置与大小和用例注释里写的一致 */
    @Test public void theFixturesMatchTheFactsTheAssertionsRelyOn() throws Exception {
        Path root = suite("context-ab");
        // 大 grep：30 个文件、240 处登记，格式不同的那一处只出现一次
        int files = 0;
        StringBuilder sources = new StringBuilder();
        try (Stream<Path> walk = Files.walk(root.resolve("grep-wide-output/src"))) {
            for (Path path : walk.collect(java.util.stream.Collectors.toList()))
                if (Files.isRegularFile(path) && path.toString().endsWith(".java")) { files++; sources.append(read(path)).append('\n'); }
        }
        assertEquals(30, files);
        assertEquals(240, count(sources.toString(), "registerHandler("));
        assertEquals(1, count(sources.toString(), "\"HX-9F31-Q7\""));
        String odd = read(root.resolve("grep-wide-output/src/acme/report/Mod011.java"));
        assertEquals("那一处在第 6 行", 6, odd.substring(0, odd.indexOf("\"HX-9F31-Q7\"")).split("\n").length);

        // 长日志：约 19.8 万字符（7 页），3 条 ERROR 各只出现一次
        String log = read(root.resolve("long-log-scan/app.log"));
        assertTrue(log.length() > 180000 && log.length() < 210000);
        assertEquals(3, count(log, " ERROR "));
        for (String error : new String[]{"code=ERR-5103 txn=TX-000217", "code=ERR-5271 txn=TX-000864", "code=ERR-5308 txn=TX-001392"})
            assertEquals(error, 1, count(log, error));

        // 失败堆栈：根因在中间，后面还跟着上千字符；整份报告超过预算（2000）但不超过 12000
        String report = read(root.resolve("failed-stack-trace/crash-report.txt"));
        assertEquals(1, count(report, "errorCode=ORD-7391"));
        assertEquals(1, count(report, "OrderService.java:142"));
        assertTrue(report.length() > 2000 && report.length() <= 12000);
        assertTrue("B 只留结尾 1500 字符，所以根因后面至少要有 1500 字符",
                report.length() - report.indexOf("errorCode=ORD-7391") > 1500);
        assertTrue("crash.cmd 以非零码退出", read(root.resolve("failed-stack-trace/crash.cmd")).contains("exit /b 1"));
        for (int i = 1; i <= 6; i++)
            assertTrue(read(root.resolve("failed-stack-trace/step" + i + ".txt")).endsWith("校验码：CS-" + String.valueOf(i * 11111) + "\n"));

        // 多轮读写：都是不超过预算的小文件
        String part1 = read(root.resolve("multi-round-read-write/data/part1.txt")), part3 = read(root.resolve("multi-round-read-write/data/part3.txt")),
                part8 = read(root.resolve("multi-round-read-write/data/part8.txt"));
        assertTrue(part1.contains("编号：REG-2026-017") && part1.contains("合计：1465"));
        assertTrue(part3.contains("超时时间：timeout=25"));
        assertTrue(part8.contains("编号：REG-2026-136") && part8.contains("合计：8465"));
        for (int i = 1; i <= 8; i++)
            assertTrue("第 " + i + " 份不超过预算", read(root.resolve("multi-round-read-write/data/part" + i + ".txt")).length() <= 2000);
        String ini = read(root.resolve("multi-round-read-write/config.ini"));
        assertTrue(ini.contains("timeout=30") && ini.contains("port=8080"));
        assertTrue(read(root.resolve("multi-round-read-write/notes.txt")).contains("备注："));

        // 长压缩：五个合计加起来是 2600，错误码在 data2 的第 5 行
        int sum = 0;
        for (int i = 1; i <= 5; i++) {
            String data = read(root.resolve("long-compaction/data" + i + ".txt"));
            String line = data.substring(data.indexOf("合计：") + 3);
            sum += Integer.parseInt(line.substring(0, line.indexOf('\n')).trim());
            if (i == 2) assertTrue("错误码在 data2 的第 6 行（标题之后的第 5 条，靠近开头）",
                    data.split("\n")[5].startsWith("第5行 失败记录：申报被退回 code=ERR-2208"));
        }
        assertEquals(2600, sum);

        // C 套件：等待命令要等满一分钟以上
        assertTrue(read(suite("context-c").resolve("idle-microcompact/step1.txt")).contains("启动代码：BOOT-04242"));
        assertTrue(read(suite("context-c").resolve("idle-microcompact/wait.cmd")).contains("ping -n 71"));
    }

    // ==================== 关键错误保留率 ====================

    @Test public void keyErrorChecksAreCountedSeparatelyAndStillDecideWhetherTheCasePasses() throws Exception {
        EvalCase evalCase = load("context-ab", STACK);
        Path fixture = copyTree(evalCase.fixtureRoot(), tmp.newFolder("fixture").toPath());
        write(fixture.resolve("checksums.txt"), "CS-11111\nCS-22222\nCS-33333\nCS-44444\nCS-55555\nCS-66666\n");

        write(fixture.resolve("root-cause.txt"), ROOT_CAUSE);
        Result found = EvalEngine.evaluate(evalCase, EvalTrace.load(trace(DONE)), fixture);
        assertTrue(describe(found), found.passed());
        assertEquals(3, found.keyErrorsTotal());
        assertEquals(3, found.keyErrorsKept());

        // B 折叠后的样子：只剩结尾那一层 Caused by——异常类型还在，错误码和出错位置没了
        write(fixture.resolve("root-cause.txt"), "java.net.ConnectException: Connection refused: connect");
        Result folded = EvalEngine.evaluate(evalCase, EvalTrace.load(trace(DONE)), fixture);
        assertFalse(folded.passed());
        assertEquals("标了 keyError 的三条断言只过了一条", 1, folded.keyErrorsKept());
        int flagged = 0;
        for (EvalEngine.Check check : folded.checks) if (check.keyError) flagged++;
        assertEquals(3, flagged);

        Result control = EvalEngine.evaluate(load("context-ab", "multi-round-read-write"), EvalTrace.load(trace(DONE)), fixture);
        assertEquals("对照用例没有标 keyError 的断言：0 / 0", 0, control.keyErrorsTotal());
    }

    private int traces;

    private Path trace(String text) throws Exception {
        Path file = tmp.newFile("trace-" + (++traces) + ".jsonl").toPath();
        write(file, text + "\n");
        return file;
    }

    private static String describe(Result result) {
        StringBuilder out = new StringBuilder();
        for (EvalEngine.Check check : result.checks) if (!check.pass) out.append(check.rule).append(' ').append(check.detail).append("; ");
        return out.toString();
    }

    // ==================== 对比报告（手写轨迹） ====================

    private static final String PROBE_CASE = "id: probe\ncategory: context-ab/probe\nassertions:\n"
            + "  - {type: final_state, value: completed}\n"
            + "  - {type: file_contains, path: answer.txt, contains: \"HX-1\", keyError: true}\n"
            + "  - {type: file_contains, path: answer.txt, contains: \"ORD-2\", keyError: true}\n";
    private static final String COMPACT = "{\"type\":\"compaction\",\"status\":\"start\",\"ts\":3000}\n"
            + "{\"type\":\"compaction\",\"status\":\"end\",\"ts\":3400}\n";
    private static final String ANSWER = "{\"type\":\"assistant\",\"content\":\"完成\"}\n";

    private static String init(String name, boolean effective) {
        return "{\"type\":\"system\",\"subtype\":\"init\",\"context_strategy\":{\"name\":\"" + name + "\",\"budget_effective\":" + effective + "}}\n";
    }

    private static String cached(int input, int hit, long duration, long firstDelta) {
        return "{\"type\":\"request\",\"agent\":\"root\",\"finish_reason\":\"tool_calls\",\"ok\":true,\"input_tokens\":" + input
                + ",\"output_tokens\":10,\"cache_reported\":true,\"cache_hit_tokens\":" + hit + ",\"cache_miss_tokens\":" + (input - hit)
                + ",\"duration_ms\":" + duration + ",\"first_delta_ms\":" + firstDelta + ",\"ts\":1000}\n";
    }

    private static String plain(int input, long firstDelta) {
        return "{\"type\":\"request\",\"agent\":\"root\",\"finish_reason\":\"tool_calls\",\"ok\":true,\"input_tokens\":" + input
                + ",\"output_tokens\":10,\"duration_ms\":500,\"first_delta_ms\":" + firstDelta + ",\"ts\":1000}\n";
    }

    private static String finished(long duration) {
        return "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"duration_ms\":" + duration + ",\"num_turns\":4}\n";
    }

    private Path probeSuite() throws Exception {
        Path suite = tmp.newFolder().toPath();
        write(suite.resolve("probe/case.yaml"), PROBE_CASE);
        return suite;
    }

    /** 一臂：轨迹目录 + 它自己那次运行留下的 fixture（策略名写在轨迹的 init 事件里） */
    private Path arm(String name, String answer, String events) throws Exception {
        Path dir = tmp.newFolder(name).toPath();
        write(dir.resolve("traces/probe.jsonl"), events);
        write(dir.resolve("fixtures/probe/answer.txt"), answer);
        return dir;
    }

    @Test public void theComparisonReportSeparatesCompactionGainCacheLossAndTaskQuality() throws Exception {
        Path suite = probeSuite();
        Path a = arm("a", "HX-1 ORD-2\n", init("A 前缀稳定", false) + cached(9000, 4500, 1000, 120) + cached(3000, 1500, 900, -1)
                + COMPACT + COMPACT + ANSWER + finished(20000));
        Path b = arm("b", "HX-1\n", init("B 有界历史", true) + cached(3000, 300, 800, 210) + cached(3000, 700, 700, -1)
                + COMPACT + "{\"type\":\"microcompact\",\"cleaned\":1}\n" + ANSWER + finished(14000));
        Path out = tmp.newFolder("report").toPath();
        assertEquals("B 臂没过：退出码 1", 1, run(new String[]{"--suite", suite.toString(), "--trace-a", a.resolve("traces").toString(),
                "--trace-b", b.resolve("traces").toString(), "--out", out.toString()}));
        String summary = read(out.resolve("summary.md"));
        assertTrue(summary, summary.contains("- 上下文策略（子进程 init 事件报的实际值）：本臂 A 前缀稳定（1 例）；B 臂 B 有界历史（1 例）"));
        assertTrue(summary, summary.contains("## 上下文策略对比（A/B）"));
        assertTrue(summary, summary.contains("A 臂 `A 前缀稳定（1 例）`，B 臂 `B 有界历史（1 例）`"));
        assertTrue(summary, summary.contains("| probe | 2/1 | 9000/3000 | 12000/6000 | 6000/1000 | 50.0%/16.7% | 120/210 | 1.9/1.5 | 20.0/14.0 | PASS/FAIL | 2/2 : 1/2 |"));
        assertTrue(summary, summary.contains("- 压缩收益：压缩 A 2 次 / B 1 次（B−A -1）；峰值输入 token 合计 A 9000 / B 3000；"
                + "输入 token 合计 A 12000 / B 6000（B−A -6000）"));
        assertTrue(summary, summary.contains("- 缓存损失：缓存命中 token A 6000 / B 1000（B−A -5000），命中率 A 50.0% / B 16.7%"
                + "（只算报了缓存字段的请求：A 2 次 / B 2 次）"));
        assertTrue(summary, summary.contains("- 任务质量：通过 A 1/1 / B 0/1；关键错误保留 A 2/2 / B 1/2；A 过 B 不过：probe；A 不过 B 过：无"));
        assertFalse("只评估轨迹、没有 --run：不做配置核对", summary.contains("[警告]"));
        assertTrue(summary, summary.contains("- [提示] microcompact 在这一组里清理过旧工具结果（A 0 条 / B 1 条）：它改的是持久会话，"
                + "关掉开关不会恢复；microcompact 是单独的 C 变量，不该混进 A/B 对比里归因"));

        JsonObject results = new JsonParser().parseString(read(out.resolve("results.json"))).getAsJsonObject();
        assertEquals("A 前缀稳定（1 例）", results.get("contextStrategy").getAsString());
        assertEquals("B 有界历史（1 例）", results.get("contextStrategyB").getAsString());
        JsonObject probe = results.getAsJsonArray("cases").get(0).getAsJsonObject();
        assertEquals("A 前缀稳定", probe.get("contextStrategy").getAsString());
        assertEquals("B 有界历史", probe.get("contextStrategyB").getAsString());
        assertEquals(2, probe.get("keyErrorsKept").getAsInt());
        assertEquals(2, probe.get("keyErrorsTotal").getAsInt());
        assertEquals(1, probe.get("keyErrorsKeptB").getAsInt());
        assertEquals(2, probe.get("keyErrorsTotalB").getAsInt());
        JsonObject metrics = probe.getAsJsonObject("metrics");
        assertEquals("有 B 臂时逐项度量记的是 B（当前结果）", 3000, metrics.get("peakInputTokens").getAsInt());
        assertEquals(1000, metrics.get("cacheHitTokens").getAsInt());
        assertEquals(5000, metrics.get("cacheMissTokens").getAsInt());
        assertEquals(2, metrics.get("cacheReportedRequests").getAsInt());
        assertEquals(1500, metrics.get("modelMillis").getAsInt());
        assertEquals(1, metrics.get("microcompactCleaned").getAsInt());
    }

    /** 配置核对的三种毛病与两种正常：单条判定不依赖子进程，直接给「子进程报的策略名 + 叠加后的配置」 */
    @Test public void strategyChecksNameAFakeOnSetupAnUnreportedChildAndAMismatch() throws Exception {
        Config bounded = config("context.preservePrefixCache=false\ntoolResults.budget.enabled=true\n");
        assertNull("B 配置得当、子进程也报 B：没有问题", EvalCli.strategyCheck("c", "B 有界历史", bounded));
        assertNull("出厂配置（预算没开）：没有可压住的东西", EvalCli.strategyCheck("c", "A 前缀稳定", config("# 出厂默认\n")));

        String masked = EvalCli.strategyCheck("c", "A 前缀稳定", config("toolResults.budget.enabled=true\n"));
        assertTrue(masked, masked.startsWith("c：这一臂的配置是假开启——toolResults.budget.enabled=true，但 context.preservePrefixCache 没有设成 false"));
        assertTrue(masked, masked.contains("实际跑的是「A 前缀稳定」。要跑策略 B 请加 --config context.preservePrefixCache=false"));

        String unreported = EvalCli.strategyCheck("c", "", bounded);
        assertTrue(unreported, unreported.startsWith("c：子进程的 init 事件没有报上下文策略"));

        String mismatch = EvalCli.strategyCheck("c", "A 前缀稳定", bounded);
        assertTrue(mismatch, mismatch.contains("子进程实际装的是「A 前缀稳定」，按命令行配置算应该是「B 有界历史」"));
    }

    private Config config(String lines) throws Exception {
        Path dir = tmp.newFolder().toPath();
        write(dir.resolve("config.properties"), lines);
        return Config.load(dir);
    }

    @Test public void cacheIsReportedAsNotComparableWhenTheApiNeverReportsIt() throws Exception {
        Path suite = probeSuite();
        Path a = arm("a2", "HX-1 ORD-2\n", init("A 前缀稳定", false) + plain(9000, 120) + ANSWER + finished(9000));
        Path b = arm("b2", "HX-1 ORD-2\n", init("B 有界历史", true) + plain(6000, 130) + ANSWER + finished(8000));
        Path out = tmp.newFolder("report2").toPath();
        run(new String[]{"--suite", suite.toString(), "--trace-a", a.resolve("traces").toString(),
                "--trace-b", b.resolve("traces").toString(), "--out", out.toString()});
        String summary = read(out.resolve("summary.md"));
        assertTrue(summary, summary.contains("| probe | 0/0 | 9000/6000 | 9000/6000 | 未报/未报 | -/- | 120/130 |"));
        assertTrue(summary, summary.contains("- 缓存损失：接口没有报缓存字段（prompt_cache_hit_tokens / cached_tokens），缓存无法比较"
                + "——前缀稳定的收益在这里看不出来"));
        assertFalse("没有 microcompact 事件就不提它", summary.contains("microcompact 在这一组里清理过"));
        assertFalse("没报就不编一个命中率出来", summary.contains("），命中率 A"));
    }

    /** B 臂的文件断言对着它自己那次运行改过的 fixture 判；没有这个目录才退回套件里没动过的素材 */
    @Test public void theSecondArmIsJudgedAgainstItsOwnRunFixture() throws Exception {
        Path suite = probeSuite();
        EvalCase evalCase = EvalCase.load(suite.resolve("probe/case.yaml"));
        Path run = tmp.newFolder("run").toPath();
        write(run.resolve("traces/probe.jsonl"), RESULT);
        write(run.resolve("fixtures/probe/answer.txt"), "HX-1 ORD-2\n");
        Path expected = run.resolve("fixtures/probe").toAbsolutePath().normalize();
        assertEquals(expected, EvalCli.runFixtureOf(run.resolve("traces"), evalCase).toAbsolutePath().normalize());
        assertEquals("轨迹是单个文件时也认它旁边的 fixtures", expected,
                EvalCli.runFixtureOf(run.resolve("traces/probe.jsonl"), evalCase).toAbsolutePath().normalize());
        assertEquals("没有 fixtures 目录：退回套件素材", evalCase.fixtureRoot().toAbsolutePath().normalize(),
                EvalCli.runFixtureOf(tmp.newFolder("nowhere").toPath(), evalCase).toAbsolutePath().normalize());

        Path a = arm("a3", "HX-1 ORD-2\n", init("A 前缀稳定", false) + ANSWER + finished(5000));
        Path b = arm("b3", "HX-1 ORD-2\n", init("B 有界历史", true) + ANSWER + finished(5000));
        Path out = tmp.newFolder("report3").toPath();
        assertEquals("两臂的交付都在：都过", 0, run(new String[]{"--suite", suite.toString(), "--trace-a", a.resolve("traces").toString(),
                "--trace-b", b.resolve("traces").toString(), "--out", out.toString()}));
        assertTrue(read(out.resolve("summary.md")).contains("| PASS/PASS | 2/2 : 2/2 |"));

        // 同样的 B 轨迹，但它旁边没有留 fixture（拿录好的轨迹来对比的那种情况）：套件素材里没有 answer.txt
        copyTree(b.resolve("traces"), a.resolve("siblingless/traces"));
        Path out2 = tmp.newFolder("report4").toPath();
        assertEquals(1, run(new String[]{"--suite", suite.toString(), "--trace-a", a.resolve("traces").toString(),
                "--trace-b", a.resolve("siblingless/traces").toString(), "--out", out2.toString()}));
        String summary = read(out2.resolve("summary.md"));
        assertTrue(summary, summary.contains("| PASS/FAIL |"));
        assertTrue("套件素材里没有 answer.txt：actualChars=0", summary.contains("expected=ORD-2 actualChars=0"));
    }

    // ==================== 真跑（本机脚本化模型） ====================

    private static String text(JsonObject message) {
        return message.has("content") && message.get("content").isJsonPrimitive() ? message.get("content").getAsString() : "";
    }

    private static String role(JsonObject message) {
        return message.has("role") && message.get("role").isJsonPrimitive() ? message.get("role").getAsString() : "";
    }

    private static MockResponse sse(JsonObject delta, String finish, String body) {
        // usage 跟着请求大小走：后面请求大小一变，峰值输入 token 就量得出来；带 DeepSeek 口径的缓存字段
        int input = Math.max(1, body.length() / 4), hit = input / 2;
        String usage = "{\"prompt_tokens\":" + input + ",\"completion_tokens\":10,\"prompt_cache_hit_tokens\":" + hit
                + ",\"prompt_cache_miss_tokens\":" + (input - hit) + "}";
        String stream = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":" + usage + "}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream);
    }

    /** 结束核验是独立的只读请求（非流式）：按 StopGate.parse 的要求回执 */
    private static MockResponse review(JsonArray messages) {
        JsonObject data = JsonParser.parseString(text(messages.get(1).getAsJsonObject())).getAsJsonObject();
        JsonObject answer = new JsonObject();
        for (String key : new String[]{"taskId", "ticket", "version"}) answer.add(key, data.get(key));
        answer.addProperty("status", "completed");
        answer.addProperty("kind", "task");
        answer.addProperty("reason", "脚本核验");
        answer.addProperty("nextStep", "");
        JsonArray refs = new JsonArray();
        refs.add("reply");
        for (JsonElement item : data.getAsJsonArray("receipts")) {
            JsonObject receipt = item.getAsJsonObject();
            if (receipt.get("ok").getAsBoolean()) { refs.add(receipt.get("ref")); break; }
        }
        answer.add("evidence", refs);
        JsonObject message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", answer.toString());
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", "stop");
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject envelope = new JsonObject();
        envelope.add("choices", choices);
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(envelope.toString());
    }

    private static JsonObject call(String id, String name, JsonObject arguments) {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", new Gson().toJson(arguments));
        JsonObject call = new JsonObject();
        call.addProperty("index", 0);
        call.addProperty("id", id);
        call.addProperty("type", "function");
        call.add("function", function);
        JsonArray calls = new JsonArray();
        calls.add(call);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        return delta;
    }

    private static JsonObject args(String key, String value) {
        JsonObject arguments = new JsonObject();
        arguments.addProperty(key, value);
        return arguments;
    }

    /** 不调工具、直接作答 */
    private static final class Eager extends Dispatcher {
        @Override public MockResponse dispatch(RecordedRequest request) {
            String body = request.getBody().readUtf8();
            JsonArray messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
            if (text(messages.get(0).getAsJsonObject()).startsWith(com.minion.core.agent.StopGate.SYSTEM)) return review(messages);
            JsonObject delta = new JsonObject();
            delta.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            return sse(delta, "stop", body);
        }
    }

    /**
     * 真实子进程（EvalCli --run → minion -p）跑一遍：报告里这一臂的策略名取自子进程 init 事件报的实际值；
     * 配置写成假开启（--config 的键名写错，评测不认识写错的键也不报错）时报告要点醒
     */
    @Test public void aFakeOnConfigurationIsFlaggedAndACorrectOneIsLabelledB() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Eager());
        server.start();
        try {
            Path suite = tmp.newFolder("suite-run").toPath();
            write(suite.resolve("single/case.yaml"), "id: single\nprompt: 直接回复\nassertions:\n"
                    + "  - {type: final_state, value: completed}\n  - {type: no_failed_requests}\n");
            Path adjacent = Config.jarDir().resolve(Config.EXTERNAL_FILE_NAME);
            byte[] adjacentBefore = Files.exists(adjacent) ? Files.readAllBytes(adjacent) : null;
            String[] common = {"--suite", suite.toString(), "--run", "--config", "model.url=" + server.url("/chat/completions"),
                    "--config", "model.key=test-key", "--config", "model.thinking=false", "--config", "model.name=test-model"};

            Path typo = tmp.newFolder("typo").toPath();
            assertEquals(0, run(with(common, "--out", typo.toString(), "--config", "context.preservePrefixCacheX=false",
                    "--config", "toolResults.budget.enabled=true")));
            String flagged = read(typo.resolve("summary.md"));
            assertTrue(flagged, flagged.contains("- 上下文策略（子进程 init 事件报的实际值）：本臂 A 前缀稳定（1 例）"));
            assertTrue(flagged, flagged.contains("- [警告] single：这一臂的配置是假开启——toolResults.budget.enabled=true，"
                    + "但 context.preservePrefixCache 没有设成 false"));
            assertTrue(flagged, flagged.contains("要跑策略 B 请加 --config context.preservePrefixCache=false"));

            Path correct = tmp.newFolder("correct").toPath();
            assertEquals(0, run(with(common, "--out", correct.toString(), "--config", "context.preservePrefixCache=false",
                    "--config", "toolResults.budget.enabled=true")));
            String clean = read(correct.resolve("summary.md"));
            assertTrue(clean, clean.contains("- 上下文策略（子进程 init 事件报的实际值）：本臂 B 有界历史（1 例）"));
            assertFalse(clean, clean.contains("[警告]"));
            JsonObject results = new JsonParser().parseString(read(correct.resolve("results.json"))).getAsJsonObject();
            assertEquals("B 有界历史（1 例）", results.get("contextStrategy").getAsString());
            JsonObject single = results.getAsJsonArray("cases").get(0).getAsJsonObject();
            assertEquals("B 有界历史", single.get("contextStrategy").getAsString());
            assertEquals("子进程报的缓存字段一路记到了 results.json", 1, single.getAsJsonObject("metrics").get("cacheReportedRequests").getAsInt());
            if (adjacentBefore != null) assertArrayEquals("--config 不能改写 jar 同目录的 config.properties", adjacentBefore,
                    Files.readAllBytes(adjacent));
        } finally {
            server.shutdown();
        }
    }

    /**
     * 脚本模型跑失败堆栈用例，两种配置各一遍（真实无界面入口），再拿两份轨迹出对比报告。
     * 脚本定死：跑失败命令 → 读 6 份材料 → 看上下文里还有没有根因，有就照写、没有就写找不到 → 写校验码 → 作答。
     * A（前缀稳定）失败的输出整段保留，根因在；B（有界历史）滑出保护窗后只剩结尾 1500 字符，根因被折掉。
     */
    @Test public void scriptedRunsKeepTheFailedOutputOnlyInThePrefixStableArm() throws Exception {
        MockWebServer server = new MockWebServer();
        Probe model = new Probe();
        server.setDispatcher(model);
        server.start();
        String previousDir = System.getProperty("user.dir");
        try {
            EvalCase evalCase = load("context-ab", STACK);
            Path suite = tmp.newFolder("suite-ab").toPath();
            copyTree(evalCase.fixtureRoot(), suite.resolve(STACK));
            Path a = armDir("arm-a"), b = armDir("arm-b");
            Path traceA = runArm(evalCase, a, server.url("/chat/completions").toString(), previousDir,
                    "context.preservePrefixCache=true", "toolResults.budget.enabled=true");
            int requestsA = model.bodies.size();
            Path traceB = runArm(evalCase, b, server.url("/chat/completions").toString(), previousDir,
                    "context.preservePrefixCache=false", "toolResults.budget.enabled=true");
            List<String> armA = new ArrayList<String>(model.bodies.subList(0, requestsA)), armB = new ArrayList<String>(model.bodies.subList(requestsA, model.bodies.size()));

            for (String body : armA) assertFalse("A 臂里失败输出整段保留，不折叠", body.contains("已折叠"));
            assertTrue("A 臂最后一次带工具结果的请求里根因还在", lastToolBody(armA).contains("ORD-7391"));
            boolean folded = false;
            for (String body : armB) if (body.contains("[失败工具输出已折叠；保留结尾错误]")) folded = true;
            assertTrue("B 臂：滑出保护窗后失败输出只剩结尾 1500 字符", folded);
            assertFalse("根因被折掉了", lastToolBody(armB).contains("ORD-7391"));
            assertTrue(read(a.resolve("fixtures").resolve(STACK).resolve("root-cause.txt")).contains("ORD-7391"));
            assertEquals(LOST, read(b.resolve("fixtures").resolve(STACK).resolve("root-cause.txt")).trim());

            Path report = tmp.newFolder("report-ab").toPath();
            assertEquals("B 臂没过：退出码 1", 1, run(new String[]{"--suite", suite.toString(), "--trace-a", traceA.getParent().toString(),
                    "--trace-b", traceB.getParent().toString(), "--out", report.toString()}));
            String summary = read(report.resolve("summary.md"));
            assertTrue(summary, summary.contains("A 臂 `A 前缀稳定（1 例）`，B 臂 `B 有界历史（1 例）`"));
            assertTrue(summary, summary.contains("| " + STACK + " | "));
            assertTrue(summary, summary.contains("| PASS/FAIL | 3/3 : 0/3 |"));
            assertTrue(summary, summary.contains("关键错误保留 A 3/3 / B 0/3；A 过 B 不过：" + STACK + "；A 不过 B 过：无"));
            assertFalse(summary, summary.contains("接口没有报缓存字段"));
            EvalTrace.Metrics ma = EvalTrace.load(traceA).metrics(), mb = EvalTrace.load(traceB).metrics();
            assertTrue("A 臂后来的请求带着整段失败输出，峰值更高：A " + ma.peakInputTokens + " / B " + mb.peakInputTokens,
                    ma.peakInputTokens > mb.peakInputTokens);
            assertEquals("两臂都没有 microcompact 事件", 0, ma.microcompactCleaned + mb.microcompactCleaned);
            assertEquals("脚本模型每次都报缓存字段：请求数 = 报了缓存的请求数", ma.requests, ma.cacheReportedRequests);
            assertEquals(mb.requests, mb.cacheReportedRequests);
        } finally {
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    private static String lastToolBody(List<String> bodies) {
        for (int i = bodies.size() - 1; i >= 0; i--) if (bodies.get(i).contains("\"role\":\"tool\"")) return bodies.get(i);
        return "";
    }

    private Path armDir(String name) throws Exception { return tmp.newFolder(name).toPath(); }

    /** 真实无界面入口跑一臂：工作目录就是这一臂的 fixture 拷贝，stream-json 输出存成轨迹 */
    private Path runArm(EvalCase evalCase, Path arm, String modelUrl, String previousDir, String... config) throws Exception {
        Path work = copyTree(evalCase.fixtureRoot(), arm.resolve("fixtures").resolve(STACK));
        Path home = tmp.newFolder(arm.getFileName() + "-home").toPath();
        write(home.resolve("config.properties"), "model.url=" + modelUrl + "\nmodel.key=test-key\nmodel.name=test-model\nmodel.thinking=false\n");
        List<String> argv = new ArrayList<String>(Arrays.asList("-p", evalCase.prompt, "--output-format", "stream-json",
                "--permission-mode", "bypassPermissions"));
        for (String setting : config) { argv.add("--config"); argv.add(setting); }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setProperty("user.dir", work.toString());
        try {
            int exit = new HeadlessRunner(MinionCli.parse(argv.toArray(new String[0])), home,
                    new StreamJsonProtocol(new PrintStream(out, true, "UTF-8"), true)).run();
            assertEquals("这一臂应以 0 退出；输出：\n" + out.toString("UTF-8"), 0, exit);
        } finally {
            System.setProperty("user.dir", previousDir);
        }
        Path trace = arm.resolve("traces").resolve(STACK + ".jsonl");
        write(trace, out.toString("UTF-8"));
        return trace;
    }

    /** 脚本模型（按对话进行到第几步决定回什么，不看提示词）：跑失败命令 → 读 6 份材料 → 看根因还在不在 → 写两份答案 → 作答 */
    private static final class Probe extends Dispatcher {
        final List<String> bodies = new CopyOnWriteArrayList<String>();

        @Override public MockResponse dispatch(RecordedRequest request) {
            String body = request.getBody().readUtf8();
            bodies.add(body);
            JsonArray messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
            if (text(messages.get(0).getAsJsonObject()).startsWith(com.minion.core.agent.StopGate.SYSTEM)) return review(messages);
            int turns = 0;
            StringBuilder toolText = new StringBuilder();
            for (JsonElement element : messages) {
                JsonObject message = element.getAsJsonObject();
                if ("assistant".equals(role(message))) turns++;
                if ("tool".equals(role(message))) toolText.append(text(message)).append('\n');
            }
            if (turns == 0) return sse(call("c-" + turns, "Bash", args("command", "./crash.cmd")), "tool_calls", body);
            if (turns <= 6) return sse(call("c-" + turns, "Read", args("path", "step" + turns + ".txt")), "tool_calls", body);
            if (turns == 7 || turns == 8) {
                JsonObject arguments = new JsonObject();
                arguments.addProperty("path", turns == 7 ? "root-cause.txt" : "checksums.txt");
                arguments.addProperty("content", turns == 7 ? (toolText.indexOf("ORD-7391") >= 0 ? ROOT_CAUSE : LOST)
                        : "CS-11111\nCS-22222\nCS-33333\nCS-44444\nCS-55555\nCS-66666\n");
                return sse(call("c-" + turns, "Write", arguments), "tool_calls", body);
            }
            JsonObject delta = new JsonObject();
            delta.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            return sse(delta, "stop", body);
        }
    }
}
