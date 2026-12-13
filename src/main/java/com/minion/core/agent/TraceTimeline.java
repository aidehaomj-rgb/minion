package com.minion.core.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 读回来的时间轴（W18 回放模型）：一个文件 = 一个会话里的多次任务；每次任务 = 若干轮模型请求 + 工具调用 +
 * 子 Agent + StopGate 判定。只读文件，不碰会话。坏行（写到一半进程被杀）跳过，不让一行毁掉整次回放。
 *
 * <p>一轮 = 一次主 Agent 的模型请求，到下一次请求开始为止（最后一轮到任务结束）：请求本身的耗时与 TTFT 取自
 * request 事件，工具耗时按 tool_use_id 把发起与返回配对，子 Agent 的事件带 child_id。
 */
public final class TraceTimeline {

    private TraceTimeline() { }

    public static final class Event {
        public final long t;
        public final String type;
        /** 子 Agent 的事件带 child_id；主 Agent 的事件为 null */
        public final String child;
        public final JsonObject data;
        Event(long t, String type, String child, JsonObject data) {
            this.t = t;
            this.type = type;
            this.child = child;
            this.data = data;
        }
        /** 事件表里的一行字 */
        public String summary() { return describe(type, data); }
        /** 事件的某个字段原文（没有为空串） */
        public String field(String key) { return str(data, key); }
    }

    public static final class ToolCall {
        public final String owner;
        public final String id, name;
        public long startMs = -1, endMs = -1;
        public boolean finished, ok;
        public int outputChars;
        public String args = "", output = "";
        ToolCall(String owner, String id, String name) { this.owner = owner; this.id = id; this.name = name; }
        /** 已返回的调用返回耗时；还没返回（任务进行中）或没配上对的返回 -1 */
        public long durationMs() { return finished ? Math.max(0L, endMs - startMs) : -1L; }
    }

    public static final class Round {
        public final int index;
        public long startMs, responseMs, modelMs, ttftMs = -1;
        public int inputTokens, outputTokens, reasoningTokens, toolCalls;
        public boolean ok, usageEstimated;
        public String finish = "", error = "";
        /** 这一轮请求之前有没有收到 KV 前缀事件：没有 = 关着缓存打破检测（cost.cachebreak.detect），前缀情况未知 */
        public boolean prefixTracked, prefixChanged;
        public String prefixCause = "";
        /** 骤降前后的命中 token（没骤降为 -1）；cacheHitTokens 是接口报的本轮命中（没报为 -1） */
        public long prefixPrevHit = -1, prefixHit = -1, cacheHitTokens = -1;
        public final List<ToolCall> tools = new ArrayList<ToolCall>();
        /** 下一轮请求开始的时刻；最后一轮到任务结束。任务还在跑时为 -1 */
        public long endMs = -1;
        Round(int index) { this.index = index; }
        public long durationMs() { return endMs < 0 ? -1L : Math.max(responseMs - startMs, endMs - startMs); }
        public long firstToolMs() {
            long first = Long.MAX_VALUE;
            for (ToolCall call : tools) if (call.startMs >= 0) first = Math.min(first, call.startMs);
            return first == Long.MAX_VALUE ? -1L : first;
        }
        public long lastToolMs() {
            long last = -1;
            for (ToolCall call : tools) last = Math.max(last, call.finished ? call.endMs : call.startMs);
            return last;
        }
        /** 第一个工具发起到最后一个工具返回的墙钟跨度（并行调用只算一段） */
        public long toolSpanMs() {
            long first = firstToolMs();
            return first < 0 ? 0L : Math.max(0L, lastToolMs() - first);
        }
        /** 各工具耗时之和（并行调用各算各的） */
        public long toolTotalMs() {
            long total = 0;
            for (ToolCall call : tools) if (call.finished) total += call.durationMs();
            return total;
        }
        public String prefixLabel() {
            if (!prefixTracked) return "未跟踪";
            String hit = cacheHitTokens >= 0 ? "（命中 " + cacheHitTokens + "）" : "";
            if (!prefixChanged) return "未变" + hit;
            return prefixPrevHit >= 0 ? "骤降 " + prefixPrevHit + "→" + prefixHit + "：" + prefixCause : "已变：" + prefixCause + hit;
        }
    }

    public static final class Child {
        public final String id;
        public String description = "", summary = "";
        public long startMs = -1, endMs = -1;
        public int requests, toolCalls, inputTokens, outputTokens;
        public final List<ToolCall> tools = new ArrayList<ToolCall>();
        Child(String id) { this.id = id; }
        /** START 到 DONE；还在跑、或没等到 DONE（被杀 / 取消）为 -1 */
        public long durationMs() { return startMs < 0 || endMs < 0 ? -1L : endMs - startMs; }
        public long toolTotalMs() {
            long total = 0;
            for (ToolCall call : tools) if (call.finished) total += call.durationMs();
            return total;
        }
    }

