package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;

import java.util.List;

/** 计算机使用·窗口：按标题找窗口并激活 / 最大化 / 还原 / 最小化 / 移动 / 缩放 / 置顶 / 温和关闭。列表只读；激活低干扰；
 *  移动、缩放、置顶、关闭是高危（走确认）；关闭走 WM_CLOSE（等同点关闭按钮，应用可弹保存确认）。 */
public final class WindowTool implements Tool {
    public WindowTool() {}

    @Override public String name() { return "Window"; }

    @Override public String description() {
        return "计算机使用-窗口管理。action=list：可见窗口清单（标题/PID/矩形，同 Screen windows）；"
                + "action=activate：按标题模糊匹配把窗口切到前台；"
                + "action=maximize / restore / minimize：最大化 / 还原 / 最小化（可逆）；"
                + "action=move：移动并缩放到 x,y,w,h；action=resize：只改大小 w,h；action=alwaysOnTop：置顶（on=true）或取消（on=false）；"
                + "action=close：温和关闭（等同点关闭按钮，未保存内容应用会弹确认）。"
                + "title 为标题子串（忽略大小写）。操作后可 Screen 截图验证。";
    }

    @Override public JsonObject schema() {
        JsonObject schema = com.minion.core.tools.SchemaGenerator.objectSchema(description(),
                new String[]{"action", "title", "x", "y", "w", "h", "on"}, new String[]{"action"});
        JsonObject props = schema.getAsJsonObject("properties");
        for (String k : new String[]{"x", "y", "w", "h"}) props.getAsJsonObject(k).addProperty("type", "integer");
        JsonObject on = new JsonObject(); on.addProperty("type", "boolean"); props.add("on", on);
        return schema;
    }

    /** 改变窗口位置、大小、层级或关闭窗口都可能影响用户正在做的事：进确认。list / activate / maximize / restore / minimize 低危。 */
    @Override public boolean isHighRisk(JsonObject args) {
        String a = str(args, "action");
        return "close".equals(a) || "move".equals(a) || "resize".equals(a) || "alwaysOnTop".equals(a);
    }

    @Override public ToolResult execute(JsonObject args) {
        String action = str(args, "action");
        if ("list".equals(action)) {
            List<Win32Gui.WindowInfo> windows = Win32Gui.visibleWindows();
            StringBuilder sb = new StringBuilder("可见窗口（前台在前）：\n");
            int i = 1;
            for (Win32Gui.WindowInfo w : windows) {
                if (sb.length() > 6000) { sb.append("…（已截断）"); break; }
                sb.append(i++).append(". ").append(w.title).append(" | pid=").append(w.pid)
                        .append(" | 矩形=").append(w.x).append(',').append(w.y).append(' ').append(w.w).append('x').append(w.h).append('\n');
            }
            return ToolResult.success(sb.toString());
        }
        if (!java.util.Arrays.asList("activate", "maximize", "restore", "minimize", "move", "resize", "alwaysOnTop", "close").contains(action))
            return ToolResult.error("action 必须是 list/activate/maximize/restore/minimize/move/resize/alwaysOnTop/close");
        String title = str(args, "title");
        if (title.isEmpty()) return ToolResult.error("除 list 外的动作都需要 title（标题子串）");
        List<Win32Gui.WindowInfo> matches = Win32Gui.findWindows(title);
        if (matches.isEmpty()) return ToolResult.error("未找到标题包含「" + title + "」的可见窗口；可用 action=list 查看当前窗口");
        if (matches.size() > 1) {
            StringBuilder ambiguous = new StringBuilder("标题匹配到 ").append(matches.size())
                    .append(" 个窗口，拒绝猜测。请提供更完整标题：");
            for (Win32Gui.WindowInfo candidate : matches)
                ambiguous.append("\n- ").append(candidate.title).append(" | pid=").append(candidate.pid);
            return ToolResult.error(ambiguous.toString());
        }
        Win32Gui.WindowInfo w = matches.get(0);
        if ("activate".equals(action)) {
            boolean ok = Win32Gui.activate(w);
            return ok ? ToolResult.success("已激活窗口：" + w.title)
                    : ToolResult.error("激活失败（前台锁定）：" + w.title + "；可重试或先点击任务栏");
        }
        if ("maximize".equals(action)) { Win32Gui.maximize(w); return ToolResult.success("已最大化：" + w.title); }
        if ("restore".equals(action)) { Win32Gui.restore(w); return ToolResult.success("已还原：" + w.title); }
        if ("minimize".equals(action)) {
            Win32Gui.minimize(w);
            return ToolResult.success("已请求最小化：" + w.title);
        }
        if ("move".equals(action) || "resize".equals(action)) {
            boolean whole = "move".equals(action);
            int x = whole ? ToolArguments.integer(args, "x", w.x) : w.x, y = whole ? ToolArguments.integer(args, "y", w.y) : w.y;
            int width = ToolArguments.integer(args, "w", whole ? w.w : -1), height = ToolArguments.integer(args, "h", whole ? w.h : -1);
            if (width < 50 || width > 20000 || height < 50 || height > 20000)
                return ToolResult.error(whole ? "move 需要 w、h 在 50–20000 像素之间" : "resize 需要 w、h（50–20000 像素）");
            return Win32Gui.move(w, x, y, width, height)
                    ? ToolResult.success((whole ? "已移动窗口：" : "已调整大小：") + w.title + " → 矩形 " + x + ',' + y + ' ' + width + 'x' + height)
                    : ToolResult.error("窗口移动 / 缩放失败：" + w.title);
        }
        if ("alwaysOnTop".equals(action)) {
            boolean on = !args.has("on") || args.get("on").isJsonNull() || args.get("on").getAsBoolean();
            return Win32Gui.alwaysOnTop(w, on)
                    ? ToolResult.success((on ? "已置顶：" : "已取消置顶：") + w.title)
                    : ToolResult.error("置顶设置失败：" + w.title);
        }
        if ("close".equals(action)) {
            boolean ok = Win32Gui.close(w);
            return ok ? ToolResult.success("已发送关闭请求（WM_CLOSE）：" + w.title + "；若有未保存内容应用会弹确认")
                    : ToolResult.error("关闭请求发送失败：" + w.title);
        }
        return ToolResult.error("action 必须是 list/activate/maximize/restore/minimize/move/resize/alwaysOnTop/close");   // 上面已校验过动作名，这里只为编译器
    }

    private static String str(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
    }
}
