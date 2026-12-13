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
 * <li>默认模型有意没填密钥（内网不校验密钥的本地模型）：config.properties 没写 {@code model.url} → 用它自己的地址；
 *     写了 → 按 config.properties 取；</li>
 * <li>其余情况按 config.properties 取——但这条路必须有人显式配了地址或密钥。没配的话取到的是出厂地址
 *     （{@code https://api.deepseek.com}）加空密钥：必然失败，提示词却出了本机。</li>
 * </ol>
 *
 * <p>最后一种情况是 {@link Resolved#configurationError}（2026-12-13 审查整改），调用方必须直接报错、一个请求都不发。
 * 以前下面三种情况都会悄悄落到那条路上：</p>
 * <ul>
 * <li>默认模型的密钥是解不开的 {@code secret:} 引用（密钥库不可用或条目丢失）；</li>
 * <li>model.json 在、但读不了（损坏、不是 JSON 对象），或者 {@code --model} 指名的模型不存在；</li>
 * <li>根本没有配置过模型。</li>
 * </ul>
 *
 * <p>然后 {@code --config model.*} 逐条叠加上去（换输出上限、上下文窗口等），来源不变。
 * {@code --config model.key=…} 另给了密钥（解不开的引用那一种），或者 {@code --config model.url=…} / {@code model.key=…}
 * 另给了地址或密钥（没显式配置那一种），配置错误就不成立。</p>
 *
 * <p>「本来就没填密钥的模型」不是配置错误：照常往下走，由模型那头决定认不认。</p>
 */
public final class HeadlessModelConfig {
    private HeadlessModelConfig() { }

    public static final class Resolved {
        public final ModelConfig model;
        /** model.json（界面里配置的模型）或 config.properties */
        public final String source;
        /** model.json 里的密钥引用解不开的原因（密钥库不可用或条目缺失；2026-12-13 WP3）；没有就是 null */
        public final String credentialWarning;
        /**
         * 配置错误（2026-12-13 审查整改）：照这个配置发请求，只会打到出厂的公网地址、带着空密钥。
         * 调用方必须直接报错、一个请求都不发。没有就是 null
         */
        public final String configurationError;
        /** model.json 存在但没被用上的原因（读不了、不是 JSON 对象、没有可用条目）；没有就是 null */
        public final String storedProblem;

        Resolved(ModelConfig model, String source) { this(model, source, null, null, null); }
        Resolved(ModelConfig model, String source, String credentialWarning) { this(model, source, credentialWarning, null, null); }
        Resolved(ModelConfig model, String source, String credentialWarning, String configurationError, String storedProblem) {
            this.model = model;
            this.source = source;
            this.credentialWarning = credentialWarning;
            this.configurationError = configurationError;
            this.storedProblem = storedProblem;
        }
    }

    public static Resolved resolve(Path jarDir, Config config, String modelOverride, List<String> configOverrides) {
        // 2026-12-13 WP3：界面把密钥存进密钥库之后，model.json 里只有 secret: 引用，命令行要接同一个密钥库才解得开
        ModelManager stored = ModelManager.loadReadOnly(jarDir,
                com.minion.core.security.SecretStore.shared(jarDir, config.secretStoreV2()));
        String selector = modelOverride == null ? "" : modelOverride.trim();
        ModelConfig named = null;
        if (!selector.isEmpty()) {
            named = stored.get(selector);
            if (named == null) named = byModelName(stored, selector);
        }
        boolean propertiesKey = hasKey(config.get("model.key", ""));
        boolean propertiesUrl = hasKey(config.get("model.url", ""));

        ModelConfig model;
        String source;
        boolean keyUnresolved;
        if (named != null) {
            model = named.copy();
            source = "model.json";
            keyUnresolved = stored.credentialUnresolved(named);
        } else if (propertiesKey) {
            model = fromProperties(config, modelOverride);
            source = "config.properties";
            keyUnresolved = false;
        } else {
            ModelConfig defaults = stored.defaultModel();
            keyUnresolved = stored.credentialUnresolved(defaults);
            // 有意没填密钥的模型用它自己的地址。以前这种情况也退回 config.properties，那里没写地址时就是出厂的公网地址
            if (defaults != null && (hasKey(defaults.apiKey) || keyUnresolved || !propertiesUrl)) {
                model = defaults.copy();
                source = "model.json";
            } else {
                model = fromProperties(config, modelOverride);
                source = "config.properties";
            }
        }

        String error = null;
        if (keyUnresolved) {
            error = "模型「" + model.displayName + "」的密钥在密钥库里，现在解不开（" + stored.credentialWarning() + "）";
        } else if (!propertiesKey && "config.properties".equals(source) && !propertiesUrl) {
            // 走到 config.properties 这条路、又只有它自己（没有 model.json 可用）：必须有人显式配过地址或密钥
            error = stored.loadProblem() != null
                    ? "model.json 读不了（" + stored.loadProblem() + "），config.properties 也没有配 model.key / model.url"
                    : !selector.isEmpty()
                    ? "model.json 里没有名为「" + selector + "」的模型，config.properties 也没有配 model.key / model.url"
                    : "没有配置模型：没有可用的 model.json，config.properties 也没有配 model.key / model.url";
        }

        boolean typedKey = false, typedUrl = false;
        if (configOverrides != null) for (String override : configOverrides) {
            applyToModel(model, override);
            int eq = override.indexOf('=');
            if (eq <= 0) continue;
            String key = override.substring(0, eq).trim();
            if ("model.key".equals(key)) typedKey = hasKey(override.substring(eq + 1));
            else if ("model.url".equals(key)) typedUrl = hasKey(override.substring(eq + 1));
        }
        // --config 另给了密钥：解不开的引用不成立。另给了地址或密钥：「没有显式配置」不成立
        if (error != null && (typedKey || typedUrl && !keyUnresolved)) error = null;
        return new Resolved(model, source, stored.credentialWarning(), error, stored.loadProblem());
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
