package com.minion.core.cli;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.minion.core.agent.ModelRequestObservation;
import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.agent.TodoList;
import com.minion.core.agent.ToolBatchObservation;

import java.io.PrintStream;

/**
 * §12 stream-json 输出协议：NDJSON 每行一个 JSON 对象，线程安全写入 stdout。
 *
 * <p>输出消息类型（规格 §12.1 + §12.2）：
 * <ul>
 * <li>{@code system}：subtype=init / session_state_changed / protocol_error。init 带本次会话实际装上的上下文策略
 *     {@code context_strategy}（能力补齐 WP7）：策略名、前缀稳定 / 工具结果预算 / microcompact 是否生效、预算字符数，
 *     没有路径和密钥——评测据此给每一臂贴标签，写错 --config 不会被当成跑了另一种策略
 * <li>{@code assistant}：模型正文（含 tool_use）
 * <li>{@code stream_event}：text_delta / reasoning_delta / usage
 * <li>{@code tool_progress}：工具执行进度
 * <li>{@code control_request}：Minion→宿主控制请求（如 can_use_tool）
 * <li>{@code control_response}：对宿主 control_request 的成功/失败响应
 * <li>{@code result}：success 或 error_*（§2.4 终止原因枚举）
 * <li>{@code request} / {@code tool_batch} / {@code child} / {@code compaction} / {@code retry}：请求级观测
 *     （2026-12-06，Win7 内网适配 T3），只做记录、不影响任何判定，带发出时间 {@code ts}，
 *     供冒烟与评测核对 finish_reason、耗时、token、重试与并行情况。request 另带接口报的缓存命中 / 未命中 token
 *     （{@code cache_hit_tokens} / {@code cache_miss_tokens}；{@code cache_reported}=false 表示接口这次没报）
 * <li>{@code microcompact}：闲置清理真的发生了（能力补齐 WP7），{@code cleaned} 是被换成占位符的旧工具结果条数。
 *     它改的是持久会话，评测要能看出哪一臂动过会话
 * <li>{@code todo_updated}：任务清单事件（WP20 §9.4），带版本化的权威快照、清单版本与变更集
 * </ul>
 * 每条消息均附 {@code protocolVersion}（当前 1）。
 */
public final class StreamJsonProtocol {

    public static final int PROTOCOL_VERSION = 1;

    private final PrintStream out;
    private final boolean enabled;
    private static final Gson GSON = new Gson();

    public StreamJsonProtocol(PrintStream out, boolean enabled) {
        this.out = out;
        this.enabled = enabled;
    }

    /**
     * stream-json 输出用的 PrintStream。它是给程序读的 NDJSON：重定向到文件/管道时按 UTF-8 写——
     * JDK 8 下 System.out 重定向后用平台编码（中文 Windows 是 GBK），而读取方（SDK 宿主、minion eval 的
     * EvalTrace）都按 UTF-8 读，出现中文路径或正文就 MalformedInput（2026-12-01 审查）。
     * 直接输出到控制台时保持控制台编码，免得中文变乱码；非 stream-json 模式沿用 System.out。
     */
    public static PrintStream outputFor(boolean streamJson) {
        if (!streamJson || System.console() != null) return System.out;
        try {
            // 包在 System.out 外面（而不是直接拿 FileDescriptor.out）：宿主若 System.setOut 过，字节仍走它给的流
            return new PrintStream(System.out, true, "UTF-8");
        } catch (java.io.UnsupportedEncodingException noUtf8) {
            return System.out;
        }
    }

    public boolean isEnabled() { return enabled; }

    /** 输出一行 NDJSON（线程安全；非 stream-json 模式静默丢弃） */
    public void emit(String type, JsonObject payload) {
        if (!enabled) return;
        payload.addProperty("type", type);
        if (!payload.has("protocolVersion")) {
            payload.addProperty("protocolVersion", PROTOCOL_VERSION);
        }
        String line = GSON.toJson(payload);
        synchronized (out) {
            out.println(line);
            out.flush();
        }
    }

    /** system init 消息 */
    public void systemInit(String sessionId, String model, int toolCount, String permissionMode) {
        systemInit(sessionId, model, toolCount, permissionMode, null);
    }

    /** system init 消息，带上本次会话实际装上的上下文策略（能力补齐 WP7；strategy 为 null 时不带这个字段） */
    public void systemInit(String sessionId, String model, int toolCount, String permissionMode, JsonObject strategy) {
        JsonObject o = new JsonObject();
        o.addProperty("subtype", "init");
        o.addProperty("session_id", sessionId);
        o.addProperty("model", model);
        o.addProperty("tools", toolCount);
        o.addProperty("permission_mode", permissionMode);
        if (strategy != null) o.add("context_strategy", strategy);
        o.addProperty("protocolVersion", PROTOCOL_VERSION);
        emit("system", o);
    }

