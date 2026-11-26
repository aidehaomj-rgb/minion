package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;

/**
 * 指挥舱三态模式胶囊（路线图 T11）的状态规则，纯函数，可单测。
 *
 * <p>胶囊只是既有状态的统一入口，不新增任何权限语义：
 * <ul>
 * <li><b>规划</b>：已用 /plan 给下一条任务武装了只读计划模式；</li>
 * <li><b>自动执行</b>：对话权限是“自动审批”或“完全授权”（本对话不再逐次确认）；</li>
 * <li><b>对话</b>：其余情况——普通模式加逐次确认。</li>
 * </ul>
 */
public final class DockModes {
    /** 胶囊的三态 */
    public enum Mode {
        CHAT("对话"), PLAN("规划"), AUTO("自动执行");

        public final String label;

        Mode(String label) { this.label = label; }
    }

    private DockModes() { }

    /** 当前应高亮哪一段：规划优先（它是用户刚下的明确指令），其次看对话权限 */
    public static Mode of(ExecutionMode armed, String permission) {
        if (armed == ExecutionMode.PLAN) return Mode.PLAN;
        if ("auto".equals(permission) || "full".equals(permission)) return Mode.AUTO;
        return Mode.CHAT;
    }

    /** 点了当前已高亮的那一段：什么都不做 */
    public static boolean isNoop(Mode current, Mode clicked) { return current == clicked; }

    /** 点“对话”或“自动执行”时，已武装的规划模式要不要取消；目标/审查等其它模式不动 */
    public static boolean leavesPlan(Mode clicked, ExecutionMode armed) {
        return clicked != Mode.PLAN && armed == ExecutionMode.PLAN;
    }

    /** 点某一段之后对话权限该是什么；返回 null 表示不改（“完全授权”只来自权限菜单，胶囊不会悄悄降级它） */
    public static String permissionFor(Mode clicked, String permission) {
        if (clicked == Mode.AUTO) return "auto".equals(permission) || "full".equals(permission) ? null : "auto";
        if (clicked == Mode.CHAT) return "default".equals(permission) ? null : "default";
        return null;
    }

    /** 输入舱宽度规则（纯函数）：flow 下与阅读列同宽（上限 0 表示铺满），classic 保持原来的黄金比例规则 */
    public static double composerWidth(double available, boolean flow, double readerMax, double comfort, double legacyMax) {
        if (flow) {
            double room = Math.max(240, available);
            return readerMax > 0 ? Math.min(room, readerMax) : room;
        }
        return Math.min(available, Math.min(legacyMax, Math.max(comfort, available * 0.618)));
    }
}
