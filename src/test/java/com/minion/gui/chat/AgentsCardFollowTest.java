package com.minion.gui.chat;

import org.junit.Test;

import static org.junit.Assert.*;

/** 子 Agent 明细窗每秒刷新：只有本来就停在底部、且没选中文字时才跟着拉到底 */
public class AgentsCardFollowTest {
    @Test public void followsOnlyWhenAtBottomAndNothingSelected() {
        assertTrue(AgentsCard.followsOutput(true, true));
        assertFalse("往上翻看前面的输出时不该被拉回底部", AgentsCard.followsOutput(false, true));
        assertFalse("选中文字要复制时不该被拉回底部", AgentsCard.followsOutput(true, false));
    }
}
