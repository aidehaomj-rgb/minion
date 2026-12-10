package com.minion.core.tools;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Windows Job Object lifetime management; available on Windows 7 and later, with no external command dependency. */
final class WindowsJobObjects {
    private static final int JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000;
    private static final int JobObjectBasicAccountingInformation = 1;
    private static final int JobObjectExtendedLimitInformation = 9;
    private static final int TH32CS_SNAPPROCESS = 0x00000002;
    private static final int PROCESS_TERMINATE = 0x0001;
    private static final int PROCESS_SET_QUOTA = 0x0100;
    private static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
    private static final int SYNCHRONIZE = 0x00100000;
    private static final int WAIT_TIMEOUT = 0x102;
    /** Each round takes in whatever an unassigned child spawned meanwhile, so a few rounds always converge. */
    private static final int MAX_ADOPT_ROUNDS = 5;
    private static final Pointer INVALID_HANDLE_VALUE = new Pointer(-1L);
    private static final Map<Process, Pointer> JOBS = new IdentityHashMap<Process, Pointer>();
    /** 正在收养子孙的根进程（收养期间不占着 JOBS）：terminate / release 要等它收养完才能关这个 Job 句柄 */
    private static final Set<Process> ADOPTING = Collections.newSetFromMap(new IdentityHashMap<Process, Boolean>());
    /** track() 整段串行（见 track） */
    private static final Object TRACK_LOCK = new Object();
    /** java.lang.ProcessImpl.handle, resolved once; the lookup used to sit inside the assign race window. */
    private static final Field PROCESS_HANDLE = processHandleField();

    private WindowsJobObjects() { }

    interface Kernel32 extends StdCallLibrary {
        Pointer CreateJobObjectW(Pointer attributes, WString name);
        boolean SetInformationJobObject(Pointer job, int informationClass, Pointer information, int informationLength);
        boolean QueryInformationJobObject(Pointer job, int informationClass, Pointer information,
                                          int informationLength, Pointer returnLength);
        boolean AssignProcessToJobObject(Pointer job, Pointer process);
        boolean TerminateJobObject(Pointer job, int exitCode);
        boolean CloseHandle(Pointer handle);
        int GetProcessId(Pointer process);
        boolean GetProcessTimes(Pointer process, FileTime creationTime, FileTime exitTime, FileTime kernelTime, FileTime userTime);
        boolean IsProcessInJob(Pointer process, Pointer job, IntByReference member);
        Pointer OpenProcess(int desiredAccess, boolean inheritHandle, int processId);
        int WaitForSingleObject(Pointer handle, int milliseconds);
        Pointer CreateToolhelp32Snapshot(int flags, int processId);
        boolean Process32FirstW(Pointer snapshot, ProcessEntry32 entry);
        boolean Process32NextW(Pointer snapshot, ProcessEntry32 entry);
    }

    private static final class Api {
        static final Kernel32 INSTANCE = load();
        private static Kernel32 load() {
            NativeLibraryBootstrap.prepare();
            return Native.load("kernel32", Kernel32.class);
        }
    }

    static boolean track(Process process) {
        if (!isWindows() || process == null) return false;
        // 整段串行：同一个进程不会被两个线程各建一个 Job（Win7 一个进程只能属于一个 Job，后到的会白白失败；
        // Win8+ 则走到 register 的“后到”分支）。不同的进程只是收养那一段先后排一下，其余查询不占这把锁
        synchronized (TRACK_LOCK) {
            synchronized (JOBS) { if (JOBS.containsKey(process)) return true; }
            try {
                // 先只把根进程挂进 Job，“关闭即杀”等确认登记时才挂（见 register）
                Pointer job = attach(process);
                if (job == null) return false;
                try { return register(process, job); }
                catch (Exception | LinkageError unavailable) { close(job); return false; }
            } catch (Exception | LinkageError unavailable) {
                return false;
            }
        }
    }

    /** 新建一个 Job 并把根进程挂进去。这个 Job 还没挂 KILL_ON_JOB_CLOSE：关掉它不影响进程。失败返回 null */
    static Pointer attach(Process process) {
        Pointer handle = processHandle(process);
        if (handle == null) return null;
        Pointer job = Api.INSTANCE.CreateJobObjectW(null, null);
        if (job == null) return null;
        // A parent CI/terminal Job may explicitly forbid nested Jobs. In that case retain the
        // existing process-group/taskkill fallback instead of pretending that tracking succeeded.
        if (!Api.INSTANCE.AssignProcessToJobObject(job, handle)) {
            Api.INSTANCE.CloseHandle(job);
            return null;
        }
        return job;
    }