    /** system session_state_changed（idle / running / requires_action） */
    public void sessionStateChanged(String sessionId, String state) {
        JsonObject o = new JsonObject();
        o.addProperty("subtype", "session_state_changed");
        o.addProperty("session_id", sessionId);
        o.addProperty("state", state);
        emit("system", o);
    }

    /** system 说明帧（WP13 §6.6-14）：短生命周期的单次运行做不到的事（例如子 Agent 结果没处理完就退出），
     *  用 subtype 标明类别，宿主据此决定怎么接着办——不静默丢，也不混进 result。 */
    public void systemNotice(String sessionId, String subtype, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("subtype", subtype);
        o.addProperty("session_id", sessionId);
        o.addProperty("message", message);
        emit("system", o);
    }

    /** assistant 正文增量 */
    public void textDelta(String sessionId, String delta) {
        JsonObject o = new JsonObject();
        o.addProperty("event", "text_delta");
        o.addProperty("session_id", sessionId);
        o.addProperty("delta", delta);
        emit("stream_event", o);
    }

    /** assistant 思考增量 */
    public void reasoningDelta(String sessionId, String delta) {
        JsonObject o = new JsonObject();
        o.addProperty("event", "reasoning_delta");
        o.addProperty("session_id", sessionId);
        o.addProperty("delta", delta);
        emit("stream_event", o);
    }

    /** 工具执行进度 */
    public void toolProgress(String sessionId, String toolUseId, String toolName, String status, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("session_id", sessionId);
        if (toolUseId != null) o.addProperty("tool_use_id", toolUseId);
        if (toolName != null) o.addProperty("tool_name", toolName);
        o.addProperty("status", status);
        if (detail != null) o.addProperty("detail", detail);
        emit("tool_progress", o);
    }

    /** Minion → 宿主控制请求（如 can_use_tool） */
    public void controlRequest(String requestId, String subtype, JsonObject requestBody) {
        JsonObject o = new JsonObject();
        o.addProperty("request_id", requestId);
        JsonObject req = requestBody != null ? requestBody.deepCopy() : new JsonObject();
        req.addProperty("subtype", subtype);
        o.add("request", req);
        emit("control_request", o);
    }

    /** 控制请求成功响应 */
    public void controlResponseSuccess(String requestId, JsonObject responseBody) {
        JsonObject o = new JsonObject();
        JsonObject resp = new JsonObject();
        resp.addProperty("subtype", "success");
        if (requestId != null) resp.addProperty("request_id", requestId);
        if (responseBody != null) resp.add("response", responseBody);
        o.add("response", resp);
        if (requestId != null) o.addProperty("request_id", requestId);
        emit("control_response", o);
    }

    /** 控制请求失败响应 */
    public void controlResponseError(String requestId, String code, String errorMessage) {
        JsonObject o = new JsonObject();
        JsonObject resp = new JsonObject();
        resp.addProperty("subtype", "error");
        if (requestId != null) resp.addProperty("request_id", requestId);
        if (code != null) resp.addProperty("code", code);
        resp.addProperty("error", errorMessage != null ? errorMessage : "unknown error");
        o.add("response", resp);
        if (requestId != null) o.addProperty("request_id", requestId);
        emit("control_response", o);
    }

