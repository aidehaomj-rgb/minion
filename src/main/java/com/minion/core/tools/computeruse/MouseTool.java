package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;

import java.awt.Robot;

/** 计算机使用·鼠标：点击/双击/右键/拖拽/移动/滚动。点击和拖拽必须绑定有效截图观察。
 *  点击/拖拽为高危动作（走确认）；move/scroll 低危。 */
public final class MouseTool implements Tool {
    private final ComputerUseConfig config;
    private final ComputerUseSession session;
    public MouseTool(ComputerUseConfig config) { this(config, new ComputerUseSession()); }
    public MouseTool(ComputerUseConfig config, ComputerUseSession session) {
        this.config = config;
        this.session = session;
    }

    @Override public String name() { return "Mouse"; }

    @Override public String description() {
        return "计算机使用-鼠标。action=click/doubleclick/rightclick/move/drag/scroll。"
                + "click/doubleclick/rightclick/drag 必须传最近一次 Screen 返回的 observationId；x,y 使用该截图坐标，"
                + "缩放和区域原点由该观察自动还原，无需再传 scale。截图后前台窗口变化或已执行后续动作会拒绝旧观察。"
                + "scroll 的 direction=up/down，amount 为格数（1-30）。drag 从 (x1,y1) 按住拖到 (x2,y2)。"
                + "move/scroll 可沿用 scale；若传 observationId 则同样按观察换算。操作后应再次 Screen 截图验证结果。";
    }

    @Override public JsonObject schema() {
        JsonObject schema = com.minion.core.tools.SchemaGenerator.objectSchema(description(),
                new String[]{"action", "x", "y", "x1", "y1", "x2", "y2", "direction", "amount", "scale", "observationId"}, new String[]{"action"});
        JsonObject props = schema.getAsJsonObject("properties");
        for (String k : new String[]{"x", "y", "x1", "y1", "x2", "y2", "amount"}) props.getAsJsonObject(k).addProperty("type", "integer");
        JsonObject s = new JsonObject(); s.addProperty("type", "number"); props.add("scale", s);
        return schema;
    }

    @Override public boolean isHighRisk(JsonObject args) {
        String a = str(args, "action");
        return "click".equals(a) || "doubleclick".equals(a) || "rightclick".equals(a) || "drag".equals(a);
    }

    @Override public ToolResult execute(JsonObject args) {
        String action = str(args, "action");
        boolean clickLike = "click".equals(action) || "doubleclick".equals(action)
                || "rightclick".equals(action) || "drag".equals(action);
        ComputerUseSession.Observation observation = null;
        try {
            String observationId = str(args, "observationId");
            if (clickLike || !observationId.isEmpty()) {
                observation = session.observation(observationId);
                String invalid = session.validate(observation);
                if (invalid != null) return ToolResult.error(invalid);
            }
            Robot robot = new Robot();
            double scale = observation == null ? scale(args) : observation.scale;
            final java.awt.Rectangle bounds = observation == null
                    ? ScreenArea.bounds(config.multiMonitorEnabled) : observation.region;
            if ("move".equals(action)) {
                int[] p = toScreen(args, "x", "y", scale, bounds);
                robot.mouseMove(p[0], p[1]);
                return ToolResult.success("已移动到 " + p[0] + "," + p[1] + "（屏幕坐标）");
            }
            if ("click".equals(action) || "doubleclick".equals(action) || "rightclick".equals(action)) {
                int[] p = toScreen(args, "x", "y", scale, bounds);
                robot.mouseMove(p[0], p[1]);
                robot.delay(config.clickDelayMsSafe());
                int buttons = "rightclick".equals(action) ? java.awt.event.InputEvent.BUTTON3_DOWN_MASK
                        : java.awt.event.InputEvent.BUTTON1_DOWN_MASK;
                int times = "doubleclick".equals(action) ? 2 : 1;
                for (int i = 0; i < times; i++) {
                    robot.mousePress(buttons);
                    robot.mouseRelease(buttons);
                    if (i + 1 < times) robot.delay(60);
                }
                session.consume(observation);
                return ToolResult.success((times > 1 ? "已双击" : "rightclick".equals(action) ? "已右键" : "已点击")
                        + " " + p[0] + "," + p[1] + "（屏幕坐标）。本次观察已用完，请重新 Screen 截图验证。");
            }
            if ("drag".equals(action)) {
                int[] from = toScreen(args, "x1", "y1", scale, bounds);
                int[] to = toScreen(args, "x2", "y2", scale, bounds);
                robot.mouseMove(from[0], from[1]);
                robot.delay(config.clickDelayMsSafe());
                robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK);
                int steps = 12;
                for (int i = 1; i <= steps; i++) {
                    robot.mouseMove(from[0] + (to[0] - from[0]) * i / steps, from[1] + (to[1] - from[1]) * i / steps);
                    robot.delay(16);
                }
                robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK);
                session.consume(observation);
                return ToolResult.success("已从 " + from[0] + "," + from[1] + " 拖到 " + to[0] + "," + to[1]
                        + "。本次观察已用完，请重新 Screen 截图验证。");
            }
            if ("scroll".equals(action)) {
                int[] p = toScreen(args, "x", "y", scale, bounds);
                int amount = ToolArguments.intInRange(args, "amount", 3, 1, 30);
                robot.mouseMove(p[0], p[1]);
                String dir = str(args, "direction");
                int wheel = "up".equals(dir) ? -1 : 1;
                robot.mouseWheel(wheel * amount);
                session.consume(observation);
                return ToolResult.success("已在 " + p[0] + "," + p[1] + " 滚动 " + amount + " 格（" + ("up".equals(dir) ? "向上" : "向下") + "）");
            }
            return ToolResult.error("action 必须是 click/doubleclick/rightclick/move/drag/scroll");
        } catch (Exception e) {
            if (clickLike || observation != null) session.consume(observation);
            return ToolResult.error("鼠标操作失败: " + e.getMessage());
        }
    }

    static double scale(JsonObject args) {
        double s = 1.0;
        if (args.has("scale") && args.get("scale").isJsonPrimitive()) {
            try { s = args.get("scale").getAsDouble(); } catch (RuntimeException ignored) { }
        }
        return s > 0.05 && s < 20 ? s : 1.0;
    }

    static int[] toScreen(JsonObject args, String xKey, String yKey, double scale) {
        return toScreen(args, xKey, yKey, scale, ScreenArea.bounds(false));
    }

    /** 截图坐标 → 屏幕坐标：先按截图缩放还原，再加截图区域原点，最后夹到该区域。 */
    static int[] toScreen(JsonObject args, String xKey, String yKey, double scale, java.awt.Rectangle bounds) {
        if (scale < 0.05 || scale > 20) scale = 1.0;   // 模型传坏值防御
        int x = bounds.x + (int) Math.round(ToolArguments.integer(args, xKey, 0) * scale);
        int y = bounds.y + (int) Math.round(ToolArguments.integer(args, yKey, 0) * scale);
        return ScreenArea.clamp(x, y, bounds);
    }

    private static String str(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
    }
}
