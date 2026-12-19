package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Compact, bounded projection of a CDP accessibility tree.
 *
 * <p>The snapshot intentionally keeps backend node ids private to the browser layer. Models only
 * see stable short refs such as {@code e1}; resolving a ref also requires the exact snapshot
 * version and page version used when the snapshot was produced.</p>
 */
public final class AccessibilitySnapshot {

    public static final int MAX_REFS = 400;
    /**
     * 日期 / 时间输入框自己的角色（内网浏览器方案 BR5，2026-12-15）。Chrome 159 报的是 Date；别的版本 / 类型的写法一并收着，
     * 对不上也只是这个节点没有引用（里面的数字框照样有）。都按小写比对。
     */
    private static final Set<String> DATE_ROLES = new HashSet<String>(Arrays.asList(
            "date", "datetime", "datetimelocal", "time", "month", "week",
            "inputtime", "inputdate", "inputdatetime", "inputmonth", "inputweek"));
    private static final Set<String> INTERACTIVE = new HashSet<String>(Arrays.asList(
            "button", "link", "textbox", "searchbox", "combobox", "checkbox", "radio",
            "tab", "menuitem", "switch", "slider", "spinbutton", "option", "listbox"));
    private static final Set<String> SEMANTIC = new HashSet<String>(Arrays.asList(
            "button", "link", "textbox", "searchbox", "combobox", "checkbox", "radio",
            "tab", "menuitem", "row", "heading", "table", "grid", "switch", "slider",
            "spinbutton", "option", "listbox"));
    static {
        INTERACTIVE.addAll(DATE_ROLES);
        SEMANTIC.addAll(DATE_ROLES);
    }

    private final long version;
    private final String pageVersion;
    private final String title;
    private final String url;
    private final List<Ref> refs;
    private final Map<String, Ref> byRef;
    private final String text;
    private final boolean truncated;
    /** 子 frame 个数（不含主框架） */
    private final int frameCount;
    /** 有 frame 拿不到布局边界：这些引用不标 in-viewport，不是截断 */
    private final boolean noLayout;

    private AccessibilitySnapshot(long version, String pageVersion, String title, String url,
                                  List<Ref> refs, String text, boolean truncated, int frames, boolean noLayout) {
        this.version = version;
        this.pageVersion = clean(pageVersion);
        this.title = clean(title);
        this.url = clean(url);
        this.refs = Collections.unmodifiableList(new ArrayList<Ref>(refs));
        Map<String, Ref> map = new LinkedHashMap<String, Ref>();
        for (Ref ref : refs) map.put(ref.ref, ref);
        this.byRef = Collections.unmodifiableMap(map);
        this.text = text;
        this.truncated = truncated;
        this.frameCount = frames;
        this.noLayout = noLayout;
    }

    public long version() { return version; }
    public String pageVersion() { return pageVersion; }
    public String text() { return text; }
    public List<Ref> refs() { return refs; }
    /** 子 frame 个数（不含主框架） */
    public int frameCount() { return frameCount; }
    /** 某个 frame 里的引用（frameRef 如 f1；传 "" 取主框架的） */
    public List<Ref> refsOf(String frameRef) {
        List<Ref> out = new ArrayList<Ref>();
        for (Ref ref : refs) if (ref.frameRef.equals(frameRef)) out.add(ref);
        return out;
    }

    /** 接受 e3、@e3、f1:e12、@f1:e12。 */
    public Ref resolve(String rawRef) {
        String ref = normalizeRef(rawRef);
        return ref.isEmpty() ? null : byRef.get(ref);
    }

    public JsonObject toJson() {
        JsonObject out = new JsonObject();
        out.addProperty("status", "ok");
        out.addProperty("snapshotVersion", "ax-" + version);
        out.addProperty("pageVersion", pageVersion);
        out.addProperty("title", title);
        out.addProperty("url", url);
        out.addProperty("count", refs.size());
        out.addProperty("frames", frameCount);
        out.addProperty("truncated", truncated);
        if (noLayout) out.addProperty("inViewportUnavailable", true);
        out.addProperty("scope", "semantic_ax_nodes_visible_to_chrome; refs_expire_on_new_snapshot_or_navigation");
        out.addProperty("refUsage", frameCount > 0 ? "子 frame 的引用带 frame 前缀（如 @f1:e12），click/type/select/hover/upload 均按 ref 所在 frame 解析" : "");
        out.addProperty("tree", text);
        return out;
    }

