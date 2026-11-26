package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;
import org.junit.Test;

import static org.junit.Assert.*;

/** 指挥舱（路线图 T11）：三态胶囊的状态规则与输入舱宽度规则，纯函数 */
public class DockModesTest {
    @Test public void theHighlightedSegmentFollowsTheRealState() {
        assertEquals(DockModes.Mode.CHAT, DockModes.of(null, "default"));
        assertEquals(DockModes.Mode.PLAN, DockModes.of(ExecutionMode.PLAN, "default"));
        assertEquals("规划是用户刚下的明确指令，优先于对话权限", DockModes.Mode.PLAN, DockModes.of(ExecutionMode.PLAN, "full"));
        assertEquals(DockModes.Mode.AUTO, DockModes.of(null, "auto"));
        assertEquals(DockModes.Mode.AUTO, DockModes.of(null, "full"));
        assertEquals("目标/审查模式不归胶囊管，按对话权限显示", DockModes.Mode.CHAT, DockModes.of(ExecutionMode.GOAL, "default"));
        assertEquals(DockModes.Mode.AUTO, DockModes.of(ExecutionMode.REVIEW, "auto"));
    }

    @Test public void clickingTheCurrentSegmentDoesNothing() {
        assertTrue(DockModes.isNoop(DockModes.Mode.CHAT, DockModes.Mode.CHAT));
        assertFalse(DockModes.isNoop(DockModes.Mode.CHAT, DockModes.Mode.AUTO));
    }

    @Test public void leavingPlanOnlyCancelsAnArmedPlan() {
        assertTrue(DockModes.leavesPlan(DockModes.Mode.CHAT, ExecutionMode.PLAN));
        assertTrue(DockModes.leavesPlan(DockModes.Mode.AUTO, ExecutionMode.PLAN));
        assertFalse("点规划本身不取消", DockModes.leavesPlan(DockModes.Mode.PLAN, ExecutionMode.PLAN));
        assertFalse("目标模式不动", DockModes.leavesPlan(DockModes.Mode.CHAT, ExecutionMode.GOAL));
        assertFalse(DockModes.leavesPlan(DockModes.Mode.CHAT, null));
    }

    @Test public void permissionChangesOnlyWhenNeededAndFullIsNeverDowngradedByTheCapsule() {
        assertEquals("auto", DockModes.permissionFor(DockModes.Mode.AUTO, "default"));
        assertNull("已经是自动审批", DockModes.permissionFor(DockModes.Mode.AUTO, "auto"));
        assertNull("完全授权不会被胶囊悄悄降成自动审批", DockModes.permissionFor(DockModes.Mode.AUTO, "full"));
        assertEquals("default", DockModes.permissionFor(DockModes.Mode.CHAT, "auto"));
        assertEquals("default", DockModes.permissionFor(DockModes.Mode.CHAT, "full"));
        assertNull(DockModes.permissionFor(DockModes.Mode.CHAT, "default"));
        assertNull("点规划不改权限", DockModes.permissionFor(DockModes.Mode.PLAN, "auto"));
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
