package com.minion.core.eval;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Minimal JSONL trace used by the deterministic evaluator. */
public final class EvalTrace {

    public final Path file;
    public final List<JsonObject> events = new ArrayList<JsonObject>();
    /** 文件末尾是一条没写完的行（子进程被强杀时写到一半）：已跳过，不算坏文件 */
    public boolean truncatedTail;

    private EvalTrace(Path file) { this.file = file; }

    public static EvalTrace load(Path file) throws Exception {
        EvalTrace trace = new EvalTrace(file);
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        boolean terminated = text.isEmpty() || text.endsWith("\n") || text.endsWith("\r");
        String[] lines = text.split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNo = i + 1;
            if (line.trim().isEmpty()) continue;
            try {
                JsonElement parsed = JsonParser.parseString(line);
                if (!parsed.isJsonObject()) throw new IllegalArgumentException("not object");
                trace.events.add(parsed.getAsJsonObject());
            } catch (RuntimeException invalid) {
                // 只容忍“最后一行且文件没有以换行结尾”：那是写到一半被截断，整份轨迹作废会让所有用例都没有报告。
                // 中间行损坏仍然报错
                boolean last = i == lines.length - 1;
                if (last && !terminated) { trace.truncatedTail = true; break; }
                throw new IllegalArgumentException("trace 第 " + lineNo + " 行不是 JSON 对象: " + file);
            }
        }
        return trace;
    }

    /** EvalCli 追加的运行期失败标记（timeout / process_exit）。子进程自己只会发 success / error_* */
    public String runFailure() {
        for (JsonObject event : events) {
            if (!"result".equals(type(event))) continue;
            String subtype = string(event, "subtype");
            if ("timeout".equals(subtype) || "process_exit".equals(subtype)) return subtype;
        }
        return "";
    }

    /** result 事件的 subtype（success / error_max_turns / task_budget …）；没有 result 事件为空串 */
    public String resultSubtype() {
        for (int i = events.size() - 1; i >= 0; i--) {
            JsonObject event = events.get(i);
            if ("result".equals(type(event))) return string(event, "subtype");
        }
        return "";
    }

    public int toolCalls() {
        Set<String> ids = new HashSet<String>();
        int anonymous = 0;
        for (JsonObject event : events) {
            if ("tool_call".equals(type(event))) {
                String id = id(event);
                if (id.isEmpty()) anonymous++;
                else ids.add(id);
            } else if ("tool_progress".equals(type(event))) {
                String id = string(event, "tool_use_id");
                if (!id.isEmpty()) ids.add(id);
                else if (string(event, "status").isEmpty() || "completed".equals(string(event, "status")))
                    anonymous++;
            } else if ("message".equals(type(event))) {
                JsonObject message = object(event, "payload.message");
                if (message != null && message.has("toolCalls") && message.get("toolCalls").isJsonArray()) {
                    for (JsonElement call : message.getAsJsonArray("toolCalls")) {
                        if (!call.isJsonObject()) { anonymous++; continue; }
                        String id = id(call.getAsJsonObject());
                        if (id.isEmpty()) anonymous++;
                        else ids.add(id);
                    }
                }
            }
        }
        return ids.size() + anonymous;
    }

    public long durationMillis() {
        long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
        for (JsonObject event : events) {
            long at = timestamp(event);
            if (at <= 0) continue;
            min = Math.min(min, at);
            max = Math.max(max, at);
        }
        for (JsonObject event : events) {
            if ("result".equals(type(event)) && event.has("duration_ms") && !event.get("duration_ms").isJsonNull())
                return Math.max(0L, event.get("duration_ms").getAsLong());
        }
        return min == Long.MAX_VALUE ? 0L : Math.max(0L, max - min);
    }

    public String finalState() {
        for (int i = events.size() - 1; i >= 0; i--) {
            JsonObject event = events.get(i);
            if (event.has("state") && !event.get("state").isJsonNull()) return event.get("state").getAsString();
            if ("task".equals(type(event)) && event.has("finalState")) return event.get("finalState").getAsString();
            if ("result".equals(type(event)) && event.has("is_error"))
                return event.get("is_error").getAsBoolean() ? "failed" : "completed";
        }
        return "";
    }

    public String finalContent() {
        for (int i = events.size() - 1; i >= 0; i--) {
            JsonObject event = events.get(i);
            if ("assistant".equals(type(event)) && event.has("content") && !event.get("content").isJsonNull())
                return event.get("content").getAsString();
            if ("assistant".equals(type(event))) {
                JsonObject message = object(event, "message");
                if (message != null && message.has("content") && !message.get("content").isJsonNull())
                    return message.get("content").getAsString();
            }
            if ("message".equals(type(event))) {
                JsonObject message = object(event, "payload.message");
                if (message != null && "assistant".equalsIgnoreCase(string(message, "role"))
                        && message.has("content") && !message.get("content").isJsonNull())
                    return message.get("content").getAsString();
            }
        }
        StringBuilder streamed = new StringBuilder();
        for (JsonObject event : events) {
            if ("stream_event".equals(type(event)) && "text_delta".equals(string(event, "event")))
                streamed.append(string(event, "delta"));
        }
        return streamed.toString();
    }

    public boolean usedTool(String name) {
        for (JsonObject event : events) {
            String tool = "";
            if ("tool_call".equals(type(event))) tool = firstString(event, "tool", "name");
            else if ("tool_progress".equals(type(event))) tool = string(event, "tool_name");
            else if ("message".equals(type(event))) {
                JsonObject message = object(event, "payload.message");
                if (message != null && message.has("toolCalls") && message.get("toolCalls").isJsonArray())
                    for (JsonElement call : message.getAsJsonArray("toolCalls"))
                        if (call.isJsonObject() && name.equalsIgnoreCase(firstString(call.getAsJsonObject(), "name", "tool")))
                            return true;
            }
            if (name.equalsIgnoreCase(tool)) return true;
        }
        return false;
    }

    // ==================== 2026-12-07 W10：技能金样例评测要看的两样东西 ====================

    /** 轨迹里的一次工具调用：工具名、开始时的参数（拿不到 = null）、结果（true 成功 / false 失败 / null 没看到结果） */
    public static final class ToolUse {
        public final String name;
        public final JsonObject arguments;
        public final Boolean succeeded;
        ToolUse(String name, JsonObject arguments, Boolean succeeded) {
            this.name = name;
            this.arguments = arguments;
            this.succeeded = succeeded;
        }
    }

    /** 按出现顺序列出工具调用；同一次调用（按 id）既出现在 tool_call 又出现在 tool_progress 里只算一次 */
    public List<ToolUse> toolUses() {
        java.util.Map<String, ToolUse> byId = new java.util.LinkedHashMap<String, ToolUse>();
        List<ToolUse> out = new ArrayList<ToolUse>();
        for (JsonObject event : events) {
            String kind = type(event);
            if ("tool_call".equals(kind)) {
                String callId = id(event);
                JsonObject arguments = object(event, "arguments");
                if (arguments == null) arguments = object(event, "input");
                ToolUse use = new ToolUse(firstString(event, "tool", "name"), arguments, null);
                if (callId.isEmpty()) out.add(use); else byId.put(callId, use);
            } else if ("tool_progress".equals(kind)) {
                String callId = string(event, "tool_use_id");
                String status = string(event, "status");
                boolean done = "success".equals(status) || "error".equals(status) || "completed".equals(status);
                JsonObject arguments = null;
                String detail = string(event, "detail");
                if (!done && detail.trim().startsWith("{"))
                    try {
                        JsonElement parsed = JsonParser.parseString(detail);
                        if (parsed.isJsonObject()) arguments = parsed.getAsJsonObject();
                    } catch (RuntimeException notJson) { /* 参数被截断或不是 JSON：当没有参数 */ }
                ToolUse use = new ToolUse(string(event, "tool_name"), arguments, done ? Boolean.valueOf("success".equals(status)) : null);
                if (callId.isEmpty()) {
                    out.add(use);
                } else if (done && byId.containsKey(callId)) {
                    ToolUse started = byId.get(callId);   // 补上这次调用的结果
                    byId.put(callId, new ToolUse(started.name, started.arguments, use.succeeded));
                } else if (!byId.containsKey(callId)) {
                    byId.put(callId, use);   // 只看到结果、没看到开始的调用（轨迹不全）：照常记一笔
                }
            } else if ("message".equals(kind)) {
                JsonObject message = object(event, "payload.message");
                if (message != null && message.has("toolCalls") && message.get("toolCalls").isJsonArray())
                    for (JsonElement call : message.getAsJsonArray("toolCalls")) {
                        if (!call.isJsonObject()) continue;
                        JsonObject item = call.getAsJsonObject();
                        String callId = id(item);
                        JsonObject arguments = object(item, "arguments");
                        if (arguments == null && item.has("arguments") && item.get("arguments").isJsonPrimitive())
                            try {
                                JsonElement parsed = JsonParser.parseString(item.get("arguments").getAsString());
                                if (parsed.isJsonObject()) arguments = parsed.getAsJsonObject();
                            } catch (RuntimeException notJson) { /* 不是 JSON 的参数文本 */ }
                        ToolUse use = new ToolUse(firstString(item, "name", "tool"), arguments, null);
                        if (callId.isEmpty()) out.add(use); else byId.put(callId, use);
                    }
            }
        }
        out.addAll(byId.values());
        return out;
    }

    /**
     * 这次运行里技能有没有真的加载进来：模型调了 Skill 工具、name 指向它，而且那次调用成功了。
     * 只调没成（技能不存在、只许用户显式调用、正文超限）不算命中。
     */
    public boolean skillLoaded(String skill) {
        for (ToolUse use : toolUses())
            if ("Skill".equalsIgnoreCase(use.name) && use.arguments != null && skill != null
                    && skill.equalsIgnoreCase(string(use.arguments, "name")) && Boolean.TRUE.equals(use.succeeded))
                return true;
        return false;
    }

    /**
     * 请求级观测的汇总（来自无界面模式发出的 request / tool_batch / child / compaction 事件，2026-12-06）。
     * 旧轨迹没有这些事件：各项为 0，相关断言按“没有证据”判失败，不臆测。
     */
    public static final class Metrics {
        public int requests, failedRequests;
        public long inputTokens, outputTokens;
        /** 至少一条请求的 token 是本地估算的（接口没返回 usage） */
        public boolean usageEstimated;
        /** 主 Agent 首个请求的首字耗时；没有记录为 -1 */
        public long firstDeltaMs = -1;
        /** finish_reason → 次数（主 Agent 与子 Agent 合计） */
        public final java.util.LinkedHashMap<String, Integer> finishReasons = new java.util.LinkedHashMap<String, Integer>();
        /** 多调用工具批（同一轮响应里 ≥2 个调用）里，全部成功的批次数 */
        public int verifiedBatches;
        /** 真正并行执行过的最宽一波只读调用：≥2 说明模型给出的多调用被完整执行过且调度已放开 */
        public int widestWave;
        /** 调度上限出现过的最大值 */
        public int maxParallelReads;
        public final java.util.Set<String> children = new java.util.LinkedHashSet<String>();
        /** 同时在跑的子 Agent 峰值 */
        public int peakChildren;
        // ---- 能力补齐 WP8：观察小任务有没有被过度拆分——子 Agent 花了多少请求和 token ----
        /** 子 Agent 发出的请求数、输入 / 输出 token 合计（request 事件的 agent 既不是空也不是 root） */
        public int childRequests;
        public long childInputTokens, childOutputTokens;

        /** 子 Agent 的 token 占全部 token 的百分比（四舍五入到整数）；一个 token 都没有时是 0 */
        public int childTokenPercent() {
            long total = inputTokens + outputTokens, child = childInputTokens + childOutputTokens;
            return total <= 0 ? 0 : (int) Math.round(100.0 * child / total);
        }
        public int compactions;
        /** 瞬时错误重试次数（retry 事件，主 Agent）；最近一次重试的原因写在 lastRetry */
        public int retries;
        public String lastRetry = "";
        // ---- 能力补齐 WP7：上下文策略 A/B 对比要看的几样（旧轨迹没有这些字段：各项为 0，不臆测） ----
        /** 接口报的前缀缓存命中 / 未命中 token 合计（只累计 cache_reported=true 的请求） */
        public long cacheHitTokens, cacheMissTokens;
        /** 报了缓存字段的请求数。它为 0 时上面两个数不代表“命中为 0”，只代表接口没报 */
        public int cacheReportedRequests;
        /** 主 Agent 单次请求输入 token 的最大值：上下文最长涨到了哪里 */
        public long peakInputTokens;
        /** 模型请求耗时合计（duration_ms），与整例耗时相减大致是工具与等待的时间 */
        public long modelMillis;
        /** microcompact 清理掉旧工具结果的条数合计；大于 0 说明这一臂改过持久会话 */
        public int microcompactCleaned;

        public int totalTokens() { return (int) Math.min(Integer.MAX_VALUE, inputTokens + outputTokens); }
    }

    /** 子进程 init 事件里报的实际上下文策略名（A 前缀稳定 / B 有界历史 / …）；旧轨迹没有这个字段，返回空串 */
    public String contextStrategy() {
        for (JsonObject event : events) {
            if (!"system".equals(type(event))) continue;
            JsonObject strategy = object(event, "context_strategy");
            if (strategy != null && !string(strategy, "name").isEmpty()) return string(strategy, "name");
        }
        return "";
    }

    public Metrics metrics() {
        Metrics m = new Metrics();
        for (JsonObject event : events) {
            String type = type(event);
            if ("retry".equals(type) && longValue(event, "attempt") >= 1) {
                m.retries++;
                String label = string(event, "label");
                m.lastRetry = "第" + longValue(event, "attempt") + "次 " + (label.isEmpty() ? "HTTP " + longValue(event, "http_code") : label);
            } else if ("request".equals(type)) {
                m.requests++;
                if (!"true".equals(string(event, "ok"))) m.failedRequests++;
                m.inputTokens += Math.max(0L, longValue(event, "input_tokens"));
                m.outputTokens += Math.max(0L, longValue(event, "output_tokens"));
                if ("true".equals(string(event, "usage_estimated"))) m.usageEstimated = true;
                m.modelMillis += Math.max(0L, longValue(event, "duration_ms"));
                if ("true".equals(string(event, "cache_reported"))) {
                    m.cacheReportedRequests++;
                    m.cacheHitTokens += Math.max(0L, longValue(event, "cache_hit_tokens"));
                    m.cacheMissTokens += Math.max(0L, longValue(event, "cache_miss_tokens"));
                }
                String agent = string(event, "agent");
                if (agent.isEmpty() || "root".equals(agent)) {
                    // 峰值只看成功的请求：失败 / 被中断的那一次 input_tokens 是 0 或半截
                    if ("true".equals(string(event, "ok"))) m.peakInputTokens = Math.max(m.peakInputTokens, longValue(event, "input_tokens"));
                } else {
                    m.childRequests++;
                    m.childInputTokens += Math.max(0L, longValue(event, "input_tokens"));
                    m.childOutputTokens += Math.max(0L, longValue(event, "output_tokens"));
                }
                String finish = string(event, "finish_reason");
                if (!finish.isEmpty()) {
                    Integer seen = m.finishReasons.get(finish);
                    m.finishReasons.put(finish, seen == null ? 1 : seen + 1);
                }
                if ("root".equals(string(event, "agent")) && m.firstDeltaMs < 0 && longValue(event, "first_delta_ms") >= 0)
                    m.firstDeltaMs = longValue(event, "first_delta_ms");
            } else if ("tool_batch".equals(type)) {
                m.widestWave = Math.max(m.widestWave, (int) longValue(event, "widest_wave"));
                m.maxParallelReads = Math.max(m.maxParallelReads, (int) longValue(event, "max_parallel_reads"));
                if (longValue(event, "calls") >= 2 && "true".equals(string(event, "all_ok"))) m.verifiedBatches++;
            } else if ("compaction".equals(type) && "start".equals(string(event, "status"))) {
                m.compactions++;
            } else if ("microcompact".equals(type)) {
                m.microcompactCleaned += (int) Math.max(0L, longValue(event, "cleaned"));
            }
        }
        // 按发出时间排序后数在跑的子 Agent：START 让计数加一，DONE 让它减一
        List<JsonObject> lifecycle = new ArrayList<JsonObject>();
        for (JsonObject event : events)
            if ("child".equals(type(event))) lifecycle.add(event);
        Collections.sort(lifecycle, new java.util.Comparator<JsonObject>() {
            @Override public int compare(JsonObject left, JsonObject right) {
                return Long.compare(longValue(left, "ts"), longValue(right, "ts"));
            }
        });
        java.util.Set<String> running = new HashSet<String>();
        for (JsonObject event : lifecycle) {
            String id = string(event, "child_id");
            if (id.isEmpty()) continue;
            m.children.add(id);
            if ("START".equals(string(event, "kind"))) running.add(id);
            else if ("DONE".equals(string(event, "kind"))) running.remove(id);
            m.peakChildren = Math.max(m.peakChildren, running.size());
        }
        return m;
    }

    private static long longValue(JsonObject object, String key) {
        try {
            return object != null && object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsLong() : 0L;
        } catch (RuntimeException notANumber) { return 0L; }
    }

    private static String type(JsonObject event) {
        return event.has("type") && !event.get("type").isJsonNull()
                ? event.get("type").getAsString() : "";
    }

    private static long timestamp(JsonObject event) {
        for (String key : new String[]{"at", "timestamp"})
            if (event.has(key) && !event.get(key).isJsonNull()) try {
                return event.get(key).getAsLong();
            } catch (RuntimeException ignored) { }
        return 0L;
    }

    private static String id(JsonObject event) {
        return firstString(event, "id", "tool_use_id", "callId");
    }

    private static String string(JsonObject object, String key) {
        return object != null && object.has(key) && !object.get(key).isJsonNull()
                ? object.get(key).getAsString() : "";
    }

    private static String firstString(JsonObject object, String... keys) {
        for (String key : keys) {
            String value = string(object, key);
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static JsonObject object(JsonObject root, String dotted) {
        if (root == null) return null;
        String[] parts = dotted.split("\\.");
        JsonObject current = root;
        for (String part : parts) {
            if (!current.has(part) || !current.get(part).isJsonObject()) return null;
            current = current.getAsJsonObject(part);
        }
        return current;
    }
}
