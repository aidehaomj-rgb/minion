package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * {@code BrowserAction action=read_all}（2026-12-20 M2 余项）：按 CSS 选择器一次抽列表页 / 卡片页的结构化记录，
 * 每条带字段值和（有快照时）可操作的 ref。只读，不改页面；选择器查找走 {@link BrowserDom#DEEP_JS} 的开放 Shadow DOM 穿透。
 *
 * <p>参数：{@code selector}（行 / 卡片容器，必须是非空字符串）、{@code fields}（非空对象：字段名 →
 * <code>{selector, attr}</code>，attr 支持 text / href / value，默认 text）、{@code limit}（1–200，默认 50）、
 * {@code frameSelector}（可选同源 frame）。缺字段时该字段为空串；字段缺失、空列表、limit 非法、非标量参数都按
 * fail-closed 明确报错（单元素数组也不会被 Gson 静默解包）。</p>
 */
final class BrowserReadAll {
    private BrowserReadAll() { }

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 200;
    static final int MAX_FIELDS = 50;
    static final int FIELD_TEXT_MAX = 1000;
    static final int MAX_SELECTOR_LENGTH = 2000;
    static final Set<String> ATTRS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("text", "href", "value")));
    static final String ACTION_SELECTOR = "a[href],button,[role=button],[role=link],input[type=button],input[type=submit]";

    static final class FieldSpec {
        final String name, selector, attr;
        FieldSpec(String name, String selector, String attr) {
            this.name = name; this.selector = selector; this.attr = attr;
        }
    }

    static final class Parsed {
        final String selector, frame;
        final List<FieldSpec> fields;
        final int limit;
        Parsed(String selector, String frame, List<FieldSpec> fields, int limit) {
            this.selector = selector; this.frame = frame; this.fields = fields; this.limit = limit;
        }
    }

    static void validate(JsonObject args) throws IOException {
        parse(args);
    }

    static Parsed parse(JsonObject args) throws IOException {
        if (args == null) throw new IOException("read_all 需要 selector 与 fields");
        String selector = requiredString(args, "selector", "read_all 需要 selector（列表 / 卡片行的 CSS 选择器）");
        if (selector.length() > MAX_SELECTOR_LENGTH) throw new IOException("selector 太长（最多 " + MAX_SELECTOR_LENGTH + " 个字符）");
        String frame = optionalString(args, "frameSelector", "frameSelector");
        if (frame == null) frame = "";
        if (frame.length() > MAX_SELECTOR_LENGTH) throw new IOException("frameSelector 太长（最多 " + MAX_SELECTOR_LENGTH + " 个字符）");
        JsonElement rawFields = args.get("fields");
        if (rawFields == null || rawFields.isJsonNull()) throw new IOException("read_all 需要 fields（字段名 → {selector, attr} 的非空对象）");
        if (!rawFields.isJsonObject()) throw new IOException("read_all 的 fields 必须是对象（不能是数组、字符串或数字）");
        JsonObject fieldsObject = rawFields.getAsJsonObject();
        if (fieldsObject.size() == 0) throw new IOException("read_all 的 fields 不能为空：至少给一个 字段名 → {selector, attr}");
        if (fieldsObject.size() > MAX_FIELDS) throw new IOException("read_all 的 fields 最多 " + MAX_FIELDS + " 个字段");
        List<FieldSpec> specs = new ArrayList<FieldSpec>();
        for (Map.Entry<String, JsonElement> entry : fieldsObject.entrySet()) {
            String name = entry.getKey();
            if (name == null || name.trim().isEmpty()) throw new IOException("read_all 的 fields 字段名不能为空");
            if (name.length() > 80) throw new IOException("read_all 的字段名太长（最多 80 个字符）");
            JsonElement raw = entry.getValue();
            if (raw == null || !raw.isJsonObject())
                throw new IOException("fields." + name + " 必须是对象 {selector, attr}（不能是数组、字符串或数字）");
            JsonObject spec = raw.getAsJsonObject();
            for (String key : spec.keySet())
                if (!"selector".equals(key) && !"attr".equals(key))
                    throw new IOException("fields." + name + " 只支持 selector 与 attr（不认识 " + key + "）");
            String fieldSelector = requiredStringIn(spec, "selector",
                    "fields." + name + ".selector 必须是非空字符串（不能是数组或对象）",
                    "fields." + name + " 缺少 selector");
            if (fieldSelector.length() > MAX_SELECTOR_LENGTH)
                throw new IOException("fields." + name + ".selector 太长（最多 " + MAX_SELECTOR_LENGTH + " 个字符）");
            String attr = optionalStringIn(spec, "attr",
                    "fields." + name + ".attr 必须是字符串（不能是数组、对象、数字或布尔）");
            if (attr == null || attr.trim().isEmpty()) attr = "text";
            attr = attr.trim().toLowerCase(Locale.ROOT);
            if (!ATTRS.contains(attr))
                throw new IOException("fields." + name + ".attr 只能是 text / href / value（默认 text），现在是「" + attr + "」");
            specs.add(new FieldSpec(name.trim(), fieldSelector, attr));
        }
        int limit;
        try {
            limit = BrowserContentExtraction.integerInRange(args, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        } catch (IOException badLimit) {
            throw new IOException("limit 必须是 1–" + MAX_LIMIT + " 的整数（默认 " + DEFAULT_LIMIT + "）");
        }
        return new Parsed(selector, frame, specs, limit);
    }

    private static String requiredString(JsonObject args, String key, String missing) throws IOException {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) throw new IOException(missing);
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IOException(key + " 必须是非空字符串（不能是数组、对象、数字或布尔）");
        String text = value.getAsString().trim();
        if (text.isEmpty()) throw new IOException(missing);
        return text;
    }

    private static String requiredStringIn(JsonObject args, String key, String typeError, String missing) throws IOException {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) throw new IOException(missing);
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IOException(typeError);
        String text = value.getAsString().trim();
        if (text.isEmpty()) throw new IOException(missing);
        return text;
    }

    private static String optionalString(JsonObject args, String key, String label) throws IOException {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return null;
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IOException(label + " 必须是字符串（不能是数组、对象、数字或布尔）");
        return value.getAsString();
    }

    private static String optionalStringIn(JsonObject args, String key, String typeError) throws IOException {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return null;
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IOException(typeError);
        return value.getAsString();
    }

    static String script(Parsed parsed, boolean withRefs) {
        JsonObject cfg = new JsonObject();
        cfg.addProperty("selector", parsed.selector);
        cfg.addProperty("limit", parsed.limit);
        cfg.addProperty("fieldMax", FIELD_TEXT_MAX);
        cfg.addProperty("withRefs", withRefs);
        JsonArray fields = new JsonArray();
        for (FieldSpec spec : parsed.fields) {
            JsonObject one = new JsonObject();
            one.addProperty("name", spec.name);
            one.addProperty("selector", spec.selector);
            one.addProperty("attr", spec.attr);
            fields.add(one);
        }
        cfg.add("fields", fields);
        return "(function(){" + BrowserReliability.documentScript(parsed.frame)
                + "var cfg=" + new Gson().toJson(cfg) + ";"
                + "var rows=deepQueryAll(d,cfg.selector);var matched=rows.length;var use=rows.slice(0,cfg.limit);"
                + "var records=[],rowEls=[],actionEls=[];var ACTION=" + BrowserReliability.js(ACTION_SELECTOR) + ";"
                + "for(var i=0;i<use.length;i++){var row=use[i],rec={};"
                + "for(var f=0;f<cfg.fields.length;f++){var spec=cfg.fields[f];"
                + "var els=deepQueryAll(row,spec.selector);var el=els.length?els[0]:null;var val='';"
                + "if(el){if(spec.attr==='href'){val=String(el.href||el.getAttribute('href')||'');}"
                + "else if(spec.attr==='value'){var tag=String(el.tagName||'').toUpperCase();var ty=String(el.type||(el.getAttribute?el.getAttribute('type')||'':'')).toLowerCase();"
                + "val=(tag==='INPUT'&&ty==='password')?(el.value?'***':''):(el.value!==undefined&&el.value!==null?String(el.value):String(el.getAttribute('value')||''));}"
                + "else{var raw=el.innerText!==undefined?el.innerText:el.textContent;if(raw===undefined||raw===null)raw=deepText(el);"
                + "val=String(raw).replace(/[\\s\\u00a0]+/g,' ').trim();}}"
                + "rec[spec.name]=String(val).slice(0,cfg.fieldMax);}"
                + "records.push(rec);"
                + "if(cfg.withRefs){rowEls.push(row);var act=deepQuery(row,ACTION);actionEls.push(act||null);}}"
                + "var title=d.title||'',url=d.location&&d.location.href?d.location.href:'';"
                + "if(cfg.withRefs)return {records:records,matched:matched,truncated:matched>cfg.limit,title:title,url:url,rows:rowEls,actions:actionEls};"
                + "return {records:records,matched:matched,truncated:matched>cfg.limit,title:title,url:url};})()";
    }

    static JsonObject readAll(BrowserSession session, JsonObject args) throws IOException {
        Parsed parsed = parse(args);
        AccessibilitySnapshot snapshot = session.enterContext("").snapshot;
        boolean tryRefs = parsed.frame.isEmpty() && snapshot != null;
        JsonObject meta;
        String refMode = "";
        long snapshotVersion = -1;
        JsonArray records;
        int attached = 0;
        String refNote = "";
        if (tryRefs) {
            String group = "minion-readall-" + UUID.randomUUID();
            try {
                JsonObject evaluated = session.evaluateScript(script(parsed, true), group, false);
                String objectId = BrowserReliability.text(evaluated, "objectId");
                if (objectId.isEmpty()) throw new IOException("read_all 页面脚本没有返回结果句柄");
                JsonObject metaResult = session.callOnResult(objectId, group,
                        "function(){return {records:this.records,matched:this.matched,truncated:this.truncated,title:this.title,url:this.url};}",
                        true);
                meta = valueObject(metaResult);
                JsonArray copy = meta.has("records") && meta.get("records").isJsonArray()
                        ? meta.getAsJsonArray("records").deepCopy() : new JsonArray();
                String metaUrl = BrowserReliability.text(meta, "url");
                // 严格 fail-closed：metaUrl / 快照 URL 任一为空都不挂 ref，避免空地址被当成同一页基线
                boolean sameUrl = !metaUrl.isEmpty() && !snapshot.url().isEmpty() && metaUrl.equals(snapshot.url());
                if (!sameUrl) {
                    refNote = "快照的页面地址和当前页面不一致，记录没有附带 ref；请重新 ax_snapshot 后再按 ref 操作";
                } else {
                    try {
                        Map<Integer, String> refsByBackend = refsByBackend(snapshot);
                        List<String> rowHandles = handles(session, session.callOnResult(objectId, group,
                                "function(){return this.rows;}", false), group, copy.size());
                        List<String> actionHandles = handles(session, session.callOnResult(objectId, group,
                                "function(){return this.actions;}", false), group, copy.size());
                        for (int i = 0; i < copy.size(); i++) {
                            if (!copy.get(i).isJsonObject()) continue;
                            JsonObject record = copy.get(i).getAsJsonObject();
                            String ref = refForHandle(session, actionHandles, i, group, refsByBackend);
                            if (ref.isEmpty()) ref = refForHandle(session, rowHandles, i, group, refsByBackend);
                            if (!ref.isEmpty()) { record.addProperty("ref", ref); attached++; }
                        }
                    } catch (IOException | RuntimeException refFailure) {
                        refNote = "记录没有附带 ref（匹配快照引用时失败：" + safeMessage(refFailure) + "）；请重新 ax_snapshot 后按 ref 操作";
                    }
                }
                records = copy;
                // 注意：下面统一拼结果，attached / refNote 已经算好
                snapshotVersion = snapshot.version();
                refMode = "attempt";
            } finally {
                session.releaseScriptGroup(group);
            }
        } else {
            meta = BrowserReliability.object(session.inspect(script(parsed, false)));
            records = meta.has("records") && meta.get("records").isJsonArray()
                    ? meta.getAsJsonArray("records").deepCopy() : new JsonArray();
            refMode = snapshot == null ? "no_snapshot" : "frame";
        }
        int matched = integer(meta, "matched", records.size());
        int limit = parsed.limit;
        boolean truncated = BrowserReliability.bool(meta, "truncated") || matched > records.size();
        String title = BrowserReliability.text(meta, "title");
        String url = BrowserReliability.text(meta, "url");
        JsonObject out = new JsonObject();
        out.addProperty("status", "ok");
        out.addProperty("kind", "read_all");
        out.addProperty("selector", parsed.selector);
        out.addProperty("limit", limit);
        out.addProperty("count", records.size());
        out.addProperty("matched", matched);
        out.addProperty("truncated", truncated);
        out.addProperty("title", title);
        out.addProperty("url", url);
        if ("attempt".equals(refMode)) {
            if (attached > 0) {
                out.addProperty("refsAttached", true);
                out.addProperty("snapshotVersion", "ax-" + snapshotVersion);
                if (attached < records.size()) out.addProperty("recordsWithoutRef", records.size() - attached);
            } else {
                out.addProperty("refsAttached", false);
                if (refNote.isEmpty())
                    refNote = "记录没有匹配到当前快照的 ref（列表行可能不是语义节点）；要点击某一条请重新 ax_snapshot 后按 ref 操作";
            }
        } else {
            out.addProperty("refsAttached", false);
            refNote = "no_snapshot".equals(refMode)
                    ? "记录没有附带 ref：当前没有 AX 快照；要操作某条记录请先 ax_snapshot，再按行里的链接 / 按钮取 ref"
                    : "记录没有附带 ref（用了 frameSelector）；要操作请先在目标 frame 取快照或按选择器操作";
        }
        out.add("records", records);
        if (records.size() == 0) out.addProperty("hint", "selector 没有匹配到任何记录（空列表）");
        else if (truncated) {
            String extra = matched > limit ? "（匹配 " + matched + " 条，按 limit=" + limit + " 只返回前 " + records.size() + " 条）" : "";
            out.addProperty("hint", (refNote.isEmpty() ? "" : refNote + "；") + "结果已截断" + extra + (refNote.isEmpty() ? "；要更多请调大 limit（最多 " + MAX_LIMIT + "）" : ""));
        } else if (!refNote.isEmpty()) {
            out.addProperty("hint", refNote);
        }
        return out;
    }

    private static JsonObject valueObject(JsonObject result) throws IOException {
        if (result != null && result.has("value")) {
            JsonElement value = result.get("value");
            if (value.isJsonObject()) return value.getAsJsonObject();
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString())
                return BrowserReliability.object(value);
        }
        if (result != null && result.has("records")) return result;
        throw new IOException("read_all 页面脚本没有返回记录对象");
    }

    private static Map<Integer, String> refsByBackend(AccessibilitySnapshot snapshot) {
        Map<Integer, String> out = new HashMap<Integer, String>();
        if (snapshot == null) return out;
        for (AccessibilitySnapshot.Ref ref : snapshot.refs()) {
            if (!ref.frameRef.isEmpty()) continue;
            if (ref.backendNodeId != null && ref.backendNodeId > 0 && !out.containsKey(ref.backendNodeId))
                out.put(ref.backendNodeId, ref.ref);
        }
        return out;
    }

    private static List<String> handles(BrowserSession session, JsonObject arrayResult, String group, int expected) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < expected; i++) out.add("");
        if (arrayResult == null) return out;
        String arrayId = BrowserReliability.text(arrayResult, "objectId");
        if (arrayId.isEmpty()) return out;
        try {
            JsonObject listed = session.objectProperties(arrayId, group);
            JsonArray entries = listed.has("result") && listed.get("result").isJsonArray()
                    ? listed.getAsJsonArray("result") : new JsonArray();
            TreeMap<Integer, String> byIndex = new TreeMap<Integer, String>();
            for (JsonElement raw : entries) {
                if (raw == null || !raw.isJsonObject()) continue;
                JsonObject entry = raw.getAsJsonObject();
                int index;
                try { index = Integer.parseInt(BrowserReliability.text(entry, "name")); }
                catch (RuntimeException notIndex) { continue; }
                if (index < 0 || index >= expected) continue;
                String objectId = "";
                if (entry.has("value") && entry.get("value").isJsonObject()) {
                    JsonObject value = entry.getAsJsonObject("value");
                    objectId = BrowserReliability.text(value, "objectId");
                }
                byIndex.put(index, objectId);
            }
            for (Map.Entry<Integer, String> e : byIndex.entrySet()) out.set(e.getKey(), e.getValue());
        } catch (IOException | RuntimeException ignored) {
            // 取不到句柄不耽误记录本身：ref 留空
        }
        return out;
    }

    private static String refForHandle(BrowserSession session, List<String> handles, int index, String group,
                                       Map<Integer, String> refsByBackend) {
        if (handles == null || index < 0 || index >= handles.size()) return "";
        String objectId = handles.get(index);
        if (objectId == null || objectId.isEmpty()) return "";
        try {
            int backend = session.backendNodeIdOfObject(objectId, group);
            if (backend <= 0) return "";
            String ref = refsByBackend.get(backend);
            return ref == null ? "" : ref;
        } catch (IOException | RuntimeException gone) {
            return "";
        }
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    private static int integer(JsonObject o, String key, int fallback) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) return fallback;
        try { return o.get(key).getAsInt(); } catch (RuntimeException bad) { return fallback; }
    }
}
