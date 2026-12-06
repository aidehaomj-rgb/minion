package com.minion.core.config;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 模型配置：jarDir/model.json 单文件多模型；至少保留一个模型 */
public class ModelManager {

    public static final String FILE_NAME = "model.json";

    private final Path file;
    private final List<ModelConfig> models = new ArrayList<ModelConfig>();
    private String currentName;
    private String defaultName;
    /** One-time migration of the old 80K/120K worksets; later user edits stay user-owned.
     *  v1: 80K/120K → 150K; v2 (2026-11-28): 150000 → blank, because a stored 150000 now counts as an explicit value. */
    private int contextTriggerMigrationVersion;
    private static final int CONTEXT_TRIGGER_MIGRATION = 2;

    private ModelManager(Path file) { this.file = file; }

    /** jar 同目录 model.json；缺失生成默认模型，损坏备份 .bak 后重建 */
    public static ModelManager load(Path jarDir) {
        ModelManager m = new ModelManager(jarDir.resolve(FILE_NAME));
        boolean loaded = false;
        if (Files.exists(m.file)) {
            try {
                loaded = parseInto(m, new String(Files.readAllBytes(m.file), StandardCharsets.UTF_8));
            } catch (Exception e) {
                backupCorrupt(m.file);
            }
        }
        if (!loaded) {
            if (Files.exists(m.file)) backupCorrupt(m.file); // 文件存在但不可用：先备份再重建，避免配置丢失
            m.models.add(createDeepseek());
            m.models.add(createQwen());
            m.currentName = m.models.get(0).displayName;
            m.contextTriggerMigrationVersion = CONTEXT_TRIGGER_MIGRATION;
            m.save();
        }
        // 回退检查：current 指向不存在的模型时取第一个（列表已保证非空且无 null）
        if (m.get(m.currentName) == null) m.currentName = m.models.get(0).displayName;
        if (m.get(m.defaultName) == null) m.defaultName = m.currentName;
        if (loaded && m.contextTriggerMigrationVersion < CONTEXT_TRIGGER_MIGRATION) {
            for (ModelConfig c : m.models) {
                // 第一次（v1）：把旧配置里的 80K/120K 工作区一次性改成当时的 150K 目标
                if (m.contextTriggerMigrationVersion < 1 && usesRequested150kTrigger(c)
                        && (c.stableContextTokens == 80000 || c.stableContextTokens == 120000))
                    c.stableContextTokens = 150000;
                // 第二次（v2，2026-11-28）：「自动压缩点」改成用户填多少就是多少之后，这些被写进去的 150000 会被当成
                // “用户显式填了 150000”——窗口不到 187K 的模型上压缩线会比以前晚（128K 窗口：104857 → 122880），
                // 而用户其实从没填过这个数。留空（0）的规则与改动前逐个相同，所以把恰好是 150000 的条目归一为留空；
                // 窗口不大于 150000 的条目在设置页也会因为 150000 ≥ 窗口而打不开保存。
                if (c.stableContextTokens == 150000) c.stableContextTokens = 0;
            }
            m.contextTriggerMigrationVersion = CONTEXT_TRIGGER_MIGRATION;
            m.save();
        }
        return m;
    }

    /**
     * 只读读取 jar 同目录 model.json（无界面模式 -p / eval --run 用，2026-12-06）：文件缺失或不可用时列表为空；
     * 不生成默认模型、不备份、不迁移、不写盘——命令行不该改动用户配置。条目过滤与字段兜底同 {@link #load}。
     * 返回的实例只供 {@link #list()} / {@link #get(String)} / {@link #defaultModel()} 读取；调用方不要调用会保存的方法。
     */
    public static ModelManager loadReadOnly(Path jarDir) {
        ModelManager m = new ModelManager(jarDir.resolve(FILE_NAME));
        if (Files.exists(m.file)) {
            try {
                parseInto(m, new String(Files.readAllBytes(m.file), StandardCharsets.UTF_8));
            } catch (Exception unusable) {
                m.models.clear();
            }
        }
        if (m.models.isEmpty()) return m;
        if (m.get(m.currentName) == null) m.currentName = m.models.get(0).displayName;
        if (m.get(m.defaultName) == null) m.defaultName = m.currentName;
        return m;
    }

    /** 解析 model.json 文本；没有可用条目返回 false（调用方决定是重建默认还是当作没有配置） */
    private static boolean parseInto(ModelManager m, String json) {
        Holder h = new Gson().fromJson(json, Holder.class);
        if (h != null && h.models != null && !h.models.isEmpty()) { // models 键存在且非空才采用
            for (ModelConfig c : h.models) {
                // 过滤 null / displayName 缺失条目，保证列表无不可用元素
                if (c != null && c.displayName != null && !c.displayName.trim().isEmpty()) {
                    // reasoningEffort 缺失兜底：qwen 默认 xhigh（平台档位最高），其余默认 max
                    if (c.reasoningEffort == null || c.reasoningEffort.trim().isEmpty()) {
                        c.reasoningEffort = "qwen".equalsIgnoreCase(c.provider) ? "xhigh" : "max";
                    }
                    // 旧 model.json 没有该字段时 Gson 读为 0；迁移到安全默认值，
                    // 避免服务端采用常见的 2048 默认上限截断思考/工具调用。
                    if (c.maxOutputTokens <= 0) c.maxOutputTokens = 8192;
                    m.models.add(c);
                }
            }
            if (h.currentModelName != null) m.currentName = h.currentModelName;
            m.defaultName = h.defaultModelName;
            m.contextTriggerMigrationVersion = h.contextTriggerMigrationVersion;
        }
        return !m.models.isEmpty(); // 无有效条目视为未加载成功
    }

