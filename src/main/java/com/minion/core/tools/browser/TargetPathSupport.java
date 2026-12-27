package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P1-3 跨 iframe / 开放 Shadow DOM 的 TargetPath 与显式失败码工具。
 * 只用开放 shadow（deepQueryAll 穿透规则不变），绝不向封闭 shadowRoot 注入穿透脚本。
 */
public final class TargetPathSupport {
    private static final Gson GSON = new Gson();
    private static final Pattern MATCHES_RE = Pattern.compile("\"matches\"\\s*:\\s*(\\d+)");

    private TargetPathSupport() { }

    public static JsonArray frameChain(String frameSelector) {
        JsonArray arr = new JsonArray();
        if (frameSelector == null || frameSelector.trim().isEmpty()) return arr;
        String[] parts = frameSelector.trim().split("\\s*>>\\s*", -1);
        for (String p : parts) if (p != null && !p.trim().isEmpty()) arr.add(p.trim());
        return arr;
    }

    /** 页面内 ES5 脚本：经 documentScript 选到目标 frame 文档后，用 deepQueryAll 查 selector 并从命中元素沿 getRootNode 收集开放 shadow host。 */
    public static String targetPathScript(String frameSelector, String selector) {
        String frame = frameSelector == null ? "" : frameSelector.trim();
        String sel = selector == null ? "" : selector;
        return "(function(){" + BrowserReliability.documentScript(frame)
                + "var nodes=" + (sel.isEmpty() ? "[d.documentElement]" : "deepQueryAll(d," + GSON.toJson(sel) + ")")
                + ";var el=nodes.length>0?nodes[0]:null;var chain=[];"
                + "if(el){var guard=0;while(el&&guard++<50){var r=null;try{if(typeof el.getRootNode==='function')r=el.getRootNode();}catch(x){}"
                + "if(r&&r.nodeType===11&&r.host){var h=r.host;var label=h.tagName?String(h.tagName).toLowerCase():'node';"
                + "if(h.id)label=label+'#'+String(h.id);chain.unshift(label);el=h;}else break;}}"
                + "return {matches:nodes.length,openShadowChain:chain};})()";
    }

    /** 构造 targetPath 子对象；页面脚本不可达时 openShadowChain 保守给空数组，不抛异常。 */
    public static JsonObject probeTargetPath(BrowserSession session, String frameSelector, String selector, String ref) {
        JsonObject tp = new JsonObject();
        tp.add("frameChain", frameChain(frameSelector));
        JsonArray chain = new JsonArray();
        int matches = -1;
        String sel = selector == null ? "" : selector.trim();
        if (sel.isEmpty()) {
            tp.add("openShadowChain", chain);
            tp.addProperty("targetId", session != null ? session.currentTabId() : "");
            tp.addProperty("observationEpoch", session != null ? session.observationEpoch() : 0L);
            if (ref != null && !ref.trim().isEmpty()) tp.addProperty("ref", ref.trim());
            tp.addProperty("matches", 0);
            return tp;
        }
        if (session != null && !sel.isEmpty()) {
            try {
                String raw = session.inspect(targetPathScript(frameSelector, sel));
                if (raw != null && raw.trim().startsWith("{")) {
                    JsonObject p = JsonParser.parseString(raw.trim()).getAsJsonObject();
                    if (p.has("openShadowChain") && p.get("openShadowChain").isJsonArray()) chain = p.getAsJsonArray("openShadowChain");
                    if (p.has("matches")) matches = p.get("matches").getAsInt();
                }
            } catch (Exception ignored) { /* 探测失败只留空链，不影响原回执 */ }
        }
        tp.add("openShadowChain", chain);
        tp.addProperty("targetId", session != null ? session.currentTabId() : "");
        tp.addProperty("observationEpoch", session != null ? session.observationEpoch() : 0L);
        if (ref != null && !ref.trim().isEmpty()) tp.addProperty("ref", ref.trim());
        if (matches >= 0) tp.addProperty("matches", matches);
        return tp;
    }

    /**
     * 失败原因 → 机器可读 errorCode：crossOriginFrame / stale / ambiguousTarget / not_found；非定位类失败返回空串不强行贴码。
     */
    public static String classifyErrorCode(String raw, JsonObject json) {
        String text = raw == null ? "" : raw;
        String lower = text.toLowerCase(java.util.Locale.ROOT);

        Integer embeddedMatches = null;
        Matcher m = MATCHES_RE.matcher(text);
        while (m.find()) embeddedMatches = Integer.valueOf(m.group(1));

        // 1. frameSelector 不可达 / 找不到 frame / 跨域不可访问（优先于泛化未找到/唯一性判断）
        if (text.contains("跨域") || text.contains("frame必须") || text.contains("选择器不是frame")
                || text.contains("frameSelector") && (text.contains("找不到") || text.contains("不存在") || text.contains("不可"))
                || lower.contains("crossoriginframe") || lower.contains("cross-origin")) {
            return "crossOriginFrame";
        }

        // 2. 观察过期 / 版本不符
        if (lower.contains("stale") || text.contains("版本改变") || text.contains("观察已过期") || text.contains("观察过期")
                || (json != null && json.has("status") && json.get("status").isJsonPrimitive()
                    && "stale".equalsIgnoreCase(json.get("status").getAsString()))) {
            return "stale";
        }

        // 3. 多候选歧义
        if (embeddedMatches != null && embeddedMatches.intValue() > 1) return "ambiguousTarget";
        if (lower.contains("ambiguous") || text.contains("多候选") || text.contains("歧义") || text.contains("不唯一")
                || text.contains("必须唯一") || text.contains("匹配到多个")) {
            return "ambiguousTarget";
        }

        // 4. 元素未找到（含封闭 shadow 内不可见节点）
        if (embeddedMatches != null && embeddedMatches.intValue() == 0
                && (text.contains("超时") || text.contains("可见") || text.contains("未找到") || text.contains("wait"))) {
            return "not_found";
        }
        if (lower.contains("not_found") || text.contains("未找到") || text.contains("找不到") || text.contains("不存在")) {
            return "not_found";
        }
        return "";
    }
}
