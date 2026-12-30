package com.minion.core.tools.dev;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * LspEditDiagnosticsTest / LspEditDiagnosticsWiringTest 用的本地假 LSP server：在子进程里跑，stdio 上按 Content-Length 帧收发 JSON-RPC。
 * 用法：java … MockLspDiagServer &lt;trace 文件&gt; [模式]
 *
 * <p>didOpen 和 didChange 都回一条 textDocument/publishDiagnostics（params 带 uri、diagnostics、version）：
 * <ul>
 * <li>文本含 {@code DIAG_ERROR}：1 条 Error（message {@code mock error v<版本>}）；</li>
 * <li>文本含 {@code DIAG_WARN}：先 1 条 Warning 再 1 条 Error（次序故意颠倒，看客户端排不排序）；</li>
 * <li>文本含 {@code DIAG_MANY}：7 条 Error（看截断与「另 N 条」）；</li>
 * <li>文本含 {@code NO_DIAG}：didChange 不回诊断（看超时）；</li>
 * <li>其它文本：空的 diagnostics（无错误）。</li>
 * </ul>
 *
 * <p>模式：normal（默认）· no-version（publishDiagnostics 不带 version）· stale-first（didChange 后先回一条版本号小 1 的旧诊断，
 * 再回正确版本的）· delay=N（didChange 后隔 N 毫秒才回诊断）。
 *
 * <p>收到的每一帧按顺序写成一行 JSON 记进 trace 文件；每起一个进程往 &lt;trace 文件&gt;.launches 追加一行 start。
 */
public class MockLspDiagServer {

    public static void main(String[] args) throws Exception {
        Path trace = Paths.get(args[0]);
        String mode = args.length > 1 ? args[1] : "normal";
        Files.createDirectories(trace.getParent());
        Files.write(trace, new byte[0], StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE);
        PrintWriter log = new PrintWriter(Files.newBufferedWriter(trace, StandardCharsets.UTF_8,
                StandardOpenOption.APPEND), true);
        Files.write(Paths.get(trace + ".launches"), "start\n".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        OutputStream out = new BufferedOutputStream(System.out, 64 * 1024);
        InputStream in = System.in;
        JsonObject frame;
        while ((frame = read(in)) != null) {
            log.println(frame.toString());
            String method = frame.has("method") ? frame.get("method").getAsString() : "";
            boolean request = frame.has("id") && !frame.get("id").isJsonNull();
            if ("initialize".equals(method)) {
                JsonObject capabilities = new JsonObject();
                capabilities.addProperty("textDocumentSync", 1);
                capabilities.addProperty("hoverProvider", true);
                capabilities.addProperty("documentSymbolProvider", true);
                JsonObject result = new JsonObject();
                result.add("capabilities", capabilities);
                respond(out, frame, result);
            } else if ("shutdown".equals(method)) {
                respond(out, frame, JsonNull.INSTANCE);
            } else if ("exit".equals(method)) {
                out.flush();
                System.exit(0);
            } else if ("textDocument/didOpen".equals(method)) {
                JsonObject document = frame.getAsJsonObject("params").getAsJsonObject("textDocument");
                publish(out, document.get("uri").getAsString(), document.get("text").getAsString(),
                        document.get("version").getAsInt(), mode);
            } else if ("textDocument/didChange".equals(method)) {
                JsonObject document = frame.getAsJsonObject("params").getAsJsonObject("textDocument");
                String text = frame.getAsJsonObject("params").getAsJsonArray("contentChanges").get(0)
                        .getAsJsonObject().get("text").getAsString();
                int version = document.get("version").getAsInt();
                if (text.contains("NO_DIAG")) continue;                    // 记进 trace 了，但不回：客户端只能等到超时
                publish(out, document.get("uri").getAsString(), text, version, mode);
            } else if (request) {
                respond(out, frame, "textDocument/hover".equals(method) ? JsonNull.INSTANCE : new JsonArray());
            }
        }
        out.flush();
    }

    private static void publish(OutputStream out, String uri, String text, int version, String mode) throws Exception {
        if (mode.startsWith("delay=")) Thread.sleep(Long.parseLong(mode.substring("delay=".length())));
        if ("stale-first".equals(mode) && version > 1) {
            send(out, notification(uri, diagnostics("DIAG_ERROR", version - 1, "stale diag v"), version - 1, false));
            Thread.sleep(30);                                            // 旧版本先到，正确版本后到
        }
        send(out, notification(uri, diagnostics(text, version, null), version, "no-version".equals(mode)));
    }

    /** 文本对应的诊断；marker 非空时按这个标记生成，messagePrefix 非空时替换 "mock error" 这几个字 */
    private static JsonArray diagnostics(String text, int version, String messagePrefix) {
        JsonArray out = new JsonArray();
        String label = messagePrefix == null ? "mock error" : messagePrefix;
        if (text.contains("DIAG_ERROR") || messagePrefix != null) {
            out.add(diagnostic(1, label + " v" + version, 0));
        } else if (text.contains("DIAG_WARN")) {
            out.add(diagnostic(2, "mock warning v" + version, 3));
            out.add(diagnostic(1, "mock error v" + version, 1));
        } else if (text.contains("DIAG_MANY")) {
            for (int i = 0; i < 7; i++) out.add(diagnostic(1, "mock error " + i + " v" + version, i));
        } else if (text.contains("DIAG_LONG")) {
            StringBuilder longMessage = new StringBuilder("第一行\n\n");
            for (int i = 0; i < 40; i++) longMessage.append("0123456789");
            out.add(diagnostic(1, longMessage.toString(), 0));
        }
        return out;
    }

    private static JsonObject diagnostic(int severity, String message, int line) {
        JsonObject out = new JsonObject();
        JsonObject start = new JsonObject();
        start.addProperty("line", line);
        start.addProperty("character", 2);
        JsonObject end = new JsonObject();
        end.addProperty("line", line);
        end.addProperty("character", 5);
        JsonObject range = new JsonObject();
        range.add("start", start);
        range.add("end", end);
        out.add("range", range);
        out.addProperty("severity", severity);
        out.addProperty("message", message);
        return out;
    }

    private static JsonObject notification(String uri, JsonArray diagnostics, int version, boolean omitVersion) {
        JsonObject params = new JsonObject();
        params.addProperty("uri", uri);
        params.add("diagnostics", diagnostics);
        if (!omitVersion) params.addProperty("version", version);
        JsonObject out = new JsonObject();
        out.addProperty("jsonrpc", "2.0");
        out.addProperty("method", "textDocument/publishDiagnostics");
        out.add("params", params);
        return out;
    }

    private static JsonObject response(JsonObject request, JsonElement result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", request.get("id"));
        response.add("result", result);
        return response;
    }

    private static void respond(OutputStream out, JsonObject request, JsonElement result) throws Exception {
        send(out, response(request, result));
    }

    private static void send(OutputStream out, JsonObject frame) throws Exception {
        byte[] body = frame.toString().getBytes(StandardCharsets.UTF_8);
        synchronized (out) {
            out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
        }
    }

    private static JsonObject read(InputStream in) throws Exception {
        int length = -1;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(line.substring(15).trim());
        }
        if (line == null) return null;
        if (length <= 0) throw new java.io.IOException("帧头里没有 Content-Length");
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) throw new EOFException("帧不完整");
            read += n;
        }
        return JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String readLine(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1 && b != '\n') buffer.write(b);
        if (b == -1 && buffer.size() == 0) return null;
        byte[] bytes = buffer.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') length--;
        return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
    }
}
