package com.minion.gui.plugin;

import com.minion.core.plugins.PluginConfigStore;
import com.minion.core.plugins.PluginUserConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 插件用户配置的设置表单（能力补齐 WP16）里不依赖界面的那一半：取数据、把表单上的输入算成改动、核对、落盘。
 * 真正的窗口是 {@link PluginConfigDialog}，它只负责摆控件和收集输入。
 *
 * <p>口径：表单上只显示配置项的元数据（名字、说明、类型、必填、默认值、限制）和「现在有没有设置」；
 * 敏感项的值永远不回到表单上（密码框留空，提示已设置 / 未设置），填写的新值只往存储里走。
 */
public final class PluginConfigForm {

    private PluginConfigForm() { }

    /** 设置页的配置表单要的全部数据（后台线程一次取齐，界面线程只负责摆） */
    public static final class Model {
        public final String plugin;
        public final PluginUserConfig schema;
        /** 配置项 → 现在的状态（已设置 / 默认值: … / 未设置） */
        public final Map<String, String> status;
        /** 非敏感的配置项 → 现在有效的值的文字（存了的，或默认值）；敏感项不在这里 */
        public final Map<String, String> current;
        /** 配置现在哪里不齐 / 不对；能用 = null */
        public final String problem;

        Model(String plugin, PluginUserConfig schema, Map<String, String> status, Map<String, String> current, String problem) {
            this.plugin = plugin;
            this.schema = schema;
            this.status = Collections.unmodifiableMap(new LinkedHashMap<String, String>(status));
            this.current = Collections.unmodifiableMap(new LinkedHashMap<String, String>(current));
            this.problem = problem;
        }
    }

    /** 一次保存要做的改动 */
    public static final class Change {
        /** 要存的（配置项 → 文字；敏感项是原样的新值） */
        public final Map<String, String> values = new LinkedHashMap<String, String>();
        /** 要清除的配置项 */
        public final List<String> cleared = new ArrayList<String>();

        public boolean isEmpty() { return values.isEmpty() && cleared.isEmpty(); }

        @Override public String toString() {
            List<String> parts = new ArrayList<String>();
            for (Map.Entry<String, String> e : values.entrySet()) parts.add(e.getKey());
            return "保存 " + parts + "，清除 " + cleared;
        }
    }

    /** 从存储里取表单要的数据。存储读不出来时不抛：status 全部「读不出来」，原因放在 problem 里 */
    public static Model describe(String plugin, PluginUserConfig schema, PluginConfigStore store) {
        Map<String, String> status = new LinkedHashMap<String, String>();
        Map<String, String> current = new LinkedHashMap<String, String>();
        String problem = null;
        try {
            status.putAll(store.status(plugin, schema));
            PluginConfigStore.Stored stored = store.stored(plugin);
            for (PluginUserConfig.Field f : schema.fields.values()) {
                if (f.sensitive) continue;
                if (stored.values.containsKey(f.key)) current.put(f.key, stored.values.get(f.key).getAsString());
                else if (f.defaultValue != null) current.put(f.key, f.defaultValue.getAsString());
            }
            problem = store.problem(plugin, schema);
        } catch (IOException | RuntimeException unreadable) {
            for (String key : schema.fields.keySet()) status.put(key, "读不出来");
            problem = unreadable.getMessage() == null ? unreadable.toString() : unreadable.getMessage();
        }
        return new Model(plugin, schema, status, current, problem);
    }

    /**
     * 表单上的输入 → 改动。非敏感项：文字和现在有效的值相同 = 没改；清空 = 清除（回到默认值或没有值）。
     * 敏感项：留空 = 不动；勾了清除 = 清除。枚举下拉选空 = 清除
     */
    public static Change plan(Model model, Map<String, String> inputs, Set<String> clearSensitive) {
        Change change = new Change();
        for (PluginUserConfig.Field f : model.schema.fields.values()) {
            String input = inputs == null || inputs.get(f.key) == null ? "" : inputs.get(f.key);
            if (f.sensitive) {
                if (clearSensitive != null && clearSensitive.contains(f.key)) change.cleared.add(f.key);
                else if (!input.isEmpty()) change.values.put(f.key, input);
                continue;
            }
            String text = input.trim();
            String now = model.current.get(f.key);
            boolean set = model.status.get(f.key) != null && model.status.get(f.key).startsWith("已设置");
            if (now != null && now.equals(text)) continue;
            if (text.isEmpty()) {
                if (set) change.cleared.add(f.key);   // 存过、现在清空：回到默认值
                continue;
            }
            change.values.put(f.key, text);
        }
        return change;
    }

    /** 改动合不合声明：第一处不对的说明（不含值）；都对或没有改动 = null */
    public static String validate(Model model, Change change) {
        for (Map.Entry<String, String> e : change.values.entrySet()) {
            PluginUserConfig.Field f = model.schema.fields.get(e.getKey());
            if (f == null) return "插件 " + model.plugin + " 没有声明配置项 " + e.getKey();
            if (f.sensitive && e.getValue().isEmpty()) return "「" + f.title + "」是敏感项，不能存空值；不想用就勾「清除」";
            String problem;
            try {
                problem = f.problem(PluginUserConfig.parse(f, f.sensitive ? e.getValue() : e.getValue().trim()));
            } catch (IOException wrongType) {
                problem = wrongType.getMessage();
            }
            if (problem != null) return "「" + f.title + "」的值不对: " + problem;
        }
        return null;
    }

    /** 落盘（后台线程调用）。一处不对就停在那里，返回一句「失败：…」；之前的几项已经保存 */
    public static String apply(PluginConfigStore store, Model model, Change change) {
        int saved = 0, removed = 0;
        try {
            for (Map.Entry<String, String> e : change.values.entrySet()) {
                store.set(model.plugin, model.schema, e.getKey(), e.getValue());
                saved++;
            }
            for (String key : change.cleared)
                if (store.unset(model.plugin, model.schema, key)) removed++;
        } catch (IOException | RuntimeException failed) {
            return "失败：" + (failed.getMessage() == null ? failed.toString() : failed.getMessage());
        }
        return "已保存 " + model.plugin + " 的 " + saved + " 项配置、清除 " + removed + " 项";
    }
}
