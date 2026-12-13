package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * WP13 两项开关的配置读取（agent.resumeOnChildReturn、agent.noProgressReminder.*）：出厂关、非法取值按关、阈值夹在合理范围内。
 */
public class ChildReturnSettingsConfigTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Config config(String external) throws IOException {
        Path dir = tmp.newFolder().toPath();
        if (external != null) Files.write(dir.resolve("config.properties"), external.getBytes(StandardCharsets.UTF_8));
        return Config.load(dir);
    }

    @Test public void factoryValuesAreOff() throws Exception {
        Config config = config(null);
        assertFalse(config.resumeOnChildReturn());
        assertEquals("off", config.noProgressReminder());
        assertEquals(15L, config.noProgressReminderFirstMinutes());
        assertEquals(240L, config.noProgressReminderMaxMinutes());
    }

    @Test public void theConfiguredValuesAreRead() throws Exception {
        Config config = config("agent.resumeOnChildReturn=true\nagent.noProgressReminder=UI\n"
                + "agent.noProgressReminder.firstMinutes=7\nagent.noProgressReminder.maxMinutes=90\n");
        assertTrue(config.resumeOnChildReturn());
        assertEquals("大小写、首尾空白不计较", "ui", config.noProgressReminder());
        assertEquals(" model ", "model", config("agent.noProgressReminder= model ").noProgressReminder());
        assertEquals(7L, config.noProgressReminderFirstMinutes());
        assertEquals(90L, config.noProgressReminderMaxMinutes());
    }

    @Test public void unknownValuesMeanOffAndThresholdsAreClamped() throws Exception {
        Config config = config("agent.resumeOnChildReturn=yes\nagent.noProgressReminder=sometimes\n"
                + "agent.noProgressReminder.firstMinutes=0\nagent.noProgressReminder.maxMinutes=20000\n");
        assertFalse("布尔键只认 true", config.resumeOnChildReturn());
        assertEquals("不认识的档位按关", "off", config.noProgressReminder());
        assertEquals("首次阈值夹 1..1440 分钟", 1L, config.noProgressReminderFirstMinutes());
        assertEquals("最大间隔夹 1..10080 分钟", 10080L, config.noProgressReminderMaxMinutes());
        Config huge = config("agent.noProgressReminder.firstMinutes=99999\nagent.noProgressReminder.maxMinutes=abc\n");
        assertEquals(1440L, huge.noProgressReminderFirstMinutes());
        assertEquals("读不了的数按出厂值", 240L, huge.noProgressReminderMaxMinutes());
    }
}
