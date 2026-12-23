package com.minion.gui.theme;

import org.junit.Test;

import static org.junit.Assert.*;

/** UI 2.0 尺寸规格常量与 CSS 声明生成工具自检。 */
public class UiMetricsTest {

    @Test public void radiiAndSpacingFollowFourPixelGrid() {
        assertEquals(4, UiMetrics.R4);
        assertEquals(8, UiMetrics.R8);
        assertEquals(12, UiMetrics.R12);
        assertEquals(16, UiMetrics.R16);
        assertEquals(4, UiMetrics.SPACING_4);
        assertEquals(8, UiMetrics.SPACING_8);
        assertEquals(12, UiMetrics.SPACING_12);
        assertEquals(16, UiMetrics.SPACING_16);
        assertEquals(24, UiMetrics.SPACING_24);
        assertEquals(12, UiMetrics.MARK_SIZE);
    }

    @Test public void controlAndContainerMetricsMatchContract() {
        assertEquals(32, UiMetrics.CONTROL_HEIGHT);
        assertEquals(32, UiMetrics.TAB_HEIGHT);
        assertEquals(36, UiMetrics.TAB_ROW_HEIGHT);
        assertEquals(24, UiMetrics.CAPSULE_HEIGHT);
        assertEquals(44, UiMetrics.SETTINGS_ROW_MIN_HEIGHT);
        assertEquals(128, UiMetrics.SETTINGS_LABEL_WIDTH);
        assertEquals(20, UiMetrics.DIALOG_PADDING);
        assertEquals(52, UiMetrics.DIALOG_FOOTER_HEIGHT);
        assertEquals(12, UiMetrics.BUTTON_HORIZONTAL_PADDING);
    }

    @Test public void fontSizeAndLineHeightPairsMatchContract() {
        assertEquals(12, UiMetrics.FONT_SIZE_AUX);
        assertEquals(18, UiMetrics.LINE_HEIGHT_AUX);
        assertEquals(13, UiMetrics.FONT_SIZE_SECONDARY);
        assertEquals(20, UiMetrics.LINE_HEIGHT_SECONDARY);
        assertEquals(14, UiMetrics.FONT_SIZE_BODY);
        assertEquals(22, UiMetrics.LINE_HEIGHT_BODY);
        assertEquals(16, UiMetrics.FONT_SIZE_GROUP_TITLE);
        assertEquals(24, UiMetrics.LINE_HEIGHT_GROUP_TITLE);
        assertEquals(18, UiMetrics.FONT_SIZE_PAGE_TITLE);
        assertEquals(28, UiMetrics.LINE_HEIGHT_PAGE_TITLE);
        assertEquals(12, UiMetrics.FONT_SIZE_12);
        assertEquals(13, UiMetrics.FONT_SIZE_13);
        assertEquals(14, UiMetrics.FONT_SIZE_14);
        assertEquals(16, UiMetrics.FONT_SIZE_16);
        assertEquals(18, UiMetrics.FONT_SIZE_18);
        assertEquals(18, UiMetrics.LINE_HEIGHT_18);
        assertEquals(20, UiMetrics.LINE_HEIGHT_20);
        assertEquals(22, UiMetrics.LINE_HEIGHT_22);
        assertEquals(24, UiMetrics.LINE_HEIGHT_24);
        assertEquals(28, UiMetrics.LINE_HEIGHT_28);
    }

    @Test public void generatedCssDeclarationsAreStaticAndJavaFx8Safe() {
        String box = UiMetrics.controlBoxCss();
        assertTrue(box.contains("-fx-min-height: 32px;"));
        assertTrue(box.contains("-fx-background-radius: 8;"));
        assertTrue(box.contains("-fx-border-radius: 8;"));
        assertTrue(box.contains("-fx-border-width: 1;"));
        assertTrue(box.contains("-fx-padding: 5px 12px 5px 12px;"));
        assertEquals("-fx-pref-height: 32px;", UiMetrics.cssPx("-fx-pref-height", 32));
        assertEquals("-fx-padding: 12px 16px 12px 16px;", UiMetrics.cssPadding(12, 16));
        assertEquals("-fx-min-height: 44;", UiMetrics.cssNumber("-fx-min-height", 44));

        String typo = UiMetrics.typographyCss(16, 24, true);
        assertTrue(typo.contains("-fx-font-size: 16px;"));
        assertTrue(typo.contains("-fx-font-weight: bold;"));
        assertFalse(typo.contains("600"));
        assertFalse(UiMetrics.typographyCss(14, 22, false).contains("bold"));

        String all = box + " " + typo + " " + UiMetrics.FONT_FAMILY_UI + " " + UiMetrics.FONT_FAMILY_CODE;
        assertFalse(all.contains("var("));
        assertFalse(all.contains("calc("));

        String uiFont = UiMetrics.FONT_FAMILY_UI;
        assertTrue(uiFont.indexOf("Microsoft YaHei UI") < uiFont.indexOf("Microsoft YaHei\""));
        assertTrue(uiFont.indexOf("Microsoft YaHei\"") < uiFont.indexOf("SimSun"));
        assertTrue(uiFont.indexOf("SimSun") < uiFont.indexOf("System"));
        String codeFont = UiMetrics.FONT_FAMILY_CODE;
        assertTrue(codeFont.indexOf("Consolas") < codeFont.indexOf("Courier New"));
        assertTrue(codeFont.indexOf("Courier New") < codeFont.indexOf("Monospaced"));
    }
}
