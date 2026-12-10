package com.minion.core.tools;

import com.sun.jna.Pointer;
import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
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

    /**
     * 竞态回归：退出码一可读，JDK 的 waitFor() 就会返回，可这时内核还在给进程收尾。此时关 Job 句柄，KILL_ON_JOB_CLOSE
     * 会把它再终止一次，退出码被改写成 0（2026-12-08 实测：自旋等退出码时 600 次里 594 次被改写；按 HookSystem 的
     * 流程约 1%，hook 的 exit 2 = 阻断就成了放行）。release() 必须等收尾完再关句柄。
     */
    @Test public void releaseRightAfterTheExitCodeAppearsKeepsIt() throws Exception {
        Assume.assumeTrue(isWindows());
        warmUpJobTracking();
        int broken = 0;
        for (int i = 0; i < 40; i++) {
            Process hook = new ProcessBuilder("cmd.exe", "/d", "/c", "echo second-deny 1>&2 & exit /b 2").start();
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", ProcessCleanup.track(hook));
            Thread stdout = drain(hook.getInputStream()), stderr = drain(hook.getErrorStream());
            try (OutputStream stdin = hook.getOutputStream()) {
                stdin.write("{}".getBytes(StandardCharsets.UTF_8));
            } catch (IOException earlyExit) { /* hook 提前退出不写 stdin：按其退出码处理 */ }
            int exitCode = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (true) {
                try { exitCode = hook.exitValue(); break; }   // 一可读就走，不等 waitFor
                catch (IllegalThreadStateException stillRunning) {
                    assertTrue("30 秒内 hook 应退出", System.nanoTime() < deadline);
                }
            }
            ProcessCleanup.release(hook);
            assertTrue(hook.waitFor(30, TimeUnit.SECONDS));
            if (hook.exitValue() != exitCode) broken++;
            stdout.join(5000);
            stderr.join(5000);
        }
        assertEquals("release() 之后退出码被改写了 " + broken + " 次", 0, broken);
    }

    /** release() 先等内核收尾（最短 EXIT_SETTLE_NANOS）再关句柄：这一步不能被省掉 */
    @Test public void releaseWaitsForTheKernelToFinishBeforeClosingTheJob() throws Exception {
        Assume.assumeTrue(isWindows());
        warmUpJobTracking();
        long floor = WindowsJobObjects.EXIT_SETTLE_NANOS - TimeUnit.MILLISECONDS.toNanos(1);
        for (int i = 0; i < 3; i++) {
            Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "exit 0").start();
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", ProcessCleanup.track(process));
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            long started = System.nanoTime();
            ProcessCleanup.release(process);
            long elapsed = System.nanoTime() - started;
            assertTrue("release() 应至少等 " + WindowsJobObjects.EXIT_SETTLE_NANOS / 1000000 + "ms，实际 "
                    + elapsed / 1000000 + "ms", elapsed >= floor);
            assertFalse(ProcessCleanup.isTracked(process));
        }
    }

    /**
     * 审计 P1 #10：同一个进程被两个线程同时 track。Win8+ 允许一个进程同时属于多个 Job，后到的那个以前会带着
     * KILL_ON_JOB_CLOSE 直接 close(job)——把活着的根进程杀掉。现在 track() 整段串行，“后到”分支只剩防御：
     * 直接复现这个交错，确认它关掉的 Job 不影响进程。
     */
    @Test public void theLoserOfAConcurrentTrackDoesNotKillTheRoot() throws Exception {
        Assume.assumeTrue(isWindows());
        warmUpJobTracking();
        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "ping -n 30 127.0.0.1 >nul").start();
        try {
            Pointer first = WindowsJobObjects.attach(process);   // 线程 A：Job 建好、根进程已挂入，还没登记
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", first != null);
            boolean second = ProcessCleanup.track(process);      // 线程 B 抢先完整登记
            Assume.assumeTrue("Win7 一个进程只能属于一个 Job：第二个 Job 挂不进去，走不到“后到”分支", second);
            assertTrue("A 后到：也算跟踪成功", WindowsJobObjects.register(process, first));
            assertTrue(ProcessCleanup.isTracked(process));
            assertTrue("登记的是先到线程 B 的那个 Job", first != WindowsJobObjects.jobOf(process));
            Thread.sleep(300);
            assertTrue("后到的分支把活着的根进程杀掉了", process.isAlive());
        } finally {
            ProcessCleanup.terminate(process);
            process.destroyForcibly();
        }
    }

    /** 四个线程同时 track 同一个进程：每个都成功，进程还在，只登记一个 Job */
    @Test public void concurrentTrackCallsOnOneProcessAllSucceedAndKeepItAlive() throws Exception {
        Assume.assumeTrue(isWindows());
        warmUpJobTracking();
        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "ping -n 30 127.0.0.1 >nul").start();
        try {
            final java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(4);
            final java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger();
            Thread[] threads = new Thread[4];
            for (int i = 0; i < threads.length; i++) {
                threads[i] = new Thread(() -> {
                    try { start.await(5, TimeUnit.SECONDS); }
                    catch (Exception broken) { failures.incrementAndGet(); return; }
                    if (!ProcessCleanup.track(process)) failures.incrementAndGet();
                }, "minion-job-test-track-" + i);
                threads[i].start();
            }
            for (Thread thread : threads) thread.join(15000);
            assertEquals("每个线程都应跟踪成功", 0, failures.get());
            assertTrue(ProcessCleanup.isTracked(process));
            Thread.sleep(300);
            assertTrue("并发 track 把活着的根进程杀掉了", process.isAlive());
        } finally {
            ProcessCleanup.terminate(process);
            process.destroyForcibly();
        }
    }

    /**
     * 2026-12-10 复核（813ac7d 引入）：收养还在用 Job 句柄时，带着中断标志来收尾的线程（回合被停止时的收尾）
     * 以前从等待里直接 break，把句柄取走关掉——收养线程随后拿着已关闭的句柄调 Win32（Use-After-Close）。
     * 现在这段等待不响应中断：收养没完就不关，中断标志留着还给调用方。
     */
    @Test public void anInterruptedCallerStillWaitsForAdoptionBeforeTheJobIsClosed() throws Exception {
        Assume.assumeTrue(isWindows());
        warmUpJobTracking();
        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "ping -n 30 127.0.0.1 >nul").start();
        java.util.concurrent.CountDownLatch adopting = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean stillInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            WindowsJobObjects.adoptionPause = root -> {
                adopting.countDown();
                try { release.await(); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            };
            Thread tracker = new Thread(() -> ProcessCleanup.track(process), "minion-job-test-track");
            tracker.start();
            assertTrue("没收养就开始了", adopting.await(15, TimeUnit.SECONDS));
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", ProcessCleanup.isTracked(process));
            Thread stopper = new Thread(() -> {
                Thread.currentThread().interrupt();                   // 回合被停止：收尾线程带着中断标志进来
                WindowsJobObjects.terminate(process);
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            }, "minion-job-test-stop");
            stopper.start();
            stopper.join(300);
            assertTrue("收养还没结束，不该先把句柄取走关掉", stopper.isAlive());
            release.countDown();
            tracker.join(15000);
            stopper.join(15000);
            assertFalse("收养完了就该收尾", stopper.isAlive());
            assertTrue("中断标志要留给调用方", stillInterrupted.get());
            process.waitFor(5, TimeUnit.SECONDS);
            assertFalse("根进程最后被杀掉", process.isAlive());
        } finally {
            WindowsJobObjects.adoptionPause = null;
            release.countDown();
            ProcessCleanup.terminate(process);
            process.destroyForcibly();
        }
    }

    /**
     * 审计 P1 #10：收养时二次 OpenProcess 之后要复核创建时间——快照到这里之间 pid 可能已被回收、分给了别的进程，
     * 挂错了，停止 / 超时的时候会把无关进程一起杀掉。
     */
    @Test public void adoptionAssignsOnlyTheProcessThatWasListed() throws Exception {
        Assume.assumeTrue(isWindows());
        warmUpJobTracking();
        Process root = new ProcessBuilder("cmd.exe", "/d", "/c", "ping -n 30 127.0.0.1 >nul").start();
        Process unrelated = null;
        try {
            unrelated = new ProcessBuilder("cmd.exe", "/d", "/c", "ping -n 30 127.0.0.1 >nul").start();
            Assume.assumeTrue("宿主 Job 禁止嵌套时走既有降级清理", ProcessCleanup.track(root));
            Pointer job = WindowsJobObjects.jobOf(root);
            int pid = WindowsJobObjects.pidOf(unrelated);
            assertTrue(pid > 0);
            Long created = WindowsJobObjects.creationTime(pid);
            assertNotNull(created);
            // 创建时间对不上（= 列出来的那个进程已经退出，pid 被别的进程复用）：不挂
            assertFalse(WindowsJobObjects.assignIfUnchanged(job, pid, created - 1));
            assertFalse("无关进程不能被挂进别人的 Job", WindowsJobObjects.jobContains(root, pid));
            assertTrue(unrelated.isAlive());
            // 对得上：挂进去
            assertTrue(WindowsJobObjects.assignIfUnchanged(job, pid, created));
            assertTrue(WindowsJobObjects.jobContains(root, pid));
        } finally {
            ProcessCleanup.terminate(root);
            root.destroyForcibly();
            if (unrelated != null) unrelated.destroyForcibly();
        }
    }

    /** 第一次 track() 要加载 JNA（约 300ms），hook 这类短命进程那时已经退出了：先拿一个长命进程把 JNA 加载好 */
    private static void warmUpJobTracking() throws Exception {
        Process warm = new ProcessBuilder("cmd.exe", "/d", "/c", "ping -n 30 127.0.0.1 >nul").start();
        ProcessCleanup.track(warm);
        ProcessCleanup.terminate(warm);
        assertTrue(warm.waitFor(10, TimeUnit.SECONDS));
    }

    private static Thread drain(final InputStream in) {
        Thread reader = new Thread(() -> {
            try (InputStream stream = in) {
                byte[] buffer = new byte[2048];
                while (stream.read(buffer) != -1) { /* 只排空 */ }
            } catch (IOException ignored) { }
        }, "minion-job-test-drain");
        reader.setDaemon(true);
        reader.start();
        return reader;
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