    public static final class Stop {
        public final long t;
        public final String status, kind, source, reason, nextStep;
        public final boolean valid, noProgress, recoverableReviewFailure, reviewUnavailable;
        public final int evidence;
        /** WP21 §10.6：判「继续」时的续接依据（原因分类）和当时的证据版本 */
        public final String continueReason;
        public final long evidenceVersion;
        Stop(long t, JsonObject o) {
            this.t = t;
            status = str(o, "status");
            kind = str(o, "kind");
            source = str(o, "source");
            reason = str(o, "reason");
            nextStep = str(o, "next_step");
            valid = bool(o, "valid");
            noProgress = bool(o, "no_progress");
            recoverableReviewFailure = bool(o, "recoverable");
            reviewUnavailable = bool(o, "review_unavailable");
            evidence = (int) lng(o, "evidence");
            continueReason = str(o, "continue_reason");
            evidenceVersion = lng(o, "evidence_version");
        }
    }

    public static final class Notice {
        public final long t;
        public final String level, text;
        Notice(long t, String level, String text) { this.t = t; this.level = level; this.text = text; }
    }

    public static final class ToolStat {
        public final String name;
        public int count, failures;
        public long totalMs, maxMs;
        ToolStat(String name) { this.name = name; }
        public long avgMs() { return count == 0 ? 0L : totalMs / count; }
    }

    public static final class Run {
        public final int index;
        public long startedAt;
        public String origin = "", model = "", prompt = "", stats = "";
        public boolean ended, cut;
        /** 任务结束时刻；还在跑时为 -1 */
        public long endMs = -1;
        long lastT;
        public int compactions, retries;
        final List<ToolCall> open = new ArrayList<ToolCall>();
        JsonObject pendingKv;
        private final Map<String, Child> childById = new LinkedHashMap<String, Child>();
        private final Map<String, ToolStat> statByName = new LinkedHashMap<String, ToolStat>();
        public final List<Event> events = new ArrayList<Event>();
        public final List<Round> rounds = new ArrayList<Round>();
        public final List<Child> children = new ArrayList<Child>();
        public final List<Stop> stops = new ArrayList<Stop>();
        public final List<Notice> notices = new ArrayList<Notice>();
        private List<ToolStat> ranking;
        Run(int index) { this.index = index; }

        /** 任务总时长：已结束取结束行，还在跑取最后一个事件 */
        public long durationMs() { return ended ? endMs : lastT; }
        public long totalToolMs() {
            long total = 0;
            for (ToolStat stat : ranking()) total += stat.totalMs;
            return total;
        }
        /** 工具耗时排序（主 Agent 与子 Agent 合计，按总耗时降序）；任务还在跑时只统计已返回的调用 */
        public List<ToolStat> ranking() { return ranking; }

