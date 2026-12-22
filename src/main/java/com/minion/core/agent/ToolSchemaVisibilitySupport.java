package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.ModelCapabilityProfile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 请求级工具 schema 可见性选集（兼容优先）与缓存影响统计。
 * tools.progressive.enabled=false（默认）时完全沿用基线：schemaRouterEnabled=false 返回全量 registry.schemas()，
 * schemaRouterEnabled=true 走 ToolSchemaRouter 关键词裁剪。开启渐进且命中模型能力档时，下发
 * 稳定核心 + 非重型工具 + 已 remember/DiscoverTools 命中的工具（新增项追加在尾部以最大化前缀缓存复用）。
 * 只影响发给 API 的 tools 数组，绝不增删 ToolRegistry 中的工具或执行权限。
 */
public final class ToolSchemaVisibilitySupport {

    public static final String ENABLED_KEY = "tools.progressive.enabled";
    public static final String TIERS_KEY = "tools.progressive.modelTiers";
    public static final String SUPPORTS_REF_KEY = "tools.progressive.supportsToolReference";

    /** 稳定核心工具名（全部按注册表真实工具名核对；按小写比较，输出时保持 registry 原顺序与原始 schema 对象） */
    public static final Set<String> STABLE_CORE_TOOLS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "read", "write", "edit", "multiedit", "applypatch", "bash", "glob", "grep",
            "todowrite", "todoread", "discovertools", "toolsearch")));

    private static final class Stats {
        String lastSerialized;
        String lastToolsHash = "";
        int requestCount, toolsChangedCount, toolsStableCount, growthChanges;
        long lastSavedTokens, lastSavedChars, totalSavedTokens, totalSavedChars;
        String lastMode = "compat";
    }

    private static final Map<AgentLoop, Stats> STATS = Collections.synchronizedMap(new WeakHashMap<AgentLoop, Stats>());

    private ToolSchemaVisibilitySupport() { }

    private static Config configOf(AgentLoop loop) {
        return loop == null || loop.confirmGate == null ? null : loop.confirmGate.config();
    }

    public static boolean isProgressiveActive(AgentLoop loop) {
        Config cfg = configOf(loop);
        if (cfg == null || !Boolean.parseBoolean(cfg.get("tools.progressive.enabled", "false"))) return false;
        return modelTierMatches(loop, cfg);
    }

    public static boolean supportsToolReference(AgentLoop loop) {
        Config cfg = configOf(loop);
        return cfg != null && Boolean.parseBoolean(cfg.get("tools.progressive.supportsToolReference", "false"));
    }

    /** 模型能力档判定：ALL=所有模型；TOOLS=能力探测 TOOLS=SUPPORTED；其余按模型名包含或探测指纹精确匹配（逗号/空白分隔）。 */
    static boolean modelTierMatches(AgentLoop loop, Config cfg) {
        String tiers = cfg.get("tools.progressive.modelTiers", "ALL");
        if (tiers == null || tiers.trim().isEmpty()) return false;
        String modelName = loop.session.modelOverride != null ? loop.session.modelOverride : loop.session.modelName;
        String modelLower = modelName == null ? "" : modelName.toLowerCase(Locale.ROOT);
        ModelCapabilityProfile profile = loop.currentToolProfile();
        String fingerprint = profile != null && profile.fingerprint != null ? profile.fingerprint : "";
        for (String token : tiers.split("[,，;；\\s]+")) {
            if (token.isEmpty()) continue;
            if ("ALL".equalsIgnoreCase(token)) return true;
            if ("TOOLS".equalsIgnoreCase(token)) {
                if (profile != null && profile.state(ModelCapabilityProfile.Capability.TOOLS,
                        System.currentTimeMillis()) == ModelCapabilityProfile.State.SUPPORTED) return true;
                continue;
            }
            if (modelLower.contains(token.toLowerCase(Locale.ROOT))) return true;
            if (!fingerprint.isEmpty() && fingerprint.equalsIgnoreCase(token)) return true;
        }
        return false;
    }

    public static List<JsonObject> selectToolsForRequest(AgentLoop agentLoop) {
        List<JsonObject> full = agentLoop.registry.schemas();
        boolean progressive = isProgressiveActive(agentLoop);
        List<JsonObject> chosen = new ArrayList<JsonObject>();
        String mode;
        if (progressive) {
            Map<String, JsonObject> byLowerName = new LinkedHashMap<String, JsonObject>();
            for (JsonObject schema : full) {
                String name = functionName(schema);
                if (name == null) continue;
                byLowerName.put(name.toLowerCase(Locale.ROOT), schema);
            }
            Set<String> included = new HashSet<String>();
            for (JsonObject schema : full) {
                String name = functionName(schema);
                if (name == null) continue;
                String key = name.toLowerCase(Locale.ROOT);
                if (STABLE_CORE_TOOLS.contains(key) || !ToolSchemaRouter.isHeavyToolName(key)) {
                    chosen.add(schema);
                    included.add(key);
                }
            }
            for (String remembered : agentLoop.schemaRouter.requestedNames()) {
                if (included.contains(remembered)) continue;
                JsonObject schema = byLowerName.get(remembered);
                if (schema != null) {
                    chosen.add(schema);
                    included.add(remembered);
                }
            }
            mode = "progressive";
        } else if (agentLoop.schemaRouterEnabled) {
            chosen = agentLoop.schemaRouter.select(full,
                    agentLoop.session.taskState.objective + "\n" + agentLoop.session.taskState.latestRequirement());
            mode = "router";
        } else {
            chosen = full;
            mode = "compat";
        }
        recordStats(agentLoop, chosen, full, mode);
        return chosen;
    }

    private static String functionName(JsonObject schema) {
        try {
            if (schema == null || !schema.has("function") || !schema.get("function").isJsonObject()) return null;
            JsonObject fn = schema.getAsJsonObject("function");
            if (!fn.has("name") || !fn.get("name").isJsonPrimitive()) return null;
            String name = fn.get("name").getAsString();
            return name == null || name.trim().isEmpty() ? null : name.trim();
        } catch (RuntimeException invalid) { return null; }
    }

    private static void recordStats(AgentLoop loop, List<JsonObject> chosen, List<JsonObject> full, String mode) {
        String serialized = chosen.toString();
        String hash = StopGate.digest(serialized);
        Stats s = STATS.get(loop);
        if (s == null) {
            s = new Stats();
            STATS.put(loop, s);
        }
        synchronized (s) {
            s.requestCount++;
            if (s.lastSerialized != null) {
                if (s.lastSerialized.equals(serialized)) s.toolsStableCount++;
                else {
                    s.toolsChangedCount++;
                    if (chosen.size() > previousSelectedSize(s.lastSerialized)) s.growthChanges++;
                }
            }
            s.lastSerialized = serialized;
            s.lastToolsHash = hash;
            s.lastMode = mode;
            long fullTokens = TokenCounter.estimate(full.toString());
            long curTokens = TokenCounter.estimate(serialized);
            s.lastSavedTokens = Math.max(0L, fullTokens - curTokens);
            s.lastSavedChars = Math.max(0L, full.toString().length() - serialized.length());
            s.totalSavedTokens += s.lastSavedTokens;
            s.totalSavedChars += s.lastSavedChars;
        }
    }

    private static int previousSelectedSize(String jsonArraySerialized) {
        return com.google.gson.JsonParser.parseString(jsonArraySerialized).getAsJsonArray().size();
    }

    public static int growthChangeCount(AgentLoop loop) { return stat(loop).growthChanges; }

    public static String lastToolsHash(AgentLoop loop) { return stat(loop).lastToolsHash; }
    public static String lastSelectionHash(AgentLoop loop) { return lastToolsHash(loop); }
    public static int toolsChangedCount(AgentLoop loop) { return stat(loop).toolsChangedCount; }
    public static int toolsStableCount(AgentLoop loop) { return stat(loop).toolsStableCount; }
    public static int requestCount(AgentLoop loop) { return stat(loop).requestCount; }
    public static long lastSavedTokens(AgentLoop loop) { return stat(loop).lastSavedTokens; }
    public static long lastSavedChars(AgentLoop loop) { return stat(loop).lastSavedChars; }
    public static long totalSavedTokens(AgentLoop loop) { return stat(loop).totalSavedTokens; }
    public static long totalSavedChars(AgentLoop loop) { return stat(loop).totalSavedChars; }
    public static String lastMode(AgentLoop loop) { return stat(loop).lastMode; }

    private static Stats stat(AgentLoop loop) {
        Stats s = STATS.get(loop);
        if (s != null) return s;
        Stats fresh = new Stats();
        STATS.put(loop, fresh);
        return fresh;
    }

    public static JsonObject stats(AgentLoop loop) {
        Stats s = stat(loop);
        synchronized (s) {
            JsonObject o = new JsonObject();
            o.addProperty("mode", s.lastMode);
            o.addProperty("toolsHash", s.lastToolsHash);
            o.addProperty("requestCount", s.requestCount);
            o.addProperty("toolsChangedCount", s.toolsChangedCount);
            o.addProperty("toolsStableCount", s.toolsStableCount);
            o.addProperty("lastSavedTokens", s.lastSavedTokens);
            o.addProperty("lastSavedChars", s.lastSavedChars);
            o.addProperty("totalSavedTokens", s.totalSavedTokens);
            o.addProperty("totalSavedChars", s.totalSavedChars);
            o.addProperty("tokenScope", "TokenCounter_local_estimate_not_server_usage");
            return o;
        }
    }
}