    /** 协议层错误（畸形帧/超大帧/版本不兼容/背压） */
    public void protocolError(String requestId, String code, String message) {
        if (requestId != null && !requestId.isEmpty()) {
            controlResponseError(requestId, code, message);
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("subtype", "protocol_error");
        o.addProperty("code", code);
        o.addProperty("error", message);
        emit("system", o);
    }

    /** assistant 完整消息 */
    public void assistantMessage(String sessionId, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("session_id", sessionId);
        o.add("message", o2(content));
        emit("assistant", o);
    }

    private static JsonObject o2(String content) {
        JsonObject m = new JsonObject();
        m.addProperty("role", "assistant");
        m.addProperty("content", content);
        return m;
    }

    /** 一次模型请求的收尾观测；agent = root 或 child:<子任务标识>。带发出时间，便于与子 Agent 的起止对齐 */
    public void modelRequest(String sessionId, String agent, ModelRequestObservation observation) {
        JsonObject o = observation.toJson();
        o.addProperty("session_id", sessionId);
        o.addProperty("agent", agent);
        o.addProperty("ts", System.currentTimeMillis());
        emit("request", o);
    }

    /** 主 Agent 一轮里的多个工具调用执行完（单调用的批次不发）；widest_wave > 1 才是只读工具并行执行过的证据 */
    public void toolBatch(String sessionId, ToolBatchObservation batch) {
        JsonObject o = batch.toJson();
        o.addProperty("session_id", sessionId);
        o.addProperty("ts", System.currentTimeMillis());
        emit("tool_batch", o);
    }

    /** 子 Agent 的生命周期与工具调用（START / DONE / TOOL_CALL / TOOL_RESULT / WARNING / ERROR）；正文增量不在这里 */
    public void childEvent(String sessionId, String childId, String kind, String text) {
        JsonObject o = new JsonObject();
        o.addProperty("session_id", sessionId);
        o.addProperty("child_id", childId);
        o.addProperty("kind", kind);
        if (text != null) o.addProperty("text", text);
        o.addProperty("ts", System.currentTimeMillis());
        emit("child", o);
    }

    /** 上下文压缩开始 / 结束（成对发出） */
    public void compaction(String sessionId, boolean started) {
        JsonObject o = new JsonObject();
        o.addProperty("session_id", sessionId);
        o.addProperty("status", started ? "start" : "end");
        o.addProperty("ts", System.currentTimeMillis());
        emit("compaction", o);
    }

    /** microcompact 真的清理了（cleaned ≥ 1 才发）：只记条数，不记被替换的正文 */
    public void microcompact(String sessionId, int cleaned) {
        JsonObject o = new JsonObject();
        o.addProperty("session_id", sessionId);
        o.addProperty("cleaned", cleaned);
        o.addProperty("ts", System.currentTimeMillis());
        emit("microcompact", o);
    }

    /** 瞬时错误重试（attempt ≥ 1：第 N 次重试，带最近一次失败的 HTTP 码或网络标签）。
     *  请求要重试完才会有 request 事件；内网模型限流 / 超时时，这里是唯一能看出“卡在哪”的事件 */
    public void retry(String sessionId, int attempt, int httpCode, String label, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("session_id", sessionId);
        o.addProperty("attempt", attempt);
        o.addProperty("http_code", httpCode);
        if (label != null) o.addProperty("label", label);
        if (detail != null) o.addProperty("detail", detail.length() > 500 ? detail.substring(0, 500) : detail);
        o.addProperty("ts", System.currentTimeMillis());
        emit("retry", o);
    }

    /**
     * WP20 §9.4.6：任务清单事件（版本化）。清单内容或对账状态真的变了才发；{@code snapshot} 与 TodoRead、界面、/tasks 读到的是同一份，
     * 带 {@code list_version}——宿主和 SDK 据此对版本，不用解析 [x] 文本。{@code kind=todo_updated} 是清单内容变了，
     * {@code reconciliation} 只是「用户引导到达 / 修订推进 / 清单待重规划」这类对账状态变了。
     */
    public void todoUpdated(TaskBoardEvent event) {
        if (event == null) return;
        JsonObject o = new JsonObject();
        o.addProperty("schema_version", TodoList.SCHEMA_VERSION);
        o.addProperty("session_id", event.sessionId);
        if (event.taskId != null) o.addProperty("task_id", event.taskId);
        o.addProperty("revision", event.revision);
        o.addProperty("list_version", event.listVersion);
        o.addProperty("board_version", event.boardVersion);
        o.addProperty("kind", event.kind);
        o.addProperty("reconciliation_state", event.reconciliationState);
        if (event.updateReason != null) o.addProperty("update_reason", event.updateReason);
        o.addProperty("summary", event.summary);
        com.google.gson.JsonArray changeSet = new com.google.gson.JsonArray();
        for (String change : event.changeSet) changeSet.add(change);
        o.add("change_set", changeSet);
        o.add("snapshot", event.snapshot);
        o.addProperty("ts", System.currentTimeMillis());
        emit("todo_updated", o);
    }

    /** result 终结消息（没有出口记录的运行：空 prompt、轮次抛异常） */
    public void result(String sessionId, boolean success, String subtype,
                       long durationMs, int numTurns) {
        result(sessionId, success, subtype, durationMs, numTurns, null);
    }

    /**
     * WP21 §10.2：result 帧附上统一出口记录。只加字段，原有字段（subtype / session_id / duration_ms / num_turns /
     * is_error）和取值不变。宿主据此区分「等用户」「额度用尽」「无进展」「核验不出结论」「失败」——以前这些在
     * subtype 里只是退出码，和失败混在一起，只能从正文里猜。terminal 为空时只有原有字段。
     */
    public void result(String sessionId, boolean success, String subtype,
                       long durationMs, int numTurns, com.minion.core.agent.TerminalDecision terminal) {
        JsonObject o = new JsonObject();
        o.addProperty("subtype", subtype);
        o.addProperty("session_id", sessionId);
        o.addProperty("duration_ms", durationMs);
        o.addProperty("num_turns", numTurns);
        o.addProperty("is_error", !success);
        if (terminal != null) {
            o.addProperty("terminal_state", terminal.terminalState);
            o.addProperty("reason_code", terminal.reasonCode);
            o.addProperty("resume_policy", terminal.resumePolicy);
            o.addProperty("decision_source", terminal.decisionSource == null ? "" : terminal.decisionSource);
            o.addProperty("reason", terminal.reason == null ? "" : terminal.reason);
            o.addProperty("next_action", terminal.nextAction == null ? "" : terminal.nextAction);
            o.addProperty("revision", terminal.revision);
            o.addProperty("no_progress", terminal.noProgress);
            if (terminal.taskId != null) o.addProperty("task_id", terminal.taskId);
        }
        emit("result", o);
    }
}
