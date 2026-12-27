package com.minion.core.tools.dev;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.RuntimeJobRegistry;
import com.minion.core.agent.RuntimeJobRegistry.Handle;
import com.minion.core.agent.RuntimeJobRegistry.JobRecord;
import com.minion.core.agent.RuntimeJobRegistry.Status;
import com.minion.core.config.SessionContextConfig;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.WindowsShell;
import com.minion.core.tools.PathsGuard;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * P1-A 后台持久会话运行时：runId/jobId 单调字节游标、stdout/stderr 独立有界环形排水、
 * 有界 write_stdin（超限整块拒写 + 写入超时 + broken pipe 分类）、三类超时区分与无 TTY 管道模式。
 * 所有运行同时登记在 RuntimeJobRegistry（复用 P0 账本，不改其内部键逻辑），进程重启后旧句柄只报 orphan/unknown。
 */
final class ProcessSessionManager {
    static final String CATEGORY_OK = "OK";
    static final String CATEGORY_WAIT_TIMEOUT = "WAIT_TIMEOUT";
    static final String CATEGORY_WRITE_TIMEOUT = "WRITE_TIMEOUT";
    static final String CATEGORY_PROCESS_TIMEOUT = "PROCESS_TIMEOUT";
    static final String CATEGORY_BROKEN_PIPE = "BROKEN_PIPE";
    static final String CATEGORY_STDIN_TOO_LARGE = "STDIN_TOO_LARGE";
    static final String CATEGORY_UNSUPPORTED_TTY = "UNSUPPORTED_TTY";
    static final String CATEGORY_ORPHAN = "ORPHAN_HANDLE";
    static final String CATEGORY_NOT_FOUND = "NOT_FOUND";
    static final String CATEGORY_INVALID = "INVALID_PARAM";
    static final String CATEGORY_DISABLED = "SESSION_CURSOR_DISABLED";
    static final String CATEGORY_WRITE_BUSY = "WRITE_BUSY";
    static final String CATEGORY_POOL_REJECTED = "WRITE_POOL_REJECTED";

    private static final int MAX_META_SCAN = 512;
    /** 包可见 volatile 以便同包测试注入池满拒绝场景；生产恒为下方默认有界线程池。 */
    static volatile ExecutorService WRITE_POOL = new ThreadPoolExecutor(0, 32, 60L, TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<Runnable>(), r -> {
                Thread t = new Thread(r, "minion-session-stdin-write");
                t.setDaemon(true);
                return t;
            });

    private final Workspace workspace;
    private final Object lock = new Object();
    private final Map<String, SessionRun> byRunId = new ConcurrentHashMap<String, SessionRun>();
    private final Map<String, SessionRun> byJobId = new ConcurrentHashMap<String, SessionRun>();
    private volatile SessionContextConfig config = new SessionContextConfig();
    private volatile String sessionScope;
    private volatile boolean closed;

    ProcessSessionManager(Workspace workspace) {
        this.workspace = workspace;
    }

    void setConfig(SessionContextConfig cfg) {
        if (cfg != null) this.config = cfg.copy();
    }

    SessionContextConfig config() { return config; }

    void setSessionScope(String sessionId) { this.sessionScope = sessionId; }

    boolean cursorEnabled() { return config.bashSessionCursorEnabled; }

    private Path outputDir(RuntimeJobRegistry jobs) throws IOException {
        Path dir = jobs.ledgerPath().getParent().resolve("process-output");
        if (!PathsGuard.inside(workspace.workDir(), dir)) throw new IOException("session output dir outside workspace");
        Files.createDirectories(dir);
        return dir;
    }

    private Path metaDir(RuntimeJobRegistry jobs) throws IOException {
        Path dir = outputDir(jobs).resolve("session-meta");
        Files.createDirectories(dir);
        return dir;
    }

