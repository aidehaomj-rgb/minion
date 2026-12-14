package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;
import org.junit.Test;

import static org.junit.Assert.*;

/** 输入舱底部：只读状态「规划中」的文字规则与输入舱宽度规则，纯函数。
 *  权限级别与当前模型由输入框下方的权限下拉、模型下拉一直显示（2026-11-28 用户更正：只去掉三段式胶囊），这里不重复。 */
public class DockModesTest {
    @Test public void theStatusNamesEveryArmedModeExceptNormal() {
        assertNull("普通模式：不显示", DockModes.statusText(false, null));
        assertNull(DockModes.statusText(false, ExecutionMode.NORMAL));
        assertEquals("规划中", DockModes.statusText(false, ExecutionMode.PLAN));
        // 2026-12-03（用户定）：/goal、/review 武装后同样显示状态
        assertEquals("目标推进中", DockModes.statusText(false, ExecutionMode.GOAL));
        assertEquals("审查中", DockModes.statusText(false, ExecutionMode.REVIEW));
    }

    @Test public void anArmedModeIsNotShownWhileATaskIsRunning() {
        for (ExecutionMode mode : ExecutionMode.values())
            assertNull("武装的 " + mode + " 已被运行中的这条任务用掉", DockModes.statusText(true, mode));
        assertNull(DockModes.statusText(true, null));
    }

    @Test public void inFlowModeTheComposerSharesTheReadingColumnWidth() {
        assertEquals("宽窗口：封顶到阅读列宽度", 880, DockModes.composerWidth(1400, true, 880, 500, 960), 0.001);
        assertEquals("窄窗口：铺满可用宽度", 600, DockModes.composerWidth(600, true, 880, 500, 960), 0.001);
        assertEquals("上限为 0 表示不设上限", 1400, DockModes.composerWidth(1400, true, 0, 500, 960), 0.001);
        assertEquals("过窄时保留最小宽度", 240, DockModes.composerWidth(100, true, 880, 500, 960), 0.001);
        assertEquals("自适应时与阅读列一起展开", 1344,
                DockModes.composerWidth(1400, true, 880, true, 500, 960), 0.001);
        assertEquals("自适应时跟随对话区宽度，不再封顶", 2112,
                DockModes.composerWidth(2200, true, 880, true, 500, 960), 0.001);
        // 2026-12-14（用户：内网 1920 宽屏幕左右留空太多）：输入舱与阅读列同宽，不再停在 1100
        assertEquals("1920 宽窗口的输入舱铺到对话区", 1466.88,
                DockModes.composerWidth(1528, true, 880, true, 500, 960), 0.001);
    }

    @Test public void classicModeKeepsTheGoldenRatioRuleUnchanged() {
        assertEquals(741.6, DockModes.composerWidth(1200, false, 880, 500, 960), 0.001);
        assertEquals("太窄时保持舒适宽度", 500, DockModes.composerWidth(600, false, 880, 500, 960), 0.001);
        assertEquals(960, DockModes.composerWidth(2000, false, 880, 500, 960), 0.001);
    }
}
