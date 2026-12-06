package com.minion.core.tools;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Windows Job Object lifetime management; available on Windows 7 and later, with no external command dependency. */
final class WindowsJobObjects {
    private static final int JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000;
    private static final int JobObjectBasicAccountingInformation = 1;
    private static final int JobObjectExtendedLimitInformation = 9;
    private static final Map<Process, Pointer> JOBS = new IdentityHashMap<Process, Pointer>();

    private WindowsJobObjects() { }

    interface Kernel32 extends StdCallLibrary {
        Pointer CreateJobObjectW(Pointer attributes, WString name);
        boolean SetInformationJobObject(Pointer job, int informationClass, Pointer information, int informationLength);
        boolean QueryInformationJobObject(Pointer job, int informationClass, Pointer information,
                                          int informationLength, Pointer returnLength);
        boolean AssignProcessToJobObject(Pointer job, Pointer process);
        boolean TerminateJobObject(Pointer job, int exitCode);
        boolean CloseHandle(Pointer handle);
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
            boolean duplicate = false;
            synchronized (JOBS) {
                if (JOBS.containsKey(process)) duplicate = true;
                else JOBS.put(process, job);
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

    /** Close after normal exit. KILL_ON_JOB_CLOSE also reaps descendants that outlived the root shell. */
    static void release(Process process) {
        Pointer job = detach(process);
        if (job != null) close(job);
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

    private static Pointer detach(Process process) {
        synchronized (JOBS) { return JOBS.remove(process); }
    }

    private static void close(Pointer job) {
        try { Api.INSTANCE.CloseHandle(job); } catch (Exception | LinkageError ignored) { }
    }

    private static Pointer processHandle(Process process) {
        try {
            java.lang.reflect.Field field = process.getClass().getDeclaredField("handle");
            field.setAccessible(true);
            long handle = field.getLong(process);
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
}
