package com.minion.gui;

import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.*;

/** 运行状态条（路线图 T03）：相位文案优先级、秒表与吐字速率读数，纯函数 */
public class HudStateTest {
    @Test public void activitiesBecomeReadablePhases() {
        assertEquals("思考中…", HudState.activityText("thinking"));
        assertEquals("正在输出…", HudState.activityText("output"));
        assertEquals("等待模型响应…", HudState.activityText("idle"));
        assertEquals("执行命令中…", HudState.activityText("tool:Bash"));
        assertEquals("读取中…", HudState.activityText("tool:Read"));
        assertEquals("并行调度 3 个子Agent…", HudState.activityText("children:3"));
        assertNull(HudState.activityText(null));
        assertNull("认不出的活动不当成相位", HudState.activityText("whatever"));
        assertNull(HudState.activityText("children:0"));
        assertNull(HudState.activityText("children:x"));
    }

    /** 优先级：等待外部作业 > 压缩 > 内核相位 > 回合活动；重试态的文案由既有逻辑负责，不在这里 */
    @Test public void kernelPhasesOverrideActivitiesAndCompressionOverridesBoth() {
        assertEquals(HudState.VERIFYING, HudState.text(false, false, "verifying", "thinking"));
        assertEquals(HudState.CHILDREN, HudState.text(false, false, "children", "tool:Bash"));
        assertEquals("思考中…", HudState.text(false, false, null, "thinking"));
        assertEquals(HudState.COMPRESSING, HudState.text(false, true, "verifying", "tool:Bash"));
        assertEquals("等待外部作业完成...", HudState.text(true, true, "verifying", "thinking"));
        assertNull("没有任何信号时交给原来的轮换文案", HudState.text(false, false, null, null));
    }

    @Test public void theStopwatchCountsMinutesAndSeconds() {
        assertEquals("00:00", HudState.stopwatch(0));
        assertEquals("00:42", HudState.stopwatch(42_300));
        assertEquals("12:05", HudState.stopwatch(12 * 60_000L + 5_000));
        assertEquals("65:30", HudState.stopwatch(65 * 60_000L + 30_000));
        assertEquals("00:00", HudState.stopwatch(-5));
    }

    /** 速率按窗口内 token 折算：窗口没填满、或速率过低时不显示，不给一个吓人的小数字 */
    @Test public void theRateWaitsForAFullWindowAndHidesTinyNumbers() {
        assertEquals("", HudState.rate(30, 1000));
        assertEquals("", HudState.rate(0, 3000));
        assertEquals("", HudState.rate(3, 3000));
        assertEquals("≈ 12 tok/s", HudState.rate(35, 3000));
        assertEquals("≈ 48 tok/s", HudState.rate(144, 3000));
    }
}