    ToolResult start(JsonObject args, RuntimeJobRegistry jobs, Supplier<String> taskSupplier,
                     LongSupplier revisionSupplier, int attempt, int liveLegacyCount, int maxLiveProcesses) throws Exception {
        SessionContextConfig cfg = config;
        if (!cfg.bashSessionCursorEnabled)
            return errorJson(category(CATEGORY_DISABLED, "bash.session.cursor.enabled=false，持久会话游标已关闭；旧 start 路径不受影响"), false);

        if (args.has("tty") && !args.get("tty").isJsonNull()) {
            JsonElement el = args.get("tty");
            if (!el.isJsonPrimitive()) return errorJson(invalid("tty 必须是布尔标量"), true);
            boolean ttyReq = "true".equalsIgnoreCase(el.getAsString()) || "1".equals(el.getAsString());
            if (ttyReq) return errorJson(unsupportedTty("显式 tty=true：当前运行时为 Java ProcessBuilder 管道（无 ConPTY），不支持 TTY 交互终端"), true);
        }
        String command = text(args, "command");
        JsonArray argv = args.has("argv") && args.get("argv").isJsonArray() ? args.getAsJsonArray("argv") : null;
        if (command.trim().isEmpty() && argv == null) return errorJson(invalid("session_start 缺少 command 或 argv"), true);
        if (argv != null) {
            if (argv.size() == 0 || argv.size() > 128) return errorJson(invalid("argv 长度须为 1..128"), true);
            for (JsonElement e : argv) if (!e.isJsonPrimitive()) return errorJson(invalid("argv 元素必须为字符串标量"), true);
        } else if (looksTtyExclusive(command)) {
            return errorJson(unsupportedTty("检测到需要交互 TTY/控制台独占的程序，管道模式拒绝静默挂起: " + abbrev(command, 120)), true);
        }

        synchronized (lock) {
            if (closed) return errorJson(category("CLOSED", "ProcessTool 已关闭，不再启动会话进程"), false);
            int live = liveLegacyCount;
            for (SessionRun r : byRunId.values()) if (r.process.isAlive()) live++;
            if (live >= maxLiveProcesses) return errorJson(invalid("运行中进程已达上限 " + maxLiveProcesses), true);

            String runId = text(args, "runId").trim();
            if (runId.isEmpty()) runId = text(args, "id").trim();
            if (runId.isEmpty()) runId = UUID.randomUUID().toString();
            if (runId.length() > 200) return errorJson(invalid("runId 过长"), true);
            if (byRunId.containsKey(runId)) {
                SessionRun old = byRunId.get(runId);
                if (old.process.isAlive())
                    return errorJson(category("DUPLICATE_RUN_ID", "runId 已对应存活进程: " + runId), true);
            }

            Path cwd = cwdOf(text(args, "cwd"));
            if (cwd == null) return errorJson(invalid("工作目录越界或不存在"), true);
            long bufferCap = Math.max(1024L, cfg.bashSessionBufferMaxBytes);
            long processTimeout = longArg(args, "processTimeoutMillis", cfg.bashSessionProcessTimeoutMillis, 0L, 86400000L);
            String task = taskSupplier.get();
            if (task == null || task.trim().isEmpty()) task = "session-task-" + cfg.bashSessionBufferMaxBytes;
            long revision = revisionSupplier.getAsLong();
            if (revision < 1) revision = 1;
            String actionId = text(args, "actionId").trim();
            if (actionId.isEmpty()) actionId = com.minion.core.agent.ActionLedger.actionIdFor(
                    sessionScope == null ? workspace.workDir() : sessionScope, task, runId);
            boolean foreground = boolArg(args, "waitForCompletion", false);
            boolean mergedLog = true;

            Path result = outputDir(jobs).resolve(UUID.randomUUID().toString() + ".log");
            Files.write(result, new byte[0], StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            String desc = (argv != null ? joinArgv(argv) : command) + "\n目录: " + cwd + "\nrunId=" + runId + " actionId=" + actionId;
            Handle handle = jobs.register(task, revision, attempt, "process", desc, result.toString(), foreground);

            List<String> invocation = new ArrayList<String>();
            if (argv != null) {
                for (JsonElement e : argv) invocation.add(e.getAsString());
            } else if (isWindows()) {
                invocation.add("cmd.exe"); invocation.add("/d"); invocation.add("/s"); invocation.add("/c");
                invocation.add(WindowsShell.frame(command));
            } else {
                invocation.add("sh"); invocation.add("-lc"); invocation.add(command);
            }

            Process process = null;
            try {
                ProcessBuilder pb = new ProcessBuilder(invocation).directory(cwd.toFile()).redirectErrorStream(false);
                pb.environment().put("PYTHONIOENCODING", "utf-8");
                pb.environment().put(com.minion.core.tools.python.PythonRuntime.NO_BYTECODE_ENV, "1");
                com.minion.core.config.ConfigOverrides.hideFromChildren(pb);
                if (Thread.currentThread().isInterrupted()) {
                    jobs.cancel(handle.jobId, "interrupted before session process launch");
                    throw new InterruptedException("session process start cancelled");
                }
                if (!jobs.isCurrent(jobs.get(handle.jobId))) {
                    return taskFencedAbort(jobs, handle);
                }
                process = pb.start();
                ProcessCleanup.track(process);
                SessionRun run = new SessionRun(runId, actionId, task, revision, handle, process, result, jobs,
                        (int) Math.min(Integer.MAX_VALUE, bufferCap), processTimeout, sessionScope);
                byRunId.put(runId, run);
                byJobId.put(handle.jobId, run);
                run.stdoutThread.start();
                run.stderrThread.start();
                run.watcherThread.start();
                writeMeta(run);
                long pid = ProcessCleanup.pidOf(process);
                jobs.publish(handle, Status.RUNNING, pid > 0 ? "local-pid:" + pid : "local-handle:" + handle.jobId,
                        result.toString(), null, "persistent session pipe started; runId=" + runId + "; PID is not reconnect authority");

                JsonObject ok = base(run);
                ok.addProperty("ok", true);
                ok.addProperty("started", true);
                ok.addProperty("spawned", true);
                ok.addProperty("status", "running");
                ok.addProperty("lifecycle", "live");
                ok.addProperty("category", CATEGORY_OK);
                ok.add("errorCategory", null);
                ok.addProperty("mode", "pipe");
                ok.addProperty("tty", false);
                ok.addProperty("stdinMaxBytes", cfg.bashSessionStdinMaxBytes);
                ok.addProperty("bufferMaxBytes", (long) run.stdout.capacity);
                ok.addProperty("processTimeoutMillis", run.processTimeoutMillis);
                ok.addProperty("stdoutCursor", 0L);
                ok.addProperty("stderrCursor", 0L);
                ok.addProperty("nextStdoutCursor", 0L);
                ok.addProperty("nextStderrCursor", 0L);
                ok.addProperty("pid", pid);
                return ToolResult.success(ok.toString());
            } catch (Exception | LinkageError e) {
                if (process != null) ProcessCleanup.terminate(process);
                try {
                    jobs.publish(handle, process == null ? Status.FAILED : Status.UNKNOWN, null,
                            result.toString(), null, "session launch failure: " + e);
                } catch (IOException failure) { /* ledger already best-effort */ }
                return errorJson(category("LAUNCH_FAILED", "会话进程启动失败: " + e.getMessage()), false);
            }
        }
    }

    List<String> liveRunIds(boolean onlyAlive) {
        List<String> out = new ArrayList<String>();
        for (SessionRun r : byRunId.values()) if (!onlyAlive || r.process.isAlive()) out.add(r.runId);
        return out;
    }

    JsonObject read(String idOrRunId, Long stdoutCursor, Long stderrCursor,
                    int maxBytes, long waitMillis, RuntimeJobRegistry jobs) throws InterruptedException, IOException {
        SessionRun run = find(idOrRunId, jobs);
        if (run == null) return orphanOrMissing(idOrRunId, jobs);
        boolean explicitOut = stdoutCursor != null;
        boolean explicitErr = stderrCursor != null;
        long reqOut = stdoutCursor != null ? stdoutCursor : 0L;
        long reqErr = stderrCursor != null ? stderrCursor : 0L;
        int cap = Math.max(256, Math.min(maxBytes > 0 ? maxBytes : 65536, run.stdout.capacity));
        boolean exited;
        if (waitMillis > 0L) exited = waitForOutputOrExit(run, reqOut, reqErr, explicitOut, explicitErr, waitMillis);
        else exited = !run.process.isAlive();
        return readSnapshot(run, reqOut, reqErr, explicitOut, explicitErr, cap, waitMillis, jobs);
    }

    private boolean waitForOutputOrExit(SessionRun run, long reqOut, long reqErr, boolean explicitOut, boolean explicitErr,
                                        long waitMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        synchronized (run.waitMonitor) {
            while (true) {
                if (!run.process.isAlive()) return true;
                long availOut = run.stdout.produced() - (explicitOut ? reqOut : Math.max(run.stdout.delivered(), run.stdout.startOffset()));
                long availErr = run.stderr.produced() - (explicitErr ? reqErr : Math.max(run.stderr.delivered(), run.stderr.startOffset()));
                if (availOut > 0 || availErr > 0) return false;
                long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (leftMs <= 0L) return false;
                run.waitMonitor.wait(Math.min(leftMs, 100L));
            }
        }
    }

    private JsonObject readSnapshot(SessionRun run, long reqOut, long reqErr, boolean explicitOut, boolean explicitErr,
                                    int cap, long waitMillis, RuntimeJobRegistry jobs) {
        synchronized (run.waitMonitor) {
            StreamBuffer.Slice sOut = run.stdout.read(reqOut, explicitOut, cap, !run.process.isAlive());
            StreamBuffer.Slice sErr = run.stderr.read(reqErr, explicitErr, cap, !run.process.isAlive());
            boolean alive = run.process.isAlive();
            Integer exitCode = exitCodeOf(run.process);
            boolean waitTimeout = !alive ? false : (waitMillis > 0L && sOut.bytes.length == 0 && sErr.bytes.length == 0);

            JsonObject o = base(run);
            o.addProperty("ok", true);
            o.addProperty("started", true);
            o.addProperty("spawned", true);
            o.addProperty("status", statusOf(run, alive, exitCode));
            o.addProperty("lifecycle", alive ? "live" : "exited");
            o.addProperty("category", run.processTimedOut ? CATEGORY_PROCESS_TIMEOUT
                    : waitTimeout ? CATEGORY_WAIT_TIMEOUT : CATEGORY_OK);
            if (run.processTimedOut) o.addProperty("errorCategory", CATEGORY_PROCESS_TIMEOUT);
            else o.add("errorCategory", null);
            o.addProperty("waitTimedOut", waitTimeout);
            o.addProperty("waitMillis", waitMillis);
            o.addProperty("alive", alive);
            addNullableInt(o, "exitCode", exitCode);
            o.addProperty("processTimedOut", run.processTimedOut);
            o.addProperty("processTimeoutMillis", run.processTimeoutMillis);
            o.addProperty("mode", "pipe");
            o.addProperty("tty", false);

            String outText = new String(sOut.bytes, StandardCharsets.UTF_8);
            String errText = new String(sErr.bytes, StandardCharsets.UTF_8);
            o.addProperty("stdout", outText);
            o.addProperty("stderr", errText);
            o.addProperty("stdoutCursor", sOut.nextOffset);
            o.addProperty("stderrCursor", sErr.nextOffset);
            o.addProperty("nextStdoutCursor", sOut.nextOffset);
            o.addProperty("nextStderrCursor", sErr.nextOffset);
            o.addProperty("nextCursor", sOut.nextOffset + ":" + sErr.nextOffset);
            o.addProperty("stdoutTotalBytes", sOut.totalProduced);
            o.addProperty("stderrTotalBytes", sErr.totalProduced);
            o.addProperty("stdoutDropped", sOut.evictedTotal);
            o.addProperty("stderrDropped", sErr.evictedTotal);
            long omitted = sOut.omitted + sErr.omitted;
            o.addProperty("omitted", omitted);
            o.addProperty("dropped", sOut.evictedTotal + sErr.evictedTotal);
            o.addProperty("skippedDueToRingOverwrite", sOut.skippedDueToRingOverwrite + sErr.skippedDueToRingOverwrite);
            o.addProperty("stdoutSkippedDueToRingOverwrite", sOut.skippedDueToRingOverwrite);
            o.addProperty("stderrSkippedDueToRingOverwrite", sErr.skippedDueToRingOverwrite);
            boolean hasMoreOut = sOut.nextOffset < sOut.totalProduced;
            boolean hasMoreErr = sErr.nextOffset < sErr.totalProduced;
            o.addProperty("hasMoreStdout", hasMoreOut);
            o.addProperty("hasMoreStderr", hasMoreErr);
            o.addProperty("truncated", omitted > 0 || hasMoreOut || hasMoreErr);
            JobRecord rec = run.jobs.get(run.handle.jobId);
            o.addProperty("ledgerStatus", rec.status.name());
            o.addProperty("fenced", rec.fenced || rec.cancelRequested);
            return o;
        }
    }

    JsonObject writeStdin(String idOrRunId, String input, long timeoutMillis, boolean closeAfter,
                          RuntimeJobRegistry jobs) throws Exception {
        if (input == null) return invalid("write_stdin 缺少 input 参数");
        int maxBytes = Math.max(64, config.bashSessionStdinMaxBytes);
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            JsonObject o = category(CATEGORY_STDIN_TOO_LARGE,
                    "stdin 输入 " + bytes.length + " 字节超过单次上限 " + maxBytes + "，已整块拒写（0 字节写出）");
            o.addProperty("written", 0);
            o.addProperty("omitted", bytes.length);
            o.addProperty("partialWriteUnknown", false);
            return o;
        }
        SessionRun run = find(idOrRunId, jobs);
        if (run == null) {
            JsonObject o = orphanOrMissing(idOrRunId, jobs);
            o.addProperty("written", 0);
            return o;
        }
        long timeout = timeoutMillis > 0 ? Math.min(timeoutMillis, 600000L) : config.bashSessionStdinTimeoutMillis;
        if (timeout <= 0) timeout = 10000L;
        FutureTask<Void> task = new FutureTask<Void>(() -> {
            try {
                OutputStream out = run.process.getOutputStream();
                if (bytes.length > 0) out.write(bytes);
                out.flush();
                if (closeAfter) {
                    synchronized (run.writeLock) {
                        out.close();
                        run.stdinClosed = true;
                    }
                }
                return null;
            } finally {
                run.stdinInFlight.set(false);
            }
        });
        synchronized (run.writeLock) {
            if (!run.process.isAlive() || run.stdinClosed) {
                JsonObject o = category(CATEGORY_BROKEN_PIPE, "目标进程已退出或 stdin 已关闭，拒绝写入");
                o.addProperty("status", statusOf(run, run.process.isAlive(), exitCodeOf(run.process)));
                o.addProperty("exitCode", run.process.isAlive() ? -1 : exitCodeOf(run.process));
                o.addProperty("written", 0);
                o.addProperty("partialWriteUnknown", false);
                return o;
            }
            if (!run.stdinInFlight.compareAndSet(false, true)) {
                JsonObject o = category(CATEGORY_WRITE_BUSY, "前一次 stdin 写入仍在阻塞未结束，本次 0 字节未写");
                o.addProperty("written", 0);
                o.addProperty("omitted", bytes.length);
                o.addProperty("partialWriteUnknown", false);
                o.addProperty("writeBusy", true);
                return o;
            }
        }
        try {
            WRITE_POOL.execute(task);
        } catch (RuntimeException rejected) {
            run.stdinInFlight.set(false);
            JsonObject o = category(CATEGORY_POOL_REJECTED, "stdin 写入线程池拒绝提交，本次 0 字节未写: " + rejected.getMessage());
            o.addProperty("written", 0);
            o.addProperty("omitted", bytes.length);
            o.addProperty("partialWriteUnknown", false);
            o.addProperty("rejected", true);
            return o;
        }
        try {
            task.get(timeout, TimeUnit.MILLISECONDS);
            JsonObject o = base(run);
            o.addProperty("ok", true);
            o.addProperty("status", statusOf(run, run.process.isAlive(), exitCodeOf(run.process)));
            o.addProperty("category", CATEGORY_OK);
            o.add("errorCategory", null);
            o.addProperty("written", bytes.length);
            o.addProperty("omitted", 0);
            o.addProperty("partialWriteUnknown", false);
            o.addProperty("stdinClosed", run.stdinClosed);
            return o;
        } catch (TimeoutException e) {
            JsonObject o = category(CATEGORY_WRITE_TIMEOUT, "stdin 写入超过 " + timeout + "ms 未返回，已判写入超时（不冒充全部写成功）");
            o.addProperty("written", 0);
            o.addProperty("omitted", bytes.length);
            o.addProperty("partialWriteUnknown", true);
            o.addProperty("timeoutMillis", timeout);
            return o;
        } catch (ExecutionException e) {
            boolean exited = !run.process.isAlive();
            JsonObject o = category(CATEGORY_BROKEN_PIPE, "stdin 管道写入失败（broken pipe / 进程已退出）: "
                    + (e.getCause() == null ? e.getMessage() : e.getCause().getMessage()));
            o.addProperty("written", 0);
            o.addProperty("partialWriteUnknown", true);
            o.addProperty("processExited", exited);
            addNullableInt(o, "exitCode", exitCodeOf(run.process));
            return o;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            JsonObject o = category(CATEGORY_WRITE_TIMEOUT, "stdin 写入等待被中断，未确认完整写出");
            o.addProperty("written", 0);
            o.addProperty("partialWriteUnknown", true);
            return o;
        }
    }

