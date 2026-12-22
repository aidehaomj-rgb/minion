package com.minion.gui.plugin;

import com.minion.core.tools.computeruse.ComputerUseConfig;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** B4：静态说明文案与代码默认字段一致；干净安装与历史显式配置双路径验证（全在 TemporaryFolder 临时目录）。 */
public class ConfigDefaultsVisibilityTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void factoryDefaultsInCodeAndStaticTextsMatch() {
        BrowserConfig b = new BrowserConfig();
        assertTrue(b.enabled);
        assertFalse(b.evalEnabled);
        assertTrue(b.screencast);
        assertTrue(b.auditEnabled);
        assertTrue(b.postActionReadback);
        assertTrue(b.closedLoopDiagnostics);

        ComputerUseConfig c = new ComputerUseConfig();
        assertFalse(c.enabled);
        assertTrue(c.borderOverlayEnabled);
        assertFalse(c.multiMonitorEnabled);
        assertTrue(c.postActionReadback);
        assertTrue(c.closedLoopDiagnostics);

        String bText = BrowserConfigDialog.defaultsSummaryText(b);
        assertTrue(bText, bText.contains("enabled=true") && bText.contains("evalEnabled=false")
                && bText.contains("浏览器启用") && bText.contains("显式保存的设置优先"));
        BrowserConfig customB = b.copy();
        customB.enabled = false; customB.evalEnabled = true; customB.postActionReadback = false; customB.closedLoopDiagnostics = false;
        assertTrue(BrowserConfigDialog.defaultsSummaryText(customB).contains("当前生效：浏览器关闭、网页脚本开、动作后读回关、闭环诊断关"));

        String cText = ComputerUseInfoDialog.defaultsSummaryText(c);
        assertTrue(cText, cText.contains("enabled=false") && cText.contains("borderOverlayEnabled=true")
                && cText.contains("multiMonitorEnabled=false") && cText.contains("桌面关闭") && cText.contains("显式保存的设置优先"));
        ComputerUseConfig customC = new ComputerUseConfig();
        customC.enabled = true; customC.borderOverlayEnabled = false; customC.multiMonitorEnabled = true;
        customC.postActionReadback = false; customC.closedLoopDiagnostics = false;
        assertTrue(ComputerUseInfoDialog.defaultsSummaryText(customC).contains("当前生效：桌面启用、边框提示子开关关、多屏开、动作后读回关、闭环诊断关"));

        assertEquals(customB.postActionReadback, customB.copy().postActionReadback);
        BrowserConfig merged = new BrowserConfig();
        merged.copyFrom(customB);
        assertFalse(merged.postActionReadback);
        assertFalse(merged.closedLoopDiagnostics);
        assertFalse(merged.enabled);
    }

    @Test public void cleanInstallDefaultsMatchAndExplicitHistoryIsNeverOverwritten() throws Exception {
        Path cleanDir = tmp.newFolder("clean-install").toPath();
        ToolStore clean = ToolStore.load(cleanDir, null, false);
        assertTrue(Files.isRegularFile(cleanDir.resolve("tools.json")));
        assertTrue(clean.browserConfig().enabled);
        assertFalse(clean.browserConfig().evalEnabled);
        assertTrue(clean.browserConfig().postActionReadback);
        assertTrue(clean.browserConfig().closedLoopDiagnostics);
        assertFalse(clean.computerUseConfig().enabled);
        assertTrue(clean.computerUseConfig().borderOverlayEnabled);
        assertFalse(clean.computerUseConfig().multiMonitorEnabled);
        assertTrue(clean.computerUseConfig().postActionReadback);
        assertTrue(clean.computerUseConfig().closedLoopDiagnostics);

        // 旧版本 tools.json：没有新闭环键 → 新键回落默认 true；用户显式开关原样保留
        Path oldDir = tmp.newFolder("old-tools").toPath();
        Files.write(oldDir.resolve("tools.json"),
                "{\"browser\":{\"enabled\":false,\"path\":\"C:/chrome109/chrome.exe\"},\"computerUse\":{\"enabled\":true,\"multiMonitorEnabled\":true}}".getBytes(StandardCharsets.UTF_8));
        ToolStore oldLoaded = ToolStore.load(oldDir, null, false);
        assertFalse(oldLoaded.browserConfig().enabled);
        assertEquals("C:/chrome109/chrome.exe", oldLoaded.browserConfig().path);
        assertTrue("旧文件未保存 postActionReadback 时按默认开", oldLoaded.browserConfig().postActionReadback);
        assertTrue(oldLoaded.browserConfig().closedLoopDiagnostics);
        assertTrue(oldLoaded.computerUseConfig().enabled);
        assertTrue(oldLoaded.computerUseConfig().multiMonitorEnabled);

        // 用户显式关闭新开关也原样保留不被默认覆盖
        Path explicitDir = tmp.newFolder("explicit-switches").toPath();
        Files.write(explicitDir.resolve("tools.json"),
                "{\"browser\":{\"enabled\":false,\"postActionReadback\":false,\"closedLoopDiagnostics\":false},\"computerUse\":{\"enabled\":true,\"postActionReadback\":false,\"closedLoopDiagnostics\":false,\"borderOverlayEnabled\":false}}".getBytes(StandardCharsets.UTF_8));
        ToolStore explicit = ToolStore.load(explicitDir, null, false);
        assertFalse(explicit.browserConfig().enabled);
        assertFalse(explicit.browserConfig().postActionReadback);
        assertFalse(explicit.browserConfig().closedLoopDiagnostics);
        assertTrue(explicit.computerUseConfig().enabled);
        assertFalse(explicit.computerUseConfig().postActionReadback);
        assertFalse(explicit.computerUseConfig().closedLoopDiagnostics);
        assertFalse(explicit.computerUseConfig().borderOverlayEnabled);
    }
}
