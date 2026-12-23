package com.minion.core.config;

/**
 * P1-A 后台持久会话与 P1-B 上下文分层压缩/工具预算的专用配置小类。
 * 不占用 FeatureFlags 目录与 RuntimeFeatureSettings 结构；所有键同步写入 src/resource/config.properties，
 * 代码回落默认值与模板值逐一相同（由 ConfigFactTableTest 核对）。
 * 刻意不读取未接线键 bash.autoBackground / bash.sessionEnv.enabled，它们继续归九项未接线配置收尾分支处理。
 */
public class SessionContextConfig {
    public boolean bashSessionCursorEnabled = true;
    public long bashSessionBufferMaxBytes = 4194304L;
    public int bashSessionStdinMaxBytes = 65536;
    public long bashSessionStdinTimeoutMillis = 10000L;
    public long bashSessionProcessTimeoutMillis = 0L;

    public boolean layeredCompactionEnabled = false;
    public int layeredKeepRecentMessages = 24;
    public int layeredFullTriggerTokens = 32000;

    public boolean toolBudgetEnabled = false;
    public int toolSingleMaxChars = 12000;
    public int toolBatchMaxChars = 60000;
    public int toolSingleMaxTokens = 0;
    public int toolBatchMaxTokens = 0;
    public String toolBudgetTier = "balanced";

    public boolean toolExternalizeEnabled = true;
    public long toolExternalMaxFileBytes = 16777216L;
    public int toolExternalMaxFilesPerSession = 500;
    public long toolExternalRetentionDays = 3L;

    public SessionContextConfig() { }

    public SessionContextConfig(Config config) {
        if (config == null) return;
        bashSessionCursorEnabled = bool(config, "bash.session.cursor.enabled", "true");
        bashSessionBufferMaxBytes = numLong(config, "bash.session.buffer.maxBytes", "4194304", 65536L, 67108864L);
        bashSessionStdinMaxBytes = (int) numLong(config, "bash.session.stdin.maxBytes", "65536", 1024L, 1048576L);
        bashSessionStdinTimeoutMillis = numLong(config, "bash.session.stdin.timeoutMillis", "10000", 1L, 300000L);
        bashSessionProcessTimeoutMillis = numLong(config, "bash.session.process.timeoutMillis", "0", 0L, 86400000L);

        layeredCompactionEnabled = bool(config, "context.layeredCompaction.enabled", "false");
        layeredKeepRecentMessages = (int) numLong(config, "context.layeredCompaction.keepRecentMessages", "24", 1L, 1000L);
        layeredFullTriggerTokens = (int) numLong(config, "context.layeredCompaction.fullTriggerTokens", "32000", 1024L, 2000000L);

        toolBudgetEnabled = bool(config, "context.toolBudget.enabled", "false");
        toolSingleMaxChars = (int) numLong(config, "context.toolBudget.singleMaxChars", "12000", 512L, 2000000L);
        toolBatchMaxChars = (int) numLong(config, "context.toolBudget.batchMaxChars", "60000", 512L, 8000000L);
        toolSingleMaxTokens = (int) numLong(config, "context.toolBudget.singleMaxTokens", "0", 0L, 500000L);
        toolBatchMaxTokens = (int) numLong(config, "context.toolBudget.batchMaxTokens", "0", 0L, 2000000L);
        toolBudgetTier = tier(config.get("context.toolBudget.tier", "balanced"));

        toolExternalizeEnabled = bool(config, "context.toolExternalize.enabled", "true");
        toolExternalMaxFileBytes = numLong(config, "context.toolExternalize.maxFileBytes", "16777216", 65536L, 268435456L);
        toolExternalMaxFilesPerSession = (int) numLong(config, "context.toolExternalize.maxFilesPerSession", "500", 16L, 100000L);
        toolExternalRetentionDays = numLong(config, "context.toolExternalize.retentionDays", "3", 0L, 3650L);
    }

    public static SessionContextConfig fromConfig(Config config) {
        return config == null ? new SessionContextConfig() : new SessionContextConfig(config);
    }

    public SessionContextConfig copy() {
        SessionContextConfig c = new SessionContextConfig();
        c.bashSessionCursorEnabled = bashSessionCursorEnabled;
        c.bashSessionBufferMaxBytes = bashSessionBufferMaxBytes;
        c.bashSessionStdinMaxBytes = bashSessionStdinMaxBytes;
        c.bashSessionStdinTimeoutMillis = bashSessionStdinTimeoutMillis;
        c.bashSessionProcessTimeoutMillis = bashSessionProcessTimeoutMillis;
        c.layeredCompactionEnabled = layeredCompactionEnabled;
        c.layeredKeepRecentMessages = layeredKeepRecentMessages;
        c.layeredFullTriggerTokens = layeredFullTriggerTokens;
        c.toolBudgetEnabled = toolBudgetEnabled;
        c.toolSingleMaxChars = toolSingleMaxChars;
        c.toolBatchMaxChars = toolBatchMaxChars;
        c.toolSingleMaxTokens = toolSingleMaxTokens;
        c.toolBatchMaxTokens = toolBatchMaxTokens;
        c.toolBudgetTier = toolBudgetTier;
        c.toolExternalizeEnabled = toolExternalizeEnabled;
        c.toolExternalMaxFileBytes = toolExternalMaxFileBytes;
        c.toolExternalMaxFilesPerSession = toolExternalMaxFilesPerSession;
        c.toolExternalRetentionDays = toolExternalRetentionDays;
        return c;
    }

    public String tier() { return toolBudgetTier; }

    private static String tier(String raw) {
        if ("small".equalsIgnoreCase(raw)) return "small";
        if ("large".equalsIgnoreCase(raw)) return "large";
        return "balanced";
    }

    private static boolean bool(Config config, String key, String def) {
        String v = config.get(key, def);
        return "true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v) ? Boolean.parseBoolean(v) : Boolean.parseBoolean(def);
    }

    private static long numLong(Config config, String key, String def, long min, long max) {
        long v;
        try { v = Long.parseLong(config.get(key, def).trim()); }
        catch (Exception e) { v = Long.parseLong(def); }
        return Math.max(min, Math.min(max, v));
    }
}
