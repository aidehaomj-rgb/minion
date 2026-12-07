package com.minion.core.mcp;

import java.net.URI;
import java.util.List;

/**
 * MCP 服务器状态清单（纯文本）：{@code /mcp} 与其它只读视图共用。
 * 不回显启动参数、env 和 headers——里面常带令牌；地址去掉查询串与用户信息，路径里像令牌的长段打码。
 */
public final class McpStatusReport {

    /** 路径里超过这个长度的段按令牌处理（网关常把 key 放在路径里） */
    private static final int SUSPICIOUS_SEGMENT = 24;

    private McpStatusReport() { }

    public static String render(List<McpServer> servers) {
        if (servers == null || servers.isEmpty())
            return "MCP 服务器：（无；在设置窗口的「MCP」页添加，配置文件 mcp.json）";
        StringBuilder sb = new StringBuilder("MCP 服务器（").append(servers.size()).append(" 个）：");
        for (McpServer s : servers) {
            if (s == null) continue;
            sb.append(String.format("%n  %s  %s  %s", s.name == null || s.name.trim().isEmpty() ? "(未命名)" : s.name,
                    endpoint(s), state(s)));
        }
        sb.append("\n（惰性连接：用到时才连；工具数是最近一次连接拿到的）");
        return sb.toString();
    }

    /** 传输 + 端点：stdio 只给程序名（参数里可能带令牌）；sse / streamable 给去掉敏感部分的地址 */
    static String endpoint(McpServer s) {
        String transport = McpServer.normalizedTransport(s.transport);
        if (McpServer.STDIO.equals(transport)) {
            String command = s.command == null ? "" : s.command.trim();
            int slash = Math.max(command.lastIndexOf('/'), command.lastIndexOf('\\'));
            return "stdio " + (command.isEmpty() ? "(未填命令)" : command.substring(slash + 1));
        }
        return transport + " " + safeUrl(s.url);
    }

    /** 去掉查询串与用户信息（常带令牌），只留 协议://主机[:端口]/路径；路径里过长的段打码 */
    static String safeUrl(String url) {
        if (url == null || url.trim().isEmpty()) return "(未填地址)";
        try {
            URI uri = new URI(url.trim());
            String host = uri.getHost();
            if (host == null) return "(地址格式不合法)";
            return (uri.getScheme() == null ? "" : uri.getScheme() + "://") + host
                    + (uri.getPort() < 0 ? "" : ":" + uri.getPort()) + maskedPath(uri.getPath());
        } catch (java.net.URISyntaxException malformed) {
            return "(地址格式不合法)";
        }
    }

    private static String maskedPath(String path) {
        if (path == null || path.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) out.append('/');   // segments[0] 是路径开头的 / 之前的空串
            if (segments[i].length() > SUSPICIOUS_SEGMENT) out.append('…');
            else out.append(segments[i]);
        }
        return out.toString();
    }

    private static String state(McpServer s) {
        McpServer.State state = s.state == null ? McpServer.State.DISCONNECTED : s.state;
        String label;
        switch (state) {
            case CONNECTED: label = "已连接"; break;
            case CONNECTING: label = "连接中"; break;
            case FAILED: label = "失败"; break;
            default: label = "未连接"; break;
        }
        StringBuilder sb = new StringBuilder(label);
        sb.append("  工具 ").append(s.tools == null ? 0 : s.tools.size());
        if (s.skippedTools > 0) sb.append("（").append(s.skippedTools).append(" 个因重名跳过）");
        if (s.renamedTools > 0) sb.append("（").append(s.renamedTools).append(" 个因重名改用 mcp__ 前缀）");
        if (!s.enabled) sb.append("  [未启用]");
        if (s.failReason != null && !s.failReason.isEmpty()) sb.append("  原因: ").append(s.failReason);
        return sb.toString();
    }
}
