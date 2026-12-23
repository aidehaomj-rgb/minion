package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.system.SleepInhibitor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * 批量作业的执行（内网浏览器方案 BR17）：按行跑同一个存好的流程，**一行做完再做下一行**（同一个浏览器、同一个页签）。
 * 每跑完一行就落断点、重写结果表；被停了就停在这一行；崩了之后凭断点只跑没跑过的行。
 *
 * <p>每一行在它自己的线程上跑：单行有时限，到点就打断。流程里的每一步先过门禁（{@link BrowserFlowStepGate}，由调用方给——
 * 批量作业给的是本会话确认门的规则），并且跑在 {@link BrowserBatchScope} 里（危险点击的拒绝话里会说清是批量）。
 * 一步怎么执行也可以换（{@link BrowserFlowRunner.StepCall}）：批量作业换成「过执行守卫的浏览器锁」，和别的会话排队。所有问题都写进断点和结果表，不往外抛。</p>
 *
 * <p>不做的事：不同站点并行（所有浏览器调用本来就共用一个会话，排成一队）；自动重做做过一部分的行
 * （失败 / 超时 / 中断的行续跑时原样留着；{@code retries} 默认 0——失败的行可能已经提交过一半，重做就是把提交再做一遍）。</p>
 */
final class BrowserBatchRunner {
    /** 调用方要它停 = true（每行之前、每行等待之中都会问）；每跑完一行之后回调一次（断点已落盘、结果表已重写） */
    interface Watch {
        boolean cancelled();
        void progressed(BrowserBatchState state);
    }

    /** 一行被打断之后最多再等它多久：浏览器命令会以 IOException 结束，等不到就是卡住了 */
    private static final long DEFAULT_JOIN_AFTER_INTERRUPT_MS = 10000;
    /** 等一行的时候多久看一次表（看时限、看要不要停） */
    private static final long POLL_MS = 100;
    /** 做到一半被停 / 崩了的那一行，原因里写的话 */
    static final String ABORTED_WHILE_RUNNING = "这一行做到一半被中断，结果不确定；没有自动重做（要重做请把它单独放进一份输入表）";

    private final BrowserActionTool action;
    private final BrowserSiteStore sites;
    private final Workspace workspace;
    private final long rowTimeoutMs;
    private final int retries;
    private final long joinAfterInterruptMs;
    private BrowserFlowRunner.StepCall stepCall;
    /** 每一行的输出目录和失败截图放在这一层下面（批量作业自己的文件夹）；不给就是流程默认的 browser-flows */
    private Path outParent;
    /** 每一行之前问一句「浏览器现在要不要人」（人工接管 / 登录 / 验证码 / 动作结果不确定）；返回原因 = 批次停在这里等，null = 接着跑 */
    private java.util.concurrent.Callable<String> haltWhen;
    private com.minion.core.agent.ActionLedger actionLedger;
    private String ledgerSessionId = "browser-batch";
    private long ledgerTaskRevision = 1L;
    private java.util.function.Supplier<Boolean> extendedSchemaSupplier;

    BrowserBatchRunner bindLedger(com.minion.core.agent.ActionLedger ledger, String sessionId, long taskRevision) {
        this.actionLedger = ledger;
        if (sessionId != null && !sessionId.trim().isEmpty()) this.ledgerSessionId = sessionId;
        this.ledgerTaskRevision = taskRevision;
        return this;
    }

    BrowserBatchRunner extendedSchema(java.util.function.Supplier<Boolean> supplier) {
        this.extendedSchemaSupplier = supplier; return this;
    }

    BrowserBatchRunner(BrowserActionTool action, BrowserSiteStore sites, Workspace workspace, long rowTimeoutMs, int retries) {
        this(action, sites, workspace, rowTimeoutMs, retries, DEFAULT_JOIN_AFTER_INTERRUPT_MS);
    }

    BrowserBatchRunner(BrowserActionTool action, BrowserSiteStore sites, Workspace workspace, long rowTimeoutMs, int retries, long joinAfterInterruptMs) {
        this.action = action;
        this.sites = sites;
        this.workspace = workspace;
        this.rowTimeoutMs = rowTimeoutMs;
        this.retries = Math.max(0, retries);
        this.joinAfterInterruptMs = joinAfterInterruptMs;
    }

