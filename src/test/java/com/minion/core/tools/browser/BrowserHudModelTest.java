package com.minion.core.tools.browser;

import org.junit.Test;

import static org.junit.Assert.*;

/** M4-A：HUD 状态（1.5s 保持不变、0.3s 淡出）与 CSS → Canvas 几何换算 */
public class BrowserHudModelTest {
    @Test public void staysVisibleFor1500msThenFadesOutOver300ms() {
        BrowserHudModel model = new BrowserHudModel();
        BrowserActivity event = new BrowserActivity("click", "查询", 10, 10, 20, 20, 20, 20, "");
        model.show(event, 1_000_000_000L);
        assertEquals(1.0, model.opacity(1_000_000_000L), 0.0001);
        assertEquals(1.0, model.opacity(1_000_000_000L + 1_500_000_000L), 0.0001);
        assertEquals(0.5, model.opacity(1_000_000_000L + 1_650_000_000L), 0.02);
        assertEquals(0.0, model.opacity(1_000_000_000L + 1_800_000_000L), 0.0001);
        assertTrue(model.expired(1_000_000_000L + 1_800_000_000L));
        model.clear();
        assertNull(model.activity());
        assertEquals(0.0, model.opacity(System.nanoTime()), 0.0001);
    }

    @Test public void mapsCssRectAndPointIntoLetterboxedImageView() {
        // Canvas 1000x800；view 800x800 在 (100,0)；图片 800x600 在 view 里按比例缩成 800x600? view 800x800 -> scale 1, content 800x600，垂直居中 top=100
        BrowserHudModel.Layout layout = new BrowserHudModel.Layout(1000, 800, 100, 0, 800, 800, 800, 600, 800, 600);
        BrowserHudModel.Rect rect = BrowserHudModel.mapRect(layout, 100, 50, 200, 100);
        assertTrue(rect.valid);
        assertEquals(100 + 100, rect.x, 0.001);
        assertEquals(100 + 50, rect.y, 0.001);
        assertEquals(200, rect.width, 0.001);
        assertEquals(100, rect.height, 0.001);
        double[] point = BrowserHudModel.mapPoint(layout, 400, 300);
        assertNotNull(point);
        assertEquals(100 + 400, point[0], 0.001);
        assertEquals(100 + 300, point[1], 0.001);
        // CSS 视口和图片像素尺寸不同：按 CSS 尺寸缩放
        BrowserHudModel.Layout scaled = new BrowserHudModel.Layout(400, 300, 0, 0, 400, 300, 800, 600, 400, 300);
        BrowserHudModel.Rect small = BrowserHudModel.mapRect(scaled, 100, 50, 100, 50);
        assertEquals(100, small.x, 0.001);
        assertEquals(50, small.y, 0.001);
        assertEquals(100, small.width, 0.001);
        assertEquals(50, small.height, 0.001);
    }

    @Test public void invalidLayoutsAndMissingGeometryReturnEmpty() {
        BrowserHudModel.Layout bad = new BrowserHudModel.Layout(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        assertFalse(BrowserHudModel.mapRect(bad, 1, 1, 10, 10).valid);
        assertNull(BrowserHudModel.mapPoint(bad, 1, 1));
        BrowserActivity page = BrowserActivity.page("scroll", "页面", "");
        assertFalse(BrowserHudModel.mapRect(new BrowserHudModel.Layout(400, 300, 0, 0, 400, 300, 400, 300, 400, 300), page).valid);
    }
}
