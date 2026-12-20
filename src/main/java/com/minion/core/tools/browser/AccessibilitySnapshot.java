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
    private String text;
    private final boolean truncated;
    /** 子 frame 个数（不含主框架） */
    private final int frameCount;
    /** 有 frame 拿不到布局边界：这些引用不标 in-viewport，不是截断 */
    private final boolean noLayout;
    /** 页面有焦点，但焦点所在的节点不在列出的引用里 */
    private boolean focusOutside;
    /** 主文档自己还能滚多少；文档不能滚 = null */
    private Scroll documentScroll;
    /** 能滚、但自己没有引用的容器（最多 12 个） */
    private final List<Scrollable> scrollables = new ArrayList<Scrollable>();
    /** 引用是不是沿用上一份快照的（增量输出靠它） */
    private final boolean carried;

    private AccessibilitySnapshot(long version, String pageVersion, String title, String url,
                                  List<Ref> refs, String text, boolean truncated, int frames, boolean noLayout, boolean carried) {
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
        this.carried = carried;
    }

    public long version() { return version; }
    /** 引用是不是沿用了上一份快照的（增量输出成立的前提） */
    boolean refsCarried() { return carried; }
    public String pageVersion() { return pageVersion; }
    /** 快照对应的页面地址（与页签记录的地址比对，用来识别快照后是否跨页导航） */
    public String url() { return url; }
    /** 页面有焦点，但焦点所在的节点不在列出的引用里 */
    public boolean focusOutside() { return focusOutside; }
    /** 唯一一个带 focused 的引用；没有焦点、或多个节点同时报 focused（异常情形）返回 null（fail-closed 用唯一焦点） */
    public Ref focusedNode() {
        Ref found = null;
        for (Ref ref : refs) {
            if (!ref.focused) continue;
            if (found != null) return null;
            found = ref;
        }
        return found;
    }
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
        if (carried) out.addProperty("refsCarried", true);
        String focused = focusedRef();
        if (!focused.isEmpty()) out.addProperty("focusedRef", focused);
        else if (focusOutside) out.addProperty("focus", "焦点所在的节点不在列出的引用里");
        JsonArray scroll = scrollJson();
        if (scroll.size() > 0) out.add("scrollable", scroll);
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
        return from(frames, viewportWidth, viewportHeight, version, pageVersion, title, url, null);
    }

    /** 引用编号的上限：resolve 只认 e1–e9999 */
    private static final int MAX_LABEL = 9999;

    /**
     * previous 不为 null、frame 清单又和它一样时，引用沿用上一份的：同一个节点还是同一个引用，新出现的节点接着上一份的最大号往后编。
     * 增量输出靠这个——没变的节点不列出来，模型拿上一份里的引用来点，必须还是点在同一个节点上
     * （按顺序编号的话，前面多一个节点，后面的引用全部挪一位，旧引用就指到别的节点上去了）。
     */
    public static AccessibilitySnapshot from(List<Frame> frames, int viewportWidth, int viewportHeight,
                                             long version, String pageVersion, String title, String url,
                                             AccessibilitySnapshot previous) {
        boolean carried = previous != null && previous.sameFrames(frames) && previous.maxNumber() < MAX_LABEL - MAX_REFS;
        Map<String, String> known = carried ? previous.labelsByKey() : Collections.<String, String>emptyMap();
        Set<String> used = new HashSet<String>();
        Map<String, Integer> seen = new HashMap<String, Integer>();
        List<Ref> refs = new ArrayList<Ref>();
        boolean truncated = false, noLayout = false, focusSeen = false;
        int next = carried ? previous.maxNumber() + 1 : 1, index = 0;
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
                boolean focused = propertyBool(node, "focused");
                if (focused) focusSeen = true;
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
                String carriedRef = known.get(key(frame.frameId, role, name, value, backendNodeId, seen));
                if (carriedRef != null && !used.contains(carriedRef)) ref.ref = carriedRef;
                else ref.ref = (label.isEmpty() ? "" : label + ":") + "e" + next++;
                used.add(ref.ref);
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
                ref.multiline = propertyBool(node, "multiline");
                ref.readonly = propertyBool(node, "readonly");
                ref.checked = propertyBooleanObject(node, "checked");
                ref.focused = focused;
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

        AccessibilitySnapshot snapshot = new AccessibilitySnapshot(version, pageVersion, title, url, refs, "", truncated,
                frames.size() - 1, noLayout, carried);
        snapshot.focusOutside = focusSeen && snapshot.focusedRef().isEmpty();
        snapshot.text = render(version, pageVersion, title, url, refs) + snapshot.scrollText();
        List<Frame> copy = new ArrayList<Frame>(frames.size());
        for (Frame frame : frames) copy.add(new Frame(frame.frameId, frame.sessionId, frame.parentId, frame.url, null, null, frame.noLayout, frame.sessionRoot));
        snapshot.frames.addAll(copy);
        return snapshot;
    }

    /** frame 清单（个数和顺序）是不是和另一份一样：引用的前缀 f1、f2… 靠它对得上 */
    private boolean sameFrames(List<Frame> other) {
        if (frames.size() != other.size()) return false;
        for (int i = 0; i < frames.size(); i++) if (!frames.get(i).frameId.equals(other.get(i).frameId)) return false;
        return true;
    }

    /** 节点的稳定身份：有 backendDOMNodeId 的用它（文档不跳转就不变）；没有的（标题、表格行这类非交互节点）用角色 + 名称 + 值，同键的第几个 */
    static String key(String frameId, String role, String name, String value, Integer backendNodeId, Map<String, Integer> seen) {
        boolean identified = backendNodeId != null && backendNodeId > 0;
        String base = (frameId == null ? "" : frameId) + '\u0000' + (identified ? "n" + backendNodeId
                : "s" + role + '\u0000' + name + '\u0000' + value);
        if (identified) return base;
        Integer count = seen.get(base);
        int ordinal = count == null ? 0 : count;
        seen.put(base, ordinal + 1);
        return base + '#' + ordinal;
    }

    private Map<String, String> labelsByKey() {
        Map<String, String> out = new HashMap<String, String>();
        for (Map.Entry<String, Ref> entry : byKey().entrySet()) out.put(entry.getKey(), entry.getValue().ref);
        return out;
    }

    private Map<String, Ref> byKey() {
        Map<String, Ref> out = new LinkedHashMap<String, Ref>();
        Map<String, Integer> seen = new HashMap<String, Integer>();
        for (Ref ref : refs) out.put(key(ref.frameId, ref.role, ref.name, ref.value, ref.backendNodeId, seen), ref);
        return out;
    }

    private int maxNumber() {
        int max = 0;
        for (Ref ref : refs) {
            int at = ref.ref.lastIndexOf('e');
            try { max = Math.max(max, Integer.parseInt(ref.ref.substring(at + 1))); }
            catch (RuntimeException notANumber) { /* 前缀部分不会到最后一个 e 之后，这里只是保险 */ }
        }
        return max;
    }

    private String focusedRef() {
        for (Ref ref : refs) if (ref.focused) return ref.ref;
        return "";
    }

    /** 两份 pageVersion 是不是同一个文档的（不比修订号）：跳转、重新加载之后文档的 id 就换了 */
    static boolean sameDocument(String before, String after) {
        return !before.isEmpty() && !after.isEmpty() && documentOf(before).equals(documentOf(after));
    }

    private static String documentOf(String pageVersion) {
        int revision = pageVersion.lastIndexOf('|');
        return revision > 0 ? pageVersion.substring(0, revision) : pageVersion;
    }

    /**
     * 增量输出：相对 previous 只列新增（+）、变化（~）、消失（-）的节点，没变的只报个数。引用已经沿用上一份的
     * （见 {@link #from(List, int, int, long, String, String, String, AccessibilitySnapshot)}），所以没变的节点照上一份里的引用用。
     * 变化只看角色、名称、值、禁用、勾选、在不在视口里、焦点：位置挪了不算（滚动一下整页都变就没有意义了）。
     */
    JsonObject diffJson(AccessibilitySnapshot previous) {
        Map<String, Ref> before = previous.byKey();
        Map<String, Ref> gone = new LinkedHashMap<String, Ref>(before);
        int added = 0, changed = 0, unchanged = 0;
        StringBuilder body = new StringBuilder();
        String currentFrame = "";
        Map<String, Integer> seen = new HashMap<String, Integer>();
        for (Ref ref : refs) {
            Ref old = gone.remove(key(ref.frameId, ref.role, ref.name, ref.value, ref.backendNodeId, seen));
            if (old == null || !difference(old, ref).isEmpty()) {
                currentFrame = frameHeader(body, ref.frameRef, ref.frameUrl, currentFrame);
                if (old == null) { added++; body.append("\n+ ").append(describe(ref)); }
                else { changed++; body.append("\n~ ").append(describe(ref)).append("\n    变化：").append(difference(old, ref)); }
            } else unchanged++;
        }
        int removed = 0;
        for (Ref old : gone.values()) {
            removed++;
            currentFrame = frameHeader(body, old.frameRef, old.frameUrl, currentFrame);
            body.append("\n- ").append(describe(old));
        }
        StringBuilder out = new StringBuilder();
        out.append("[page ax-").append(version).append(" 相对 ax-").append(previous.version).append(" 的增量] ");
        if (title != null && !title.trim().isEmpty()) out.append(title.trim()).append(' ');
        if (url != null && !url.trim().isEmpty()) out.append('(').append(url.trim()).append(')');
        out.append("\n新增 ").append(added).append("、变化 ").append(changed).append("、消失 ").append(removed).append("、未变 ").append(unchanged)
                .append("（未变的 @no_change，没有列出来：它们的引用和上一份一样，照常可用；带 - 的是已经不在页面上的节点，不能再按它的引用操作；")
                .append("要看全部就不带 diff）");
        if (added + changed + removed == 0) out.append("\n(@no_change 和上一份相比没有变化)");
        out.append(body).append("\npageVersion=").append(clean(pageVersion));
        JsonObject summary = new JsonObject();
        summary.addProperty("base", "ax-" + previous.version);
        summary.addProperty("added", added); summary.addProperty("changed", changed);
        summary.addProperty("removed", removed); summary.addProperty("unchanged", unchanged);
        JsonObject json = toJson();
        json.addProperty("diff", true);
        json.add("diffSummary", summary);
        json.addProperty("tree", out.toString());
        return json;
    }

    /** 换到另一个 frame 时先报一句（主框架没有前缀，不报）；返回现在的 frame 标签 */
    private static String frameHeader(StringBuilder out, String label, String url, String currentFrame) {
        if (label.equals(currentFrame)) return currentFrame;
        if (!label.isEmpty()) out.append("\n[frame ").append(label).append(' ').append(url.isEmpty() ? "(unknown url)" : url).append(']');
        return label;
    }

    /** 两个引用之间的差别（角色、名称、值、禁用、勾选、在不在视口里、焦点）；没有差别 = 空串 */
    static String difference(Ref before, Ref after) {
        StringBuilder out = new StringBuilder();
        changed(out, "role", before.role, after.role);
        changed(out, "name", before.name, after.name);
        changed(out, "value", before.value, after.value);
        if (before.disabled != after.disabled) changed(out, "disabled", String.valueOf(before.disabled), String.valueOf(after.disabled));
        if (!java.util.Objects.equals(before.checked, after.checked))
            note(out, "checked " + before.checked + " → " + after.checked);
        if (before.inViewport != after.inViewport) note(out, after.inViewport ? "进入视口 in-viewport" : "离开视口");
        if (before.focused != after.focused) note(out, after.focused ? "得到焦点 focused" : "失去焦点");
        return out.toString();
    }

    private static void changed(StringBuilder out, String field, String before, String after) {
        if (!before.equals(after)) note(out, field + " \"" + before + "\" → \"" + after + "\"");
    }

    private static void note(StringBuilder out, String what) {
        if (out.length() > 0) out.append("；");
        out.append(what);
    }

    // ===================== 焦点与可滚动余量（2026-12-20 对标优化） =====================

    /** 一个地方还能滚多少 CSS 像素 */
    public static final class Scroll {
        public final int up, down, left, right;
        public final boolean horizontal;
        Scroll(int up, int down, int left, int right) {
            this.up = up; this.down = down; this.left = left; this.right = right;
            this.horizontal = left + right > 0;
        }
        public boolean vertical() { return up + down > 0; }
    }

    /** 能滚、但自己没有引用的容器 */
    public static final class Scrollable {
        public final String tag, id, className, label;
        public final Scroll scroll;
        Scrollable(String tag, String id, String className, String label, Scroll scroll) {
            this.tag = tag; this.id = id; this.className = className; this.label = label; this.scroll = scroll;
        }
    }

    /**
     * 把页面里能滚的地方标到快照上（BrowserSession 探测主文档之后交进来；子 frame 里的不标）。容器的 backendNodeId
     * 对得上某个引用就标在那个引用上，对不上（布局 div 这类没有语义的容器）单独列在树的后面。取不到就不标，不影响快照。
     * scrollProbe 的格式：{doc:{up,down,left,right}, items:[{backendNodeId,tag,id,className,label,x,y,width,height,up,down,left,right}]}
     */
    void noteScroll(JsonObject info) {
        if (info == null) return;
        documentScroll = info.has("doc") && info.get("doc").isJsonObject() ? scrollOf(info.getAsJsonObject("doc")) : null;
        scrollables.clear();
        for (Ref ref : refs) ref.scroll = null;
        if (info.has("items") && info.get("items").isJsonArray())
            for (JsonElement raw : info.getAsJsonArray("items")) {
                if (!raw.isJsonObject()) continue;
                JsonObject item = raw.getAsJsonObject();
                Scroll scroll = scrollOf(item);
                if (scroll == null) continue;
                Integer backendNodeId = integer(item, "backendNodeId");
                boolean attached = false;
                if (backendNodeId != null && backendNodeId > 0)
                    for (Ref ref : refs) if (ref.backendNodeId == backendNodeId.intValue() && ref.frameRef.isEmpty()) { ref.scroll = scroll; attached = true; }
                if (!attached && scrollables.size() < 12) scrollables.add(new Scrollable(string(item, "tag"), string(item, "id"),
                        string(item, "className"), clip(string(item, "label"), 30), scroll));
            }
        text = render(version, pageVersion, title, url, refs) + scrollText();
    }

    private static Scroll scrollOf(JsonObject o) {
        Scroll scroll = new Scroll(Math.max(0, count(o, "up")), Math.max(0, count(o, "down")),
                Math.max(0, count(o, "left")), Math.max(0, count(o, "right")));
        return scroll.vertical() || scroll.horizontal ? scroll : null;
    }

    private static int count(JsonObject o, String name) {
        try {
            return o != null && o.has(name) && !o.get(name).isJsonNull() ? (int) Math.round(o.get(name).getAsDouble()) : 0;
        } catch (RuntimeException invalid) { return 0; }
    }

    private String scrollText() {
        StringBuilder out = new StringBuilder();
        if (documentScroll != null) out.append("\n[scrollable] 文档").append(span(documentScroll));
        for (Scrollable one : scrollables)
            out.append("\n[scrollable] ").append(one.tag).append(one.id.isEmpty() ? "" : "#" + one.id)
                    .append(one.className.isEmpty() ? "" : "." + one.className.replace(' ', '.'))
                    .append(one.label.isEmpty() ? "" : "「" + one.label + "」").append(span(one.scroll))
                    .append("（容器自己没有引用，滚它用 xy_scroll 或先 scroll_into_view 里面的节点）");
        return out.toString();
    }

    private static String span(Scroll scroll) {
        StringBuilder out = new StringBuilder();
        if (scroll.vertical()) out.append(" up=").append(scroll.up).append(" down=").append(scroll.down);
        if (scroll.horizontal) out.append(" left=").append(scroll.left).append(" right=").append(scroll.right);
        return out.toString();
    }

    private JsonArray scrollJson() {
        JsonArray out = new JsonArray();
        if (documentScroll != null) { JsonObject one = scrollJson(documentScroll); one.addProperty("scope", "document"); out.add(one); }
        for (Scrollable container : scrollables) {
            JsonObject one = scrollJson(container.scroll);
            one.addProperty("tag", container.tag); one.addProperty("id", container.id); one.addProperty("className", container.className);
            one.addProperty("label", container.label); out.add(one);
        }
        for (Ref ref : refs) if (ref.scroll != null) { JsonObject one = scrollJson(ref.scroll); one.addProperty("ref", ref.ref); out.add(one); }
        return out;
    }

    private static JsonObject scrollJson(Scroll scroll) {
        JsonObject one = new JsonObject();
        one.addProperty("up", scroll.up); one.addProperty("down", scroll.down);
        one.addProperty("left", scroll.left); one.addProperty("right", scroll.right); one.addProperty("unit", "css_px");
        return one;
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
        if (title != null && !title.trim().isEmpty()) out.append(title.trim()).append(' ');
        if (url != null && !url.trim().isEmpty()) out.append('(').append(url.trim()).append(')');
        String currentFrame = "";
        for (Ref ref : refs) {
            currentFrame = frameHeader(out, ref.frameRef, ref.frameUrl, currentFrame);
            out.append('\n');
            for (int i = 0; i < ref.depth; i++) out.append("  ");
            out.append(describe(ref));
        }
        if (refs.isEmpty()) out.append("\n(no semantic accessibility nodes; use snapshot/CSS selector fallback)");
        out.append("\npageVersion=").append(clean(pageVersion));
        return out.toString();
    }

    /** 引用的一行（不带缩进和换行）：[e5] textbox "关键字" value="合同" disabled checked in-viewport focused scrollable up=0 down=1240 */
    private static String describe(Ref ref) {
        StringBuilder out = new StringBuilder();
        out.append('[').append(ref.ref).append("] ").append(ref.role);
        if (!ref.name.isEmpty()) out.append(" \"").append(ref.name).append('"');
        if (!ref.value.isEmpty()) out.append(" value=\"").append(ref.value).append('"');
        if (ref.disabled) out.append(" disabled");
        if (ref.checked != null) out.append(ref.checked ? " checked" : " unchecked");
        if (ref.inViewport) out.append(" in-viewport");
        if (ref.focused) out.append(" focused");
        if (ref.scroll != null && (ref.scroll.vertical() || ref.scroll.horizontal))
            out.append(" scrollable").append(span(ref.scroll));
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
        /** Chromium AX 节点的 multiline / readonly 属性（只作内部安全判定用，不改文本行渲染格式） */
        public boolean multiline, readonly;
        public Boolean checked;
        /** 页面的焦点在这个节点上（AX 的 focused 属性） */
        public boolean focused;
        /** 这个节点自己是滚动容器时还能滚多少 CSS 像素；不是滚动容器、或者没探到 = null */
        public Scroll scroll;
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
