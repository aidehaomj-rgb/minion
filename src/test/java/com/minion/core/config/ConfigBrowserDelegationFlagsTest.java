package com.minion.core.config;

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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertNull;

/**
 * 2.4.46 委托批的两个新配置键四处一致（Config 读取方法、FeatureFlags 目录、config.properties、README），
 * 都有读取点，而且生产代码真的读了它们。
 */
public class ConfigBrowserDelegationFlagsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String INHERIT = "browser.childInheritParentTab.enabled";
    private static final String PREVIEW_SYNC = "browser.workspacePreviewSyncEnabled";

    private static FeatureFlags.Flag flag(String key) {
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) if (key.equals(f.key)) return f;
        return null;
    }

    private static String source(String path) throws Exception {
        File file = new File(path);
        org.junit.Assume.assumeTrue("不在仓库根目录运行时跳过", file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private Config freshConfig() throws Exception {
        return Config.load(tmp.newFolder().toPath());
    }

    @Test public void bothKeysAreKnownAndWired() {
        for (String key : new String[]{INHERIT, PREVIEW_SYNC}) {
            assertTrue("目录里应当有 " + key, FeatureFlags.known(key));
            assertTrue("应当有读取点 " + key, FeatureFlags.wired(key));
        }
        assertNull("没有意外多出别名键", flag(INHERIT + ".enabled"));
    }

    @Test public void catalogRowsCarryTrueAndTakeEffectImmediately() {
        for (String key : new String[]{INHERIT, PREVIEW_SYNC}) {
            FeatureFlags.Flag f = flag(key);
            assertNotNull("目录里缺 " + key, f);
            assertEquals(key, "true", f.legacyDefault);
            assertEquals("每次用到时现读，所以是立即：" + key, "立即", f.scope);
        }
    }

    @Test public void theTemplateShipsBothSwitchesOn() throws Exception {
        Properties p = new Properties();
        InputStream in = ConfigBrowserDelegationFlagsTest.class.getResourceAsStream("/config.properties");
        assertNotNull("classpath 里应当有 config.properties", in);
        try { p.load(in); } finally { in.close(); }
        assertEquals("true", p.getProperty(INHERIT));
        assertEquals("true", p.getProperty(PREVIEW_SYNC));
    }

    @Test public void configGettersDefaultToTrueAndFollowOverrides() throws Exception {
        Config c = freshConfig();
        assertTrue(c.browserChildInheritParentTabEnabled());
        assertTrue(c.browserWorkspacePreviewSyncEnabled());
        assertEquals("true", new FeatureFlags(c).value(INHERIT));
        assertEquals("true", new FeatureFlags(c).value(PREVIEW_SYNC));

        c.setTransient(INHERIT, "false");
        c.setTransient(PREVIEW_SYNC, "false");
        assertFalse(c.browserChildInheritParentTabEnabled());
        assertFalse(c.browserWorkspacePreviewSyncEnabled());

        c.setTransient(INHERIT, "TRUE");
        c.setTransient(PREVIEW_SYNC, "yes");
        assertTrue("不分大小写的 true 照旧认", c.browserChildInheritParentTabEnabled());
        assertFalse("不是 true 的一律按关", c.browserWorkspacePreviewSyncEnabled());
    }

    @Test public void productionCodeReadsBothSwitches() throws Exception {
        String facade = source("src/main/java/com/minion/core/agent/ChildOrchestrationFacade.java");
        assertTrue(facade.contains("config().browserChildInheritParentTabEnabled()"));
        assertTrue("开关值真的进了委托判定", facade.contains("shouldDelegateBuiltinBrowserChild(root, child.id, child.subagentType,"));
        String window = source("src/main/java/com/minion/gui/MainWindow.java");
        assertTrue(window.contains("cfg.browserWorkspacePreviewSyncEnabled()"));
        assertTrue("切对话的那段分支真的用了这个判定", window.contains("shouldSyncPreviewOnSwitch(workspaceCfg,"));
    }

    @Test public void theReadmeExplainsBothSwitchesInPlainProse() throws Exception {
        String readme = source("README.md");
        assertTrue(readme.contains(INHERIT));
        assertTrue(readme.contains(PREVIEW_SYNC));
        int at = readme.indexOf(INHERIT);
        assertTrue("写清了默认值和关掉后的回退", readme.substring(at, Math.min(readme.length(), at + 260)).contains("默认 `true`"));
        assertTrue(readme.contains("写 `false` 关掉"));
        for (String line : readme.split("\n"))
            assertFalse("不写 4 空格缩进的 key=value 配置块：" + line, line.startsWith("    " + INHERIT + "=") || line.startsWith("    " + PREVIEW_SYNC + "="));
    }
}
