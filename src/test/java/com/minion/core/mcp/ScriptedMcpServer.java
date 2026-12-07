package com.minion.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Set;

/**
 * 测试用的“剧本”MCP 服务器（stdio，JSON Lines）。启动参数是一个逗号分隔的剧本名，按它模拟各种状况：
 * <ul>
 *   <li>{@code die}：tools/call die 回一句就退出（退出码 3）——子进程崩溃</li>
 *   <li>{@code hang}：不回 ping——子进程挂死</li>
 *   <li>{@code push}：tools/call refresh 发 notifications/tools/list_changed，之后清单里多一个 late_tool</li>
 *   <li>{@code askroots}：握手后向客户端发 roots/list 请求，记下答案与之后收到的 list_changed 次数</li>
 *   <li>{@code elicit}：tools/call ask / ask_complex 发 elicitation/create 请求，把客户端的答复原样带回</li>
 *   <li>{@code child}：tools/call ping_child 起一个 ping 孙进程并回它的进程号</li>
 *   <li>{@code legacy}：握手只认 2024-11-05；{@code strict}：别的新版本一律回错（逼客户端往下协商）</li>
 * </ul>
 * 第二个参数给了的话，每次握手往那个文件追加一行“进程号 请求的协议版本”——用来数握了几次手、
 * 前几次失败的子进程有没有被回收。工具 caps 回客户端在 initialize 里声明的能力，pid 回自己的进程号。
 */
public class ScriptedMcpServer {

    private static final int ROOTS_ID = 9001;
    private static final int ELICIT_ID = 9100;

    private final Set<String> modes = new HashSet<String>();
    private final Object outLock = new Object();
    private Writer out;
    private volatile boolean pushed;
    private int rootsChanged;
    private String rootsAnswer = "none";
    private String clientCaps = "none";
    private JsonElement waitingCall;

