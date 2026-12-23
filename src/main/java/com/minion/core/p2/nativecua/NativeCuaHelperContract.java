package com.minion.core.p2.nativecua;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * 原生 C++ helper 的纯 Java 接口层与协议契约（P2-E 评估原型，默认不编译/不分发任何 C++ DLL，不接入启动路径）。
 * 所有请求/响应都是纯数据 POJO，可用 Gson 序列化做离线契约测试。
 */
public final class NativeCuaHelperContract {
    public static final int PROTOCOL_VERSION = 1;

    public static final class Request {
        public int protocolVersion = PROTOCOL_VERSION;
        public String requestId = "";
        public String operation = "";        // 白名单动作名，如 ui_tree / ui_invoke / ui_set_value / ping
        public long targetHwnd;
        public long timeoutMs = 1500L;
        public String observationId = "";
        public String callerSessionToken = ""; // 宿主会话绑定令牌（非用户业务凭据；仅进程内协议关联用）
        public JsonObject arguments = new JsonObject();

        public String validate() {
            if (protocolVersion != PROTOCOL_VERSION) return "协议版本不支持: " + protocolVersion;
            if (requestId == null || requestId.trim().isEmpty() || requestId.length() > 80) return "requestId 缺失或超长";
            if (!"ping".equals(operation) && !"ui_tree".equals(operation) && !"ui_invoke".equals(operation)
                    && !"ui_set_value".equals(operation)) return "操作不在契约白名单: " + operation;
            if (!"ping".equals(operation) && targetHwnd <= 0) return "targetHwnd 必须为正整数句柄";
            if (timeoutMs < 1L || timeoutMs > 30000L) return "timeoutMs 须在 1..30000";
            return null;
        }
    }

    public static final class Response {
        public int protocolVersion = PROTOCOL_VERSION;
        public String requestId = "";
        /** OK | DISABLED | INVALID_REQUEST | OS_UIPI_DENIED | OS_SECURE_DESKTOP | TIMEOUT_UNKNOWN | NOT_SENT | UNSUPPORTED */
        public String status = "";
        public String actionStatusWire = "not_sent"; // 对齐 P0 ActionStatus wire：not_sent / observed / unknown / verified
        public String errorCode = "";
        public String message = "";
        public long elapsedMicros;

        public static Response of(String status, String actionStatusWire, String message) {
            Response r = new Response();
            r.status = status; r.actionStatusWire = actionStatusWire; r.message = message == null ? "" : message;
            return r;
        }
    }

    public interface Peer {
        Response call(Request request);
    }

    private static final Gson GSON = new Gson();

    public static String encodeRequest(Request r) { return GSON.toJson(r); }
    public static Request decodeRequest(String json) {
        Request r = GSON.fromJson(json, Request.class);
        return r == null ? new Request() : r;
    }

    private NativeCuaHelperContract() { }
}