    /** 换一种执行方式：每一步先过执行守卫的浏览器锁（批量作业用） */
    BrowserBatchRunner steps(BrowserFlowRunner.StepCall call) {
        this.stepCall = call;
        return this;
    }

    /** 每一行的输出和失败截图改放在这个目录下面 */
    BrowserBatchRunner outParent(Path parent) {
        this.outParent = parent;
        return this;
    }

    /** 问「浏览器要不要人」（每行之前问）：返回原因 = 批次停下等人工（后面的行不跑，人工处理之后可以续跑） */
    BrowserBatchRunner haltWhen(java.util.concurrent.Callable<String> reason) {
        this.haltWhen = reason;
        return this;
    }

    /** 断点里的话有长度上限：原因只留前面一段 */
    static String brief(String reason) {
        return reason.length() > 160 ? reason.substring(0, 160) + "…" : reason;
    }

    /** 在批量线程上调（同步）。返回时 {@code state.status} 是终态（completed / cancelled / failed / waiting）。 */
    void run(BrowserBatchState state, BrowserFlow flow, BrowserBatchInput input, BrowserFlowStepGate gate, Watch watch) {
        SleepInhibitor.Lease sleepLease = SleepInhibitor.shared().lease();
        try {
            runInner(state, flow, input, gate, watch);
        } finally {
            sleepLease.close();
        }
    }

    private void runInner(BrowserBatchState state, BrowserFlow flow, BrowserBatchInput input, BrowserFlowStepGate gate, Watch watch) {
        if (workspace == null) {
            state.status = BrowserBatchState.FAILED;
            state.note = "功能未配置工作区：批量作业的结果表没地方放";
            save(state);
            return;
        }
        state.status = BrowserBatchState.RUNNING;   // 续跑的批次从「停了 / 中断了」回到「在跑」
        state.note = "";
        try {
            writeResults(state, input, flow);
        } catch (IOException | RuntimeException noResult) {
            state.status = BrowserBatchState.FAILED;
            state.note = "结果表写不出来，一行都没有跑：" + noResult.getMessage();
            save(state);
            return;
        }
        for (BrowserBatchState.Row row : state.rows) {
            if (!BrowserBatchState.PENDING.equals(row.status)) continue;   // 做过一部分的行（失败 / 超时 / 中断）续跑时原样留着，不自动重做
            String needsHuman = needsHuman();
            if (needsHuman != null) {
                // 浏览器要人（上一行某一步的结果不确定、登录 / 验证码、人工接管）：再往下跑每一步都会被闩锁拦下，不如停在这里等。
                // 怎么续跑写在前面：原因可能很长，断点里的话有长度上限，不能把出路截掉
                state.status = BrowserBatchState.WAITING;
                state.note = "浏览器要人工处理，批次停在输入表第 " + (row.index + 1) + " 行之前，后面的 " + state.remaining() + " 行没有跑；"
                        + "人工处理之后 start 带 resume=" + state.id + " 续跑。" + brief(needsHuman);
                break;
            }
            if (stopRequested(watch)) {
                state.status = BrowserBatchState.CANCELLED;
                state.note = "停在输入表第 " + (row.index + 1) + " 行之前（用户停止）；没跑过的行可以续跑";
                break;
            }
            row.status = BrowserBatchState.ROW_RUNNING;
            row.error = "";
            row.outputs = null;
            save(state);   // 先落下「正在跑」：写到一半崩了，这一行不会被当成没跑过
            boolean redo = false, stuck = false;
            for (int attempt = 0; attempt <= retries; attempt++) {
                row.attempts = attempt + 1;
                Outcome outcome = runRow(state.id, flow, input.inputs(row.index), gate, watch);
                row.durationMs += outcome.ms;
                if (outcome.cancelled) {
                    // 被停的这一行做过一部分：按「中断」记，续跑时不重做
                    row.status = BrowserBatchState.ROW_ABORTED;
                    row.error = ABORTED_WHILE_RUNNING;

                    row.screenshot = "";
                    row.at = System.currentTimeMillis();
                    state.status = BrowserBatchState.CANCELLED;
                    state.note = "停在输入表第 " + (row.index + 1) + " 行中途（用户停止）；这一行做了部分、没做完，续跑时不会重做它";
                    // 被打断的那一步结果不确定时浏览器会落下暂停（BR6 的规矩，不替用户解除）：续跑会先停在等人工——现在就说清
                    String paused = needsHuman();
                    if (paused != null) state.note += "；浏览器因此暂停了，续跑之前先人工核对：" + brief(paused);
                    redo = true;
                    break;
                }
                row.status = outcome.completed ? BrowserBatchState.ROW_COMPLETED : outcome.timeout ? BrowserBatchState.ROW_TIMEOUT : BrowserBatchState.ROW_FAILED;
                row.error = outcome.error;
                row.outputs = outcome.outputs;
                row.stepReceipts = outcome.stepReceipts;

                row.screenshot = outcome.screenshot == null ? "" : outcome.screenshot;
                row.at = System.currentTimeMillis();
                if (outcome.completed || outcome.timeout || outcome.noAutoRetry) break;
                stuck = outcome.stuck;
                if (stuck) break;
            }
            if (redo) break;
            if (stuck) {
                state.status = BrowserBatchState.FAILED;
                state.note = "输入表第 " + (row.index + 1) + " 行到点之后打断，" + joinAfterInterruptMs / 1000 + " 秒还没有停下（浏览器命令卡住了）；为了不让两行同时动浏览器，后面的行不再跑";
                break;
            }
            try {
                writeResults(state, input, flow);
            } catch (IOException | RuntimeException noResult) {
                state.status = BrowserBatchState.FAILED;
                state.note = "跑完第 " + (row.index + 1) + " 行之后结果表写不出来：" + noResult.getMessage() + "；后面的行不再跑";
                break;
            }
            save(state);
            if (watch != null) watch.progressed(state);
        }
        if (!state.finished()) {
            state.status = BrowserBatchState.COMPLETED;
            state.note = "跑完 " + state.progress();
        }
        save(state);
        try {
            writeResults(state, input, flow);
        } catch (IOException | RuntimeException ignored) { /* 断点里已经写清了结果表的位置和问题 */ }
    }

