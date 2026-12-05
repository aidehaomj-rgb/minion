package com.minion;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.*;

/**
 * 自举重启时子进程的 JVM 选项：启动器给的转发（file.encoding 除外）、启动器没给的按默认值补、
 * 堆上限不越过启动器/父进程、-Xms 不越过最终的 -Xmx、崩溃现场目录的取舍。全部纯函数。
 */
public class JdkResolverJvmOptionsTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final long MB = 1024L * 1024;

    // ---------- forwardJvmOptions ----------

    @Test
    public void launcherJvmOptionsAreForwardedInOrder() {
        List<String> in = Arrays.asList("-Xmx2g", "-XX:+UseG1GC", "-Dprism.order=es2,sw", "-javaagent:C:\\a.jar", "-ea");
        assertEquals(in, JdkResolver.forwardJvmOptions(in));
    }

    @Test
    public void fileEncodingIsTheOneOptionNotForwarded() {
        assertEquals(Arrays.asList("-Dprism.order=sw"),
                JdkResolver.forwardJvmOptions(Arrays.asList("-Dfile.encoding=UTF-8", "-Dprism.order=sw")));
        assertEquals(Arrays.asList("-Dfile.encodingx=1"),   // 只是前缀相同的别的键：照常转发
                JdkResolver.forwardJvmOptions(Arrays.asList("-Dfile.encodingx=1")));
    }

    @Test
    public void mainClassAndApplicationArgsAreNotJvmOptions() {
        assertEquals(Arrays.asList("-Dflag=1"),
                JdkResolver.forwardJvmOptions(Arrays.asList("-Dflag=1", "com.minion.Boot", "--print", "-cp", "x")));
        assertTrue(JdkResolver.forwardJvmOptions(null).isEmpty());
    }

    // ---------- withJvmDefaults ----------

    @Test
    public void defaultsWhenTheLauncherGaveNothing() throws Exception {
        Path logs = tmp.newFolder("logs").toPath();
        List<String> out = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(), null, 1952 * MB, logs, false);
        assertEquals(Arrays.asList("-Xmx1536m", "-Xms512m", "-XX:MaxMetaspaceSize=256m", "-XX:+HeapDumpOnOutOfMemoryError",
                "-XX:HeapDumpPath=" + logs.resolve("heapdump.hprof"), "-XX:+ExitOnOutOfMemoryError",
                "-XX:ErrorFile=" + logs.resolve("hs_err_pid%p.log"), "-Dminion.log.dir=" + logs), out);
    }

    @Test
    public void whateverTheLauncherGaveStaysAsIs() throws Exception {
        Path logs = tmp.newFolder("logs").toPath();
        List<String> launcher = new java.util.ArrayList<String>(Arrays.asList("-Xms1g", "-Xmx2g",
                "-XX:MaxMetaspaceSize=128m", "-XX:HeapDumpPath=D:\\dumps", "-XX:-ExitOnOutOfMemoryError", "-XX:ErrorFile=D:\\e.log"));
        JdkResolver.withJvmDefaults(launcher, null, 8192 * MB, logs, false);
        // 只多出一条把现场目录告诉子进程的属性
        assertEquals(Arrays.asList("-Xms1g", "-Xmx2g", "-XX:MaxMetaspaceSize=128m", "-XX:HeapDumpPath=D:\\dumps",
                "-XX:-ExitOnOutOfMemoryError", "-XX:ErrorFile=D:\\e.log", "-Dminion.log.dir=" + logs), launcher);
    }

    @Test
    public void smallMachineKeepsTheJvmDefaultHeap() {
        // 4GB 机器：父进程默认堆不到 1536MB，不压也不抬，仍是 JVM 自己算的数；-Xms 仍小于最终堆上限，照给
        List<String> out = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(), null, 976 * MB, null, false);
        assertTrue(out.toString(), !out.contains("-Xmx1536m") && !hasPrefix(out, "-Xmx"));
        assertTrue(out.contains("-Xms512m"));
    }

    @Test
    public void xmsNeverExceedsTheFinalHeap() {
        assertTrue(JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(Arrays.asList("-Xmx768m")), null, 8192 * MB, null, false)
                .contains("-Xms512m"));
        // 启动器只要了 256MB：默认的 512MB 初始堆放不下，就不给（给了 JVM 会拒绝启动）
        List<String> tiny = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(Arrays.asList("-Xmx256m")), null, 8192 * MB, null, false);
        assertFalse(tiny.toString(), hasPrefix(tiny, "-Xms"));
        assertEquals(1, countPrefix(tiny, "-Xmx"));   // 启动器的 -Xmx 原样保留，不被默认值替换也不再叠加
        // 启动器的 -Xmx 写法认不出（比如 1500k 不足整 MB）：拿不准就不给任何堆大小默认值，其余兜底照给
        List<String> odd = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(Arrays.asList("-Xmx1500k")), null, 8192 * MB, null, false);
        assertEquals(Arrays.asList("-Xmx1500k", "-XX:MaxMetaspaceSize=256m", "-XX:+HeapDumpOnOutOfMemoryError",
                "-XX:+ExitOnOutOfMemoryError"), odd);
    }

    @Test
    public void bootKeysOverrideTheDefaults() throws Exception {
        Properties boot = new Properties();
        boot.setProperty("boot.heap.minMB", "0");
        boot.setProperty("boot.heap.maxMB", "2048");
        boot.setProperty("boot.metaspace.maxMB", "0");
        boot.setProperty("boot.oom.heapDump", "false");
        boot.setProperty("boot.oom.exit", "false");
        List<String> out = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(), boot, 8192 * MB, null, false);
        assertEquals(Arrays.asList("-Xmx2048m"), out);
    }

    @Test
    public void bootMaxHeapNeverExceedsWhatTheParentJvmHas() {
        Properties boot = new Properties();
        boot.setProperty("boot.heap.maxMB", "4096");
        // 父进程默认堆只有 1952MB：配置的 4096 抬不上去，子进程仍是 JVM 自己算的数，所以根本不给 -Xmx
        List<String> out = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(), boot, 1952 * MB, null, false);
        assertFalse(out.toString(), hasPrefix(out, "-Xmx"));
    }

    @Test
    public void garbageBootValuesFallBackToTheDefaults() {
        Properties boot = new Properties();
        boot.setProperty("boot.heap.maxMB", "lots");
        boot.setProperty("boot.heap.minMB", "-5");
        boot.setProperty("boot.oom.exit", "yes??");
        List<String> out = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(), boot, 8192 * MB, null, false);
        assertTrue(out.contains("-Xmx1536m"));
        assertTrue(out.contains("-Xms512m"));
        assertFalse(out.toString(), out.contains("-XX:+ExitOnOutOfMemoryError"));
    }

    @Test
    public void cmdStartFormGetsNoErrorFileBecauseOfThePercentSign() throws Exception {
        Path logs = tmp.newFolder("logs").toPath();
        List<String> viaCmd = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(), null, 8192 * MB, logs, true);
        assertFalse(viaCmd.toString(), hasPrefix(viaCmd, "-XX:ErrorFile="));
        assertTrue(viaCmd.contains("-XX:HeapDumpPath=" + logs.resolve("heapdump.hprof")));
    }

    @Test
    public void withoutAWritableLogDirThereIsNoDumpPathButTheDumpFlagStays() {
        List<String> out = JdkResolver.withJvmDefaults(new java.util.ArrayList<String>(), null, 8192 * MB, null, false);
        assertTrue(out.contains("-XX:+HeapDumpOnOutOfMemoryError"));
        assertFalse(out.toString(), hasPrefix(out, "-XX:HeapDumpPath=") || hasPrefix(out, "-Dminion.log.dir="));
    }

    // ---------- parseSizeMB ----------

    @Test
    public void parseSizeMBAcceptsJvmSuffixes() {
        assertEquals(512, JdkResolver.parseSizeMB("512m"));
        assertEquals(2048, JdkResolver.parseSizeMB("2g"));
        assertEquals(2048, JdkResolver.parseSizeMB("2G"));
        assertEquals(1024, JdkResolver.parseSizeMB("1048576k"));
        assertEquals(100, JdkResolver.parseSizeMB("100"));
        assertEquals(-1, JdkResolver.parseSizeMB("1500k"));
        assertEquals(-1, JdkResolver.parseSizeMB(""));
        assertEquals(-1, JdkResolver.parseSizeMB(null));
        assertEquals(-1, JdkResolver.parseSizeMB("big"));
    }

    // ---------- resolveLogDir ----------

    @Test
    public void jarDirLogsByDefault() throws IOException {
        Path jar = tmp.newFolder("jar").toPath();
        assertEquals(jar.resolve("logs"), JdkResolver.resolveLogDir(null, jar, tmp.newFolder("home").toPath()));
        assertTrue(Files.isDirectory(jar.resolve("logs")));
        // 探针文件不能留下
        assertEquals(0, Files.list(jar.resolve("logs")).count());
    }

    @Test
    public void explicitLogDirWins() throws IOException {
        Path wanted = tmp.newFolder("wanted").toPath().resolve("crash");
        assertEquals(wanted, JdkResolver.resolveLogDir(wanted, tmp.newFolder("jar").toPath(), tmp.newFolder("home").toPath()));
    }

    @Test
    public void unwritableJarDirFallsBackToTheUserHome() throws IOException {
        Path blocker = tmp.newFile("blocker").toPath();   // 普通文件当父目录：createDirectories 必然失败
        Path home = tmp.newFolder("home").toPath();
        assertEquals(home.resolve(".minion").resolve("logs"), JdkResolver.resolveLogDir(null, blocker, home));
    }

    @Test
    public void nothingWritableMeansNullNotAnException() throws IOException {
        Path blocker = tmp.newFile("blocker").toPath();
        assertNull(JdkResolver.resolveLogDir(null, blocker, blocker));
        // 指定的目录不可用时同样往后退，不认死一个路径
        Path home2 = tmp.newFolder("home2").toPath();
        assertEquals(home2.resolve(".minion").resolve("logs"),
                JdkResolver.resolveLogDir(blocker.resolve("logs"), blocker, home2));
    }

    // ---------- loadProperties / consoleHidden ----------

    @Test
    public void loadPropertiesToleratesMissingAndBrokenFiles() throws IOException {
        assertTrue(JdkResolver.loadProperties(tmp.getRoot().toPath().resolve("nope.properties")).isEmpty());
        Path cfg = tmp.newFile("cfg.properties").toPath();
        Files.write(cfg, "boot.console=true\nboot.heap.maxMB=1024\n".getBytes(StandardCharsets.UTF_8));
        Properties p = JdkResolver.loadProperties(cfg);
        assertEquals("true", p.getProperty("boot.console"));
        assertEquals("1024", p.getProperty("boot.heap.maxMB"));
    }

    private static boolean hasPrefix(List<String> options, String prefix) {
        for (String o : options) if (o.startsWith(prefix)) return true;
        return false;
    }

    private static int countPrefix(List<String> options, String prefix) {
        int n = 0;
        for (String o : options) if (o.startsWith(prefix)) n++;
        return n;
    }
}
