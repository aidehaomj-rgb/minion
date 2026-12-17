package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Workspace;
import org.junit.After;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.minion.core.agent.AutomationRun.COMPLETED;
import static org.junit.Assert.*;

/**
 * 账本的互斥锁（2026-12-17 复核）：第四批的「写之前核对」还剩一个窗口——两个写入方都核对通过之后才分别落盘，后写的盖掉先写的。
 * 现在「读盘 → 核对 → 落盘」整段在账本锁里（{@link LedgerLock}）。这里用 {@link LocalJobs#beforeWrite} 把一个写入方
 * 确定性地停在「核对通过、还没落盘」那一步，看另一个写入方（同进程里的另一个实例；跨进程的见 {@code AutomationLedgerTwoProcessesTest}）
 * 是等它写完、再按盘上的最新内容改，而不是趁这个空当各写各的。等靠闸门，不靠计时；改动都经 {@link #attempt} 发出，断言直接读盘上的 jobs.json。
 */
public class AutomationLedgerLockTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    static final long T0 = ZonedDateTime.of(2026, 12, 14, 9, 0, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli();
    static final String PROMPT = "执行巡检正文", FP = "model-a";
    private Path root;

    @Before public void setUp() throws Exception { root = tmp.newFolder("project").toPath(); }
    @After public void tearDown() {
        LocalJobs.beforeWrite = null; LedgerLock.onContention = null; LedgerLock.waitMillis = 5000L;
    }

    private interface Op { void run() throws Exception; }

    /** 发出一次改动。没抛异常返回 null；抛了返回异常原文（不让它变成一次用例异常，由断言按结果判断） */
    private static String attempt(Op op) {
        try { op.run(); return null; }
        catch (Exception problem) { return problem.toString(); }
    }

    /** 另一个线程里的一个写入方：atWrite / go 是它停在落盘之前用的闸门，outcome 是结果，done 表示结束了 */
    private static final class Writer {
        final CountDownLatch atWrite = new CountDownLatch(1), go = new CountDownLatch(1), done = new CountDownLatch(1);
        final AtomicReference<String> outcome = new AtomicReference<String>();
        volatile Thread thread;
        Writer(String name) { thread = new Thread(() -> { outcome.set(attempt(op)); done.countDown(); }, name); }
        private Op op;
        void start(Op operation) { op = operation; thread.start(); }
    }

    /** 让这个写入方在「核对通过、还没落盘」那一步停住：它握着账本锁，等 go */
    private static void pauseAtWrite(Writer writer) {
        LocalJobs.beforeWrite = () -> {
            if (Thread.currentThread() != writer.thread) return;
            writer.atWrite.countDown();
            try { if (!writer.go.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("测试没有放行"); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt(); throw new IllegalStateException("等放行时被中断", interrupted);
            }
        };
    }

    private Path dir() { return dir("s1"); }
    private Path dir(String session) { return Paths.get(root.toString(), ".minion", "reliability", session); }
    private Path file() { return dir().resolve("jobs.json"); }
    /** 两个实例共用一份文件（都没有装调度器，所以都认为归自己调度——正是「一次性进程」那种情况） */
    private LocalJobs open() throws Exception { return open(dir()); }
    private LocalJobs open(Path dir) throws Exception { return new LocalJobs(new Workspace(root.toString()), dir); }
    private static String real(Path file) throws IOException { return new String(Files.readAllBytes(file), StandardCharsets.UTF_8); }
    private JsonArray onDisk() throws IOException { return JsonParser.parseString(real(file())).getAsJsonArray(); }
    private static JsonObject job(JsonArray disk, int index) { return disk.get(index).getAsJsonObject(); }
    private static JsonObject run(JsonObject job) {
        JsonArray runs = job.getAsJsonArray("runs");
        return runs.get(runs.size() - 1).getAsJsonObject();
    }
    private static String str(JsonObject object, String key) { return object.get(key).getAsString(); }
    private static List<String> titles(JsonArray disk) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < disk.size(); i++) out.add(str(job(disk, i), "title"));
        return out;
    }
    private static List<String> titles(LocalJobs jobs) {
        List<String> out = new ArrayList<String>();
        for (LocalJobs.Job j : jobs.snapshot()) out.add(j.title);
        return out;
    }
    private static LocalJobs.Job form(String title) {
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = title; form.kind = "timer"; form.intervalMinutes = 5; form.prompt = PROMPT;
        form.allowedTools = Collections.singletonList("Read");
        return form;
    }
    private static void add(LocalJobs jobs, String title) throws Exception { jobs.saveJob(null, form(title), FP); }
    private static String addCleanly(LocalJobs jobs, String title) throws Exception {
        String[] id = new String[1];
        assertNull(attempt(() -> jobs.saveJob(null, form(title), FP)));
        for (LocalJobs.Job j : jobs.snapshot()) if (title.equals(j.title)) return j.id;
        throw new IllegalStateException("没有登记上：" + title);
    }

    // ---------- 核对通过之后、落盘之前：另一个写入方要等 ----------

    /** 一个写入方停在「核对通过、还没落盘」：后来的等它写完，再按盘上的最新内容改——两边的修改都在盘上、也在两边的内存里。
     *  以前（只核对、不加锁）后来的趁这个空当直接写了，先来的落盘时核对不过，那一次修改作废 */
    @Test public void aWriterThatArrivesAfterTheCheckWaitsForTheWriteAndBothChangesLand() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "界面登记的");
        CountDownLatch contended = new CountDownLatch(1);
        LedgerLock.onContention = contended::countDown;
        Writer first = new Writer("ledger-first"), second = new Writer("ledger-second");
        try {
            pauseAtWrite(first);
            first.start(() -> add(gui, "界面新登记的"));
            assertTrue("先来的已经核对通过、停在落盘之前", first.atWrite.await(10, TimeUnit.SECONDS));
            second.start(() -> add(other, "另一个进程登记的"));
            assertTrue("后来的要等账本，不是趁空当往下写", contended.await(10, TimeUnit.SECONDS));
            assertEquals("等的时候没有写完", 1, second.done.getCount());
            first.go.countDown();
            assertTrue(second.done.await(20, TimeUnit.SECONDS));
        } finally { first.go.countDown(); }
        assertTrue(first.done.await(20, TimeUnit.SECONDS));
        assertNull("先来的照常存上：" + first.outcome.get(), first.outcome.get());
        assertNull("后来的等到了也存上：" + second.outcome.get(), second.outcome.get());
        List<String> expected = Arrays.asList("界面登记的", "界面新登记的", "另一个进程登记的");
        assertEquals("两边的修改都在盘上", expected, titles(onDisk()));
        assertEquals("后来的那一个是按盘上的最新内容改的，内存里也是三份", expected, titles(other));
        assertEquals("先来的那一个在它自己下一次改动之前还是自己的样子（界面刷新列表时才读盘）",
                Arrays.asList("界面登记的", "界面新登记的"), titles(gui));
        assertEquals(a, str(job(onDisk(), 0), "id"));
    }

    /** 刚打开的账本读盘对账时也会落盘（把上一轮留下的运行记掉）：另一个进程停在落盘之前时，正在跑的这一边回报「已接受」要等它；
     *  等到之后按盘上的最新内容改，本实例自己正在跑的那一条记录照旧以它为准（第四批的规则） */
    @Test public void aLedgerThatIsOpeningTakesTheLockSoAnInFlightReceiptWaitsForIt() throws Exception {
        LocalJobs gui = open();
        String a = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(a, true, FP)));
        String[] runId = new String[1];
        assertNull(attempt(() -> runId[0] = gui.claimManual(a, T0, FP).activeRunId));
        CountDownLatch contended = new CountDownLatch(1);
        LedgerLock.onContention = contended::countDown;
        Writer opener = new Writer("ledger-opener"), running = new Writer("ledger-running");
        try {
            pauseAtWrite(opener);
            opener.start(() -> open());
            assertTrue("启动时对账要落盘，停在了落盘之前", opener.atWrite.await(10, TimeUnit.SECONDS));
            running.start(() -> assertTrue(gui.dispatchAccepted(runId[0], gui.ownerEpoch(), T0 + 1000)));
            assertTrue("回报要等账本", contended.await(10, TimeUnit.SECONDS));
            assertEquals("等的时候没有写", 1, running.done.getCount());
            opener.go.countDown();
            assertTrue(running.done.await(20, TimeUnit.SECONDS));
        } finally { opener.go.countDown(); }
        assertTrue(opener.done.await(20, TimeUnit.SECONDS));
        assertNull("启动对账的那一个照常打开：" + opener.outcome.get(), opener.outcome.get());
        assertNull("正在跑的那一个等到了，回执被采纳：" + running.outcome.get(), running.outcome.get());
        JsonObject onDisk = job(onDisk(), 0);
        assertTrue("本实例正在跑的那一条记录以它为准：任务还是启用的", onDisk.get("enabled").getAsBoolean());
        assertEquals(AutomationRun.ADMITTED, str(run(onDisk), "dispatchState"));
    }

    /** 刚拿到调度权的那个进程 reload() 时对账也会落盘：同样在锁里 */
    @Test public void aLedgerThatReloadsTakesTheLockSoAnInFlightReceiptWaitsForIt() throws Exception {
        LocalJobs gui = open(), other = open();
        String a = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(a, true, FP)));
        String[] runId = new String[1];
        assertNull(attempt(() -> runId[0] = gui.claimManual(a, T0, FP).activeRunId));
        CountDownLatch contended = new CountDownLatch(1);
        LedgerLock.onContention = contended::countDown;
        Writer reloader = new Writer("ledger-reloader"), running = new Writer("ledger-running");
        try {
            pauseAtWrite(reloader);
            reloader.start(other::reload);
            assertTrue("重新读盘时对账要落盘，停在了落盘之前", reloader.atWrite.await(10, TimeUnit.SECONDS));
            running.start(() -> assertTrue(gui.dispatchAccepted(runId[0], gui.ownerEpoch(), T0 + 1000)));
            assertTrue("回报要等账本", contended.await(10, TimeUnit.SECONDS));
            assertEquals("等的时候没有写", 1, running.done.getCount());
            reloader.go.countDown();
            assertTrue(running.done.await(20, TimeUnit.SECONDS));
        } finally { reloader.go.countDown(); }
        assertTrue(reloader.done.await(20, TimeUnit.SECONDS));
        assertNull("重新读盘的那一个照常完成：" + reloader.outcome.get(), reloader.outcome.get());
        assertNull("正在跑的那一个等到了，回执被采纳：" + running.outcome.get(), running.outcome.get());
        assertEquals(AutomationRun.ADMITTED, str(run(job(onDisk(), 0)), "dispatchState"));
    }

    // ---------- 锁本身的几条规矩 ----------

    /** 兼容入口 tick 里先 finish 再 claimDue：同一个线程重入账本锁，不会自己等自己等到按「正被改写」报错 */
    @Test public void theLegacyTickReentersTheLockInsteadOfWaitingForItself() throws Exception {
        LocalJobs gui = open();
        String a = addCleanly(gui, "巡检");
        assertNull(attempt(() -> gui.setEnabled(a, true, FP)));
        assertNull(attempt(() -> gui.claimManual(a, T0, FP)));
        String outcome = attempt(() -> assertNull("没有别的到期的运行", gui.tick(T0 + 1000, false, true, FP)));
        assertNull("结算上一轮、再看看有没有到期的：" + outcome, outcome);
        assertNull("上一轮已经结算", gui.activeJob());
        assertEquals(COMPLETED, str(run(job(onDisk(), 0)), "dispatchState"));
    }

    /** 别的写入方握着账本不放、等过了上限：按「正被别的进程改写」报给调用方，这次修改不保存、内存里也不动；握着的那个照常存上 */
    @Test public void aWriterThatCannotGetTheLedgerInTimeReportsBusyAndChangesNothing() throws Exception {
        LedgerLock.waitMillis = 200;
        LocalJobs gui = open();
        String a = addCleanly(gui, "界面登记的");
        LocalJobs other = open();                                   // 它读到了这一项；下面按「内存里没动」核对
        Writer holder = new Writer("ledger-holder"), late = new Writer("ledger-late");
        try {
            pauseAtWrite(holder);
            holder.start(() -> add(gui, "握着账本的"));
            assertTrue(holder.atWrite.await(10, TimeUnit.SECONDS));
            late.start(() -> add(other, "等不及的"));
            assertTrue("等不到就该报错、不该一直挂着", late.done.await(20, TimeUnit.SECONDS));
            assertTrue("报的是「正被别的进程改写」：" + late.outcome.get(),
                    late.outcome.get() != null && late.outcome.get().contains(LedgerLock.BUSY));
            assertEquals("内存里没动", Collections.singletonList("界面登记的"), titles(other));
            holder.go.countDown();
            assertTrue(holder.done.await(20, TimeUnit.SECONDS));
        } finally { holder.go.countDown(); }
        assertNull("握着的那个照常存上：" + holder.outcome.get(), holder.outcome.get());
        assertEquals(Arrays.asList("界面登记的", "握着账本的"), titles(onDisk()));
    }

    /** 一个写入方握着账本（停在落盘之前），另一个写入方在等锁：这时读账本（界面刷新列表）不被牵连——等锁不占着实例的监视器。
     *  要等锁的是改动入口自己（界面上保存任务时界面线程等的就是这一下，见行为变化） */
    @Test public void readingTheLedgerIsNotHeldUpWhileAWriterWaitsForTheLock() throws Exception {
        LocalJobs gui = open();
        addCleanly(gui, "界面登记的");
        LocalJobs other = open();
        CountDownLatch contended = new CountDownLatch(1), read = new CountDownLatch(1);
        LedgerLock.onContention = contended::countDown;
        Writer holder = new Writer("ledger-holder"), waiter = new Writer("ledger-waiter");
        AtomicReference<List<String>> seen = new AtomicReference<List<String>>();
        try {
            pauseAtWrite(holder);
            holder.start(() -> add(gui, "握着账本的"));
            assertTrue(holder.atWrite.await(10, TimeUnit.SECONDS));
            waiter.start(() -> add(other, "等账本的"));
            assertTrue("另一个写入方在等账本", contended.await(10, TimeUnit.SECONDS));
            Thread reader = new Thread(() -> { seen.set(titles(other)); read.countDown(); }, "ledger-reader");
            reader.start();
            assertTrue("等锁的写入方不该占着账本：读列表照常返回", read.await(5, TimeUnit.SECONDS));
            assertEquals(Collections.singletonList("界面登记的"), seen.get());
            holder.go.countDown();
            assertTrue(waiter.done.await(20, TimeUnit.SECONDS));
        } finally { holder.go.countDown(); }
        assertNull("等到了也存上：" + waiter.outcome.get(), waiter.outcome.get());
    }

    /** 一份账本一把锁：别的对话的账本（另一个目录）不被牵连 */
    @Test public void theLockIsPerLedgerSoAnotherSessionIsNotHeldUp() throws Exception {
        LocalJobs s1 = open(dir("s1")), s2 = open(dir("s2"));
        CountDownLatch contended = new CountDownLatch(1);
        LedgerLock.onContention = contended::countDown;
        Writer holder = new Writer("ledger-holder");
        Writer neighbour = new Writer("ledger-neighbour");
        try {
            pauseAtWrite(holder);
            holder.start(() -> add(s1, "这个对话的"));
            assertTrue(holder.atWrite.await(10, TimeUnit.SECONDS));
            neighbour.start(() -> add(s2, "另一个对话的"));
            assertTrue("另一个账本不用等", neighbour.done.await(10, TimeUnit.SECONDS));
            assertEquals("另一个账本没有撞上锁", 1, contended.getCount());
            holder.go.countDown();
            assertTrue(holder.done.await(20, TimeUnit.SECONDS));
        } finally { holder.go.countDown(); }
        assertNull(neighbour.outcome.get());
        assertNull(holder.outcome.get());
        assertEquals(Collections.singletonList("这个对话的"), titles(JsonParser.parseString(real(dir("s1").resolve("jobs.json"))).getAsJsonArray()));
        assertEquals(Collections.singletonList("另一个对话的"), titles(JsonParser.parseString(real(dir("s2").resolve("jobs.json"))).getAsJsonArray()));
    }
}