    JsonObject status(String idOrRunId, RuntimeJobRegistry jobs) throws IOException {
        SessionRun run = find(idOrRunId, jobs);
        if (run == null) return orphanOrMissing(idOrRunId, jobs);
        return readSnapshot(run, 0L, 0L, false, false, 0, 0L, jobs);
    }

    JsonObject stop(String idOrRunId, RuntimeJobRegistry jobs) throws IOException {
        SessionRun run = find(idOrRunId, jobs);
        if (run == null) return orphanOrMissing(idOrRunId, jobs);
        jobs.cancel(run.handle.jobId, "Process session stop requested by user");
        if (run.process.isAlive()) ProcessCleanup.terminate(run.process);
        JsonObject o = base(run);
        o.addProperty("ok", true);
        o.addProperty("status", run.process.isAlive() ? "stopping" : statusOf(run, false, exitCodeOf(run.process)));
        o.addProperty("category", CATEGORY_OK);
        o.addProperty("cancelRequested", true);
        o.addProperty("stdoutCursor", run.stdout.delivered());
        o.addProperty("stderrCursor", run.stderr.delivered());
        return o;
    }

    ToolResult legacyStop(String id, RuntimeJobRegistry jobs) throws IOException {
        if (id == null || id.trim().isEmpty()) return null;
        SessionRun run = find(id, jobs);
        if (run == null) return null;
        JsonObject s = stop(id, jobs);
        if (!s.get("ok").getAsBoolean()) return ToolResult.error(s.toString());
        return ToolResult.success(s.toString());
    }

