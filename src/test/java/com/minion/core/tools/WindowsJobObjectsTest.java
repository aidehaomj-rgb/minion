package com.minion.core.tools;

import org.junit.Assume;
import org.junit.Test;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class WindowsJobObjectsTest {
    /** 根 cmd + start /b 的后台 ping + & 之后的另一个 ping：两个原生孙进程 */
    private static final String[] GRANDCHILDREN = {"cmd.exe", "/d", "/s", "/c",
            "start \"\" /b ping.exe -n 30 127.0.0.1 >nul & ping.exe -n 30 127.0.0.1 >nul"};

    @Test public void nativeJobTracksGrandchildrenAndTerminateClosesTheWholeJob() throws Exception {
        Assume.assumeTrue(isWindows());
        Process process = startGrandchildren();
        try {
            boolean tracked = ProcessCleanup.track(process);
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", tracked);
            assertTrue(ProcessCleanup.isTracked(process));
            Set<Integer> family = awaitDescendants(process, 2);
            assertTrue("根 cmd 与原生 ping 孙进程都应进入同一 Job",
                    ProcessCleanup.activeProcessCount(process) >= 2);
            assertAllInJob(process, family);
            terminateClosesWholeJob(process, family);
        } finally {
            ProcessCleanup.terminate(process);
            process.destroyForcibly();
        }
    }

    @Test public void trackingAdoptsDescendantsSpawnedBeforeAssignment() throws Exception {
        Assume.assumeTrue(isWindows());
        Process process = startGrandchildren();
        try {
            // 竞态回归：子孙进程先于 track() 生成。JVM 里第一次 track() 要加载 JNA（约 300ms），
            // 或调用方较晚才跟踪——根进程这段时间里拉起的进程都不在 Job 里，停止/超时杀不掉
            Set<Integer> early = awaitDescendants(process, 2);
            assertEquals("跟踪前不应有 Job", -1, ProcessCleanup.activeProcessCount(process));
            boolean tracked = ProcessCleanup.track(process);
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", tracked);
            assertAllInJob(process, early);
            terminateClosesWholeJob(process, early);
        } finally {
            ProcessCleanup.terminate(process);
            process.destroyForcibly();
        }
    }

    @Test public void normalExitReleasesTheNativeHandle() throws Exception {
        Assume.assumeTrue(isWindows());
        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "exit 0").start();
        boolean tracked = ProcessCleanup.track(process);
        Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", tracked);
        assertTrue(process.waitFor(5, TimeUnit.SECONDS));
        ProcessCleanup.release(process);
        assertFalse(ProcessCleanup.isTracked(process));
    }

    private static Process startGrandchildren() throws Exception {
        return new ProcessBuilder(GRANDCHILDREN).redirectErrorStream(true).start();
    }

    /** 等根进程下面出现至少 min 个子孙进程（最多 5 秒），返回当时的清单 */
    private static Set<Integer> awaitDescendants(Process root, int min) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Set<Integer> family = WindowsJobObjects.descendantPids(root);
        while (family.size() < min && System.nanoTime() < deadline) {
            Thread.sleep(50);
            family = WindowsJobObjects.descendantPids(root);
        }
        assertTrue("5 秒内应出现至少 " + min + " 个子孙进程，实际 " + family.size(), family.size() >= min);
        return family;
    }

    private static void assertAllInJob(Process root, Set<Integer> family) {
        for (Integer pid : family)
            assertTrue("子孙进程 " + pid + " 应在根进程的 Job 里", WindowsJobObjects.jobContains(root, pid));
    }

    private static void terminateClosesWholeJob(Process root, Set<Integer> family) throws Exception {
        ProcessCleanup.terminate(root);
        assertTrue(root.waitFor(5, TimeUnit.SECONDS));
        assertFalse(ProcessCleanup.isTracked(root));
        Set<Integer> alive = new java.util.LinkedHashSet<Integer>(family);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!alive.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50);
            alive.clear();
            for (Integer pid : family) if (WindowsJobObjects.isAlive(pid)) alive.add(pid);
        }
        assertTrue("Job 内的子孙进程应随 Job 一起结束，仍在运行: " + alive, alive.isEmpty());
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
