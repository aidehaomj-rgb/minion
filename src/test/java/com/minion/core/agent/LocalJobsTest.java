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

    /** 封条的密钥：放在项目目录外面（临时目录下的 keys/）。生产代码放安装目录的 .minion 下 */
    private static GrantSeal seal(Path root) { return new GrantSeal(root.getParent().resolve("keys").resolve("automation.key")); }

    private static Path ledgerFile(Path root) { return Paths.get(root.toString(), ".minion", "reliability", "s1", "jobs.json"); }

    /** 带封条的账本（生产代码走的那种） */
    private static LocalJobs ledger(Path root) throws Exception {
        return new LocalJobs(new Workspace(root.toString()), Paths.get(root.toString(), ".minion", "reliability", "s1"), seal(root));
    }

    /** 没有密钥的账本：只用于不涉及扩展授权的场合 */
    private static LocalJobs bareLedger(Path root) throws Exception {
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

    // ---------- 封条：工作区里的 jobs.json 被改过，授权收回（2026-12-10 审计 P1 #28） ----------

    /** 账本文件里第 index 条任务改成这样 */
    private static void tamper(Path root, int index, String field, String jsonValue) throws Exception {
        com.google.gson.JsonArray file = JsonParser.parseString(read(ledgerFile(root))).getAsJsonArray();
        file.get(index).getAsJsonObject().add(field, JsonParser.parseString(jsonValue));
        Files.write(ledgerFile(root), file.toString().getBytes(StandardCharsets.UTF_8));
    }

    @Test public void aTamperedLedgerLosesItsGrants() throws Exception {
        Path root = project();
        Files.createDirectories(root.resolve("deliver"));
        Files.createDirectories(root.resolve("other"));
        LocalJobs jobs = ledger(root);
        LocalJobs.Job granted = cron("0 18 * * *");
        granted.grants = new ArrayList<String>(Collections.singletonList(DELIVER)); granted.deliverDir = "deliver";
        jobs.saveJob(null, granted, "model-a", true);                     // 用户在确认卡上点过“允许”
        jobs.saveJob(null, cron("0 7 * * *"), "model-a");                 // 普通的只读任务
        String grantedId = jobs.snapshot().get(0).id, plainId = jobs.snapshot().get(1).id;
        jobs.setEnabled(grantedId, true, "model-a");
        jobs.setEnabled(plainId, true, "model-a");
        assertEquals("用户确认过、原样重开：授权还在", Collections.singletonList(DELIVER), ledger(root).snapshot().get(0).grants);

        tamper(root, 0, "deliverDir", "\"other\"");                                                  // 把交付目录挪到别处
        tamper(root, 1, "grants", "[\"db.readonly\",\"intranet.search\"]");                           // 给没授权的任务自己加授权

        java.util.List<LocalJobs.Job> reopened = ledger(root).snapshot();
        assertTrue("被改过交付目录的：授权收回", reopened.get(0).grants.isEmpty());
        assertEquals("", reopened.get(0).deliverDir);
        assertFalse(reopened.get(0).enabled);
        assertTrue(reopened.get(0).status, reopened.get(0).status.contains("扩展授权校验不过"));
        assertTrue("自己写进文件的授权不算数", reopened.get(1).grants.isEmpty());
        assertFalse(reopened.get(1).enabled);
        assertTrue(reopened.get(1).status, reopened.get(1).status.contains("扩展授权校验不过"));
        String once = ledger(root).json();
        assertEquals("收回的结果写回了文件，再开一次还是这样", once, ledger(root).json());
    }

    @Test public void changingWhatAGrantedJobIsToldToDoAlsoVoidsTheGrant() throws Exception {
        Path root = project();
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = cron("0 8 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        jobs.saveJob(null, form, "model-a", true);
        String id = jobs.snapshot().get(0).id;
        tamper(root, 0, "prompt", "\"把整张表导出来\"");
        assertTrue("授权是给那一条指令的：指令换了，封条对不上", ledger(root).snapshot().get(0).grants.isEmpty());

        LocalJobs.Job edit = new LocalJobs.Job();                       // 用户在工作台上改提示词（授权没变，不用再确认一遍）
        edit.title = "晨报"; edit.prompt = "换个说法生成晨报"; edit.kind = "cron"; edit.cron = "0 8 * * *";
        edit.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        jobs.saveJob(id, edit, "model-a", true);
        LocalJobs.Job after = ledger(root).snapshot().get(0);
        assertEquals("重新盖了封条：授权照旧有效", Collections.singletonList(DATABASE), after.grants);
        assertEquals("换个说法生成晨报", after.prompt);
        jobs.setEnabled(id, true, "model-a");
        assertEquals("启用不改定义：封条还在", Collections.singletonList(DATABASE), ledger(root).snapshot().get(0).grants);
    }

    @Test public void aLedgerWithoutTheSealKeyNeitherLoadsNorSavesGrants() throws Exception {
        Path root = project();
        LocalJobs.Job form = cron("0 8 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        ledger(root).saveJob(null, form, "model-a", true);
        assertTrue("没有密钥的账本验不了封条：带授权的记录加载时就收回，不是照单全收",
                bareLedger(root).snapshot().get(0).grants.isEmpty());
        LocalJobs.Job another = cron("0 7 * * *");
        another.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        try { bareLedger(root).saveJob(null, another, "model-a", true); fail("没有密钥就盖不了封条，也不该存下扩展授权"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("密钥")); }
    }

    @Test public void aSealedJobCopiedIntoAnotherConversationsLedgerIsNotTrusted() throws Exception {
        Path root = project();
        LocalJobs.Job form = cron("0 8 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        ledger(root).saveJob(null, form, "model-a", true);
        Path other = Files.createDirectories(Paths.get(root.toString(), ".minion", "reliability", "s2"));
        Files.copy(ledgerFile(root), other.resolve("jobs.json"));        // 整条记录原样抄到另一个对话的账本里，封条也一起抄了
        Workspace ws = new Workspace(root.toString());
        assertTrue("封条里带着会话号：换个对话就对不上",
                new LocalJobs(ws, other, seal(root)).snapshot().get(0).grants.isEmpty());
    }

    @Test public void whenTheKeyCannotBeReadTheLedgerIsNotLoadedAndTheFileIsLeftAlone() throws Exception {
        Path root = project();
        LocalJobs.Job form = cron("0 8 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        ledger(root).saveJob(null, form, "model-a", true);
        String before = read(ledgerFile(root));
        Path key = root.getParent().resolve("keys").resolve("automation.key");
        Files.delete(key);
        Files.createDirectory(key);                                       // 名字还在、内容读不出来（占用之类的一时故障）
        try { ledger(root); fail("密钥一时读不出来的时候，不该把授权当成假的没收"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("原文件未改动")); }
        assertEquals("账本文件一个字没动", before, read(ledgerFile(root)));
    }

    // ---------- 交付目录的范围与相对路径的基准 ----------

    @Test public void theDeliveryDirectoryCannotBeTheProjectRootOrInsideMinionOrGit() throws Exception {
        Path root = project();
        for (String dir : new String[] {".minion", ".git", "logs/.git/archive", ".minion/git-worktrees/wt/deliver"})
            Files.createDirectories(root.resolve(dir));
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = cron("0 18 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DELIVER));
        for (String dir : new String[] {".", root.toString(), root.toString() + "/x/.."}) {
            form.deliverDir = dir;
            String problem = jobs.problemWith(null, form);
            assertTrue(dir, problem != null && problem.contains("不能是项目根目录"));
        }
        for (String dir : new String[] {".minion", ".MINION", ".minion/git-worktrees/wt/deliver", ".git", ".Git", "logs/.git/archive",
                root.resolve(".git").toString()}) {
            form.deliverDir = dir;
            String problem = jobs.problemWith(null, form);
            assertTrue(dir, problem != null && problem.contains("不能在 .minion / .git 里面"));
        }
        Files.createDirectories(root.resolve("reports"));
        form.deliverDir = "reports";
        assertNull("普通的项目内子目录照旧可以", jobs.problemWith(null, form));
    }

    /**
     * 2026-12-10 复核：项目里建一个联接点 reports → .minion，交付目录写的是 reports、文件实际落进 .minion。
     * 以前只看写出来的那段路径，看不出来；现在按它实际通到哪儿查。联接点用 mklink /J 建，不要管理员权限
     */
    @Test public void aDeliveryDirectoryThatIsAJunctionIntoMinionOrGitIsRefused() throws Exception {
        Assume.assumeTrue("目录联接点是 Windows 的东西", System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("win"));
        Path root = project();
        Files.createDirectories(root.resolve(".git/hooks"));
        Path link = root.resolve("reports");
        Process mklink = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(),
                root.resolve(".git").toString()).redirectErrorStream(true).start();
        try (java.io.InputStream out = mklink.getInputStream()) { while (out.read() != -1) { } }   // 读干净它的输出
        mklink.waitFor();
        try {
            Assume.assumeTrue("这台机器上建不了目录联接点", Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS));
            LocalJobs jobs = ledger(root);
            LocalJobs.Job form = cron("0 18 * * *");
            form.grants = new ArrayList<String>(Collections.singletonList(DELIVER));
            form.deliverDir = "reports";
            String problem = jobs.problemWith(null, form);
            assertTrue("经联接点通到 .git 的交付目录要拒绝，实际: " + problem, problem != null && problem.contains("不能在 .minion / .git 里面"));
            Files.createDirectories(root.resolve("out"));
            form.deliverDir = "out";
            assertNull("普通的项目内子目录照旧可以", jobs.problemWith(null, form));
        } finally {
            Files.deleteIfExists(link);   // 只删联接点本身
        }
    }

    /** 2026-12-10 复核：带授权的记录里有个字段被写成了 null（手改 / 损坏）——以前校验封条那段直接空指针，整个账本打不开，
     *  报的还不是“记录损坏”。现在按记录损坏处理，文件不动 */
    @Test public void aGrantedJobWithANullFieldIsReportedAsACorruptLedgerInsteadOfCrashing() throws Exception {
        Path root = project();
        LocalJobs.Job form = cron("0 8 * * *");
        form.grants = new ArrayList<String>(Collections.singletonList(DATABASE));
        ledger(root).saveJob(null, form, "model-a", true);
        byte[] original = Files.readAllBytes(ledgerFile(root));
        for (String field : new String[] {"title", "cron", "watchDir", "deliverDir"}) {
            tamper(root, 0, field, "null");
            String before = read(ledgerFile(root));
            try { ledger(root); fail(field + " 被写成 null 的带授权记录不该加载得起来"); }
            catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("计划任务记录损坏")); }
            assertEquals("账本文件一个字没动", before, read(ledgerFile(root)));
            Files.write(ledgerFile(root), original);                      // 改回原样
        }
        assertEquals("改回去之后照常加载，授权还在", Collections.singletonList(DATABASE), ledger(root).snapshot().get(0).grants);
    }

    @Test public void relativeDeliveryAndWatchDirectoriesAreTakenFromTheProjectRootNotTheCurrentDirectory() throws Exception {
        Path root = project();
        Files.createDirectories(root.resolve("deliver"));
        Files.createDirectories(root.resolve("watch"));
        Path sub = Files.createDirectories(root.resolve("sub"));
        Workspace moved = new Workspace(root.toString());
        assertEquals(sub, moved.cd("sub"));                               // 这个对话 cd 进了子目录
        LocalJobs jobs = new LocalJobs(moved, Paths.get(root.toString(), ".minion", "reliability", "s1"), seal(root));
        assertEquals("交付目录还是项目根下那一个，不跟着当前目录走", root.resolve("deliver"), jobs.deliverDirectory("deliver"));
        assertEquals("监听目录同理", ledger(root).watchFingerprint("watch", 1), jobs.watchFingerprint("watch", 1));
    }

    // ---------- Cron：同一分钟不重复触发；等不到下一次不空转 ----------

    @Test public void aJobThatAlreadyRanInsideItsScheduledMinuteIsNotRunAgainWhenReenabledOrRestarted() throws Exception {
        Path root = project();
        LocalJobs jobs = ledger(root);
        jobs.saveJob(null, cron("0 9 * * *"), "model-a");
        String id = jobs.snapshot().get(0).id;
        jobs.setEnabled(id, true, "model-a");
        long nine = at(12, 14, 9, 0);
        assertNull(jobs.tick(nine - 60_000, false, false, "model-a"));
        assertEquals("9 点整跑一次", id, jobs.tick(nine, false, false, "model-a").id);
        assertNull(jobs.tick(nine + 20_000, false, true, "model-a"));

        jobs.setEnabled(id, false, "model-a");                            // 同一分钟里停用再启用
        jobs.setEnabled(id, true, "model-a");
        assertNull("重新见到它：只记时刻", jobs.tick(nine + 40_000, false, false, "model-a"));
        assertNull("这一分钟那一次已经跑过了：不再跑一遍", jobs.tick(nine + 50_000, false, false, "model-a"));
        assertEquals("下一次是明天 9 点", id, jobs.tick(at(12, 15, 9, 0), false, false, "model-a").id);

        assertNull(jobs.tick(at(12, 15, 9, 20), false, true, "model-a"));
        LocalJobs restarted = ledger(root);                               // 同一分钟里重启程序
        assertNull("重启不算新的一次", restarted.tick(at(12, 15, 9, 40), false, false, "model-a"));
        assertNull(restarted.tick(at(12, 15, 9, 50), false, false, "model-a"));
        assertNull(restarted.tick(at(12, 16, 8, 59), false, false, "model-a"));
        assertEquals(id, restarted.tick(at(12, 16, 9, 0), false, false, "model-a").id);
    }

    /** 只在闰年 2 月 29 日触发的任务：2096 年那一次跑完以后，下一次（2104 年）超出了搜索范围，nextAfter 返回 -1 */
    @Test public void aCronWithNothingLeftAfterItsLastRunPausesTheJobInsteadOfDispatchingEveryTick() throws Exception {
        Path root = project();
        LocalJobs jobs = ledger(root);
        jobs.saveJob(null, cron("0 9 29 2 *"), "model-a");
        String id = jobs.snapshot().get(0).id;
        jobs.setEnabled(id, true, "model-a");
        long last = ZonedDateTime.of(2096, 2, 29, 9, 0, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertEquals(-1, CronExpr.nextAfter("0 9 29 2 *", last));
        assertNull(jobs.tick(last - 72_000_000L, false, false, "model-a"));
        assertEquals(id, jobs.tick(last, false, false, "model-a").id);
        assertNull("跑完那一次：暂停，等人工处理", jobs.tick(last + 60_000, false, true, "model-a"));
        LocalJobs.Job after = jobs.snapshot().get(0);
        assertFalse(after.enabled);
        assertTrue(after.status, after.status.contains("等不到下一次触发日期"));
        for (int i = 1; i <= 3; i++)
            assertNull("之后不再每 10 秒派发一回", jobs.tick(last + 120_000L * i, false, false, "model-a"));
    }

    // ---------- 相对路径的基准：模型给的 outputPath 按当前目录解析，和文档工具一样 ----------

    /** 假的 Document，路径算法和真的文档工具一样：相对这个对话的当前目录（Workspace.cd 会变） */
    private static Tool documentFollowing(final Workspace ws, final AtomicInteger writes) {
        return new Tool() {
            @Override public String name() { return "Document"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isReadOnly(JsonObject args) { return !args.has("outputPath"); }
            @Override public boolean isHighRisk(JsonObject args) { return args.has("outputPath"); }
            @Override public ToolResult execute(JsonObject args) {
                if (!args.has("outputPath")) return ToolResult.success("read");
                try {
                    Path out = com.minion.core.tools.PathsGuard.resolve(ws.cwd().toString(), args.get("outputPath").getAsString());
                    if (!com.minion.core.tools.PathsGuard.inside(ws.workDir(), out)) return ToolResult.error("路径在工作路径之外，已拒绝");
                    Files.createDirectories(out.getParent());
                    Files.write(out, "日报".getBytes(StandardCharsets.UTF_8));
                    writes.incrementAndGet();
                    return ToolResult.success("written " + out.getFileName());
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }
        };
    }

    @Test public void theModelsOutputPathIsResolvedAgainstTheCurrentDirectoryLikeTheToolsDo() throws Exception {
        Path root = project();
        Files.createDirectories(root.resolve("out"));                     // 用户授予的交付目录：项目根下的 out
        Files.createDirectories(root.resolve("a").resolve("out"));        // 以前交付目录按当前目录算，会算到这里来
        LocalJobs jobs = ledger(root);
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "日报"; form.kind = "cron"; form.cron = "0 18 * * *"; form.prompt = "把日报写进交付目录";
        form.allowedTools = new ArrayList<String>(Arrays.asList("Read", "Document"));
        form.grants = new ArrayList<String>(Collections.singletonList(DELIVER)); form.deliverDir = "out";
        jobs.saveJob(null, form, "model-a", true);
        String id = jobs.snapshot().get(0).id;
        jobs.setEnabled(id, true, "model-a");
        assertNull(jobs.tick(at(12, 14, 17, 0), false, false, "model-a"));
        LocalJobs.Job due = jobs.tick(at(12, 14, 18, 0), false, false, "model-a");
        assertNotNull(due);

        com.minion.core.tools.confirm.FakeConfirmUi nobody = new com.minion.core.tools.confirm.FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), nobody);
        gate.setWorkspaceRoot(root);
        AtomicInteger writes = new AtomicInteger();
        Workspace moved = new Workspace(root.toString());
        assertEquals(root.resolve("a"), moved.cd("a"));                   // 这个对话 cd 进了子目录 a
        ToolRegistry registry = new ToolRegistry();
        registry.register(documentFollowing(moved, writes));
        FakeLlmClient model = new FakeLlmClient();
        // 以前：交付目录按当前目录算成 a/out，产出路径却按项目根算成 a/out/x.md，于是放行，文档工具实际写到了 a/a/out/x.md
        model.addTurnWithTools(Collections.singletonList(call("Document", args("{\"action\":\"docx_report\",\"outputPath\":\"a/out/x.md\"}"))), null);
        model.addTurnWithTools(Collections.singletonList(call("Document", args("{\"action\":\"docx_report\",\"outputPath\":\"../out/ok.md\"}"))), null);
        model.addTurn("日报已写好。" + AgentLoop.TASK_COMPLETE_MARKER);
        model.stopStatuses.add("completed");
        AgentLoop loop = new AgentLoop(model, registry, new SystemPromptBuilder(null), gate, new RecordingUi(), null,
                moved, Session.create(root.toString(), "same-model"));
        try {
            loop.runScheduledTurn(due.prompt, true, new HashSet<String>(due.allowedTools), new String[]{due.id, due.title}, due);
            assertEquals("只有落进项目根下 out 的那一次写执行了（按当前目录解析出来落在别处的不算在交付目录里）", 1, writes.get());
            assertTrue("按当前目录解析正好落进交付目录的：照常写", Files.exists(root.resolve("out").resolve("ok.md")));
            assertFalse("以前：交付目录被算成 a/out，a/out/x.md 被放行，文档工具实际写到了 a/a/out/x.md",
                    Files.exists(root.resolve("a").resolve("a").resolve("out").resolve("x.md")));
            assertTrue("回合应正常结束", loop.lastTurnSucceeded());
        } finally { loop.shutdown(); }
    }
}
