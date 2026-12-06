package com.minion.gui.layout;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ReadingWidthTest {
    @Test public void adaptiveUsesMostAvailableWidthAndCapsOnlyOnUltraWideScreens() {
        assertEquals(883.2, ReadingWidth.resolve(920, 880, true), 0.001);
        assertEquals(1100, ReadingWidth.resolve(1400, 880, true), 0.001);
        assertEquals(1100, ReadingWidth.resolve(2200, 880, true), 0.001);
        assertEquals(240, ReadingWidth.resolve(100, 880, true), 0.001);
    }

    @Test public void fixedModeKeepsLegacyMaximumIncludingFillWhenMaxIsZero() {
        assertEquals(880, ReadingWidth.resolve(1400, 880, false), 0.001);
        assertEquals(1400, ReadingWidth.resolve(1400, 0, false), 0.001);
        assertEquals(600, ReadingWidth.resolve(600, 880, false), 0.001);
    }
}
