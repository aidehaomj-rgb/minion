package com.minion.core.tools.browser;

import org.junit.Test;

import java.nio.file.Paths;
import java.util.Arrays;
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
        String keep = " --disable-backgrounding-occluded-windows --disable-renderer-backgrounding --disable-background-timer-throttling"
                + " --disable-features=CalculateNativeWinOcclusion " + ChromeLauncher.AUTOMATION_COMPAT_FLAG;
        String command = ChromeLauncher.attachCommand("C:\\Chrome\\chrome.exe", 9222, null);
        assertEquals("\"C:\\Chrome\\chrome.exe\" --remote-debugging-port=9222 --user-data-dir=\"./.minion/browser-profile\"" + keep, command);
        assertEquals("\"C:\\Chrome\\chrome.exe\" --remote-debugging-port=9333 --user-data-dir=\"D:\\oa-profile\"" + keep,
                ChromeLauncher.attachCommand("C:\\Chrome\\chrome.exe", 9333, " D:\\oa-profile "));
    }

    /**
     * 窗口被别的窗口完全挡住、或者它在后台时，Chrome 默认把页面当成「看不见」并停掉画面（右侧「浏览器」面板黑屏的根因）：
     * minion 自己启动、「启动浏览器」、给用户复制的那一行，三条启动路径都带上同一组参数——页面在后台照常出画面、定时器不降速。
     * 和 Puppeteer / Playwright 启动有界面的 Chrome 时的默认参数是同一组。
     */
    @Test
    public void everyLaunchPathKeepsThePageRenderingWhileItsWindowIsCovered() {
        String[] keep = {"--disable-backgrounding-occluded-windows", "--disable-renderer-backgrounding",
                "--disable-background-timer-throttling", "--disable-features=CalculateNativeWinOcclusion", ChromeLauncher.AUTOMATION_COMPAT_FLAG};
        ChromeLauncher headed = new ChromeLauncher("C:\\chrome.exe", 9224, Paths.get("C:\\profile"), false, 10000);
        assertTrue("minion 自己启动 Chrome", hasAll(headed.buildCommand("C:\\chrome.exe"), keep));
        assertTrue("「启动浏览器」用的那一行", hasAll(headed.attachCommand("C:\\chrome.exe"), keep));
        assertTrue("给用户复制的那一行",
                hasAll(Arrays.asList(ChromeLauncher.attachCommand("C:\\Chrome\\chrome.exe", 9222, null).split(" ")), keep));
        assertTrue("无头模式也带上，不按模式区分",
                hasAll(new ChromeLauncher("C:\\chrome.exe", 9225, Paths.get("C:\\profile"), true, 10000).buildCommand("C:\\chrome.exe"), keep));
    }

    private static boolean hasAll(List<String> command, String... flags) {
        for (String flag : flags) if (!command.contains(flag)) return false;
        return true;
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

    /** 假的「外面」：文件系统、环境变量、系统属性、注册表、目录都由用例给 */
    private static final class FakeProbes implements ChromeLauncher.Probes {
        final java.util.Set<String> files = new java.util.HashSet<String>();
        final java.util.Map<String, String> env = new java.util.HashMap<String, String>();
        final java.util.Map<String, String> properties = new java.util.HashMap<String, String>();
        /** 键 = 注册表键 + "|" + 值名 */
        final java.util.Map<String, String> registry = new java.util.HashMap<String, String>();
        final java.util.Map<String, List<String>> dirs = new java.util.HashMap<String, List<String>>();
        @Override public boolean isFile(String path) { return files.contains(path); }
        @Override public String env(String name) { return env.get(name); }
        @Override public String property(String name) { return properties.get(name); }
        @Override public String registry(String key, String value) { return registry.get(key + "|" + value); }
        @Override public List<String> directories(String dir) {
            List<String> names = dirs.get(dir);
            return names == null ? java.util.Collections.<String>emptyList() : names;
        }
    }

    private static final String MACHINE = "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe";
    private static final String HKCU_PATHS = "HKCU\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\chrome.exe";
    private static final String HKLM_PATHS = "HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\chrome.exe";

    /** 测试时用系统属性指向别的 Chrome（比如 109 便携版）：排在最前；指向的文件不存在就当没设 */
    @Test
    public void theSystemPropertyWinsAndAMissingFileIsIgnored() {
        FakeProbes p = new FakeProbes();
        p.files.add(MACHINE);
        p.files.add("D:\\chrome109\\chrome.exe");
        p.properties.put(ChromeLauncher.CHROME_PROPERTY, "D:\\chrome109\\chrome.exe");
        ChromeLauncher.Detection d = ChromeLauncher.detect(p);
        assertEquals("D:\\chrome109\\chrome.exe", d.path);
        assertEquals("系统属性 minion.browser.chrome", d.pathSource);
        p.properties.put(ChromeLauncher.CHROME_PROPERTY, "D:\\nope\\chrome.exe");
        d = ChromeLauncher.detect(p);
        assertEquals("系统属性指向的文件不在：退回自动探测", MACHINE, d.path);
    }

    /** 注册表 App Paths 排在常见安装位置前；注册表里的记录是旧的（文件已经不在）就不认；都没有 = 没找到，不抛 */
    @Test
    public void theRegistryIsAskedBeforeTheCommonLocationsAndStaleEntriesAreSkipped() {
        FakeProbes p = new FakeProbes();
        String portable = "D:\\Portable\\chrome-win64\\chrome.exe";
        p.files.add(MACHINE);
        p.files.add(portable);
        p.registry.put(HKLM_PATHS + "|", portable);
        ChromeLauncher.Detection d = ChromeLauncher.detect(p);
        assertEquals(portable, d.path);
        assertEquals("注册表 App Paths（本机）", d.pathSource);
        p.files.remove(portable);
        d = ChromeLauncher.detect(p);
        assertEquals(MACHINE, d.path);
        assertEquals("常见安装位置", d.pathSource);
        p.files.remove(MACHINE);
        assertFalse(ChromeLauncher.detect(p).found());
        assertNull(ChromeLauncher.detect(p).version);
    }

    /** 当前用户的安装（HKCU、LOCALAPPDATA）优先于机器级的 */
    @Test
    public void theUserLevelInstallComesBeforeTheMachineWideOne() {
        FakeProbes p = new FakeProbes();
        String own = "C:\\Users\\zhangsan\\AppData\\Local\\Google\\Chrome\\Application\\chrome.exe";
        p.env.put("LOCALAPPDATA", "C:\\Users\\zhangsan\\AppData\\Local");
        p.files.add(own);
        p.files.add(MACHINE);
        p.registry.put(HKLM_PATHS + "|", MACHINE);
        ChromeLauncher.Detection d = ChromeLauncher.detect(p);
        assertEquals(own, d.path);
        assertEquals("常见安装位置（当前用户）", d.pathSource);
        p.registry.put(HKCU_PATHS + "|", MACHINE);
        d = ChromeLauncher.detect(p);
        assertEquals("HKCU 的 App Paths 最先", MACHINE, d.path);
        assertEquals("注册表 App Paths（当前用户）", d.pathSource);
    }

    /** 32 位视图里的 App Paths 也认（32 位进程写的注册表落在 WOW6432Node 下）；来源要写明白，方便内网排查 */
    @Test
    public void the32BitRegistryViewIsAskedAsWell() {
        FakeProbes p = new FakeProbes();
        String x86 = "C:\\ChromeX86\\chrome.exe";
        p.files.add(x86);
        p.registry.put("HKLM\\SOFTWARE\\WOW6432Node" + HKLM_PATHS.substring(4) + "|", x86);
        ChromeLauncher.Detection d = ChromeLauncher.detect(p);
        assertEquals(x86, d.path);
        assertEquals("注册表 App Paths（32 位视图）", d.pathSource);
    }

    /** 没找到 Chrome 时只提一句本机有没有 Edge（Chromium 内核、同一套 CDP）：不自动选它、也不算找到了 Chrome；有 Chrome 就不提 */
    @Test
    public void withoutChromeTheEdgeInstallationIsOnlyMentionedNeverChosen() {
        FakeProbes p = new FakeProbes();
        String usual = "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe";
        p.files.add(usual);
        assertEquals("注册表里没有记录时看常见位置", usual, ChromeLauncher.detect(p).alternative);
        String edge = "D:\\Edge\\Application\\msedge.exe";
        p.files.add(edge);
        p.registry.put("HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\msedge.exe|", edge);
        ChromeLauncher.Detection d = ChromeLauncher.detect(p);
        assertFalse("有 Edge 不等于有 Chrome", d.found());
        assertNull(d.path);
        assertNull("没找到 Chrome 时不乱猜版本", d.version);
        assertEquals("注册表里的 Edge 优先", edge, d.alternative);
        p.registry.put(HKLM_PATHS + "|", MACHINE);
        p.files.add(MACHINE);
        assertNull("有 Chrome 就不提 Edge", ChromeLauncher.detect(p).alternative);
    }

    /** 版本：先看注册表 BLBeacon，没有再看 chrome.exe 旁边的版本文件夹（取最大的），都没有 = 未知 */
    @Test
    public void theVersionComesFromTheBeaconThenTheVersionFolder() {
        FakeProbes p = new FakeProbes();
        p.files.add("C:\\Chrome\\Application\\chrome.exe");
        p.registry.put(HKLM_PATHS + "|", "C:\\Chrome\\Application\\chrome.exe");
        p.registry.put("HKCU\\SOFTWARE\\Google\\Chrome\\BLBeacon|version", "109.0.5414.120");
        p.dirs.put("C:\\Chrome\\Application", java.util.Arrays.asList("108.0.5359.99", "SetupMetrics", "109.0.5414.120"));
        ChromeLauncher.Detection d = ChromeLauncher.detect(p);
        assertEquals("109.0.5414.120", d.version);
        assertEquals("注册表 BLBeacon", d.versionSource);
        p.registry.remove("HKCU\\SOFTWARE\\Google\\Chrome\\BLBeacon|version");
        d = ChromeLauncher.detect(p);
        assertEquals("109.0.5414.120", d.version);
        assertEquals("安装目录里的版本文件夹", d.versionSource);
        p.dirs.put("C:\\Chrome\\Application", java.util.Arrays.asList("SetupMetrics", "chrome.exe"));
        d = ChromeLauncher.detect(p);
        assertNull(d.version);
        assertFalse("版本未知不乱警告", d.outdated());
        p.registry.put("HKCU\\SOFTWARE\\Google\\Chrome\\BLBeacon|version", "canary");
        d = ChromeLauncher.detect(p);
        assertNull("不是版本号的不认", d.version);
    }

    /** reg.exe 的输出：中文系统的默认值叫「(默认)」、英文叫「(Default)」；值里有空格；错误信息里没有值行；REG_EXPAND_SZ 会展开 */
    @Test
    public void registryOutputIsReadOnChineseAndEnglishWindows() {
        String zh = "\r\nHKEY_LOCAL_MACHINE\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\chrome.exe\r\n"
                + "    (默认)    REG_SZ    C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe\r\n\r\n";
        assertEquals(MACHINE, ChromeLauncher.parseRegistryValue(zh, ""));
        String en = "\r\nHKEY_CURRENT_USER\\SOFTWARE\\Google\\Chrome\\BLBeacon\r\n    version    REG_SZ    109.0.5414.120\r\n\r\n";
        assertEquals("109.0.5414.120", ChromeLauncher.parseRegistryValue(en, "version"));
        assertNull("「找不到项」的错误输出里没有值行",
                ChromeLauncher.parseRegistryValue("错误: 系统找不到指定的注册表项或值。\r\n", "version"));
        org.junit.Assume.assumeTrue("这台机器没有 LOCALAPPDATA", System.getenv("LOCALAPPDATA") != null);
        assertEquals(System.getenv("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe",
                ChromeLauncher.parseRegistryValue("    (Default)    REG_EXPAND_SZ    %LOCALAPPDATA%\\Google\\Chrome\\Application\\chrome.exe", ""));
    }

    /** 内网基线是 109：比它老的才警告；基线本身、更新的、版本未知的、不是版本号的都不警告 */
    @Test
    public void onlyChromesOlderThanTheIntranetBaselineAreFlagged() {
        assertTrue(ChromeLauncher.olderThan("108.0.5359.99", ChromeLauncher.BASELINE_MAJOR));
        assertTrue("109.0 比 109.1 老", ChromeLauncher.olderThan("109.0.0.0", "109.1"));
        assertFalse("基线本身不算老", ChromeLauncher.olderThan("109.0.5414.120", ChromeLauncher.BASELINE_MAJOR));
        assertFalse(ChromeLauncher.olderThan("159.0.8154.58", ChromeLauncher.BASELINE_MAJOR));
        assertFalse("版本不知道不乱警告", ChromeLauncher.olderThan(null, ChromeLauncher.BASELINE_MAJOR));
        assertFalse("不是版本号不比", ChromeLauncher.olderThan("canary", "109.0.0.0"));
        assertTrue(ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", "108.0.5359.99").outdated());
        assertFalse(ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", null).outdated());
        assertTrue(ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", "108.0.5359.99").summary().contains("低于内网基线 109"));
    }

    /** 连上之后 /json/version 里 Chrome 自己报的版本（Browser 字段）被记下来；HeadlessChrome 也认 */
    @Test
    public void theVersionChromeReportsItselfIsKept() throws Exception {
        okhttp3.mockwebserver.MockWebServer http = new okhttp3.mockwebserver.MockWebServer();
        http.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override public okhttp3.mockwebserver.MockResponse dispatch(okhttp3.mockwebserver.RecordedRequest request) {
                return new okhttp3.mockwebserver.MockResponse().setBody("{\"Browser\":\"HeadlessChrome/109.0.5414.120\","
                        + "\"webSocketDebuggerUrl\":\"ws://127.0.0.1:1/devtools/browser/abc\"}");
            }
        });
        http.start();
        try {
            ChromeLauncher launcher = new ChromeLauncher("", http.getPort(), Paths.get("C:\\profile"), true, 3000, true);
            assertNull("没连过之前是 null", launcher.reportedVersion());
            assertEquals("ws://127.0.0.1:1/devtools/browser/abc", launcher.browserEndpoint());
            assertEquals("109.0.5414.120", launcher.reportedVersion());
        } finally {
            http.shutdown();
        }
        assertNull("不是版本的形式", ChromeLauncher.reportedVersionOf("{\"Browser\":\"HeadlessChrome/\"}"));
        assertNull(ChromeLauncher.reportedVersionOf("不是 json"));
    }

    /** 真去探测这台机器：装了 Chrome 就应当找到文件、版本要么读出来要么如实未知；没装的机器上跳过 */
    @Test
    public void aRealInstallationIsDetected() {
        ChromeLauncher.Detection d = ChromeLauncher.detect();
        org.junit.Assume.assumeTrue("本机没有安装 Chrome，跳过", d.found());
        assertTrue(d.path, new java.io.File(d.path).isFile());
        assertTrue(d.path, d.path.toLowerCase(java.util.Locale.ROOT).endsWith("chrome.exe"));
        assertTrue("版本要么读出来、要么如实未知", d.version == null || d.version.matches("\\d+(\\.\\d+){1,3}"));
        assertEquals("findChrome() 与探测是同一个结果", d.path, ChromeLauncher.findChrome());
    }
}
