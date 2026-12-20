package com.minion.core.tools.computeruse;

import org.junit.Test;

import java.awt.Rectangle;

import static org.junit.Assert.*;

/** P2-2 边框几何纯函数：外扩 4px、最大化 / 全屏向内钳制、多屏负坐标、极小 / 最小化隐藏。 */
public class DesktopOverlayGeometryTest {
    @Test public void normalWindowGetsFourPxBordersOutsideTheClientAreaAndATopCenteredLabel() {
        DesktopOverlayGeometry.Layout l = DesktopOverlayGeometry.compute(
                new Rectangle(100, 100, 400, 300), new Rectangle(0, 0, 1920, 1080));
        assertTrue(l.visible);
        assertFalse(l.fullscreen);
        assertEquals(new Rectangle(96, 96, 408, 4), l.top);
        assertEquals(new Rectangle(96, 400, 408, 4), l.bottom);
        assertEquals(new Rectangle(96, 100, 4, 300), l.left);
        assertEquals(new Rectangle(500, 100, 4, 300), l.right);
        assertFalse("顶部细边与窗口客户区零重叠", l.top.intersects(new Rectangle(100, 100, 400, 300)));
        assertFalse("底部细边与窗口客户区零重叠", l.bottom.intersects(new Rectangle(100, 100, 400, 300)));
        assertEquals("标签条顶部居中", new Rectangle(150, 74, 300, 22), l.label);
    }

    @Test public void maximizedOrFullscreenWindowClampsBordersInsideTheScreen() {
        DesktopOverlayGeometry.Layout l = DesktopOverlayGeometry.compute(
                new Rectangle(0, 0, 1920, 1080), new Rectangle(0, 0, 1920, 1080));
        assertTrue(l.visible);
        assertTrue(l.fullscreen);
        assertEquals(new Rectangle(0, 0, 1920, 4), l.top);
        assertEquals(new Rectangle(0, 1076, 1920, 4), l.bottom);
        assertEquals(new Rectangle(0, 0, 4, 1080), l.left);
        assertEquals(new Rectangle(1916, 0, 4, 1080), l.right);
        assertEquals("屏幕顶部放不下外侧标签条时放到顶边内侧", new Rectangle(810, 0, 300, 22), l.label);
        // 窗口比屏幕还大（部分越界）同样按全屏向内钳制
        DesktopOverlayGeometry.Layout bigger = DesktopOverlayGeometry.compute(
                new Rectangle(-8, -8, 1936, 1096), new Rectangle(0, 0, 1920, 1080));
        assertTrue(bigger.fullscreen);
        assertEquals(new Rectangle(0, 0, 1920, 4), bigger.top);
    }

    @Test public void negativeMultiMonitorOriginIsSupported() {
        Rectangle leftMonitor = new Rectangle(-1920, 0, 1920, 1080);
        DesktopOverlayGeometry.Layout l = DesktopOverlayGeometry.compute(
                new Rectangle(-1820, 100, 400, 300), leftMonitor);
        assertTrue(l.visible);
        assertFalse(l.fullscreen);
        assertEquals(new Rectangle(-1824, 96, 408, 4), l.top);
        assertEquals(new Rectangle(-1824, 400, 408, 4), l.bottom);
        assertEquals(new Rectangle(-1824, 100, 4, 300), l.left);
        assertEquals(new Rectangle(-1420, 100, 4, 300), l.right);
        assertEquals(new Rectangle(-1770, 74, 300, 22), l.label);
        for (Rectangle r : l.windows()) {
            assertTrue("矩形必须留在该屏幕内", leftMonitor.contains(r));
        }
    }

    @Test public void tinyOrMinimizedWindowsHideInsteadOfDrawingAGiantFrame() {
        Rectangle screen = new Rectangle(0, 0, 1920, 1080);
        assertFalse("极小宽度隐藏", DesktopOverlayGeometry.compute(new Rectangle(100, 100, 15, 300), screen).visible);
        assertFalse("极小高度隐藏", DesktopOverlayGeometry.compute(new Rectangle(100, 100, 300, 15), screen).visible);
        assertFalse("最小化 -32000 隐藏", DesktopOverlayGeometry.compute(new Rectangle(-32000, -32000, 40, 28), screen).visible);
        assertFalse("非法负数尺寸隐藏", DesktopOverlayGeometry.compute(new Rectangle(100, 100, -5, 100), screen).visible);
        assertFalse("null 隐藏", DesktopOverlayGeometry.compute(null, screen).visible);
        assertFalse("完全在屏幕外隐藏",
                DesktopOverlayGeometry.compute(new Rectangle(3000, 3000, 400, 300), screen).visible);
    }

    @Test public void windowNearTheScreenEdgeIsClampedWithinTheScreenWithoutBreakingOtherBorders() {
        Rectangle screen = new Rectangle(0, 0, 1920, 1080);
        DesktopOverlayGeometry.Layout l = DesktopOverlayGeometry.compute(new Rectangle(0, 0, 400, 300), screen);
        assertTrue(l.visible);
        for (Rectangle r : l.windows()) {
            if (r == null || r.width <= 0 || r.height <= 0) continue;
            assertTrue("矩形不得超出屏幕：" + r, screen.contains(r));
        }
        assertEquals("贴着屏幕顶边，标签条放到顶边内侧", 0, l.label.y);
        assertEquals("贴边时屏幕外的顶边细条为空（不越界）", new Rectangle(-4, -4, 0, 0), l.top);
        assertEquals(new Rectangle(0, 300, 404, 4), l.bottom);
        assertEquals(new Rectangle(400, 0, 4, 300), l.right);
    }

    @Test public void withoutScreenBoundsTheBordersStillExpandByFourPixels() {
        DesktopOverlayGeometry.Layout l = DesktopOverlayGeometry.compute(new Rectangle(-500, -300, 200, 100), null);
        assertTrue(l.visible);
        assertFalse(l.fullscreen);
        assertEquals(new Rectangle(-504, -304, 208, 4), l.top);
        assertEquals(new Rectangle(-504, -200, 208, 4), l.bottom);
        assertEquals(new Rectangle(-504, -300, 4, 100), l.left);
        assertEquals(new Rectangle(-300, -300, 4, 100), l.right);
        assertEquals("窄窗口的标签条不超过窗口外扩宽度", new Rectangle(-504, -326, 208, 22), l.label);
    }
}
