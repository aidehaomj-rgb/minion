package com.minion;

import org.junit.Rule;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** buildCommand：cmd start 开新控制台 / 直接派生两形态，args 透传，--relaunched 标记 */
public class JdkResolverBuildCommandTest {

    @Rule public org.junit.rules.TemporaryFolder tmp = new org.junit.rules.TemporaryFolder();

    @Test
    public void newConsole_cmdStartWithTitleAndDir() {
        List<String> cmd = JdkResolver.buildCommand(
                "C:\\jdk8\\bin\\java.exe", "C:\\minion", "C:\\minion\\minion.jar", true, new String[]{"a"});
        assertEquals(11, cmd.size());   // 简报误计 12；实测 11 = cmd /c start "Minion" /D <dir> <java> -jar <jar> --relaunched <args>（与设计文档/实现一致）
        assertEquals("cmd", cmd.get(0));
        assertEquals("/c", cmd.get(1));
        assertEquals("start", cmd.get(2));
        assertEquals("\"Minion\"", cmd.get(3));      // cmd 首个引号参数 = 窗口标题
        assertEquals("/D", cmd.get(4));
        assertEquals("C:\\minion", cmd.get(5));      // 工作目录
        assertEquals("C:\\jdk8\\bin\\java.exe", cmd.get(6));
        assertEquals("-jar", cmd.get(7));
        assertEquals("C:\\minion\\minion.jar", cmd.get(8));
        assertEquals("--relaunched", cmd.get(9));
        assertEquals("a", cmd.get(10));
    }

    @Test
    public void noNewConsole_directSpawnInheritConsole() {
        List<String> cmd = JdkResolver.buildCommand(
                "C:\\jdk8\\bin\\java.exe", "C:\\minion", "C:\\minion\\minion.jar", false, new String[]{"a", "b"});
        assertEquals(6, cmd.size());
        assertEquals("C:\\jdk8\\bin\\java.exe", cmd.get(0));
        assertEquals("-jar", cmd.get(1));
        assertEquals("C:\\minion\\minion.jar", cmd.get(2));
        assertEquals("--relaunched", cmd.get(3));
        assertEquals("a", cmd.get(4));
        assertEquals("b", cmd.get(5));
    }

    @Test
    public void noOriginalArgs_endsWithRelaunchedFlag() {
        List<String> cmd = JdkResolver.buildCommand(
                "java", "dir", "jar", false, null);
        assertEquals(4, cmd.size());
        assertEquals("--relaunched", cmd.get(cmd.size() - 1));
    }

    @Test
    public void jvmOptionsSitBetweenJavaAndJar() {
        List<String> cmd = JdkResolver.buildCommand(
                "C:\\jdk8\\bin\\javaw.exe", "C:\\minion", "C:\\minion\\minion.jar", false,
                java.util.Arrays.asList("-Xmx1536m", "", null, "-Dminion.log.dir=C:\\minion\\logs"), new String[]{"a"});
        assertEquals(java.util.Arrays.asList("C:\\jdk8\\bin\\javaw.exe", "-Xmx1536m", "-Dminion.log.dir=C:\\minion\\logs",
                "-jar", "C:\\minion\\minion.jar", "--relaunched", "a"), cmd);   // 空串 / null 不留空位
    }

    @Test
    public void newConsole_jvmOptionsFollowTheJavaExe() {
        List<String> cmd = JdkResolver.buildCommand(
                "C:\\jdk8\\bin\\java.exe", "C:\\minion", "C:\\minion\\minion.jar", true,
                java.util.Arrays.asList("-Xmx1536m", "-XX:+ExitOnOutOfMemoryError"), new String[0]);
        assertEquals(Arrays.asList("cmd", "/c", "start", "\"Minion\"", "/D", "C:\\minion",
                "C:\\jdk8\\bin\\java.exe", "-Xmx1536m", "-XX:+ExitOnOutOfMemoryError",
                "-jar", "C:\\minion\\minion.jar", "--relaunched"), cmd);
    }

    /**
     * boot.console=true 时子进程是经 cmd /c start 派生的：选项要过一遍 cmd 的解析。真的起一个进程，
     * 让它把收到的 JVM 输入参数写回来，逐个比对——带空格的安装路径、带逗号的 -D、带加号的 -XX 都不能走样。
     * start /B：不开新窗口（不抢焦点），其余解析与生产形态一致。
     */
    @Test
    public void jvmOptionsSurviveTheCmdStartForm() throws Exception {
        org.junit.Assume.assumeTrue(System.getProperty("os.name", "").toLowerCase().contains("win"));
        java.nio.file.Path install = tmp.newFolder("install dir").toPath();   // 安装路径带空格
        java.nio.file.Path logs = java.nio.file.Files.createDirectories(install.resolve("logs"));
        java.nio.file.Path out = install.resolve("probe-out.txt");
        String javaExe = java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java.exe").toString();
        List<String> jvm = Arrays.asList("-Xms64m", "-Xmx1536m", "-XX:MaxMetaspaceSize=256m",
                "-XX:+HeapDumpOnOutOfMemoryError", "-XX:HeapDumpPath=" + logs.resolve("heapdump.hprof"),
                "-XX:+ExitOnOutOfMemoryError", "-Dprism.order=es2,sw", "-Dsun.java2d.d3d=false",
                "-Dminion.log.dir=" + logs);
        List<String> cmd = new ArrayList<String>(Arrays.asList(
                "cmd", "/c", "start", "\"Minion\"", "/B", "/D", install.toString(), javaExe));
        cmd.addAll(jvm);
        cmd.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), JvmOptionsProbe.class.getName(), out.toString()));
        Process p = new java.lang.ProcessBuilder(cmd).start();
        assertTrue("cmd 没有按时退出", p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, p.exitValue());
        long deadline = System.currentTimeMillis() + 30000;
        while (!java.nio.file.Files.exists(out) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        List<String> lines = java.nio.file.Files.readAllLines(out, java.nio.charset.StandardCharsets.UTF_8);
        for (String option : jvm) {
            assertTrue("选项经过 cmd /c start 之后走样了: " + option + " / 收到: " + lines, lines.contains(option));
        }
        assertTrue(lines.toString(), lines.contains("args=[" + out + "]"));
        assertTrue(lines.toString(), lines.contains("logDir=" + logs));
        for (String line : lines) {
            if (line.startsWith("maxHeapMB=")) {
                int mb = Integer.parseInt(line.substring("maxHeapMB=".length()));
                assertTrue("堆上限应不超过 -Xmx: " + line, mb > 1000 && mb <= 1536);
            }
        }
    }
}
