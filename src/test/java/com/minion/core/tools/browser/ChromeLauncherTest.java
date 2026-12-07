package com.minion.core.tools.browser;

import org.junit.Test;

import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.*;

public class ChromeLauncherTest {

    private static final String JSON_LIST =
            "[{\"type\":\"page\",\"url\":\"about:blank\",\"webSocketDebuggerUrl\":\"ws://127.0.0.1:9222/devtools/page/ABC\"},"
            + "{\"type\":\"other\",\"webSocketDebuggerUrl\":\"ws://127.0.0.1:9222/devtools/other/XYZ\"}]";

    @Test
    public void pageEndpointPicksFirstPage() {
        assertEquals("ws://127.0.0.1:9222/devtools/page/ABC",
                ChromeLauncher.pageEndpoint(JSON_LIST));
    }

    @Test
    public void pageEndpointEmptyWithoutPage() {
        assertNull(ChromeLauncher.pageEndpoint("[{\"type\":\"other\"}]"));
        assertNull(ChromeLauncher.pageEndpoint("不是 json"));
    }

    @Test
    public void buildCommandHeadless() {
        ChromeLauncher launcher = new ChromeLauncher("C:\\chrome.exe", 9222,
                Paths.get("C:\\profile"), true, 10000);
        List<String> cmd = launcher.buildCommand("C:\\chrome.exe");
        assertTrue(cmd.contains("--remote-debugging-port=9222"));
        assertTrue(cmd.contains("--user-data-dir=C:\\profile"));
        assertTrue(cmd.contains("--headless=new"));
    }

    @Test
    public void buildCommandHeadedNoHeadlessFlag() {
        ChromeLauncher launcher = new ChromeLauncher("C:\\chrome.exe", 9223,
                Paths.get("C:\\profile"), false, 10000);
        List<String> cmd = launcher.buildCommand("C:\\chrome.exe");
        assertFalse(cmd.contains("--headless"));
        assertTrue(cmd.contains("--remote-debugging-port=9223"));
    }

    /** 浏览器级端点从 /json/version 取；没有 webSocketDebuggerUrl、不是 ws 开头、不是 JSON 都算没有 */
    @Test
    public void browserEndpointParsedFromVersionJson() {
        assertEquals("ws://127.0.0.1:9222/devtools/browser/abc",
                ChromeLauncher.browserEndpoint("{\"Browser\":\"Chrome/109.0\",\"webSocketDebuggerUrl\":\"ws://127.0.0.1:9222/devtools/browser/abc\"}"));
        assertNull(ChromeLauncher.browserEndpoint("{\"Browser\":\"Chrome/109.0\"}"));
        assertNull(ChromeLauncher.browserEndpoint("{\"webSocketDebuggerUrl\":\"http://127.0.0.1:9222\"}"));
        assertNull(ChromeLauncher.browserEndpoint("不是 json"));
    }

    @Test
    public void attachCommandGuidanceCarriesPortAndProfile() {
        String command = ChromeLauncher.attachCommand("C:\\Chrome\\chrome.exe", 9222, null);
        assertEquals("\"C:\\Chrome\\chrome.exe\" --remote-debugging-port=9222 --user-data-dir=\"./.minion/browser-profile\"", command);
        assertEquals("\"C:\\Chrome\\chrome.exe\" --remote-debugging-port=9333 --user-data-dir=\"D:\\oa-profile\"",
                ChromeLauncher.attachCommand("C:\\Chrome\\chrome.exe", 9333, " D:\\oa-profile "));
    }

    /** 真去问调试端口的 /json/version：有浏览器级端点就返回它；附着模式下答非所问就按「没有可附着的实例」报错 */
    @Test
    public void browserEndpointAsksTheDebugPortForJsonVersion() throws Exception {
        okhttp3.mockwebserver.MockWebServer http = new okhttp3.mockwebserver.MockWebServer();
        final java.util.List<String> asked = new java.util.ArrayList<String>();
        http.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override public okhttp3.mockwebserver.MockResponse dispatch(okhttp3.mockwebserver.RecordedRequest request) {
                asked.add(request.getPath());
                return "/json/version".equals(request.getPath())
                        ? new okhttp3.mockwebserver.MockResponse().setBody("{\"Browser\":\"Chrome/109.0.5414.120\",\"webSocketDebuggerUrl\":\"ws://127.0.0.1:1/devtools/browser/abc\"}")
                        : new okhttp3.mockwebserver.MockResponse().setResponseCode(404);
            }
        });
        http.start();
        try {
            ChromeLauncher launcher = new ChromeLauncher("", http.getPort(), Paths.get("C:\\profile"), true, 3000, true);
            assertEquals("ws://127.0.0.1:1/devtools/browser/abc", launcher.browserEndpoint());
            assertEquals("问的是 /json/version", java.util.Collections.singletonList("/json/version"), asked);
        } finally {
            http.shutdown();
        }
    }

    /** 附着模式：端口上没有实例就报错并告诉用户怎么自己启动，绝不拉起进程 */
    @Test
    public void attachOnlyRefusesToLaunchAndExplainsHowToStart() throws Exception {
        int port;
        try (java.net.ServerSocket free = new java.net.ServerSocket(0)) { port = free.getLocalPort(); }
        ChromeLauncher launcher = new ChromeLauncher("C:\\Chrome\\chrome.exe", port, Paths.get("C:\\oa-profile"), true, 300, true);
        assertTrue(launcher.attachOnly());
        try { launcher.browserEndpoint(); fail("附着模式不该启动 Chrome"); }
        catch (java.io.IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("没有可附着的 Chrome"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("--remote-debugging-port=" + port));
            assertTrue(expected.getMessage(), expected.getMessage().contains("--user-data-dir=\"C:\\oa-profile\""));
        }
        try { launcher.pageEndpoint(); fail("附着模式不该启动 Chrome"); }
        catch (java.io.IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("没有可附着的 Chrome")); }
    }
}
