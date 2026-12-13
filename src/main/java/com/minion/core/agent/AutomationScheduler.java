package com.minion.core.agent;

import com.minion.core.diagnostics.DiagnosticLog;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * 自动化调度器（WP14 §7.2–7.4）：决定什么时候去动账本（{@link LocalJobs}），把认领到的运行交给宿主（{@link Dispatcher}），
 * 再把宿主的回执显式地结算回账本。
 *
 * <p>一个会话的账本同一时刻只有一个调度者：装配时在账本目录里锁住 {@code scheduler.lock}。锁在别的进程手里时这里只是旁观者——
 * 不认领、不改账本，只把磁盘上的变化读进来给界面看。锁的持有者一退出锁就自动释放，旁观者在下一拍拿到锁、重新读盘、对账，接着调度。
 *
 * <p>唤醒：{@link #requestTick()} 不阻塞。正在跑的那一拍没结束时再来的唤醒只记一个「还要再看一眼」，那一拍结束时补跑一次，
 * 所以同一时刻只有一拍在跑，也不会丢唤醒。到点的任务由闹钟在「下一次要醒的时刻」叫醒；宿主每 10 秒的 {@link #poll()} 只是兜底
 * （Cron、文件监听、时钟），顺带给进行中的运行记心跳。
 *
 * <p>结算靠宿主的显式回执（{@link #hostAccepted} / {@link #hostStarted} / {@link #hostFinished}），不猜「上一轮成没成功」。
 * 自动重试只用在宿主明确回绝、确认还没交给 Agent 执行的瞬时派发故障上（{@link AutomationRetry}）；别的失败、取消、崩溃一律不自动重放。
 */
public final class AutomationScheduler implements Closeable {
    /** 账本目录里的锁文件；只是个空文件，靠操作系统的文件锁 */
    static final String LOCK_NAME = "scheduler.lock";
    private static final String READ_ONLY = "另一个 Minion 正在调度这个对话的自动化，这里只读；要改请到那个窗口里改";

    /** 宿主适配层：把认领到的运行交给既有的串行会话执行（界面上的会话派发器、SDK 等） */
    public interface Dispatcher {
        /** 宿主是不是空着（用户没有正在用这个对话）。不空就不认领定时运行，等它空下来 */
        boolean hostIdle();
        /** 当前模型配置的指纹；和任务上的对不上，认领时由账本按「模型配置已改变」停用 */
        String fingerprint();
        /** 把认领到的运行交给宿主的串行队列。接下了（包括排在用户的回合后面）返回 null，之后用宿主回执报告进展；
         *  当场接不下来时返回 {@link Rejection}——只有确认没接下才能回绝：回绝之后调度器会重试或结算，接下了再回绝就会双跑。
         *  抛异常不算回绝：调度器按「无法确认」处理，不重试、等人工核对 */
        Rejection dispatch(LocalJobs.Job job, AutomationRun run);
        /** 用户停止这次运行：只撤掉 / 中断这一条运行对应的那一轮，不碰用户自己的回合。还没交给宿主的运行不会走到这里 */
        void stop(String runId);
    }

    /** 宿主确认没有接下这次运行：失败分类（{@link AutomationRun} 的 failureKind）和一句摘要 */
    public static final class Rejection {
        public final String kind, summary;

        public Rejection(String kind, String summary) { this.kind = kind; this.summary = summary; }

        public static Rejection transiently(String summary) { return new Rejection(AutomationRun.TRANSIENT_DISPATCH, summary); }

        public static Rejection permanently(String summary) { return new Rejection(AutomationRun.PERMANENT_DEFINITION, summary); }
    }

    /** 闹钟：到「下一次要醒的时刻」叫醒调度器。生产环境是单线程定时器（{@link #timerAlarm()}）；测试里换成记录用的假闹钟 */
    public interface Alarm {
        /** 换成新的唤醒时刻（取代上一次设的）。delayMillis 可以是 0 */
        void set(long delayMillis, Runnable wake);

        /** 不再需要闹钟（调度器关闭） */
        default void close() { }
    }

    private final LocalJobs ledger;
    private final Path lockPath;
    private final LongSupplier clock;
    private final Executor worker;
    private final Alarm alarm;
    private volatile Dispatcher dispatcher;
    private final AtomicBoolean ticking = new AtomicBoolean();
    private volatile boolean wakePending, closed;
    private volatile FileChannel channel;
    private volatile FileLock lock;
    /** 已经交给宿主的那一条运行：认领之后只交一次 */
    private volatile String handedOver;
    /** 闹钟最近一次设的时刻（绝对时间）；没设过、或者换了账本就是 -1 */
    private volatile long wakeAt = -1;

    /**
     * @param worker 跑每一拍的单线程执行器（生产环境用宿主现成的那个定时线程）
     * @param alarm 到点唤醒用的闹钟
     */
    public AutomationScheduler(LocalJobs ledger, LongSupplier clock, Executor worker, Alarm alarm) {
        this.ledger = ledger;this.clock = clock;this.worker = worker;this.alarm = alarm;
        lockPath = ledger.directory().resolve(LOCK_NAME);
        // 装上调度器之后，账本只归拿着锁的那个进程写；还没 start 之前照旧（谁都能用，比如单独开的命令行）
        ledger.ownership(() -> dispatcher == null || owned());
    }

    /** 生产环境的闹钟：自己的守护线程，同一时刻只留最近设的那一个唤醒 */
    public static Alarm timerAlarm() {
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "automation-alarm");thread.setDaemon(true);return thread;
        });
        return new Alarm() {
            private volatile ScheduledFuture<?> pending;

            @Override public synchronized void set(long delayMillis, Runnable wake) {
                if (pending != null) pending.cancel(false);
                pending = timer.schedule(wake, delayMillis, TimeUnit.MILLISECONDS);
            }

            @Override public synchronized void close() { timer.shutdownNow(); }
        };
    }

    /** 装上宿主并开始调度（拿锁、看第一眼） */
    public void start(Dispatcher host) {
        if (host == null) throw new IllegalArgumentException("宿主不能为空");
        dispatcher = host;
        requestTick();
    }

    /** 是不是由本进程调度这份账本 */
    public boolean ownsScheduling() { return owned(); }

    /** 这个调度器给账本的实例号；宿主回执原样带回来 */
    private long now() { return clock.getAsLong(); }
    public String ownerEpoch() { return ledger.ownerEpoch(); }

    /** 有事发生了：到点、立即运行、定义改了、一次运行结束、宿主空下来了。不阻塞，也不保证立刻跑 */
    public void requestTick() {
        if (closed) return;
        wakePending = true;
        if (!ticking.compareAndSet(false, true)) return;       // 有一拍在跑：它结束时会补看一眼
        try { worker.execute(this::drain); }
        catch (RuntimeException unavailable) { ticking.set(false); }   // 执行器已经关了：无处可跑
    }

    /** 宿主每 10 秒调一次的兜底：给进行中的运行记心跳，然后看一眼（Cron、文件监听、时钟）；旁观者顺便把磁盘上的变化读进来 */
    public void poll() {
        if (closed) return;
        try {
            if (!owned()) ledger.refresh();
            LocalJobs.Job active = ledger.activeJob();
            if (active != null) ledger.heartbeat(active.activeRunId, ledger.ownerEpoch(), now());
        } catch (IOException | RuntimeException problem) { warn("poll-failed", problem); }
        requestTick();
    }

    /**
     * 用户点「立即运行」（WP14 §7.6）：认领一次手动运行，马上唤醒调度器。「立即」是立即唤醒，不是抢占——它排在宿主的串行队列里，
     * 不改正常的下一次触发。这项任务有运行没结束、任务已停用、模型配置变了，都在这里直接报出来，不假成功。
     *
     * @return 认领下来的那次运行（派发结果随后由宿主回执决定）
     */
    public AutomationRun runNow(String jobId) throws IOException {
        if (closed || dispatcher == null) throw new IllegalStateException("自动化调度没有启动");
        if (!ensureOwnership()) throw new IllegalStateException(READ_ONLY);
        ledger.claimManual(jobId, now(), dispatcher.fingerprint());
        AutomationRun run = ledger.activeRun(jobId);
        requestTick();
        return run;
    }

    /**
     * 用户点「停止当前运行」（WP14 §7.6 第 7 条）：只针对这项任务正在进行的那一条。后续不再执行，已经交给宿主的那一轮由宿主去撤 / 去停，
     * 迟到的完成回执盖不掉「已取消」。取消当前运行和暂停定义是两件事：定义还开着，下一次到点照常。
     *
     * @return 被取消的那条运行；这项任务没有进行中的运行时为 null
     */
    public AutomationRun cancel(String jobId, String reason) throws IOException {
        Dispatcher host = dispatcher;
        if (closed || host == null) throw new IllegalStateException("自动化调度没有启动");
        if (!ensureOwnership()) throw new IllegalStateException(READ_ONLY);
        AutomationRun active = ledger.activeRun(jobId);
        if (active == null) return null;
        AutomationRun cancelled = ledger.cancel(active.runId, ledger.ownerEpoch(), reason, now());
        if (cancelled == null) return null;
        handedOver = null;
        if (AutomationRun.ADMITTED.equals(active.dispatchState)) host.stop(active.runId);   // 交给宿主了的：排队中的撤掉，跑着的停下
        requestTick();
        return cancelled;
    }

    // ==================== 宿主回执（带着本实例的 ownerEpoch 交给账本；对不上账本不认，也不写盘） ====================

    /** 宿主把这次运行排进了串行队列。返回 false = 这次运行已经不是等着派发的那一条（比如中间被取消了）：不许执行 */
    public boolean hostAccepted(String runId) throws IOException {
        return ledger.dispatchAccepted(runId, ledger.ownerEpoch(), now());
    }

    /** 这次运行真正开始执行。返回 false = 不许执行（已取消、没认领过、不是这个实例的） */
    public boolean hostStarted(String runId) throws IOException {
        return ledger.runStarted(runId, ledger.ownerEpoch(), now());
    }

    /**
     * 这次运行结束（WP14 §7.3 第 3 步）。
     *
     * @param state         completed / failed / cancelled / unknown
     * @param failureKind   失败分类；完成时为 null
     * @param resultRef     结果引用（这一轮的出口记录），不是正文
     * @return 这张回执有没有被采纳；采纳了就马上看一眼，下一项可以立刻派
     */
    public boolean hostFinished(String runId, String state, String failureKind, String errorSummary, String resultRef) throws IOException {
        boolean taken = ledger.onRunFinished(runId, ledger.ownerEpoch(), state, failureKind, errorSummary, resultRef, now());
        if (taken) { handedOver = null;requestTick(); }
        return taken;
    }

    public boolean hostCompleted(String runId, String resultRef) throws IOException {
        return hostFinished(runId, AutomationRun.COMPLETED, null, null, resultRef);
    }

    public boolean hostFailed(String runId, String errorSummary, String resultRef) throws IOException {
        return hostFinished(runId, AutomationRun.FAILED, AutomationRun.EXECUTION_FAILED, errorSummary, resultRef);
    }

    public boolean hostUnknown(String runId, String errorSummary) throws IOException {
        return hostFinished(runId, AutomationRun.UNKNOWN, AutomationRun.UNCONFIRMED, errorSummary, null);
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        // 正常退出：还没交给执行的那些运行不留着（留着下次启动会被当成崩溃残留）；已经在跑的不伪报结果，下次启动照「状态未知」处理
        try {
            if (owned()) releaseUnstarted();
        } catch (IOException | RuntimeException problem) { warn("close-failed", problem); }
        releaseLock();
        alarm.close();
    }

    // ==================== 每一拍 ====================

    private void drain() {
        int rounds = 0;
        try {
            do {
                wakePending = false;
                try { tick(); }
                catch (IOException | RuntimeException problem) { warn("tick-failed", problem); }
            } while (wakePending && !closed && ++rounds < 200);   // 重入的唤醒并成一拍；真有风暴就留给兜底轮询
        } finally {
            ticking.set(false);
            if (wakePending && !closed) requestTick();
        }
    }

    private void tick() throws IOException {
        if (closed) return;
        Dispatcher host = dispatcher;
        if (host == null || !ensureOwnership()) return;
        long now = now();
        // 1. 等着重试的那一条到点了：同一条运行再交一次（attempt 加一）
        LocalJobs.Job retry = ledger.retryDue(now);
        if (retry != null) { handOver(retry, host);afterTick(now);return; }
        // 2. 已经有一条在进行中：认领之后还没交给宿主的（立即运行、上一拍交出去之前出了岔子）现在交。
        //    等着重试的只能由上面那一步在重试时刻再交；别的都在等宿主的回执
        LocalJobs.Job active = ledger.activeJob();
        if (active != null) {
            AutomationRun run = ledger.activeRun(active.id);
            if (run != null && !AutomationRun.RETRY_WAIT.equals(run.dispatchState) && !run.runId.equals(handedOver)) handOver(active, host);
            afterTick(now);return;
        }
        // 3. 到期的定时运行：宿主空着才认领（用户正在用这个对话就不打扰）
        LocalJobs.Job due = ledger.claimDue(now, host.hostIdle(), host.fingerprint());
        if (due != null) handOver(due, host);
        afterTick(now);
    }

    /** 认领已经在盘上了，这里才把任务交给宿主；宿主的回绝按分类回给账本 */
    private void handOver(LocalJobs.Job job, Dispatcher host) throws IOException {
        AutomationRun run = ledger.activeRun(job.id);
        if (run == null) return;
        handedOver = run.runId;              // 先记下：宿主那边可能同步回报、重入 requestTick，同一条不能交两次
        Rejection rejection;
        try { rejection = host.dispatch(job, run); }
        catch (RuntimeException trouble) {              // 适配层自己的 IO 失败要包成运行时异常抛出来，这里才看得到
            // 抛异常不等于回绝：它可能已经排进队列了。不能重试（会双跑），也不能当成功——记「无法确认」，停下来等人工核对
            warn("dispatch-unconfirmed", trouble);
            handedOver = null;
            ledger.onRunFinished(run.runId, ledger.ownerEpoch(), AutomationRun.UNKNOWN, AutomationRun.UNCONFIRMED,
                    "宿主派发时出错，无法确认它有没有接下这次运行：" + brief(trouble), null, now());
            return;
        }
        if (rejection == null) return;
        handedOver = null;
        ledger.dispatchRejected(run.runId, ledger.ownerEpoch(), rejection.kind, rejection.summary, now());
    }

    /** 看完之后定下一次醒来的时刻：等重试的、下一次触发，取最早的。没什么可等的就靠兜底轮询；同一个时刻不重复设闹钟 */
    private void afterTick(long now) throws IOException {
        long wake = ledger.nextWakeupMillis(now);
        if (wake >= 0 && wake != wakeAt) { wakeAt = wake;alarm.set(Math.max(0, wake - now), this::requestTick); }
    }

    /** 退出时把还没交给执行的那一条运行记成「没执行」 */
    private void releaseUnstarted() throws IOException {
        LocalJobs.Job active = ledger.activeJob();
        if (active == null) return;
        AutomationRun run = null;if (active.runs == null) return;
        for (AutomationRun candidate : active.runs) if (candidate != null && active.activeRunId.equals(candidate.runId)) run = candidate;
        if (run == null || run.terminal()) return;
        if (AutomationRun.RUNNING.equals(run.executionState) || run.startedAt > 0) return;   // 已经跑起来了：不伪报，留给下次启动对账
        ledger.onRunFinished(run.runId, ledger.ownerEpoch(), AutomationRun.SKIPPED, AutomationRun.ABANDONED,
                "程序退出，这一次没有执行", null, now());
    }

    // ==================== 单一所有者：账本目录里的文件锁 ====================

    /** 是不是由本进程调度这份账本 */
    private boolean owned() { return lock != null && lock.isValid(); }

    /** 是就继续；不是（还没拿过、或者锁随上一个进程退出而空出来了）就试一次。拿不到就是旁观者 */
    private synchronized boolean ensureOwnership() throws IOException {
        if (owned()) return true;
        releaseLock();
        try {
            if (!Files.isDirectory(lockPath.getParent())) Files.createDirectories(lockPath.getParent());
            channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = channel.tryLock();
        } catch (OverlappingFileLockException | IOException takenElsewhere) { lock = null; }
        if (lock == null) return false;
        // 刚拿到锁：内存里的可能是别的进程改之前的样子，重新读盘；读不出来就不调度（原文件未改动）
        handedOver = null;wakeAt = -1;
        try { ledger.reload(); }
        catch (IOException | RuntimeException unreadable) {
            warn("reload-failed", unreadable);
            releaseLock();
        }
        return owned();
    }

    private synchronized void releaseLock() {
        FileLock held = lock;lock = null;
        try { if (held != null) held.release(); }
        catch (IOException problem) { warn("unlock-failed", problem); }
        FileChannel open = channel;channel = null;
        try { if (open != null) open.close(); }
        catch (IOException problem) { warn("unlock-failed", problem); }
    }

    private static void warn(String event, Exception problem) {
        DiagnosticLog.warn("automation-scheduler", event + " problem=" + brief(problem));
    }

    /** 一句能进日志的摘要：异常类名 + 第一行消息，不带堆栈 */
    public static String brief(Throwable problem) {
        if (problem == null) return "";
        String message = String.valueOf(problem.getMessage()).replaceAll("\\s+", " ").trim();
        if (message.length() > 200) message = message.substring(0, 200) + "…";
        return problem.getClass().getSimpleName() + (message.isEmpty() ? "" : ": " + message);
    }
}
