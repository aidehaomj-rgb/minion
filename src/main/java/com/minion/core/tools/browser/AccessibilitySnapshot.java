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
    private static final Set<String> INTERACTIVE = new HashSet<String>(Arrays.asList(
            "button", "link", "textbox", "searchbox", "combobox", "checkbox", "radio",
            "tab", "menuitem", "switch", "slider", "spinbutton", "option", "listbox"));
    private static final Set<String> SEMANTIC = new HashSet<String>(Arrays.asList(
            "button", "link", "textbox", "searchbox", "combobox", "checkbox", "radio",
            "tab", "menuitem", "row", "heading", "table", "grid", "switch", "slider",
            "spinbutton", "option", "listbox"));

    private final long version;
    private final String pageVersion;
    private final String title;
    private final String url;
    private final List<Ref> refs;
    private final Map<String, Ref> byRef;
    private final String text;
    private final boolean truncated;

    private AccessibilitySnapshot(long version, String pageVersion, String title, String url,
                                  List<Ref> refs, String text, boolean truncated) {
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
    }

    public long version() { return version; }
    public String pageVersion() { return pageVersion; }
    public String text() { return text; }
    public List<Ref> refs() { return refs; }

    /** Accepts both {@code e3} and {@code @e3}. */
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
        out.addProperty("truncated", truncated);
        out.addProperty("scope", "semantic_ax_nodes_visible_to_chrome; refs_expire_on_new_snapshot_or_navigation");
        out.addProperty("tree", text);
        return out;
    }

    public static AccessibilitySnapshot from(JsonObject tree, JsonObject domSnapshot,
                                             int viewportWidth, int viewportHeight,
                                             long version, String pageVersion,
                                             String title, String url) {
        JsonArray nodes = tree != null && tree.has("nodes") && tree.get("nodes").isJsonArray()
                ? tree.getAsJsonArray("nodes") : new JsonArray();
        Map<String, JsonObject> byNodeId = new LinkedHashMap<String, JsonObject>();
        Map<String, String> parent = new HashMap<String, String>();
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

        Map<Integer, Rect> rects = parseRects(domSnapshot);
        List<Ref> refs = new ArrayList<Ref>();
        Set<String> includedNodeIds = new HashSet<String>();
        boolean truncated = false;
        int next = 1;
        for (JsonObject node : byNodeId.values()) {
            if (bool(node, "ignored", false)) continue;
            String role = valueObject(node, "role");
            if (!SEMANTIC.contains(role)) continue;
            String name = clip(stringObject(node, "name"), 180);
            String value = valueOf(node);
            Integer backendNodeId = integer(node, "backendDOMNodeId");
            if (INTERACTIVE.contains(role) && (backendNodeId == null || backendNodeId <= 0)) continue;
            if (!INTERACTIVE.contains(role) && name.isEmpty() && value.isEmpty()) continue;
            if (propertyBool(node, "hidden") || propertyBool(node, "invisible")) continue;
            if (refs.size() >= MAX_REFS) {
                truncated = true;
                break;
            }

            Ref ref = new Ref();
            ref.ref = "e" + next++;
            ref.role = role;
            ref.name = name;
            ref.value = clip(value, 160);
            ref.backendNodeId = backendNodeId == null ? 0 : backendNodeId;
            ref.interactive = INTERACTIVE.contains(role);
            ref.disabled = propertyBool(node, "disabled");
            ref.checked = propertyBooleanObject(node, "checked");
            ref.rect = ref.backendNodeId > 0 ? rects.get(ref.backendNodeId) : null;
            ref.inViewport = ref.rect != null && ref.rect.inViewport(viewportWidth, viewportHeight);
            ref.depth = semanticDepth(string(node, "nodeId"), parent, byNodeId, includedNodeIds);
            refs.add(ref);
            includedNodeIds.add(string(node, "nodeId"));
        }

        String text = render(version, pageVersion, title, url, refs);
        return new AccessibilitySnapshot(version, pageVersion, title, url, refs, text, truncated);
    }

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
        for (Ref ref : refs) {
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
        return ref.matches("e[1-9][0-9]{0,3}") ? ref : "";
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
        public Integer backendNodeId;
        public boolean interactive, disabled, inViewport;
        public Boolean checked;
        public Rect rect;
        public int depth;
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
