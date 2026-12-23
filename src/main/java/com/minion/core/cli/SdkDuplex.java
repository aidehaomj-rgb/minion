package com.minion.core.cli;

import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * §12.2 SDK 双向协议主循环：stdin/stdout NDJSON——stdout 只写协议帧（StreamJsonProtocol
 * 唯一写者；日志走 stderr/文件），stdin 逐帧处理。首帧必须 initialize（版本不兼容
 * protocol_error 拒执退出）；user 帧经单线程 executor 串行跑轮（读线程保持响应
 * interrupt/control_response）；工具线程的 can_use_tool 等待由 SdkHostBridge 关联
 * 回填；EOF/断连：中断在途 + 清理全部 pending（deny 语义）+ 有界等待收尾。
 * 畸形/超大帧回协议错误不执行。
 */
public final class SdkDuplex {

    /** 会话轮执行抽象（HeadlessRunner 装配 / 测试注入） */
    public interface TurnEngine {
        String sessionId();
        void runUserTurn(String prompt) throws Exception;
        boolean lastTurnSucceeded();
        int lastTurnToolRounds();
        String pauseCode();
        void interrupt();
        /** 会话级设置；返回错误文案或 null=成功 */
        String setPermissionMode(String mode);
        String setModel(String model);
        /** WP13：主 Agent 空闲时，子 Agent 的返回能不能续接没做完的任务（提交前先看一眼，决定要不要报 running） */
        default boolean notificationContinuationAvailable() { return false; }
        /** WP13：在轮次线程上开一轮通知续接；返回 false = 这一轮没开（原因在核心的日志里） */
        default boolean runNotificationContinuationTurn(long generation) { return false; }
        /** WP21：这一轮怎么结束的统一出口记录（result 帧附上）；null = 不带 */
        default com.minion.core.agent.TerminalDecision terminalDecision() { return null; }
        /** 2026-12-17 审计 P1-2：用户回合收尾、这一轮的 Future 真正结束之后调一次——让核心把回合 finally 里没被接下的续接请求
         *  再问一遍。不支持的引擎什么都不做。 */
        default void retryParentResumeAfterIdle() { }
        /** P2-5：immediate 模式下主 Agent 空闲时，在轮次线程上把已入账的子 Agent 通知排空进对话，不开模型轮。不支持的引擎什么都不做。 */
        default void drainControlNoticesWhenIdle() { }
    }

    private final StreamJsonProtocol protocol;
    private final TurnEngine engine;
    private final SdkHostBridge bridge;
    /** §12.2 二期扩展请求（subtype → 处理器；可空=无扩展）；统一异步+30s 超时 */
    private final java.util.Map<String, SdkRequestHandler> handlers;
    private final ExecutorService controlExecutor;
    // ==================== WP13：子 Agent 返回后的空闲续接 ====================
    /** 跑用户回合的那一个单线程队列；续接轮排在同一个队列上，所以同一会话不会有两个根回合并行 */
    private volatile ExecutorService turns;
    /** 最近一次排进轮次队列的任务：还没结束就说明有回合在跑 */
    private volatile Future<?> inFlight;
    private final Object submitLock = new Object();
    /** 续接轮排上之后宿主又发了 user 帧：用户新输入优先，还没开始的续接轮让开 */
    private final java.util.concurrent.atomic.AtomicBoolean resumeSuperseded = new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 宿主已断连（EOF）：之后不再排续接轮，通知留在台账里 */
    private volatile boolean closed;

    public SdkDuplex(StreamJsonProtocol protocol, TurnEngine engine, SdkHostBridge bridge) {
        this(protocol, engine, bridge, null);
    }

