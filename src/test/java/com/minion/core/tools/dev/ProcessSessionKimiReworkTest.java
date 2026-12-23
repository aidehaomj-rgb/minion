package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.RuntimeJobRegistry;
import com.minion.core.agent.RuntimeJobRegistry.Status;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** ProcessTool/ProcessSessionManager Kimi 返工独立测试：池拒绝复位、在途 0 写、runId token、会话可发现/只读/显式分流、P3-2。 */
public class ProcessSessionKimiReworkTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static JsonObject args(String action) { JsonObject o = new JsonObject(); o.addProperty("action", action); return o; }
    private static JsonObject parse(ToolResult r) { return JsonParser.parseString(r.output).getAsJsonObject(); }

    private static String workerCommand(String mode) throws Exception {
        boolean win = System.getProperty("os.name", "").startsWith("Windows");
        String javaExe = new File(System.getProperty("java.home"), "bin/" + (win ? "java.exe" : "java")).getAbsolutePath();
        String cp = new File(SessionProcessWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getAbsolutePath();
        List<String> parts = new ArrayList<String>();
        parts.add("\"" + javaExe + "\""); parts.add("-cp"); parts.add("\"" + cp + "\"");
        parts.add("\"" + SessionProcessWorker.class.getName() + "\""); parts.add("\"" + mode + "\"");
        return String.join(" ", parts);
    }

    private static void awaitStdoutContains(ProcessTool tool, String runId, String marker) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        long cur = 0L;
        StringBuilder all = new StringBuilder();
        String lastJson = "";
        while (System.nanoTime() < end) {
            JsonObject r = args("session_read"); r.addProperty("runId", runId);
            r.addProperty("stdoutCursor", cur); r.addProperty("maxBytes", 4096); r.addProperty("waitMillis", 200L);
            JsonObject out = parse(tool.execute(r));
            lastJson = out.toString();
            all.append(out.get("stdout").getAsString());
            if (out.has("stdoutCursor")) cur = out.get("stdoutCursor").getAsLong();
            if (all.toString().contains(marker)) return;
        }
        fail("等待输出标记超时: " + marker + "，已读=" + all + "，最后回执=" + lastJson);
    }

    @Test public void poolRejectionResetsInFlightAndNextWriteSucceeds() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("jobs.json"));
        ExecutorService original = ProcessSessionManager.WRITE_POOL;
        try {
            JsonObject st = args("session_start"); st.addProperty("runId", "rej-run"); st.addProperty("command", workerCommand("stdinEcho"));
            assertTrue(parse(tool.execute(st)).get("ok").getAsBoolean());
            awaitStdoutContains(tool, "rej-run", "READY");

            ProcessSessionManager.WRITE_POOL = new ThreadPoolExecutor(0, 1, 0L, TimeUnit.MILLISECONDS,
                    new SynchronousQueue<Runnable>()) {
                @Override public void execute(Runnable command) { throw new RejectedExecutionException("injected pool full"); }
            };
            JsonObject w = args("write_stdin"); w.addProperty("runId", "rej-run"); w.addProperty("input", "abc\n");
            ToolResult rejected = tool.execute(w);
            JsonObject rj = parse(rejected);
            assertFalse(rj.get("ok").getAsBoolean());
            assertEquals(0, rj.get("written").getAsInt());
            assertFalse(rj.get("partialWriteUnknown").getAsBoolean());
            assertEquals("WRITE_POOL_REJECTED", rj.get("category").getAsString());
            assertTrue("0 字节拒写应标无副作用", rejected.noSideEffect);

            ProcessSessionManager.WRITE_POOL = original;
            ToolResult second = tool.execute(w);
            JsonObject sj = parse(second);
            assertTrue("池恢复后同一会话可继续写，不被卡死: " + second.output, sj.get("ok").getAsBoolean());
            assertEquals(4, sj.get("written").getAsInt());
        } finally {
            ProcessSessionManager.WRITE_POOL = original;
            tool.shutdown();
        }
    }

    @Test public void previousInFlightReturnsZeroWrittenAndPartialFalse() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("jobs-slow.json"));
        SessionContextConfigHolder.enableBigStdin(tool);
        try {
            JsonObject st = args("session_start"); st.addProperty("runId", "busy-run"); st.addProperty("command", workerCommand("stdinSlow"));
            assertTrue(parse(tool.execute(st)).get("ok").getAsBoolean());
            awaitStdoutContains(tool, "busy-run", "SLOW_READY");

            StringBuilder big = new StringBuilder(); for (int i = 0; i < 200_000; i++) big.append('z');
            JsonObject w1 = args("write_stdin"); w1.addProperty("runId", "busy-run"); w1.addProperty("input", big.toString());
            w1.addProperty("writeTimeoutMillis", 200L);
            JsonObject first = parse(tool.execute(w1));
            assertEquals("WRITE_TIMEOUT", first.get("category").getAsString());
            assertTrue(first.get("partialWriteUnknown").getAsBoolean());

            JsonObject w2 = args("write_stdin"); w2.addProperty("runId", "busy-run"); w2.addProperty("input", "x");
            ToolResult second = tool.execute(w2);
            JsonObject s2 = parse(second);
            assertFalse(s2.get("ok").getAsBoolean());
            assertEquals("WRITE_BUSY", s2.get("category").getAsString());
            assertEquals(0, s2.get("written").getAsInt());
            assertFalse(s2.get("partialWriteUnknown").getAsBoolean());
            assertTrue(second.noSideEffect);

            JsonObject stop = args("session_stop"); stop.addProperty("runId", "busy-run"); tool.execute(stop);
        } finally { tool.shutdown(); }
    }

    private static final class SessionContextConfigHolder {
        static void enableBigStdin(ProcessTool tool) {
            com.minion.core.config.SessionContextConfig cfg = new com.minion.core.config.SessionContextConfig();
            cfg.bashSessionStdinMaxBytes = 262_144;
            tool.setSessionContextConfig(cfg);
        }
    }

    @Test public void orphanLookupMatchesWholeRunIdTokenNotPrefix() throws Exception {
        Path root = temp.newFolder().toPath();
        RuntimeJobRegistry jobs = new RuntimeJobRegistry(root.resolve("orphan.json"));
        ProcessSessionManager mgr = new ProcessSessionManager(new Workspace(root.toString()));
        try {
            RuntimeJobRegistry.Handle h12 = jobs.register("t", 1, 1, "process", "cmd\nrunId=12 actionId=a", root.resolve("12.log").toString(), false);
            RuntimeJobRegistry.Handle hLong = jobs.register("t", 1, 1, "process", "cmd\nrunId=abc-def actionId=b", root.resolve("abc.log").toString(), false);

            JsonObject r1 = mgr.status("1", jobs);
            assertFalse(r1.get("ok").getAsBoolean());
            assertEquals("NOT_FOUND", r1.get("errorCategory").getAsString());

            JsonObject r12 = mgr.status("12", jobs);
            assertEquals("ORPHAN_HANDLE", r12.get("errorCategory").getAsString());
            assertEquals(h12.jobId, r12.get("jobId").getAsString());

            JsonObject rAbc = mgr.status("abc", jobs);
            assertEquals("NOT_FOUND", rAbc.get("errorCategory").getAsString());
            JsonObject rAbcDef = mgr.status("abc-def", jobs);
            assertEquals(hLong.jobId, rAbcDef.get("jobId").getAsString());

            // 换行分隔 runId 也能整 token 匹配
            jobs.register("t2", 1, 1, "process", "runId=nl-only\n描述", root.resolve("nl.log").toString(), false);
            assertEquals("ORPHAN_HANDLE", mgr.status("nl-only", jobs).get("errorCategory").getAsString());
        } finally { jobs.close(); }
    }

    @Test public void taskFencedAbortWritesCancelTerminalToLedger() throws Exception {
        Path root = temp.newFolder().toPath();
        RuntimeJobRegistry jobs = new RuntimeJobRegistry(root.resolve("fenced2.json"));
        try {
            RuntimeJobRegistry.Handle h = jobs.register("t-fence", 1, 1, "process", "cmd\nrunId=fence2", root.resolve("f2.log").toString(), false);
            ProcessSessionManager mgr = new ProcessSessionManager(new Workspace(root.toString()));
            ToolResult r = mgr.taskFencedAbort(jobs, h);
            JsonObject o = parse(r);
            assertFalse(o.get("ok").getAsBoolean());
            assertEquals("TASK_FENCED", o.get("category").getAsString());
            RuntimeJobRegistry.JobRecord rec = jobs.get(h.jobId);
            assertTrue(rec.cancelRequested);
            assertTrue(rec.fenced);
            assertEquals(Status.CANCELLED, rec.status);
        } finally { jobs.close(); }
    }

    @Test public void ringOverwriteDeltaDistinguishedFromCumulativeDropped() {
        ProcessSessionManager.StreamBuffer buf = new ProcessSessionManager.StreamBuffer(64);
        byte[] first = new byte[100];
        for (int i = 0; i < 100; i++) first[i] = (byte) 'a';
        buf.append(first, 0, first.length);
        ProcessSessionManager.StreamBuffer.Slice s1 = buf.read(0L, false, 16, true);
        assertEquals(36L, s1.skippedDueToRingOverwrite);
        assertEquals(36L, s1.evictedTotal);

        byte[] more = new byte[10];
        buf.append(more, 0, more.length);
        ProcessSessionManager.StreamBuffer.Slice s2 = buf.read(0L, false, 16, true);
        assertEquals("本次游标已越过环起点，无新增覆盖跳过", 0L, s2.skippedDueToRingOverwrite);
        assertEquals("累计驱逐仍增长", 46L, s2.evictedTotal);

        ProcessSessionManager.StreamBuffer.Slice explicit = buf.read(0L, true, 16, true);
        assertEquals(46L, explicit.omitted);
        assertEquals(46L, explicit.skippedDueToRingOverwrite);
    }

    @Test public void descriptionSchemaReadOnlyGuardAndExplicitRouting() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("legacy.json"));
        try {
            String d = tool.description();
            for (String s : new String[]{"session_start", "session_read", "write_stdin", "runId", "stdoutCursor", "session:true"}) assertTrue(s, d.contains(s));
            assertEquals(8, tool.schema().getAsJsonObject("properties").entrySet().size());

            for (String ro : new String[]{"list", "status", "output", "wait", "session_read", "session_output", "session_wait", "session_status"}) {
                assertTrue(ro, tool.isReadOnly(args(ro)));
            }
            for (String rw : new String[]{"start", "session_start", "write_stdin", "session_write", "session_stop", "stop", "clean"}) {
                assertFalse(rw, tool.isReadOnly(args(rw)));
            }

            Method guardReadOnly = Class.forName("com.minion.core.agent.ToolExecutionGuard")
                    .getDeclaredMethod("readOnly", Tool.class, JsonObject.class);
            guardReadOnly.setAccessible(true);
            assertTrue((Boolean) guardReadOnly.invoke(null, tool, args("session_read")));
            assertTrue((Boolean) guardReadOnly.invoke(null, tool, args("session_wait")));
            assertFalse((Boolean) guardReadOnly.invoke(null, tool, args("session_start")));
            assertFalse((Boolean) guardReadOnly.invoke(null, tool, args("write_stdin")));

            ToolResult help = tool.execute(args("help"));
            assertTrue(help.ok);
            assertTrue(help.output.contains("session_start") && help.output.contains("stdoutCursor"));

            // 普通 start 多带 tty=false 或 runId 键不再静默切到会话路径
            JsonObject legacy = args("start");
            legacy.addProperty("command", workerCommand("exitNow"));
            legacy.addProperty("runId", "legacy-extra-runid");
            legacy.addProperty("tty", false);
            ToolResult lr = tool.execute(legacy);
            assertTrue(lr.output, lr.ok);
            assertTrue(lr.output.startsWith("已启动后台进程"));
            assertTrue(tool.runningSessionHandles().isEmpty());

            // 显式 session=true 才进会话路径，tty=true 明确返回 UNSUPPORTED_TTY
            JsonObject explicitTty = args("start");
            explicitTty.addProperty("command", "echo nope");
            explicitTty.addProperty("tty", true);
            explicitTty.addProperty("session", true);
            JsonObject et = parse(tool.execute(explicitTty));
            assertEquals("UNSUPPORTED_TTY", et.get("errorCategory").getAsString());
        } finally { tool.shutdown(); }
    }

    @Test public void readReceiptExposesSkippedOverwriteField() throws Exception {
        Path root = temp.newFolder().toPath();
        ProcessTool tool = new ProcessTool(new Workspace(root.toString()), root.resolve("read.json"));
        try {
            JsonObject st = args("session_start"); st.addProperty("runId", "read-run"); st.addProperty("command", workerCommand("exitNow"));
            assertTrue(parse(tool.execute(st)).get("ok").getAsBoolean());
            JsonObject rd = args("session_read"); rd.addProperty("runId", "read-run");
            JsonObject out = parse(tool.execute(rd));
            assertTrue(out.has("skippedDueToRingOverwrite"));
            assertTrue(out.has("dropped"));
        } finally { tool.shutdown(); }
    }

}
