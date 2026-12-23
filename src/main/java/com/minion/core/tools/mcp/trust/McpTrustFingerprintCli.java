package com.minion.core.tools.mcp.trust;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 部署管理员抄指纹小工具（纯本地，不连服务器）：
 * {@code java -cp minion.jar com.minion.core.tools.mcp.trust.McpTrustFingerprintCli <inputSchema.json> [server] [url] [tool] [connectionHash(可选)] [--transport <sse|streamable|stdio>] [--command <stdio命令>] [--profile <标签>]}
 * 未传 --transport 时默认 streamable（兼容旧 URL 用法）；显式指定 transport 或 command 时按其真实传输计算 connectionHash。
 */
public final class McpTrustFingerprintCli {
    private McpTrustFingerprintCli() { }

    public static String fingerprintOfFile(Path schemaJson) throws Exception {
        byte[] bytes = Files.readAllBytes(schemaJson);
        if (bytes.length > 2L * 1024L * 1024L) throw new IllegalArgumentException("schema 文件超过 2MiB");
        JsonObject schema = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        return McpSchemaFingerprint.of(schema);
    }

    public static JsonObject sampleEntry(String server, String url, String tool, String schemaSha256) {
        JsonObject o = new JsonObject();
        o.addProperty("server", server == null ? "" : server);
        if (url != null && !url.trim().isEmpty()) o.addProperty("url", McpTrustCatalog.normalizeUrl(url));
        o.addProperty("tool", tool == null ? "" : tool);
        o.addProperty("schemaSha256", schemaSha256);
        o.addProperty("readOnly", true);
        o.addProperty("parallelSafe", false);
        return o;
    }

    /** 按指定 transport/url/command/profile 生成带真实 connectionHash 的示例条目；explicitHash 非空时优先使用。 */
    public static JsonObject sampleEntryForTransport(String server, String url, String command, String tool,
                                                     String schemaSha256, String transport, String profile,
                                                     String explicitHash) {
        JsonObject o = sampleEntry(server, url, tool, schemaSha256);
        String t = transport == null || transport.trim().isEmpty() ? "streamable" : transport.trim();
        String hash = explicitHash != null && !explicitHash.trim().isEmpty() ? explicitHash.trim()
                : McpTrustCatalog.connectionIdentityHash(t, url, command, profile);
        o.addProperty("connectionHash", hash);
        if (profile != null && !profile.trim().isEmpty()) o.addProperty("profile", profile.trim());
        return o;
    }

    public static void main(String[] args) {
        try {
            if (args == null || args.length < 1) {
                System.out.println("用法: McpTrustFingerprintCli <inputSchema.json> [server] [url] [tool] [connectionHash(可选)] [--transport <sse|streamable|stdio>] [--command <stdio命令>] [--profile <标签>]");
                System.out.println("连接哈希公式: SHA-256(transport\\n规范化URL或command\\nprofile)，不含 args/env/headers/query 中的 token。未传 --transport 默认 streamable。");
                System.out.println("建议: 生产部署显式钉 connectionHash；只写 server 名在同名换二进制且 schema 不变时也会授予只读。");
                return;
            }
            String transport = null, command = "", profile = "";
            List<String> pos = new ArrayList<String>();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                if ("--transport".equals(a) && i + 1 < args.length) transport = args[++i];
                else if (a.startsWith("--transport=")) transport = a.substring("--transport=".length());
                else if ("--command".equals(a) && i + 1 < args.length) command = args[++i];
                else if (a.startsWith("--command=")) command = a.substring("--command=".length());
                else if ("--profile".equals(a) && i + 1 < args.length) profile = args[++i];
                else if (a.startsWith("--profile=")) profile = a.substring("--profile=".length());
                else pos.add(a);
            }
            if (pos.isEmpty()) throw new IllegalArgumentException("缺少 inputSchema.json 参数");
            String hash = fingerprintOfFile(Paths.get(pos.get(0)));
            String server = pos.size() > 1 ? pos.get(1) : "<server名>";
            String url = pos.size() > 2 ? pos.get(2) : "";
            String tool = pos.size() > 3 ? pos.get(3) : "<工具名>";
            String explicitHash = pos.size() > 4 ? pos.get(4) : "";
            boolean transportGiven = transport != null && !transport.trim().isEmpty();
            if (!transportGiven) transport = "streamable";
            JsonObject entry;
            if (transportGiven || (!url.isEmpty() || !command.isEmpty())) {
                entry = sampleEntryForTransport(server, url, command, tool, hash, transport, profile, explicitHash);
            } else {
                entry = sampleEntry(server, url, tool, hash);
                if (!profile.trim().isEmpty()) entry.addProperty("profile", profile.trim());
            }
            System.out.println("schemaSha256=" + hash);
            System.out.println("transport=" + transport);
            System.out.println(entry.toString());
        } catch (Exception e) {
            System.out.println("生成失败: " + e.getMessage());
        }
    }
}
