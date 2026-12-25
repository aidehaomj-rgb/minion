package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * B 组测试共用的假浏览器（2026-12-25 对标优化）：MockWebServer 上的浏览器级调试端点，走的是扁平连接那一路。
 * 几个页签各有自己的地址；探测 / 等待类的脚本按测试写的回。只借 CDP 的形状，不冒充 Chrome。
 */
final class GroupBFakeBrowser extends WebSocketListener {
    static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
    /** targetId → 地址（按插入顺序；第一个是会话默认的页签） */
    final Map<String, String> pages = new LinkedHashMap<String, String>();
    /** 等待文字的探测里要「找得到」的那句话；别的文字一律没找到 */
    volatile String presentText = "";
    /** new_tab 建出来的页签叫什么；空串 = 这个假浏览器不答 targetId */
    volatile String createdTarget = "";
    volatile WebSocket socket;

    GroupBFakeBrowser page(String id, String url) { pages.put(id, url); return this; }

    /** 记下的命令清零（连接那几条不算在后面的断言里） */
    void forgetCommands() { commands.clear(); }

    int count(String method) {
        int n = 0;
        synchronized (commands) { for (Cmd c : commands) if (method.equals(c.method)) n++; }
        return n;
    }

    /** Runtime.evaluate 的脚本里带这段文字的次数 */
    int evaluationsContaining(String fragment) {
        int n = 0;
        synchronized (commands) {
            for (Cmd c : commands)
                if ("Runtime.evaluate".equals(c.method) && c.params.has("expression")
                        && c.params.get("expression").getAsString().contains(fragment)) n++;
        }
        return n;
    }

    @Override public void onOpen(WebSocket ws, Response response) { socket = ws; }

    @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

    @Override public void onMessage(WebSocket ws, String text) {
        JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
        String method = msg.get("method").getAsString();
        String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
        JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        commands.add(new Cmd(sessionId, method, params));
        JsonObject resp = new JsonObject();
        resp.addProperty("id", msg.get("id").getAsInt());
        if (!sessionId.isEmpty()) resp.addProperty("sessionId", sessionId);
        resp.add("result", answer(sessionId, method, params));
        ws.send(resp.toString());
    }

    /** 这个页签会话对应的页签地址；浏览器级命令（没有 sessionId）按默认页签算 */
    private String url(String sessionId) {
        String id = sessionId.startsWith("S-") ? sessionId.substring(2) : pages.keySet().iterator().next();
        String url = pages.get(id);
        return url == null ? "about:blank" : url;
    }

    private JsonObject answer(String sessionId, String method, JsonObject params) {
        JsonObject r = new JsonObject();
        String url = url(sessionId);
        if ("Target.getTargets".equals(method)) {
            JsonArray infos = new JsonArray();
            for (Map.Entry<String, String> page : pages.entrySet()) {
                JsonObject o = new JsonObject();
                o.addProperty("targetId", page.getKey());
                o.addProperty("type", "page");
                o.addProperty("url", page.getValue());
                infos.add(o);
            }
            r.add("targetInfos", infos);
        } else if ("Target.attachToTarget".equals(method)) {
            r.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
        } else if ("Target.createTarget".equals(method)) {
            if (!createdTarget.isEmpty()) r.addProperty("targetId", createdTarget);
        } else if ("Target.closeTarget".equals(method)) {
            r.addProperty("success", true);
        } else if ("Page.navigate".equals(method)) {
            r.addProperty("frameId", "F-" + sessionId);
        } else if ("Page.getFrameTree".equals(method)) {
            JsonObject frame = new JsonObject();
            frame.addProperty("id", "F-" + sessionId);
            frame.addProperty("url", url);
            JsonObject tree = new JsonObject();
            tree.add("frame", frame);
            r.add("frameTree", tree);
        } else if ("Runtime.evaluate".equals(method)) {
            String expression = params.has("expression") ? params.get("expression").getAsString() : "";
            JsonObject result = new JsonObject();
            if (expression.contains("kind:'wait_text'")) {
                // 等文字的探测：脚本正文 / 动作脚本里也有 location.href，先认它
                JsonObject scene = new JsonObject();
                scene.addProperty("kind", "wait_text");
                scene.addProperty("found", !presentText.isEmpty() && expression.contains("\"" + presentText + "\""));
                scene.addProperty("url", url);
                scene.addProperty("title", "t");
                scene.addProperty("pageVersion", "pv-1");
                scene.addProperty("authRequired", false);
                scene.addProperty("readyState", "complete");
                result.add("value", scene);
            } else if (expression.contains("kind:'wait_url'")) {
                JsonObject scene = new JsonObject();
                scene.addProperty("kind", "wait_url");
                scene.addProperty("url", url);
                scene.addProperty("title", "t");
                scene.addProperty("pageVersion", "pv-1");
                scene.addProperty("authRequired", false);
                scene.addProperty("readyState", "complete");
                result.add("value", scene);
            } else if (expression.contains("return info;")) {
                // 探测脚本里也有 location.href（version() 用它拼版本），所以先认探针
                JsonObject scene = new JsonObject();
                scene.addProperty("pageVersion", "pv-1");
                scene.addProperty("title", "t");
                scene.addProperty("url", url);
                scene.addProperty("visible", true);
                scene.addProperty("interactive", true);
                scene.addProperty("matches", 1);
                scene.addProperty("disabled", false);
                scene.addProperty("authRequired", false);
                scene.addProperty("text", "anchor");
                result.add("value", scene);
            } else if (expression.contains("document.readyState")) result.addProperty("value", "complete");
            else if (expression.contains("location.href")) result.addProperty("value", url);
            else result.addProperty("value", true);
            r.add("result", result);
        } else if ("Accessibility.getFullAXTree".equals(method)) {
            JsonObject node = new JsonObject();
            node.addProperty("nodeId", "n1");
            node.addProperty("ignored", false);
            JsonObject role = new JsonObject(); role.addProperty("value", "button"); node.add("role", role);
            JsonObject name = new JsonObject(); name.addProperty("value", "提交"); node.add("name", name);
            node.addProperty("backendDOMNodeId", 21);
            JsonArray nodes = new JsonArray(); nodes.add(node);
            r = new JsonObject();
            r.add("nodes", nodes);
        } else if ("Page.getLayoutMetrics".equals(method)) {
            JsonObject viewport = new JsonObject();
            viewport.addProperty("clientWidth", 1280);
            viewport.addProperty("clientHeight", 720);
            r.add("cssLayoutViewport", viewport);
        } else if ("DOM.resolveNode".equals(method)) {
            JsonObject object = new JsonObject();
            object.addProperty("objectId", "obj-" + (params.has("backendNodeId") ? params.get("backendNodeId").getAsInt() : 0));
            r.add("object", object);
        } else if ("Runtime.callFunctionOn".equals(method)) {
            String fn = params.has("functionDeclaration") ? params.get("functionDeclaration").getAsString() : "";
            JsonObject value = new JsonObject();
            value.addProperty("executed", true);
            if (fn.startsWith("function(){return {version:")) value.addProperty("version", "v1");
            else if (fn.contains("docVersion:(")) value.addProperty("docVersion", "v1");
            JsonObject result = new JsonObject();
            result.add("value", value);
            r.add("result", result);
        }
        return r;
    }
}