    /** 单帧（顶层）快照；跨 iframe 用 {@link #from(List, int, int, long, String, String, String)}。 */
    public static AccessibilitySnapshot from(JsonObject tree, JsonObject domSnapshot,
                                             int viewportWidth, int viewportHeight,
                                             long version, String pageVersion,
                                             String title, String url) {
        return from(Collections.singletonList(new Frame("", null, "", url, tree, domSnapshot)),
                viewportWidth, viewportHeight, version, pageVersion, title, url);
    }

    /**
     * 一个 frame 的 AX 树。列表第一个是主框架（引用仍是 e1..eN），其余依次编号 f1、f2…，引用写成 f1:e12。
     * sessionId 为 null 表示与主框架同会话（进程内 iframe）；跨进程 iframe（OOPIF）用它自己的 CDP 会话。
     */
    public static final class Frame {
        public final String frameId;
        public final String sessionId;
        public final String parentId;
        public final String url;
        public final JsonObject tree;
        public final JsonObject domSnapshot;
        /** 布局边界不可用（跨进程 iframe 的会话不支持 DOMSnapshot）时为 true，不算截断 */
        public final boolean noLayout;
        /**
         * 是不是它所在会话的根文档（页签的主框架、跨进程 iframe 自己的根）。跨进程 iframe 里面再嵌的进程内 iframe
         * 跟它共用会话但不是根：取 AX 树、进文档探测都要指明 frame，否则落到那个会话根文档上。
         */
        public final boolean sessionRoot;

        public Frame(String frameId, String sessionId, String parentId, String url,
                     JsonObject tree, JsonObject domSnapshot) {
            this(frameId, sessionId, parentId, url, tree, domSnapshot, domSnapshot == null);
        }

        public Frame(String frameId, String sessionId, String parentId, String url,
                     JsonObject tree, JsonObject domSnapshot, boolean noLayout) {
            this(frameId, sessionId, parentId, url, tree, domSnapshot, noLayout, sessionId != null);
        }

        public Frame(String frameId, String sessionId, String parentId, String url,
                     JsonObject tree, JsonObject domSnapshot, boolean noLayout, boolean sessionRoot) {
            this.frameId = frameId == null ? "" : frameId;
            this.sessionId = sessionId;
            this.parentId = parentId == null ? "" : parentId;
            this.url = url == null ? "" : url;
            this.tree = tree == null ? new JsonObject() : tree;
            this.domSnapshot = domSnapshot;
            this.noLayout = noLayout;
            this.sessionRoot = sessionRoot;
        }
    }

