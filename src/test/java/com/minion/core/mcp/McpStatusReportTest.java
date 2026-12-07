package com.minion.core.mcp;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/** /mcp 的状态清单（2026-12-07 W4）：每个服务器一行，端点、状态、工具数、失败原因；不泄露令牌 */
public class McpStatusReportTest {

    private static McpServer server(String name, String transport, McpServer.State state) {
        McpServer s = new McpServer();
        s.name = name;
        s.transport = transport;
        s.state = state;
        s.enabled = true;
        return s;
    }

    @Test public void anEmptyListSaysWhereServersAreAdded() {
        assertTrue(McpStatusReport.render(Collections.<McpServer>emptyList()).startsWith("MCP 服务器：（无"));
        assertTrue(McpStatusReport.render(null).startsWith("MCP 服务器：（无"));
    }

    @Test public void eachServerShowsItsEndpointStateToolCountAndFailReason() {
        McpServer fs = server("fs", "stdio", McpServer.State.CONNECTED);
        fs.command = "C:\\mcp\\bin\\node.exe";
        fs.tools = Arrays.asList(new McpToolInfo("read_file", null, null), new McpToolInfo("list", null, null));
        McpServer web = server("wiki", "streamable", McpServer.State.FAILED);
        web.url = "http://10.0.207.5:8080/mcp";
        web.enabled = false;
        web.failReason = "HTTP 401 Unauthorized";
        McpServer old = server("legacy", "sse", McpServer.State.DISCONNECTED);
        old.url = "https://mcp.intranet.example/sse";
        McpServer broken = server("bad", null, McpServer.State.CONNECTING);
        broken.url = "not a url";
        McpServer nameless = new McpServer();
        nameless.state = McpServer.State.CONNECTED;
        nameless.skippedTools = 2;

        String text = McpStatusReport.render(Arrays.asList(fs, web, old, broken, nameless));

        assertTrue(text, text.startsWith("MCP 服务器（5 个）："));
        assertTrue(text, text.contains("\n  fs  stdio node.exe  已连接  工具 2"));
        assertTrue(text, text.contains("\n  wiki  streamable http://10.0.207.5:8080/mcp  失败  工具 0  [未启用]  原因: HTTP 401 Unauthorized"));
        assertTrue(text, text.contains("\n  legacy  sse https://mcp.intranet.example/sse  未连接  工具 0"));
        assertTrue("没写传输类型按 stdio，地址不合法不抛异常", text.contains("\n  bad  stdio (未填命令)  连接中  工具 0"));
        assertTrue(text, text.contains("(未命名)  stdio (未填命令)  已连接  工具 0（2 个因重名跳过）"));
    }

    /** 启动参数、env、headers 里有令牌：清单只给程序名；地址去掉查询串和用户信息，路径里像令牌的长段打码 */
    @Test public void tokensInArgsEnvironmentHeadersAndUrlsNeverAppear() {
        McpServer s = server("secretive", "stdio", McpServer.State.CONNECTED);
        s.command = "/opt/mcp/server.sh";
        s.args = Arrays.asList("--token=arg-token-123", "--password", "hunter2");
        s.env.put("API_TOKEN", "env-token-456");
        s.headers.put("Authorization", "Bearer header-token-789");
        s.url = "https://user:pw-token@host.example/mcp";
        String text = McpStatusReport.render(Collections.singletonList(s));
        assertTrue(text, text.contains("secretive  stdio server.sh  已连接"));
        for (String secret : Arrays.asList("arg-token-123", "hunter2", "env-token-456", "header-token-789", "pw-token"))
            assertFalse(secret + " 不该出现在清单里:\n" + text, text.contains(secret));

        assertEquals("http://10.0.0.9:80/mcp", McpStatusReport.safeUrl("http://10.0.0.9:80/mcp?token=query-secret#frag"));
        assertEquals("https://mcp.example/mcp/…/sse",
                McpStatusReport.safeUrl("https://token-in-userinfo@mcp.example/mcp/eyJhbGciOiJIUzI1NiJ9-long/sse"));
        assertEquals("路径不长的段原样保留", "https://mcp.example/a/b",
                McpStatusReport.safeUrl("https://mcp.example/a/b"));
        assertEquals("https://mcp.example", McpStatusReport.safeUrl("https://mcp.example"));
        assertEquals("(未填地址)", McpStatusReport.safeUrl("  "));
        assertEquals("(地址格式不合法)", McpStatusReport.safeUrl("http://bad host/x"));
    }
}