    /**
     * 把根进程已经挂进去的 Job 登记进 JOBS，并收养挂入之前生成的子孙。2026-12-09 审计 P1 #10：
     * <ul>
     * <li>“关闭即杀”在确认登记之后才挂。Win8+ 允许一个进程同时属于多个 Job，两个线程同时 track 同一个进程时，
     *     后到的那个以前会带着 KILL_ON_JOB_CLOSE 直接 close(job)，把活着的根进程杀掉；现在它关掉的 Job 没挂这个标志</li>
     * <li>收养在 JOBS 锁外跑（最多 5 轮全进程快照，每轮都要遍历系统进程表），期间根进程记在 ADOPTING：
     *     terminate / release 等它收养完再关句柄，isTracked / activeProcessCount 这些查询不用陪着等</li>
     * </ul>
     * @return true = 这个进程已被跟踪（不管是本次登记的还是别的线程先登记的）
     */
    static boolean register(Process process, Pointer job) {
        boolean loser;
        synchronized (JOBS) {
            loser = JOBS.containsKey(process);
            if (!loser) {
                if (!killOnJobClose(job)) { close(job); return false; }
                JOBS.put(process, job);
                ADOPTING.add(process);
            }
        }
        if (loser) { close(job); return true; }
        Pointer handle = processHandle(process);
        try { if (handle != null) adoptDescendants(job, handle); }
        finally { synchronized (JOBS) { ADOPTING.remove(process); JOBS.notifyAll(); } }
        return true;
    }

    private static boolean killOnJobClose(Pointer job) {
        ExtendedLimitInformation info = new ExtendedLimitInformation();
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        info.write();
        return Api.INSTANCE.SetInformationJobObject(job, JobObjectExtendedLimitInformation,
                info.getPointer(), info.size());
    }

    /** Terminate the whole Job, including native grandchildren that MSYS ps cannot enumerate. */
    static boolean terminate(Process process) {
        Pointer job = detach(process);
        if (job == null) return false;
        try { Api.INSTANCE.TerminateJobObject(job, 1); }
        catch (Exception | LinkageError ignored) { }
        finally { close(job); }
        return true;
    }

    /**
     * Close after normal exit. KILL_ON_JOB_CLOSE also reaps descendants that outlived the root shell.
     *
     * <p>For a short moment after a process has become signalled the kernel is still finishing that process's
     * exit bookkeeping. Closing the Job handle inside that moment terminates the freshly exited root a second
     * time and rewrites its exit code to 0 (measured 2026-12-08 on Windows 11: about 1% of runs, so a hook's
     * "exit 2 = block" could turn into "pass"). Once the root has exited, let the bookkeeping finish first.
     */
    static void release(Process process) {
        Pointer job = detach(process);
        if (job == null) return;
        if (!process.isAlive()) settle(process);
        close(job);
    }

    /** Minimum pause between "root has exited" and "Job handle closed" (see {@link #release}). */
    static final long EXIT_SETTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(2);
    /** How long to wait for the kernel to record the exit time at most; then the handle is closed regardless. */
    static final long EXIT_SETTLE_LIMIT_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private static void settle(Process process) {
        long start = System.nanoTime();
        Pointer handle = processHandle(process);
        boolean recorded = exitTimeRecorded(handle);
        while (true) {
            long elapsed = System.nanoTime() - start;
            if (elapsed >= EXIT_SETTLE_NANOS && (recorded || elapsed >= EXIT_SETTLE_LIMIT_NANOS)) break;
            Thread.yield();
            if (!recorded) recorded = exitTimeRecorded(handle);
        }
    }

    /** Whether the kernel has recorded the process's exit time yet (no = still finishing). An unknown handle counts as recorded. */
    private static boolean exitTimeRecorded(Pointer process) {
        if (process == null) return true;
        FileTime created = new FileTime(), exited = new FileTime(), kernel = new FileTime(), user = new FileTime();
        if (!Api.INSTANCE.GetProcessTimes(process, created, exited, kernel, user)) return true;
        return exited.dwHighDateTime != 0 || exited.dwLowDateTime != 0;
    }

