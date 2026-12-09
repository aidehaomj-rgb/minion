package com.minion.core.eval;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.ModelConfig;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 技能金样例评测（2026-12-07 内网效能升级 W10）：{@code minion eval skill}。真实模型换成 MockWebServer 上的脚本——
 * 按对话进行到第几轮决定回什么（先加载技能、再调工具、最后答复），跑通 golden.json 的通过与失败用例并产出报告。
 * 另有只评估手写轨迹的用例（不起模型）：断言怎么判、金样例文件写坏了怎么说。
 */
public class SkillGoldenEvalTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SKILL = ScriptedSkillModel.SKILL;
    private static final String GOLDEN = "{\"cases\":["
            + "{\"name\":\"登记发票\",\"input\":\"帮我把这张发票登记了：发票号 2026-77\",\"expectedContains\":[\"发票号 2026-77\"],\"requiredTools\":[\"Write\"]},"
            + "{\"name\":\"不调技能\",\"input\":\"不调技能：随便答一句\",\"expectedContains\":[\"发票号 2026-77\"]},"
            + "{\"name\":\"用错工具\",\"input\":\"用错工具：把这张发票登记了\",\"expectedContains\":[\"发票号 2026-77\"],\"requiredTools\":[\"Write\"]}"
            + "]}";

    private int roots;

    /** 建一个技能目录（SKILL.md + golden.json），返回技能目录的父目录（当 --skills-root 用）；同一个用例里可以建多份 */
    private Path skillWithGolden(String golden) throws Exception {
        Path root = tmp.newFolder("skills" + (roots++)).toPath();
        Path skill = Files.createDirectories(root.resolve(SKILL));
        Files.write(skill.resolve("SKILL.md"), ("---\nname: " + SKILL + "\ndescription: 登记发票的示例技能（评测用）\n---\n"
                + "登记发票先核对发票号，再写进 out.txt。\n").getBytes(StandardCharsets.UTF_8));
        Files.write(skill.resolve("golden.json"), golden.getBytes(StandardCharsets.UTF_8));
        return root;
    }

    private static int run(String[] args, ByteArrayOutputStream console, ByteArrayOutputStream errors) throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        System.setOut(new PrintStream(console, true, "UTF-8"));
        System.setErr(new PrintStream(errors, true, "UTF-8"));
        try {
            return EvalCli.run(args);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    private static JsonObject results(Path out) throws Exception {
        return new JsonParser().parseString(new String(Files.readAllBytes(out.resolve("results.json")),
                StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String read(Path file) throws Exception {
        return Files.isRegularFile(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                : "(没有 " + file.getFileName() + ")";
    }

    private static JsonObject caseAt(JsonObject results, int index) {
        return results.getAsJsonArray("cases").get(index).getAsJsonObject();
    }

    /** 按 id 找用例：报告里的顺序是按路径字符串排的（invoice-demo-2 会排在 invoice-demo 前面），别按下标找 */
    private static JsonObject caseById(JsonObject results, String id) {
        for (JsonElement item : results.getAsJsonArray("cases"))
            if (id.equals(item.getAsJsonObject().get("id").getAsString())) return item.getAsJsonObject();
        throw new AssertionError("报告里没有用例 " + id + "：" + results.getAsJsonArray("cases"));
    }

    private static boolean check(JsonObject item, String rule) {
        for (JsonElement check : item.getAsJsonArray("checks"))
            if (rule.equals(check.getAsJsonObject().get("rule").getAsString()))
                return check.getAsJsonObject().get("pass").getAsBoolean();
        return false;
    }

    // ==================== 真跑（脚本化模型） ====================

    @Test
    public void goldenCasesRunAgainstTheModelAndProduceAReport() throws Exception {
        MockWebServer server = new MockWebServer();
        ScriptedSkillModel model = new ScriptedSkillModel();
        server.setDispatcher(model);
        server.start();
        try {
            Path skills = skillWithGolden(GOLDEN);
            Path out = tmp.newFolder("out").toPath();
            ByteArrayOutputStream console = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
            int exit = run(new String[]{"skill", SKILL, "--skills-root", skills.toString(), "--run",
                    "--out", out.toString(), "--config", "model.url=" + server.url("/chat/completions"),
                    "--config", "model.key=test-key", "--config", "model.thinking=false",
                    "--config", "model.name=test-model"}, console, errors);
            // 子进程拿密钥走的是环境变量（MINION_CONFIG），不是命令行：拿没拿到，看它发请求时带的 Authorization
            assertFalse("子进程一个请求都没发", model.authorizations.isEmpty());
            for (String authorization : model.authorizations)
                assertEquals("子进程要带着 --config model.key 给的密钥发请求", "Bearer test-key", authorization);
            String report = read(out.resolve("summary.md"));
            String printed = new String(console.toByteArray(), StandardCharsets.UTF_8);
            String stderr = new String(errors.toByteArray(), StandardCharsets.UTF_8);
            assertEquals("三例里两例该失败；报告：\n" + report + "\n控制台：\n" + printed + "\nstderr：\n" + stderr
                    + "\nresults：\n" + read(out.resolve("results.json")), 1, exit);

            JsonObject results = results(out);
            assertEquals("skill:invoice-demo", results.get("suite").getAsString());
            assertEquals(3, results.get("total").getAsInt());
            assertEquals("通过的那一例要是登记发票（模型加载技能 → Write → 作答）；报告：\n" + report + "\nresults：\n"
                    + read(out.resolve("results.json")) + "\nstderr：\n" + stderr + "\n子进程 stderr：\n"
                    + tail(out.resolve("traces/invoice-demo.err.log"), true) + "\n子进程 stderr（末尾）：\n"
                    + tail(out.resolve("traces/invoice-demo.err.log"), false) + "\n子进程轨迹：\n"
                    + tail(out.resolve("traces/invoice-demo.jsonl"), false), 1, results.get("passed").getAsInt());
            JsonObject skill = results.getAsJsonArray("skills").get(0).getAsJsonObject();
            assertEquals(SKILL, skill.get("name").getAsString());
            assertEquals(3, skill.get("cases").getAsInt());
            assertEquals(2, skill.get("hit").getAsInt());
            assertEquals(0.6667, skill.get("hitRate").getAsDouble(), 0.0001);

            JsonObject happy = caseById(results, "invoice-demo");
            assertEquals(SKILL, happy.get("skill").getAsString());
            assertTrue(happy.get("passed").getAsBoolean());
            assertTrue(happy.get("skillHit").getAsBoolean());
            assertTrue(check(happy, "skill_hit"));
            assertTrue(check(happy, "required_tool"));
            assertTrue(check(happy, "final_contains"));

            JsonObject noSkill = caseById(results, "invoice-demo-2");
            assertFalse(noSkill.get("passed").getAsBoolean());
            assertFalse("没加载技能：答对了也不算命中", noSkill.get("skillHit").getAsBoolean());
            assertFalse(check(noSkill, "skill_hit"));
            assertTrue(check(noSkill, "final_contains"));

            JsonObject wrongTool = caseById(results, "invoice-demo-3");
            assertFalse(wrongTool.get("passed").getAsBoolean());
            assertTrue(wrongTool.get("skillHit").getAsBoolean());
            assertFalse("requiredTools 里写了 Write，却用了 Read", check(wrongTool, "required_tool"));

            assertTrue(report, report.contains("- 技能 `invoice-demo`：金样例 3 例，技能命中 2 （命中率 67%）"));
            assertTrue(report, report.contains("FAIL skill_hit: skill=invoice-demo hit=false"));
            assertTrue(report, report.contains("FAIL required_tool: tool=Write"));
            assertTrue(printed, printed.contains("通过 1/3"));
            assertTrue(printed, printed.contains("技能 invoice-demo 命中 2/3（命中率 67%）"));
            // 每个金样例一个无界面子进程：轨迹与 fixture 各一份，fixture 里带着这个技能（子进程的工作区里看得到它）
            assertTrue(Files.isRegularFile(out.resolve("traces/invoice-demo.jsonl")));
            assertTrue(Files.isRegularFile(out.resolve("fixtures/invoice-demo/skills/invoice-demo/SKILL.md")));
            assertTrue(Files.isRegularFile(out.resolve("fixtures/invoice-demo/out.txt")));
        } finally {
            server.shutdown();
        }
    }

    // ==================== 只评估轨迹（不起模型） ====================

    @Test
    public void recordedTracesAreJudgedWithoutRunningAModel() throws Exception {
        Path skills = skillWithGolden(GOLDEN);
        Path traces = tmp.newFolder("traces").toPath();
        List<String> loaded = new ArrayList<String>();
        loaded.add(progress("c1", "Skill", "start", "{\"name\":\"invoice-demo\"}"));
        loaded.add(progress("c1", "Skill", "success", "已加载技能 invoice-demo"));
        loaded.add(progress("c2", "Write", "start", "{\"path\":\"out.txt\"}"));
        loaded.add(progress("c2", "Write", "success", "ok"));
        loaded.add("{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\"登记好了，\"}");
        loaded.add("{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\" 发票号\\n2026-77 已写入。\"}");
        loaded.add("{\"type\":\"result\",\"subtype\":\"success\",\"duration_ms\":900,\"num_turns\":3,\"is_error\":false}");
        // 调了 Skill 但没加载成功（技能不存在 / 只许用户显式调用）：不算命中
        List<String> failedLoad = new ArrayList<String>();
        failedLoad.add(progress("c1", "Skill", "start", "{\"name\":\"invoice-demo\"}"));
        failedLoad.add(progress("c1", "Skill", "error", "未找到技能: invoice-demo"));
        failedLoad.add(progress("c2", "Write", "start", "{\"path\":\"out.txt\"}"));
        failedLoad.add("{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\"发票号 2026-77\"}");
        failedLoad.add("{\"type\":\"result\",\"subtype\":\"success\",\"duration_ms\":900,\"num_turns\":2,\"is_error\":false}");
        write(traces.resolve("invoice-demo.jsonl"), loaded);
        write(traces.resolve("invoice-demo-2.jsonl"), java.util.Arrays.asList(
                "{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\"发票号 2026-77\"}",
                "{\"type\":\"result\",\"subtype\":\"success\",\"duration_ms\":100,\"num_turns\":1,\"is_error\":false}"));
        write(traces.resolve("invoice-demo-3.jsonl"), failedLoad);

        Path out = tmp.newFolder("out").toPath();
        ByteArrayOutputStream console = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
        int exit = run(new String[]{"skill", SKILL, "--skills-root", skills.toString(), "--trace-a", traces.toString(),
                "--out", out.toString()}, console, errors);
        assertEquals(1, exit);
        JsonObject results = results(out);
        JsonObject happy = caseById(results, "invoice-demo");
        assertTrue(String.valueOf(happy.get("checks")), happy.get("passed").getAsBoolean());
        assertTrue("空白不敏感：期望文字里没有换行，回复里有", check(happy, "final_contains"));
        assertTrue(check(happy, "skill_hit"));
        assertTrue(check(happy, "required_tool"));
        JsonObject noSkill = caseById(results, "invoice-demo-2");
        assertFalse(check(noSkill, "skill_hit"));
        assertFalse(noSkill.get("passed").getAsBoolean());
        JsonObject failed = caseById(results, "invoice-demo-3");
        assertFalse("调了但加载失败不算命中", check(failed, "skill_hit"));
        assertTrue(check(failed, "required_tool"));
        assertEquals(1, results.getAsJsonArray("skills").get(0).getAsJsonObject().get("hit").getAsInt());
        assertTrue(new String(console.toByteArray(), StandardCharsets.UTF_8)
                .contains("技能 " + SKILL + " 命中 1/3（命中率 33%）"));
    }

    /** 输入自己就是显式调用（/技能名 或 /skill 技能名）：算命中，不要求模型再加载一次 */
    @Test
    public void anExplicitInvocationInTheInputCountsAsAHit() throws Exception {
        Path skills = skillWithGolden("{\"cases\":[{\"name\":\"显式调用\",\"input\":\"/skill " + SKILL
                + " 2026-77\",\"expectedContains\":[\"发票号\"]}]}");
        Path traces = tmp.newFolder("traces").toPath();
        write(traces.resolve("invoice-demo.jsonl"), java.util.Arrays.asList(
                "{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\"发票号 2026-77\"}",
                "{\"type\":\"result\",\"subtype\":\"success\",\"duration_ms\":100,\"num_turns\":1,\"is_error\":false}"));
        Path out = tmp.newFolder("out").toPath();
        assertEquals(0, run(new String[]{"skill", SKILL, "--skills-root", skills.toString(), "--trace-a",
                traces.toString(), "--out", out.toString()}, new ByteArrayOutputStream(), new ByteArrayOutputStream()));
        assertTrue(results(out).get("passed").getAsInt() == 1);
        assertTrue(com.minion.core.eval.EvalEngine.invokesSkill("/" + SKILL + " 参数", SKILL));
        assertTrue(com.minion.core.eval.EvalEngine.invokesSkill("/Skill invoice-demo", SKILL));
        assertFalse(com.minion.core.eval.EvalEngine.invokesSkill("/skill-eval invoice-demo", SKILL));
        assertFalse(com.minion.core.eval.EvalEngine.invokesSkill("请用 invoice-demo 技能", SKILL));
    }

    // ==================== 金样例文件写坏了 ====================

    @Test
    public void aBrokenGoldenFileIsReportedBeforeAnythingRuns() throws Exception {
        String[][] broken = {
                {"{\"cases\":[{\"name\":\"a\",\"input\":\"x\"}]}", "expectedContains"},
                {"{\"cases\":[]}", "1 到 100"},
                {"{\"nope\":1}", "cases 数组"},
                {"not json", "不是合法 JSON"},
                {"{\"cases\":[{\"name\":\"a\",\"input\":\"x\",\"expectedContains\":[\"y\"]},{\"name\":\"a\",\"input\":\"z\",\"expectedContains\":[\"y\"]}]}",
                        "name 重复"},
                {"{\"cases\":[{\"name\":\"a\",\"input\":\"x\",\"expectedContains\":\"y\"}]}", "expectedContains"},
        };
        for (String[] item : broken) {
            Path skills = skillWithGolden(item[0]);
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            int exit = run(new String[]{"skill", SKILL, "--skills-root", skills.toString(), "--trace-a", "x"},
                    new ByteArrayOutputStream(), errors);
            assertEquals(item[0], 1, exit);
            assertTrue(item[0], new String(errors.toByteArray(), StandardCharsets.UTF_8).contains(item[1]));
        }
        Path skills = skillWithGolden(GOLDEN);
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        assertEquals(1, run(new String[]{"skill", "no-such-skill", "--skills-root", skills.toString(), "--trace-a", "x"},
                new ByteArrayOutputStream(), errors));
        assertTrue(new String(errors.toByteArray(), StandardCharsets.UTF_8).contains("找不到技能目录"));
        Path bare = tmp.newFolder("bare").toPath();
        Files.createDirectories(bare.resolve("plain"));
        Files.write(bare.resolve("plain/SKILL.md"), "---\nname: plain\n---\n正文".getBytes(StandardCharsets.UTF_8));
        errors = new ByteArrayOutputStream();
        assertEquals(1, run(new String[]{"skill", "plain", "--skills-root", bare.toString(), "--trace-a", "x"},
                new ByteArrayOutputStream(), errors));
        assertTrue(new String(errors.toByteArray(), StandardCharsets.UTF_8).contains("没有 golden.json"));
        assertEquals("缺技能名", 1, run(new String[]{"skill", "--trace-a", "x"}, new ByteArrayOutputStream(), errors));
        assertEquals("不写 --run 也不给轨迹：与 eval 同一条规矩", 1,
                run(new String[]{"skill", SKILL, "--skills-root", skills.toString()}, new ByteArrayOutputStream(), errors));
        ByteArrayOutputStream help = new ByteArrayOutputStream();
        assertEquals(0, run(new String[]{"skill", "--help"}, help, new ByteArrayOutputStream()));
        assertTrue(new String(help.toByteArray(), StandardCharsets.UTF_8).contains("minion eval skill <技能名|all>"));
    }

    /** all = 技能根目录下所有带 golden.json 的技能；没带的技能不评也不报错 */
    @Test
    public void allCoversEverySkillWithAGoldenFile() throws Exception {
        Path skills = skillWithGolden("{\"cases\":[{\"name\":\"登记\",\"input\":\"发票号 2026-77\",\"expectedContains\":[\"发票号\"]}]}");
        Path second = Files.createDirectories(skills.resolve("refund-demo"));
        Files.write(second.resolve("SKILL.md"), "---\nname: refund-demo\n---\n正文".getBytes(StandardCharsets.UTF_8));
        Files.write(second.resolve("golden.json"), ("{\"cases\":[{\"name\":\"退款\",\"input\":\"退款 2026-77\","
                + "\"expectedContains\":[\"退款\"]}]}").getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(skills.resolve("no-golden"));
        Files.write(skills.resolve("no-golden/SKILL.md"), "---\nname: no-golden\n---\n正文".getBytes(StandardCharsets.UTF_8));
        Path traces = tmp.newFolder("traces").toPath();
        List<String> done = new ArrayList<String>();
        done.add(progress("c1", "Skill", "start", "{\"name\":\"invoice-demo\"}"));
        done.add(progress("c1", "Skill", "success", "ok"));
        done.add("{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\"发票号 2026-77 退款\"}");
        done.add("{\"type\":\"result\",\"subtype\":\"success\",\"duration_ms\":100,\"num_turns\":1,\"is_error\":false}");
        write(traces.resolve("invoice-demo.jsonl"), done);
        done.set(0, progress("c1", "Skill", "start", "{\"name\":\"refund-demo\"}"));
        write(traces.resolve("refund-demo.jsonl"), done);
        Path out = tmp.newFolder("out").toPath();
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        assertEquals(0, run(new String[]{"skill", "all", "--skills-root", skills.toString(), "--trace-a",
                traces.toString(), "--out", out.toString()}, console, new ByteArrayOutputStream()));
        JsonObject results = results(out);
        assertEquals(2, results.get("total").getAsInt());
        assertEquals(2, results.getAsJsonArray("skills").size());
        assertEquals("skill:all", results.get("suite").getAsString());
        String printed = new String(console.toByteArray(), StandardCharsets.UTF_8);
        assertTrue(printed, printed.contains("技能 invoice-demo 命中 1/1") && printed.contains("技能 refund-demo 命中 1/1"));
    }

    /** 用例 id 拼进 traces/ 与 fixtures/ 的路径：中文名、重名、设备名都要落到安全的单段名上 */
    @Test
    public void caseIdsStaySafeAndUnique() {
        assertEquals("invoice-demo", SkillGoldenEval.caseId("invoice-demo", "登记发票"));
        assertEquals("invoice-demo-2", SkillGoldenEval.caseId("invoice-demo", "登记 发票 2"));
        assertEquals("a-b", SkillGoldenEval.caseId("a", "b"));
        assertTrue(SkillGoldenEval.caseId("con", "x").matches("[a-z0-9][a-z0-9._-]{0,63}"));
        assertEquals("1-2-3", SkillGoldenEval.caseId("1", "2/3"));
    }

    @Test
    public void theSessionModelIsHandedToTheChildrenAsConfigOverrides() {
        assertFalse(SkillGoldenEval.validTarget("../x"));
        assertFalse(SkillGoldenEval.validTarget("c:evil"));
        assertFalse(SkillGoldenEval.validTarget("a/b"));
        assertFalse(SkillGoldenEval.validTarget(""));
        assertTrue(SkillGoldenEval.validTarget(SKILL));
        assertTrue(SkillGoldenEval.validTarget("all"));

        ModelConfig model = new ModelConfig();
        model.url = " http://127.0.0.1:1/v1/chat/completions ";
        model.apiKey = "k";
        model.modelName = "m";
        model.reasoningEffort = "high";
        model.maxOutputTokens = 4096;
        List<String> overrides = SkillGoldenEval.modelOverrides(model);
        // 地址、密钥、名称、供应方、思考开关总是给（供应方留空，子进程才不会沿用别处的）
        assertEquals(java.util.Arrays.asList("model.url=http://127.0.0.1:1/v1/chat/completions", "model.key=k",
                "model.name=m", "model.provider=", "model.thinking=false", "model.reasoningEffort=high",
                "model.maxOutputTokens=4096"), overrides);
        com.minion.core.config.ConfigOverrides.check(overrides);
        // 没设的项不给：子进程沿用它自己的默认值
        model.reasoningEffort = null;
        model.maxOutputTokens = 0;
        assertEquals(5, SkillGoldenEval.modelOverrides(model).size());
        assertTrue(SkillGoldenEval.modelOverrides(null).isEmpty());
    }

    // ==================== 2026-12-09 审计 P1 #20 ====================

    /**
     * 输出打在调用方给的流上，评测全程不碰全局的标准输出 / 错误输出（界面的 /skill-eval 就在自己进程里这么用）。
     * 全局流上另接一个探针：评测要是往那儿写了一个字都算漏
     */
    @Test public void outputGoesToTheGivenStreamsAndNeverToTheGlobalOnes() throws Exception {
        Path skills = skillWithGolden("{\"cases\":[{\"name\":\"登记\",\"input\":\"发票号 2026-77\",\"expectedContains\":[\"发票号\"]}]}");
        Path traces = tmp.newFolder("traces").toPath();
        write(traces.resolve("invoice-demo.jsonl"), java.util.Arrays.asList(
                "{\"type\":\"stream_event\",\"event\":\"text_delta\",\"delta\":\"发票号 2026-77\"}",
                "{\"type\":\"result\",\"subtype\":\"success\",\"duration_ms\":100,\"num_turns\":1,\"is_error\":false}"));
        Path out = tmp.newFolder("out").toPath();
        ByteArrayOutputStream mine = new ByteArrayOutputStream(), global = new ByteArrayOutputStream();
        PrintStream sink = new PrintStream(mine, true, "UTF-8");
        PrintStream originalOut = System.out, originalErr = System.err;
        System.setOut(new PrintStream(global, true, "UTF-8"));
        System.setErr(new PrintStream(global, true, "UTF-8"));
        try {
            // 只评估轨迹、没加载技能：skill_hit 不过
            assertEquals(1, SkillGoldenEval.run(new String[]{"skill", SKILL, "--skills-root", skills.toString(),
                    "--trace-a", traces.toString(), "--out", out.toString()}, sink, sink));
            // 起不来的时候，原因也打在给定的流上
            assertEquals(1, SkillGoldenEval.run(new String[]{"skill", "no-such-skill", "--skills-root", skills.toString(),
                    "--trace-a", "x"}, sink, sink));
            assertEquals(0, SkillGoldenEval.run(new String[]{"skill", "--help"}, sink, sink));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        String printed = mine.toString("UTF-8");
        assertTrue(printed, printed.contains("Eval report: "));
        assertTrue(printed, printed.contains("FAIL  invoice-demo"));
        assertTrue(printed, printed.contains("通过 0/1"));
        assertTrue(printed, printed.contains("技能 " + SKILL + " 命中 0/1"));
        assertTrue(printed, printed.contains("eval skill failed: 找不到技能目录"));
        assertTrue(printed, printed.contains("minion eval skill <技能名|all>"));
        String leaked = global.toString("UTF-8");
        for (String marker : new String[]{"Eval report", "PASS", "FAIL", "通过", "eval skill failed", "用法"})
            assertFalse("评测的输出漏到全局的标准输出 / 错误输出上了: " + leaked, leaked.contains(marker));
    }

    /** 评测子进程的命令行上不带任何 --config 覆盖项（密钥在里头）：它们经环境变量 MINION_CONFIG 交给子进程 */
    @Test public void theChildCommandLineCarriesNoConfigOverrides() throws Exception {
        List<String> command = EvalCli.command("帮我把这张发票登记了");
        for (String argument : command)
            assertFalse("命令行上不该有 --config: " + command, argument.equals("--config") || argument.startsWith("model."));
        assertTrue(String.valueOf(command), command.contains("-p") && command.contains("bypassPermissions"));

        List<String> overrides = java.util.Arrays.asList("model.url=http://127.0.0.1:1/x", "model.key=secret",
                "note=a=b");
        String env = com.minion.core.config.ConfigOverrides.toEnv(overrides);
        assertEquals("一行一条，值里的等号原样保留", "model.url=http://127.0.0.1:1/x\nmodel.key=secret\nnote=a=b", env);
        assertEquals(overrides, com.minion.core.config.ConfigOverrides.fromEnv(
                java.util.Collections.singletonMap(com.minion.core.config.ConfigOverrides.ENV_NAME, env)));
        assertEquals("", com.minion.core.config.ConfigOverrides.toEnv(java.util.Collections.<String>emptyList()));
        try {
            com.minion.core.config.ConfigOverrides.toEnv(java.util.Collections.singletonList("note=a\nb"));
            fail("值里带换行的写不进环境变量，要报错不能悄悄截断");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("note"));
        }
    }

    // ==================== 辅助 ====================

    /** 文件开头（head=true）或末尾若干行（断言失败时带在消息里；文件不存在 = 空串）。子进程的 stderr 按平台代码页输出，先按 UTF-8 解，解不通按 GBK */
    private static String tail(Path file, boolean head) throws Exception {
        if (!Files.isRegularFile(file)) return "（没有 " + file + "）";
        byte[] bytes = Files.readAllBytes(file);
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException notUtf8) {
            text = new String(bytes, java.nio.charset.Charset.forName("GBK"));
        }
        String[] lines = text.split("\n");
        StringBuilder out = new StringBuilder();
        for (String line : lines)
            out.append(line.length() > 600 ? line.substring(0, 600) + "…" : line).append('\n');
        int limit = head ? 2500 : 6000;
        return out.length() > limit ? (head ? out.substring(0, limit) : out.substring(out.length() - limit)) : out.toString();
    }

    private static String progress(String id, String tool, String status, String detail) {
        JsonObject event = new JsonObject();
        event.addProperty("type", "tool_progress");
        event.addProperty("tool_use_id", id);
        event.addProperty("tool_name", tool);
        event.addProperty("status", status);
        event.addProperty("detail", detail);
        return event.toString();
    }

    private static void write(Path file, Iterable<String> lines) throws Exception {
        StringBuilder out = new StringBuilder();
        for (String line : lines) out.append(line).append('\n');
        Files.write(file, out.toString().getBytes(StandardCharsets.UTF_8));
    }
}
