package com.minion.core.tools.dev;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.RuntimeJobRegistry;
import com.minion.core.agent.RuntimeJobRegistry.Status;
import com.minion.core.config.SessionContextConfig;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** P1-A 后台持久会话：双流排水与游标压测、有界 write_stdin、三类超时、TTY 回退与重启 orphan 口径。 */
public class ProcessToolSessionTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static JsonObject args(String action) { JsonObject o = new JsonObject(); o.addProperty("action", action); return o; }

    private static JsonObject parse(ToolResult r) {
        assertNotNull(r);
        assertNotNull(r.output);
        return new JsonParser().parse(r.output).getAsJsonObject();
    }

    private static String command(String... modeArgs) throws Exception {
        boolean win = System.getProperty("os.name", "").startsWith("Windows");
        String javaExe = new File(System.getProperty("java.home"), "bin/" + (win ? "java.exe" : "java")).getAbsolutePath();
        String cp = new File(SessionProcessWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getAbsolutePath();
        List<String> parts = new ArrayList<String>();
        parts.add(quote(javaExe)); parts.add("-cp"); parts.add(quote(cp)); parts.add(quote(SessionProcessWorker.class.getName()));
        for (String a : modeArgs) parts.add(quote(a));
        StringBuilder sb = new StringBuilder();
        for (String p : parts) { if (sb.length() > 0) sb.append(' '); sb.append(p); }
        return sb.toString();
    }

    private static String quote(String s) { return "\"" + s + "\""; }

    private static String expectedOut(int total) {
        byte[] b = new byte[total];
        for (int i = 0; i < total; i++) b[i] = (byte) ('A' + (i % 26));
        return new String(b, StandardCharsets.UTF_8);
    }

    private static String expectedErr(int total) {
        byte[] b = new byte[total];
        for (int i = 0; i < total; i++) b[i] = (byte) ('0' + (i % 10));
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test public void ttyUnsupportedAndDisabledSwitchHaveZeroProcessOrJobLeak() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()));
        try {
            JsonObject tty = args("session_start"); tty.addProperty("command", "anything"); tty.addProperty("tty", true);
            JsonObject res = parse(tool.execute(tty));
            assertFalse(res.get("ok").getAsBoolean());
            assertEquals("UNSUPPORTED_TTY", res.get("errorCategory").getAsString());
            assertEquals("UNSUPPORTED_TTY", res.get("category").getAsString());
            assertFalse(res.get("conPtySupported").getAsBoolean());
            assertFalse(res.get("spawned").getAsBoolean());
            assertTrue(tool.isHighRisk(args("session_start"))); // 启动进程仍走高危确认
            assertTrue(tool.isHighRisk(args("write_stdin")));
            assertFalse(tool.isHighRisk(args("session_read")));
            assertFalse(tool.isHighRisk(args("session_status")));
        } finally { tool.shutdown(); }

        ProcessTool t2 = new ProcessTool(new Workspace(root.toString()));
        try {
            JsonObject tty = args("session_start"); tty.addProperty("command", "anything"); tty.addProperty("tty", true);
            JsonObject res = parse(t2.execute(tty));
            assertEquals("UNSUPPORTED_TTY", res.get("errorCategory").getAsString());
            JsonObject argvTty = args("start"); argvTty.addProperty("runId", "tty-run"); argvTty.addProperty("tty", true);
            argvTty.addProperty("session", true);
            argvTty.addProperty("command", "echo nope");
            assertEquals("UNSUPPORTED_TTY", parse(t2.execute(argvTty)).get("errorCategory").getAsString());
            JsonObject winpty = args("session_start"); winpty.addProperty("command", "winpty cmd.exe");
            assertEquals("UNSUPPORTED_TTY", parse(t2.execute(winpty)).get("errorCategory").getAsString());
            assertEquals(0, t2.runtimeJobs().list().size());
            assertTrue(t2.runningSessionHandles().isEmpty());

            SessionContextConfig off = new SessionContextConfig(); off.bashSessionCursorEnabled = false;
            t2.setSessionContextConfig(off);
            JsonObject normal = args("session_start"); normal.addProperty("command", "echo hi");
            JsonObject disabled = parse(t2.execute(normal));
            assertEquals("SESSION_CURSOR_DISABLED", disabled.get("errorCategory").getAsString());
            assertEquals(0, t2.runtimeJobs().list().size());
        } finally { t2.shutdown(); }
    }

    @Test public void dualStreamFloodConcurrentCursorlessAndExplicitCursorsExactNoDupNoLoss() throws Exception {
        Path root = temp.newFolder().toPath();
        final ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("jobs.json"));
        tool.bindTask("task-flood", 3);
        tool.setSessionScope("session-A");
        try {
            JsonObject start = args("session_start"); start.addProperty("runId", "flood-run-1"); start.addProperty("command", command("flood"));
            JsonObject started = parse(tool.execute(start));
            assertTrue(started.toString(), started.get("ok").getAsBoolean());
            assertEquals("flood-run-1", started.get("runId").getAsString());
            assertEquals("task-flood", started.get("taskId").getAsString());
            assertEquals(3L, tool.runtimeJobs().get(started.get("jobId").getAsString()).revision);
            final String runId = "flood-run-1";

            final ConcurrentLinkedQueue<String> slices = new ConcurrentLinkedQueue<String>();
            final CountDownLatch done = new CountDownLatch(4);
            final AtomicBoolean stopReaders = new AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicLong maxOutSeen = new java.util.concurrent.atomic.AtomicLong();
            final java.util.concurrent.atomic.AtomicLong maxErrSeen = new java.util.concurrent.atomic.AtomicLong();
            final List<Throwable> failures = new ArrayList<Throwable>();
            List<Thread> readers = new ArrayList<Thread>();
            for (int t = 0; t < 4; t++) {
                Thread reader = new Thread(() -> {
                    try {
                        while (!stopReaders.get()) {
                            JsonObject a = args("session_read"); a.addProperty("runId", runId); a.addProperty("maxBytes", 12011);
                            JsonObject r = parse(tool.execute(a));
                            long outNext = r.get("nextStdoutCursor").getAsLong();
                            long errNext = r.get("nextStderrCursor").getAsLong();
                            updateMax(maxOutSeen, outNext); updateMax(maxErrSeen, errNext);
                            String out = r.get("stdout").getAsString();
                            String err = r.get("stderr").getAsString();
                            if (out.length() > 0) slices.add("O" + (outNext - out.getBytes(StandardCharsets.UTF_8).length) + ":" + out);
                            if (err.length() > 0) slices.add("E" + (errNext - err.getBytes(StandardCharsets.UTF_8).length) + ":" + err);
                        }
                    } catch (Throwable e) { synchronized (failures) { failures.add(e); } } finally { done.countDown(); }
                }, "p1a-reader-" + t);
                reader.start(); readers.add(reader);
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            long outCur = 0, errCur = 0;
            // 主线程显式游标增量读取直到进程结束且两路流全部读净（hasMore=false）。
            TreeMap<Long, String> explicitOut = new TreeMap<Long, String>();
            TreeMap<Long, String> explicitErr = new TreeMap<Long, String>();
            while (System.nanoTime() < deadline) {
                JsonObject a = args("session_read"); a.addProperty("runId", runId);
                a.addProperty("stdoutCursor", outCur); a.addProperty("stderrCursor", errCur); a.addProperty("maxBytes", 32768);
                JsonObject r = parse(tool.execute(a));
                String so = r.get("stdout").getAsString(), se = r.get("stderr").getAsString();
                if (so.length() > 0) explicitOut.put(outCur, so);
                if (se.length() > 0) explicitErr.put(errCur, se);
                long nextOut = r.get("nextStdoutCursor").getAsLong(), nextErr = r.get("nextStderrCursor").getAsLong();
                assertTrue(nextOut >= outCur); assertTrue(nextErr >= errCur);
                outCur = nextOut; errCur = nextErr;
                if (r.get("status").getAsString().equals("completed")
                        && !r.get("hasMoreStdout").getAsBoolean() && !r.get("hasMoreStderr").getAsBoolean()) {
                    assertEquals(Integer.valueOf(0), Integer.valueOf(r.get("exitCode").getAsInt()));
                    break;
                }
                if (so.length() == 0 && se.length() == 0) Thread.sleep(15L);
            }
            long readerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((maxOutSeen.get() < 1_200_000L || maxErrSeen.get() < 1_200_000L)
                    && System.nanoTime() < readerDeadline) Thread.sleep(15L);
            stopReaders.set(true);
            assertTrue("concurrent readers must finish within watchdog", done.await(5, TimeUnit.SECONDS));
            assertTrue("reader errors: " + failures, failures.isEmpty());

            StringBuilder explicitSb = new StringBuilder(), explicitErrSb = new StringBuilder();
            for (Map.Entry<Long, String> e : explicitOut.entrySet()) explicitSb.append(e.getValue());
            for (Map.Entry<Long, String> e : explicitErr.entrySet()) explicitErrSb.append(e.getValue());
            String expectedO = expectedOut(1_200_000), expectedE = expectedErr(1_200_000);
            assertEquals(expectedO.length(), explicitSb.length());
            assertEquals(expectedO, explicitSb.toString());
            assertEquals(expectedE, explicitErrSb.toString());

            // 并发无参游标读取覆盖范围必须精确拼接成原字节流（按起始偏移排序且键唯一）
            TreeMap<Long, String> concurrentOut = new TreeMap<Long, String>(), concurrentErr = new TreeMap<Long, String>();
            for (String s : slices) {
                int colon = s.indexOf(':');
                String key = s.substring(0, colon);
                long off = Long.parseLong(key.substring(1));
                if (key.charAt(0) == 'O') {
                    String prev = concurrentOut.put(off, s.substring(colon + 1));
                    assertNull("overlapping concurrent stdout offset " + off, prev);
                } else {
                    String prev = concurrentErr.put(off, s.substring(colon + 1));
                    assertNull("overlapping concurrent stderr offset " + off, prev);
                }
            }
            StringBuilder co = new StringBuilder(), ce = new StringBuilder();
            long expectOff = 0;
            for (Map.Entry<Long, String> e : concurrentOut.entrySet()) {
                assertEquals("contiguous stdout offset", expectOff, e.getKey().longValue());
                co.append(e.getValue());
                expectOff += e.getValue().length();
            }
            assertEquals(expectedO, co.toString());
            expectOff = 0;
            for (Map.Entry<Long, String> e : concurrentErr.entrySet()) {
                assertEquals("contiguous stderr offset", expectOff, e.getKey().longValue());
                ce.append(e.getValue());
                expectOff += e.getValue().length();
            }
            assertEquals(expectedE, ce.toString());

            // 结束后游标不变，再读为空（无重读）
            JsonObject again = args("session_read"); again.addProperty("id", runId);
            again.addProperty("stdoutCursor", outCur); again.addProperty("stderrCursor", errCur);
            JsonObject after = parse(tool.execute(again));
            assertEquals("", after.get("stdout").getAsString());
            assertEquals("", after.get("stderr").getAsString());
            assertEquals(outCur, after.get("stdoutCursor").getAsLong());

            // 旧 output 接口对会话 job 仍兼容
            JsonObject oldOut = args("output"); oldOut.addProperty("id", started.get("jobId").getAsString());
            assertTrue(tool.execute(oldOut).ok);
        } finally { tool.shutdown(); }
    }

    @Test public void boundedRingOverflowReportsDroppedAndOmittedWithoutLosingTail() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("jobs.json"));
        SessionContextConfig cfg = new SessionContextConfig(); cfg.bashSessionBufferMaxBytes = 32_768;
        tool.setSessionContextConfig(cfg);
        try {
            JsonObject start = args("session_start"); start.addProperty("command", command("flood"));
            String jobId = parse(tool.execute(start)).get("jobId").getAsString();
            JsonObject wait = args("session_wait"); wait.addProperty("id", jobId); wait.addProperty("waitMillis", 20_000);
            JsonObject w = parse(tool.execute(wait));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (w.get("alive").getAsBoolean() && System.nanoTime() < deadline) {
                Thread.sleep(50L);
                w = parse(tool.execute(wait));
            }
            assertFalse("flood process must exit under watchdog", w.get("alive").getAsBoolean());
            JsonObject read = args("session_read"); read.addProperty("id", jobId);
            read.addProperty("stdoutCursor", 0L); read.addProperty("stderrCursor", 0L); read.addProperty("maxBytes", 65536);
            JsonObject r = parse(tool.execute(read));
            assertTrue(r.get("stdoutDropped").getAsLong() > 0);
            assertTrue(r.get("stderrDropped").getAsLong() > 0);
            assertTrue(r.get("omitted").getAsLong() > 0);
            assertTrue(r.get("dropped").getAsLong() > 0);
            assertTrue(r.get("truncated").getAsBoolean());
            assertEquals(expectedOut(1_200_000).substring(expectedOut(1_200_000).length() - r.get("stdout").getAsString().length()),
                    r.get("stdout").getAsString());
        } finally { tool.shutdown(); }
    }

    @Test public void oversizedStdinRejectedWholeAndOriginalPipeUnchanged() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("jobs.json"));
        SessionContextConfig cfg = new SessionContextConfig(); cfg.bashSessionStdinMaxBytes = 4096;
        tool.setSessionContextConfig(cfg);
        try {
            JsonObject start = args("session_start"); start.addProperty("runId", "stdin-run"); start.addProperty("command", command("stdinEcho"));
            assertTrue(tool.execute(start).ok);
            // 先等 READY
            String stdoutSoFar = waitForStdout(tool, "stdin-run", 0L, "READY", 8000L);
            long cursor = stdoutCursor(tool, "stdin-run");

            StringBuilder big = new StringBuilder();
            for (int i = 0; i < 20_000; i++) big.append('X');
            big.append("\n");
            JsonObject w = args("write_stdin"); w.addProperty("id", "stdin-run"); w.addProperty("input", big.toString());
            ToolResult rejected = tool.execute(w);
            assertFalse(rejected.ok);
            JsonObject rej = parse(rejected);
            assertEquals("STDIN_TOO_LARGE", rej.get("errorCategory").getAsString());
            assertEquals(0, rej.get("written").getAsInt());

            String goodLine = "after-reject-中文";
            JsonObject okWrite = args("write_stdin"); okWrite.addProperty("id", "stdin-run");
            okWrite.addProperty("input", goodLine + "\n");
            JsonObject wOk = parse(tool.execute(okWrite));
            assertTrue(wOk.toString(), wOk.get("ok").getAsBoolean());
            assertEquals((goodLine + "\n").getBytes(StandardCharsets.UTF_8).length, wOk.get("written").getAsInt());

            String expectedLine = "LINE " + goodLine.getBytes(StandardCharsets.UTF_8).length + " "
                    + sha256Hex(goodLine.getBytes(StandardCharsets.UTF_8));
            String got = waitForStdout(tool, "stdin-run", cursor, expectedLine, 8000L);
            assertTrue("expected exact line digest got: " + got, got.contains(expectedLine + "\n"));
            assertFalse("oversized X bytes must never reach child", got.contains("LINE " + (big.length() - 1)));
        } finally { tool.shutdown(); }
    }

    @Test public void stdinWriteTimeoutAndBrokenPipeAreDistinctAndNeverFakeSuccess() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("jobs.json"));
        SessionContextConfig cfg = new SessionContextConfig(); cfg.bashSessionStdinMaxBytes = 262_144;
        tool.setSessionContextConfig(cfg);
        try {
            JsonObject start = args("session_start"); start.addProperty("runId", "slow-stdin"); start.addProperty("command", command("stdinSlow"));
            assertTrue(tool.execute(start).ok);
            waitForStdout(tool, "slow-stdin", 0L, "SLOW_READY", 8000L);
            StringBuilder payload = new StringBuilder();
            for (int i = 0; i < 200_000; i++) payload.append('z');
            long t0 = System.nanoTime();
            JsonObject w = args("write_stdin"); w.addProperty("id", "slow-stdin"); w.addProperty("input", payload.toString());
            w.addProperty("writeTimeoutMillis", 250L);
            ToolResult wr = tool.execute(w);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertFalse(wr.ok);
            assertTrue("write timeout must return promptly, took " + elapsedMs, elapsedMs < 5000L);
            JsonObject wj = parse(wr);
            assertEquals("WRITE_TIMEOUT", wj.get("category").getAsString());
            assertEquals("WRITE_TIMEOUT", wj.get("errorCategory").getAsString());
            assertEquals(0, wj.get("written").getAsInt());
            assertTrue(wj.get("partialWriteUnknown").getAsBoolean());
            // 写超时后进程仍在跑，后续游标读取仍可用
            JsonObject st = parse(tool.execute(argsWithId("session_status", "slow-stdin")));
            assertEquals("running", st.get("status").getAsString());

            JsonObject stop = args("session_stop"); stop.addProperty("id", "slow-stdin");
            assertTrue(tool.execute(stop).ok);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            JsonObject afterStop;
            do { Thread.sleep(40); afterStop = parse(tool.execute(argsWithId("session_status", "slow-stdin"))); }
            while (afterStop.get("alive").getAsBoolean() && System.nanoTime() < end);
            assertFalse("stopped slow process must exit", afterStop.get("alive").getAsBoolean());

            // broken pipe：进程已退出后再写
            JsonObject fast = args("session_start"); fast.addProperty("runId", "exit-run"); fast.addProperty("command", command("exitNow"));
            assertTrue(tool.execute(fast).ok);
            long fend = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            JsonObject st2;
            do { Thread.sleep(30); st2 = parse(tool.execute(argsWithId("session_status", "exit-run"))); }
            while (st2.get("alive").getAsBoolean() && System.nanoTime() < fend);
            assertFalse(st2.get("alive").getAsBoolean());
            assertEquals(Integer.valueOf(3), Integer.valueOf(st2.get("exitCode").getAsInt()));
            JsonObject bp = args("write_stdin"); bp.addProperty("id", "exit-run"); bp.addProperty("input", "more");
            JsonObject bpj = parse(tool.execute(bp));
            assertFalse(bpj.get("ok").getAsBoolean());
            assertEquals("BROKEN_PIPE", bpj.get("errorCategory").getAsString());
        } finally { tool.shutdown(); }
    }

    @Test public void waitTimeoutVsProcessTimeoutClassificationAndDrainAfterExit() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("jobs.json"));
        try {
            JsonObject start = args("session_start"); start.addProperty("runId", "late-run"); start.addProperty("command", command("lateOutput"));
            assertTrue(tool.execute(start).ok);
            JsonObject read1 = args("session_read"); read1.addProperty("id", "late-run"); read1.addProperty("waitMillis", 5000L);
            JsonObject r1 = parse(tool.execute(read1));
            assertTrue(r1.get("stdout").getAsString().contains("first-chunk"));
            long oc = r1.get("stdoutCursor").getAsLong(), ec = r1.get("stderrCursor").getAsLong();

            JsonObject waitShort = args("session_wait"); waitShort.addProperty("id", "late-run");
            waitShort.addProperty("stdoutCursor", oc); waitShort.addProperty("stderrCursor", ec);
            waitShort.addProperty("waitMillis", 120L);
            JsonObject timed = parse(tool.execute(waitShort));
            assertEquals("WAIT_TIMEOUT", timed.get("category").getAsString());
            assertEquals("running", timed.get("status").getAsString());
            assertTrue(timed.get("waitTimedOut").getAsBoolean());
            assertTrue(timed.get("alive").getAsBoolean());
            assertTrue(timed.get("errorCategory").isJsonNull());

            JsonObject readRest = args("session_read"); readRest.addProperty("id", "late-run");
            readRest.addProperty("stdoutCursor", oc); readRest.addProperty("stderrCursor", ec);
            readRest.addProperty("waitMillis", 8000L);
            JsonObject r2 = parse(tool.execute(readRest));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            StringBuilder allOut = new StringBuilder(r2.get("stdout").getAsString());
            StringBuilder allErr = new StringBuilder(r2.get("stderr").getAsString());
            oc = r2.get("stdoutCursor").getAsLong(); ec = r2.get("stderrCursor").getAsLong();
            while ((allOut.indexOf("second-chunk") < 0 || allErr.indexOf("err-later") < 0 || r2.get("alive").getAsBoolean())
                    && System.nanoTime() < deadline) {
                JsonObject more = args("session_read"); more.addProperty("id", "late-run");
                more.addProperty("stdoutCursor", oc); more.addProperty("stderrCursor", ec); more.addProperty("waitMillis", 500L);
                r2 = parse(tool.execute(more));
                allOut.append(r2.get("stdout").getAsString()); allErr.append(r2.get("stderr").getAsString());
                oc = r2.get("stdoutCursor").getAsLong(); ec = r2.get("stderrCursor").getAsLong();
            }
            assertFalse(r2.get("alive").getAsBoolean());
            assertTrue(allOut.toString(), allOut.toString().contains("second-chunk"));
            assertTrue(allErr.toString(), allErr.toString().contains("err-later"));

            // 进程超时分类
            JsonObject pstart = args("session_start"); pstart.addProperty("runId", "timeout-run");
            pstart.addProperty("command", command("processTimeout")); pstart.addProperty("processTimeoutMillis", 400L);
            assertTrue(tool.execute(pstart).ok);
            long pdead = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            JsonObject pst = parse(tool.execute(argsWithId("session_status", "timeout-run")));
            while (pst.get("alive").getAsBoolean() && System.nanoTime() < pdead) {
                Thread.sleep(50L); pst = parse(tool.execute(argsWithId("session_status", "timeout-run")));
            }
            assertFalse(pst.get("alive").getAsBoolean());
            assertTrue(pst.get("processTimedOut").getAsBoolean());
            assertEquals("killed", pst.get("status").getAsString());
            assertEquals("PROCESS_TIMEOUT", pst.get("category").getAsString());
            assertEquals("PROCESS_TIMEOUT", pst.get("errorCategory").getAsString());
            assertNotEquals(Status.COMPLETED, tool.runtimeJobs().get(pst.get("jobId").getAsString()).status);
            JsonObject drain = args("session_read"); drain.addProperty("id", "timeout-run");
            drain.addProperty("stdoutCursor", 0L); drain.addProperty("stderrCursor", 0L);
            JsonObject drained = parse(tool.execute(drain));
            assertTrue(drained.get("stdout").getAsString().contains("before-timeout"));
        } finally { tool.shutdown(); }
    }

    @Test public void restartOrphanHandleIsUnknownAndNeverTrustedOrWritable() throws Exception {
        Path root = temp.newFolder().toPath();
        Path ledger = root.resolve("runtime-jobs.json");
        ProcessTool first = new ProcessTool(new Workspace(root.toString()), ledger);
        first.bindTask("task-orphan", 1);
        first.setSessionScope("sess-restart");
        JsonObject start = args("session_start"); start.addProperty("runId", "orphan-run"); start.addProperty("command", command("processTimeout"));
        start.addProperty("processTimeoutMillis", 0L);
        assertTrue(toolOk(first, start));
        first.shutdown(); // 模拟宿主退出：关闭账本文件锁并清理其句柄进程

        // 再直接写入一条账本 RUNNING 但随注册表关闭而中断的记录，模拟崩溃时未来得及结算的任务
        Path ledger2 = root.resolve("crash-jobs.json");
        try (RuntimeJobRegistry raw = new RuntimeJobRegistry(ledger2)) {
            RuntimeJobRegistry.Handle h = raw.register("t-crash", 1, 1, "process", "runId=crash-run\n模拟崩溃未结算", root.resolve("crash.log").toString(), false);
            raw.publish(h, Status.RUNNING, "local-pid:999999", root.resolve("crash.log").toString(), null, "running before crash");
        }

        ProcessTool second = new ProcessTool(new Workspace(root.toString()), ledger);
        try {
            JsonObject stArgs = args("session_status"); stArgs.addProperty("id", "orphan-run");
            JsonObject sj = parse(second.execute(stArgs));
            assertFalse(sj.get("ok").getAsBoolean());
            assertEquals("unknown", sj.get("status").getAsString());
            assertEquals("orphan", sj.get("lifecycle").getAsString());
            assertEquals("ORPHAN_HANDLE", sj.get("errorCategory").getAsString());
            assertFalse(sj.get("alive").getAsBoolean());

            JsonObject rArgs = args("session_read"); rArgs.addProperty("id", "orphan-run");
            assertFalse(parse(second.execute(rArgs)).get("ok").getAsBoolean());
            JsonObject wArgs = args("write_stdin"); wArgs.addProperty("id", "orphan-run"); wArgs.addProperty("input", "x");
            assertFalse(parse(second.execute(wArgs)).get("ok").getAsBoolean());
            assertTrue(second.runtimeJobs().list().get(0).status != Status.RUNNING);
        } finally { second.shutdown(); }

        // 崩溃时未结算的 RUNNING 记录由新 RuntimeJobRegistry 打开时自动标为 UNKNOWN + recovered + fenced
        ProcessTool third = new ProcessTool(new Workspace(root.toString()), ledger2);
        try {
            boolean sawRecoveredUnknown = false;
            for (RuntimeJobRegistry.JobRecord r : third.runtimeJobs().list()) {
                if (r.status == Status.UNKNOWN && r.recovered && r.fenced) sawRecoveredUnknown = true;
                assertNotEquals(Status.COMPLETED, r.status);
            }
            assertTrue(sawRecoveredUnknown);
        } finally { third.shutdown(); }
    }

    private static boolean toolOk(ProcessTool t, JsonObject a) throws Exception {
        ToolResult r = t.execute(a); assertTrue(r.output, r.ok); return true;
    }

    private static JsonObject argsWithId(String action, String id) { JsonObject o = args(action); o.addProperty("id", id); return o; }

    private static long stdoutCursor(ProcessTool tool, String id) throws Exception {
        JsonObject st = parse(tool.execute(argsWithId("session_status", id)));
        return st.get("stdoutCursor").getAsLong();
    }

    private static String waitForStdout(ProcessTool tool, String id, long startCursor, String needle, long timeoutMs) throws Exception {
        StringBuilder sb = new StringBuilder();
        long cur = startCursor;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            JsonObject r = args("session_read"); r.addProperty("id", id); r.addProperty("stdoutCursor", cur); r.addProperty("waitMillis", 200L);
            JsonObject j = parse(tool.execute(r));
            sb.append(j.get("stdout").getAsString());
            cur = j.get("stdoutCursor").getAsLong();
            if (sb.indexOf(needle) >= 0) return sb.toString();
        }
        fail("timed out waiting for stdout needle " + needle + " got=" + sb);
        return null;
    }

    private static void updateMax(java.util.concurrent.atomic.AtomicLong ref, long value) {
        long cur;
        do { cur = ref.get(); if (value <= cur) return; } while (!ref.compareAndSet(cur, value));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }
}
