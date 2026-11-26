package com.minion.gui.input;

import com.minion.core.context.ContextBudget;


/**
 * 上下文进度环悬停时的构成明细（路线图 T11，纯函数，可单测）：把本地估算的分项归成用户看得懂的几类，
 * 每类带一根与占比成正比的小条。数字都是本地粗估，文案里要说明这一点。
 */
public final class ContextBreakdown {
    /** 占比条最长这么多格 */
    static final int BAR_MAX = 20;

    /** 一行明细：名称、数量、占比条 */
    static final class Row {
        final String label;
        final int tokens;
        final String bar;

        Row(String label, int tokens, String bar) {
            this.label = label;
            this.tokens = tokens;
            this.bar = bar;
        }

        /** 名称按显示宽度补齐（中文占两格），数值右对齐，各行的数字与占比条才能对上 */
        String text() {
            StringBuilder out = new StringBuilder(label);
            for (int width = displayWidth(label); width < LABEL_WIDTH; width++) out.append(' ');
            String number = tokens > 0 ? String.valueOf(tokens) : "-";
            for (int i = number.length(); i < 5; i++) out.append(' ');
            return out.append(number).append("  ").append(bar).toString();
        }
    }

    /** 名称列的显示宽度 */
    static final int LABEL_WIDTH = 16;

    static int displayWidth(String text) {
        int width = 0;
        for (int i = 0; i < text.length(); i++) width += text.charAt(i) > 0x2E7F ? 2 : 1;
        return width;
    }

    private ContextBreakdown() { }

    /** 四类构成的名称（与 {@link #grouped} 的顺序一致） */
    public static final String[] LABELS = {"系统提示", "技能与文件", "工具定义与回执", "历史与推理"};

    /** 本地估算的分项归成四类：系统提示 / 技能与文件 / 工具定义与回执 / 历史与推理（Token 数；进度环悬停明细与任务面板共用） */
    public static int[] grouped(ContextBudget.Estimate estimate) {
        if (estimate == null) return new int[] {0, 0, 0, 0};
        return new int[] {
                estimate.system,
                estimate.skills + estimate.images,
                estimate.schema + estimate.args + estimate.tools,
                estimate.summary + estimate.history + estimate.reasoning};
    }

    /** 明细行（由本地估算的分项归并而来）；总估算为 0 时返回空数组（没有内容就不显示明细） */
    public static Row[] rows(ContextBudget.Estimate estimate) {
        if (estimate == null) return new Row[0];
        int[] four = grouped(estimate);
        return parts(four[0], four[1], four[2], four[3]);
    }

    static Row[] parts(int system, int files, int tools, int history) {
        int total = system + files + tools + history;
        if (total <= 0) return new Row[0];
        return new Row[] {
                new Row("系统提示", system, bar(system, total)),
                new Row("技能与文件", files, bar(files, total)),
                new Row("工具定义与回执", tools, bar(tools, total)),
                new Row("历史与推理", history, bar(history, total)),
        };
    }

    /** 悬停提示里的明细文本；没有内容时返回空串 */
    public static String describe(ContextBudget.Estimate estimate) {
        if (estimate == null) return "";
        Row[] rows = rows(estimate);
        if (rows.length == 0) return "";
        StringBuilder out = new StringBuilder();
        for (Row row : rows) out.append(row.text()).append('\n');
        out.append("（本地粗估，合计 ").append(estimate.total()).append(" tokens）");
        return out.toString();
    }

    /** 同上，测试与诊断用 */
    static String describe(int system, int files, int tools, int history) {
        Row[] rows = parts(system, files, tools, history);
        if (rows.length == 0) return "";
        StringBuilder out = new StringBuilder();
        for (Row row : rows) out.append(row.text()).append('\n');
        out.append("（本地粗估，合计 ").append(system + files + tools + history).append(" tokens）");
        return out.toString();
    }

    /** 与占比成正比的条：0 格表示没有，至少 1 格表示“有但很少” */
    static String bar(int part, int total) {
        if (part <= 0 || total <= 0) return "";
        int cells = (int) Math.round(part * (double) BAR_MAX / total);
        if (cells < 1) cells = 1;
        if (cells > BAR_MAX) cells = BAR_MAX;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < cells; i++) out.append('▍');
        return out.toString();
    }
}
