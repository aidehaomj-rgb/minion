package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;
import org.junit.Test;

import static org.junit.Assert.*;

/** 输入舱底部：只读状态「规划中」的文字规则与输入舱宽度规则，纯函数。
 *  权限级别与当前模型由输入框下方的权限下拉、模型下拉一直显示（2026-11-28 用户更正：只去掉三段式胶囊），这里不重复。 */
public class DockModesTest {
    @Test public void theStatusOnlyNamesAnArmedPlan() {
        assertNull("普通模式：不显示", DockModes.statusText(false, null));
        assertEquals("规划中", DockModes.statusText(false, ExecutionMode.PLAN));
        for (ExecutionMode mode : new ExecutionMode[]{ExecutionMode.NORMAL, ExecutionMode.GOAL, ExecutionMode.REVIEW})
            assertNull(mode + " 不是规划：不显示", DockModes.statusText(false, mode));
    }

    @Test public void anArmedPlanIsNotShownWhileATaskIsRunning() {
        assertNull("武装的规划已被运行中的这条任务用掉", DockModes.statusText(true, ExecutionMode.PLAN));
        assertNull(DockModes.statusText(true, null));
    }

    @Test public void inFlowModeTheComposerSharesTheReadingColumnWidth() {
        assertEquals("宽窗口：封顶到阅读列宽度", 880, DockModes.composerWidth(1400, true, 880, 500, 960), 0.001);
        assertEquals("窄窗口：铺满可用宽度", 600, DockModes.composerWidth(600, true, 880, 500, 960), 0.001);
        assertEquals("上限为 0 表示不设上限", 1400, DockModes.composerWidth(1400, true, 0, 500, 960), 0.001);
        assertEquals("过窄时保留最小宽度", 240, DockModes.composerWidth(100, true, 880, 500, 960), 0.001);
        assertEquals("自适应时与阅读列一起展开", 1344,
                DockModes.composerWidth(1400, true, 880, true, 500, 960), 0.001);
        assertEquals("自适应超宽屏封顶 1600px", 1600,
                DockModes.composerWidth(2200, true, 880, true, 500, 960), 0.001);
    }

    @Test public void classicModeKeepsTheGoldenRatioRuleUnchanged() {
        assertEquals(741.6, DockModes.composerWidth(1200, false, 880, 500, 960), 0.001);
        assertEquals("太窄时保持舒适宽度", 500, DockModes.composerWidth(600, false, 880, 500, 960), 0.001);
        assertEquals(960, DockModes.composerWidth(2000, false, 880, 500, 960), 0.001);
    }

    /** 护航开关不改写已经由 /plan 武装的 PLAN：关护航不会把它清成普通，开护航发消息也不会把它盖成 GOAL */
    @Test public void theEscortToggleLeavesAnArmedPlanAlone() {
        assertFalse(DockModes.escortApplies(ExecutionMode.PLAN));
        assertTrue(DockModes.escortApplies(null));
        for (ExecutionMode mode : new ExecutionMode[]{ExecutionMode.NORMAL, ExecutionMode.GOAL, ExecutionMode.REVIEW})
            assertTrue(mode + " 不是规划：护航照常生效", DockModes.escortApplies(mode));
    }
}
