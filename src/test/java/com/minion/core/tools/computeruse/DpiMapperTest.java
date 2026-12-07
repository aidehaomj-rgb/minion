package com.minion.core.tools.computeruse;

import org.junit.Test;

import static org.junit.Assert.*;

/** W12：物理像素 ↔ 本进程逻辑像素的换算，覆盖 100% / 125% / 150%（外加这台开发机的 200%）。纯函数，不碰 Win32。 */
public class DpiMapperTest {
    @Test public void scaleIsDerivedFromThePhysicalAndLogicalWidths() {
        assertEquals("100%：不缩放", 1.0, DpiMapper.scaleOf(1920, 1920), 0.0001);
        assertEquals("125%", 1.25, DpiMapper.scaleOf(2400, 1920), 0.0001);
        assertEquals("150%", 1.5, DpiMapper.scaleOf(2880, 1920), 0.0001);
        assertEquals("200%（实测开发机）", 2.0, DpiMapper.scaleOf(2880, 1440), 0.0001);
        assertEquals("取不到宽度按 1.0", 1.0, DpiMapper.scaleOf(0, 1920), 0.0001);
        assertEquals(1.0, DpiMapper.scaleOf(1920, 0), 0.0001);
        assertEquals("物理像素不可能比逻辑像素少：比值不到 1.0 按 1.0", 1.0, DpiMapper.scaleOf(960, 1920), 0.0001);
        assertEquals(1.0, DpiMapper.scaleOf(100000, 1), 0.0001);
    }

    @Test public void rectanglesConvertAtEachScale() {
        assertArrayEquals("100%：原样", new int[] {245, 245, 2160, 1257}, DpiMapper.rectToLogical(245, 245, 2160, 1257, 1.0));
        assertArrayEquals("125%：物理 300,250 2000x1000 → 逻辑 240,200 1600x800",
                new int[] {240, 200, 1600, 800}, DpiMapper.rectToLogical(300, 250, 2000, 1000, 1.25));
        assertArrayEquals("150%：物理 375,150 1500x750 → 逻辑 250,100 1000x500",
                new int[] {250, 100, 1000, 500}, DpiMapper.rectToLogical(375, 150, 1500, 750, 1.5));
        // 200%：开发机上记事本的真实数据——UIA 给的窗口矩形，换算后与 GetWindowRect 量到的 74,74 1080x629 只差 1 像素舍入
        int[] notepad = DpiMapper.rectToLogical(147, 147, 2160, 1257, 2.0);
        assertArrayEquals(new int[] {74, 74, 1080, 628}, notepad);
    }

    @Test public void pointsConvertAtEachScale() {
        assertEquals(245, DpiMapper.toLogical(245, 1.0));
        assertEquals("125%：250 → 200", 200, DpiMapper.toLogical(250, 1.25));
        assertEquals("150%：75 → 50，25 → 17", 50, DpiMapper.toLogical(75, 1.5));
        assertEquals(17, DpiMapper.toLogical(25, 1.5));
        assertArrayEquals("200%：记事本编辑区的真实中心点 1227,796 → 614,398",
                new int[] {614, 398}, new int[] {DpiMapper.toLogical(1227, 2.0), DpiMapper.toLogical(796, 2.0)});
    }

    @Test public void oddSizesNeverProduceNegativeOrOversizedRectangles() {
        double[] scales = {1.25, 1.5, 2.0};
        for (double scale : scales) {
            for (int x = 0; x < 40; x++) {
                for (int w = 1; w <= 7; w++) {
                    int[] r = DpiMapper.rectToLogical(x, x, w, w, scale);
                    assertTrue("scale=" + scale + " x=" + x + " w=" + w + " → " + r[2] + "x" + r[3], r[2] >= 0 && r[3] >= 0);
                    assertTrue("换算后不会变大", r[2] <= w && r[3] <= w);
                    assertTrue("与真实比例相差不超过取整", r[2] <= Math.ceil(w / scale) + 1 && r[3] <= Math.ceil(w / scale) + 1);
                    if (w >= 3) assertTrue("够大的控件不会缩没", r[2] >= 1 && r[3] >= 1);
                }
            }
        }
        // 相邻的两个控件换算后仍然首尾相接，中间不留缝也不重叠
        assertArrayEquals(new int[] {100, 0, 20, 10}, DpiMapper.rectToLogical(150, 0, 30, 15, 1.5));
        assertArrayEquals(new int[] {120, 0, 20, 10}, DpiMapper.rectToLogical(180, 0, 30, 15, 1.5));
        // 负原点（副屏、最小化窗口）同样成立
        assertArrayEquals(new int[] {-100, -20, 10, 10}, DpiMapper.rectToLogical(-150, -30, 15, 15, 1.5));
    }

