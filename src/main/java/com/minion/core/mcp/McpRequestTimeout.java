package com.minion.core.mcp;

import java.io.IOException;

/**
 * 单个请求等过了头：传输按“这个请求的上限”把它掐断了（2026-12-09 审计 P0-12）。
 * 只代表这一个请求，不代表连接断了——调用方按普通的调用失败处理，不拆整条连接、不重连。
 */
final class McpRequestTimeout extends IOException {
    private static final long serialVersionUID = 1L;

    McpRequestTimeout(String message) { super(message); }
}
