package com.minion.core.replay;

/**
 * 只读票据查询端点的故障开关。
 */
public enum QueryFault {
    /** 正常返回查询结果。 */
    NONE,
    /** 返回 503 模拟查询端点不可用。 */
    UNAVAILABLE_503,
    /** 挂起不返回查询响应直到客户端超时断开（有有界保护上限）。 */
    HANG
}
