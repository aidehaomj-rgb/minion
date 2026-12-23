package com.minion.core.tools.mcp.trust;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.mcp.McpServer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** MCP 指纹 CLI transport 参数独立测试：sse/http/stdio/streamable 与运行时 connectionIdentityHash 一致。 */
public class McpTrustCliKimiTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path schemaFile() throws Exception {
        Path f = tmp.newFolder().toPath().resolve("schema.json");
        Files.write(f, "{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}}}".getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private JsonObject runMain(String... args) throws Exception {
        PrintStream old = System.out;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(bos, true, "UTF-8"));
            McpTrustFingerprintCli.main(args);
        } finally { System.setOut(old); }
        String out = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        for (String line : out.split("\\r?\\n")) {
            String t = line.trim();
            if (t.startsWith("{") && t.endsWith("}")) return JsonParser.parseString(t).getAsJsonObject();
        }
        fail("未输出 JSON 条目: " + out);
        return null;
    }

    @Test public void sseHttpStdioAndStreamableHashesMatchRuntimeConnectionIdentityHash() throws Exception {
        Path schema = schemaFile();
        String url = "https://mcp.example.internal/sse?token=secret#frag";

        for (String transport : new String[]{"sse", "http", "streamable"}) {
            JsonObject e = runMain(schema.toString(), "kb", url, "search", "--transport", transport, "--profile", "p1");
            String expected = McpTrustCatalog.connectionIdentityHash(transport, url, "", "p1");
            assertEquals(transport + " connectionHash 应与运行时算法一致", expected, e.get("connectionHash").getAsString());
            assertEquals(url.contains("token=secret") ? McpTrustCatalog.normalizeUrl(url) : "", e.get("url").getAsString());

            McpServer s = new McpServer(); s.transport = transport; s.url = url; s.profile = "p1";
            assertEquals("与运行时 connectionIdentityHash(McpServer) 一致", McpTrustCatalog.connectionIdentityHash(s),
                    e.get("connectionHash").getAsString());
        }

        String cmd = "C:\\tools\\mcp-server.cmd --flag";
        JsonObject stdio = runMain(schema.toString(), "local", "", "run", "--transport", "stdio", "--command", cmd);
        assertEquals(McpTrustCatalog.connectionIdentityHash("stdio", "", cmd, ""),
                stdio.get("connectionHash").getAsString());
        assertNotEquals(stdio.get("connectionHash").getAsString(),
                McpTrustCatalog.connectionIdentityHash("streamable", "", cmd, ""));

        McpServer sStdio = new McpServer(); sStdio.transport = "stdio"; sStdio.command = cmd;
        assertEquals(McpTrustCatalog.connectionIdentityHash(sStdio), stdio.get("connectionHash").getAsString());

        // --transport= 形式也支持
        JsonObject eq = runMain(schema.toString(), "kb", url, "search", "--transport=sse");
        assertEquals(McpTrustCatalog.connectionIdentityHash("sse", url, "", ""), eq.get("connectionHash").getAsString());
    }

    @Test public void legacyPositionalUsageStillWorksAndHelperApiConsistent() throws Exception {
        Path schema = schemaFile();
        String url = "https://kb.internal/mcp";
        JsonObject legacy = runMain(schema.toString(), "kb", url, "search");
        assertEquals(McpTrustCatalog.connectionIdentityHash("streamable", url, "", ""),
                legacy.get("connectionHash").getAsString());

        JsonObject explicitHash = runMain(schema.toString(), "kb", url, "search",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", "--transport", "sse");
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                explicitHash.get("connectionHash").getAsString());

        JsonObject viaApi = McpTrustFingerprintCli.sampleEntryForTransport("kb", url, "", "search", "abc123", "sse", "", null);
        assertEquals(McpTrustCatalog.connectionIdentityHash("sse", url, "", ""), viaApi.get("connectionHash").getAsString());
    }
}
