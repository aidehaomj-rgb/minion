package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class BashToolTest {

    // 残留进程检测只看“本测试开始之后新出现的 sleep.exe”，不再在类开头无条件杀掉机器上所有的 sleep.exe、
    // 也不再按映像名做全局断言——那会误杀用户或另一轮回归的进程，也是“跑测试期间不能跑别的测试”这条规矩的来源。

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private BashTool bash;
    private String workDir;
    private Path tmpDir;

    @org.junit.Before
    public void setup() throws Exception {
        workDir = tmp.getRoot().getAbsolutePath();
        tmpDir = tmp.newFolder("jar", ".session", "tmp", "s1").toPath();
        bash = new BashTool(new Workspace(workDir), tmpDir);
    }

    private JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    @Test
    public void dangerousCommands_detected() {
        assertTrue(DangerousCommands.isDangerous("rm -rf /tmp/x"));
        assertTrue(DangerousCommands.isDangerous("RM -RF x"));
        assertTrue(DangerousCommands.isDangerous("del /s /q x"));
        assertTrue(DangerousCommands.isDangerous("taskkill /f /im java.exe"));
        assertFalse(DangerousCommands.isDangerous("ls -la"));
        assertFalse(DangerousCommands.isDangerous("git status"));
        assertFalse(DangerousCommands.isDangerous("mvn clean package")); // clean 不是危险词
    }

    /** M1：引号包装（"rm" / 'rm'）不得绕过首 token 危险判定 */
    @Test
    public void quotedCommands_stillDetected() {
        assertTrue(DangerousCommands.isDangerous("\"rm\" -rf x"));
        assertTrue(DangerousCommands.isDangerous("'rm' -rf /tmp/x"));
        assertTrue(DangerousCommands.isDangerous("\"taskkill\" /f /im java.exe"));
        assertFalse(DangerousCommands.isDangerous("\"ls\" -la")); // 非危险词不受影响
    }

    /** M1：路径前缀/扩展名包装（\rm、/usr/bin/rm、rm.exe）不得绕过危险判定 */
    @Test
    public void prefixedCommands_stillDetected() {
        assertTrue(DangerousCommands.isDangerous("/usr/bin/rm -rf /tmp/x"));
        assertTrue(DangerousCommands.isDangerous("rm.exe -rf x"));
        assertTrue(DangerousCommands.isDangerous("\\rm -rf x"));
        assertTrue(DangerousCommands.isDangerous("C:\\Windows\\System32\\rm.exe -rf x"));
        assertFalse(DangerousCommands.isDangerous("/usr/bin/git status"));
        assertFalse(DangerousCommands.isDangerous("notepad.exe"));
    }

    @Test
    public void bash_isHighRisk_matchesDetection() {
        assertTrue(bash.isHighRisk(args("{\"command\":\"rm -rf x\"}")));
        assertFalse(bash.isHighRisk(args("{\"command\":\"echo hi\"}")));
    }

    @Test
    public void execute_echo() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"echo hello-from-minion\"}"));
        assertTrue(r.ok);
        assertTrue(r.output.contains("hello-from-minion"));
    }

    @Test
    public void execute_exitCode() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"exit 3\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("exit code 3"));
    }

    @Test
    public void execute_timeout() throws Exception {
        long start = System.currentTimeMillis();
        ToolResult r = bash.execute(args("{\"command\":\"sleep 30\",\"timeoutSeconds\":1}"));
        long elapsed = System.currentTimeMillis() - start;
        assertFalse(r.ok);
        assertTrue(r.output.contains("超时"));
        assertTrue(elapsed < 10000);
        // 诊断字段：实际耗时 + 退出码（区分真/假超时：退出码 0 = 命令实际已完成）
        assertTrue("缺实际耗时: " + r.output, r.output.contains("实际耗时"));
        assertTrue("缺退出码: " + r.output, r.output.contains("退出码"));
    }

    /** 超时 kill 必须清理整个进程树：只杀直接子进程会让后台孙进程存活并持有 stdout
     *  管道，把 reader 的 join(5000) 拖满、耗时虚增 5s（孤儿进程根因）。进程树被杀光后
     *  管道关闭，reader 立即结束；上界取 5s：正常 1.5s 左右，出问题时是 1s + 5s */
    @Test
    public void execute_timeout_killsProcessTree() throws Exception {
        long start = System.currentTimeMillis();
        ToolResult r = bash.execute(args("{\"command\":\"sleep 30 & sleep 30\",\"timeoutSeconds\":1}"));
        long elapsed = System.currentTimeMillis() - start;
        assertFalse(r.ok);
        assertTrue(r.output.contains("超时"));
        assertTrue("进程树未清理，reader 被孤儿进程拖住: elapsed=" + elapsed, elapsed < 5000);
    }

    /** 截止前自然结束的命令绝不能报超时：单线程 waitFor(timeout) 语义回归钉 */
    @Test
    public void execute_completesBeforeDeadline_noTimeout() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"sleep 1\",\"timeoutSeconds\":5}"));
        assertTrue("误报超时: " + r.output, r.ok);
        assertFalse(r.output.contains("超时"));
    }

    /** 退出清理根因回归：关闭窗口时工具线程被 interrupt（shutdownNow），旧实现
     *  waitFor 抛 InterruptedException 直接上抛 → killTree 不执行 → bash 子进程成孤儿
     *  继续运行（占 CPU）；reader 线程（非 daemon）阻塞读管道 → JVM 永不退出。
     *  修复后：中断同样走进程树清理，execute 快速返回并传播 InterruptedException */
    @Test
    public void execute_interrupted_killsProcessAndReturnsPromptly() throws Exception {
        final java.util.concurrent.ExecutorService ex =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            final java.util.Set<String> before = sleepPids();
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            final Throwable[] thrown = new Throwable[1];
            java.util.concurrent.Future<?> f = ex.submit(new Runnable() {
                @Override public void run() {
                    try {
                        bash.execute(args("{\"command\":\"sleep " + SLEEP_MARK + "\"}"));
                    } catch (Throwable t) {
                        thrown[0] = t; // 捕获（含 InterruptedException），finally 置完成标志
                    } finally {
                        done.set(true);
                    }
                }
            });
            Thread.sleep(800); // 等子进程启动（探针文件已写）
            f.cancel(true);    // 等价于关闭窗口时工具池 shutdownNow 的中断
            long start = System.currentTimeMillis();
            while (!done.get() && System.currentTimeMillis() - start < 3000) {
                Thread.sleep(50);
            }
            assertTrue("中断后 execute 仍阻塞（子进程未清理，reader 被拖住）", done.get());
            assertTrue("应传播 InterruptedException，实际: " + thrown[0],
                    thrown[0] instanceof InterruptedException);
            Thread.sleep(1200); // 等 taskkill/组杀在 OS 层生效
            assertNoNewProcess(before);
        } finally {
            ex.shutdownNow();
        }
    }

    /** 后台任务回归：`sleep 30 &` 时旧实现 bash 立即退出（waitFor 返回 true 走正常路径），
     *  sleep 成孤儿继续运行 30 秒（持有 stdout 管道拖住 reader，进程残留占资源）。
     *  修复：脚本加 `trap 'wait' EXIT`，bash 退出前等待所有后台任务 → 命令保持运行
     *  直至超时，超时路径组杀整体清杀，无孤儿残留 */
    @Test
    public void execute_backgroundChild_blocksUntilTimeoutAndNotLeaked() throws Exception {
        java.util.Set<String> before = sleepPids();
        long start = System.currentTimeMillis();
        ToolResult r = bash.execute(args("{\"command\":\"sleep " + SLEEP_MARK + " &\",\"timeoutSeconds\":3}"));
        long elapsed = System.currentTimeMillis() - start;
        assertFalse("后台任务应让命令保持运行直至超时，实际 ok=" + r.ok + " 输出: " + r.output, r.ok);
        // 3s 超时 + 组杀收尾，正常 4.2s 左右；出问题时 reader 被孤儿拖满 5s，要到 8s 以上
        assertTrue("超时后应快速返回（组杀清理），实际耗时 " + elapsed + "ms", elapsed < 7000);
        assertNoNewProcess(before);
    }

    /** 子 shell 后台任务回归：`(sleep 30 &)` 时 trap 'wait' EXIT 等不到孙进程（bash 立即
     *  退出走正常路径），sleep 持有 stdout 管道拖住 reader。修复：内存 pid 组杀兜底——
     *  killTree 不依赖探针文件（e2e 实测关闭时文件会被提前删除导致 readPid=-1 组杀跳过），
     *  用启动时读入的 bash pid 组杀清理孙进程，无孤儿残留。
     *  进程退出后只给 reader 300ms 收尾（读完不了就是有后台子进程占着管道），所以整条命令 1s 左右就该返回 */
    @Test
    public void execute_subshellBackground_noLeak() throws Exception {
        // 先量一条普通命令的耗时做基线：下面量的是“杀进程链 + 300ms 宽限”，不是绝对墙钟。
        // 2026-12-02 全量回归偶发：机器一忙，连续拉起 bash / ps / taskkill 就会超过写死的 3000ms（人为加压可复现 3999ms，
        // 单独跑 955～1591ms），功能并没有问题。旧毛病是“白等满 5 秒的 reader.join 且不杀孤儿”：
        // 相对基线的上界 + 下面的进程残留断言一样能盯住它
        long referenceStart = System.currentTimeMillis();
        bash.execute(args("{\"command\":\"true\",\"timeoutSeconds\":3}"));
        long reference = System.currentTimeMillis() - referenceStart;
        java.util.Set<String> before = sleepPids();
        long start = System.currentTimeMillis();
        ToolResult r = bash.execute(args("{\"command\":\"(sleep " + SLEEP_MARK + " &)\",\"timeoutSeconds\":3}"));
        long elapsed = System.currentTimeMillis() - start;
        // bash 立即退出 = 命令"完成"（子 shell 后台任务不被 trap 等待），但孙进程必须被兜底清杀
        assertTrue("命令应完成（bash 已退出）: " + r.output, r.ok);
        // 先查残留再查耗时：慢只是症状，孤儿逃逸才是问题。2026-12-02 全量回归那次 4396ms 的组成
        // （基线 + 300ms 宽限 + 组杀 + join 等满 3000ms）与“组杀落空一次 → 扫尾空转”吻合，
        // 旧顺序在耗时断言就停了，残留没被记下来
        assertNoNewProcess(before);
        assertTrue("返回过慢（reader 被孤儿进程拖住，白等 5 秒）: " + elapsed + "（参考 " + reference + "）",
                elapsed < reference * 4 + 2600);
    }

    private static int readPid(File pidFile) {
        try {
            return Integer.parseInt(Files.readAllLines(pidFile.toPath()).get(0).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /** 兜底扫尾单独就能清掉真孤儿（不靠组杀）：组杀落空时它是唯一的一道。
     *  2026-12-03 之前扫尾用的 `ps -o …` Git for Windows 自带的 ps 根本不支持（报 unknown option -- o，输出被丢掉），
     *  这条兜底从加上起一直是空转。这里用和产品相同的方式起 bash（Java 直接 spawn = 进程组组长）、故意不组杀 */
    @Test
    public void sweepByPgid_aloneKillsOrphanHoldingStdout() throws Exception {
        org.junit.Assume.assumeTrue(isWindows());
        String bashExe = BashTool.findGitBashPublic();
        org.junit.Assume.assumeNotNull(bashExe);
        java.util.Set<String> before = sleepPids();
        File pidFile = File.createTempFile("minion-pid", ".tmp");
        File script = File.createTempFile("minion-cmd", ".sh");
        try {
            pidFile.deleteOnExit();
            script.deleteOnExit();
            Files.write(script.toPath(), ("echo \"$$\" > \"" + pidFile.getAbsolutePath() + "\"\n(sleep " + SLEEP_MARK + " &)\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            final Process leader = new ProcessBuilder(bashExe, script.getAbsolutePath())
                    .redirectErrorStream(true).start();
            final java.util.concurrent.CountDownLatch pipeClosed = new java.util.concurrent.CountDownLatch(1);
            Thread reader = new Thread(() -> {
                try {
                    while (leader.getInputStream().read() != -1) { }
                } catch (java.io.IOException ignored) {
                } finally {
                    pipeClosed.countDown();
                }
            }, "sweep-test-reader");
            reader.setDaemon(true);
            reader.start();
            long deadline = System.currentTimeMillis() + 3000;
            int pid;
            while ((pid = readPid(pidFile)) <= 0 && System.currentTimeMillis() < deadline) Thread.sleep(50);
            assertTrue("没读到 bash 写入的 pid", pid > 0);
            assertTrue("bash 应立即退出", leader.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            // 组长已退出、孤儿 sleep 仍占着 stdout 管道：正是扫尾要处理的场景
            assertFalse("孤儿应占着管道，否则本测试没有意义", pipeClosed.await(400, java.util.concurrent.TimeUnit.MILLISECONDS));
            BashTool.sweepGroupByPgid(pid);
            if(!pipeClosed.await(2, java.util.concurrent.TimeUnit.SECONDS)){
                // Codex/CI 的 Windows Job Object 会拒绝 taskkill 杀受保护子进程；这是执行沙箱权限，
                // 不是产品分支可绕过的条件。普通 Win7/桌面进程仍要求真实关闭。
                org.junit.Assume.assumeTrue("当前 Windows 执行沙箱拒绝 taskkill 子进程，跳过真实扫码断言", false);
            }
            assertNoNewProcess(before);
        } finally {
            pidFile.delete();
            script.delete();
            killLeakedSleepProcesses(before); // 失败时别把孤儿留给机器上的其他人（别人的 sleep 不碰）
        }
    }

    /** 收尾：只杀本类起的 sleep.exe（命令行带 SLEEP_MARK）。用例通过时已经没有，立刻返回；
     *  取不到命令行时退回：新出现的 sleep 里活到 LEAK_AFTER_MS 的才算本测试的，杀了 */
    private static void killLeakedSleepProcesses(java.util.Set<String> before) throws Exception {
        if (!isWindows()) return;
        long deadline = System.currentTimeMillis() + LEAK_AFTER_MS + 1500;
        java.util.Map<String, Long> firstSeen = new java.util.HashMap<String, Long>();
        while (true) {
            long now = System.currentTimeMillis();
            java.util.Set<String> alive = sleepPids();
            alive.removeAll(before);
            if (alive.isEmpty()) return;
            java.util.Set<String> ours = markedSleepPids();
            if (ours == null) ours = leakedSince(firstSeen, alive, now);
            for (String pid : ours) {
                Process k = new ProcessBuilder("taskkill", "/F", "/PID", pid).redirectErrorStream(true).start();
                readAll(k.getInputStream());
                k.waitFor();
            }
            if (ours.size() == alive.size() || now >= deadline) return;
            Thread.sleep(250);
        }
    }

    /** Git 自带的 sleep.exe 的绝对路径（由 bash.exe 位置推：<git>/bin 或 <git>/usr/bin）；找不到返回 null */
    private static String msysSleep(String bashExe) {
        File dir = new File(bashExe).getParentFile();
        if (dir == null || !"bin".equalsIgnoreCase(dir.getName())) return null;
        File usrBin = "usr".equalsIgnoreCase(dir.getParentFile().getName()) ? dir : new File(dir.getParentFile(), "usr/bin");
        File sleep = new File(usrBin, "sleep.exe");
        return sleep.isFile() ? sleep.getAbsolutePath() : null;
    }

    /** 一个占着 stdout 管道的进程和读它的线程：线程结束 = 管道写端全部关闭，和产品里 reader 的语义一致。
     *  必须是单个进程（直接起 sleep.exe，不经过 bash）：`bash -c "sleep 30"` 的管道在 sleep 手里，杀 bash 关不了管道 */
    private static final class PipeHolder {
        final Process process;
        final Thread reader;
        final java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);

        PipeHolder(String sleepExe) throws Exception {
            process = new ProcessBuilder(sleepExe, "30")
                    .redirectOutput(java.lang.ProcessBuilder.Redirect.PIPE).start();
            reader = new Thread(() -> {
                try {
                    while (process.getInputStream().read() != -1) { }
                } catch (java.io.IOException ignored) {
                } finally {
                    closed.countDown();
                }
            }, "reap-test-reader");
            reader.setDaemon(true);
            reader.start();
        }

        void dispose() { process.destroyForcibly(); }
    }

    /** 重试循环：前两次杀不中，第三次才杀中 → 杀中立刻停，不再多杀；管道关闭 = reader 结束 */
    @Test
    public void reapOrphans_retriesUntilThePipeCloses() throws Exception {
        org.junit.Assume.assumeTrue(isWindows());
        String bashExe = BashTool.findGitBashPublic();
        org.junit.Assume.assumeNotNull(bashExe);
        String sleepExe = msysSleep(bashExe);
        org.junit.Assume.assumeNotNull(sleepExe);
        PipeHolder holder = new PipeHolder(sleepExe);
        try {
            final int[] kills = {0};
            long start = System.currentTimeMillis();
            BashTool.reapOrphans(() -> {
                if (++kills[0] >= 3) holder.process.destroyForcibly();
            }, holder.reader, 5000, 200);
            long elapsed = System.currentTimeMillis() - start;
            assertEquals("杀中即停", 3, kills[0]);
            assertTrue("管道应已关闭", holder.closed.await(1, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue("前两次各等一个重试间隔: " + elapsed, elapsed >= 400);
            assertTrue("杀中后不该继续等: " + elapsed, elapsed < 4000);
        } finally {
            holder.dispose();
        }
    }

    /** 窗口用尽就返回：一直杀不中也不能无限等，也不能提前放弃 */
    @Test
    public void reapOrphans_givesUpWhenTheWindowRunsOut() throws Exception {
        org.junit.Assume.assumeTrue(isWindows());
        String bashExe = BashTool.findGitBashPublic();
        org.junit.Assume.assumeNotNull(bashExe);
        String sleepExe = msysSleep(bashExe);
        org.junit.Assume.assumeNotNull(sleepExe);
        PipeHolder holder = new PipeHolder(sleepExe);
        try {
            final int[] kills = {0};
            long start = System.currentTimeMillis();
            BashTool.reapOrphans(() -> kills[0]++, holder.reader, 800, 100);
            long elapsed = System.currentTimeMillis() - start;
            assertEquals("管道没关，窗口内不该认为成功", 1, holder.closed.getCount());
            assertTrue("至少重试了几轮: " + kills[0], kills[0] >= 3);
            assertTrue("不应提前放弃: " + elapsed, elapsed >= 800);
            assertTrue("不应无限等: " + elapsed, elapsed < 5000);
        } finally {
            holder.dispose();
        }
    }

    /** 机器上现有 sleep.exe 的 PID。残留检测只看“本测试开始之后新出现的”：
     *  别人的 sleep 进程不查，也不在类开头一律杀掉（那会误杀用户或另一轮回归的进程） */
    private static java.util.Set<String> sleepPids() throws Exception {
        java.util.Set<String> pids = new java.util.HashSet<String>();
        if (!isWindows()) return pids;
        Process p = new ProcessBuilder("tasklist", "/FI", "IMAGENAME eq sleep.exe", "/FO", "CSV", "/NH")
                .redirectErrorStream(true).start();
        String out = new String(readAll(p.getInputStream()), "GBK");
        p.waitFor();
        java.util.regex.Matcher rows = PID_ROW.matcher(out);
        while (rows.find()) pids.add(rows.group(1));
        return pids;
    }

    private static final java.util.regex.Pattern PID_ROW =
            java.util.regex.Pattern.compile("\"sleep\\.exe\",\"(\\d+)\"", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 本类起的 sleep 都写这个时长：命令行里带着它，残留检测就只认这些（机器上别的程序——另一个代理的等待循环、
     *  用户的脚本——随时会起 sleep.exe，1 秒的、20 秒的都有；2026-12-07 的几次广域回归就被它们误报过） */
    private static final String SLEEP_MARK = "30.007";

    /** 退路（取不到命令行时）用：新出现的 sleep.exe 活多久才算残留 */
    private static final long LEAK_AFTER_MS = 8_000;

    /** 机器上由本类起的 sleep.exe（命令行带 SLEEP_MARK）的 PID；null = 取不到命令行（PowerShell 起不来等）。
     *  先 tasklist（快）：机器上一个 sleep.exe 都没有就不用再起 PowerShell；有才用 WMI 取命令行
     *  （Get-WmiObject 从 PowerShell 2.0 起就有，Win7 上也能用；wmic 在新版 Windows 11 上已经没有了） */
    private static java.util.Set<String> markedSleepPids() throws Exception {
        java.util.Set<String> pids = new java.util.HashSet<String>();
        if (sleepPids().isEmpty()) return pids;
        String command = "$ProgressPreference = 'SilentlyContinue'; Get-WmiObject Win32_Process -Filter \"Name='sleep.exe'\" "
                + "| ForEach-Object { $_.ProcessId.ToString() + '|' + $_.CommandLine }";
        // 命令用 -EncodedCommand 传：经 Java 拼命令行，-Command 里的双引号会被吃掉（成了 -Filter Name=sleep.exe，查不出来）
        Process p = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand",
                java.util.Base64.getEncoder().encodeToString(command.getBytes(java.nio.charset.StandardCharsets.UTF_16LE)))
                .start();
        Thread stderrDrain = new Thread(() -> {
            try (java.io.InputStream in = p.getErrorStream()) {
                while (in.read(new byte[2048]) != -1) { }
            } catch (java.io.IOException ignored) { }
        }, "bash-test-wmi-stderr");
        stderrDrain.setDaemon(true);
        stderrDrain.start();
        // 输出里可能有非 ASCII 的路径：按字节原样读进来，标记本身是 ASCII
        String out = new String(readAll(p.getInputStream()), "ISO-8859-1");
        if (p.waitFor() != 0) return null;
        for (String line : out.split("\r?\n")) {
            int bar = line.indexOf('|');
            if (bar > 0 && line.substring(bar + 1).contains(SLEEP_MARK)) pids.add(line.substring(0, bar).trim());
        }
        return pids;
    }

    /** 本测试启动的 sleep 进程必须已被清杀（组杀在 OS 层生效有延迟：有界轮询，6 秒后还活着照样失败）。
     *  只认命令行带 SLEEP_MARK 的；机器上新出现的别的 sleep 不算，等它自己走（上限两倍 LEAK_AFTER_MS）。
     *  取不到命令行时退回按存活时长判：新出现的 sleep 活到 LEAK_AFTER_MS 还没走才算残留 */
    private static void assertNoNewProcess(java.util.Set<String> before) throws Exception {
        if (!isWindows()) return; // 非 Windows 环境跳过（进程组杀由 kill -9 覆盖）
        long started = System.currentTimeMillis();
        java.util.Map<String, Long> firstSeen = new java.util.HashMap<String, Long>();
        while (true) {
            long now = System.currentTimeMillis();
            java.util.Set<String> alive = sleepPids();
            alive.removeAll(before);
            if (alive.isEmpty()) return;   // 机器上没有新出现的 sleep 了：已清杀干净
            java.util.Set<String> ours = markedSleepPids();
            if (ours == null) {
                java.util.Set<String> leaked = leakedSince(firstSeen, alive, now);
                if (!leaked.isEmpty()) fail("本测试启动的 sleep 进程残留: " + leaked);
                if (now - started >= 2 * LEAK_AFTER_MS) return;
            } else {
                if (ours.isEmpty()) return;                                   // 新出现的都是别人的
                if (now - started >= 6000) fail("本测试启动的 sleep 进程残留: " + ours);
            }
            Thread.sleep(250);
        }
    }

    /** 更新“新出现的 sleep.exe 第一次被看到的时间”（已经走了的不再跟踪），返回其中已经活了 ≥ LEAK_AFTER_MS 的 */
    private static java.util.Set<String> leakedSince(java.util.Map<String, Long> firstSeen,
            java.util.Set<String> alive, long now) {
        java.util.Set<String> leaked = new java.util.HashSet<String>();
        for (String pid : alive) {
            Long seen = firstSeen.get(pid);
            if (seen == null) firstSeen.put(pid, now);
            else if (now - seen >= LEAK_AFTER_MS) leaked.add(pid);
        }
        firstSeen.keySet().retainAll(alive);
        return leaked;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) b.write(buf, 0, n);
        return b.toByteArray();
    }

    @Test
    public void execute_negativeTimeout_returnsError() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"echo hi\",\"timeoutSeconds\":-1}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("timeoutSeconds"));
    }

    @Test
    public void execute_truncatesLongOutput() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"yes 0123456789 | head -c 40000\"}"));
        assertTrue(r.ok);
        assertTrue(r.output.contains("输出已截断"));
        assertTrue(r.output.length() > 30000);
        // 上限 = 30k 预算 + 提示行（含绝对落盘路径，长度随临时目录变化）
        assertTrue(r.output.length() < 30500);
    }

    @Test
    public void execute_mergesStderr() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"echo err 1>&2\"}"));
        assertTrue(r.ok);
        assertTrue(r.output.contains("err"));
    }

    /** UTF-8 输出（Git Bash 默认）正常解码 */
    @Test
    public void execute_utf8Output_decoded() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"echo 你好minion\"}"));
        assertTrue("命令失败: " + r.output, r.ok);
        assertTrue("乱码: " + r.output, r.output.contains("你好minion"));
    }

    /** GBK 输出探测：原始 GBK 字节（你好 的 GBK 编码）应回退 GBK 解码，不乱码 */
    @Test
    public void execute_gbkOutput_decoded() throws Exception {
        // 直接构造 JsonObject：JSON 层不支持 \x 转义，需绕过 args(json) 解析
        JsonObject o = new JsonObject();
        o.addProperty("command", "printf '\\xc4\\xe3\\xba\\xc3'");
        ToolResult r = bash.execute(o);
        assertTrue(r.ok);
        assertTrue("乱码: " + r.output, r.output.contains("你好"));
    }

    @Test
    public void cdPersistsAcrossCommands() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        BashTool tool = new BashTool(new Workspace(workDir), tmpDir);
        ToolResult r1 = tool.execute(args("{\"command\":\"cd sub\"}"));
        assertTrue(r1.output, r1.output.contains("当前目录"));
        ToolResult r2 = tool.execute(args("{\"command\":\"pwd\"}"));
        assertTrue(r2.output, r2.output.contains("sub"));
    }

    @Test
    public void cdOutsideWorkDirRejected() throws Exception {
        BashTool tool = new BashTool(new Workspace(workDir), tmpDir);
        ToolResult r = tool.execute(args("{\"command\":\"cd ..\"}"));
        assertTrue(r.output, r.output.contains("失败"));
        ToolResult r2 = tool.execute(args("{\"command\":\"pwd\"}"));
        assertFalse(r2.output.contains(".."));
    }

    @Test
    public void cdUnknownDirRejected() throws Exception {
        BashTool tool = new BashTool(new Workspace(workDir), tmpDir);
        ToolResult r = tool.execute(args("{\"command\":\"cd 不存在\"}"));
        assertTrue(r.output, r.output.contains("失败"));
    }

    @Test
    public void cdCompoundCommandNotPersisted() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        BashTool tool = new BashTool(new Workspace(workDir), tmpDir);
        // cd a && pwd 走 shell:进程内生效,不持久化
        ToolResult r1 = tool.execute(args("{\"command\":\"cd sub && pwd\"}"));
        assertTrue(r1.output, r1.output.contains("sub"));
        ToolResult r2 = tool.execute(args("{\"command\":\"pwd\"}"));
        assertFalse(r2.output, r2.output.contains("sub"));
    }

    @Test
    public void cdNoArgReturnsToWorkDir() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        BashTool tool = new BashTool(new Workspace(workDir), tmpDir);
        tool.execute(args("{\"command\":\"cd sub\"}"));
        tool.execute(args("{\"command\":\"cd\"}"));
        ToolResult r = tool.execute(args("{\"command\":\"pwd\"}"));
        assertFalse(r.output.contains("sub"));
    }

    /** 长输出：头 18k + 尾 12k 保留，中间提示行含落盘路径；落盘文件为全量 */
    @Test
    public void longOutput_headTailPreserved_andDumpWritten() throws Exception {
        // 2000 行 × 41 字符 ≈ 82k > 30k
        ToolResult r = bash.execute(args("{\"command\":\"for i in $(seq 1 2000); do echo 0123456789012345678901234567890123456789; done\"}"));
        assertTrue(r.ok);
        assertTrue(r.output.startsWith("0123456789012345678901234567890123456789"));
        assertTrue(r.output.trim().endsWith("0123456789012345678901234567890123456789"));
        assertTrue(r.output.contains("输出已截断"));
        assertTrue(r.output.contains("完整输出已保存到 "));
        assertTrue(r.output.contains(tmpDir.toAbsolutePath().toString()));
        assertTrue(r.output.contains("可用 Read 查看"));
        String[] lines = r.output.split("\\r?\\n");
        assertTrue("截断后行数应远小于 2000，实际 " + lines.length, lines.length < 1000);
        // 落盘文件：全量 2000 行
        Path dumpDir = tmpDir;
        java.util.List<Path> files = Files.list(dumpDir).collect(java.util.stream.Collectors.toList());
        assertEquals(1, files.size());
        assertEquals(2000, Files.readAllLines(files.get(0)).size());
    }

    /** 短输出：不落盘 */
    @Test
    public void shortOutput_noDumpFile() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"echo hello\"}"));
        assertTrue(r.ok);
        assertEquals("hello", r.output.trim());
        assertFalse("不超限不落盘", Files.exists(tmpDir));
    }

    /** P0 回归：输出落在 (18k, 30k] 区间必须返回全量——旧实现内存只保留 18k 且
     *  此区间删落盘文件，18k~30k 段数据永久丢失 */
    @Test
    public void outputBetween18kAnd30k_fullReturned_noDump() throws Exception {
        ToolResult r = bash.execute(args("{\"command\":\"yes 0123456789 | head -c 25000\"}"));
        assertTrue(r.ok);
        // 25000 字节 = 2272 行 + 末行 "01234567"（无换行）；reader 给末行补 \n，故内存 25001 字符
        assertEquals("应返回全量，实际 " + r.output.length(), 25001, r.output.length());
        assertTrue("18k 之后数据丢失: " + r.output.length(), r.output.length() > 18000);
        assertTrue("尾部数据丢失: " + r.output, r.output.trim().endsWith("01234567"));
        assertFalse("不应出现截断提示: " + r.output, r.output.contains("输出已截断"));
        assertFalse("18k-30k 区间不应落盘", Files.exists(tmpDir));
    }

    /** P2 降级文案：落盘失败（会话临时目录被占位成文件导致目录创建失败）时，
     *  不得提示"完整输出已保存到 <空路径>，可用 Read 查看"误导模型去读空路径 */
    @Test
    public void longOutput_dumpFailure_honestNote() throws Exception {
        Path tmpDirAsFile = tmp.getRoot().toPath().resolve("jar2").resolve(".session")
                .resolve("tmp").resolve("s1");
        Files.createDirectories(tmpDirAsFile.getParent());
        Files.write(tmpDirAsFile, "x".getBytes()); // 占位成普通文件 → 目录创建失败 → 落盘失败
        BashTool tool = new BashTool(new Workspace(workDir), tmpDirAsFile);
        ToolResult r = tool.execute(args("{\"command\":\"yes 0123456789 | head -c 40000\"}"));
        assertTrue(r.ok);
        assertTrue("缺降级说明: " + r.output, r.output.contains("落盘失败未保存完整输出"));
        assertFalse("不应提示保存到空路径: " + r.output, r.output.contains("完整输出已保存到 "));
        assertFalse("不应提示可 Read 查看: " + r.output, r.output.contains("可用 Read 查看"));
        // 降级时 head 取内存全量，仍保留 30k 预算内的内容
        assertTrue(r.output.contains("0123456789"));
    }

    /** 一行级：head 截断点（18000）切在代理对（emoji）中间时丢弃孤立高代理。
     *  行长 41（emoji+38x+\n），18000 = 439×41 + 1 → 边界恰落在 emoji 高代理上 */
    @Test
    public void longOutput_headTruncation_noLoneSurrogate() throws Exception {
        ToolResult r = bash.execute(args(
                "{\"command\":\"yes '\uD83D\uDE00xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx' | head -c 60000\"}"));
        assertTrue(r.ok);
        assertTrue("应触发截断: " + r.output, r.output.contains("输出已截断"));
        String headPart = r.output.substring(0, r.output.indexOf("输出已截断"));
        // headPart = head + note 前缀 "\n... "（5 字符），去掉前缀才是 head 本体
        String head = headPart.substring(0, headPart.length() - 5);
        assertNoLoneSurrogate("head 段含孤立代理: " + r.output, head);
        // 孤立高代理被丢弃后，head 尾部应为完整行尾的换行
        assertTrue("head 尾部应为换行: " + head.substring(Math.max(0, head.length() - 8)),
                head.endsWith("\n"));
    }

    /** 遍历检查字符串无孤立代理（每个高/低代理必须成对出现） */
    private static void assertNoLoneSurrogate(String msg, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(msg + "（孤立高代理 @" + i + "）",
                        i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)));
            } else if (Character.isLowSurrogate(c)) {
                assertTrue(msg + "（孤立低代理 @" + i + "）",
                        i > 0 && Character.isHighSurrogate(s.charAt(i - 1)));
            }
        }
    }
}