    public SdkDuplex(StreamJsonProtocol protocol, TurnEngine engine, SdkHostBridge bridge,
            java.util.Map<String, SdkRequestHandler> handlers) {
        this.protocol = protocol;
        this.engine = engine;
        this.bridge = bridge;
        this.handlers = handlers;
        this.controlExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "minion-sdk-control");
            t.setDaemon(true);
            return t;
        });
    }

    /** 双向循环；返回进程退出码（0=正常 result 收束/EOF，2=协议拒执） */
    public int run(BufferedReader in) throws IOException {
        turns = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "minion-sdk-turns");
            t.setDaemon(true);
            return t;
        });
        inFlight = null;
        try {
            // 首帧必须 initialize；版本不兼容明确报错拒执
            SdkFrameIo.Read first = SdkFrameIo.readFrame(in);
            if (first.overrun) {
                protocol.protocolError(null, "frame_too_large", "首帧超过 1MiB 上限，拒执");
                return 2;
            }
            JsonObject init = first.line == null ? null : SdkFrameIo.parse(first.line);
            if (init == null || !"initialize".equals(str(init, "type"))) {
                protocol.protocolError(requestIdOf(init),
                        "expected_initialize", "首帧必须为 initialize");
                return 2;
            }
            if (!SdkFrameIo.versionCompatible(init, StreamJsonProtocol.PROTOCOL_VERSION)) {
                protocol.protocolError(requestIdOf(init), "version_mismatch",
                        "protocolVersion 不兼容（服务端 " + StreamJsonProtocol.PROTOCOL_VERSION
                                + "）: " + str(init, "protocolVersion"));
                return 2;
            }
            JsonObject initBody = new JsonObject();
            initBody.addProperty("session_id", engine.sessionId());
            initBody.addProperty("protocolVersion", StreamJsonProtocol.PROTOCOL_VERSION);
            protocol.controlResponseSuccess(requestIdOf(init), initBody);
            protocol.sessionStateChanged(engine.sessionId(), "idle");

            boolean running = true;
            while (running) {
                SdkFrameIo.Read read = SdkFrameIo.readFrame(in);
                if (read.overrun) {
                    protocol.protocolError(null, "frame_too_large",
                            "帧超过 " + SdkFrameIo.MAX_FRAME_BYTES + " 字节上限，已丢弃不执行");
                    continue;
                }
                if (read.line == null) break;   // EOF：宿主断连
                JsonObject frame = SdkFrameIo.parse(read.line);
                if (frame == null) {
                    protocol.protocolError(null, "malformed_frame", "畸形 JSON 帧，不执行");
                    continue;
                }
                String type = str(frame, "type");
                if ("control_response".equals(type)) {
                    String requestId = str(frame, "request_id");
                    JsonObject response = frame.has("response") && frame.get("response").isJsonObject()
                            ? frame.getAsJsonObject("response") : frame;
                    bridge.complete(requestId, response);
                } else if ("control_request".equals(type)) {
                    dispatchControl(frame, inFlight);
                } else if ("user".equals(type)) {
                    final String prompt = str(frame, "content");
                    if (prompt == null || prompt.trim().isEmpty()) {
                        protocol.protocolError(requestIdOf(frame), "empty_user", "user 帧缺少 content");
                        continue;
                    }
                    protocol.sessionStateChanged(engine.sessionId(), "running");
                    synchronized (submitLock) {   // 用户新输入优先：还没开始的续接轮让开
                        resumeSuperseded.set(true);
                        inFlight = turns.submit(() -> runOneTurn(prompt));
                    }
                } else {
                    protocol.protocolError(requestIdOf(frame), "unknown_type", "未知帧类型: " + type);
                }
            }
            // 断连/EOF：中断在途 + 清 pending（deny 语义）+ 有界等待收尾
            closed = true;
            engine.interrupt();
            bridge.closeAll();
            if (inFlight != null) {
                try { inFlight.get(10, TimeUnit.SECONDS); }
                catch (Exception ignored) { turns.shutdownNow(); }
            }
            return 0;
        } finally {
            turns.shutdownNow();
            controlExecutor.shutdownNow();
        }
    }

    /** WP13：把循环的空闲续接请求接到本协议的轮次队列上（HeadlessRunner 装配 SDK 模式时调用）。 */
    public void bindParentResume(com.minion.core.agent.AgentLoop loop) {
        loop.setParentResumeRequester(new com.minion.core.agent.AgentLoop.ParentResumeRequester() {
            @Override public boolean requestParentResume(String sessionId, long generation) {
                return resumeOnChildReturn(sessionId, generation);
            }
            @Override public boolean requestNoticeDrain(String sessionId) { return drainNoticesOnQueue(sessionId); }
        });
    }

    /** P2-5：immediate 模式下主 Agent 空闲时有刚入账的子 Agent 通知——排进跑回合的同一个单线程队列，只排空、不开模型轮。
     *  有回合在跑时也接：排在它后面，通知由那个回合的安全点先取。宿主已断连时不接，通知留在台账里。 */
    boolean drainNoticesOnQueue(String sessionId) {
        ExecutorService queue = turns;
        if (closed || queue == null || !engine.sessionId().equals(sessionId)) return false;
        try { queue.execute(() -> engine.drainControlNoticesWhenIdle()); return true; }
        catch (java.util.concurrent.RejectedExecutionException closing) { return false; }
    }

    /** 测试用：跑回合的那一个队列。测试先占住它，才能确定地排出「续接已经排上、还没开始」的时序。 */
    ExecutorService turnQueueForTest() { return turns; }

    /** 子 Agent 返回时主 Agent 空闲：把续接轮排进跑用户回合的同一个单线程队列。有回合在跑、或宿主已经断连时不动——
     *  活动回合自己在安全点取通知。队列里已经有用户回合（还没开始）时同样让给用户。
     *  返回接没接下（2026-12-17 审计 P1-2）：核心据此决定要不要把这一代记成「已请求」。因为「这一轮还在收尾」没接下的，
     *  等这一轮的 Future 结束后会由 {@link #recheckAfterTurn} 让核心再问一遍。 */
    boolean resumeOnChildReturn(String sessionId, long generation) {
        if (closed || !engine.sessionId().equals(sessionId)) return false;
        ExecutorService queue = turns;
        if (queue == null) return false;
        synchronized (submitLock) {
            Future<?> running = inFlight;
            if (running != null && !running.isDone()) return false;
            if (!engine.notificationContinuationAvailable()) return false;
            resumeSuperseded.set(false);
            try { inFlight = queue.submit(() -> runResumeTurn(generation)); }
            catch (java.util.concurrent.RejectedExecutionException closing) { return false; /* 宿主已断连：通知留在台账里 */ }
        }
        return true;
    }

    /** 2026-12-17 审计 P1-2：用户回合收尾时核心来补问续接，那一刻这一轮的 Future 还没结束，只能先不接。
     *  在轮次队列里排一个只做一件事的小任务：等这一轮的 Future 真正结束（队列里下一项才轮到它），
     *  让核心把没被接下的续接请求再问一遍。宿主断连后不再问；排在后面的用户回合仍然优先（那时 inFlight 是它的 Future）。 */
    private void recheckAfterTurn() {
        ExecutorService queue = turns;
        if (queue == null || closed) return;
        try {
            queue.submit(() -> {
                if (closed) return;
                try { engine.retryParentResumeAfterIdle(); }
                catch (RuntimeException failed) { System.err.println("[sdk] 补问续接时出错: " + failed.getMessage()); }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) { /* 宿主已断连：通知留在台账里 */ }
    }

    /** 续接轮（轮次线程）：收尾和用户回合一样——assistant + result，回到 idle。
     *  2026-12-17 复核：收尾时同样要补问续接（{@link #recheckAfterTurn}）。子 Agent 在上一轮续接的最后一个安全点之后返回时，
     *  这一轮还在收尾、接不下；以前只有用户回合收尾才补问，第二批之后的通知就留在台账里，SDK 不再开下一轮。 */
    private void runResumeTurn(long generation) {
        if (resumeSuperseded.get()) return;
        long start = System.currentTimeMillis();
        protocol.sessionStateChanged(engine.sessionId(), "running");
        try {
            if (!engine.runNotificationContinuationTurn(generation)) return;
            String pause = engine.pauseCode();
            boolean ok = pause == null && engine.lastTurnSucceeded();
            protocol.assistantMessage(engine.sessionId(), lastAssistantText());
            protocol.result(engine.sessionId(), ok, pause != null ? pause : ok ? "success" : "error_max_turns",
                    System.currentTimeMillis() - start, engine.lastTurnToolRounds(), engine.terminalDecision());
        } catch (Exception e) {
            protocol.result(engine.sessionId(), false, "error_exception",
                    System.currentTimeMillis() - start, 0);
            System.err.println("[sdk] 续接轮执行异常: " + e.getMessage());
        } finally {
            protocol.sessionStateChanged(engine.sessionId(), "idle");
            recheckAfterTurn();                                    // 续接轮收尾也补问（2026-12-17 复核）
        }
    }

    /** 单轮执行（turn 线程）：跑完发 assistant + result，回到 idle */
    private void runOneTurn(String prompt) {
        long start = System.currentTimeMillis();
        try {
            engine.runUserTurn(prompt);
            String pause = engine.pauseCode();
            boolean ok = pause == null && engine.lastTurnSucceeded();
            String subtype = pause != null ? pause : ok ? "success" : "error_max_turns";
            protocol.assistantMessage(engine.sessionId(), lastAssistantText());
            protocol.result(engine.sessionId(), ok, subtype,
                    System.currentTimeMillis() - start, engine.lastTurnToolRounds(), engine.terminalDecision());
        } catch (Exception e) {
            protocol.result(engine.sessionId(), false, "error_exception",
                    System.currentTimeMillis() - start, 0);
            System.err.println("[sdk] 轮执行异常: " + e.getMessage());
        } finally {
            protocol.sessionStateChanged(engine.sessionId(), "idle");
            recheckAfterTurn();
        }
    }

    /** 宿主→Minion 控制请求分发（interrupt/set_permission_mode/set_model/keep_alive） */
    private void dispatchControl(JsonObject frame, Future<?> inFlight) {
        String requestId = requestIdOf(frame);
        String subtype = str(frame, "subtype");
        if ("interrupt".equals(subtype)) {
            engine.interrupt();
            protocol.controlResponseSuccess(requestId, new JsonObject());
        } else if ("set_permission_mode".equals(subtype)) {
            String error = engine.setPermissionMode(str(frame, "mode"));
            if (error == null) protocol.controlResponseSuccess(requestId, new JsonObject());
            else protocol.controlResponseError(requestId, "invalid_mode", error);
        } else if ("set_model".equals(subtype)) {
            if (inFlight != null && !inFlight.isDone()) {
                protocol.controlResponseError(requestId, "busy", "请等待当前轮结束后再切换模型");
                return;
            }
            String error = engine.setModel(str(frame, "model"));
            if (error == null) protocol.controlResponseSuccess(requestId, new JsonObject());
            else protocol.controlResponseError(requestId, "invalid_model", error);
        } else if ("keep_alive".equals(subtype)) {
            protocol.controlResponseSuccess(requestId, new JsonObject());
        } else if ("initialize".equals(subtype)) {
            protocol.controlResponseError(requestId, "already_initialized", "会话已初始化");
        } else if (handlers != null && handlers.containsKey(subtype)) {
            dispatchExtended(requestId, subtype, frame, inFlight);
        } else {
            protocol.controlResponseError(requestId, "unknown_request", "未知控制请求: " + subtype);
        }
    }

    /** §12.2 二期扩展请求：异步执行 + 30s 有界超时（慢请求不阻塞读循环 interrupt 响应） */
    private void dispatchExtended(final String requestId, final String subtype, JsonObject frame,
                                  Future<?> inFlight) {
        if (("tools/call".equals(subtype) || "rewind_files".equals(subtype))
                && inFlight != null && !inFlight.isDone()) {
            protocol.controlResponseError(requestId, "busy", "当前轮运行中，暂不允许 " + subtype);
            return;
        }
        final JsonObject body = frame.has("body") && frame.get("body").isJsonObject()
                ? frame.getAsJsonObject("body") : new JsonObject();
        final SdkRequestHandler handler = handlers.get(subtype);
        try {
            JsonObject result = controlExecutor.submit(() -> handler.handle(body))
                    .get(30, TimeUnit.SECONDS);
            protocol.controlResponseSuccess(requestId, result == null ? new JsonObject() : result);
        } catch (java.util.concurrent.TimeoutException timeout) {
            protocol.controlResponseError(requestId, "timeout", "请求处理超时（30s）: " + subtype);
        } catch (Exception failed) {
            Throwable cause = failed.getCause() != null ? failed.getCause() : failed;
            if (cause instanceof SdkRequestHandler.SdkRequestError)
                protocol.controlResponseError(requestId,
                        ((SdkRequestHandler.SdkRequestError) cause).code, cause.getMessage());
            else
                protocol.controlResponseError(requestId, "internal_error",
                        subtype + " 处理失败: " + cause.getMessage());
        }
    }

    private String lastAssistantText() {
        return "";   // 正文已由 stream_event text_delta 流式送达；此处留空避免重复
    }

    private static String str(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive()
                ? o.get(key).getAsString() : null;
    }

    private static String requestIdOf(JsonObject frame) {
        String id = str(frame, "request_id");
        return id != null ? id : str(frame, "requestId");
    }
}
