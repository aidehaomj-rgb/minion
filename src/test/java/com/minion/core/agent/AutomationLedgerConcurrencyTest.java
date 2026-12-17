package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.Workspace;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.minion.core.agent.AutomationRun.COMPLETED;
import static org.junit.Assert.*;

/**
 * WP14「两个进程同时改同一份账本」的乐观并发校验（2026-12-17 审计修复第四批）。
 * 以前谁后写谁覆盖：界面在跑，另一个进程（一次性命令行用 Cron 工具、有人手改文件）改过 jobs.json，这一边下一次落盘就把对方的修改盖掉。
 * 现在：每个改动入口过了归属检查先看盘上的有没有被别人改过（改过就原样采用），写之前再核对一次；核对不过不写、采用盘上的、报给调用方重试。
 * 文件不在（还没建过、被删了、目录被挪走）不算「被改过」：内存里的照旧，下一次落盘按内存里的重新写出来。
 * 时刻全部由调用方传入，不睡等；「改在内存里的那一会儿别人写了盘」用换掉读盘那一步的办法确定性地做出来。
 * 改动都经 {@link #attempt} 发出：抛了异常不往外冒，留给后面的断言按结果说话。断言直接读磁盘上的 jobs.json。
 */
public class AutomationLedgerConcurrencyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    static final long T0 = ZonedDateTime.of(2026, 12, 14, 9, 0, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli();
    static final String PROMPT = "执行巡检正文";
    static final String FP = "model-a";
    private Path root;

    @Before public void setUp() throws Exception { root = tmp.newFolder("project").toPath(); }

    private interface Op { void run() throws Exception; }

    /** 发出一次改动。没抛异常返回 null；抛了返回异常原文（不让它变成一次用例异常，由断言按结果判断） */
    private static String attempt(Op op) {
        try { op.run(); return null; }
        catch (Exception problem) { return problem.toString(); }
    }

    private Path dir() { return Paths.get(root.toString(), ".minion", "reliability", "s1"); }
    private Path file() { return dir().resolve("jobs.json"); }
    /** 两个实例共用一份文件（都没有装调度器，所以都认为归自己调度——正是「一次性进程」那种情况） */
    private LocalJobs open() throws Exception { return new LocalJobs(new Workspace(root.toString()), dir()); }
    private LocalJobs open(LocalJobs.Disk reader) throws Exception { return new LocalJobs(new Workspace(root.toString()), dir(), null, reader); }
    private static String real(Path file) throws IOException { return new String(Files.readAllBytes(file), StandardCharsets.UTF_8); }
    private String text() throws IOException { return real(file()); }
    private JsonArray onDisk() throws IOException { return JsonParser.parseString(text()).getAsJsonArray(); }
    private static JsonObject job(JsonArray disk, int index) { return disk.get(index).getAsJsonObject(); }
    private static JsonObject run(JsonObject job) {
        JsonArray runs = job.getAsJsonArray("runs");
        return runs.get(runs.size() - 1).getAsJsonObject();
    }
    private static String str(JsonObject object, String key) { return object.get(key).getAsString(); }
    private static boolean absent(JsonObject object, String key) { return object.get(key) == null || object.get(key).isJsonNull(); }
    private static List<String> ids(JsonArray disk) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < disk.size(); i++) out.add(str(job(disk, i), "id"));
        return out;
    }
    private static List<String> ids(LocalJobs jobs) {
        List<String> out = new ArrayList<String>();
        for (LocalJobs.Job j : jobs.snapshot()) out.add(j.id);
        return out;
    }
    private static LocalJobs.Job form(String id, String title) {
        LocalJobs.Job form = new LocalJobs.Job();
        form.id = id; form.title = title; form.kind = "timer"; form.intervalMinutes = 5; form.prompt = PROMPT;
        form.allowedTools = Collections.singletonList("Read");
        return form;
    }
    /** 登记一项新的定时任务；返回账本给它的 id（登记之前可能先采用了盘上的，所以按标题找，不按序号） */
    private static String add(LocalJobs jobs, String title) throws Exception {
        jobs.saveJob(null, form(null, title), FP);
        for (LocalJobs.Job j : jobs.snapshot()) if (title.equals(j.title)) return j.id;
        throw new IllegalStateException("没有登记上：" + title);
    }
    /** 登记一项并断言没有报错；返回它的 id */
    private static String addCleanly(LocalJobs jobs, String title) throws Exception {
        String[] id = new String[1];
        assertNull(attempt(() -> id[0] = add(jobs, title)));
        return id[0];
    }
    /** 别的进程「写盘」：在现有的任务后面加一项 x（和真正的账本写出来的一样） */
    private static void external(Path file) throws IOException {
        JsonArray disk = JsonParser.parseString(real(file)).getAsJsonArray();
        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        disk.add(gson.toJsonTree(form("x", "别的进程登记的")));
        AtomicFiles.writeText(file, gson.toJson(disk), StandardCharsets.UTF_8);
    }

    // ---------- 两个实例共用一份文件：后写的不再覆盖先写的 ----------

    /** 另一个进程改过之后这一边才改：先采用盘上的，再把自己的改动写上去——两边都在；反过来也一样 */
    @Test public void aSecondWriterAdoptsTheFirstOnesChangeInsteadOfClobberingIt() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "界面登记的"), b = addCleanly(other, "另一个进程登记的");
        assertEquals(Arrays.asList(a, b), ids(onDisk()));
        assertEquals(Arrays.asList(a, b), ids(other));
        // 界面那边的内存还是改之前的样子：它下一次改动之前也先采用
        assertNull(attempt(() -> gui.setEnabled(b, true, FP)));
        assertEquals(Arrays.asList(a, b), ids(onDisk()));
        assertTrue("界面上那次启用写上去了", job(onDisk(), 1).get("enabled").getAsBoolean());
        assertEquals(Arrays.asList(a, b), ids(gui));
    }

    /** 改在内存里的那一会儿别的进程写了盘（写之前核对到）：不盖上去，采用盘上的，报给调用方；重试一次就成 */
    @Test public void aWriteThatRacesAnotherProcessIsRefusedAndTheDiskVersionIsKept() throws Exception {
        Path file = file();
        AtomicInteger skip = new AtomicInteger(-1);        // ≥ 0 = 已上膛：再读这么多次之后、那一次读之前，别的进程写盘
        LocalJobs.Disk racing = () -> {
            if (skip.get() >= 0 && skip.decrementAndGet() < 0) { external(file); skip.set(-1); }
            return real(file);
        };
        LocalJobs gui = open(racing);
        String a = addCleanly(gui, "旧的");
        skip.set(1);                                       // 下一次改动的两次读：入口核对放过，写之前核对那一次插
        String refused = attempt(() -> add(gui, "这次没存上的"));
        assertTrue(refused, refused != null && refused.contains(LocalJobs.CONFLICT));
        assertEquals("盘上留着别人的修改，这次修改没有盖上去", Arrays.asList(a, "x"), ids(onDisk()));
        assertEquals("内存里的已经是盘上的了", Arrays.asList(a, "x"), ids(gui));
        String b = addCleanly(gui, "重试的");
        assertEquals(Arrays.asList(a, "x", b), ids(onDisk()));
    }

    /** 采用盘上的内容时不把本实例自己正在跑的那一次运行弄丢：单飞照旧，跑完的结果照常入账 */
    @Test public void adoptingKeepsThisInstancesOwnRunAndItsResultStillLands() throws Exception {
        LocalJobs gui = open(), other = open();            // other 先打开：那时盘上还没有运行，不会把它当成崩溃残留对账掉
        String x = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(x, true, FP)));
        String[] runId = new String[1];
        assertNull(attempt(() -> runId[0] = gui.claimManual(x, T0, FP).activeRunId));
        // 另一个进程在运行期间登记了别的任务：它先采用盘上的（x 的运行原样保留），再写自己的
        String y = addCleanly(other, "另一个进程登记的");
        JsonObject first = job(onDisk(), 0);
        assertEquals(x, str(first, "id"));
        assertEquals(runId[0], str(first, "activeRunId"));
        assertEquals("dispatched", str(first, "status"));
        assertNull("别的实例的运行不归它管", other.activeJob());
        // 界面这边心跳、结算之前也先采用盘上的：自己的那一次运行还在，不会再去认领第二项
        assertNull(attempt(() -> gui.heartbeat(runId[0], gui.ownerEpoch(), T0 + 1000)));
        assertEquals(Arrays.asList(x, y), ids(gui));
        assertNotNull("自己正在进行的那一次运行接着认", gui.activeJob());
        assertEquals(x, gui.activeJob().id);
        assertNull("运行期间不认领第二项", gui.claimDue(T0 + 2000, true, FP));
        AtomicBoolean finished = new AtomicBoolean();
        assertNull(attempt(() -> finished.set(gui.onRunFinished(runId[0], gui.ownerEpoch(), COMPLETED, null, null, "completed/reviewer_completed", T0 + 3000))));
        assertTrue("跑完的结果照常入账", finished.get());
        first = job(onDisk(), 0);
        assertTrue(absent(first, "activeRunId"));
        assertEquals("手动运行完成之后回到等待触发", "armed", str(first, "status"));
        assertEquals(COMPLETED, str(run(first), "dispatchState"));
        assertEquals(Arrays.asList(x, y), ids(onDisk()));
    }

    /** 采用之后内存里的排程按盘上的下一次触发时刻重建：下一次要醒的时刻不变 */
    @Test public void theInMemoryScheduleIsRebuiltFromTheAdoptedFile() throws Exception {
        LocalJobs gui = open(), other = open();
        String c = addCleanly(gui, "每五分钟");
        assertNull(attempt(() -> gui.setEnabled(c, true, FP)));
        assertNull("第一次只记锚点", gui.claimDue(T0, true, FP));
        long wake = gui.nextWakeupMillis(T0);
        assertTrue(wake > T0);
        addCleanly(other, "另一个进程登记的");
        addCleanly(gui, "新增的");                             // 任何一个改动入口都先采用盘上的（登记不改已有任务的排程）
        assertEquals(wake, gui.nextWakeupMillis(T0));
        assertEquals(T0 + 5 * 60_000L, gui.nextFireAt(c));
    }

    /** 界面上保存之前的预检也按盘上的算：别的进程已经把第 10 项登记上了，这边内存里还是 9 项 */
    @Test public void thePreSaveCheckCountsWhatIsOnDisk() throws Exception {
        LocalJobs gui = open(), other = open();
        for (int i = 1; i <= 9; i++) addCleanly(gui, "第" + i + "项");
        addCleanly(other, "别的进程登记的第十项");
        assertEquals(10, onDisk().size());
        assertNotNull("盘上已经满了", gui.problemWith(null, form(null, "界面上的第十项")));
        String refused = attempt(() -> gui.saveJob(null, form(null, "界面上的第十项"), FP));
        assertTrue(refused, refused != null && refused.contains("最多 10 项"));
        assertEquals("盘上没变", 10, onDisk().size());
    }

    /** 文件在盘上不见了（被杀毒软件隔离、同步工具一时挪走）不算「被别的进程改过」：没有改动就不落盘，下一次改动按内存里的重新写出来，任务不丢 */
    @Test public void aDeletedLedgerIsWrittenBackFromMemoryOnTheNextChange() throws Exception {
        LocalJobs gui = open();
        String a = addCleanly(gui, "旧的");
        Files.delete(file());
        assertFalse("盘上没变就不重新读", gui.refresh());
        assertNull("没到期的运行不认领", gui.claimDue(T0, true, FP));
        assertFalse("没有改动就不落盘", Files.exists(file()));
        String b = addCleanly(gui, "新的");
        assertEquals(Arrays.asList(a, b), ids(onDisk()));
        assertEquals(Arrays.asList(a, b), ids(gui));
    }

    /** 账本目录被挪走、原位置换成一个文件：报的是写入失败（不是「被别的进程改过」），内存里的任务还在；目录回来之后照常 */
    @Test public void aMissingLedgerDirectoryIsAWriteFailureNotAConflict() throws Exception {
        LocalJobs gui = open();
        String a = addCleanly(gui, "巡检");
        Path moved = dir().resolveSibling("s1-moved");
        Files.move(dir(), moved);
        Files.write(dir(), new byte[0]);
        try {
            String failure = attempt(() -> add(gui, "新的"));
            assertTrue("写不成盘就该报错", failure != null);
            assertFalse(failure, failure.contains(LocalJobs.CONFLICT));
        } finally { Files.delete(dir()); Files.move(moved, dir()); }
        assertEquals("内存里的任务还在", Collections.singletonList(a), ids(gui));
        String b = addCleanly(gui, "新的");
        assertEquals(Arrays.asList(a, b), ids(onDisk()));
    }

    /** 手改坏了的文件：不采用、也不盖上去，照旧报「记录损坏」 */
    @Test public void aCorruptExternalWriteIsNeitherAdoptedNorOverwritten() throws Exception {
        LocalJobs gui = open();
        String a = addCleanly(gui, "旧的");
        Files.write(file(), "{ 不是数组".getBytes(StandardCharsets.UTF_8));
        String failure = attempt(() -> add(gui, "新的"));
        assertTrue(failure, failure != null && failure.contains("记录损坏"));
        assertEquals("{ 不是数组", text());
        assertEquals(Collections.singletonList(a), ids(gui));
    }

    /** 调度的那一个也能用 refresh 看到别的进程的改动（以前它直接返回 false） */
    @Test public void refreshWorksForTheSchedulerToo() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "界面登记的");
        assertFalse("盘上没变就不重新读", gui.refresh());
        String b = addCleanly(other, "另一个进程登记的");
        assertTrue(gui.refresh());
        assertEquals(Arrays.asList(a, b), ids(gui));
    }

    // ---------- 每一个改动入口都先采用盘上的（逐个入口核对，少一个都会盖掉别人的修改） ----------

    /** 界面这边有一项任务正在运行（手动认领的）；那之后另一个进程登记了一项 */
    private static final class InFlight {
        LocalJobs gui, other;
        String a, runId, y;
    }
    private InFlight inFlight() throws Exception {
        InFlight l = new InFlight();
        l.gui = open(); l.other = open();
        l.a = addCleanly(l.gui, "巡检");
        assertNull(attempt(() -> l.gui.setEnabled(l.a, true, FP)));
        String[] runId = new String[1];
        assertNull(attempt(() -> runId[0] = l.gui.claimManual(l.a, T0, FP).activeRunId));
        l.runId = runId[0];
        l.y = addCleanly(l.other, "另一个进程登记的");
        return l;
    }
    /** 改动之后：盘上和内存里都是两边的，而且 a 那一项（盘上的）带着 effect 这一段 */
    private void kept(LocalJobs gui, String a, String y, String entry, String effect) throws Exception {
        assertEquals(entry + "：盘上两边的都在", Arrays.asList(a, y), ids(onDisk()));
        assertEquals(entry + "：内存里也是两边的", Arrays.asList(a, y), ids(gui));
        if (effect != null) assertTrue(entry + "：" + effect + "，盘上是 " + first(), first().toString().contains(effect));
    }
    private JsonObject first() throws IOException { return job(onDisk(), 0); }

    @Test public void editingAJobKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检"), y = addCleanly(other, "另一个进程登记的");
        assertNull(attempt(() -> gui.saveJob(a, form(a, "改过的"), FP)));
        kept(gui, a, y, "改一项", "\"title\":\"改过的\"");
    }
    @Test public void addingAJobKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检"), y = addCleanly(other, "另一个进程登记的");
        String n = addCleanly(gui, "新增的");
        assertEquals("盘上三项都在", Arrays.asList(a, y, n), ids(onDisk()));
        assertEquals(Arrays.asList(a, y, n), ids(gui));
    }
    @Test public void pausingAJobKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检"), y = addCleanly(other, "另一个进程登记的");
        assertNull(attempt(() -> gui.setEnabled(a, false, FP)));
        kept(gui, a, y, "停用一项", "\"enabled\":false");
    }
    @Test public void deletingAJobKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检"), y = addCleanly(other, "另一个进程登记的");
        assertNull(attempt(() -> gui.deleteJob(a)));
        assertEquals("只删自己那一项", Collections.singletonList(y), ids(onDisk()));
        assertEquals(Collections.singletonList(y), ids(gui));
    }
    @Test public void importingAWholeTableKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检"), y = addCleanly(other, "另一个进程登记的");
        LocalJobs.Job[] table = new Gson().fromJson(text(), LocalJobs.Job[].class);   // 界面拿盘上的（已经是两项）整表导入
        for (LocalJobs.Job j : table) if (j.id.equals(a)) j.title = "改过的";
        assertNull(attempt(() -> gui.configure(new Gson().toJson(table), FP)));
        kept(gui, a, y, "整表导入", "\"title\":\"改过的\"");
    }
    @Test public void pausingEverythingKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检"), y = addCleanly(other, "另一个进程登记的");
        assertNull(attempt(() -> gui.enable(false)));
        kept(gui, a, y, "全部停用", "\"enabled\":false");
        assertFalse("别人的那一项也停了", job(onDisk(), 1).get("enabled").getAsBoolean());
    }
    @Test public void claimingADueRunKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(a, true, FP)));
        assertNull("第一次只记锚点", gui.claimDue(T0, true, FP));
        String y = addCleanly(other, "另一个进程登记的");
        String[] claimed = new String[1];
        assertNull(attempt(() -> claimed[0] = gui.claimDue(T0 + 5 * 60_000L, true, FP).id));
        assertEquals(a, claimed[0]);
        kept(gui, a, y, "认领到期的运行", "\"status\":\"dispatched\"");
    }
    @Test public void runningNowKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(a, true, FP)));
        String y = addCleanly(other, "另一个进程登记的");
        String[] runId = new String[1];
        assertNull(attempt(() -> runId[0] = gui.claimManual(a, T0, FP).activeRunId));
        kept(gui, a, y, "立即运行", "\"status\":\"dispatched\"");
    }
    @Test public void aLateAcceptanceKeepsTheOtherOnesAddition() throws Exception {
        InFlight l = inFlight();
        boolean[] accepted = {false};
        assertNull(attempt(() -> accepted[0] = l.gui.dispatchAccepted(l.runId, l.gui.ownerEpoch(), T0 + 1000)));
        assertTrue("宿主的接受照常算数", accepted[0]);
        kept(l.gui, l.a, l.y, "宿主接受派发", "\"dispatchState\":\"admitted\"");
    }
    @Test public void aRejectedDispatchKeepsTheOtherOnesAddition() throws Exception {
        InFlight l = inFlight();
        Object[] retry = new Object[1];
        assertNull(attempt(() -> retry[0] = l.gui.dispatchRejected(l.runId, l.gui.ownerEpoch(), AutomationRun.TRANSIENT_DISPATCH, "派发失败", T0 + 1000)));
        assertNotNull("照常安排重试", retry[0]);
        kept(l.gui, l.a, l.y, "派发被拒、等着重试", "\"status\":\"retry_wait\"");
    }
    @Test public void aRetryThatIsDueKeepsTheOtherOnesAddition() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(a, true, FP)));
        String[] runId = new String[1];
        assertNull(attempt(() -> runId[0] = gui.claimManual(a, T0, FP).activeRunId));
        assertNull(attempt(() -> gui.dispatchRejected(runId[0], gui.ownerEpoch(), AutomationRun.TRANSIENT_DISPATCH, "派发失败", T0 + 1000)));
        long wait = AutomationRetry.delayMillis(1, AutomationRetry.DEFAULT_BASE_MILLIS, AutomationRetry.DEFAULT_CAP_MILLIS);
        String y = addCleanly(other, "另一个进程登记的");
        Object[] retried = new Object[1];
        assertNull(attempt(() -> retried[0] = gui.retryDue(T0 + 1000 + wait)));
        assertNotNull("到点的重试照常领", retried[0]);
        kept(gui, a, y, "到点的重试", "\"attempt\":2");
    }
    @Test public void aRunThatStartsKeepsTheOtherOnesAddition() throws Exception {
        InFlight l = inFlight();
        boolean[] started = {false};
        assertNull(attempt(() -> started[0] = l.gui.runStarted(l.runId, l.gui.ownerEpoch(), T0 + 1000)));
        assertTrue(started[0]);
        kept(l.gui, l.a, l.y, "这一轮开始执行", "\"executionState\":\"running\"");
    }
    @Test public void aHeartbeatKeepsTheOtherOnesAddition() throws Exception {
        InFlight l = inFlight();
        assertNull(attempt(() -> l.gui.heartbeat(l.runId, l.gui.ownerEpoch(), T0 + 1000)));
        kept(l.gui, l.a, l.y, "心跳", "\"heartbeatAt\":" + (T0 + 1000));
    }
    @Test public void aFinishedRunKeepsTheOtherOnesAddition() throws Exception {
        InFlight l = inFlight();
        boolean[] finished = {false};
        assertNull(attempt(() -> finished[0] = l.gui.onRunFinished(l.runId, l.gui.ownerEpoch(), COMPLETED, null, null, "completed/reviewer_completed", T0 + 2000)));
        assertTrue("结算照常入账", finished[0]);
        kept(l.gui, l.a, l.y, "结算", "\"status\":\"armed\"");
    }
    @Test public void aCancelledRunKeepsTheOtherOnesAddition() throws Exception {
        InFlight l = inFlight();
        Object[] cancelled = new Object[1];
        assertNull(attempt(() -> cancelled[0] = l.gui.cancel(l.runId, l.gui.ownerEpoch(), "用户停止", T0 + 2000)));
        assertNotNull(cancelled[0]);
        kept(l.gui, l.a, l.y, "取消当前这次运行", "\"dispatchState\":\"cancelled\"");
    }

    // ---------- 正在跑的那一项以正在跑它的实例为准 ----------

    /** 登记一项并点「立即运行」，宿主已经接受派发；返回 { 任务 id, runId } */
    private String[] admitted(LocalJobs gui) throws Exception {
        String a = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(a, true, FP)));
        String[] runId = new String[1];
        assertNull(attempt(() -> runId[0] = gui.claimManual(a, T0, FP).activeRunId));
        assertNull(attempt(() -> gui.dispatchAccepted(runId[0], gui.ownerEpoch(), T0 + 500)));
        return new String[] { a, runId[0] };
    }

    /** 别的实例启动时按「上一个进程已经退出」对账，把本实例正在跑的那一次运行记成「状态未知」并写了盘：
     *  这一条记录以正在跑它的本实例为准（下一次落盘就写回来），别的任务采用盘上的；结算照常入账 */
    @Test public void anInstanceThatIsStillRunningKeepsItsOwnRunWhenAnotherInstanceReconciledIt() throws Exception {
        LocalJobs gui = open();
        String[] live = admitted(gui);
        String a = live[0], runId = live[1];
        open();                                                                  // 另一个进程启动：对账、落盘
        assertEquals("别的进程按「程序在运行中退出」对账了", "paused: 上次执行状态未知，请人工检查", str(first(), "status"));
        LocalJobs started = open();
        String y = addCleanly(started, "另一个进程登记的");
        assertNull(attempt(() -> gui.heartbeat(runId, gui.ownerEpoch(), T0 + 1000)));
        assertNotNull("自己正在进行的那一次运行接着认", gui.activeJob());
        assertEquals(a, gui.activeJob().id);
        boolean[] finished = { false };
        assertNull(attempt(() -> finished[0] = gui.onRunFinished(runId, gui.ownerEpoch(), COMPLETED, null, null, "completed/reviewer_completed", T0 + 2000)));
        assertTrue("结算照常入账", finished[0]);
        kept(gui, a, y, "启动对账之后再结算", "\"status\":\"armed\"");
        assertEquals(COMPLETED, str(run(first()), "dispatchState"));
        assertNull("结算之后这一项不再在跑", gui.activeJob());
    }

    /** 正在跑的那一项被别的实例删了（它那边对账之后这一项不算在跑）：本实例的运行记录放回原处、接着结算，不会因为「账本里没这项了」变成无处结算 */
    @Test public void aRunStillSettlesWhenAnotherInstanceDeletedItsJob() throws Exception {
        LocalJobs gui = open();
        String[] live = admitted(gui);
        String a = live[0], runId = live[1];
        String b = addCleanly(gui, "另一项");
        LocalJobs started = open();
        assertNull(attempt(() -> started.deleteJob(a)));
        assertEquals("别的进程确实删掉了", Collections.singletonList(b), ids(onDisk()));
        boolean[] finished = { false };
        assertNull(attempt(() -> finished[0] = gui.onRunFinished(runId, gui.ownerEpoch(), COMPLETED, null, null, "completed/reviewer_completed", T0 + 2000)));
        assertTrue("结算照常入账", finished[0]);
        assertEquals("运行记录放回原来的位置", Arrays.asList(a, b), ids(onDisk()));
        assertTrue(absent(first(), "activeRunId"));
        assertEquals("armed", str(first(), "status"));
        assertNull(gui.activeJob());
    }
}
