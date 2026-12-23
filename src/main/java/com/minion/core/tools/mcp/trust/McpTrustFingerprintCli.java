package com.minion.core.tools.mcp.trust;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.mcp.McpServer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 部署管理员抄指纹小工具（纯本地，不连服务器）：
 * {@code java -cp minion.jar com.minion.core.tools.mcp.trust.McpTrustFingerprintCli <inputSchema.json> [server] [url]}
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

    public static void main(String[] args) {
        try {
            if (args == null || args.length < 1) {
                System.out.println("用法: McpTrustFingerprintCli <inputSchema.json> [server] [url] [tool] [connectionHash(可选)]");
                System.out.println("连接哈希公式: SHA-256(transport\\n规范化URL或command\\nprofile)，不含 args/env/headers/query 中的 token。");
                return;
            }
            String hash = fingerprintOfFile(Paths.get(args[0]));
            String server = args.length > 1 ? args[1] : "<server名>";
            String url = args.length > 2 ? args[2] : "";
            String tool = args.length > 3 ? args[3] : "<工具名>";
            JsonObject entry = sampleEntry(server, url, tool, hash);
            if (!url.isEmpty()) {
                entry.addProperty("connectionHash", McpTrustCatalog.connectionIdentityHash("streamable", url, "", ""));
            }
            System.out.println("schemaSha256=" + hash);
            System.out.println(entry.toString());
        } catch (Exception e) {
            System.out.println("生成失败: " + e.getMessage());
        }
    }
}
