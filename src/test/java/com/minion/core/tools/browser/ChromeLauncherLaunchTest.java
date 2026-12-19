package com.minion.core.tools.browser;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Paths;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 「启动浏览器」要做的事（内网浏览器方案 BR9）：有界面、带调试端口和独立用户数据目录，等到端口就绪；端口上已经有就不重复启动；
 * 起不来、马上退出、一直不就绪各有一句明确的话。不要 Chrome：进程是替身，/json/version 按脚本回答。
 */
public class ChromeLauncherLaunchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String VERSION_JSON = "{\"Browser\":\"Chrome/109.0.5414.120\",\"webSocketDebuggerUrl\":\"ws://127.0.0.1:9333/devtools/browser/abc\"}";

    /** 一直在跑的 / 已经退出的进程替身（输出流是空的：读输出的线程立刻读到结尾） */
    private static final class FakeProcess extends Process {
        private final boolean running;
        FakeProcess(boolean running) { this.running = running; }
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public int exitValue() { if (running) throw new IllegalThreadStateException("还在跑"); return 0; }
        @Override public boolean isAlive() { return running; }
        @Override public void destroy() { }
    }

    /** 不真起进程：记下每次要启动的命令行；/json/version 按脚本回答，脚本用完回 null（端口上一直没东西） */
    private final class Fake extends ChromeLauncher {
        final List<List<String>> started = new ArrayList<List<String>>();
        final LinkedList<String> answers = new LinkedList<String>();
        Process process = new FakeProcess(true);
        IOException failure;
        String detected = "auto-detected";
        int asked;
        Fake(String chromePath, int timeoutMs) { super(chromePath, 9333, tmp.getRoot().toPath().resolve("profile"), false, timeoutMs); }
        @Override String fetchJson(String path) {
            assertEquals("只问 /json/version", "json/version", path);
            asked++;
            return answers.isEmpty() ? null : answers.removeFirst();
        }
        @Override String detectChrome() { return detected; }
        Fake ready() {
            withSpawner(command -> {
                started.add(command);
                if (failure != null) throw failure;
                return process;
            });
            return this;
        }
    }

    @Test public void launchesAHeadedInstanceWithThePortAndProfileAndWaitsUntilThePortAnswers() throws Exception {
        Fake f = new Fake("C:\\chrome\\chrome.exe", 5000).ready();
        // 先探一次（端口是空的）→ 启动 → 第 3 轮才就绪
        f.answers.add(null); f.answers.add(null); f.answers.add(null); f.answers.add(VERSION_JSON);
        assertTrue(f.launchAttach());
        assertEquals(1, f.started.size());
        List<String> command = f.started.get(0);
        assertEquals(Arrays.asList("C:\\chrome\\chrome.exe", "--remote-debugging-port=9333",
                "--user-data-dir=" + tmp.getRoot().toPath().resolve("profile").toAbsolutePath(), "--no-first-run", "--no-default-browser-check",
                "--disable-backgrounding-occluded-windows", "--disable-renderer-backgrounding", "--disable-background-timer-throttling",
                "--disable-features=CalculateNativeWinOcclusion", ChromeLauncher.AUTOMATION_COMPAT_FLAG), command);
        assertFalse("给人用的实例是有界面的", command.contains("--headless=new"));
        assertEquals("109.0.5414.120", f.reportedVersion());
        assertEquals(4, f.asked);
    }

    @Test public void theHeadlessFlagIsOnlyForTests() throws Exception {
        Fake f = new Fake("C:\\chrome\\chrome.exe", 5000).ready();
        f.answers.add(null); f.answers.add(VERSION_JSON);
        assertTrue(f.launchAttach(true));
        assertTrue(f.started.get(0).contains("--headless=new"));
    }

    /** minion 自己启动 Chrome（端口上没有实例时）要告诉一声，给的是刚起出来的进程——主窗口据此把它的窗口放到自己后面；
     *  「启动浏览器」起的是给人登录用的窗口，不告诉 */
    @Test public void chromeThatMinionLaunchedItselfIsReportedButTheStartButtonIsNot() throws Exception {
        final List<Process> told = new ArrayList<Process>();
        Fake own = new Fake("C:\\chrome\\chrome.exe", 5000).ready();
        own.afterLaunch(told::add);
        own.answers.add(null); own.answers.add(VERSION_JSON);
        assertNotNull(own.browserEndpoint());
        assertEquals("启动之后告诉了一声", 1, told.size());
        assertTrue("给的就是起出来的那个进程", told.get(0) == own.process);
        own.stop();

        Fake button = new Fake("C:\\chrome\\chrome.exe", 5000).ready();
        button.afterLaunch(told::add);
        button.answers.add(null); button.answers.add(VERSION_JSON);
        assertTrue(button.launchAttach());
        assertEquals("「启动浏览器」不告诉", 1, told.size());
    }

    @Test public void anEmptyPathMeansDetectAndAMissingProfileFolderMeansTheDefaultOne() throws Exception {
        ChromeLauncher bare = new ChromeLauncher("", 9444, null, false, 1000);
        List<String> command = bare.attachCommand("x:/chrome.exe", false);
        assertEquals("--user-data-dir=" + Paths.get("./.minion/browser-profile").toAbsolutePath(), command.get(2));
        Fake f = new Fake("", 5000).ready();
        f.answers.add(null); f.answers.add(VERSION_JSON);
        assertTrue(f.launchAttach());
        assertEquals("auto-detected", f.started.get(0).get(0));
    }

    @Test public void doesNotStartASecondInstanceWhenThePortAlreadyAnswers() throws Exception {
        Fake f = new Fake("C:\\chrome\\chrome.exe", 5000).ready();
        f.answers.add(VERSION_JSON);
        assertFalse(f.launchAttach());
        assertTrue("端口上本来就有：不起进程", f.started.isEmpty());
        assertEquals("109.0.5414.120", f.reportedVersion());
    }

    @Test public void saysSoWhenNoChromeCanBeFound() throws Exception {
        Fake f = new Fake("", 5000).ready();
        f.detected = null;
        f.answers.add(null);
        try { f.launchAttach(); fail("没找到 Chrome 应该报错"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("未找到 Chrome") && e.getMessage().contains("配置")); }
        assertTrue(f.started.isEmpty());
    }

    @Test public void theStartFailureComesThroughAsIs() throws Exception {
        Fake f = new Fake("C:\\no-such\\chrome.exe", 5000).ready();
        f.answers.add(null);
        f.failure = new IOException("CreateProcess error=2, 系统找不到指定的文件");
        try { f.launchAttach(); fail(); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("CreateProcess error=2")); }
    }

    @Test public void reportsWhenChromeExitsRightAway() throws Exception {
        Fake f = new Fake("C:\\chrome\\chrome.exe", 5000).ready();
        f.answers.add(null);
        f.process = new FakeProcess(false);
        try { f.launchAttach(); fail(); }
        catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("马上退出") && e.getMessage().contains("退出码 0") && e.getMessage().contains("用户数据目录"));
        }
    }

    @Test public void givesUpWithAClearMessageWhenThePortNeverAnswers() throws Exception {
        Fake f = new Fake("C:\\chrome\\chrome.exe", 700).ready();
        f.answers.add(null);
        long start = System.currentTimeMillis();
        try { f.launchAttach(); fail(); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("没有就绪") && e.getMessage().contains("9333") && e.getMessage().contains("测试连接")); }
        assertTrue("等到超时才放弃", System.currentTimeMillis() - start >= 600);
    }
}
