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
 * LspToolProtocolTest 用的本地 Mock LSP server：在子进程里跑，stdio 上按 Content-Length 帧收发 JSON-RPC。
 * 用法：java … MockLspServer &lt;trace 文件&gt; [模式]
 *
 * <p>收到的每一帧按顺序写成一行 JSON 记进 trace 文件，测试据此核对报文（这里只记录，不判断对错）。
 * 答复每个请求之前先插三帧干扰——乱序的通知、一条编号对不上的响应、别的文件的诊断——客户端只能认它在等的那一条。
 *
 * <p>模式：normal（默认）· slow-noise（干扰帧与真答复之间隔 400 毫秒）· null（definition 答 result:null）·
 * error-hover（hover 答错误对象）· die（initialize 之后的第一条请求不答，直接退出）· request（答 definition 之前反过来发
 * workspace/configuration 请求，等客户端答了再答）· empty-prepare（prepareCallHierarchy 答 null）·
 * no-calls（capabilities 里不声明 callHierarchyProvider）· ignore-shutdown（不答 shutdown，也不自己退出）·
 * noisy-stderr（一启动就往 stderr 写 2 MB 日志：客户端不排空 stderr 的话它会卡死在写上，再也读不到 initialize）·
 * silent-prepare（prepareCallHierarchy 不答；收到客户端的 $/cancelRequest 后，对被取消的那条请求回 RequestCancelled 错误）·
 * silent-calls（callHierarchy/incomingCalls、outgoingCalls 不答）·
 * mute（initialize 照答，之后的第一条请求起卡住：不回话、不退出、也不再读 stdin）·
 * silent-init（initialize 不答，之后照读 stdin：客户端只能等到握手超时）·
 * late-answer（第一条 hover 的答复晚 900 毫秒才发：客户端已经超时放弃了）·
 * echo-uri（定义 / 引用回的 uri 就是请求里那份文档的 uri，真实服务器都是这样；实现回一个非文件的 jdt:// URI）
 *
 * <p>每起一个进程往 &lt;trace 文件&gt;.launches 追加一行 start：用例靠它数「到底拉起过几个 server」。
 */
public class MockLspServer {

