package com.minion.core.mcp;

import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;

/** MCP 连接抽象：握手 + 工具清单 + 工具调用（实现基于 aj-mcp-client，stdio/SSE/Streamable 三传输）
 *  §3.7 二期（切片 37b）：resources/prompts 能力（服务端不支持时返回空/抛明确异常）
 *  2026-12-07 W10：协议协商、Roots、tools/list_changed、elicitation、结构化结果与图片、断连回调。
 *  新增的方法都带默认实现（按原来的行为），测试里的桩不用改。 */
public interface McpHandle {

    /** 工具调用超时（含 SSE 等待响应；playwright 导航可能较慢） */
    long CALL_TIMEOUT_MS = 120_000;

    /** 握手：initialize → notifications/initialized（幂等：已连接直接返回） */
    void connect() throws McpException;

    /** 工具清单（connect 之后调用） */
    List<McpToolInfo> listTools() throws McpException;

    /** 调用工具：content 数组文本化拼接（text 原样 / resource 转 JSON 文本），isError=true 时抛 McpException */
    String callTool(String name, JsonObject args) throws McpException;

    /**
     * 调用工具并拿到结构化的结果（W10）：文本、图片内容块（base64，给视觉模型）、structuredContent。
     * isError=true 时与 {@link #callTool} 一样抛 McpException。默认实现只拆文本。
     */
    default McpToolResult callToolResult(String name, JsonObject args) throws McpException {
        return McpToolResult.text(callTool(name, args));
    }

    /** Lightweight liveness probe. */
    default void ping() throws McpException { }

    /** 心跳探测（W10）：最多等 timeoutMs；挂死的服务器只拖这一次探测，不占住整个心跳线程 */
    default void ping(long timeoutMs) throws McpException { ping(); }

    /** §3.7 二期：资源清单（uri/name/description/mimeType JSON 文本；不支持返回空表） */
    List<String> listResources() throws McpException;

    /** §3.7 二期：读资源（contents 文本化；不支持/不存在抛异常） */
    String readResource(String uri) throws McpException;

    /** §3.7 二期：提示清单（name/description JSON 文本；不支持返回空表） */
    List<String> listPrompts() throws McpException;

    /** §3.7 二期：取提示（展开后的消息文本；不支持/不存在抛异常） */
    String getPrompt(String name, Map<String, Object> arguments) throws McpException;

    /** 关闭连接、释放进程/流 */
    void close();

    /** §3.7 P1：能力快照（connect 后读取 serverCapabilities；未连接返回 none） */
    McpProgressAndCancel.Capabilities capabilities();

    /** §3.7 P1：发送 notifications/cancelled（中断在途调用；连接断开静默忽略） */
    void sendCancelled(String requestId, String reason);

    // ==================== 2026-12-07 W10 ====================

    /** 协商到的协议版本（没连接 = 空串） */
    default String protocolVersion() { return ""; }

    /**
     * 把工作区根目录报给服务器（W10）：服务端问 roots/list 时按它答；连着的时候顺带发
     * notifications/roots/list_changed。没连接 / 服务器不支持 roots = 空操作。
     */
    default void setRoots(List<String> uris) { }

    /** 服务器推来 notifications/tools/list_changed 时调它（W10）；不支持 = 永不调 */
    default void setOnToolsListChanged(Runnable listener) { }

    /**
     * 连接意外断开时调它（W10）：子进程退出、SSE 流断、HTTP 流被关。管理器靠它当场切换状态，
     * 不用等下一次心跳。正常 close() 不算意外断开。
     */
    default void setOnDisconnect(Runnable listener) { }

    /**
     * 服务器发起 elicitation/create（向用户要输入）时的处理入口（W10）。没接 = 回绝。
     *
     * @param handler 返回 null 表示回绝（decline）
     */
    default void setElicitationHandler(java.util.function.Function<McpElicitation.Request, McpElicitation.Response> handler) { }
}
