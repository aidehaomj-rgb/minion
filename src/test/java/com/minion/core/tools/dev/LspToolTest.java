package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * §3.1 LSP 工具验收：Content-Length 帧编解码（协议正确性）、未配置语言拒绝、isEnabled 语义、
 * publishDiagnostics 被动缓存分发。真实子进程往返属 Win7 实机总验收。
 */
public class LspToolTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    /** Content-Length 帧解码（按字节读，反射访问包内方法）：合法帧/多帧序列 */
    @Test public void frameDecodingProtocolCorrect() throws Exception {
        String f1 = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"a\":1}}";
        String f2 = "{\"method\":\"textDocument/publishDiagnostics\"}";
        String frame1 = "Content-Length: " + f1.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + f1;
        String frame2 = "Content-Length: " + f2.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + f2;
        java.io.InputStream in = new java.io.ByteArrayInputStream((frame1 + frame2).getBytes(StandardCharsets.UTF_8));
        JsonObject first = LspTool.readFrame(in);
        assertNotNull(first);
        assertTrue(first.has("id"));
        assertEquals(1, first.get("id").getAsInt());
        JsonObject second = LspTool.readFrame(in);
        assertNotNull(second);
        assertTrue(second.has("method"));
        assertEquals("textDocument/publishDiagnostics", second.get("method").getAsString());
        assertNull("流结束后返回 null", LspTool.readFrame(in));
    }

    /** 2026-12-01 审查：Content-Length 是字节数。响应里有中文时字节数多于字符数，按字符数读会一直等
     *  永远不会来的字符。按字节读满再解码，中文完整；只到达一半的帧按损坏处理 */
    @Test public void framesWithNonAsciiTextAreReadByByteLength() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"contents\":{\"value\":\"变量未使用：请删除或改用\"}}}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        assertTrue("测试前提：字节数应多于字符数", bytes.length > body.length());
        byte[] header = ("Content-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
        byte[] wire = new byte[header.length + bytes.length];
        System.arraycopy(header, 0, wire, 0, header.length);
        System.arraycopy(bytes, 0, wire, header.length, bytes.length);
        JsonObject frame = LspTool.readFrame(new java.io.ByteArrayInputStream(wire));
        assertEquals("变量未使用：请删除或改用", frame.getAsJsonObject("result").getAsJsonObject("contents").get("value").getAsString());

        byte[] truncated = java.util.Arrays.copyOf(wire, wire.length - 10);
        try {
            LspTool.readFrame(new java.io.ByteArrayInputStream(truncated));
            fail("只到达一半的帧不能当成完整帧");
        } catch (java.io.EOFException expected) {
            assertTrue(expected.getMessage().contains("不完整"));
        }
    }

    /** 未配置语言：拒绝 + isEnabled=false */
    @Test public void unconfiguredLanguageRejected() throws Exception {
        Path work = tmp.newFolder().toPath();
        Path file = work.resolve("a.py");
        Files.write(file, "x = 1".getBytes(StandardCharsets.UTF_8));
        LspTool empty = new LspTool(work.toString(), Collections.<String, String>emptyMap());
        assertFalse(empty.isEnabled());
        com.minion.core.tools.ToolResult r = empty.execute(args(
                "{\"operation\":\"hover\",\"filePath\":\"" + file.toString().replace("\\", "\\\\") + "\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("未配置"));
    }

    /** 配置了语言但文件语言无 server：同样拒绝 */
    @Test public void wrongLanguageServerRejected() throws Exception {
        Path work = tmp.newFolder().toPath();
        Path javaFile = work.resolve("Demo.java");
        Files.write(javaFile, "public class D {}".getBytes(StandardCharsets.UTF_8));
        Map<String, String> onlyPython = new HashMap<String, String>();
        onlyPython.put("python", "some-server");
        LspTool lsp = new LspTool(work.toString(), onlyPython);
        assertTrue(lsp.isEnabled());
        com.minion.core.tools.ToolResult r = lsp.execute(args(
                "{\"operation\":\"hover\",\"filePath\":\"" + javaFile.toString().replace("\\", "\\\\") + "\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("未配置 LSP server"));
    }

    /** 未知 operation 拒绝（fail-closed） */
    @Test public void unknownOperationRejected() throws Exception {
        Path work = tmp.newFolder().toPath();
        Path file = work.resolve("a.py");
        Files.write(file, "x".getBytes(StandardCharsets.UTF_8));
        Map<String, String> servers = new HashMap<String, String>();
        servers.put("python", "echo");
        LspTool lsp = new LspTool(work.toString(), servers);
        com.minion.core.tools.ToolResult r = lsp.execute(args(
                "{\"operation\":\"badOp\",\"filePath\":\"" + file.toString().replace("\\", "\\\\") + "\"}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("未知 operation"));
    }
}
