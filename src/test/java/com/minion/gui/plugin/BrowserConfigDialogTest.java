package com.minion.gui.plugin;

import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 浏览器配置弹窗里不依赖 JavaFX 的部分：校验规则、两种模式的提示、给用户看的启动命令、Chrome 探测结果那一行、「启动浏览器」的参数和结果提示 */
public class BrowserConfigDialogTest {

    @Test
    public void validationKeepsTheOldRulesAndAllowsABlankPathInAttachMode() {
        assertEquals("", BrowserConfigDialog.validate("C:\\chrome.exe", false, "9222", "30000"));
        assertEquals("附着模式不需要浏览器路径", "", BrowserConfigDialog.validate("", true, "9222", "30000"));
        assertEquals("调试端口必须是正整数，未保存", BrowserConfigDialog.validate("C:\\chrome.exe", false, "abc", "30000"));
        assertEquals("超时(ms) 必须是正整数，未保存", BrowserConfigDialog.validate("", true, "9222", "0"));
    }

    @Test
    public void attachCommandFollowsTheFieldsAndUsesAbsoluteProfileDir() {
        String keep = " --disable-backgrounding-occluded-windows --disable-renderer-backgrounding --disable-background-timer-throttling"
                + " --disable-features=CalculateNativeWinOcclusion " + com.minion.core.tools.browser.ChromeLauncher.AUTOMATION_COMPAT_FLAG;
        assertEquals("\"C:\\Chrome\\chrome.exe\" --remote-debugging-port=9333 --user-data-dir=\"D:\\oa-profile\"" + keep,
                BrowserConfigDialog.attachCommandFor("C:\\Chrome\\chrome.exe", "9333", "D:\\oa-profile"));
        assertEquals("端口不合法时不给命令", "", BrowserConfigDialog.attachCommandFor("C:\\Chrome\\chrome.exe", "abc", ""));
        // 默认目录是相对路径：给用户粘贴到命令行里用的必须是绝对路径
        String fallback = BrowserConfigDialog.attachCommandFor("", "9222", "");
        assertTrue(fallback, fallback.contains("--remote-debugging-port=9222"));
        assertTrue(fallback, fallback.contains("--user-data-dir=\"") && !fallback.contains("--user-data-dir=\"./.minion"));
    }

