package com.minion.gui.plugin;

import org.junit.Test;

import static org.junit.Assert.*;

/** 浏览器配置弹窗里不依赖 JavaFX 的部分：校验规则、两种模式的提示、给用户看的启动命令 */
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

    @Test
    public void notesTellTheTwoModesApart() {
        assertTrue(BrowserConfigDialog.noteText(false).contains("会被关闭"));
        assertTrue(BrowserConfigDialog.noteText(true).contains("不启动也不关闭"));
    }
}