    /** P1-4：只读检查本地进程已退出但 stdout/stderr 排水线程仍存活（子进程可能仍持有管道）。 */
    public boolean descendantPossible(String idOrRunId) {
        SessionRun run = find(idOrRunId, null);
        return run != null && !run.process.isAlive() && (run.stdoutThread.isAlive() || run.stderrThread.isAlive());
    }

    private SessionRun find(String idOrRunId, RuntimeJobRegistry jobs) {
        if (idOrRunId == null || idOrRunId.trim().isEmpty()) return null;
        SessionRun r = byRunId.get(idOrRunId);
        if (r == null) r = byJobId.get(idOrRunId);
        return r;
    }

    private JsonObject orphanOrMissing(String idOrRunId, RuntimeJobRegistry jobs) throws IOException {
        if (idOrRunId == null || idOrRunId.trim().isEmpty())
            return category(CATEGORY_INVALID, "缺少 runId/id");
        JsonObject meta = readMeta(jobs, idOrRunId);
        String jobId = meta != null ? str(meta, "jobId") : null;
        JobRecord rec = null;
        try { if (jobId != null && !jobId.isEmpty()) rec = jobs.get(jobId); }
        catch (RuntimeException notInLedger) { rec = null; }
        if (rec == null) {
            try {
                java.util.regex.Pattern token = java.util.regex.Pattern.compile(
                        "(?:^|\\s)runId=" + java.util.regex.Pattern.quote(idOrRunId) + "(?=$|\\s)");
                for (JobRecord candidate : jobs.list()) {
                    if ("process".equals(candidate.kind) && candidate.description != null
                            && token.matcher(candidate.description).find()) { rec = candidate; break; }
                }
            } catch (RuntimeException ignored) { }
        }
        if (meta == null && rec == null) return category(CATEGORY_NOT_FOUND, "未找到会话进程: " + idOrRunId);

        JsonObject o = category(CATEGORY_ORPHAN, "进程句柄属于此前运行或已失去宿主句柄，不盲信存活、不自动重连（orphan/unknown）");
        o.addProperty("status", "unknown");
        o.addProperty("lifecycle", "orphan");
        o.addProperty("orphan", true);
        o.addProperty("recovered", rec != null && rec.recovered);
        o.addProperty("alive", false);
        o.addProperty("runId", meta != null ? str(meta, "runId") : idOrRunId);
        o.addProperty("jobId", rec != null ? rec.jobId : strOr(jobId, ""));
        o.addProperty("taskId", rec != null ? rec.taskId : meta != null ? str(meta, "taskId") : "");
        o.addProperty("actionId", meta != null ? str(meta, "actionId") : "");
        addNullableInt(o, "exitCode", rec != null ? (rec.observedExitCode != null ? rec.observedExitCode : rec.exitCode) : null);
        o.addProperty("ledgerStatus", rec != null ? rec.status.name() : "UNKNOWN");
        o.addProperty("stdoutCursor", 0L);
        o.addProperty("stderrCursor", 0L);
        o.addProperty("omitted", 0);
        o.addProperty("dropped", 0);
        o.addProperty("truncated", false);
        o.addProperty("stdout", "");
        o.addProperty("stderr", "");
        return o;
    }

