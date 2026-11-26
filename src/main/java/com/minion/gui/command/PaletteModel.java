package com.minion.gui.command;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 命令面板（路线图 T10）的条目与模糊检索，纯函数、可单测。
 * 空查询按组装顺序返回常用项（{@link Item#pinned}）；有查询时在全部条目里匹配，
 * 前缀 &gt; 包含 &gt; 跳字 &gt; 分组名 &gt; 说明命中，同分保持组装顺序。
 */
public final class PaletteModel {

    /** 一条可执行项：分组、主文字、说明、执行动作 */
    public static final class Item {
        public final String group;
        public final String label;
        public final String hint;
        public final Runnable action;
        /** 空查询时是否直接列出；数量多的分组（如较早的会话）只在检索时出现 */
        public final boolean pinned;

        public Item(String group, String label, String hint, Runnable action) {
            this(group, label, hint, action, true);
        }

        public Item(String group, String label, String hint, Runnable action, boolean pinned) {
            this.group = group;
            this.label = label;
            this.hint = hint;
            this.action = action;
            this.pinned = pinned;
        }
    }

    private PaletteModel() { }

    public static List<Item> search(List<Item> items, String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Item> out = new ArrayList<Item>();
        if (q.isEmpty()) {
            for (Item item : items) if (item.pinned) out.add(item);
            return out;
        }
        for (Item item : items) if (score(item, q) >= 0) out.add(item);
        Collections.sort(out, new Comparator<Item>() {
            @Override public int compare(Item a, Item b) {
                return score(b, q) - score(a, q);
            }
        });
        return out;
    }

    /** 匹配得分：越大越靠前；不匹配返回 -1 */
    static int score(Item item, String q) {
        String label = item.label == null ? "" : item.label.toLowerCase(Locale.ROOT);
        String hint = item.hint == null ? "" : item.hint.toLowerCase(Locale.ROOT);
        if (label.startsWith(q)) return 1000 - label.length();
        int at = label.indexOf(q);
        if (at >= 0) return 800 - at * 2 - label.length() / 4;
        int spread = subsequence(label, q);
        if (spread >= 0) return 500 - spread;
        at = item.group == null ? -1 : item.group.toLowerCase(Locale.ROOT).indexOf(q);
        if (at >= 0) return 350 - at;   /* 直接输分组名（主题/命令…）就列出这一组 */
        at = hint.indexOf(q);
        if (at >= 0) return 300 - at;
        return -1;
    }

    /** 查询的每个字符是否按顺序出现在文本里；是则返回首尾跨度（越小越紧凑），否则 -1 */
    static int subsequence(String text, String q) {
        int first = -1, last = -1, index = 0;
        for (int i = 0; i < text.length() && index < q.length(); i++) {
            if (text.charAt(i) == q.charAt(index)) {
                if (first < 0) first = i;
                last = i;
                index++;
            }
        }
        return index == q.length() && first >= 0 ? last - first - (q.length() - 1) : -1;
    }
}
