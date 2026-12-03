package com.minion.core.tools.search;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class RipgrepProcessGuardTest {

    public static final class SlowProcess {
        public static void main(String[] args) throws Exception {
            long millis = args.length == 0 ? 30_000L : Long.parseLong(args[0]);
            Thread.sleep(millis);
        }
    }

    @Test
    public void timeout_terminatesBlockedProcess() throws Exception {
        RipgrepSidecar.Guard guard = start(200L);
        try {
            assertTrue("超时后进程必须被终止", guard.process().waitFor(5, TimeUnit.SECONDS));
            assertTrue(guard.timedOut());
            assertFalse(guard.cancelled());
            try {
                guard.throwIfAborted();
                fail("超时必须抛出 IOException");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("超过"));
            }
        } finally {
            guard.close();
        }
    }

    @Test
    public void interrupt_terminatesBlockedProcessAndPreservesFlag() throws Exception {
        RipgrepSidecar.Guard guard = start(30_000L);
        Thread.currentThread().interrupt();
        try {
            assertTrue("中断后必须标记取消", waitFor(() -> guard.cancelled(), 5_000L));
            assertTrue("中断后必须实际终止子进程",
                    waitFor(() -> !guard.process().isAlive(), 5_000L));
            try {
                guard.throwIfAborted();
                fail("取消必须抛出 InterruptedException");
            } catch (InterruptedException expected) {
                assertTrue(Thread.currentThread().isInterrupted());
            }
        } finally {
            Thread.interrupted();
            guard.close();
        }
    }

    /** 2026-12-03 补回归：项目搜索连续输入时新搜索替换旧搜索——被替换的守卫要立刻关掉它的进程（竞态：
     *  以前 getAndSet 与 close 之间有窗口，旧 rg 可能留到超时），最新那次照常跑到自己 close */
    @Test
    public void replacedGuardIsClosedWhileTheLatestKeepsRunning() throws Exception {
        RipgrepSidecar.Guard first = start(30_000L);
        RipgrepSidecar.Guard second = start(30_000L);
        java.util.concurrent.atomic.AtomicReference<RipgrepSidecar.Guard> current =
                new java.util.concurrent.atomic.AtomicReference<RipgrepSidecar.Guard>(first);
        RipgrepSidecar.Guard replaced = current.getAndSet(second);   // ProjectSearchDialog 的替换序列
        if (replaced != null && replaced != second) replaced.close();
        assertTrue("被替换的守卫关闭后旧进程必须终止", waitFor(() -> !first.process().isAlive(), 5_000L));
        assertTrue("最新那次不受影响", second.process().isAlive());
        assertTrue(current.get() == second);
        second.close();
        assertTrue(waitFor(() -> !second.process().isAlive(), 5_000L));
    }

    private static RipgrepSidecar.Guard start(long timeoutMs) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path java = Paths.get(System.getProperty("java.home"), "bin",
                windows ? "java.exe" : "java");
        return RipgrepSidecar.startGuarded(new ProcessBuilder(
                java.toString(), "-cp", System.getProperty("java.class.path"),
                SlowProcess.class.getName(), "30000"), "Grep", timeoutMs);
    }

    private static boolean waitFor(Check check, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (check.ok()) return true;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        return check.ok();
    }

    private interface Check {
        boolean ok() throws Exception;
    }
}