        void add(Event e) {
            events.add(e);
            lastT = Math.max(lastT, e.t);
            JsonObject o = e.data;
            String type = e.type;
            if ("request".equals(type)) {
                if (e.child != null) {
                    Child child = child(e.child);
                    child.requests++;
                    child.inputTokens += (int) lng(o, "input_tokens");
                    child.outputTokens += (int) lng(o, "output_tokens");
                } else {
                    Round round = new Round(rounds.size() + 1);
                    round.responseMs = e.t;
                    round.modelMs = Math.max(0L, lng(o, "duration_ms"));
                    round.startMs = Math.max(0L, e.t - round.modelMs);
                    round.ttftMs = lng(o, "first_delta_ms");
                    round.inputTokens = (int) lng(o, "input_tokens");
                    round.outputTokens = (int) lng(o, "output_tokens");
                    round.reasoningTokens = (int) lng(o, "reasoning_tokens");
                    round.toolCalls = (int) lng(o, "tool_calls");
                    round.ok = bool(o, "ok");
                    round.usageEstimated = bool(o, "usage_estimated");
                    round.finish = str(o, "finish_reason");
                    round.error = str(o, "error");
                    // 兜底：KV 事件先于它的 request 出现时挂到紧接着的这一轮（现在的写入顺序是 request 在前）
                    if (pendingKv != null) {
                        applyPrefix(round, pendingKv);
                        pendingKv = null;
                    }
                    rounds.add(round);
                }
            } else if ("kv".equals(type) && e.child == null) {
                // KV 事件紧跟在它那次请求的 request 后面发出：挂到最新的一轮上
                if (rounds.isEmpty()) pendingKv = o;
                else applyPrefix(rounds.get(rounds.size() - 1), o);
            } else if ("tool_call".equals(type)) {
                ToolCall call = new ToolCall(e.child, str(o, "tool_use_id"), str(o, "tool_name"));
                call.startMs = e.t;
                call.args = str(o, "args");
                (e.child == null ? currentRound().tools : child(e.child).tools).add(call);
                open.add(call);
            } else if ("tool_result".equals(type)) {
                ToolCall call = takeOpen(e.child, str(o, "tool_use_id"), str(o, "tool_name"));
                if (call != null) {
                    call.finished = true;
                    call.endMs = e.t;
                    call.ok = bool(o, "ok");
                    call.outputChars = (int) lng(o, "chars");
                    call.output = str(o, "text");
                }
            } else if ("child".equals(type)) {
                String kind = str(o, "kind");
                if ("START".equals(kind)) {
                    Child child = child(e.child);
                    child.startMs = e.t;
                    child.description = str(o, "text");
                } else if ("DONE".equals(kind)) {
                    Child child = child(e.child);
                    child.endMs = e.t;
                    child.summary = str(o, "text");
                } else if ("TOOL_CALL".equals(kind)) {
                    // 子 Agent 的工具事件不带调用 ID（只有带 ID 的 TOOL_OUTPUT 有）：同一子 Agent 内按工具名先进先出配对
                    ToolCall call = new ToolCall(e.child, "", str(o, "tool_name"));
                    call.startMs = e.t;
                    call.args = str(o, "args");
                    child(e.child).tools.add(call);
                    open.add(call);
                } else if ("TOOL_RESULT".equals(kind)) {
                    ToolCall call = takeOpen(e.child, "", str(o, "tool_name"));
                    if (call != null) {
                        call.finished = true;
                        call.endMs = e.t;
                        call.ok = bool(o, "ok");
                        call.outputChars = str(o, "text").length();
                        call.output = str(o, "text");
                    }
                }
            } else if ("compaction".equals(type)) {
                if ("start".equals(str(o, "status"))) compactions++;
            } else if ("retry".equals(type)) {
                if (lng(o, "attempt") >= 1) retries++;
            } else if ("stop".equals(type)) {
                stops.add(new Stop(e.t, o));
            } else if ("notice".equals(type)) {
                notices.add(new Notice(e.t, str(o, "level"), str(o, "text")));
            } else if ("start".equals(type)) {
                startedAt = lng(o, "at");
                origin = str(o, "origin");
                model = str(o, "model");
            } else if ("end".equals(type)) {
                ended = true;
                endMs = e.t;
                stats = str(o, "text");
            } else if ("cut".equals(type)) {
                cut = true;
            } else if ("user".equals(type) && prompt.isEmpty()) {
                prompt = str(o, "text");
            }
        }

        private static void applyPrefix(Round round, JsonObject kv) {
            round.prefixTracked = true;
            round.prefixCause = str(kv, "change");
            round.prefixChanged = !round.prefixCause.isEmpty();
            round.prefixPrevHit = lng(kv, "prev_hit");
            round.prefixHit = lng(kv, "hit");
            round.cacheHitTokens = lng(kv, "cache_hit");
        }

        private Round currentRound() {
            if (rounds.isEmpty()) {
                // 任何请求之前就有工具事件（只可能来自没留下 request 行的旧文件）：先垫一轮，工具挂在它下面
                Round first = new Round(1);
                first.responseMs = lastT;
                first.startMs = lastT;
                rounds.add(first);
            }
            return rounds.get(rounds.size() - 1);
        }

        private Child child(String id) {
            Child child = childById.get(id);
            if (child == null) {
                child = new Child(id == null ? "" : id);
                childById.put(id, child);
                children.add(child);
            }
            return child;
        }

        /** 按调用 ID 配对；有一方没有 ID（子 Agent 的事件）就按工具名配，后发起的先配 */
        private ToolCall takeOpen(String owner, String id, String name) {
            for (int i = open.size() - 1; i >= 0; i--) {
                ToolCall call = open.get(i);
                boolean sameOwner = owner == null ? call.owner == null : owner.equals(call.owner);
                if (sameOwner && (id.isEmpty() ? name.equals(call.name) : id.equals(call.id))) {
                    open.remove(i);
                    return call;
                }
            }
            return null;
        }

