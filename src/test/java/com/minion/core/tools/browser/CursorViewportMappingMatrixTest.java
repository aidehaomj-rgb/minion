package com.minion.core.tools.browser;

import com.minion.gui.cursor.BrowserCursorBridge;
import org.junit.Test;

import static org.junit.Assert.*;

public class CursorViewportMappingMatrixTest {
    @Test public void matrixRoundTripsAndMatchesBrowserInput() {
        double[] ratios = {1.0, 1.25, 1.5, 2.0};
        double[][] views = {{640, 600}, {1000, 400}};
        double[][] points = {{0, 0}, {100, 80}, {500, 350}, {999, 699}, {250, 600}};
        for (double ratio : ratios) for (double[] view : views) for (int shape = 0; shape < 2; shape++) {
            double cssW = shape == 0 ? 1000 : 800, cssH = shape == 0 ? 700 : 600;
            double imageW = Math.round(cssW * ratio), imageH = Math.round(cssH * ratio);
            double[] rect = ViewportTransform.contentRect(view[0], view[1], imageW, imageH);
            assertNotNull(rect);
            for (double[] point : points) {
                double cssX = point[0] * cssW / 1000.0, cssY = point[1] * cssH / 700.0;
                double vx = rect[0] + cssX * rect[2] / cssW;
                double vy = rect[1] + cssY * rect[3] / cssH;
                double[] mapped = ViewportTransform.viewToCss(view[0], view[1], imageW, imageH, cssW, cssH, vx, vy);
                assertNotNull(mapped);
                assertEquals(cssX, mapped[0], 1e-6);
                assertEquals(cssY, mapped[1], 1e-6);
                double[] browser = BrowserInput.map(view[0], view[1], imageW, imageH, cssW, cssH, vx, vy);
                assertArrayEquals(mapped, browser, 1e-6);
            }
            assertNull(ViewportTransform.viewToCss(view[0], view[1], imageW, imageH, cssW, cssH, rect[0] - 0.1, rect[1]));
            BrowserCursorBridge.ViewportMapping mapping = BrowserCursorBridge.ViewportMapping.of(
                    view[0], view[1], 17.3, 23.7, imageW, imageH, cssW, cssH);
            double cssX = cssW * .37, cssY = cssH * .63;
            double x = mapping.viewX(cssX), y = mapping.viewY(cssY);
            assertEquals(cssX, (x - mapping.offsetX) * mapping.cssWidth / mapping.viewWidth, 1e-6);
            assertEquals(cssY, (y - mapping.offsetY) * mapping.cssHeight / mapping.viewHeight, 1e-6);
        }
    }
}
