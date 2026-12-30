package com.minion.core.config;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 2.4.46 工作区显示内容：本批 8 个新配置键四处一致（Config 读取方法、FeatureFlags 目录、config.properties、README），而且都有读取点 */
public class ConfigBrowserDisplayFlagsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String[][] KEYS = {
            {"browser.workspaceAutoShow.enabled", "true"},
            {"browser.mirrorLeaseFollowEnabled", "true"},
            {"browser.mirrorHiddenShotRecoverEnabled", "true"},
            {"browser.mirrorHiddenRetryMs", "4000"},
            {"browser.mirrorSessionSwitchFollowEnabled", "true"},
            {"browser.mirrorViewerSuspendedEnabled", "true"},
            {"ui.cursor.idleAnimation.enabled", "false"},
            {"browser.runtimeReceiptSessionScopeEnabled", "true"},
    };

    private static FeatureFlags.Flag flag(String key) {
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) if (key.equals(f.key)) return f;
        return null;
    }

    private static Properties template() throws Exception {
        Properties p = new Properties();
        InputStream in = ConfigBrowserDisplayFlagsTest.class.getResourceAsStream("/config.properties");
        assertNotNull("classpath 里应当有 config.properties", in);
        try { p.load(in); } finally { in.close(); }
        return p;
    }

    private Config freshConfig() throws Exception {
        return Config.load(tmp.newFolder().toPath());
    }

    @Test public void allEightKeysAreKnownAndWired() {
        for (String[] k : KEYS) {
            assertTrue("目录里应当有 " + k[0], FeatureFlags.known(k[0]));
            assertTrue("应当有读取点 " + k[0], FeatureFlags.wired(k[0]));
        }
    }

    @Test public void catalogRowsCarryTheDocumentedDefaultAndTakeEffectImmediately() {
        for (String[] k : KEYS) {
            FeatureFlags.Flag f = flag(k[0]);
            assertNotNull("目录里缺 " + k[0], f);
            assertEquals(k[0], k[1], f.legacyDefault);
            assertEquals("每次用到时现读，所以是立即：" + k[0], "立即", f.scope);
        }
        assertNull("没有多出没登记的键：retryMs 不是布尔开关的别名", flag("browser.mirrorHiddenRetryMs.enabled"));
    }

    @Test public void templatePropertiesMatchTheCatalog() throws Exception {
        Properties p = template();
        for (String[] k : KEYS) assertEquals(k[0], k[1], p.getProperty(k[0]));
    }

    @Test public void configGettersReturnTheDefaultsOnAFreshInstall() throws Exception {
        Config c = freshConfig();
        assertTrue(c.browserWorkspaceAutoShowEnabled());
        assertTrue(c.browserMirrorLeaseFollowEnabled());
        assertTrue(c.browserMirrorHiddenShotRecoverEnabled());
        assertEquals(4000, c.browserMirrorHiddenRetryMs());
        assertTrue(c.browserMirrorSessionSwitchFollowEnabled());
        assertTrue(c.browserMirrorViewerSuspendedEnabled());
        assertTrue(c.browserRuntimeReceiptSessionScopeEnabled());
        assertFalse("ui.cursor.idleAnimation.enabled 没有 Config 方法，走 FeatureFlags",
                new FeatureFlags(c).enabled("ui.cursor.idleAnimation.enabled"));
        assertEquals("true", new FeatureFlags(c).value("browser.workspaceAutoShow.enabled"));
    }

    @Test public void gettersFollowOverridesAndTheRetryIntervalIsClamped() throws Exception {
        Config c = freshConfig();
        c.setTransient("browser.workspaceAutoShow.enabled", "false");
        c.setTransient("browser.mirrorLeaseFollowEnabled", "false");
        c.setTransient("browser.mirrorHiddenShotRecoverEnabled", "false");
        c.setTransient("browser.mirrorSessionSwitchFollowEnabled", "false");
        c.setTransient("browser.mirrorViewerSuspendedEnabled", "false");
        c.setTransient("browser.runtimeReceiptSessionScopeEnabled", "false");
        c.setTransient("ui.cursor.idleAnimation.enabled", "true");
        assertFalse(c.browserWorkspaceAutoShowEnabled());
        assertFalse(c.browserMirrorLeaseFollowEnabled());
        assertFalse(c.browserMirrorHiddenShotRecoverEnabled());
        assertFalse(c.browserMirrorSessionSwitchFollowEnabled());
        assertFalse(c.browserMirrorViewerSuspendedEnabled());
        assertFalse(c.browserRuntimeReceiptSessionScopeEnabled());
        assertTrue(new FeatureFlags(c).enabled("ui.cursor.idleAnimation.enabled"));

        c.setTransient("browser.mirrorHiddenRetryMs", "6000");
        assertEquals(6000, c.browserMirrorHiddenRetryMs());
        c.setTransient("browser.mirrorHiddenRetryMs", "100");
        assertEquals("下限 1500", 1500, c.browserMirrorHiddenRetryMs());
        c.setTransient("browser.mirrorHiddenRetryMs", "999999");
        assertEquals("上限 15000", 15000, c.browserMirrorHiddenRetryMs());
        c.setTransient("browser.mirrorHiddenRetryMs", "abc");
        assertEquals("解析不出来回默认", 4000, c.browserMirrorHiddenRetryMs());
    }

    @Test public void readmeDocumentsAllEightKeysInPlainProse() throws Exception {
        File readme = new File("README.md");
        Assume.assumeTrue("不在仓库根目录运行时跳过", readme.isFile());
        String text = new String(Files.readAllBytes(readme.toPath()), StandardCharsets.UTF_8);
        for (String[] k : KEYS) assertTrue("README 应当提到 " + k[0], text.contains(k[0]));
        int at = text.indexOf("`browser.mirrorLeaseFollowEnabled`（默认 `true`");
        assertTrue("应当写成普通正文段落", at > 0);
        String line = text.substring(text.lastIndexOf('\n', at) + 1, at);
        assertFalse("不能写进 4 空格缩进的配置块", line.startsWith("    "));
    }
}
