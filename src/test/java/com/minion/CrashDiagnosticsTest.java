package com.minion;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 崩溃现场：stdout / stderr 落盘（控制台字节不变、落盘 UTF-8 带 BOM）、未捕获异常落盘且有界、
 * 以及走真实 Boot 入口的子 JVM 自测（真实 OOM → 堆转储 + 退出；非主线程未捕获异常 → uncaught-*.log）。
 * 在本进程里装兜底的用例用完必须还原 System.out / System.err / 默认处理器，并清掉 installed 标记，
 * 否则会污染同一个 fork 里后面的测试。
 */
public class CrashDiagnosticsTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String QUOTE = String.valueOf((char) 34);
    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private PrintStream priorOut;
    private PrintStream priorErr;
    private Thread.UncaughtExceptionHandler priorHandler;

    @After
    public void restoreProcessWideState() throws Exception {
        if (priorOut != null) System.setOut(priorOut);
        if (priorErr != null) System.setErr(priorErr);
        if (handlerTouched) Thread.setDefaultUncaughtExceptionHandler(priorHandler);
        handlerTouched = false;
        resetInstall();
    }

    private boolean handlerTouched;

    private void rememberProcessWideState() {
        priorOut = System.out;
        priorErr = System.err;
        priorHandler = Thread.getDefaultUncaughtExceptionHandler();
        handlerTouched = true;
    }

    private static void resetInstall() throws Exception {
        Field installed = CrashDiagnostics.class.getDeclaredField("installed");
        installed.setAccessible(true);
        installed.setBoolean(null, false);
        Field dir = CrashDiagnostics.class.getDeclaredField("logDir");
        dir.setAccessible(true);
        dir.set(null, null);
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static Path onlyFile(Path dir, String glob) throws IOException {
        Path found = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) {
                assertNull("不止一个 " + glob + ": " + p + " / " + found, found);
                found = p;
            }
        }
        assertNotNull("没找到 " + glob + " in " + dir, found);
        return found;
    }

    private static void assertHeapDump(Path dump) throws IOException {
        assertTrue("没有生成堆转储: " + dump, Files.isRegularFile(dump));
        assertTrue("堆转储是空的: " + dump, Files.size(dump) > 0);
        byte[] head = new byte[20];
        try (java.io.InputStream in = Files.newInputStream(dump)) {
            assertEquals(head.length, in.read(head));
        }
        assertTrue(new String(head, StandardCharsets.ISO_8859_1), new String(head, StandardCharsets.ISO_8859_1).startsWith("JAVA PROFILE 1.0"));
    }

    // ---------- 子 JVM：走真实的 Boot 入口 ----------

    private static final class Run {
        final int exit;
        final String console;
        Run(int exit, String console) { this.exit = exit; this.console = console; }
    }

    /** 起一个子 JVM 跑 Boot.main（classes 目录 → startGui → 装兜底 → 自测退出，不碰界面）。输出重定向到文件，免得管道堵住 */
    private Run runBoot(Path work, String... jvmArgs) throws Exception {
        Path java = Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
        List<String> cmd = new ArrayList<String>();
        cmd.add(java.toString());
        cmd.addAll(Arrays.asList(jvmArgs));
        cmd.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), Boot.class.getName(), "--relaunched"));
        Path console = work.resolve("console.txt");
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(console.toFile()).start();
        if (!p.waitFor(90, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            fail("子 JVM 90 秒内没有退出: " + cmd);
        }
        return new Run(p.exitValue(), new String(Files.readAllBytes(console), Charset.defaultCharset()));
    }

    @Test
    public void aRealOomExitsTheJvmAndLeavesAHeapDump() throws Exception {
        Path logs = Files.createDirectories(tmp.newFolder().toPath().resolve("logs"));
        Run run = runBoot(tmp.newFolder().toPath(), "-Xmx48m", "-XX:+HeapDumpOnOutOfMemoryError",
                "-XX:HeapDumpPath=" + logs.resolve("heapdump.hprof"), "-XX:+ExitOnOutOfMemoryError",
                "-Dminion.log.dir=" + logs, "-Dminion.crashtest=oom");
        assertTrue("OutOfMemoryError 之后 JVM 应当自己退出: " + run.console, run.exit != 0);
        assertHeapDump(logs.resolve("heapdump.hprof"));
        // 退出之前启动信息与自测提示已经在 stdout 日志里
        String stdout = read(logs.resolve("minion-stdout.log"));
        assertTrue(stdout, stdout.contains("minion 启动") && stdout.contains("crashtest=oom") && stdout.contains("maxHeapMB="));
    }

    @Test
    public void withoutExitOnOomTheSelfTestStillTerminatesAfterTheDump() throws Exception {
        Path logs = Files.createDirectories(tmp.newFolder().toPath().resolve("logs"));
        Run run = runBoot(tmp.newFolder().toPath(), "-Xmx48m", "-XX:+HeapDumpOnOutOfMemoryError",
                "-XX:HeapDumpPath=" + logs.resolve("heapdump.hprof"),
                "-Dminion.log.dir=" + logs, "-Dminion.crashtest=oom");
        assertEquals(run.console, CrashDiagnostics.EXIT_OOM, run.exit);
        assertHeapDump(logs.resolve("heapdump.hprof"));
        assertTrue(run.console, run.console.contains("[minion] crashtest=oom: OutOfMemoryError reached, exit 3"));
    }

    @Test
    public void anUncaughtExceptionOnAnotherThreadIsRecordedOnDisk() throws Exception {
        Path logs = Files.createDirectories(tmp.newFolder().toPath().resolve("logs"));
        Run run = runBoot(tmp.newFolder().toPath(), "-Dminion.log.dir=" + logs, "-Dminion.crashtest=uncaught");
        assertEquals(run.console, 0, run.exit);

        String uncaught = read(onlyFile(logs, "uncaught-*.log"));
        assertEquals(0xFEFF, uncaught.charAt(0));                       // BOM：Win7 记事本靠它认出 UTF-8
        assertTrue(uncaught, uncaught.contains("线程: minion-crashtest"));
        assertTrue(uncaught, uncaught.contains("java.lang.IllegalStateException: minion crashtest uncaught"));
        assertTrue(uncaught, uncaught.contains("at com.minion.CrashDiagnostics"));

        String stdout = read(logs.resolve("minion-stdout.log"));
        assertTrue(stdout, stdout.contains("minion 启动") && stdout.contains("jvmOptions=[") && stdout.contains("crashtest=uncaught: recorded to"));
        String stderr = read(logs.resolve("minion-stderr.log"));
        assertTrue(stderr, stderr.contains("Exception in thread " + QUOTE + "minion-crashtest" + QUOTE));
        assertTrue(stderr, stderr.contains("IllegalStateException"));
        assertTrue(stderr, !stderr.contains("minion 启动"));                   // 两个流各写各的文件
        // 控制台那份照旧（排障启动的窗口里看到的和以前一样）
        assertTrue(run.console, run.console.contains("Exception in thread " + QUOTE + "minion-crashtest" + QUOTE));
    }

    @Test
    public void anUnknownSelfTestModeExitsWithItsOwnCode() throws Exception {
        Run run = runBoot(tmp.newFolder().toPath(), "-Dminion.log.dir=" + tmp.newFolder().toPath().resolve("logs"), "-Dminion.crashtest=nonsense");
        assertEquals(run.console, CrashDiagnostics.EXIT_BAD_MODE, run.exit);
    }

    @Test
    public void withoutTheSwitchBootStartsNormally() {
        if (System.getProperty(CrashDiagnostics.SELF_TEST_PROPERTY) != null) return;   // 谁给测试 JVM 传了这个开关就别跑了
        assertFalse(CrashDiagnostics.selfTest());
    }

    // ---------- 本进程：装兜底 ----------

    @Test
    public void stdoutAndStderrAreTeeDToUtf8FilesWhileTheConsoleKeepsItsOwnBytes() throws Exception {
        rememberProcessWideState();
        ByteArrayOutputStream consoleOutBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream consoleErrBytes = new ByteArrayOutputStream();
        System.setOut(new PrintStream(consoleOutBytes, true, "UTF-8"));
        System.setErr(new PrintStream(consoleErrBytes, true, "UTF-8"));
        Path jar = tmp.newFolder("jar").toPath();
        assertEquals(jar.resolve("logs"), CrashDiagnostics.install(jar));
        assertEquals(jar.resolve("logs"), CrashDiagnostics.install(jar));   // 幂等
        System.out.println("启动完成 中文");
        System.err.println("出错了 中文");
        System.out.flush();
        System.err.flush();

        // 控制台那份：字节就是流原本的编码，一个字节没改
        Charset consoleCharset = CrashDiagnostics.streamCharset("sun.stdout.encoding");
        String consoleOut = new String(consoleOutBytes.toByteArray(), consoleCharset);
        String consoleErr = new String(consoleErrBytes.toByteArray(), consoleCharset);
        assertTrue(consoleOut, consoleOut.contains("minion 启动") && consoleOut.contains("启动完成 中文"));
        assertTrue(consoleErr, consoleErr.contains("出错了 中文"));

        // 落盘那份：UTF-8 带 BOM，两种流各一个文件
        String stdout = read(jar.resolve("logs").resolve("minion-stdout.log"));
        assertEquals(0xFEFF, stdout.charAt(0));
        assertTrue(stdout, stdout.contains("minion 启动") && stdout.contains("启动完成 中文") && stdout.contains("maxHeapMB=")
                && stdout.contains("logDir=" + jar.resolve("logs")));
        assertFalse(stdout, stdout.contains("出错了"));
        String stderr = read(jar.resolve("logs").resolve("minion-stderr.log"));
        assertEquals(0xFEFF, stderr.charAt(0));
        assertTrue(stderr, stderr.contains("出错了 中文") && !stderr.contains("启动完成"));
    }

    @Test
    public void eachLaunchStartsAFreshFileAndKeepsThePreviousTwo() throws Exception {
        rememberProcessWideState();
        Path jar = tmp.newFolder("jar").toPath();
        Path logs = Files.createDirectories(jar.resolve("logs"));
        Files.write(logs.resolve("minion-stdout.log"), "run-0".getBytes(StandardCharsets.UTF_8));
        Files.write(CrashDiagnostics.numbered(logs.resolve("minion-stdout.log"), 1), "run-1".getBytes(StandardCharsets.UTF_8));
        CrashDiagnostics.install(jar);
        System.out.println("run-2");
        System.out.flush();
        assertEquals("run-0", read(CrashDiagnostics.numbered(logs.resolve("minion-stdout.log"), 1)));
        assertEquals("run-1", read(CrashDiagnostics.numbered(logs.resolve("minion-stdout.log"), 2)));
        assertTrue(read(logs.resolve("minion-stdout.log")).contains("run-2"));
    }

    @Test
    public void aDefaultFileHeldByAnotherProcessGetsAPidNamedSibling() throws Exception {
        rememberProcessWideState();
        Path jar = tmp.newFolder("jar").toPath();
        Path logs = Files.createDirectories(jar.resolve("logs"));
        String pid = java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        // 另一个 Minion 实例正开着默认文件（Windows 上开着就挪不动）
        try (FileOutputStream held = new FileOutputStream(logs.resolve("minion-stdout.log").toFile())) {
            CrashDiagnostics.install(jar);
            System.out.println("second-instance");
            System.out.flush();
            Path sibling = logs.resolve("minion-stdout-" + pid + ".log");
            assertTrue("没有改用带进程号的文件: " + sibling, Files.isRegularFile(sibling));
            assertTrue(read(sibling).contains("second-instance"));
        }
    }

    @Test
    public void uncaughtLogsAreKeptToTheNewestTwenty() throws Exception {
        rememberProcessWideState();
        Path jar = tmp.newFolder("jar").toPath();
        assertEquals(jar.resolve("logs"), CrashDiagnostics.install(jar));
        Path logs = jar.resolve("logs");
        List<Path> old = new ArrayList<Path>();
        for (int i = 0; i < 25; i++) {
            Path p = logs.resolve(String.format("uncaught-20200101-0000%02d-extra.log", i));
            Files.write(p, "old".getBytes(StandardCharsets.UTF_8));
            old.add(p);
        }
        Thread trouble = new Thread(new Runnable() {
            @Override public void run() { throw new IllegalStateException("prune me"); }
        }, "prune-check");
        trouble.start();
        trouble.join(TimeUnit.SECONDS.toMillis(15));
        assertFalse(trouble.isAlive());
        String text = read(onlyFileMatching(logs, "prune-check"));
        assertTrue(text, text.contains("prune me"));
        int kept = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(logs, "uncaught-*.log")) {
            for (Path p : ds) kept++;
        }
        assertEquals(CrashDiagnostics.UNCAUGHT_KEEP, kept);
        assertFalse("最旧的 6 份应当被淘汰", Files.exists(old.get(5)));
        assertTrue(Files.exists(old.get(6)));
    }

    private static Path onlyFileMatching(Path dir, String needle) throws IOException {
        Path found = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "uncaught-*.log")) {
            for (Path p : ds) {
                String text = read(p);
                if (!text.contains(needle)) continue;
                assertNull("不止一个: " + p + " / " + found, found);
                found = p;
            }
        }
        assertNotNull("没找到含 " + needle + " 的 uncaught 日志 in " + dir, found);
        return found;
    }

    @Test
    public void unwritableDirsDegradeToNoRedirectionInsteadOfFailingStartup() throws Exception {
        rememberProcessWideState();
        Path blocker = tmp.newFile("blocker").toPath();   // 普通文件当父目录：建不出子目录
        String home = System.getProperty("user.home");
        System.setProperty("user.home", blocker.toString());
        try {
            assertNull(CrashDiagnostics.install(blocker));
        } finally {
            System.setProperty("user.home", home);
        }
        assertSame("System.out 不该被动过", priorOut, System.out);
        assertSame("System.err 不该被动过", priorErr, System.err);
        assertEquals("默认处理器不该被动过", priorHandler, Thread.getDefaultUncaughtExceptionHandler());
    }

    // ---------- /doctor 的只读清单 ----------

    @Test public void describeDoesNotCreateAMissingLogsDirectory()throws Exception{
        resetInstall();
        Path jar=tmp.newFolder("doctor-empty").toPath();
        String text=CrashDiagnostics.describe(jar);
        assertTrue(text,text.contains("未落盘"));
        assertFalse(Files.exists(jar.resolve("logs")));
    }

    @Test public void describeListsNamesAndSizesWithoutReadingStreamBodies()throws Exception{
        resetInstall();
        Path logs=Files.createDirectories(tmp.newFolder("doctor-files").toPath().resolve("logs"));
        Files.write(logs.resolve("minion-stdout.log"),"stdout-secret".getBytes(StandardCharsets.UTF_8));
        Files.write(logs.resolve("hs_err_pid123.log"),"fatal-secret".getBytes(StandardCharsets.UTF_8));
        String text=CrashDiagnostics.describe(logs.getParent());
        assertTrue(text,text.contains("minion-stdout.log")&&text.contains("hs_err_pid123.log"));
        assertFalse("诊断只列 stdout 文件名，不能展开正文",text.contains("stdout-secret"));
        assertFalse("JVM 报告也只列文件名",text.contains("fatal-secret"));
    }

    @Test public void describeIgnoresAnUncaughtFileWithoutAnExceptionLine()throws Exception{
        resetInstall();
        Path logs=Files.createDirectories(tmp.newFolder("doctor-no-exception").toPath().resolve("logs"));
        Files.write(logs.resolve("uncaught-20261206-010203.log"),
                "minion 未捕获异常\n时间: x\n线程: y\n\n".getBytes(StandardCharsets.UTF_8));
        String text=CrashDiagnostics.describe(logs.getParent());
        assertTrue(text,text.contains("未捕获异常 1 份"));
        assertFalse("没有异常行就不编造摘要",text.contains("："));
    }

    @Test public void describeTruncatesAnOverlongExceptionLine()throws Exception{
        resetInstall();
        Path logs=Files.createDirectories(tmp.newFolder("doctor-long").toPath().resolve("logs"));
        StringBuilder line=new StringBuilder("java.lang.RuntimeException: ");
        for(int i=0;i<280;i++)line.append('x');
        Files.write(logs.resolve("uncaught-20261206-010203.log"),
                ("minion 未捕获异常\n时间: x\n线程: y\n\n"+line+"\n").getBytes(StandardCharsets.UTF_8));
        String text=CrashDiagnostics.describe(logs.getParent());
        assertTrue(text,text.contains("java.lang.RuntimeException: "));
        assertFalse("异常行必须截到 200 字",text.contains(line.toString()));
    }

    // ---------- 两个流的实现细节 ----------

    @Test
    public void transcodingSurvivesMultiByteCharsSplitAcrossWrites() throws Exception {
        String text = "启动完成 abc 中文输出";
        byte[] gbk = text.getBytes("GBK");
        ByteArrayOutputStream oneByteAtATime = new ByteArrayOutputStream();
        OutputStream slow = new CrashDiagnostics.TranscodeOutputStream(oneByteAtATime, Charset.forName("GBK"));
        for (byte b : gbk) slow.write(b);                                   // 双字节字符必然被拆在两次 write 之间
        slow.close();
        assertEquals(text, new String(oneByteAtATime.toByteArray(), StandardCharsets.UTF_8));

        ByteArrayOutputStream inPieces = new ByteArrayOutputStream();
        OutputStream cut = new CrashDiagnostics.TranscodeOutputStream(inPieces, Charset.forName("GBK"));
        cut.write(gbk, 0, 5);
        cut.write(gbk, 5, gbk.length - 5);
        cut.close();
        assertEquals(text, new String(inPieces.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    public void undecodableBytesAreReplacedNotThrown() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        OutputStream t = new CrashDiagnostics.TranscodeOutputStream(out, Charset.forName("GBK"));
        t.write(new byte[]{(byte) 0xFF, 'x'});
        t.close();
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        assertTrue(text, text.contains("x") && text.indexOf((char) 0xFFFD) >= 0);
    }

    @Test
    public void aFailingFileSideIsDroppedWhileTheConsoleKeepsWorking() throws Exception {
        int[] attempts = {0};
        OutputStream diskFull = new OutputStream() {
            @Override public void write(int b) throws IOException { attempts[0]++; throw new IOException("disk full"); }
        };
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        CrashDiagnostics.TeeOutputStream tee = new CrashDiagnostics.TeeOutputStream(console, diskFull);
        tee.write("still here".getBytes(StandardCharsets.UTF_8));
        tee.write('!');
        tee.flush();
        assertEquals("still here!", new String(console.toByteArray(), StandardCharsets.UTF_8));
        assertEquals("落盘那一路失败后就该放弃，不再每次重试", 1, attempts[0]);
    }

    @Test
    public void rollingStreamKeepsOnlyTheBoundedSet() throws Exception {
        Path base = tmp.newFolder().toPath().resolve("minion-stdout.log");
        CrashDiagnostics.RollingOutputStream rolling = new CrashDiagnostics.RollingOutputStream(base, BOM, 2048);
        for (int i = 0; i < 5; i++) {
            byte[] chunk = new byte[1024];
            byte[] label = ("chunk-" + i).getBytes(StandardCharsets.UTF_8);
            System.arraycopy(label, 0, chunk, 0, label.length);
            rolling.write(chunk);
        }
        rolling.close();
        assertTrue(Files.notExists(CrashDiagnostics.numbered(base, 3)));
        assertTrue(read(CrashDiagnostics.numbered(base, 2)).contains("chunk-0") && read(CrashDiagnostics.numbered(base, 2)).contains("chunk-1"));
        assertTrue(read(CrashDiagnostics.numbered(base, 1)).contains("chunk-2") && read(CrashDiagnostics.numbered(base, 1)).contains("chunk-3"));
        String current = read(base);
        assertTrue(current, current.contains("chunk-4") && current.charAt(0) == (char) 0xFEFF);
    }
}