    static boolean isTracked(Process process) {
        synchronized (JOBS) { return JOBS.containsKey(process); }
    }

    /** Diagnostic/test view: number of processes currently assigned to this Job; -1 = not tracked/unavailable. */
    static int activeProcessCount(Process process) {
        if (!isWindows()) return -1;
        synchronized (JOBS) {
            Pointer job = JOBS.get(process);
            if (job == null) return -1;
            try {
                BasicAccountingInformation info = new BasicAccountingInformation();
                info.write();
                if (!Api.INSTANCE.QueryInformationJobObject(job, JobObjectBasicAccountingInformation,
                        info.getPointer(), info.size(), null)) return -1;
                info.read();
                return info.ActiveProcesses;
            } catch (Exception | LinkageError unavailable) { return -1; }
        }
    }

    /** Diagnostic/test view: pids of the processes below this root right now (empty when unavailable). */
    static Set<Integer> descendantPids(Process process) {
        if (!isWindows() || process == null) return Collections.<Integer>emptySet();
        try {
            Pointer handle = processHandle(process);
            if (handle == null) return Collections.<Integer>emptySet();
            Long created = creationTime(handle);
            int pid = Api.INSTANCE.GetProcessId(handle);
            if (created == null || pid <= 0) return Collections.<Integer>emptySet();
            return descendants(pid, created).keySet();
        } catch (Exception | LinkageError unavailable) { return Collections.<Integer>emptySet(); }
    }

    /** Diagnostic/test view: the Job handle tracking this root; null = not tracked */
    static Pointer jobOf(Process root) {
        synchronized (JOBS) { return JOBS.get(root); }
    }

    /** Diagnostic/test view: the process id; -1 when it cannot be read */
    static int pidOf(Process process) {
        if (process == null) return -1;
        try {
            Pointer handle = processHandle(process);
            return handle == null ? -1 : Api.INSTANCE.GetProcessId(handle);
        } catch (Exception | LinkageError unavailable) { return -1; }
    }

    /** Diagnostic/test view: whether the pid is currently a member of this root's Job. */
    static boolean jobContains(Process root, int pid) {
        if (!isWindows() || root == null) return false;
        Pointer job;
        synchronized (JOBS) { job = JOBS.get(root); }
        if (job == null) return false;
        Pointer member = Api.INSTANCE.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (member == null) return false;
        try {
            IntByReference value = new IntByReference();
            return Api.INSTANCE.IsProcessInJob(member, job, value) && value.getValue() != 0;
        } catch (Exception | LinkageError unavailable) { return false; }
        finally { close(member); }
    }

    /** Diagnostic/test view: whether the process with this pid is still running. */
    static boolean isAlive(int pid) {
        Pointer handle = Api.INSTANCE.OpenProcess(SYNCHRONIZE, false, pid);
        if (handle == null) return false;
        try { return Api.INSTANCE.WaitForSingleObject(handle, 0) == WAIT_TIMEOUT; }
        catch (Exception | LinkageError unavailable) { return false; }
        finally { close(handle); }
    }

    /**
     * The root was already running when it was assigned, so everything it spawned before that moment is
     * outside the Job (the first track() in a JVM spends ~300ms loading JNA, longer than cmd needs to run
     * {@code start}). Assign those now; children born afterwards are inside the Job by inheritance.
     */
    /** 测试用：收养开始时在这里卡一下（模拟全进程快照很慢），默认不做任何事 */
    static volatile java.util.function.Consumer<Process> adoptionPause;

    private static void adoptDescendants(Pointer job, Pointer rootHandle) {
        try {
            java.util.function.Consumer<Process> pause = adoptionPause;
            if (pause != null) pause.accept(null);
            Long rootCreated = creationTime(rootHandle);
            int rootPid = Api.INSTANCE.GetProcessId(rootHandle);
            if (rootCreated == null || rootPid <= 0) return;
            for (int round = 0; round < MAX_ADOPT_ROUNDS; round++) {
                int assigned = 0;
                for (Map.Entry<Integer, Long> listed : descendants(rootPid, rootCreated).entrySet())
                    if (assignIfUnchanged(job, listed.getKey(), listed.getValue())) assigned++;
                if (assigned == 0) break;
            }
        } catch (Exception | LinkageError bestEffort) { /* adoption is best effort; the root itself is tracked */ }
    }

