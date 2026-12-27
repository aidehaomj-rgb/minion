package com.minion.core.tools;

import com.google.gson.JsonObject;

/**
 * P1-4 取消回执五级统一映射（只读，不改任何原状态与取消语义）：
 * requested / driverAck / localExited / remoteConfirmed / unknown。
 * 默认无外部只读核验时绝不返回 remoteConfirmed；管道未关（descendantPossible）时永不升级 remoteConfirmed。
 */
public final class CancellationReceiptMapper {
    private CancellationReceiptMapper() { }

    public static JsonObject map(String status, boolean cancelRequested, boolean alive,
                                 boolean descendantPossible, boolean serverStoppedConfirmed) {
        String st = status == null ? "" : status.trim();
        String lower = st.toLowerCase(java.util.Locale.ROOT);
        String state, detail;
        boolean localExited = false, serverConfirmed = false;

        if (lower.isEmpty() || "unknown".equals(lower) || lower.contains("timeout") || lower.contains("disconnected")) {
            state = "unknown";
            detail = "取消结果未知（状态缺失、超时或连接断开），不能据此判定已停止";
        } else if ("cancel_requested".equals(lower) || "pending_cancel".equals(lower)) {
            state = "requested";
            detail = "仅发出取消请求，尚未收到驱动/宿主确认";
        } else if (serverStoppedConfirmed && !alive && !descendantPossible) {
            state = "remoteConfirmed";
            localExited = true;
            serverConfirmed = true;
            detail = "外部只读核验明确确认服务端已停止";
        } else if (alive || "stopping".equals(lower)) {
            if (cancelRequested || "stopping".equals(lower)) {
                state = "driverAck";
                detail = "驱动/宿主已执行 kill/stop（进程仍在退出中）";
            } else {
                state = "unknown";
                detail = "进程仍在运行且未见取消请求确认，取消状态无法归类";
            }
        } else {
            state = "localExited";
            localExited = true;
            if (descendantPossible) {
                detail = "本地进程已退出，但输出管道仍未关闭，子进程可能仍在运行（descendantPossible=true），不升级为远端确认";
            } else {
                detail = "本地进程已确认退出（取消或正常终态均只代表本地退出）";
            }
        }
        return build(state, localExited, cancelRequested, descendantPossible, serverConfirmed, detail);
    }

    public static JsonObject forProcessSession(JsonObject r, boolean descendantPossible) {
        String status = r != null && r.has("status") && r.get("status").isJsonPrimitive() ? r.get("status").getAsString() : "unknown";
        boolean hasAlive = r != null && r.has("alive") && r.get("alive").isJsonPrimitive();
        boolean alive = hasAlive ? r.get("alive").getAsBoolean() : ("stopping".equals(status) || "running".equals(status));
        boolean cancelRequested = (r != null && r.has("cancelRequested") && r.get("cancelRequested").isJsonPrimitive()
                && r.get("cancelRequested").getAsBoolean()) || "killed".equals(status);
        return map(status, cancelRequested, alive, descendantPossible, false);
    }

    public static JsonObject forBrowserDownload(boolean cancelSent, boolean terminalCanceled, String detailSuffix) {
        if (!cancelSent) {
            return build("unknown", false, false, false, false,
                    "取消请求未送达浏览器（连接不可用或命令发送失败），下载是否已停止未知，需人工核对（非远端业务服务端停止）" + suffix(detailSuffix));
        }
        if (terminalCanceled) {
            return build("localExited", true, true, false, false,
                    "浏览器报告该 guid 下载终态为 canceled，本地浏览器下载任务已结束（非远端业务服务端停止）" + suffix(detailSuffix));
        }
        return build("requested", false, true, false, false,
                "仅向浏览器发出取消请求，浏览器尚未回报该 guid 终态 canceled，不视为已停止（非远端业务服务端停止）" + suffix(detailSuffix));
    }

    private static String suffix(String extra) { return extra == null || extra.isEmpty() ? "" : "；" + extra; }

    private static JsonObject build(String state, boolean localExited, boolean cancelRequested,
                                    boolean descendantPossible, boolean serverConfirmed, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("state", state);
        o.addProperty("localExited", localExited);
        o.addProperty("cancelRequested", cancelRequested);
        o.addProperty("descendantPossible", descendantPossible);
        o.addProperty("serverStoppedConfirmed", serverConfirmed);
        o.addProperty("detail", detail == null ? "" : detail);
        return o;
    }
}
