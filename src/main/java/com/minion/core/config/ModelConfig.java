package com.minion.core.config;

/** 模型配置项（model.json 条目，字段名 = JSON 键） */
public class ModelConfig {

    public String displayName;
    public String url;
    public String apiKey;
    public String modelName;
    public String provider;
    /** SFM Agent Gateway 会话 ID；sfm-agent 模式必填。 */
    public String sessionId;
    /** 协议类型：qwen/deepseek 使用 OpenAI Chat Completions；sfm-agent 使用 SFM Agent Gateway。 */
    public boolean thinking;
    public String reasoningEffort;
    /** 单次回复最大 token；与上下文窗口是两个独立限制。 */
    public int maxOutputTokens;
    public int maxContextTokens;
    public double compressThreshold;
    /** 自动压缩点（估算输入达到此值即压缩）：0 = 留空，默认 150K 与比例线取小；≥ 8192 = 用户按模型指定，
     *  只受「窗口 − 输出余量」封顶，不被 compressThreshold 提前。设置页叫「自动压缩点 (token)」。
     *  运行时与子 Agent 之间传的必须是这个原始值（传已代入默认的 150K 会被当成显式值）。 */
    public int stableContextTokens;
    public int keepRecentMessages;

    public ModelConfig() { }

    /** 深拷贝（编辑表单用，避免污染列表中对象） */
    public ModelConfig copy() {
        ModelConfig c = new ModelConfig();
        c.displayName = displayName;
        c.url = url;
        c.apiKey = apiKey;
        c.modelName = modelName;
        c.provider = provider;
        c.sessionId = sessionId;
        c.thinking = thinking;
        c.reasoningEffort = reasoningEffort;
        c.maxOutputTokens = maxOutputTokens;
        c.maxContextTokens = maxContextTokens;
        c.compressThreshold = compressThreshold;
        c.stableContextTokens = stableContextTokens;
        c.keepRecentMessages = keepRecentMessages;
        return c;
    }
}