    public static void main(String[] args) throws Exception {
        ScriptedMcpServer server = new ScriptedMcpServer();
        for (String mode : (args.length > 0 ? args[0] : "").split(",")) if (!mode.trim().isEmpty()) server.modes.add(mode.trim());
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        server.out = new OutputStreamWriter(System.out, StandardCharsets.UTF_8);
        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (!line.startsWith("{")) continue;   // 不是 JSON 的行跳过
            JsonObject message;
            try {
                message = (JsonObject) new JsonParser().parse(line);
            } catch (RuntimeException notJson) {
                continue;
            }
            server.handle(message, args.length > 1 ? args[1] : null);
        }
    }

    private void handle(JsonObject message, String logFile) throws Exception {
        if (message.has("method")) {
            String method = message.get("method").getAsString();
            JsonObject params = message.has("params") && message.get("params").isJsonObject()
                    ? message.getAsJsonObject("params") : new JsonObject();
            if ("initialize".equals(method)) {
                String requested = params.has("protocolVersion") ? params.get("protocolVersion").getAsString() : "";
                if (logFile != null)
                    Files.write(Paths.get(logFile), (pid() + " " + requested + "\n").getBytes(StandardCharsets.UTF_8),
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                clientCaps = params.has("capabilities") ? params.get("capabilities").toString() : "{}";
                if (modes.contains("strict") && !"2024-11-05".equals(requested)) {
                    error(message, -32602, "Unsupported protocol version: " + requested);
                    return;
                }
                JsonObject capabilities = new JsonObject();
                capabilities.add("tools", new JsonObject());
                if (modes.contains("askroots")) capabilities.add("roots", new JsonObject());
                if (modes.contains("elicit") && !modes.contains("legacy")) capabilities.add("elicitation", new JsonObject());
                JsonObject result = new JsonObject();
                result.addProperty("protocolVersion",
                        modes.contains("legacy") || modes.contains("strict") ? "2024-11-05" : "2025-06-18");
                result.add("capabilities", capabilities);
                JsonObject info = new JsonObject();
                info.addProperty("name", "scripted");
                info.addProperty("version", "1.0");
                result.add("serverInfo", info);
                respond(message, result);
            } else if ("notifications/initialized".equals(method)) {
                if (modes.contains("askroots")) request(ROOTS_ID, "roots/list", new JsonObject());
            } else if ("notifications/roots/list_changed".equals(method)) {
                rootsChanged++;
            } else if ("ping".equals(method)) {
                if (modes.contains("hang")) return;   // 挂死：ping 不回
                respond(message, new JsonObject());
            } else if ("tools/list".equals(method)) {
                respond(message, tools());
            } else if ("tools/call".equals(method)) {
                call(message, params);
            } else if (message.has("id")) {
                error(message, -32601, "method not found: " + method);
            }
            return;
        }
        // 没带 method 但带 id：这是客户端对我们发的请求的答复
        if (message.has("id") && message.get("id").getAsJsonPrimitive().getAsInt() == ROOTS_ID) {
            rootsAnswer = message.has("result") ? message.get("result").toString()
                    : "error:" + message.get("error");
        } else if (message.has("id") && message.get("id").getAsJsonPrimitive().getAsInt() == ELICIT_ID) {
            if (waitingCall == null) return;
            String summary;
            if (message.has("error")) {
                summary = "error=" + message.getAsJsonObject("error").get("message").getAsString();
            } else {
                JsonObject result = message.getAsJsonObject("result");
                summary = "action=" + result.get("action").getAsString()
                        + (result.has("content") ? ";content=" + result.get("content").toString() : "");
            }
            JsonArray content = text(summary);
            JsonObject result = new JsonObject();
            result.add("content", content);
            JsonObject response = new JsonObject();
            response.addProperty("jsonrpc", "2.0");
            response.add("id", waitingCall);
            response.add("result", result);
            send(response.toString());
            waitingCall = null;
        }
    }

    private void call(JsonObject message, JsonObject params) throws Exception {
        String name = params.has("name") ? params.get("name").getAsString() : "";
        if ("die".equals(name)) {
            textResult(message, "dying");
            System.exit(3);
        } else if ("ping_child".equals(name)) {
            Process child = new ProcessBuilder("ping.exe", "-n", "600", "127.0.0.1").start();
            textResult(message, String.valueOf(com.minion.core.tools.ProcessCleanup.pidOf(child)));
        } else if ("refresh".equals(name)) {
            pushed = true;
            JsonObject notification = new JsonObject();
            notification.addProperty("jsonrpc", "2.0");
            notification.addProperty("method", "notifications/tools/list_changed");
            send(notification.toString());
            textResult(message, "refreshed");
        } else if ("roots".equals(name)) {
            textResult(message, "roots=" + rootsAnswer + " changed=" + rootsChanged);
        } else if ("ask".equals(name) || "ask_complex".equals(name)) {
            waitingCall = message.get("id");
            request(ELICIT_ID, "elicitation/create", "ask_complex".equals(name) ? complexSchema() : formSchema());
        } else if ("caps".equals(name)) {
            textResult(message, clientCaps);
        } else if ("pid".equals(name)) {
            textResult(message, pid());
        } else if ("sleep".equals(name)) {
            Thread.sleep(1500);
            textResult(message, "woke");
        } else if ("structured".equals(name)) {
            JsonObject image = new JsonObject();
            image.addProperty("type", "image");
            image.addProperty("mimeType", "image/png");
            image.addProperty("data", "aGVsbG8=");
            JsonArray content = new JsonArray();
            content.add(image);
            content.add(image);
            JsonObject structured = new JsonObject();
            structured.addProperty("ok", true);
            structured.addProperty("count", 2);
            JsonObject result = new JsonObject();
            result.add("content", content);
            result.add("structuredContent", structured);
            respond(message, result);
        } else {
            textResult(message, "echo:" + (params.has("arguments") ? params.get("arguments").toString() : ""));
        }
    }

    private JsonObject formSchema() {
        JsonObject properties = new JsonObject();
        properties.add("count", property("integer", "数量", "要创建几个"));
        JsonObject level = property("string", "级别", null);
        JsonArray choices = new JsonArray();
        choices.add("low");
        choices.add("high");
        level.add("enum", choices);
        properties.add("level", level);
        properties.add("name", property("string", "名称", null));
        properties.add("ok", property("boolean", "是否通知", null));
        properties.add("token", property("string", "访问令牌", null));
        properties.getAsJsonObject("token").addProperty("format", "password");
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("name");
        required.add("count");
        schema.add("required", required);
        JsonObject params = new JsonObject();
        params.addProperty("message", "请填写要创建的东西");
        params.add("requestedSchema", schema);
        return params;
    }

    /** 看不懂的 schema（嵌套对象）：客户端应当 cancel */
    private JsonObject complexSchema() {
        JsonObject nested = new JsonObject();
        nested.addProperty("type", "object");
        nested.add("properties", new JsonObject());
        JsonObject properties = new JsonObject();
        properties.add("profile", nested);
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        JsonObject params = new JsonObject();
        params.addProperty("message", "填一个嵌套对象");
        params.add("requestedSchema", schema);
        return params;
    }

    private static JsonObject property(String type, String title, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("title", title);
        if (description != null) p.addProperty("description", description);
        return p;
    }

    private JsonObject tools() {
        JsonArray tools = new JsonArray();
        for (String name : new String[] {"echo", "caps", "pid", "sleep", "structured", "die", "ping_child", "refresh", "roots", "ask", "ask_complex"}) {
            JsonObject tool = new JsonObject();
            tool.addProperty("name", name);
            tool.addProperty("description", name);
            tool.add("inputSchema", new JsonObject());
            tools.add(tool);
        }
        if (pushed) {
            JsonObject late = new JsonObject();
            late.addProperty("name", "late_tool");
            late.addProperty("description", "推送之后才有的工具");
            late.add("inputSchema", new JsonObject());
            tools.add(late);
        }
        JsonObject result = new JsonObject();
        result.add("tools", tools);
        return result;
    }

    private void textResult(JsonObject call, String text) {
        JsonObject result = new JsonObject();
        result.add("content", text(text));
        respond(call, result);
    }

    private static JsonArray text(String value) {
        JsonObject part = new JsonObject();
        part.addProperty("type", "text");
        part.addProperty("text", value);
        JsonArray content = new JsonArray();
        content.add(part);
        return content;
    }

    private void request(int id, String method, JsonObject params) {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", id);
        request.addProperty("method", method);
        request.add("params", params);
        send(request.toString());
    }

    private void respond(JsonObject request, JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", request.get("id"));
        response.add("result", result);
        send(response.toString());
    }

    private void error(JsonObject request, int code, String message) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", request.get("id"));
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        response.add("error", error);
        send(response.toString());
    }

    private void send(String json) {
        synchronized (outLock) {
            try {
                out.write(json + "\n");
                out.flush();
            } catch (java.io.IOException closed) {
                // 客户端关了
            }
        }
    }

    private static String pid() {
        return ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
    }
}
