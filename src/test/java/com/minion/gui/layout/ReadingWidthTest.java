package com.minion.gui.layout;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ReadingWidthTest {
    @Test public void adaptiveUsesMostOfTheAvailableWidth() {
        assertEquals(883.2, ReadingWidth.resolve(920, 880, true), 0.001);
        assertEquals(1344, ReadingWidth.resolve(1400, 880, true), 0.001);
        assertEquals(2112, ReadingWidth.resolve(2200, 880, true), 0.001);
        assertEquals(240, ReadingWidth.resolve(100, 880, true), 0.001);
    }

    /** 2026-12-14（用户：内网 1920 宽屏幕左右留空太多，要适应页面宽度）：对话列跟随对话区，不再停在某个宽度上 */
    @Test public void adaptiveColumnFollowsTheWindowInsteadOfStoppingAtAFixedWidth() {
        // 1920 宽窗口、侧栏 360：对话区 1528；以前停在 1100，左右各空出 200 多像素
        assertEquals(1466.88, ReadingWidth.resolve(1528, 880, true), 0.001);
        // 2560 宽窗口：同样跟随，不按 1600 或 1100 封顶
        assertEquals(2081.28, ReadingWidth.resolve(2168, 880, true), 0.001);
        // 更宽也不封顶
        assertEquals(3456, ReadingWidth.resolve(3600, 880, true), 0.001);
        // 自适应时旧的固定上限配置（880）不参与
        assertEquals(1466.88, ReadingWidth.resolve(1528, 0, true), 0.001);
    }

    @Test public void fixedModeKeepsLegacyMaximumIncludingFillWhenMaxIsZero() {
        assertEquals(880, ReadingWidth.resolve(1400, 880, false), 0.001);
        assertEquals(1400, ReadingWidth.resolve(1400, 0, false), 0.001);
        assertEquals(600, ReadingWidth.resolve(600, 880, false), 0.001);
    }
}
