package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.FeatureFlags;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * P1-C 只读并行 / 写串行与按原调用序应用回执调度器。
 *
 * <p>规则：
 * <ul>
 *   <li>只读判定：优先按内置审计白名单 {@link ToolResourceScope#parallelReadOnly}，或注册工具的
 *       {@code isReadOnly(args) && isConcurrencySafe(args)}（两者均为 true 且工具启用）；不认识、外部脚本/MCP、
 *       元数据异常或未显式声明并发安全的工具一律按非只读保守处理。</li>
 *   <li>写-写一律串行；写与目标资源重叠的读互斥（{@code pathAwareWrites=true} 时按规范化路径前缀重叠判断，
 *       写目标未知时与一切读互斥；{@code pathAwareWrites=false} 时写与所有读互斥）。</li>
 *   <li>并发上限取 {@link Options#maxConcurrency}，或经 {@link #maxConcurrencyFromValue(String, int, int)}
 *       从 FeatureFlags 的 {@code tools.maxConcurrency} 字符串值解析（数值夹在 1..ceiling，"legacy"/非法用回落值）。
 *       本类只依赖 FeatureFlags 门面读取该键而不引用 Config 类型（集成后该键已移出 UNWIRED，受 tools.orderedConcurrency.enabled 门控）。</li>
 *   <li>回执提交严格按原始 tool_call 槽位顺序（0..n-1）经 {@link ReceiptSink} 回调，每槽最多一次；
 *       取消时未启动槽位补 {@code errorWithoutSideEffects}，已在跑槽位补明确错误（副作用待核对）并中断工作线程，
 *       迟到完成结果被忽略（不重复提交）。写失败时不自动重试，尚未启动的后续写槽位补齐未执行错误回执。</li>
 * </ul>
 */
public final class ReadWriteToolScheduler {

    public static final String MAX_CONCURRENCY_KEY = "tools.maxConcurrency";

    public interface Runner { ToolResult run(ToolCall call) throws Exception; }

    /** 按原始逻辑槽位顺序收到回执；回调顺序恒为 0,1,...,n-1。 */
    public interface ReceiptSink { void apply(int slot, ToolCall call, ToolResult result); }

    public static final class Options {
        public int maxConcurrency = 4;
        public boolean pathAwareWrites = true;
        public ToolRegistry registry;
        public Workspace workspace;
    }

    /** 解析 tools.maxConcurrency 原始字符串；支持 "legacy"（沿用回落值）或正整数（夹到 1..ceiling）。 */
    public static int maxConcurrencyFromValue(String raw, int fallback, int ceiling) {
        int safeCeiling = Math.max(1, ceiling);
        int safeFallback = Math.max(1, Math.min(safeCeiling, fallback));
        if (raw == null) return safeFallback;
        String text = raw.trim();
        if (text.isEmpty() || "legacy".equalsIgnoreCase(text)) return safeFallback;
        try {
            long parsed = Long.parseLong(text);
            if (parsed < 1) return 1;
            return (int) Math.min(safeCeiling, parsed);
        } catch (NumberFormatException invalid) {
            return safeFallback;
        }
    }

    /** 经 FeatureFlags 读取 tools.maxConcurrency（不引入 Config 类型依赖）。 */
    public static int maxConcurrencyFromFlags(FeatureFlags flags, int fallback, int ceiling) {
        if (flags == null) return maxConcurrencyFromValue("legacy", fallback, ceiling);
        String value;
        try { value = flags.value(MAX_CONCURRENCY_KEY); }
        catch (RuntimeException failed) { value = "legacy"; }
        return maxConcurrencyFromValue(value, fallback, ceiling);
    }

    private static final class SlotPlan {
        boolean readOnly;
        boolean knownTargets;
        List<Path> targets = new ArrayList<Path>();
        final List<Integer> predecessors = new ArrayList<Integer>();
    }

    public static final class BatchHandle {
        private final Object lock = new Object();
        private final List<ToolCall> calls;
        private final Options options;
        private final ExecutorService executor;
        private final Runner runner;
        private final ReceiptSink sink;
        private final SlotPlan[] plans;
        private final boolean[] started;
        private final boolean[] finished;
        private final boolean[] committed;
        private final ToolResult[] results;
        private final Thread[] threads;
        private final SlotFuture[] futures;
        private int activeWorkers;
        private int nextCommit;
        private boolean cancelled;
        private boolean writeFailed;
        private String cancelReason = "已取消";

        private BatchHandle(List<ToolCall> calls, Options options, ExecutorService executor,
                            Runner runner, ReceiptSink sink, SlotPlan[] plans) {
            this.calls = calls;
            this.options = options;
            this.executor = executor;
            this.runner = runner;
            this.sink = sink;
            this.plans = plans;
            int n = calls.size();
            started = new boolean[n]; finished = new boolean[n]; committed = new boolean[n];
            results = new ToolResult[n]; threads = new Thread[n]; futures = new SlotFuture[n];
            for (int i = 0; i < n; i++) futures[i] = new SlotFuture(i, this, lock, results);
        }

        /** 原槽位 Future 列表（供 AgentLoop 现有按序收割循环直接复用；取消后 get() 仍返回补齐的错误回执）。 */
        public List<Future<ToolResult>> futures() { return Collections.unmodifiableList(Arrays.asList(futures)); }

        public void cancel(String reason) { cancel(reason, true); }

        public void cancel(String reason, boolean interruptWorkers) {
            List<Thread> toInterrupt = new ArrayList<Thread>();
            synchronized (lock) {
                if (!cancelled) {
                    cancelled = true;
                    if (reason != null && !reason.trim().isEmpty()) cancelReason = reason;
                    for (int i = 0; i < calls.size(); i++) {
                        if (!finished[i]) {
                            if (!started[i]) {
                                finishSlotLocked(i, ToolResult.errorWithoutSideEffects("工具批次已取消，该调用未执行: " + cancelReason));
                            } else {
                                finishSlotLocked(i, ToolResult.error("工具批次被取消，该调用结果未确认、副作用待核对: " + cancelReason));
                                if (interruptWorkers && threads[i] != null) toInterrupt.add(threads[i]);
                            }
                        }
                    }
                }
                pumpAndCommitLocked();
            }
            for (Thread t : toInterrupt) try { t.interrupt(); } catch (RuntimeException ignored) { }
        }

        /** 等待全部槽位完成且按序回执已提交；超时抛 java.util.concurrent.TimeoutException。 */
        public List<ToolResult> await(long timeoutMillis) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            synchronized (lock) {
                long left;
                while ((left = deadline - System.nanoTime()) > 0) {
                    boolean all = true;
                    for (boolean f : finished) if (!f) { all = false; break; }
                    if (all) return copyResultsLocked();
                    TimeUnit.NANOSECONDS.timedWait(lock, left);
                }
                for (boolean f : finished) if (!f)
                    throw new java.util.concurrent.TimeoutException("工具批次等待超时");
                return copyResultsLocked();
            }
        }

        public boolean isDone() {
            synchronized (lock) {
                for (boolean f : finished) if (!f) return false;
                return true;
            }
        }

        /** 已完成槽位的结果快照（未完成槽位为 null），长度恒等于输入调用数。 */
        public List<ToolResult> snapshotResults() {
            synchronized (lock) { return copyResultsLocked(); }
        }

        public int committedCount() {
            synchronized (lock) { return nextCommit; }
        }

        private List<ToolResult> copyResultsLocked() {
            List<ToolResult> out = new ArrayList<ToolResult>(results.length);
            for (ToolResult r : results) out.add(r);
            return out;
        }

        private void finishSlotLocked(int slot, ToolResult result) {
            if (finished[slot]) return;
            finished[slot] = true;
            results[slot] = result == null ? ToolResult.error("工具执行失败") : result;
            if (!plans[slot].readOnly && !results[slot].ok && !cancelled) writeFailed = true;
        }

        private void pumpAndCommitLocked() {
            boolean progress = true;
            while (progress) {
                progress = false;
                for (int i = 0; i < calls.size(); i++) {
                    if (started[i] || finished[i]) continue;
                    if (cancelled) {
                        finishSlotLocked(i, ToolResult.errorWithoutSideEffects("工具批次已取消，该调用未执行: " + cancelReason));
                        progress = true;
                        continue;
                    }
                    if (writeFailed && !plans[i].readOnly) {
                        finishSlotLocked(i, ToolResult.errorWithoutSideEffects("前置写工具失败，后续写动作未执行（不自动重试）；请核对真实结果后重新规划"));
                        progress = true;
                        continue;
                    }
                    boolean depsReady = true;
                    for (Integer dep : plans[i].predecessors) if (!finished[dep]) { depsReady = false; break; }
                    if (!depsReady) continue;
                    if (activeWorkers >= Math.max(1, options.maxConcurrency)) continue;
                    startSlotLocked(i);
                    progress = true;
                }
            }
            while (nextCommit < calls.size() && finished[nextCommit]) {
                int index = nextCommit;
                committed[index] = true;
                nextCommit++;
                if (sink != null) {
                    try { sink.apply(index, calls.get(index), results[index]); }
                    catch (RuntimeException ignored) { /* 单条回执回调异常不阻断后续槽位按序提交 */ }
                }
            }
            lock.notifyAll();
        }

        private void startSlotLocked(final int slot) {
            started[slot] = true;
            activeWorkers++;
            final ToolCall call = calls.get(slot);
            final Runnable work = new Runnable() {
                @Override public void run() {
                    Thread self = Thread.currentThread();
                    synchronized (lock) { threads[slot] = self; }
                    ToolResult value;
                    try {
                        value = runner.run(call);
                        if (value == null) value = ToolResult.error("工具返回空结果，执行状态待核对");
                    } catch (Throwable error) {
                        if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                        value = ToolResult.error("工具执行异常，副作用待核对: " + error.getClass().getSimpleName()
                                + (error.getMessage() == null ? "" : ": " + error.getMessage()));
                    }
                    synchronized (lock) {
                        activeWorkers--;
                        // 取消时已补齐该槽位错误回执；迟到的执行结果在此被幂等丢弃。
                        finishSlotLocked(slot, value);
                        pumpAndCommitLocked();
                        lock.notifyAll();
                    }
                }
            };
            try {
                executor.execute(work);
            } catch (RuntimeException rejected) {
                activeWorkers--;
                finishSlotLocked(slot, ToolResult.errorWithoutSideEffects("工具执行器未接受任务，本次未执行"));
            }
        }
    }

    /** 包装每个槽位的 Future：cancel 委托批次取消，get 返回补齐后的明确回执而不抛 CancellationException。 */
    private static final class SlotFuture implements Future<ToolResult> {
        private final int index;
        private final BatchHandle handle;
        private final Object lock;
        private final ToolResult[] results;
        private volatile boolean cancelRequested;

        SlotFuture(int index, BatchHandle handle, Object lock, ToolResult[] results) {
            this.index = index; this.handle = handle; this.lock = lock; this.results = results;
        }

        @Override public boolean cancel(boolean mayInterruptIfRunning) {
            cancelRequested = true;
            handle.cancel("Future.cancel", mayInterruptIfRunning);
            return true;
        }
        @Override public boolean isCancelled() { return cancelRequested; }
        @Override public boolean isDone() { synchronized (lock) { return results[index] != null; } }
        @Override public ToolResult get() throws InterruptedException {
            synchronized (lock) {
                while (results[index] == null) lock.wait();
                return results[index];
            }
        }
        @Override public ToolResult get(long timeout, TimeUnit unit) throws InterruptedException, java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (lock) {
                long left;
                while ((left = deadline - System.nanoTime()) > 0 && results[index] == null)
                    TimeUnit.NANOSECONDS.timedWait(lock, left);
                if (results[index] == null) throw new java.util.concurrent.TimeoutException("槽位等待超时");
                return results[index];
            }
        }
    }

    private final Options options;

    public ReadWriteToolScheduler(Options options) {
        this.options = options == null ? new Options() : options;
    }

    public BatchHandle submit(List<ToolCall> calls, ExecutorService executor, Runner runner, ReceiptSink sink) {
        if (executor == null || runner == null) throw new NullPointerException("executor/runner");
        final List<ToolCall> input = calls == null ? Collections.<ToolCall>emptyList() : new ArrayList<ToolCall>(calls);
        SlotPlan[] plans = planSlots(input, this.options);
        BatchHandle handle = new BatchHandle(input, this.options, executor, runner, sink, plans);
        synchronized (handle.lock) {
            handle.pumpAndCommitLocked();
        }
        return handle;
    }

    /** 供 AgentLoop 现有 inFlight / Future 收割循环接入的入口：返回原槽位顺序的 Future。 */
    public List<Future<ToolResult>> submitFutures(List<ToolCall> calls, ExecutorService executor,
                                                  Runner runner, ReceiptSink sink) {
        return submit(calls, executor, runner, sink).futures();
    }

    /** 冲突关系（对称）：读-读不冲突；写-写恒冲突；写-读在路径重叠或范围未知（或关闭路径感知）时冲突。 */
    private static boolean conflicts(SlotPlan a, SlotPlan b, boolean pathAwareWrites) {
        if (a.readOnly && b.readOnly) return false;
        if (!a.readOnly && !b.readOnly) return true;
        SlotPlan write = a.readOnly ? b : a;
        SlotPlan read = a.readOnly ? a : b;
        if (!pathAwareWrites || !write.knownTargets || !read.knownTargets) return true;
        return pathsOverlap(write.targets, read.targets);
    }

    private static SlotPlan[] planSlots(List<ToolCall> calls, Options options) {
        SlotPlan[] plans = new SlotPlan[calls.size()];
        for (int i = 0; i < calls.size(); i++) {
            plans[i] = classify(calls.get(i), options);
            for (int j = 0; j < i; j++)
                if (conflicts(plans[i], plans[j], options.pathAwareWrites)) plans[i].predecessors.add(j);
        }
        return plans;
    }

    /** 公开只读视图：返回每个槽位需要等待的先驱槽位下标（无环，严格指向更小下标）。 */
    public List<List<Integer>> planPredecessors(List<ToolCall> calls) {
        SlotPlan[] plans = planSlots(calls == null ? Collections.<ToolCall>emptyList() : calls, options);
        List<List<Integer>> out = new ArrayList<List<Integer>>();
        for (SlotPlan p : plans) out.add(Collections.unmodifiableList(new ArrayList<Integer>(p.predecessors)));
        return out;
    }

    private static SlotPlan classify(ToolCall call, Options options) {
        SlotPlan p = new SlotPlan();
        if (call == null) { p.readOnly = false; p.knownTargets = false; return p; }
        JsonObject args = new JsonObject();
        try {
            if (call.arguments != null && !call.arguments.trim().isEmpty())
                args = JsonParser.parseString(call.arguments).getAsJsonObject();
        } catch (RuntimeException malformed) {
            p.readOnly = false; p.knownTargets = false; return p;
        }
        boolean readOnly = ToolResourceScope.parallelReadOnly(call.name, args);
        if (!readOnly && options.registry != null && call.name != null) {
            try {
                Tool tool = options.registry.get(call.name);
                readOnly = tool != null && tool.isEnabled() && tool.isReadOnly(args) && tool.isConcurrencySafe(args);
            } catch (RuntimeException unsafe) { readOnly = false; }
        }
        p.readOnly = readOnly;
        try {
            if (options.workspace != null) {
                ToolResourceScope scope = ToolResourceScope.resolve(call.name, args, options.workspace);
                if (scope.known) {
                    p.knownTargets = true;
                    p.targets.addAll(scope.paths);
                } else if (readOnly && args.has("path") && args.get("path").isJsonPrimitive()
                        && !args.getAsJsonPrimitive("path").getAsString().trim().isEmpty()) {
                    Path path = PathsGuard.resolve(options.workspace.cwd().toString(),
                            args.getAsJsonPrimitive("path").getAsString()).toAbsolutePath().normalize();
                    p.knownTargets = true;
                    p.targets.add(path);
                } else if (readOnly && ("Glob".equals(call.name) || "Grep".equals(call.name))) {
                    // 未指定 path 的目录检索覆盖整个工作区，与任何工作区内写入重叠。
                    Path root = options.workspace.cwd().toAbsolutePath().normalize();
                    p.knownTargets = true;
                    p.targets.add(root);
                }
            }
        } catch (RuntimeException unknownTarget) { p.knownTargets = false; }
        return p;
    }

    private static boolean pathsOverlap(List<Path> a, List<Path> b) {
        for (Path x : a) for (Path y : b) {
            Path nx = x.toAbsolutePath().normalize(), ny = y.toAbsolutePath().normalize();
            if (nx.startsWith(ny) || ny.startsWith(nx)) return true;
            String sx = nx.toString(), sy = ny.toString();
            if (sx.equalsIgnoreCase(sy)
                    || sx.toLowerCase(java.util.Locale.ROOT).startsWith(sy.toLowerCase(java.util.Locale.ROOT) + java.io.File.separator)
                    || sy.toLowerCase(java.util.Locale.ROOT).startsWith(sx.toLowerCase(java.util.Locale.ROOT) + java.io.File.separator))
                return true;
        }
        return false;
    }
}