    /** 弹窗顶上那行探测结果（BR1）：版本、路径、比内网基线（109）老时带警告；没找到就说没找到并指路；不承诺下载/升级 */
    @Test
    public void detectionLineTellsVersionPathAndOutdatedChromeApart() {
        assertTrue(BrowserConfigDialog.detectionText(null).startsWith("没有探测到 Chrome"));
        assertTrue(BrowserConfigDialog.detectionText(ChromeLauncher.Detection.known(null, null)).contains("点「浏览…」选择 chrome.exe"));
        String fresh = BrowserConfigDialog.detectionText(ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", "109.0.5414.120"));
        assertFalse(fresh, fresh.contains("低于内网基线"));
        String old = BrowserConfigDialog.detectionText(ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", "108.0.5359.99"));
        assertTrue(old, old.contains("Chrome 108.0.5359.99，低于内网基线 109"));
        assertTrue(old, old.contains("C:\\Chrome\\chrome.exe"));
        assertTrue(old, old.contains("不会自动下载或升级浏览器"));
    }

    /** 没找到 Chrome、但本机有 Edge：只提一句它在哪，不替用户选（探测走真代码，「外面」换成只会回答「有 msedge.exe」的替身） */
    @Test
    public void detectionLineMentionsEdgeWithoutChoosingIt() {
        ChromeLauncher.Detection d = ChromeLauncher.detect(new ChromeLauncher.Probes() {
            @Override public boolean isFile(String path) { return path.endsWith("msedge.exe"); }
            @Override public String env(String name) { return null; }
            @Override public String property(String name) { return null; }
            @Override public String registry(String key, String value) { return null; }
            @Override public List<String> directories(String dir) { return Collections.<String>emptyList(); }
        });
        String shown = BrowserConfigDialog.detectionText(d);
        assertTrue(shown, shown.startsWith("没有探测到 Chrome"));
        assertTrue(shown, shown.contains("本机有 Edge") && shown.contains("msedge.exe"));
    }

    /** 弹窗策略下拉框（BR3）：三个选项和 tools.json 里的值来回对得上；不认识的一律回到 ask */
    @Test
    public void dialogPolicyChoicesMapBothWays() {
        assertEquals("ask", BrowserConfigDialog.dialogPolicyOf(BrowserConfigDialog.DIALOG_CHOICES[0]));
        assertEquals("accept", BrowserConfigDialog.dialogPolicyOf(BrowserConfigDialog.DIALOG_CHOICES[1]));
        assertEquals("dismiss", BrowserConfigDialog.dialogPolicyOf(BrowserConfigDialog.DIALOG_CHOICES[2]));
        for (String policy : new String[]{"ask", "accept", "dismiss"})
            assertEquals(policy, BrowserConfigDialog.dialogPolicyOf(BrowserConfigDialog.dialogChoiceOf(policy)));
        assertEquals("ask", BrowserConfigDialog.dialogPolicyOf(BrowserConfigDialog.dialogChoiceOf("nonsense")));
        assertEquals("ask", BrowserConfigDialog.dialogPolicyOf(BrowserConfigDialog.dialogChoiceOf(null)));
        assertEquals("ask", BrowserConfigDialog.dialogPolicyOf(null));
    }

    /** 站点策略 / 危险动作三个框（BR8）：写错了保存前拦下来并说清哪一项；空的、对的都放行 */
    @Test
    public void policyBoxesAreCheckedBeforeSaving() {
        assertEquals("", BrowserConfigDialog.policyProblem("", "", ""));
        assertEquals("", BrowserConfigDialog.policyProblem(null, null, null));
        assertEquals("", BrowserConfigDialog.policyProblem("http://oa.corp, http://sso.corp:8080", "http://bad.corp", "删除, css=button.danger"));
        String sites = BrowserConfigDialog.policyProblem("oa.corp", "", "css=");
        assertTrue(sites, sites.startsWith("站点清单有误，未保存：") && sites.contains("oa.corp") && sites.contains("allowedOrigins"));
        assertTrue(BrowserConfigDialog.policyProblem("", "oa.corp", "").contains("deniedOrigins"));
        String danger = BrowserConfigDialog.policyProblem("", "", "css=");
        assertTrue(danger, danger.startsWith("危险动作清单有误，未保存：") && danger.contains("css="));
        assertTrue("只写错危险动作清单不影响站点清单的判断", BrowserConfigDialog.policyProblem("http://oa.corp", "", "css=").startsWith("危险动作清单有误"));
    }

    @Test
    public void notesTellTheTwoModesApart() {
        assertTrue(BrowserConfigDialog.noteText(false).contains("会被关闭"));
        assertTrue(BrowserConfigDialog.noteText(true).contains("不启动也不关闭"));
    }

    /** 内网浏览器方案 BR9：「启动浏览器」之后的两句话——启动了就告诉用户去登录（minion 不替他登录）；端口上本来就有就没再启动 */
    @Test
    public void launchResultSaysWhetherItStartedAndWhatTheUserShouldDoNext() {
        String started = BrowserConfigDialog.launchResultText(true, 9333, "109.0.5414.120");
        assertTrue(started, started.contains("已启动") && started.contains("9333") && started.contains("109.0.5414.120"));
        assertTrue(started, started.contains("登录一次") && started.contains("用户数据目录") && started.contains("不会替你登录"));
        String already = BrowserConfigDialog.launchResultText(false, 9333, null);
        assertTrue(already, already.contains("已经有 Chrome 在运行") && already.contains("没有再启动"));
        assertFalse(already, already.contains("版本"));
    }

    /** 「启动浏览器」用的启动器：有界面（给人登录用）、按弹窗里填的端口和用户数据目录，目录空着用默认的 */
    @Test
    public void theLaunchButtonStartsAHeadedInstanceWithTheDialogsPortAndProfile() {
        ChromeLauncher launcher = BrowserConfigDialog.launcherFor("  C:\\chrome\\chrome.exe  ", 9333, " C:\\profiles\\oa ");
        List<String> command = launcher.attachCommand("C:\\chrome\\chrome.exe");
        assertEquals(Arrays.asList("C:\\chrome\\chrome.exe", "--remote-debugging-port=9333",
                "--user-data-dir=" + Paths.get("C:\\profiles\\oa").toAbsolutePath(), "--no-first-run", "--no-default-browser-check",
                "--disable-backgrounding-occluded-windows", "--disable-renderer-backgrounding", "--disable-background-timer-throttling",
                "--disable-features=CalculateNativeWinOcclusion", com.minion.core.tools.browser.ChromeLauncher.AUTOMATION_COMPAT_FLAG), command);
        assertEquals("目录空着用默认的", "--user-data-dir=" + Paths.get("./.minion/browser-profile").toAbsolutePath(),
                BrowserConfigDialog.launcherFor("", 1, "").attachCommand("x").get(2));
    }

    /** 站点并发锁那一框（内网浏览器方案 BR10）：0 = 不加锁，正整数是写动作最多等多少毫秒；空的、负数、不是数字都在保存前拦下来 */
    @Test
    public void theSiteLockBoxTakesZeroOrAWholeNumberOfMilliseconds() {
        assertEquals("", BrowserConfigDialog.siteLockProblem("0"));
        assertEquals("", BrowserConfigDialog.siteLockProblem(" 30000 "));
        assertEquals("", BrowserConfigDialog.siteLockProblem("500"));
        assertTrue(BrowserConfigDialog.siteLockProblem("").contains("站点并发锁"));
        assertTrue(BrowserConfigDialog.siteLockProblem("-1").contains("0 = 不加锁"));
        assertTrue(BrowserConfigDialog.siteLockProblem("abc").contains("未保存"));
        assertTrue(BrowserConfigDialog.siteLockProblem("1.5").contains("未保存"));
        assertTrue(BrowserConfigDialog.siteLockProblem(null).contains("未保存"));
    }

    /** 高级配置那一块（内网浏览器方案 BR11）：全是默认值时收着；任何一项不是默认值就默认展开 */
    @Test
    public void theAdvancedSectionIsCollapsedOnlyWhileEverythingInItIsDefault() {
        assertTrue(BrowserConfigDialog.advancedIsDefault(null));
        BrowserConfig fresh = new BrowserConfig();
        assertTrue(BrowserConfigDialog.advancedIsDefault(fresh));
        fresh.dialogPolicy = " ask ";
        assertTrue("ask 就是默认", BrowserConfigDialog.advancedIsDefault(fresh));
        String[][] changed = {{"dialogPolicy", "accept"}, {"allowedOrigins", "http://oa.corp"}, {"deniedOrigins", "http://bad.corp"},
                {"dangerousPatterns", "删除"}, {"auditEnabled", "false"}, {"siteLockTimeoutMs", "30000"}, {"downloadDir", "downloads/oa"},
                {"screencast", "false"}};
        for (String[] field : changed) {
            BrowserConfig c = new BrowserConfig();
            if (field[0].equals("dialogPolicy")) c.dialogPolicy = field[1];
            else if (field[0].equals("allowedOrigins")) c.allowedOrigins = field[1];
            else if (field[0].equals("deniedOrigins")) c.deniedOrigins = field[1];
            else if (field[0].equals("dangerousPatterns")) c.dangerousPatterns = field[1];
            else if (field[0].equals("auditEnabled")) c.auditEnabled = false;
            else if (field[0].equals("siteLockTimeoutMs")) c.siteLockTimeoutMs = 30000;
            else if (field[0].equals("screencast")) c.screencast = false;   // 内网浏览器方案 BR13：实时画面出厂开着，关掉算改过
            else c.downloadDir = field[1];
            assertFalse(field[0] + " 不是默认值：要默认展开", BrowserConfigDialog.advancedIsDefault(c));
        }
    }

    /** 下载目录那一框（留空 = 工作区下的 browser-downloads；不能含 ..）和弹窗顶上「端口上有没有 Chrome」那一行（内网浏览器方案 BR11） */
    @Test
    public void theDownloadDirBoxAndTheListeningLine() {
        assertEquals("", BrowserConfigDialog.downloadDirProblem(""));
        assertEquals("", BrowserConfigDialog.downloadDirProblem("  "));
        assertEquals("", BrowserConfigDialog.downloadDirProblem(" downloads/oa "));
        assertEquals("", BrowserConfigDialog.downloadDirProblem(null));
        assertEquals("名字里带两个点不算", "", BrowserConfigDialog.downloadDirProblem("downloads/v2..draft"));
        assertTrue(BrowserConfigDialog.downloadDirProblem("../outside").contains("工作区"));
        assertTrue(BrowserConfigDialog.downloadDirProblem("a/..").contains("未保存"));
        assertTrue(BrowserConfigDialog.downloadDirProblem("a\\..\\b").contains("工作区"));
        assertTrue(BrowserConfigDialog.downloadDirProblem("..\\x").contains("未保存"));
        assertTrue(BrowserConfigDialog.downloadDirProblem("downloads/" + '\0' + "x").contains("非法字符"));
        String listening = BrowserConfigDialog.listeningText(9222, "109.0.5414.120");
        assertTrue(listening, listening.contains("9222") && listening.contains("有 Chrome 在监听") && listening.contains("109.0.5414.120"));
        assertTrue(BrowserConfigDialog.listeningText(9222, null).contains("有 Chrome 在监听"));
        String not = BrowserConfigDialog.notListeningText(9333);
        assertTrue(not, not.contains("9333") && not.contains("没有 Chrome 在监听") && not.contains("启动浏览器"));
    }

    /** 连点两下「启动浏览器」：上一次还没回来时第二次不起（否则第二个实例会因为用户数据目录被占着马上退出，报出来还像是启动失败）；回来了再点才起 */
    @Test
    public void aSecondClickWhileTheFirstLaunchIsStillRunningDoesNotStartAnother() {
        try {
            String first = BrowserConfigDialog.launchStartText(9333);
            assertTrue(first, first.contains("正在启动") && first.contains("9333"));
            assertNull("上一次还在跑：这次不起", BrowserConfigDialog.launchStartText(9333));
            assertTrue(BrowserConfigDialog.launchBusyText(9333).contains("正在启动") && BrowserConfigDialog.launchBusyText(9333).contains("请稍等"));
        } finally {
            BrowserConfigDialog.launchFinished();   // 启动线程结束时做的也是这一句
        }
        String again = BrowserConfigDialog.launchStartText(9333);
        assertTrue("上一次回来了之后再点：起", again != null && again.contains("正在启动"));
        BrowserConfigDialog.launchFinished();
    }
}
