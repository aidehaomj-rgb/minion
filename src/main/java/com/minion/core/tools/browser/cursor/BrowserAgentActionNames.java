package com.minion.core.tools.browser.cursor;

/**
 * 动作名 → 事件上的短标签（{@link BrowserAgentActionEvent#label}）和阶段（{@link BrowserAgentActionEvent#phase}）。
 * 标签是固定的几个词，不带页面内容。
 */
public final class BrowserAgentActionNames {
    private BrowserAgentActionNames() { }

    public static String label(String action) {
        String name = action == null ? "" : action.trim();
        if ("click".equals(name) || "xy_click".equals(name)) return "点击";
        if ("hover".equals(name)) return "悬停";
        if ("type".equals(name)) return "输入";
        if ("select".equals(name) || "select_option".equals(name)) return "选择";
        if ("upload".equals(name)) return "上传";
        if ("scroll".equals(name) || "scroll_into_view".equals(name) || "xy_scroll".equals(name)) return "滚动";
        if ("xy_doubleclick".equals(name)) return "双击";
        if ("xy_rightclick".equals(name)) return "右键点击";
        if ("xy_drag".equals(name)) return "拖动";
        if ("check".equals(name)) return "勾选";
        if ("uncheck".equals(name)) return "取消勾选";
        if ("clear".equals(name)) return "清空";
        if ("press_key".equals(name)) return "按键";
        return name.isEmpty() ? "操作" : BrowserAgentActionHub.clean(name, 16);
    }

    public static String phase(String action) {
        String name = action == null ? "" : action.trim();
        if ("type".equals(name) || "clear".equals(name) || "press_key".equals(name)) return BrowserAgentActionEvent.PHASE_TYPING;
        if ("scroll".equals(name) || "scroll_into_view".equals(name) || "xy_scroll".equals(name)) return BrowserAgentActionEvent.PHASE_SCROLLING;
        if ("hover".equals(name) || "upload".equals(name)) return BrowserAgentActionEvent.PHASE_BROWSING;
        return BrowserAgentActionEvent.PHASE_CLICKING;
    }
}