    public static void main(String[] args) throws Exception {
        Path trace = Paths.get(args[0]);
        String mode = args.length > 1 ? args[1] : "normal";
        Files.createDirectories(trace.getParent());
        Files.write(trace, new byte[0], StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE);
        PrintWriter log = new PrintWriter(Files.newBufferedWriter(trace, StandardCharsets.UTF_8,
                StandardOpenOption.APPEND), true);
        Files.write(Paths.get(trace + ".launches"), "start\n".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        if ("noisy-stderr".equals(mode)) {
            byte[] block = new byte[64 * 1024];
            java.util.Arrays.fill(block, (byte) 'x');
            for (int i = 0; i < 32; i++) { System.err.write(block); System.err.flush(); }
            System.err.println("mock stderr：启动日志写完了");
        }
        OutputStream out = new BufferedOutputStream(System.out, 64 * 1024);
        InputStream in = System.in;
        java.util.Set<String> opened = new java.util.HashSet<String>();
        JsonObject frame;
        while ((frame = read(in)) != null) {
            log.println(frame.toString());
            String method = frame.has("method") ? frame.get("method").getAsString() : "";
            boolean request = frame.has("id");
            if ("$/cancelRequest".equals(method) && "silent-prepare".equals(mode)) {
                // 守规矩的服务端：被取消的请求回一个 RequestCancelled 错误（客户端早就不等它了，这一帧是迟到的旧答复）
                JsonObject cancelled = new JsonObject();
                cancelled.addProperty("jsonrpc", "2.0");
                cancelled.add("id", frame.getAsJsonObject("params").get("id"));
                JsonObject error = new JsonObject();
                error.addProperty("code", -32800);
                error.addProperty("message", "请求已取消");
                cancelled.add("error", error);
                send(out, cancelled);
            } else if ("initialize".equals(method)) {
                if ("silent-init".equals(mode)) continue;                 // 记进 trace 了，但不答
                JsonObject capabilities = new JsonObject();
                capabilities.addProperty("textDocumentSync", 1);
                capabilities.addProperty("definitionProvider", true);
                capabilities.addProperty("implementationProvider", true);
                capabilities.addProperty("referencesProvider", true);
                capabilities.addProperty("hoverProvider", true);
                capabilities.addProperty("documentSymbolProvider", true);
                capabilities.addProperty("workspaceSymbolProvider", true);
                if (!"no-calls".equals(mode)) capabilities.addProperty("callHierarchyProvider", true);
                JsonObject result = new JsonObject();
                result.add("capabilities", capabilities);
                respond(out, frame, result);
                JsonObject started = new JsonObject();
                started.addProperty("type", 3);
                started.addProperty("message", "mock 已启动：中文日志");
                notify(out, "window/logMessage", started);
            } else if ("exit".equals(method)) {
                out.flush();
                System.exit(0);
            } else if ("shutdown".equals(method)) {
                if (!"ignore-shutdown".equals(mode)) respond(out, frame, JsonNull.INSTANCE);
            } else if ("textDocument/didOpen".equals(method)) {
                JsonObject openedDocument = frame.getAsJsonObject("params").getAsJsonObject("textDocument");
                opened.add(openedDocument.get("uri").getAsString());
                JsonObject diagnostic = new JsonObject();
                diagnostic.add("range", range(0, 0, 0, 1));
                diagnostic.addProperty("severity", 2);
                diagnostic.addProperty("message", "变量未使用：请删除或改用");
                JsonArray diagnostics = new JsonArray();
                diagnostics.add(diagnostic);
                JsonObject published = new JsonObject();
                published.addProperty("uri", openedDocument.get("uri").getAsString());
                published.add("diagnostics", diagnostics);
                notify(out, "textDocument/publishDiagnostics", published);
            } else if (!request) {
                // initialized / didChange 等通知：记进 trace 就够了
            } else {
                if ("die".equals(mode)) {
                    out.flush();
                    System.exit(3);
                }
                if ("mute".equals(mode)) Thread.sleep(Long.MAX_VALUE);      // 卡住：不回话、不退出、也不再读 stdin
                boolean silent = ("silent-prepare".equals(mode) && "textDocument/prepareCallHierarchy".equals(method))
                        || ("silent-calls".equals(mode) && method.startsWith("callHierarchy/"));
                if (silent) continue;                                     // 记进 trace 了，但不答：客户端只能等到超时
                if ("request".equals(mode) && "textDocument/definition".equals(method)) {
                    JsonArray items = new JsonArray();
                    for (String section : new String[] {"python", "pyright"}) {
                        JsonObject item = new JsonObject();
                        item.addProperty("scope", "resource");
                        item.addProperty("section", section);
                        items.add(item);
                    }
                    JsonObject wanted = new JsonObject();
                    wanted.add("items", items);
                    JsonObject ask = new JsonObject();
                    ask.addProperty("jsonrpc", "2.0");
                    ask.addProperty("id", 7000);
                    ask.addProperty("method", "workspace/configuration");
                    ask.add("params", wanted);
                    send(out, ask);
                    JsonObject answer = read(in);            // 接下来这一帧应该是客户端的答复
                    log.println(answer.toString());
                }
                JsonObject noise = new JsonObject();
                noise.addProperty("type", 3);
                noise.addProperty("message", "乱序通知 A");
                notify(out, "window/logMessage", noise);
                JsonObject stale = new JsonObject();
                stale.addProperty("jsonrpc", "2.0");
                stale.add("id", new com.google.gson.JsonPrimitive(frame.get("id").getAsInt() + 1000));
                stale.addProperty("result", "stale-answer");
                send(out, stale);
                JsonObject elsewhere = new JsonObject();
                elsewhere.addProperty("uri", "file:///mock/other-file.py");
                elsewhere.add("diagnostics", new JsonArray());
                notify(out, "textDocument/publishDiagnostics", elsewhere);
                if ("slow-noise".equals(mode) && "textDocument/definition".equals(method)) Thread.sleep(400);
                if ("late-answer".equals(mode) && "textDocument/hover".equals(method)) Thread.sleep(900);   // 客户端早已超时放弃
                send(out, answer(frame, method, mode, opened));   // answer 给的已经是完整的响应帧
            }
        }
        out.flush();
    }

    /** 各方法的应答。参数不合规范的（textDocument 不是 {uri}、调用层级的 item 不是对象、没打开过的文档）回错误对象 */
    private static JsonObject answer(JsonObject frame, String method, String mode, java.util.Set<String> opened) {
        JsonObject params = frame.has("params") && frame.get("params").isJsonObject()
                ? frame.getAsJsonObject("params") : new JsonObject();
        if (method.startsWith("textDocument/")) {
            JsonElement document = params.get("textDocument");
            if (document == null || !document.isJsonObject() || !document.getAsJsonObject().has("uri"))
                return fail(frame, -32602, "textDocument 必须是 {\"uri\": …} 对象，收到的是 " + document);
            if (!opened.contains(document.getAsJsonObject().get("uri").getAsString()))
                return fail(frame, -32002, "这份文档没有 didOpen 过就发来 " + method);
        }
        // echo-uri：定义 / 引用 / hover 回的 uri 就是请求里这份文档的 uri（真实服务器都是这样回的）；实现回一个非文件的 jdt:// URI
        boolean echo = "echo-uri".equals(mode) && params.has("textDocument") && params.get("textDocument").isJsonObject();
        String own = echo ? params.getAsJsonObject("textDocument").get("uri").getAsString() : null;
        if ("textDocument/definition".equals(method)) {
            if ("null".equals(mode)) return response(frame, JsonNull.INSTANCE);
            return response(frame, locations(own == null ? "file:///mock/definition-target.py" : own));
        }
        if ("textDocument/implementation".equals(method)) {
            if (echo) return response(frame, locations("jdt://contents/某库.jar/com/x/Y.class"));   // Java 里类文件的位置就是这种 URI
            return response(frame, locations("file:///mock/implementation-target.py"));
        }
        if ("textDocument/references".equals(method)) return response(frame, locations(own == null ? "file:///mock/reference-target.py" : own));
        if ("textDocument/hover".equals(method)) {
            if ("error-hover".equals(mode)) return fail(frame, -32603, "boom-内部错误");
            JsonObject contents = new JsonObject();
            contents.addProperty("kind", "markdown");
            contents.addProperty("value", "hover 内容：中文");
            JsonObject hover = new JsonObject();
            hover.add("contents", contents);
            hover.add("range", range(1, 4, 1, 6));
            return response(frame, hover);
        }
        if ("textDocument/documentSymbol".equals(method)) {
            JsonObject symbol = new JsonObject();
            symbol.addProperty("name", "Symbol");
            symbol.addProperty("kind", 12);
            symbol.add("range", range(1, 0, 1, 10));
            symbol.add("selectionRange", range(1, 4, 1, 10));
            JsonArray children = new JsonArray();
            symbol.add("children", children);
            JsonArray symbols = new JsonArray();
            symbols.add(symbol);
            return response(frame, symbols);
        }
        if ("workspace/symbol".equals(method)) {
            JsonObject symbol = new JsonObject();
            symbol.addProperty("name", "WsSymbol");
            symbol.addProperty("kind", 12);
            JsonObject location = new JsonObject();
            location.addProperty("uri", "file:///mock/ws-symbol.py");
            location.add("range", range(0, 0, 0, 1));
            symbol.add("location", location);
            JsonArray symbols = new JsonArray();
            symbols.add(symbol);
            return response(frame, symbols);
        }
        if ("textDocument/prepareCallHierarchy".equals(method)) {
            if ("empty-prepare".equals(mode)) return response(frame, JsonNull.INSTANCE);
            JsonArray items = new JsonArray();
            items.add(item("foo", params.getAsJsonObject("textDocument").get("uri").getAsString()));
            return response(frame, items);
        }
        if ("callHierarchy/incomingCalls".equals(method) || "callHierarchy/outgoingCalls".equals(method)) {
            JsonElement element = params.get("item");
            if (element == null || !element.isJsonObject() || !element.getAsJsonObject().has("uri")
                    || !element.getAsJsonObject().has("range") || !element.getAsJsonObject().has("selectionRange"))
                return fail(frame, -32602, "item 必须是 prepareCallHierarchy 给的 CallHierarchyItem 对象，收到的是 " + element);
            JsonObject item = element.getAsJsonObject();
            JsonObject call = new JsonObject();
            call.add(method.endsWith("/incomingCalls") ? "from" : "to",
                    item(method.endsWith("/incomingCalls") ? "caller" : "callee", item.get("uri").getAsString()));
            JsonArray fromRanges = new JsonArray();
            fromRanges.add(item.get("range"));
            call.add("fromRanges", fromRanges);
            JsonArray calls = new JsonArray();
            calls.add(call);
            return response(frame, calls);
        }
        return fail(frame, -32601, "mock 不认识这个方法: " + method);
    }

    private static JsonArray locations(String uri) {
        JsonObject location = new JsonObject();
        location.addProperty("uri", uri);
        location.add("range", range(0, 0, 0, 1));
        JsonArray out = new JsonArray();
        out.add(location);
        return out;
    }

    private static JsonObject item(String name, String uri) {
        JsonObject item = new JsonObject();
        item.addProperty("name", name);
        item.addProperty("kind", 12);
        item.addProperty("uri", uri);
        item.add("range", range(1, 0, 3, 4));
        item.add("selectionRange", range(1, 4, 1, 7));
        return item;
    }

    private static JsonObject range(int startLine, int startCharacter, int endLine, int endCharacter) {
        JsonObject range = new JsonObject();
        range.add("start", position(startLine, startCharacter));
        range.add("end", position(endLine, endCharacter));
        return range;
    }

    private static JsonObject position(int line, int character) {
        JsonObject position = new JsonObject();
        position.addProperty("line", line);
        position.addProperty("character", character);
        return position;
    }

    private static JsonObject response(JsonObject request, JsonElement result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", request.get("id"));
        response.add("result", result);
        return response;
    }

    private static JsonObject fail(JsonObject request, int code, String message) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", request.get("id"));
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        response.add("error", error);
        return response;
    }

    private static void notify(OutputStream out, String method, JsonObject params) throws Exception {
        JsonObject notification = new JsonObject();
        notification.addProperty("jsonrpc", "2.0");
        notification.addProperty("method", method);
        notification.add("params", params);
        send(out, notification);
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

    /** 读一帧。自己写一份，不复用 LspTool.readFrame：两边共用一个读法会一起漏掉同一种错 */
    static JsonObject read(InputStream in) throws Exception {
        int length = -1;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty())
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(line.substring(15).trim());
        if (line == null) return null;         // 流结束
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