    /** 跨 iframe 的整体快照：引用全页连续编号（e1、e2…，子 frame 里带 f 前缀），总数仍受 MAX_REFS 约束。 */
    public static AccessibilitySnapshot from(List<Frame> frames, int viewportWidth, int viewportHeight,
                                             long version, String pageVersion, String title, String url) {
        List<Ref> refs = new ArrayList<Ref>();
        boolean truncated = false, noLayout = false;
        int next = 1, index = 0;
        for (; index < frames.size(); index++) {
            if (refs.size() >= MAX_REFS) { truncated = true; break; }
            Frame frame = frames.get(index);
            String label = index == 0 ? "" : "f" + index;
            if (frame.noLayout) noLayout = true;
            Map<Integer, Rect> rects = parseRects(frame.domSnapshot);
            Map<String, JsonObject> byNodeId = new LinkedHashMap<String, JsonObject>();
            Map<String, String> parent = new HashMap<String, String>();
            JsonArray nodes = frame.tree.has("nodes") && frame.tree.get("nodes").isJsonArray()
                    ? frame.tree.getAsJsonArray("nodes") : new JsonArray();
            for (JsonElement raw : nodes) {
                if (raw == null || !raw.isJsonObject()) continue;
                JsonObject node = raw.getAsJsonObject();
                String id = string(node, "nodeId");
                if (id.isEmpty()) continue;
                byNodeId.put(id, node);
                if (node.has("childIds") && node.get("childIds").isJsonArray())
                    for (JsonElement child : node.getAsJsonArray("childIds")) {
                        String childId = primitive(child);
                        if (!childId.isEmpty()) parent.put(childId, id);
                    }
            }
            Set<String> includedNodeIds = new HashSet<String>();
            Map<String, String> refsByNode = new HashMap<String, String>();
            for (JsonObject node : byNodeId.values()) {
                if (bool(node, "ignored", false)) continue;
                String role = valueObject(node, "role");
                String roleKey = role == null ? "" : role.toLowerCase(Locale.ROOT);
                if (!SEMANTIC.contains(roleKey)) continue;
                String name = clip(stringObject(node, "name"), 180);
                String value = valueOf(node);
                Integer backendNodeId = integer(node, "backendDOMNodeId");
                if (INTERACTIVE.contains(roleKey) && (backendNodeId == null || backendNodeId <= 0)) continue;
                if (!INTERACTIVE.contains(role) && name.isEmpty() && value.isEmpty()) continue;
                if (propertyBool(node, "hidden") || propertyBool(node, "invisible")) continue;
                if (refs.size() >= MAX_REFS) {
                    truncated = true;
                    break;
                }

                Ref ref = new Ref();
                ref.ref = (label.isEmpty() ? "" : label + ":") + "e" + next++;
                ref.frameRef = label;
                ref.frameId = frame.frameId;
                ref.frameUrl = frame.url;
                ref.sessionId = frame.sessionId;
                ref.role = role;
                ref.name = name;
                ref.value = clip(value, 160);
                ref.backendNodeId = backendNodeId == null ? 0 : backendNodeId;
                ref.interactive = INTERACTIVE.contains(roleKey);
                ref.disabled = propertyBool(node, "disabled");
                ref.checked = propertyBooleanObject(node, "checked");
                ref.rect = ref.backendNodeId > 0 ? rects.get(ref.backendNodeId) : null;
                // 子 frame 的边界是相对它自己的视口，没有 frame 偏移就不能断言在主视口内
                ref.inViewport = label.isEmpty() && ref.rect != null && ref.rect.inViewport(viewportWidth, viewportHeight);
                ref.depth = semanticDepth(string(node, "nodeId"), parent, byNodeId, includedNodeIds);
                refs.add(ref);
                includedNodeIds.add(string(node, "nodeId"));
                refsByNode.put(string(node, "nodeId"), ref.ref);
                String ancestor = parent.get(string(node, "nodeId"));
                while (ancestor != null) {
                    String parentRef = refsByNode.get(ancestor);
                    if (parentRef != null) { ref.parentRef = parentRef; break; }
                    ancestor = parent.get(ancestor);
                }
            }
        }

        String text = render(version, pageVersion, title, url, refs);
        List<Frame> copy = new ArrayList<Frame>(frames.size());
        for (Frame frame : frames) copy.add(new Frame(frame.frameId, frame.sessionId, frame.parentId, frame.url, null, null, frame.noLayout, frame.sessionRoot));
        AccessibilitySnapshot snapshot = new AccessibilitySnapshot(version, pageVersion, title, url, refs, text, truncated, frames.size() - 1, noLayout);
        snapshot.frames.addAll(copy);
        return snapshot;
    }

    /** 快照时的 frame 清单（主框架在第一个）：动作时按它找 frame 的会话与父子关系，不存 AX 树 */
    private final List<Frame> frames = new ArrayList<Frame>();
    /** 各 frame 取快照时的文档版本（frameId → 版本串）；取不到的不在里面 */
    private final Map<String, String> frameVersions = new HashMap<String, String>();

    List<Frame> frames() { return Collections.unmodifiableList(frames); }

    Frame frame(String frameId) {
        for (Frame frame : frames) if (frame.frameId.equals(frameId)) return frame;
        return null;
    }

    void noteFrameVersion(String frameId, String version) { frameVersions.put(frameId, version); }

    String frameVersion(String frameId) { return frameId == null ? "" : frameVersions.getOrDefault(frameId, ""); }

    private static int semanticDepth(String nodeId, Map<String, String> parent,
                                     Map<String, JsonObject> nodes, Set<String> included) {
        int depth = 0;
        String current = parent.get(nodeId);
        Set<String> seen = new HashSet<String>();
        while (current != null && seen.add(current)) {
            JsonObject ancestor = nodes.get(current);
            if (ancestor != null && included.contains(current)
                    && SEMANTIC.contains(valueObject(ancestor, "role"))) depth++;
            current = parent.get(current);
        }
        return Math.min(depth, 8);
    }

