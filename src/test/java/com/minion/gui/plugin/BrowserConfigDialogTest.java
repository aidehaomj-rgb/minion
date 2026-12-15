package com.minion.gui.plugin;

import com.minion.core.tools.browser.ChromeLauncher;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 浏览器配置弹窗里不依赖 JavaFX 的部分：校验规则、两种模式的提示、给用户看的启动命令、Chrome 探测结果那一行 */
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
        assertEquals("\"C:\\Chrome\\chrome.exe\" --remote-debugging-port=9333 --user-data-dir=\"D:\\oa-profile\"",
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
}