    private static boolean stopRequested(Watch watch) {
        return Thread.currentThread().isInterrupted() || (watch != null && watch.cancelled());
    }

    /** 浏览器要不要人；没人给这个判断就是不要。问不出来（抛了）按「要」处理：不盲跑 */
    private String needsHuman() {
        if (haltWhen == null) return null;
        try { return haltWhen.call(); }
        catch (Exception notKnown) {   // 问不到状态就不能往下跑
            return "浏览器此刻的状态问不出来（" + notKnown + "），为了不盲跑先停在这里";
        }
    }

    private static void save(BrowserBatchState state) {
        try { state.save(); }
        catch (IOException | RuntimeException notSaved) { /* 断点写不下来：内存里的状态照旧往下走，结果表里还看得见 */ }
    }

    private static final class Outcome {
        boolean completed, timeout, cancelled, stuck;
        String error = "";
        JsonObject outputs;
        /** 失败截图的位置；没有 = 空串 */
        String screenshot = "";
        long ms;
        String failureClass = "";
        boolean noAutoRetry;
        com.google.gson.JsonArray stepReceipts;
    }

    /** 跑一行：新起一条线程跑流程，这边等它——看要不要停、看单行时限 */
    private Outcome runRow(String batchId, BrowserFlow flow, JsonObject inputs, BrowserFlowStepGate gate, Watch watch) {
        Outcome out = new Outcome();
        long started = System.currentTimeMillis();
        final JsonObject[] report = new JsonObject[1];
        final Throwable[] blown = new Throwable[1];
        Thread row = new Thread(() -> {
            try {
                report[0] = BrowserBatchScope.within(batchId, () -> {
                    BrowserFlowRunner runner = new BrowserFlowRunner(action, sites, workspace);
                    runner.bindLedger(actionLedger, ledgerSessionId, ledgerTaskRevision);
                    if (extendedSchemaSupplier != null) runner.extendedSchema(extendedSchemaSupplier);
                    if (stepCall != null) runner.steps(stepCall);

                    if (outParent != null) runner.outParent(outParent);
                    return BrowserFlowStepGate.around(action, gate, () -> runner.run(flow, inputs));
                });
            } catch (Throwable problem) {
                blown[0] = problem;
            }
        }, "browser-batch-row");
        row.setDaemon(true);
        row.start();
        boolean interrupted = false, timedOut = false;
        try {
            while (row.isAlive()) {
                row.join(POLL_MS);
                if (row.isAlive() && stopRequested(watch)) { interrupted = true; break; }
                if (row.isAlive() && rowTimeoutMs > 0 && System.currentTimeMillis() - started >= rowTimeoutMs) { timedOut = true; break; }
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            interrupted = true;
        }
        if (interrupted || timedOut) {
            row.interrupt();
            try { row.join(joinAfterInterruptMs); }
            catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            if (row.isAlive()) out.stuck = true;
        }
        out.ms = System.currentTimeMillis() - started;
        if (out.stuck) {
            out.error = "这一行到点 / 被停之后 " + joinAfterInterruptMs / 1000 + " 秒还没有停下（浏览器命令卡住了）";
            return out;
        }
        if (interrupted) { out.cancelled = true; return out; }
        if (timedOut) { out.timeout = true; out.error = "超过单行时限 " + rowTimeoutMs + " ms（browser.batchRowTimeoutMs）；这一行做过一部分，没有自动重做"; return out; }
        if (blown[0] != null) {
            out.error = blown[0].getMessage() == null ? blown[0].toString() : blown[0].getMessage();
            return out;
        }
        JsonObject result = report[0];
        if (result == null) { out.error = "流程没有回报告"; return out; }
        if (result.has("status") && "completed".equals(result.get("status").getAsString())) {
            out.completed = true;
            out.outputs = result.has("outputs") && result.get("outputs").isJsonObject() ? result.getAsJsonObject("outputs") : new JsonObject();
            return out;
        }
        out.screenshot = result.has("screenshot") && result.get("screenshot").isJsonPrimitive() ? result.get("screenshot").getAsString() : "";
        if (result.has("failureClass") && result.get("failureClass").isJsonPrimitive()) {
            out.failureClass = result.get("failureClass").getAsString();
            out.noAutoRetry = !out.failureClass.isEmpty();
        }
        if (result.has("steps") && result.get("steps").isJsonArray()) out.stepReceipts = result.getAsJsonArray("steps");

        out.error = result.has("error") ? result.get("error").getAsString() : "流程没有说清为什么失败";
        return out;
    }

    /** 结果表（CSV）：输入表的列原样 + 状态 + 原因 + 流程的每个输出一列。每跑完一行重写一遍（原子覆盖） */
    static Path writeResults(BrowserBatchState state, BrowserBatchInput input, BrowserFlow flow) throws IOException {
        if (state.resultFile == null || state.resultFile.isEmpty()) throw new IOException("结果表没有位置");
        JsonArray table = new JsonArray();
        JsonArray head = new JsonArray();
        for (String header : input.headers) head.add(header);
        head.add("状态");
        head.add("原因");
        head.add("失败截图");
        List<String> outputs = outputNames(flow);
        for (String name : outputs) head.add("输出:" + name);
        table.add(head);
        for (int i = 0; i < state.total; i++) {
            JsonArray line = new JsonArray();
            for (String cell : input.rows.get(i)) line.add(cell);
            BrowserBatchState.Row row = state.rows.get(i);
            line.add(BrowserBatchState.rowStatusText(row.status == null ? BrowserBatchState.PENDING : row.status));
            line.add(row.error == null ? "" : row.error);

            line.add(row.screenshot == null ? "" : row.screenshot);
            for (String name : outputs)
                line.add(row.outputs != null && row.outputs.has(name) && !row.outputs.get(name).isJsonNull() ? row.outputs.get(name).getAsString() : "");
            table.add(line);
        }
        Path file = Paths.get(state.resultFile);
        Files.createDirectories(file.toAbsolutePath().getParent());
        AtomicFiles.writeBytes(file, BrowserActionTool.tableCsv(table).getBytes(StandardCharsets.UTF_8));
        return file;
    }

    static List<String> outputNames(BrowserFlow flow) {
        List<String> names = new java.util.ArrayList<String>();
        for (String name : flow.outputs.keySet()) names.add(name);
        return names;
    }
}
