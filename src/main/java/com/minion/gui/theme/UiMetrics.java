package com.minion.gui.theme;

/** 现代科技风尺寸与文字常量（4px 栅格、R4/8/12/16、字号与行高规格表），供 Java 布局与 CSS 自检共用。 */
public final class UiMetrics {

    public static final int R4 = 4;
    public static final int R8 = 8;
    public static final int R12 = 12;
    public static final int R16 = 16;

    public static final int RADIUS_SMALL = R4;
    public static final int RADIUS_CONTROL = R8;
    public static final int RADIUS_CARD = R12;
    public static final int RADIUS_DIALOG = R16;

    public static final int SPACING_4 = 4;
    public static final int SPACING_8 = 8;
    public static final int SPACING_12 = 12;
    public static final int SPACING_16 = 16;
    public static final int SPACING_24 = 24;

    public static final int CONTROL_HEIGHT = 32;
    public static final int CONTROL_MIN_HEIGHT = 32;
    public static final int BUTTON_HORIZONTAL_PADDING = 12;
    public static final int ICON_BUTTON_SIZE = 32;
    public static final int TAB_HEIGHT = 32;
    public static final int TAB_ROW_HEIGHT = 36;
    public static final int TAB_ACTIVE_BORDER = 2;
    public static final int CAPSULE_HEIGHT = 24;
    public static final int CAPSULE_HORIZONTAL_PADDING = 8;
    public static final int CARD_PADDING = 12;
    public static final int CARD_TITLE_HEIGHT = 36;
    public static final int CONTROL_BORDER_WIDTH = 1;

    public static final int SETTINGS_ROW_MIN_HEIGHT = 44;
    public static final int SETTINGS_LABEL_WIDTH = 128;
    public static final int SETTINGS_GROUP_GAP = 16;
    public static final int SETTINGS_NAV_WIDTH = 152;
    public static final int SETTINGS_NAV_ROW_HEIGHT = 36;

    public static final int DIALOG_WIDTH_MIN = 480;
    public static final int DIALOG_WIDTH_MAX = 640;
    public static final int DIALOG_PADDING = 20;
    public static final int DIALOG_FOOTER_HEIGHT = 52;

    public static final int MARK_SIZE = 12;
    public static final int STATUS_BAR_TEXT_MAX_WIDTH = 360;

    public static final int FONT_SIZE_12 = 12;
    public static final int FONT_SIZE_13 = 13;
    public static final int FONT_SIZE_14 = 14;
    public static final int FONT_SIZE_16 = 16;
    public static final int FONT_SIZE_18 = 18;

    public static final int FONT_SIZE_AUX = FONT_SIZE_12;
    public static final int FONT_SIZE_SECONDARY = FONT_SIZE_13;
    public static final int FONT_SIZE_BODY = FONT_SIZE_14;
    public static final int FONT_SIZE_GROUP_TITLE = FONT_SIZE_16;
    public static final int FONT_SIZE_PAGE_TITLE = FONT_SIZE_18;
    public static final int FONT_SIZE_CODE = FONT_SIZE_13;

    public static final int LINE_HEIGHT_18 = 18;
    public static final int LINE_HEIGHT_20 = 20;
    public static final int LINE_HEIGHT_22 = 22;
    public static final int LINE_HEIGHT_24 = 24;
    public static final int LINE_HEIGHT_28 = 28;

    public static final int LINE_HEIGHT_AUX = LINE_HEIGHT_18;
    public static final int LINE_HEIGHT_SECONDARY = LINE_HEIGHT_20;
    public static final int LINE_HEIGHT_BODY = LINE_HEIGHT_22;
    public static final int LINE_HEIGHT_GROUP_TITLE = LINE_HEIGHT_24;
    public static final int LINE_HEIGHT_PAGE_TITLE = LINE_HEIGHT_28;

    public static final String FONT_FAMILY_UI = "\"Microsoft YaHei UI\", \"Microsoft YaHei\", SimSun, System";
    public static final String FONT_FAMILY_CODE = "Consolas, \"Courier New\", Monospaced";

    private UiMetrics() { }

    /** 生成单条 px 尺寸声明，如 cssPx("-fx-min-height", 32) -> "-fx-min-height: 32px;" */
    public static String cssPx(String property, int value) {
        return property + ": " + value + "px;";
    }

    /** 生成无单位圆角/线宽声明（JavaFX 尺寸既可用 px 也可用纯数值），如 cssNumber("-fx-border-radius", 8) */
    public static String cssNumber(String property, int value) {
        return property + ": " + value + ";";
    }

    /** 生成四向内边距声明：cssPadding(4, 12) -> "-fx-padding: 4px 12px 4px 12px;" */
    public static String cssPadding(int vertical, int horizontal) {
        return "-fx-padding: " + vertical + "px " + horizontal + "px " + vertical + "px " + horizontal + "px;";
    }

    /** 按钮/输入控件基础尺寸声明（高 32、横垫 12、R8、1px 边框）。 */
    public static String controlBoxCss() {
        return cssPx("-fx-min-height", CONTROL_HEIGHT)
                + " " + cssRadius(R8)
                + " " + cssNumber("-fx-border-width", CONTROL_BORDER_WIDTH)
                + " " + cssPadding(5, BUTTON_HORIZONTAL_PADDING);
    }

    public static String cssRadius(int radius) {
        return cssNumber("-fx-background-radius", radius) + " " + cssNumber("-fx-border-radius", radius);
    }

    /** 字号与字重声明（JavaFX 8 控件行高由字号与行距决定，字重仅 normal 或 bold）。 */
    public static String typographyCss(int fontSize, int lineHeight, boolean bold) {
        return cssPx("-fx-font-size", fontSize)
                + " " + cssNumber("-fx-line-spacing", lineSpacing(fontSize, lineHeight))
                + " -fx-font-weight: " + (bold ? "bold" : "normal") + ";";
    }

    /** 目标行高对应的额外行距（最小 0）。 */
    public static int lineSpacing(int fontSize, int lineHeight) {
        return Math.max(0, lineHeight - fontSize - 4);
    }
}
