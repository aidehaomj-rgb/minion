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
import java.util.LinkedHashSet;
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
        synchronized (JOBS) { if (JOBS.containsKey(process)) return true; }
        Pointer job = null;
        try {
            Pointer handle = processHandle(process);
            if (handle == null) return false;
            job = Api.INSTANCE.CreateJobObjectW(null, null);
            if (job == null) return false;
            ExtendedLimitInformation info = new ExtendedLimitInformation();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            info.write();
            if (!Api.INSTANCE.SetInformationJobObject(job, JobObjectExtendedLimitInformation,
                    info.getPointer(), info.size())) {
                Api.INSTANCE.CloseHandle(job);
                return false;
            }
            // A parent CI/terminal Job may explicitly forbid nested Jobs. In that case retain the
            // existing process-group/taskkill fallback instead of pretending that tracking succeeded.
            if (!Api.INSTANCE.AssignProcessToJobObject(job, handle)) {
                Api.INSTANCE.CloseHandle(job);
                return false;
            }
            boolean duplicate;
            synchronized (JOBS) {
                duplicate = JOBS.containsKey(process);
                if (!duplicate) {
                    JOBS.put(process, job);
                    // Under the JOBS lock, so terminate/release cannot close this handle meanwhile.
                    adoptDescendants(job, handle);
                }
            }
            if (duplicate) close(job);
            return true;
        } catch (Exception | LinkageError unavailable) {
            if (job != null) try { Api.INSTANCE.CloseHandle(job); } catch (Exception | LinkageError ignored) { }
            return false;
        }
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
            return descendants(pid, created);
        } catch (Exception | LinkageError unavailable) { return Collections.<Integer>emptySet(); }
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
    private static void adoptDescendants(Pointer job, Pointer rootHandle) {
        try {
            Long rootCreated = creationTime(rootHandle);
            int rootPid = Api.INSTANCE.GetProcessId(rootHandle);
            if (rootCreated == null || rootPid <= 0) return;
            for (int round = 0; round < MAX_ADOPT_ROUNDS; round++) {
                int assigned = 0;
                for (Integer pid : descendants(rootPid, rootCreated)) {
                    Pointer member = Api.INSTANCE.OpenProcess(
                            PROCESS_SET_QUOTA | PROCESS_TERMINATE | PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
                    if (member == null) continue;   // already gone, or not ours to open
                    try {
                        IntByReference memberAlready = new IntByReference();
                        if (Api.INSTANCE.IsProcessInJob(member, job, memberAlready) && memberAlready.getValue() != 0)
                            continue;
                        if (Api.INSTANCE.AssignProcessToJobObject(job, member)) assigned++;
                    } finally { close(member); }
                }
                if (assigned == 0) break;
            }
        } catch (Exception | LinkageError bestEffort) { /* adoption is best effort; the root itself is tracked */ }
    }

    /**
     * Processes whose parent chain leads to rootPid. Every link requires the child to be no older than its
     * parent: a parent pid that Windows handed out again would otherwise pull in an unrelated older process.
     */
    private static Set<Integer> descendants(int rootPid, long rootCreated) {
        Set<Integer> out = new LinkedHashSet<Integer>();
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
                                int parentPid, long parentCreated, Set<Integer> out) {
        List<Integer> kids = children.get(parentPid);
        if (kids == null) return;
        for (Integer pid : kids) {
            if (pid == null || pid == parentPid || out.contains(pid)) continue;
            Long created = creationTime(pid);
            if (created == null || created < parentCreated) continue;
            out.add(pid);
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

    private static Long creationTime(int pid) {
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
        synchronized (JOBS) { return JOBS.remove(process); }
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
