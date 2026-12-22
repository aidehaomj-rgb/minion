package com.minion.gui.dialog;

import org.junit.Test;
import static org.junit.Assert.*;

public class AboutOfflineTest {
    @Test public void offlineAboutShowsRuntimeWithoutStaleReleaseOrPersonalContact() throws Exception {
        java.util.List<String> lines = SettingsDialog.aboutText();
        assertEquals(3, lines.size());
        assertEquals("Minion · 离线桌面工作台", lines.get(0));
        assertEquals("应用版本：2.4.32 · Java 8 + JavaFX", lines.get(1));
        assertEquals("开发者：黄埔海关 张敏杰", lines.get(2));
        assertEquals("开发者：黄埔海关 张敏杰", com.minion.core.BuildInfo.DEVELOPER_CREDIT);
        assertEquals("2.4.32", com.minion.core.BuildInfo.VERSION);
        StringBuilder text=new StringBuilder();
        for(String line:lines)text.append(line).append('\n');
        String fullText = text.toString();
        String credit = com.minion.core.BuildInfo.DEVELOPER_CREDIT;
        int firstCredit = fullText.indexOf(credit);
        assertTrue(firstCredit >= 0);
        assertEquals(firstCredit, fullText.lastIndexOf(credit));
        assertTrue(fullText.contains("Java 8"));
        assertFalse(text.toString().contains("V57开发版"));
        assertFalse(text.toString().contains("@"));
        assertFalse(text.toString().contains("联系方式"));
        assertFalse(text.toString().contains("作者："));
    }
}