    /**
     * 把 pid 对应的进程挂进 Job，前提是它还是快照列出来的时的那个进程。快照到这里之间 pid 可能已被回收、
     * 又分给了别的进程（2026-12-09 审计 P1 #10）：二次 OpenProcess 之后复核创建时间，对不上就不挂——
     * 挂错了，停止 / 超时的时候会把无关进程一起杀掉。
     */
    static boolean assignIfUnchanged(Pointer job, int pid, long createdWhenListed) {
        Pointer member = Api.INSTANCE.OpenProcess(
                PROCESS_SET_QUOTA | PROCESS_TERMINATE | PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (member == null) return false;   // already gone, or not ours to open
        try {
            Long createdNow = creationTime(member);
            if (createdNow == null || createdNow != createdWhenListed) return false;   // 不是同一个进程
            IntByReference memberAlready = new IntByReference();
            if (Api.INSTANCE.IsProcessInJob(member, job, memberAlready) && memberAlready.getValue() != 0)
                return false;
            return Api.INSTANCE.AssignProcessToJobObject(job, member);
        } catch (Exception | LinkageError unavailable) { return false; }
        finally { close(member); }
    }

    /**
     * Processes whose parent chain leads to rootPid, with each one's creation time as seen while listing.
     * Every link requires the child to be no older than its parent: a parent pid that Windows handed out again
     * would otherwise pull in an unrelated older process.
     */
    private static Map<Integer, Long> descendants(int rootPid, long rootCreated) {
        Map<Integer, Long> out = new LinkedHashMap<Integer, Long>();
        Map<Integer, List<Integer>> children = childIndex();
        if (children == null) return out;
        Deque<long[]> frontier = new ArrayDeque<long[]>();   // {pid, creationTime}
        enqueue(frontier, children, rootPid, rootCreated, out);
        while (!frontier.isEmpty()) {
            long[] node = frontier.poll();
            enqueue(frontier, children, (int) node[0], node[1], out);
        }
        return out;
    }

    private static void enqueue(Deque<long[]> frontier, Map<Integer, List<Integer>> children,
                                int parentPid, long parentCreated, Map<Integer, Long> out) {
        List<Integer> kids = children.get(parentPid);
        if (kids == null) return;
        for (Integer pid : kids) {
            if (pid == null || pid == parentPid || out.containsKey(pid)) continue;
            Long created = creationTime(pid);
            if (created == null || created < parentCreated) continue;
            out.put(pid, created);
            frontier.add(new long[]{pid, created});
        }
    }

    /** parentPid -> child pids, from one Toolhelp snapshot; null when the table cannot be read. */
    private static Map<Integer, List<Integer>> childIndex() {
        Pointer snapshot = Api.INSTANCE.CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
        if (snapshot == null || INVALID_HANDLE_VALUE.equals(snapshot)) return null;
        try {
            Map<Integer, List<Integer>> index = new HashMap<Integer, List<Integer>>();
            ProcessEntry32 entry = new ProcessEntry32();
            entry.dwSize = entry.size();
            if (!Api.INSTANCE.Process32FirstW(snapshot, entry)) return null;
            do {
                if (entry.th32ProcessID > 0 && entry.th32ParentProcessID > 0) {
                    List<Integer> kids = index.get(entry.th32ParentProcessID);
                    if (kids == null) { kids = new ArrayList<Integer>(); index.put(entry.th32ParentProcessID, kids); }
                    kids.add(entry.th32ProcessID);
                }
                entry.dwSize = entry.size();
            } while (Api.INSTANCE.Process32NextW(snapshot, entry));
            return index;
        } catch (Exception | LinkageError unavailable) { return null; }
        finally { close(snapshot); }
    }

    /** Diagnostic/test view: the process's creation time; null when it cannot be read */
    static Long creationTime(int pid) {
        Pointer handle = Api.INSTANCE.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (handle == null) return null;
        try { return creationTime(handle); }
        catch (Exception | LinkageError unavailable) { return null; }
        finally { close(handle); }
    }

    private static Long creationTime(Pointer process) {
        FileTime created = new FileTime(), exited = new FileTime(), kernel = new FileTime(), user = new FileTime();
        if (!Api.INSTANCE.GetProcessTimes(process, created, exited, kernel, user)) return null;
        return ((long) created.dwHighDateTime << 32) | (created.dwLowDateTime & 0xffffffffL);
    }

    private static Pointer detach(Process process) {
        boolean interrupted = false;
        try {
            synchronized (JOBS) {
                // 正在收养：收养还在用这个 Job 句柄，等它收完再关。这段等待不响应中断——
                // 线程带着中断标志进来（回合被停止时的收尾）以前直接 break，把句柄从收养线程脚下拿走关掉（813ac7d 引入）：
                // 轻则收养失败，重则句柄值被系统另作他用，把不相干的进程挂进别的 Job（2026-12-10 复核）。
                // 收养自己有轮数上限（最多 5 轮全进程快照），等得到头
                while (ADOPTING.contains(process)) {
                    try { JOBS.wait(1000); }
                    catch (InterruptedException waiting) { interrupted = true; }
                }
                return JOBS.remove(process);
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void close(Pointer job) {
        try { Api.INSTANCE.CloseHandle(job); } catch (Exception | LinkageError ignored) { }
    }

    private static Field processHandleField() {
        try {
            Field field = Class.forName("java.lang.ProcessImpl").getDeclaredField("handle");
            field.setAccessible(true);
            return field;
        } catch (Exception unavailable) { return null; }
    }

    private static Pointer processHandle(Process process) {
        try {
            if (PROCESS_HANDLE == null) return null;
            long handle = PROCESS_HANDLE.getLong(process);
            return handle == 0 ? null : new Pointer(handle);
        } catch (Exception unavailable) { return null; }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    public static class BasicLimitInformation extends Structure {
        public long PerProcessUserTimeLimit;
        public long PerJobUserTimeLimit;
        public int LimitFlags;
        public Pointer MinimumWorkingSetSize;
        public Pointer MaximumWorkingSetSize;
        public int ActiveProcessLimit;
        public Pointer Affinity;
        public int PriorityClass;
        public int SchedulingClass;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("PerProcessUserTimeLimit", "PerJobUserTimeLimit", "LimitFlags",
                    "MinimumWorkingSetSize", "MaximumWorkingSetSize", "ActiveProcessLimit", "Affinity",
                    "PriorityClass", "SchedulingClass");
        }
    }

    public static class IoCounters extends Structure {
        public long ReadOperationCount;
        public long WriteOperationCount;
        public long OtherOperationCount;
        public long ReadTransferCount;
        public long WriteTransferCount;
        public long OtherTransferCount;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
                    "ReadTransferCount", "WriteTransferCount", "OtherTransferCount");
        }
    }

    public static class ExtendedLimitInformation extends Structure {
        public BasicLimitInformation BasicLimitInformation = new BasicLimitInformation();
        public IoCounters IoInfo = new IoCounters();
        public Pointer ProcessMemoryLimit;
        public Pointer JobMemoryLimit;
        public Pointer PeakProcessMemoryUsed;
        public Pointer PeakJobMemoryUsed;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("BasicLimitInformation", "IoInfo", "ProcessMemoryLimit", "JobMemoryLimit",
                    "PeakProcessMemoryUsed", "PeakJobMemoryUsed");
        }
    }

    public static class BasicAccountingInformation extends Structure {
        public long TotalUserTime;
        public long TotalKernelTime;
        public long ThisPeriodTotalUserTime;
        public long ThisPeriodTotalKernelTime;
        public int TotalPageFaultCount;
        public int TotalProcesses;
        public int ActiveProcesses;
        public int TotalTerminatedProcesses;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("TotalUserTime", "TotalKernelTime", "ThisPeriodTotalUserTime",
                    "ThisPeriodTotalKernelTime", "TotalPageFaultCount", "TotalProcesses",
                    "ActiveProcesses", "TotalTerminatedProcesses");
        }
    }

    public static class FileTime extends Structure {
        public int dwLowDateTime;
        public int dwHighDateTime;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("dwLowDateTime", "dwHighDateTime");
        }
    }

    public static class ProcessEntry32 extends Structure {
        public int dwSize;
        public int cntUsage;
        public int th32ProcessID;
        public Pointer th32DefaultHeapID;   // ULONG_PTR
        public int th32ModuleID;
        public int cntThreads;
        public int th32ParentProcessID;
        public int pcPriClassBase;
        public int dwFlags;
        public char[] szExeFile = new char[260];
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("dwSize", "cntUsage", "th32ProcessID", "th32DefaultHeapID", "th32ModuleID",
                    "cntThreads", "th32ParentProcessID", "pcPriClassBase", "dwFlags", "szExeFile");
        }
    }
}
