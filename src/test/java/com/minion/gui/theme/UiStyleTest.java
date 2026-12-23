package com.minion.gui.theme;

import com.minion.core.config.Config;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.Assert.*;

/** UiStyle 开关优先级与 classic 唯一回退词规则。 */
public class UiStyleTest {

    private String savedProp;
    private Object savedAppConfig;
    private Field configField;
    private Path tempDir;

    @Before public void setUp() throws Exception {
        savedProp = System.getProperty(UiStyle.PROPERTY);
        configField = com.minion.gui.MinionApp.class.getDeclaredField("config");
        configField.setAccessible(true);
        savedAppConfig = configField.get(null);
        System.clearProperty(UiStyle.PROPERTY);
        UiStyle.reload();
    }

    @After public void tearDown() throws Exception {
        if (savedProp == null) System.clearProperty(UiStyle.PROPERTY);
        else System.setProperty(UiStyle.PROPERTY, savedProp);
        configField.set(null, savedAppConfig);
        UiStyle.reload();
        if (tempDir != null) {
            Files.deleteIfExists(tempDir.resolve(Config.EXTERNAL_FILE_NAME));
            Files.deleteIfExists(tempDir);
        }
    }

    @Test public void defaultAndUnknownValuesAreModernOnlyClassicFallsBack() {
        try {
            configField.set(null, null);
            UiStyle.reload();
            assertTrue("未配置时默认 modern", UiStyle.isModern());

            System.setProperty(UiStyle.PROPERTY, "modern");
            assertTrue(UiStyle.isModern());
            System.setProperty(UiStyle.PROPERTY, " something-else ");
            assertTrue(UiStyle.isModern());
            System.setProperty(UiStyle.PROPERTY, "");
            assertTrue("空字符串也非 classic，按 modern 处理", UiStyle.isModern());

            for (String classic : new String[]{"classic", " Classic ", "CLASSIC"}) {
                System.setProperty(UiStyle.PROPERTY, classic);
                UiStyle.reload();
                assertFalse("classic 忽略大小写与空白: " + classic, UiStyle.isModern());
            }
            System.clearProperty(UiStyle.PROPERTY);
            assertTrue(UiStyle.isModern());
        } catch (Exception e) {
            fail(e.toString());
        }
    }

    @Test public void systemPropertyBeatsConfigAndReloadRefreshesConfig() throws Exception {
        tempDir = Files.createTempDirectory("minion-uistyle-test");
        Config config = Config.load(tempDir);
        config.set("ui.style", "classic");
        configField.set(null, config);
        UiStyle.reload();
        assertFalse("配置 ui.style=classic 回 classic", UiStyle.isModern());

        System.setProperty(UiStyle.PROPERTY, "modern");
        assertTrue("系统属性 modern 覆盖配置 classic", UiStyle.isModern());

        System.clearProperty(UiStyle.PROPERTY);
        assertFalse(UiStyle.isModern());
        config.set("ui.style", "modern");
        assertFalse("未 reload 前仍用缓存值", UiStyle.isModern());
        UiStyle.reload();
        assertTrue("reload 后重新读取配置", UiStyle.isModern());
    }

    @Test public void bundledConfigPropertiesDeclareBothUiKeys() throws Exception {
        try (InputStream in = UiStyle.class.getResourceAsStream("/config.properties")) {
            assertNotNull(in);
            Properties props = new Properties();
            props.load(in);
            assertEquals("modern", props.getProperty("ui.style"));
            assertEquals("dim", props.getProperty("ui.sessionMark.completedRead"));
        }
    }
}
