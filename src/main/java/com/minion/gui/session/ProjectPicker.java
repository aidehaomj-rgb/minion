package com.minion.gui.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 新建对话时的项目名匹配与显示名，纯函数：/new [项目名] 与侧栏的项目清单共用。 */
public final class ProjectPicker {
    private ProjectPicker() { }

    /** 侧栏与清单里显示的项目名：默认工作空间显示为「默认项目」 */
    public static String displayName(String name) {
        return name == null ? "" : "default".equals(name) ? "默认项目" : name;
    }

    /** 一组项目名的显示形式（提示“可用项目”时用；用户在界面上看到的就是这些名字） */
    public static List<String> displayNames(List<String> names) {
        List<String> out = new ArrayList<String>();
        if (names != null) for (String name : names) if (name != null) out.add(displayName(name));
        return out;
    }

    /** 按用户看到的名字精确找项目：内部名或显示名（如「默认项目」）完全一致才算；返回内部名，没有返回 null */
    public static String exact(List<String> names, String query) {
        if (names == null || query == null) return null;
        String q = query.trim();
        for (String name : names) if (name != null && (name.equals(q) || displayName(name).equals(q))) return name;
        return null;
    }

    /**
     * 按 /new 的参数找项目：精确 → 前缀 → 包含，取第一个有命中的级别，不分大小写。
     * 返回该级别的全部命中（按传入顺序）；多于一个表示有歧义，由调用方提示写全名。
     */
    public static List<String> candidates(List<String> names, String query) {
        List<String> none = new ArrayList<String>();
        if (names == null || query == null) return none;
        String q = query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return none;
        for (int level = 0; level < 3; level++) {
            List<String> hits = new ArrayList<String>();
            for (String name : names) {
                if (name == null) continue;
                String n = name.toLowerCase(Locale.ROOT);
                boolean match = level == 0 ? n.equals(q) : level == 1 ? n.startsWith(q) : n.contains(q);
                if (match) hits.add(name);
            }
            if (!hits.isEmpty()) return hits;
        }
        return none;
    }

    /** 项目清单的顺序：first 排第一（清单里回车即选它），其余保持传入顺序；first 不在列表里时原样返回 */
    public static List<String> firstThenRest(List<String> names, String first) {
        List<String> out = new ArrayList<String>();
        if (names == null) return out;
        if (first != null && names.contains(first)) out.add(first);
        for (String name : names) if (name != null && !name.equals(first)) out.add(name);
        return out;
    }
}