    private static String render(long version, String pageVersion, String title, String url,
                                 List<Ref> refs) {
        StringBuilder out = new StringBuilder();
        out.append("[page ax-").append(version).append("] ");
        if (title != null && !title.trim().isEmpty()) out.append(title.trim()).append(" ");
        if (url != null && !url.trim().isEmpty()) out.append('(').append(url.trim()).append(')');
        String currentFrame = "";
        for (Ref ref : refs) {
            if (!ref.frameRef.equals(currentFrame)) {
                // 子 frame 另起一段：引用里的 f 前缀对应这一行，模型不必自己猜节点属于哪个 frame
                currentFrame = ref.frameRef;
                out.append("\n[frame ").append(currentFrame).append(' ').append(ref.frameUrl.isEmpty() ? "(unknown url)" : ref.frameUrl).append(']');
            }
            out.append('\n');
            for (int i = 0; i < ref.depth; i++) out.append("  ");
            out.append('[').append(ref.ref).append("] ").append(ref.role);
            if (!ref.name.isEmpty()) out.append(" \"").append(ref.name).append('"');
            if (!ref.value.isEmpty()) out.append(" value=\"").append(ref.value).append('"');
            if (ref.disabled) out.append(" disabled");
            if (ref.checked != null) out.append(ref.checked ? " checked" : " unchecked");
            if (ref.inViewport) out.append(" in-viewport");
        }
        if (refs.isEmpty()) out.append("\n(no semantic accessibility nodes; use snapshot/CSS selector fallback)");
        out.append("\npageVersion=").append(clean(pageVersion));
        return out.toString();
    }

    public JsonObject find(String query, int maxResults) {
        String needle = clean(query).toLowerCase(Locale.ROOT);
        JsonObject out = metadata("find");
        JsonArray matches = new JsonArray();
        if (!needle.isEmpty()) for (Ref ref : refs) {
            String haystack = (ref.role + " " + ref.name + " " + ref.value).toLowerCase(Locale.ROOT);
            if (!haystack.contains(needle)) continue;
            JsonObject one = new JsonObject();
            one.addProperty("ref", ref.ref); one.addProperty("role", ref.role);
            one.addProperty("name", ref.name); one.addProperty("value", ref.value);
            one.addProperty("frame", ref.frameRef); one.addProperty("disabled", ref.disabled);
            matches.add(one);
            if (matches.size() >= Math.max(1, Math.min(maxResults, 20))) break;
        }
        out.addProperty("query", query == null ? "" : query);
        out.add("matches", matches); out.addProperty("count", matches.size());
        return out;
    }

    public JsonObject subtree(String rawRef) {
        Ref root = resolve(rawRef);
        if (root == null) return null;
        List<Ref> selected = new ArrayList<Ref>();
        for (Ref candidate : refs) {
            Ref current = candidate;
            boolean inside = false;
            for (int depth = 0; current != null && depth < 20; depth++) {
                if (root.ref.equals(current.ref)) { inside = true; break; }
                current = resolve(current.parentRef);
            }
            if (inside) selected.add(candidate);
        }
        JsonObject out = metadata("subtree");
        out.addProperty("root", root.ref); out.addProperty("count", selected.size());
        out.addProperty("tree", render(version, pageVersion, title, url, selected));
        return out;
    }

    private JsonObject metadata(String kind) {
        JsonObject out = new JsonObject();
        out.addProperty("status", "ok"); out.addProperty("kind", kind);
        out.addProperty("snapshotVersion", "ax-" + version); out.addProperty("pageVersion", pageVersion);
        out.addProperty("title", title); out.addProperty("url", url);
        return out;
    }

    private static Map<Integer, Rect> parseRects(JsonObject snapshot) {
        Map<Integer, Rect> out = new HashMap<Integer, Rect>();
        if (snapshot == null || !snapshot.has("documents") || !snapshot.get("documents").isJsonArray())
            return out;
        for (JsonElement rawDoc : snapshot.getAsJsonArray("documents")) {
            if (!rawDoc.isJsonObject()) continue;
            JsonObject doc = rawDoc.getAsJsonObject();
            if (!doc.has("nodes") || !doc.getAsJsonObject("nodes").isJsonObject()) continue;
            JsonObject nodes = doc.getAsJsonObject("nodes");
            if (!nodes.has("backendNodeId") || !nodes.get("backendNodeId").isJsonArray()
                    || !nodes.has("layoutNodeIndex") || !nodes.get("layoutNodeIndex").isJsonArray())
                continue;
            JsonArray backend = nodes.getAsJsonArray("backendNodeId");
            JsonArray layoutIndex = nodes.getAsJsonArray("layoutNodeIndex");
            JsonArray bounds = doc.has("layout") && doc.getAsJsonObject("layout").has("bounds")
                    ? doc.getAsJsonObject("layout").getAsJsonArray("bounds") : new JsonArray();
            int n = Math.min(backend.size(), layoutIndex.size());
            for (int i = 0; i < n; i++) {
                try {
                    int nodeId = backend.get(i).getAsInt();
                    int idx = layoutIndex.get(i).getAsInt();
                    if (nodeId <= 0 || idx < 0 || idx >= bounds.size() || !bounds.get(idx).isJsonArray())
                        continue;
                    JsonArray box = bounds.get(idx).getAsJsonArray();
                    if (box.size() < 4) continue;
                    out.put(nodeId, new Rect(box.get(0).getAsDouble(), box.get(1).getAsDouble(),
                            box.get(2).getAsDouble(), box.get(3).getAsDouble()));
                } catch (RuntimeException ignored) { /* Partial layout data is optional. */ }
            }
        }
        return out;
    }

