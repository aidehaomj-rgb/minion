package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;

import java.awt.Robot;

/** 计算机使用·鼠标：点击/双击/右键/拖拽/移动/滚动。点击和拖拽必须绑定有效截图观察。
 *  点击/拖拽为高危动作（走确认）；move/scroll 低危。 */
public final class MouseTool implements Tool {
    interface CursorAccess { int[] position(); boolean restore(int x, int y); }
    interface PointerDriver {
        void move(int x, int y) throws Exception;
        void press(int mask) throws Exception;
        void release(int mask) throws Exception;
        void wheel(int amount) throws Exception;
        void delay(int millis) throws Exception;
    }
    private final ComputerUseConfig config;
    private final ComputerUseSession session;
    CursorAccess cursor = new CursorAccess() {
        @Override public int[] position() { return Win32Gui.cursorPosition(); }
        @Override public boolean restore(int x, int y) { return Win32Gui.setCursorPosition(x, y); }
    };
    PointerDriver pointerDriver = new PointerDriver() {
        private Robot robot;
        private Robot ready() throws Exception { if (robot == null) robot = new Robot(); return robot; }
        @Override public void move(int x, int y) throws Exception { ready().mouseMove(x, y); }
        @Override public void press(int mask) throws Exception { ready().mousePress(mask); }
        @Override public void release(int mask) throws Exception { ready().mouseRelease(mask); }
        @Override public void wheel(int amount) throws Exception { ready().mouseWheel(amount); }
        @Override public void delay(int millis) throws Exception { ready().delay(millis); }
    };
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
        String backgroundProblem = ComputerUseSession.backgroundRejection("Mouse", args);
        if (backgroundProblem != null) return ToolResult.errorWithoutSideEffects(backgroundProblem);
        session.ensureSettled();
        String action = str(args, "action");
        boolean clickLike = "click".equals(action) || "doubleclick".equals(action)
                || "rightclick".equals(action) || "drag".equals(action);
        ComputerUseSession.Observation observation = null;
        boolean dispatched = false;
        final int[][] savedCursor = {null};
        try {
            String observationId = str(args, "observationId");
            if (clickLike || !observationId.isEmpty()) {
                observation = session.observation(observationId);
                String invalid = session.validate(observation);
                if (invalid != null) return ToolResult.error(invalid);
            }
            if (clickLike || observation != null) {
                String invalid = validateCoordinates(args, action, observation);
                if (invalid != null) return ToolResult.errorWithoutSideEffects(invalid);
            }
            PointerDriver robot = pointerDriver;
            double scale = observation == null ? scale(args) : observation.scale;
            final java.awt.Rectangle bounds = observation == null
                    ? ScreenArea.bounds(config.multiMonitorEnabled) : observation.region;
            if ("move".equals(action)) {
                int[] p = toScreen(args, "x", "y", scale, bounds);
                robot.move(p[0], p[1]);
                session.markWriteAction();
                return ToolResult.success("已移动到 " + p[0] + "," + p[1] + "（屏幕坐标）");
            }
            if ("click".equals(action) || "doubleclick".equals(action) || "rightclick".equals(action)) {
                int[] p = toScreen(args, "x", "y", scale, bounds);
                savedCursor[0] = cursor == null ? null : cursor.position();
                robot.move(p[0], p[1]);
                robot.delay(config.clickDelayMsSafe());
                int buttons = "rightclick".equals(action) ? java.awt.event.InputEvent.BUTTON3_DOWN_MASK
                        : java.awt.event.InputEvent.BUTTON1_DOWN_MASK;
                int times = "doubleclick".equals(action) ? 2 : 1;
                dispatched = true;
                for (int i = 0; i < times; i++) {
                    robot.press(buttons);
                    robot.release(buttons);
                    if (i + 1 < times) robot.delay(60);
                }
                session.consume(observation);
                session.markWriteAction();
                return ToolResult.success((times > 1 ? "已双击" : "rightclick".equals(action) ? "已右键" : "已点击")
                        + " " + p[0] + "," + p[1] + "（屏幕坐标）。批次外观察已用完；同批次同前台 10 秒内可复用，批次结束请重新 Screen 截图验证。"
                        + " inputTargetId=" + session.inputTarget().id + "；同一前台窗口的 Keyboard 输入使用此 ID。");
            }
            if ("drag".equals(action)) {
                int[] from = toScreen(args, "x1", "y1", scale, bounds);
                int[] to = toScreen(args, "x2", "y2", scale, bounds);
                savedCursor[0] = cursor == null ? null : cursor.position();
                robot.move(from[0], from[1]);
                robot.delay(config.clickDelayMsSafe());
                dispatched = true;
                robot.press(java.awt.event.InputEvent.BUTTON1_DOWN_MASK);
                int steps = 12;
                for (int i = 1; i <= steps; i++) {
                    robot.move(from[0] + (to[0] - from[0]) * i / steps, from[1] + (to[1] - from[1]) * i / steps);
                    robot.delay(16);
                }
                robot.release(java.awt.event.InputEvent.BUTTON1_DOWN_MASK);
                session.consume(observation);
                session.markWriteAction();
                return ToolResult.success("已从 " + from[0] + "," + from[1] + " 拖到 " + to[0] + "," + to[1]
                        + "。批次外观察已用完；同批次同前台 10 秒内可复用。 inputTargetId=" + session.inputTarget().id);
            }
            if ("scroll".equals(action)) {
                int[] p = toScreen(args, "x", "y", scale, bounds);
                int amount = ToolArguments.intInRange(args, "amount", 3, 1, 30);
                savedCursor[0] = cursor == null ? null : cursor.position();
                robot.move(p[0], p[1]);
                String dir = str(args, "direction");
                int wheel = "up".equals(dir) ? -1 : 1;
                dispatched = true;
                robot.wheel(wheel * amount);
                session.consume(observation);
                session.markWriteAction();
                return ToolResult.success("已在 " + p[0] + "," + p[1] + " 滚动 " + amount + " 格（" + ("up".equals(dir) ? "向上" : "向下") + "）");
            }
            return ToolResult.error("action 必须是 click/doubleclick/rightclick/move/drag/scroll");
        } catch (Exception e) {
            if (clickLike || observation != null) session.consume(observation);
            if (dispatched) session.markUncertain(action);
            return ToolResult.error("鼠标操作失败: " + e.getMessage()
                    + (dispatched ? "；" + session.automationProblem() : ""));
        } finally {
            int[] position = savedCursor[0];
            if (position != null && cursor != null) {
                try { cursor.restore(position[0], position[1]); }
                catch (Throwable ignored) { }
            }
        }
    }

    private static String validateCoordinates(JsonObject args, String action, ComputerUseSession.Observation observation) {
        String[] keys = "drag".equals(action) ? new String[]{"x1", "y1", "x2", "y2"} : new String[]{"x", "y"};
        for (String key : keys) {
            if (args == null || !args.has(key) || !args.get(key).isJsonPrimitive()
                    || !args.get(key).getAsJsonPrimitive().isNumber())
                return action + " 缺少合法的整数坐标 " + key + "；未执行，不会按 0 或屏幕边缘猜测";
            double value;
            try { value = args.get(key).getAsDouble(); }
            catch (RuntimeException invalid) { return action + " 的坐标 " + key + " 不是数值；未执行"; }
            if (!Double.isFinite(value) || value != Math.rint(value) || value < 0 || value > Integer.MAX_VALUE)
                return action + " 的坐标 " + key + " 必须是非负整数；未执行";
            if (observation != null) {
                int limit = (key.startsWith("x") ? observation.imageWidth : observation.imageHeight);
                if (value >= limit)
                    return action + " 的坐标 " + key + "=" + (int) value + " 超出观察范围（上限 " + (limit - 1)
                            + "）；未执行，不会钳制到边缘点击";
            }
        }
        return null;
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