        void finish() {
            for (int i = 0; i < rounds.size(); i++) {
                Round round = rounds.get(i);
                // 没结束的任务（进程被杀、还在跑）：最后一轮留 -1 表示进行中，前面的轮次照常有结束时刻。
                // 以前一并不填：回放里整段任务每一轮都显示「进行中」、条形图拉满、游标永远落在第 1 轮（2026-12-10 审计 P1 #36）
                if (ended || i + 1 < rounds.size())
                    round.endMs = Math.max(round.responseMs, i + 1 < rounds.size() ? rounds.get(i + 1).startMs : endMs);
            }
            for (Round round : rounds) collect(round.tools);
            for (Child child : children) collect(child.tools);
            List<ToolStat> sorted = new ArrayList<ToolStat>(statByName.values());
            Collections.sort(sorted, new Comparator<ToolStat>() {
                @Override public int compare(ToolStat left, ToolStat right) {
                    int byTotal = Long.compare(right.totalMs, left.totalMs);
                    return byTotal != 0 ? byTotal : left.name.compareTo(right.name);
                }
            });
            ranking = Collections.unmodifiableList(sorted);
        }

        private void collect(List<ToolCall> calls) {
            for (ToolCall call : calls) {
                ToolStat stat = statByName.get(call.name);
                if (stat == null) {
                    stat = new ToolStat(call.name);
                    statByName.put(call.name, stat);
                }
                stat.count++;
                if (call.finished) {
                    long ms = call.durationMs();
                    stat.totalMs += ms;
                    stat.maxMs = Math.max(stat.maxMs, ms);
                    if (!call.ok) stat.failures++;
                }
            }
        }
    }

    public static final class Timeline {
        public final List<Run> runs = new ArrayList<Run>();
        /** 最后一行不完整（写到一半进程被杀）：按没有这一行处理 */
        public boolean truncatedTail;
        /** 读不懂的行数（不是 JSON 对象） */
        public int unreadable;
        public Run last() { return runs.isEmpty() ? null : runs.get(runs.size() - 1); }
    }

    /** 读一个会话的时间轴；文件不存在返回空的时间轴（新会话还没跑过任务） */
    public static Timeline load(Path workDir, String sessionId) {
        Timeline timeline = new Timeline();
        Path file = SessionTrace.file(workDir, sessionId);
        if (!Files.isRegularFile(file)) return timeline;
        try {
            return read(file);
        } catch (IOException unreadable) {
            return timeline;
        }
    }