    private void writeMeta(SessionRun run) {
        try {
            Path dir = metaDir(run.jobs);
            Path file = dir.resolve(metaKey(run.runId) + ".json");
            JsonObject m = new JsonObject();
            m.addProperty("runId", run.runId);
            m.addProperty("jobId", run.handle.jobId);
            m.addProperty("taskId", run.taskId);
            m.addProperty("actionId", run.actionId);
            m.addProperty("sessionScope", run.sessionScope == null ? "" : run.sessionScope);
            m.addProperty("startedAt", run.startedAt);
            m.addProperty("pid", ProcessCleanup.pidOf(run.process));
            Path tmp = dir.resolve(metaKey(run.runId) + "." + UUID.randomUUID() + ".tmp");
            Files.write(tmp, m.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) { }
    }

    private JsonObject readMeta(RuntimeJobRegistry jobs, String idOrRunId) {
        try {
            Path dir = metaDir(jobs);
            Path direct = dir.resolve(metaKey(idOrRunId) + ".json");
            if (Files.isRegularFile(direct)) return parseJson(Files.readAllBytes(direct));
            int checked = 0;
            try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
                for (Path p : ds) {
                    if (++checked > MAX_META_SCAN) break;
                    try {
                        JsonObject o = parseJson(Files.readAllBytes(p));
                        if (idOrRunId.equals(str(o, "runId")) || idOrRunId.equals(str(o, "jobId"))) return o;
                    } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static String metaKey(String runId) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(runId.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(runId.hashCode()) + Integer.toHexString(runId.length());
        }
    }

    private static JsonObject parseJson(byte[] bytes) {
        return new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    void shutdown() {
        List<SessionRun> all;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            all = new ArrayList<SessionRun>(byRunId.values());
        }
        for (SessionRun r : all) {
            try { r.jobs.cancel(r.handle.jobId, "Process session shutdown"); } catch (IOException ignored) { }
            try { r.process.getOutputStream().close(); } catch (IOException ignored) { }
        }
        for (SessionRun r : all) if (r.process.isAlive()) ProcessCleanup.terminate(r.process);
        for (SessionRun r : all) {
            try { r.watcherThread.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
    }

    ToolResult taskFencedAbort(RuntimeJobRegistry jobs, Handle handle) {
        try { jobs.cancel(handle.jobId, "session start aborted before launch: task fenced"); }
        catch (IOException cancelFailure) { controlNoteQuietly(cancelFailure); }
        return errorJson(category("TASK_FENCED", "任务版本已变化，会话进程未启动: " + handle.jobId), false);
    }

    private static void controlNoteQuietly(IOException e) {
        System.err.println("[minion] session cancel fence failed: " + e.getMessage());
    }

    private static ToolResult errorJson(JsonObject o, boolean noSideEffect) {
        return noSideEffect ? ToolResult.errorWithoutSideEffects(o.toString()) : ToolResult.error(o.toString());
    }

    private static JsonObject invalid(String message) { return category(CATEGORY_INVALID, message); }

    private static JsonObject unsupportedTty(String message) {
        JsonObject o = category(CATEGORY_UNSUPPORTED_TTY, message);
        o.addProperty("started", false);
        o.addProperty("spawned", false);
        o.addProperty("tty", false);
        o.addProperty("mode", "pipe");
        o.addProperty("conPtySupported", false);
        return o;
    }

    private static JsonObject category(String cat, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("category", cat);
        o.addProperty("errorCategory", cat);
        o.addProperty("message", message);
        return o;
    }

    private JsonObject base(SessionRun run) {
        JsonObject o = new JsonObject();
        o.addProperty("runId", run.runId);
        o.addProperty("jobId", run.handle.jobId);
        o.addProperty("id", run.handle.jobId);
        o.addProperty("taskId", run.taskId);
        o.addProperty("actionId", run.actionId);
        return o;
    }

    private static String statusOf(SessionRun run, boolean alive, Integer exitCode) {
        if (alive) return "running";
        if (run.processTimedOut || run.jobs.get(run.handle.jobId).cancelRequested) return "killed";
        if (exitCode == null) return "unknown";
        return exitCode == 0 ? "completed" : "failed";
    }

    private static Integer exitCodeOf(Process p) {
        if (p.isAlive()) return null;
        try { return p.exitValue(); } catch (IllegalThreadStateException e) { return null; }
    }

    private Path cwdOf(String cwdText) throws IOException {
        Path cwd = cwdText.trim().isEmpty() ? workspace.cwd() : workspace.cwd().resolve(cwdText).normalize().toAbsolutePath();
        if (!PathsGuard.inside(workspace.workDir(), cwd)) return null;
        return Files.isDirectory(cwd) ? cwd : null;
    }

    static boolean looksTtyExclusive(String command) {
        String lower = command.toLowerCase(Locale.ROOT).trim();
        if (lower.startsWith("winpty ") || lower.contains(" winpty ")) return true;
        String[] tokens = lower.split("[\\s;&|]+");
        if (tokens.length > 0) {
            String first = tokens[0];
            int slash = Math.max(first.lastIndexOf('/'), first.lastIndexOf('\\'));
            if (slash >= 0) first = first.substring(slash + 1);
            for (String tty : new String[]{"vim", "vi", "nvim", "nano", "htop", "less", "winpty", "top.exe", "top"}) {
                if (first.equals(tty) || first.equals(tty + ".exe")) return true;
            }
        }
        return false;
    }

    private static String joinArgv(JsonArray argv) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < argv.size(); i++) { if (i > 0) sb.append(' '); sb.append(argv.get(i).getAsString()); }
        return sb.toString();
    }

    private static String abbrev(String s, int max) { return s == null ? "" : s.length() <= max ? s : s.substring(0, max) + "..."; }

    private static String text(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static String str(JsonObject o, String k) { return text(o, k); }

    private static String strOr(String s, String d) { return s == null ? d : s; }

    private static long longArg(JsonObject o, String k, long d, long min, long max) {
        long v = o != null && o.has(k) && o.get(k).isJsonPrimitive() ? ToolArguments.longVal(o, k, d) : d;
        return Math.max(min, Math.min(max, v));
    }

    private static int intArg(JsonObject o, String k, int d) { return ToolArguments.integer(o, k, d); }

    private static boolean boolArg(JsonObject o, String k, boolean d) {
        if (!o.has(k) || o.get(k).isJsonNull()) return d;
        if (!o.get(k).isJsonPrimitive()) throw new IllegalArgumentException(k + " must be boolean scalar");
        String v = o.get(k).getAsString();
        if (!"true".equalsIgnoreCase(v) && !"false".equalsIgnoreCase(v)) throw new IllegalArgumentException(k + " must be true/false");
        return Boolean.parseBoolean(v);
    }

    private static void addNullableInt(JsonObject o, String key, Integer v) {
        if (v == null) o.add(key, null); else o.addProperty(key, v);
    }

    private static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }

    /** Bounded byte ring with absolute monotonic byte offsets from stream start. */
    static final class StreamBuffer {
        final int capacity;
        private final byte[] ring;
        private long produced;
        private long delivered;

        StreamBuffer(int capacity) { this.capacity = capacity; this.ring = new byte[capacity]; }

        synchronized long produced() { return produced; }
        synchronized long delivered() { return delivered; }
        synchronized long startOffset() { return Math.max(0L, produced - capacity); }

        synchronized void append(byte[] src, int off, int len) {
            if (len <= 0) return;
            int srcOff = off;
            int keep = len;
            if (keep > capacity) { srcOff += keep - capacity; keep = capacity; }
            long writePos = produced;
            int ringPos = (int) (writePos % capacity);
            int first = Math.min(keep, capacity - ringPos);
            System.arraycopy(src, srcOff, ring, ringPos, first);
            if (keep > first) System.arraycopy(src, srcOff + first, ring, 0, keep - first);
            produced += len;
        }

        synchronized String recentPreview(int maxChars) {
            int avail = (int) Math.min(maxChars, produced);
            long start = produced - avail;
            int from = (int) (start % capacity);
            StringBuilder sb = new StringBuilder(avail);
            for (int i = 0; i < avail; i++) sb.append((char) (ring[(from + i) % capacity] & 0xff));
            return sb.toString();
        }

        synchronized Slice read(long requestedCursor, boolean explicit, int maxBytes, boolean commitDelivered) {
            long startOffset = Math.max(0L, produced - capacity);
            long baseCursor = explicit ? requestedCursor : delivered;
            long skippedOverwrite = Math.max(0L, startOffset - baseCursor);
            long from = explicit ? Math.max(requestedCursor, startOffset) : Math.max(delivered, startOffset);
            from = Math.max(startOffset, Math.min(from, produced));
            long omitted = explicit ? Math.max(0L, startOffset - requestedCursor) : 0L;
            int avail = (int) Math.min((long) Math.max(0, maxBytes), produced - from);
            if (maxBytes <= 0) avail = 0;
            int startIdx = (int) (from % capacity);
            byte[] tmp = new byte[avail];
            int first = Math.min(avail, capacity - startIdx);
            if (first > 0) System.arraycopy(ring, startIdx, tmp, 0, first);
            if (avail > first) System.arraycopy(ring, 0, tmp, first, avail - first);
            if (from + avail < produced && avail > 0) {
                int keep = completeUtf8Length(tmp, avail);
                byte[] trimmed = new byte[keep];
                System.arraycopy(tmp, 0, trimmed, 0, keep);
                tmp = trimmed;
            }
            long next = from + tmp.length;
            if ((commitDelivered || !explicit) && maxBytes > 0) delivered = Math.max(delivered, next);
            Slice s = new Slice();
            s.bytes = tmp;
            s.omitted = omitted;
            s.nextOffset = next;
            s.totalProduced = produced;
            s.evictedTotal = Math.max(0L, produced - capacity);
            s.skippedDueToRingOverwrite = skippedOverwrite;
            return s;
        }

        private static int completeUtf8Length(byte[] b, int len) {
            int end = len;
            for (int i = 0; i < 4 && end > 0; i++) {
                int c = b[end - 1] & 0xff;
                if ((c & 0x80) == 0) return end;
                if ((c & 0xC0) == 0xC0) {
                    int need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : 2;
                    return (len - end + 1) < need ? end - 1 : end;
                }
                end--;
            }
            return end;
        }

        static final class Slice {
            byte[] bytes = new byte[0];
            long omitted, nextOffset, totalProduced, evictedTotal, skippedDueToRingOverwrite;
        }
    }

    private final class SessionRun {
        final String runId, actionId, taskId;
        final long revision, startedAt = System.currentTimeMillis();
        final Handle handle;
        final Process process;
        final Path result;
        final RuntimeJobRegistry jobs;
        final String sessionScope;
        final StreamBuffer stdout, stderr;
        final Thread stdoutThread, stderrThread, watcherThread;
        final Object waitMonitor = new Object();
        final Object writeLock = new Object();
        final Object logLock = new Object();
        Writer logWriter;
        final java.util.concurrent.atomic.AtomicBoolean stdinInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);
        final long processTimeoutMillis;
        volatile boolean stdinClosed, processTimedOut, logBroken;

        SessionRun(String runId, String actionId, String taskId, long revision, Handle handle, Process process,
                   Path result, RuntimeJobRegistry jobs, int bufferBytes, long processTimeoutMillis, String sessionScope) {
            this.runId = runId; this.actionId = actionId; this.taskId = taskId; this.revision = revision;
            this.handle = handle; this.process = process; this.result = result; this.jobs = jobs;
            this.sessionScope = sessionScope;
            this.processTimeoutMillis = processTimeoutMillis;
            this.stdout = new StreamBuffer(bufferBytes);
            this.stderr = new StreamBuffer(bufferBytes);
            this.stdoutThread = new Thread(() -> drain(process.getInputStream(), stdout, "stdout"), "minion-session-stdout-" + runId);
            this.stderrThread = new Thread(() -> drain(process.getErrorStream(), stderr, "stderr"), "minion-session-stderr-" + runId);
            this.stdoutThread.setDaemon(true); this.stderrThread.setDaemon(true);
            this.watcherThread = new Thread(this::watch, "minion-session-wait-" + runId);
            this.watcherThread.setDaemon(true);
        }

        private void drain(InputStream in, StreamBuffer buf, String label) {
            byte[] chunk = new byte[16384];
            try {
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (n == 0) continue;
                    buf.append(chunk, 0, n);
                    synchronized (logLock) {
                        if (!logBroken) appendCombinedLog(chunk, 0, n);
                    }
                    synchronized (waitMonitor) { waitMonitor.notifyAll(); }
                }
            } catch (Exception e) {
                if (process.isAlive()) synchronized (logLock) { logBroken = true; }
            } finally {
                try { in.close(); } catch (IOException ignored) { }
                synchronized (waitMonitor) { waitMonitor.notifyAll(); }
            }
        }

        private int loggedChars;

        private void appendCombinedLog(byte[] b, int off, int len) throws IOException {
            if (loggedChars >= 120_000) return;
            String text = new String(b, off, len, StandardCharsets.UTF_8);
            int keep = Math.min(text.length(), 120_000 - loggedChars);
            if (logWriter == null) logWriter = Files.newBufferedWriter(result, StandardCharsets.UTF_8,
                    StandardOpenOption.APPEND, StandardOpenOption.WRITE);
            logWriter.write(text, 0, keep);
            logWriter.flush();
            loggedChars += keep;
        }

        private void closeLog() {
            synchronized (logLock) {
                if (logWriter != null) {
                    try { logWriter.close(); } catch (IOException ignored) { }
                    logWriter = null;
                }
            }
        }

        private void watch() {
            boolean exited;
            try {
                if (processTimeoutMillis > 0L) {
                    exited = process.waitFor(processTimeoutMillis, TimeUnit.MILLISECONDS);
                    if (!exited) {
                        processTimedOut = true;
                        try { jobs.cancel(handle.jobId, "process runtime timeout exceeded"); } catch (IOException ignored) { }
                        ProcessCleanup.terminate(process);
                        try { process.waitFor(10, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    }
                } else {
                    process.waitFor();
                    exited = true;
                }
                try { process.getOutputStream().close(); } catch (IOException ignored) { }
                long joinEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3000);
                for (Thread t : new Thread[]{stdoutThread, stderrThread}) {
                    long left = joinEnd - System.nanoTime();
                    if (left > 0) try { t.join(Math.max(1L, left / 1_000_000L)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
                closeLog();
                Integer code = exitCodeOf(process);
                Status ledgerEnd;
                if (processTimedOut || jobs.get(handle.jobId).cancelRequested) ledgerEnd = Status.CANCELLED;
                else if (stdoutThread.isAlive() || stderrThread.isAlive()) ledgerEnd = Status.UNKNOWN;
                else ledgerEnd = code != null && code == 0 ? Status.COMPLETED : Status.FAILED;
                try {
                    jobs.publish(handle, ledgerEnd, null, result.toString(), code,
                            processTimedOut ? "process killed after runtime timeout limit" : "local session process exited; ring output remains readable by cursor");
                } catch (IOException e) { controlNote(e.toString()); }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                closeLog();
                ProcessCleanup.release(process);
                synchronized (waitMonitor) { waitMonitor.notifyAll(); }
            }
        }

        private void controlNote(String msg) { System.err.println("[minion] session ledger: " + msg); }
    }
}
