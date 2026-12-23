package com.minion.core.mcp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** MCP 服务器配置（gson 落盘字段）+ 运行时状态（transient 不落盘） */
public class McpServer {

    /** 传输类型：stdio（本地子进程）/ sse（旧版 HTTP+SSE）/ streamable（Streamable HTTP，规范推荐远程传输） */
    public static final String STDIO = "stdio";
    public static final String SSE = "sse";
    public static final String STREAMABLE = "streamable";

    /** 传输值归一化：null/未知 → stdio（旧配置兼容） */
    public static String normalizedTransport(String t) {
        if (t == null) return STDIO;
        String v = t.trim().toLowerCase();
        if (SSE.equals(v)) return SSE;
        if (STREAMABLE.equals(v)) return STREAMABLE;
        return STDIO;
    }

    public enum State { DISCONNECTED, CONNECTING, CONNECTED, FAILED }

    // ===== 配置字段（mcp.json 持久化） =====
    public String name;
    /** "stdio" | "sse" | "streamable"（读入时经 normalizedTransport 归一） */
    public String transport;
    /** stdio：可执行命令（Windows 下 .cmd/.bat 由 McpCommands 以 cmd /c 包装） */
    public String command;
    public List<String> args = new ArrayList<String>();
    public Map<String, String> env = new HashMap<String, String>();
    /** sse：服务端点 */
    public String url;
    public Map<String, String> headers = new HashMap<String, String>();
    /** 非敏感连接身份标签（部署信任目录可选核对；不填密钥/token），不进启动命令与密钥指纹 */
    public String profile;
    public boolean enabled;

    // ===== 运行时状态（不落盘） =====
    public transient volatile State state = State.DISCONNECTED;
    public transient volatile String failReason;
    /** 连接成功后 tools/list 的结果（由 McpManager 填充） */
    public transient volatile List<McpToolInfo> tools = new ArrayList<McpToolInfo>();
    /** 因与内置工具/其它 MCP 服务器重名被跳过的工具数（设置页展示；本服务器已注册的幂等跳过不计入） */
    public transient volatile int skippedTools;
    /** 因重名改用 mcp__&lt;server&gt;__&lt;tool&gt; 注册的工具数（2026-12-07 W10；以前这类直接跳过） */
    public transient volatile int renamedTools;

    /**
     * 这一刻的启动配置副本（2026-12-14）：整次连接按它建传输——复核用过的和真正启动的必须是同一份。
     * 握手对几个协议版本逐个重试、每次重试各建一条新传输，以前每次都现读服务器对象上的命令 / 参数 / env / url / headers；
     * 信任复核只在整次连接的最前面做一次，复核之后设置窗口改了这个服务器（原地改的就是同一个对象），
     * 后面的重试就按改过的命令启动子进程。只复制配置，运行时状态（state 等）不带。
     */
    public static McpServer launchSnapshot(McpServer s) {
        McpServer out = new McpServer();
        if (s == null) return out;
        out.name = s.name;
        out.transport = s.transport;
        out.command = s.command;
        out.args = s.args == null ? new ArrayList<String>() : new ArrayList<String>(s.args);
        out.env = s.env == null ? new HashMap<String, String>() : new HashMap<String, String>(s.env);
        out.url = s.url;
        out.headers = s.headers == null ? new HashMap<String, String>() : new HashMap<String, String>(s.headers);
        out.profile = s.profile;
        out.enabled = s.enabled;
        return out;
    }
}
