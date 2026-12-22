package com.minion.core.replay;

/**
 * 业务写入夹具的可编程故障模式。
 */
public enum FaultMode {
    /** 落库后正常返回 200 JSON（含 ticketId、actionId）。 */
    NORMAL,
    /** 先持久化落库并 force 刷盘，随后直接关闭连接不写 HTTP 响应。 */
    DISCONNECT_AFTER_COMMIT,
    /** 先落库，然后挂起不返回响应直到客户端超时断开（有有界保护上限）。 */
    TIMEOUT_AFTER_COMMIT,
    /** 收到 POST 记入入口日志但不落库，直接断开连接。 */
    DISCONNECT_BEFORE_COMMIT
}
