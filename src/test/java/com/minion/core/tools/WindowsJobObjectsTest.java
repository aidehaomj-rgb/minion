package com.minion.core.tools;

import org.junit.Assume;
import org.junit.Test;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class WindowsJobObjectsTest {
    @Test public void nativeJobTracksGrandchildrenAndTerminateClosesTheWholeJob() throws Exception {
        Assume.assumeTrue(isWindows());
        Process process = new ProcessBuilder("cmd.exe", "/d", "/s", "/c",
                "start \"\" /b ping.exe -n 30 127.0.0.1 >nul & ping.exe -n 30 127.0.0.1 >nul")
                .redirectErrorStream(true).start();
        try {
            boolean tracked = ProcessCleanup.track(process);
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", tracked);
            assertTrue(ProcessCleanup.isTracked(process));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (ProcessCleanup.activeProcessCount(process) < 2 && System.nanoTime() < deadline)
                Thread.sleep(50);
            assertTrue("根 cmd 与原生 ping 孙进程都应进入同一 Job",
                    ProcessCleanup.activeProcessCount(process) >= 2);
            ProcessCleanup.terminate(process);
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            assertFalse(ProcessCleanup.isTracked(process));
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

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
