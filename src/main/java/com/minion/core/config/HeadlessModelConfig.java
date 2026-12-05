package com.minion.core.config;

import java.nio.file.Path;
import java.util.List;

/**
 * 无界面模式（-p / eval --run）用哪个模型（2026-12-06，Win7 内网适配 T3）。
 *
 * <p>以前只认 config.properties 的 {@code model.*} 键，而界面里配置的模型存在 jar 同目录的 model.json——
 * 内网用户在界面里填好地址和密钥之后跑冒烟脚本，命令行拿到的仍是空密钥，必然 401。现在按下面的顺序取基础配置：</p>
 * <ol>
 * <li>{@code --model} 指名 model.json 里的某个模型（按显示名或模型名匹配）→ 用它；</li>
 * <li>config.properties 里有非空 {@code model.key} → 用 config.properties
 *     （给 SDK / 脚本用的显式配置优先，行为与以前相同）；</li>
 * <li>model.json 的默认模型带非空密钥 → 用它（与界面同一个配置对象，能力档案指纹也一致）；</li>
 * <li>其余情况仍按 config.properties 取（通常因为没有密钥而失败，报错与以前相同）。</li>
 * </ol>
 * 然后 {@code --config model.*} 逐条叠加上去（换输出上限、上下文窗口等），来源不变。
 */
public final class HeadlessModelConfig {
    private HeadlessModelConfig() { }

    public static final class Resolved {
        public final ModelConfig model;
        /** model.json（界面里配置的模型）或 config.properties */
        public final String source;
        Resolved(ModelConfig model, String source) { this.model = model; this.source = source; }
    }

    public static Resolved resolve(Path jarDir, Config config, String modelOverride, List<String> configOverrides) {
        Resolved base = base(jarDir, config, modelOverride);
        ModelConfig model = base.model.copy();
        if (configOverrides != null)
            for (String override : configOverrides) applyToModel(model, override);
        return new Resolved(model, base.source);
    }

    private static Resolved base(Path jarDir, Config config, String modelOverride) {
        if (modelOverride != null && !modelOverride.trim().isEmpty()) {
            ModelManager stored = ModelManager.loadReadOnly(jarDir);
            ModelConfig named = stored.get(modelOverride.trim());
            if (named == null) named = byModelName(stored, modelOverride.trim());
            if (named != null) return new Resolved(named.copy(), "model.json");
        }
        if (hasKey(config.get("model.key", "")))
            return new Resolved(fromProperties(config, modelOverride), "config.properties");
        ModelConfig stored = ModelManager.loadReadOnly(jarDir).defaultModel();
        if (stored != null && hasKey(stored.apiKey)) return new Resolved(stored.copy(), "model.json");
        return new Resolved(fromProperties(config, modelOverride), "config.properties");
    }

    private static ModelConfig byModelName(ModelManager stored, String modelName) {
        for (ModelConfig c : stored.list()) if (modelName.equals(c.modelName)) return c;
        return null;
    }

    /** {@code --config model.<字段>=值} 叠加到模型配置上；不在 ModelConfig 里的 model.* 键不动它 */
    private static void applyToModel(ModelConfig model, String override) {
        int eq = override.indexOf('=');
        if (eq <= 0) return;
        String key = override.substring(0, eq).trim(), value = override.substring(eq + 1);
        if ("model.url".equals(key)) model.url = value;
        else if ("model.key".equals(key)) model.apiKey = value;
        else if ("model.name".equals(key)) model.modelName = value.trim();
        else if ("model.provider".equals(key)) model.provider = value;
        else if ("model.thinking".equals(key)) model.thinking = Boolean.parseBoolean(value.trim());
        else if ("model.reasoningEffort".equals(key)) model.reasoningEffort = value.trim();
        else if ("model.maxOutputTokens".equals(key)) model.maxOutputTokens = Integer.parseInt(value.trim());
        else if ("model.maxContextTokens".equals(key)) model.maxContextTokens = contextWindow(value.trim());
        else if ("model.compressThreshold".equals(key)) model.compressThreshold = threshold(value.trim());
    }

    /** config.properties 的 model.* 键；解析与以前的 HeadlessRunner 逐项相同（输出上限填了非法值照旧抛异常） */
    static ModelConfig fromProperties(Config config, String modelOverride) {
        ModelConfig m = new ModelConfig();
        m.modelName = modelOverride != null && !modelOverride.trim().isEmpty() ? modelOverride.trim()
                : config.get("model.name", "deepseek-v4-flash");
        m.displayName = m.modelName;
        m.url = config.get("model.url", "https://api.deepseek.com/v1/chat/completions");
        m.apiKey = config.get("model.key", "");
        m.provider = config.get("model.provider", "");
        m.sessionId = null;
        m.thinking = Boolean.parseBoolean(config.get("model.thinking", "true"));
        m.reasoningEffort = config.get("model.reasoningEffort", "max");
        m.maxOutputTokens = Integer.parseInt(config.get("model.maxOutputTokens", "8192"));
        m.maxContextTokens = contextWindow(config.get("model.maxContextTokens", "128000"));
        m.stableContextTokens = 0;
        m.compressThreshold = threshold(config.get("model.compressThreshold", ".8"));
        return m;
    }

    /** 上下文窗口：填了非法值按默认窗口（与以前一致） */
    public static int contextWindow(String raw) {
        try { return Integer.parseInt(raw); }
        catch (NumberFormatException ignored) { return 128000; }
    }

    /** 压缩比例：填了非法值按 0.8（与以前一致） */
    public static double threshold(String raw) {
        try { return Double.parseDouble(raw); }
        catch (NumberFormatException ignored) { return 0.8; }
    }

    private static boolean hasKey(String key) { return key != null && !key.trim().isEmpty(); }
}
