package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;

import java.util.ArrayList;
import java.util.List;

/**
 * 输入舱底部的两条纯规则，可单测。
 *
 * <p>状态文字：模式胶囊、权限下拉、模型下拉 2026-11-28 起移除，功能改由 /plan、/auto、/full、/default、
 * /model 调用；输入框旁只留一枚只读状态，提示「设了就一直生效」的东西——已给下一条任务武装规划，
 * 或本对话权限是自动审批 / 完全授权。不新增任何权限语义。
 */
public final class DockModes {
    private DockModes() { }

    /** 输入舱只读状态的文字；返回 null 表示不显示。
     *  任务运行中不显示「规划中」：武装的模式已被本条任务用掉（或刚开始用），这时显示会误导。 */
    public static String statusText(boolean running, ExecutionMode armed, String permission) {
        return statusText(running ? null : armed, permission);
    }

    private static String statusText(ExecutionMode armed, String permission) {
        List<String> states = new ArrayList<String>();
        if (armed == ExecutionMode.PLAN) states.add("规划中");
        if ("auto".equals(permission)) states.add("自动审批");
        else if ("full".equals(permission)) states.add("完全授权");
        return states.isEmpty() ? null : String.join(" · ", states);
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
