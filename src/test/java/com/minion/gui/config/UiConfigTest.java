package com.minion.gui.config;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

public class UiConfigTest {
    private static final String[] BOOL_PROPS = {
            UiConfig.SYS_BEAM, UiConfig.SYS_TASK_CAPSULE, UiConfig.SYS_RADIAL_THEME, UiConfig.SYS_MICRO_MOTION
    };
    private static final String[] ALL_PROPS = {
            UiConfig.SYS_STYLE, UiConfig.SYS_COMPLETED_READ, UiConfig.SYS_BEAM, UiConfig.SYS_TASK_CAPSULE,
            UiConfig.SYS_RADIAL_THEME, UiConfig.SYS_MICRO_MOTION
    };

    @Before public void clearBefore() { clearAll(); }
    @After public void clearAfter() { clearAll(); }

    private static void clearAll() {
        for (String p : ALL_PROPS) System.clearProperty(p);
        UiConfig.clearCache();
    }

    @Test public void defaultsAreModernDimAndFiveSwitchesTrue() {
        assertEquals("modern", UiConfig.styleMode());
        assertTrue(UiConfig.completedReadAsDim());
        assertTrue(UiConfig.beamEnabled());
        assertTrue(UiConfig.taskCapsuleEnabled());
        assertTrue(UiConfig.radialThemeEnabled());
        assertTrue(UiConfig.microMotionEnabled());
    }

    @Test public void styleModeClassicAndModernParsing() {
        System.setProperty(UiConfig.SYS_STYLE, "classic");
        UiConfig.clearCache();
        assertEquals("classic", UiConfig.styleMode());

        System.setProperty(UiConfig.SYS_STYLE, "  Classic  ");
        assertEquals("classic", UiConfig.styleMode());

        System.setProperty(UiConfig.SYS_STYLE, "MODERN");
        assertEquals("modern", UiConfig.styleMode());

        System.setProperty(UiConfig.SYS_STYLE, "something-else");
        assertEquals("modern", UiConfig.styleMode());
    }

    @Test public void completedReadHideAndDim() {
        System.setProperty(UiConfig.SYS_COMPLETED_READ, "hide");
        assertFalse(UiConfig.completedReadAsDim());
        System.setProperty(UiConfig.SYS_COMPLETED_READ, " HIDE ");
        assertFalse(UiConfig.completedReadAsDim());
        System.setProperty(UiConfig.SYS_COMPLETED_READ, "dim");
        assertTrue(UiConfig.completedReadAsDim());
        System.setProperty(UiConfig.SYS_COMPLETED_READ, "unknown-value");
        assertTrue(UiConfig.completedReadAsDim());
    }

    @Test public void booleanSwitchesFalseTrueAndInvalidTokens() {
        for (String prop : BOOL_PROPS) {
            for (String v : new String[]{"false", "0", "no", "off", " FALSE ", "Off", "nO"}) {
                System.setProperty(prop, v);
                assertFalse(prop + "=" + v, readSwitch(prop));
            }
            for (String v : new String[]{"true", "1", "yes", "on", " TRUE ", "On", "yEs"}) {
                System.setProperty(prop, v);
                assertTrue(prop + "=" + v, readSwitch(prop));
            }
            for (String v : new String[]{"banana", "2", "-1", ""}) {
                System.setProperty(prop, v);
                assertTrue("非法值回默认 true: " + prop + "=" + v, readSwitch(prop));
            }
            System.clearProperty(prop);
            assertTrue(readSwitch(prop));
        }
    }

    @Test public void parseBooleanHonoursExplicitDefaultValue() {
        assertFalse(UiConfig.parseBoolean(null, false));
        assertFalse(UiConfig.parseBoolean("invalid", false));
        assertTrue(UiConfig.parseBoolean("invalid", true));
        assertFalse(UiConfig.parseBoolean("off", true));
        assertTrue(UiConfig.parseBoolean("1", false));
    }

    private static boolean readSwitch(String prop) {
        if (UiConfig.SYS_BEAM.equals(prop)) return UiConfig.beamEnabled();
        if (UiConfig.SYS_TASK_CAPSULE.equals(prop)) return UiConfig.taskCapsuleEnabled();
        if (UiConfig.SYS_RADIAL_THEME.equals(prop)) return UiConfig.radialThemeEnabled();
        if (UiConfig.SYS_MICRO_MOTION.equals(prop)) return UiConfig.microMotionEnabled();
        throw new IllegalArgumentException(prop);
    }
}