    public static Timeline read(Path file) throws IOException {
        Timeline timeline = new Timeline();
        if (!Files.isRegularFile(file)) return timeline;   // 没有文件 = 这个会话还没跑过任务（或刚被删除）
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        Run run = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) continue;
            JsonObject o;
            try {
                o = new JsonParser().parse(line).getAsJsonObject();
            } catch (RuntimeException broken) {
                if (i == lines.size() - 1) timeline.truncatedTail = true;
                else timeline.unreadable++;
                continue;
            }
            String type = str(o, "e");
            if ("start".equals(type) || run == null) {
                if (run != null) run.finish();
                run = new Run(timeline.runs.size() + 1);
                timeline.runs.add(run);
            }
            run.add(new Event(lng(o, "t"), type, o.has("child_id") && !o.get("child_id").isJsonNull() ? o.get("child_id").getAsString() : null, o));
        }
        if (run != null) run.finish();
        return timeline;
    }

    private static String describe(String type, JsonObject o) {
        if ("start".equals(type)) return "任务开始（" + ("user".equals(str(o, "origin")) ? "用户输入" : "自动续跑") + "）"
                + (str(o, "model").isEmpty() ? "" : "  模型 " + str(o, "model"));
        if ("user".equals(type)) return "输入：" + str(o, "text");
        if ("supplement".equals(type)) return "运行中补充：" + str(o, "text");
        if ("request".equals(type)) {
            String head = bool(o, "ok") ? "" : "失败 " + str(o, "error") + "  ";
            return head + "finish=" + str(o, "finish_reason") + "  " + lng(o, "duration_ms") + "ms"
                    + "  TTFT " + lng(o, "first_delta_ms") + "ms"
                    + "  in " + StatsLine.formatTokens((int) lng(o, "input_tokens"))
                    + "  out " + StatsLine.formatTokens((int) lng(o, "output_tokens"))
                    + ((int) lng(o, "tool_calls") > 0 ? "  工具调用 " + lng(o, "tool_calls") : "");
        }
        if ("kv".equals(type)) {
            String change = str(o, "change");
            String hit = lng(o, "cache_hit") >= 0 ? "  缓存命中 " + lng(o, "cache_hit") + " token" : "";
            if (change.isEmpty()) return "KV 前缀未变" + hit;
            return lng(o, "hit") >= 0 ? "KV 命中骤降 " + lng(o, "prev_hit") + "→" + lng(o, "hit") + "：" + change
                    : "KV 前缀变化：" + change + hit;
        }
        if ("tool_call".equals(type)) return "调用 " + str(o, "tool_name") + "  " + str(o, "args");
        if ("tool_result".equals(type)) return (bool(o, "ok") ? "返回 " : "失败 ") + str(o, "tool_name")
                + "  " + lng(o, "chars") + " 字符" + (str(o, "text").isEmpty() ? "" : "  " + str(o, "text").replace("\n", " "));
        if ("child".equals(type)) {
            String kind = str(o, "kind");
            if ("TOOL_CALL".equals(kind)) return "调用 " + str(o, "tool_name") + "  " + str(o, "args");
            if ("TOOL_RESULT".equals(kind)) return (bool(o, "ok") ? "返回 " : "失败 ") + str(o, "tool_name") + "  " + str(o, "text").replace("\n", " ");
            return kind + "  " + str(o, "text").replace("\n", " ");
        }
        if ("compaction".equals(type)) return "start".equals(str(o, "status")) ? "上下文压缩开始" : "上下文压缩结束";
        if ("retry".equals(type)) return "第 " + lng(o, "attempt") + " 次重试  "
                + (str(o, "label").isEmpty() ? "HTTP " + lng(o, "http_code") : str(o, "label")) + "  " + str(o, "detail");
        if ("stop_decision".equals(type)) return "本轮结束 " + TerminalDecision.label(str(o, "terminal_state")) + "（" + str(o, "reason_code") + "）  "
                + TerminalDecision.resumeLabel(str(o, "resume_policy")) + (str(o, "progress_version").isEmpty() ? "" : "  进展 " + str(o, "progress_version"))
                + (str(o, "continue_reasons").isEmpty() ? "" : "  续接 " + str(o, "continue_reasons"))
                + (str(o, "budget_remaining").isEmpty() ? "" : "  额度 " + str(o, "budget_remaining"));
        if ("stop".equals(type)) return "StopGate " + str(o, "status") + "  来源 " + str(o, "source") + "  " + str(o, "reason")
                + (str(o, "next_step").isEmpty() ? "" : "  下一步 " + str(o, "next_step"))
                + (str(o, "continue_reason").isEmpty() ? "" : "  续接依据 " + ProgressFact.label(str(o, "continue_reason"))
                        + "（证据版本 " + lng(o, "evidence_version") + "）");
        if ("context".equals(type)) return "上下文 " + StatsLine.formatTokens((int) lng(o, "used")) + "/" + StatsLine.formatTokens((int) lng(o, "max"));
        if ("phase".equals(type)) return str(o, "phase").isEmpty() ? "相位：恢复" : "相位：" + str(o, "phase");
        if ("ask".equals(type)) return "done".equals(str(o, "status")) ? "用户已回答：" + str(o, "text") : "等待用户回答：" + str(o, "text");
        if ("notice".equals(type)) return ("error".equals(str(o, "level")) ? "错误：" : "警告：") + str(o, "text");
        if ("artifact".equals(type)) return "生成文件 " + str(o, "path");
        // WP20：任务清单事件（只记了摘要：种类、版本、对账状态、变更条目）
        if ("todo".equals(type)) return ("reconciliation".equals(str(o, "kind")) ? "清单对账 " : "清单更新 ")
                + str(o, "reconciliation") + "（清单版本 " + lng(o, "list_version") + "） " + str(o, "summary")
                + (str(o, "changes").isEmpty() ? "" : "  " + str(o, "changes"));
        if ("tool_batch".equals(type)) return "工具批次 " + lng(o, "calls") + " 个调用，最宽一波 " + lng(o, "widest_wave")
                + (bool(o, "all_ok") ? "，全部成功" : "，有失败");
        if ("completion".equals(type)) return "完成信息 " + str(o, "text");
        if ("end".equals(type)) return "任务结束  " + str(o, "text");
        if ("cut".equals(type)) return "时间轴超过上限，已停止记录";
        return type;
    }

    static String str(JsonObject o, String key) {
        JsonElement value = o.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    static long lng(JsonObject o, String key) {
        try {
            JsonElement value = o.get(key);
            return value == null || value.isJsonNull() ? 0L : value.getAsLong();
        } catch (RuntimeException notANumber) { return 0L; }
    }

    static boolean bool(JsonObject o, String key) {
        try {
            JsonElement value = o.get(key);
            return value != null && !value.isJsonNull() && value.getAsBoolean();
        } catch (RuntimeException notABoolean) { return false; }
    }
}