    private static String valueOf(JsonObject node) {
        String value = stringObject(node, "value");
        if (!value.isEmpty()) return value;
        for (String name : Arrays.asList("valuetext", "value")) {
            String property = propertyValue(node, name);
            if (!property.isEmpty()) return property;
        }
        return "";
    }

    private static String valueObject(JsonObject node, String key) {
        if (node == null || !node.has(key) || !node.get(key).isJsonObject()) return "";
        return string(node.getAsJsonObject(key), "value");
    }

    private static String stringObject(JsonObject node, String key) {
        return valueObject(node, key);
    }

    private static String propertyValue(JsonObject node, String name) {
        if (node == null || !node.has("properties") || !node.get("properties").isJsonArray()) return "";
        for (JsonElement raw : node.getAsJsonArray("properties")) {
            if (!raw.isJsonObject()) continue;
            JsonObject property = raw.getAsJsonObject();
            if (!name.equals(string(property, "name"))) continue;
            if (property.has("value") && property.get("value").isJsonObject())
                return primitive(property.getAsJsonObject("value").get("value"));
            return primitive(property.get("value"));
        }
        return "";
    }

    private static boolean propertyBool(JsonObject node, String name) {
        String value = propertyValue(node, name).toLowerCase(Locale.ROOT);
        return "true".equals(value) || "1".equals(value);
    }

    private static Boolean propertyBooleanObject(JsonObject node, String name) {
        String value = propertyValue(node, name).toLowerCase(Locale.ROOT);
        if ("true".equals(value)) return Boolean.TRUE;
        if ("false".equals(value)) return Boolean.FALSE;
        return null;
    }

    private static boolean bool(JsonObject object, String name, boolean fallback) {
        try {
            return object != null && object.has(name) && !object.get(name).isJsonNull()
                    ? object.get(name).getAsBoolean() : fallback;
        } catch (RuntimeException invalid) {
            return fallback;
        }
    }

    private static Integer integer(JsonObject object, String name) {
        try {
            return object != null && object.has(name) && !object.get(name).isJsonNull()
                    ? object.get(name).getAsInt() : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static String string(JsonObject object, String name) {
        if (object == null || !object.has(name) || object.get(name).isJsonNull()) return "";
        try { return object.get(name).getAsString(); }
        catch (RuntimeException invalid) { return ""; }
    }

    private static String primitive(JsonElement value) {
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) return "";
        try { return value.getAsString(); }
        catch (RuntimeException invalid) { return ""; }
    }

    private static String normalizeRef(String raw) {
        if (raw == null) return "";
        String ref = raw.trim().toLowerCase(Locale.ROOT);
        if (ref.startsWith("@")) ref = ref.substring(1);
        return ref.matches("e[1-9][0-9]{0,3}") || ref.matches("f[1-9][0-9]{0,2}:e[1-9][0-9]{0,3}") ? ref : "";
    }

    private static String clip(String value, int max) {
        String clean = clean(value).replaceAll("\\s+", " ");
        return clean.length() <= max ? clean : clean.substring(0, max) + "...";
    }

    private static String clean(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ').trim();
    }

    public static final class Ref {
        public String ref, role, name, value;
        public String parentRef = "";
        /** 引用所在 frame：frameRef 形如 f1（主框架为空串），frameId 是 CDP 的 frame 标识 */
        public String frameRef = "", frameId = "", frameUrl = "";
        /** 跨进程 iframe 用它自己的 CDP 会话解析节点；null = 主框架所在会话 */
        public String sessionId;
        public Integer backendNodeId;
        public boolean interactive, disabled, inViewport;
        public Boolean checked;
        public Rect rect;
        public int depth;
        /** 节点必须在哪条会话上解析：子 frame 的会话优先，否则主框架的 */
        public String sessionFor(String mainSessionId) { return sessionId == null ? mainSessionId : sessionId; }
    }

    public static final class Rect {
        public final double x, y, width, height;

        Rect(double x, double y, double width, double height) {
            this.x = x;
            this.y = y;
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
        }

        boolean inViewport(int viewportWidth, int viewportHeight) {
            if (width <= 0 || height <= 0) return false;
            if (viewportWidth <= 0 || viewportHeight <= 0) return true;
            return x < viewportWidth && y < viewportHeight && x + width > 0 && y + height > 0;
        }
    }
}
