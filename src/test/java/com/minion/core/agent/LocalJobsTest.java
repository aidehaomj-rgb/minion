package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.Tool;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicInteger;

import static com.minion.core.agent.AutomationGrants.DATABASE;
import static com.minion.core.agent.AutomationGrants.DELIVER;
import static org.junit.Assert.*;

/**
 * W14 自动化任务实用化（账本这一层）：标准 5 字段 Cron（到点才触发、不补跑）、递归监听、
 * 扩展授权只能由用户确认后保存、授权交付目录写日报的回合端到端。
 */
public class LocalJobsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 账本按系统时区算；2026-12-14 是周一 */
    private static long at(int month, int day, int hour, int minute) {
        return ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private Path project() throws Exception { return tmp.newFolder("project").toPath(); }

    private static LocalJobs ledger(Path root) throws Exception {
        return new LocalJobs(new Workspace(root.toString()), Paths.get(root.toString(), ".minion", "reliability", "s1"));
    }

    private static LocalJobs.Job cron(String schedule) {
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "晨报"; form.kind = "cron"; form.cron = schedule; form.prompt = "生成晨报";
        return form;
    }

    // ---------- 标准 Cron ----------

    @Test public void standardCronFiresAtTheScheduledMinuteAndNeverCatchesUpOrFiresTwice() throws Exception {
        Path root = project();
        LocalJobs jobs = ledger(root);
        jobs.saveJob(null, cron("0 9 * * 1-5"), "model-a");
        LocalJobs.Job saved = jobs.snapshot().get(0);
        assertEquals("cron", saved.kind);
        assertEquals("0 9 * * 1-5", saved.cron);
        assertFalse("登记不自动启用", saved.enabled);

        jobs.setEnabled(saved.id, true, "model-a");
        assertNull("周六先只记下下一次触发时刻，不补跑", jobs.tick(at(12, 12, 10, 0), false, false, "model-a"));
        assertNull(jobs.tick(at(12, 14, 8, 59), false, false, "model-a"));
        LocalJobs.Job due = jobs.tick(at(12, 14, 9, 0), false, false, "model-a");
        assertNotNull("周一 9 点整触发", due);
        assertEquals(saved.id, due.id);
        assertEquals("dispatched", jobs.snapshot().get(0).status);
        assertNull("触发过一次之后，同一时刻不再触发", jobs.tick(at(12, 14, 9, 0) + 30_000, false, true, "model-a"));
        assertEquals("completed", jobs.snapshot().get(0).status);

        assertNull(jobs.tick(at(12, 15, 8, 59), false, false, "model-a"));
        assertEquals("第二天同一时刻再触发", saved.id, jobs.tick(at(12, 15, 9, 0), false, false, "model-a").id);
        assertNull("上一轮还没结束：不重叠", jobs.tick(at(12, 15, 9, 30), true, false, "model-a"));
        jobs.tick(at(12, 15, 9, 31), false, false, "model-a");
        assertTrue("上一轮没跑完：暂停等人工处理", jobs.json().contains("paused: 上次运行未完成"));

        // 重新打开（程序重启）：已启用的 cron 任务不会把错过的那一次补跑
        LocalJobs reopened = ledger(root);
        LocalJobs.Job again = cron("0 9 * * *");
        reopened.saveJob(null, again, "model-a");
        LocalJobs.Job fresh = reopened.snapshot().get(1);
        reopened.setEnabled(fresh.id, true, "model-a");
        assertNull("9 点已过（现在 10 点）：不补跑今天这一次", reopened.tick(at(12, 16, 10, 0), false, false, "model-a"));
        assertNull(reopened.tick(at(12, 17, 8, 59), false, false, "model-a"));
        assertEquals("下一次是明天 9 点", fresh.id, reopened.tick(at(12, 17, 9, 0), false, false, "model-a").id);
    }

    @Test public void aScheduleThatNeverComesPausesTheJobInsteadOfWaitingForever() throws Exception {
        LocalJobs jobs = ledger(project());
        jobs.saveJob(null, cron("0 0 30 2 *"), "model-a");           // 2 月没有 30 号：登记时不拦，调度时发现等不到
        LocalJobs.Job saved = jobs.snapshot().get(0);
        jobs.setEnabled(saved.id, true, "model-a");
        assertNull(jobs.tick(at(12, 8, 9, 0), false, false, "model-a"));
        LocalJobs.Job after = jobs.snapshot().get(0);
        assertFalse(after.enabled);
        assertTrue(after.status, after.status.contains("Cron 时间表等不到触发日期"));
    }

    /** 启用 / 启动那一刻正好落在触发的那一分钟里：算这一分钟，迟到一个 tick 照样跑；过了那一分钟才来的不补 */
    @Test public void enablingInsideTheScheduledMinuteStillRunsThatDayButLaterDoesNotCatchUp() throws Exception {
        long nine = at(12, 14, 9, 0);
        assertEquals(nine, LocalJobs.firstFire("0 9 * * *", nine + 20_000));
        assertEquals("9:01 才来：今天这一次不补", at(12, 15, 9, 0), LocalJobs.firstFire("0 9 * * *", nine + 60_000));
        assertEquals(at(12, 15, 9, 0), LocalJobs.firstFire("0 9 * * *", at(12, 14, 10, 0)));
        assertEquals(-1, LocalJobs.firstFire("0 0 30 2 *", nine));

        LocalJobs jobs = ledger(project());
        jobs.saveJob(null, cron("0 9 * * *"), "model-a");
        String id = jobs.snapshot().get(0).id;
        jobs.setEnabled(id, true, "model-a");
        assertNull(jobs.tick(nine + 20_000, false, false, "model-a"));
        assertEquals("9 点整那一分钟里启用的，当天这一次照跑", id, jobs.tick(nine + 40_000, false, false, "model-a").id);
    }

    /** 交付目录在启用之后被删了：不派发（模型写不进去，只会得到一串失败），暂停等人处理；重新启用时也过这一关 */
    @Test public void aJobWhoseDeliveryDirectoryDisappearedIsPausedInsteadOfRunning() throws Exception {
        Path root = project();
        Path deliver = Files.createDirectories(root.resolve("deliver"));
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = cron("0 18 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DELIVER));
        form.deliverDir = "deliver";
        jobs.saveJob(null, form, "model-a", true);
        String id = jobs.snapshot().get(0).id;
        jobs.setEnabled(id, true, "model-a");
        assertNull(jobs.tick(at(12, 14, 17, 0), false, false, "model-a"));
        Files.delete(deliver);
        assertNull("目录没了：不派发", jobs.tick(at(12, 14, 18, 0), false, false, "model-a"));
        LocalJobs.Job after = jobs.snapshot().get(0);
        assertFalse(after.enabled);
        assertTrue(after.status, after.status.contains("交付目录不可访问"));
        try { jobs.setEnabled(id, true, "model-a"); fail("目录还是不存在，不该启用得了"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("交付目录必须存在且在项目之内")); }
    }

    @Test public void aBrokenCronIsRefusedWhenSaved() throws Exception {
        LocalJobs jobs = ledger(project());
        LocalJobs.Job broken = cron("9 * * *");
        assertTrue(jobs.problemWith(null, broken), jobs.problemWith(null, broken).contains("Cron 时间表不对"));
        try { jobs.saveJob(null, broken, "model-a"); fail("字段数不对的 cron 不该存下来"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("5 个字段")); }
        assertTrue(jobs.snapshot().isEmpty());
        assertNull("没带授权的普通表单：存得下", jobs.problemWith(null, cron("0 9 * * *")));
    }

    // ---------- 扩展授权：只能由用户确认后保存 ----------

    @Test public void extendedGrantsNeedTheUsersConfirmation() throws Exception {
        Path root = project();
        Files.createDirectories(root.resolve("deliver"));
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "每日日报"; form.kind = "cron"; form.cron = "0 18 * * *"; form.prompt = "生成日报";
        form.grants = new ArrayList<String>(Arrays.asList(DELIVER, DATABASE)); form.deliverDir = "deliver";
        try { jobs.saveJob(null, form, "model-a"); fail("没人确认过就不能带上扩展授权保存"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("只能由用户")); }
        assertTrue("被拒的保存不留痕迹", jobs.snapshot().isEmpty());
        assertNull("表单本身没问题", jobs.problemWith(null, form));

        jobs.saveJob(null, form, "model-a", true);
        LocalJobs.Job saved = jobs.snapshot().get(0);
        assertEquals(Arrays.asList(DELIVER, DATABASE), saved.grants);
        assertEquals("deliver", saved.deliverDir);
        assertEquals("重新加载后授权还在", Arrays.asList(DELIVER, DATABASE), ledger(root).snapshot().get(0).grants);

        try { jobs.configure("[{\"id\":\"x\",\"kind\":\"timer\",\"intervalMinutes\":60,\"prompt\":\"p\",\"grants\":[\"db.readonly\"]}]", "model-a");
            fail("整表导入没有用户逐项确认这一步"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("只能由用户")); }

        LocalJobs.Job more = new LocalJobs.Job();
        more.title = "t"; more.prompt = "p"; more.kind = "cron"; more.cron = "0 7 * * *"; more.grants = new ArrayList<String>(Collections.singletonList(DELIVER)); more.deliverDir = "nowhere";
        assertTrue(jobs.problemWith(null, more), jobs.problemWith(null, more).contains("交付目录必须存在且在项目之内"));
        more.deliverDir = "deliver";
        assertNull(jobs.problemWith(null, more));
    }

    // ---------- 递归监听 ----------

    @Test public void watchDepthLooksIntoSubfoldersAndStillWaitsForFilesToSettle() throws Exception {
        Path root = project();
        Files.createDirectories(root.resolve("a/b"));
        Files.write(root.resolve("a/b/deep.md"), "one".getBytes(StandardCharsets.UTF_8));
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "深层变更"; form.kind = "file"; form.watchDir = "."; form.watchDepth = 3; form.prompt = "review";
        jobs.saveJob(null, form, "model-a");
        LocalJobs.Job deep = jobs.snapshot().get(0);
        assertEquals(3, deep.watchDepth);
        jobs.setEnabled(deep.id, true, "model-a");
        long t0 = at(12, 14, 9, 0);
        assertNull("第一次只记指纹", jobs.tick(t0, false, false, "model-a"));

        Files.write(root.resolve("a/b/deep.md"), "two".getBytes(StandardCharsets.UTF_8));
        assertNull("看到变化，开始防抖", jobs.tick(t0 + 10_000, false, false, "model-a"));
        assertNull("还没稳定 30 秒", jobs.tick(t0 + 35_000, false, false, "model-a"));
        assertEquals("稳定之后触发", deep.id, jobs.tick(t0 + 45_000, false, false, "model-a").id);
        jobs.finish(deep.id, true);
        jobs.setEnabled(deep.id, false, "model-a");          // 深层那份先停掉，免得它也跟着触发

        LocalJobs.Job shallowForm = new LocalJobs.Job();
        shallowForm.title = "只看第一层"; shallowForm.kind = "file"; shallowForm.watchDir = "."; shallowForm.prompt = "review";
        jobs.saveJob(null, shallowForm, "model-a");
        LocalJobs.Job shallow = jobs.snapshot().get(1);
        assertEquals("默认只看第一层（和以前一样）", 1, shallow.watchDepth);
        jobs.setEnabled(shallow.id, true, "model-a");
        long t1 = t0 + 100_000;
        assertNull(jobs.tick(t1, false, false, "model-a"));
        Files.write(root.resolve("a/b/deep.md"), "three".getBytes(StandardCharsets.UTF_8));
        assertNull(jobs.tick(t1 + 10_000, false, false, "model-a"));
        assertNull("两层以下的变化，深度 1 看不见", jobs.tick(t1 + 60_000, false, false, "model-a"));
        Files.write(root.resolve("top.md"), "x".getBytes(StandardCharsets.UTF_8));
        assertNull(jobs.tick(t1 + 70_000, false, false, "model-a"));
        assertEquals("第一层的变化照旧触发", shallow.id, jobs.tick(t1 + 110_000, false, false, "model-a").id);
    }

    /** 本机没有建符号链接的权限时跳过（有权限的环境里照常验） */
    @Test public void watchingNeverFollowsSymbolicLinks() throws Exception {
        Path root = project();
        LocalJobs jobs = ledger(root);
        Path link = root.resolve("elsewhere");
        try { Files.createSymbolicLink(link, tmp.getRoot().toPath()); }
        catch (IOException | UnsupportedOperationException unsupported) { Assume.assumeNoException(unsupported); }
        try { jobs.watchFingerprint(".", 2); fail("符号链接能把监听引到别处"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("链接越界")); }
    }

    @Test public void theWatchDepthMustBeBetweenOneAndTen() throws Exception {
        LocalJobs jobs = ledger(project());
        for (int depth : new int[] {0, LocalJobs.MAX_WATCH_DEPTH + 1, 99}) {
            LocalJobs.Job form = new LocalJobs.Job();
            form.title = "t"; form.prompt = "p"; form.kind = "file"; form.watchDir = "."; form.watchDepth = depth;
            String problem = jobs.problemWith(null, form);
            assertNotNull("深度 " + depth + " 不该存得下", problem);
            assertTrue(problem, problem.contains("监听深度要在 1-" + LocalJobs.MAX_WATCH_DEPTH + " 之间"));
        }
    }

    /** 每 10 秒要扫一遍监听目录：文件太多就不让监听，免得把时钟拖慢。只数看得见的那几层 */
    @Test public void aWatchWithTooManyFilesIsRefused() throws Exception {
        Path root = project();
        Path bulk = Files.createDirectories(root.resolve("bulk"));
        byte[] empty = new byte[0];
        for (int i = 0; i <= LocalJobs.MAX_WATCH_FILES; i++) Files.write(bulk.resolve("f" + i), empty);
        LocalJobs jobs = ledger(root);
        LocalJobs.Job counting = new LocalJobs.Job();
        counting.title = "t"; counting.prompt = "p"; counting.kind = "file"; counting.watchDir = "."; counting.watchDepth = 2;
        String problem = jobs.problemWith(null, counting);
        assertNotNull(problem);
        assertTrue(problem, problem.contains("监听目录超过" + LocalJobs.MAX_WATCH_FILES + "文件"));
        LocalJobs.Job topOnly = new LocalJobs.Job();
        topOnly.title = "t"; topOnly.prompt = "p"; topOnly.kind = "file"; topOnly.watchDir = "."; topOnly.watchDepth = 1;
        assertNull("只看第一层：子目录里的文件不数", jobs.problemWith(null, topOnly));
    }

    // ---------- 授权交付目录写日报：端到端 ----------

    /** 假的 Document：读动作不带 outputPath；写动作把一句话落进 outputPath，并记下执行了几次 */
    private static Tool document(final Path projectRoot, final AtomicInteger writes) {
        return new Tool() {
            @Override public String name() { return "Document"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isReadOnly(JsonObject args) { return !args.has("outputPath"); }
            @Override public boolean isHighRisk(JsonObject args) { return args.has("outputPath"); }
            @Override public ToolResult execute(JsonObject args) {
                if (!args.has("outputPath")) return ToolResult.success("read");
                try {
                    Path out = com.minion.core.tools.PathsGuard.resolve(projectRoot.toString(), args.get("outputPath").getAsString());
                    if (!com.minion.core.tools.PathsGuard.inside(projectRoot.toString(), out)) return ToolResult.error("路径在工作路径之外，已拒绝");
                    Files.createDirectories(out.getParent());
                    Files.write(out, "日报".getBytes(StandardCharsets.UTF_8));
                    writes.incrementAndGet();
                    return ToolResult.success("written " + out.getFileName());
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }
        };
    }

    private static ToolCall call(String name, JsonObject args) {
        ToolCall call = new ToolCall();
        call.id = java.util.UUID.randomUUID().toString();
        call.name = name;
        call.arguments = args.toString();
        return call;
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test public void anAuthorizedJobWritesItsDailyReportIntoTheDeliveryDirectoryWithoutAskingAnyone() throws Exception {
        Path root = project();
        Path deliver = Files.createDirectories(root.resolve("deliver"));
        Files.createDirectories(root.resolve("other"));
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "每日日报"; form.kind = "cron"; form.cron = "0 18 * * *"; form.prompt = "把今天的进展写成日报，放进交付目录";
        form.allowedTools = new ArrayList<String>(Arrays.asList("Read", "Document"));
        form.grants = new ArrayList<String>(Collections.singletonList(DELIVER)); form.deliverDir = "deliver";
        jobs.saveJob(null, form, "model-a", true);                 // 用户在工作台确认过
        String id = jobs.snapshot().get(0).id;
        jobs.setEnabled(id, true, "model-a");
        assertNull("启用之后先记下下一次触发时刻", jobs.tick(at(12, 14, 17, 0), false, false, "model-a"));
        LocalJobs.Job due = jobs.tick(at(12, 14, 18, 0), false, false, "model-a");
        assertNotNull("到了 18:00 该触发", due);
        assertEquals(Collections.singletonList(DELIVER), due.grants);

        com.minion.core.tools.confirm.FakeConfirmUi nobody = new com.minion.core.tools.confirm.FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), nobody);
        gate.setWorkspaceRoot(root);
        AtomicInteger writes = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry();
        Tool doc = document(root, writes);
        registry.register(doc);
        FakeLlmClient model = new FakeLlmClient();
        model.addTurnWithTools(Collections.singletonList(call("Document", args("{\"action\":\"docx_report\",\"outputPath\":\"deliver/日报.md\"}"))), null);
        model.addTurnWithTools(Collections.singletonList(call("Document", args("{\"action\":\"docx_report\",\"outputPath\":\"other/越界.md\"}"))), null);
        model.addTurn("日报已写好。" + AgentLoop.TASK_COMPLETE_MARKER);
        model.stopStatuses.add("completed");
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(model, registry, new SystemPromptBuilder(null), gate, ui, null,
                new Workspace(root.toString()), Session.create(root.toString(), "same-model"));
        try {
            loop.runScheduledTurn(due.prompt, true, new HashSet<String>(due.allowedTools), new String[]{due.id, due.title}, due);
            assertTrue("回合应正常结束：" + ui.errors + ui.warnings, loop.lastTurnSucceeded());
            assertEquals("交付目录里的日报写成了", "日报", read(deliver.resolve("日报.md")));
            assertFalse("交付目录外面的那次没执行", Files.exists(root.resolve("other/越界.md")));
            assertEquals("只执行了一次写入", 1, writes.get());
            StringBuilder shown = new StringBuilder();                 // 模型拿到了被拦的原因，才知道换目录而不是硬写
            for (com.minion.core.llm.Message message : model.lastRequestMessages)
                if (message.content != null) shown.append(message.content).append('\n');
            assertTrue(shown.toString(), shown.toString().contains("计划任务不允许此工具动作"));
            assertTrue("授权范围内的写入没有惊动用户；越界的那次直接被拒，也不弹确认卡（无人值守时弹了也没人点，回合会挂在卡上）",
                    nobody.asked.isEmpty());

            assertFalse("回合结束授权就失效：同样的写入又要问用户",
                    gate.check(doc, args("{\"action\":\"docx_report\",\"outputPath\":\"deliver/再写一份.md\"}")));
            assertEquals(1, nobody.asked.size());
            assertEquals(1, writes.get());
        } finally { loop.shutdown(); }
        jobs.finish(id, true);
        assertEquals("completed", jobs.snapshot().get(0).status);
        assertTrue("任务仍启用，明天 18 点再跑", jobs.snapshot().get(0).enabled);
    }

    @Test public void withoutTheGrantTheSameReportIsBlockedBeforeTheToolRuns() throws Exception {
        Path root = project();
        Path deliver = Files.createDirectories(root.resolve("deliver"));
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "每日日报"; form.kind = "cron"; form.cron = "0 18 * * *"; form.prompt = "把今天的进展写成日报，放进交付目录";
        form.allowedTools = new ArrayList<String>(Arrays.asList("Read", "Document"));
        jobs.saveJob(null, form, "model-a");
        LocalJobs.Job saved = jobs.snapshot().get(0);
        assertTrue("没有扩展授权", saved.grants.isEmpty());
        jobs.setEnabled(saved.id, true, "model-a");
        assertNull(jobs.tick(at(12, 14, 17, 0), false, false, "model-a"));
        LocalJobs.Job due = jobs.tick(at(12, 14, 18, 0), false, false, "model-a");

        com.minion.core.tools.confirm.FakeConfirmUi nobody = new com.minion.core.tools.confirm.FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), nobody);
        gate.setWorkspaceRoot(root);
        AtomicInteger writes = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry();
        registry.register(document(root, writes));
        FakeLlmClient model = new FakeLlmClient();
        model.addTurnWithTools(Collections.singletonList(call("Document", args("{\"action\":\"docx_report\",\"outputPath\":\"deliver/日报.md\"}"))), null);
        model.addTurn("没有写权限，日报没有生成。" + AgentLoop.TASK_COMPLETE_MARKER);
        model.stopStatuses.add("completed");
        AgentLoop loop = new AgentLoop(model, registry, new SystemPromptBuilder(null), gate, new RecordingUi(), null,
                new Workspace(root.toString()), Session.create(root.toString(), "same-model"));
        try {
            loop.runScheduledTurn(due.prompt, true, new HashSet<String>(due.allowedTools), new String[]{due.id, due.title}, due);
            assertEquals("没有授权：文档工具一次都没执行", 0, writes.get());
            assertFalse(Files.exists(deliver.resolve("日报.md")));
            assertTrue("计划任务里本来就不许的写：直接拒给模型，不弹确认卡", nobody.asked.isEmpty());
            StringBuilder shown = new StringBuilder();
            for (com.minion.core.llm.Message message : model.lastRequestMessages)
                if (message.content != null) shown.append(message.content).append('\n');
            assertTrue(shown.toString(), shown.toString().contains("计划任务不允许此工具动作"));
        } finally { loop.shutdown(); }
    }

    /** 授权记在账本文件里：程序重启后还在，启用时照旧带着 */
    @Test public void grantsSurviveTheRoundTripThroughTheLedger() throws Exception {
        Path root = project();
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = cron("0 8 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        jobs.saveJob(null, form, "model-a", true);
        LocalJobs.Job reloaded = ledger(root).snapshot().get(0);
        assertEquals(Collections.singletonList(DATABASE), reloaded.grants);
        assertEquals("", reloaded.deliverDir);
        assertFalse(reloaded.enabled);
    }
}
