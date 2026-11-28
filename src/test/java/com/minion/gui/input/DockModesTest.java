package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;
import org.junit.Test;

import static org.junit.Assert.*;

/** 输入舱底部：只读状态的文字规则与输入舱宽度规则，纯函数 */
public class DockModesTest {
    @Test public void theStatusNamesOnlyWhatIsStillInEffect() {
        assertNull("普通模式 + 逐次确认：不显示", DockModes.statusText(false, null, "default"));
        assertEquals("规划中", DockModes.statusText(false, ExecutionMode.PLAN, "default"));
        assertEquals("自动审批", DockModes.statusText(false, null, "auto"));
        assertEquals("完全授权", DockModes.statusText(false, null, "full"));
        assertEquals("两样同时成立用「 · 」连接", "规划中 · 自动审批", DockModes.statusText(false, ExecutionMode.PLAN, "auto"));
        for (ExecutionMode mode : new ExecutionMode[]{ExecutionMode.NORMAL, ExecutionMode.GOAL, ExecutionMode.REVIEW})
            assertNull(mode + " 不是规划：不显示", DockModes.statusText(false, mode, "default"));
    }

    @Test public void anArmedPlanIsNotShownWhileATaskIsRunning() {
        assertNull("武装的规划已被运行中的这条任务用掉", DockModes.statusText(true, ExecutionMode.PLAN, "default"));
        assertEquals("对话权限不受影响", "完全授权", DockModes.statusText(true, ExecutionMode.PLAN, "full"));
    }

    @Test public void inFlowModeTheComposerSharesTheReadingColumnWidth() {
        assertEquals("宽窗口：封顶到阅读列宽度", 880, DockModes.composerWidth(1400, true, 880, 500, 960), 0.001);
        assertEquals("窄窗口：铺满可用宽度", 600, DockModes.composerWidth(600, true, 880, 500, 960), 0.001);
        assertEquals("上限为 0 表示不设上限", 1400, DockModes.composerWidth(1400, true, 0, 500, 960), 0.001);
        assertEquals("过窄时保留最小宽度", 240, DockModes.composerWidth(100, true, 880, 500, 960), 0.001);
    }

    @Test public void classicModeKeepsTheGoldenRatioRuleUnchanged() {
        assertEquals(741.6, DockModes.composerWidth(1200, false, 880, 500, 960), 0.001);
        assertEquals("太窄时保持舒适宽度", 500, DockModes.composerWidth(600, false, 880, 500, 960), 0.001);
        assertEquals(960, DockModes.composerWidth(2000, false, 880, 500, 960), 0.001);
    }
}