    private static boolean usesRequested150kTrigger(ModelConfig c) {
        String name = ((c.modelName == null ? "" : c.modelName) + " "
                + (c.displayName == null ? "" : c.displayName))
                .toLowerCase(java.util.Locale.ROOT).replace('_', '-').replace(' ', '-');
        return name.contains("deepseek") || name.contains("qwen3.8-flash");
    }

    public static ModelConfig createDeepseek() {
        ModelConfig c = new ModelConfig();
        c.displayName = "deepseek-v4-flash";
        c.url = "https://api.deepseek.com/v1/chat/completions";
        c.apiKey = "";
        c.modelName = "deepseek-v4-flash";
        c.provider = "deepseek";
        c.thinking = true;
        c.reasoningEffort = "max";
        c.maxOutputTokens = 8192;
        c.maxContextTokens = 900000;
        c.compressThreshold = 0.8;
        c.keepRecentMessages = 50;
        return c;
    }

    /** 千问（阿里百炼 DashScope OpenAI 兼容模式）；effort 档位至 xhigh（平台默认 xhigh） */
    public static ModelConfig createQwen() {
        ModelConfig c = new ModelConfig();
        c.displayName = "qwen3-max";
        c.url = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
        c.apiKey = "";
        c.modelName = "qwen3-max";
        c.provider = "qwen";
        c.thinking = true;
        c.reasoningEffort = "xhigh";
        c.maxOutputTokens = 8192;
        c.maxContextTokens = 131072;
        c.compressThreshold = 0.8;
        c.keepRecentMessages = 50;
        return c;
    }

    public List<ModelConfig> list() {
        List<ModelConfig> copy = new ArrayList<ModelConfig>();
        for (ModelConfig c : models) copy.add(c);
        return copy;
    }

    public ModelConfig get(String displayName) {
        for (ModelConfig c : models) {
            if (c != null && c.displayName != null && c.displayName.equals(displayName)) return c;
        }
        return null;
    }

    public ModelConfig current() { return get(currentName); }

    public String currentName() { return currentName; }
    /** 新会话默认值；不改变任何已保存会话的模型选择。 */
    public String defaultName() { return get(defaultName) == null ? currentName : defaultName; }
    public ModelConfig defaultModel() { return get(defaultName()); }
    public boolean setDefault(String displayName) {
        if (get(displayName) == null) return false;
        String previous = defaultName;
        defaultName = displayName;
        if (!save()) {
            defaultName = previous;
            return false;
        }
        return true;
    }

    public boolean add(ModelConfig c) {
        if (c == null || c.displayName == null || c.displayName.trim().isEmpty()) return false;
        if (get(c.displayName) != null) return false;
        String previousCurrent = currentName;
        models.add(c);
        if (models.size() == 1) currentName = c.displayName;
        if (!save()) {
            models.remove(c);
            currentName = previousCurrent;
            return false;
        }
        return true;
    }

    public boolean update(ModelConfig c) {
        if (c == null || c.displayName == null) return false;
        ModelConfig old = get(c.displayName);
        if (old == null) return false;
        ModelConfig merged = old.copy();
        merged.url = c.url;
        merged.apiKey = c.apiKey;
        merged.modelName = c.modelName;
        merged.provider = c.provider;
        merged.sessionId = c.sessionId;
        merged.thinking = c.thinking;
        merged.reasoningEffort = c.reasoningEffort;
        merged.maxOutputTokens = c.maxOutputTokens <= 0 ? 8192 : c.maxOutputTokens;
        merged.maxContextTokens = c.maxContextTokens;
        merged.compressThreshold = c.compressThreshold;
        merged.stableContextTokens = c.stableContextTokens;
        merged.keepRecentMessages = c.keepRecentMessages;
        int index = models.indexOf(old);
        models.set(index, merged);
        if (!save()) {
            models.set(index, old);
            return false;
        }
        return true;
    }

    public boolean remove(String displayName) {
        ModelConfig c = get(displayName);
        if (c == null || models.size() <= 1) return false;
        int index = models.indexOf(c);
        String previousCurrent = currentName;
        String previousDefault = defaultName;
        models.remove(c);
        if (currentName.equals(displayName)) currentName = models.get(0).displayName;
        if (displayName.equals(defaultName)) defaultName = currentName;
        if (!save()) {
            models.add(index, c);
            currentName = previousCurrent;
            defaultName = previousDefault;
            return false;
        }
        return true;
    }

    public boolean setCurrent(String displayName) {
        if (get(displayName) == null) return false;
        String previousCurrent = currentName;
        String previousDefault = defaultName;
        currentName = displayName;
        defaultName = displayName; // 保留旧“激活”API设置新会话默认值的兼容行为。
        if (!save()) {
            currentName = previousCurrent;
            defaultName = previousDefault;
            return false;
        }
        return true;
    }

    private boolean save() {
        // 原子写：先写 *.tmp 再 move 覆盖，避免半截文件；失败清理 tmp 并告警
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Holder h = new Holder();
            h.models = models;
            h.currentModelName = currentName;
            h.defaultModelName = defaultName();
            h.contextTriggerMigrationVersion = contextTriggerMigrationVersion;
            Files.createDirectories(file.getParent());
            Files.write(tmp, new Gson().toJson(h).getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) { }
            System.err.println("[minion] 写入 model.json 失败: " + e.getMessage());
            return false;
        }
    }

    private static void backupCorrupt(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // 备份失败仅告警，load 仍继续重建默认
            System.err.println("[minion] model.json 损坏备份失败: " + e.getMessage());
        }
    }

    private static class Holder {
        List<ModelConfig> models;
        String currentModelName;
        String defaultModelName;
        int contextTriggerMigrationVersion;
    }
}
