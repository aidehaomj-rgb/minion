package com.minion.core.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 自有的三种传输（stdio / Streamable HTTP / 老版 SSE）在库的 {@code McpTransport} 之外多出来的三个入口
 * （2026-12-07 W10）。库的传输没有「连接断了」的回调，服务端请求也只能在它的读线程上同步答，
 * 所以 elicitation 这种要等用户的请求会占住读线程，同一连接的其它响应跟着停住。
 */
interface McpOwnTransport {

    /** 连接意外断了（不是我们关的）时调它，参数是原因（子进程退出码 + stderr 末尾 / 事件流断开） */
    void onLost(Consumer<String> listener);

    /**
     * 服务端请求的预处理器：返回 true = 已经处理，不再交给库。
     * 在传输的读线程上调，所以要等的事（用户填表单）必须自己另起线程。
     */
    void intercept(Predicate<JsonNode> interceptor);

    /** 直接写一条报文给服务端（回服务端请求用） */
    void reply(JsonNode message);
}