    @Test public void unusableScaleFallsBackToNoScaling() {
        assertEquals(100, DpiMapper.toLogical(100, 0));
        assertEquals(100, DpiMapper.toLogical(100, Double.NaN));
        assertEquals(100, DpiMapper.toLogical(100, -3));
        assertArrayEquals(new int[] {10, 20, 30, 40}, DpiMapper.rectToLogical(10, 20, 30, 40, 99));
    }

    @Test public void calibrationComparesTheTwoWidthsOfTheSameWindow() {
        assertEquals(DpiMapper.Calibration.CONSISTENT, DpiMapper.calibration(1080, 1080, 1.0));      // 100%
        assertEquals(DpiMapper.Calibration.CONSISTENT, DpiMapper.calibration(1350, 1080, 1.25));     // 125%
        assertEquals(DpiMapper.Calibration.CONSISTENT, DpiMapper.calibration(1620, 1080, 1.5));      // 150%
        assertEquals(DpiMapper.Calibration.CONSISTENT, DpiMapper.calibration(2160, 1080, 2.0));      // 200%，实测
        assertEquals("UIA 报的宽度等于逻辑宽度，但系统说有缩放：两套坐标系对不上",
                DpiMapper.Calibration.CONTRADICTED, DpiMapper.calibration(1080, 1080, 1.25));
        assertEquals(DpiMapper.Calibration.CONTRADICTED, DpiMapper.calibration(2160, 2160, 2.0));
        assertEquals("最小化的窗口没法比", DpiMapper.Calibration.UNKNOWN, DpiMapper.calibration(160, 28, 1.5));
        assertEquals(DpiMapper.Calibration.UNKNOWN, DpiMapper.calibration(0, 1080, 1.5));
        assertEquals(DpiMapper.Calibration.UNKNOWN, DpiMapper.calibration(1080, 0, 1.5));
        assertEquals("取整带来的 1 像素误差不算矛盾", DpiMapper.Calibration.CONSISTENT, DpiMapper.calibration(2161, 1080, 2.0));
    }

    @Test public void menuTextKeepsTheAcceleratorLetterAndDropsTheAmpersand() {
        assertEquals("文件(F)", Win32Gui.menuText("文件(&F)"));
        assertEquals("另存为(A)...", Win32Gui.menuText("另存为(&A)..."));
        assertEquals("Tom & Jerry", Win32Gui.menuText("Tom && Jerry"));
        assertEquals("尾部多余的 & 也去掉", "编辑", Win32Gui.menuText("编辑&"));        assertEquals("", Win32Gui.menuText(""));
    }

    @Test public void onlyEditLikeClassesAcceptDirectTextWrites() {
        assertTrue(Win32Gui.isEditLike("Edit"));
        assertTrue(Win32Gui.isEditLike("RICHEDIT50W"));
        assertTrue(Win32Gui.isEditLike("WindowsForms10.EDIT.app.0.141b42a_r8_ad1"));
        assertTrue(Win32Gui.isEditLike("RichEdit20W"));
        assertFalse("按钮的文字不能用 WM_SETTEXT 改", Win32Gui.isEditLike("Button"));
        assertFalse(Win32Gui.isEditLike("msctls_statusbar32"));
        assertFalse(Win32Gui.isEditLike("Notepad"));
        assertFalse(Win32Gui.isEditLike(null));
        assertFalse(Win32Gui.isEditLike(""));
    }
}
