package com.minion.core.tools.browser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 表单预演的纯逻辑（组合 2 第二批）：从 AX 快照里取表单字段、算两个互不相干的哈希、拼确认卡正文。
 * 全部是内存里的计算，不碰会话、不发 CDP。
 * <ul>
 * <li>{@link #pageStateHash}：只看页面上「现在」各字段的值，和打算输入什么无关。确认卡生成时算一次，执行前对新鲜快照再算一次，两次必须相同。</li>
 * <li>{@link #diffHash}：旧值与新值的配对差异，任何一个字段的旧值或新值变了它就变。</li>
 * </ul>
 * 页面上字段值的明文只进哈希，不进任何导出；确认卡正文里显示的是截短的预览，密码框和带凭据的地址参数一律打码。
 */
public final class BrowserFormDiff {
    public static final int MAX_LINES = 8;
    public static final int MAX_VALUE_CHARS = 40;
    public static final int MAX_TEXT_CHARS = 1500;
    static final String MARK = "表单预演";
    static final String UNMATCHED_TARGET = "输入目标（快照里没有对应的输入框）";

    private static final Pattern SENSITIVE_PARAM = Pattern.compile(
            "(?i)(token|access_token|secret|password|passwd|pwd|sig|signature|api_?key|session_?id|ticket)=([^&\\s\"'，；]+)");
    private static final String MASK = "***";

    /** 一个字段此刻的值。{@code password} 为真时明文不进确认卡正文 */
    public static final class FieldVal {
        public final String value;
        public final boolean password;

        public FieldVal(String value, boolean password) {
            this.value = value == null ? "" : value;
            this.password = password;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof FieldVal)) return false;
            FieldVal that = (FieldVal) other;
            return password == that.password && value.equals(that.value);
        }

        @Override public int hashCode() { return value.hashCode() * 31 + (password ? 1 : 0); }
    }

    private BrowserFormDiff() { }

    /**
     * 字段 key：优先用节点名称（截到 60 个字符、去掉换行），没有名称用引用号；同一份快照里重名的第 2 个起带 {@code #2}、{@code #3}。
     * 两份快照只要页面没变，key 就一样，所以两次算出的 {@link #pageStateHash} 可以直接比。
     */
    static String fieldKey(AccessibilitySnapshot.Ref node, String ref, int ordinal) {
        String name = node.name == null ? "" : node.name.replace('\r', ' ').replace('\n', ' ').trim();
        if (name.length() > 60) name = name.substring(0, 60);
        String base = name.isEmpty() ? ref : name;
        return ordinal <= 1 ? base : base + "#" + ordinal;
    }

    /** 密码框的判定：节点名称里带 password / 密码 / 口令（不区分大小写）。调用方可以再补充明确要打码的 key */
    static boolean looksLikePassword(String name) {
        String lowered = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return lowered.contains("password") || lowered.contains("passwd") || lowered.contains("密码") || lowered.contains("口令");
    }

    private static boolean isFormField(String role) {
        if (role == null) return false;
        String r = role.toLowerCase(Locale.ROOT);
        return "textbox".equals(r) || "combobox".equals(r) || "searchbox".equals(r) || "spinbutton".equals(r)
                || "checkbox".equals(r) || "radio".equals(r);
    }

    private static String valueOf(AccessibilitySnapshot.Ref node) {
        String role = node.role == null ? "" : node.role.toLowerCase(Locale.ROOT);
        if ("checkbox".equals(role) || "radio".equals(role))
            return node.checked == null ? "" : node.checked ? "checked" : "unchecked";
        return node.value == null ? "" : node.value;
    }

    private static List<AccessibilitySnapshot.Ref> formNodes(AccessibilitySnapshot snapshot) {
        List<AccessibilitySnapshot.Ref> out = new ArrayList<AccessibilitySnapshot.Ref>();
        if (snapshot == null) return out;
        for (AccessibilitySnapshot.Ref node : snapshot.refs()) if (node != null && isFormField(node.role)) out.add(node);
        return out;
    }

    /** 按 {@link #formNodes} 的顺序给每个字段定 key（同名加序号），和 {@link #extract} 用的是同一套 */
    private static List<String> keysOf(List<AccessibilitySnapshot.Ref> nodes) {
        List<String> keys = new ArrayList<String>(nodes.size());
        Map<String, Integer> seen = new LinkedHashMap<String, Integer>();
        for (AccessibilitySnapshot.Ref node : nodes) {
            String ref = node.ref == null ? "" : node.ref;
            String base = fieldKey(node, ref, 1);
            Integer count = seen.get(base);
            int ordinal = count == null ? 1 : count + 1;
            seen.put(base, ordinal);
            keys.add(fieldKey(node, ref, ordinal));
        }
        return keys;
    }

    public static Map<String, FieldVal> extract(AccessibilitySnapshot snapshot) { return extract(snapshot, Collections.<String>emptySet()); }

    /**
     * 从快照里取表单字段（文本框、下拉框、搜索框、数字框、复选框、单选框），保持页面顺序。
     * 复选框 / 单选框的值是 checked / unchecked。{@code extraPasswordKeys} 里列出的 key 一律按密码框处理。
     */
    public static Map<String, FieldVal> extract(AccessibilitySnapshot snapshot, Set<String> extraPasswordKeys) {
        List<AccessibilitySnapshot.Ref> nodes = formNodes(snapshot);
        List<String> keys = keysOf(nodes);
        Map<String, FieldVal> out = new LinkedHashMap<String, FieldVal>();
        Set<String> marked = extraPasswordKeys == null ? Collections.<String>emptySet() : extraPasswordKeys;
        for (int i = 0; i < nodes.size(); i++) {
            AccessibilitySnapshot.Ref node = nodes.get(i);
            String key = keys.get(i);
            out.put(key, new FieldVal(valueOf(node), looksLikePassword(node.name) || marked.contains(key)));
        }
        return out;
    }

    /** 参数指向的那个字段在字段表里的 key：带 ref 时按引用号找（带不带 @ 都行），找不到再按名称等于 selector 找；都不是返回 null */
    public static String targetKey(AccessibilitySnapshot snapshot, Map<String, FieldVal> fields, String ref, String selector) {
        List<AccessibilitySnapshot.Ref> nodes = formNodes(snapshot);
        List<String> keys = keysOf(nodes);
        String wanted = ref == null ? "" : ref.trim();
        if (wanted.startsWith("@")) wanted = wanted.substring(1);
        for (int i = 0; i < nodes.size(); i++) {
            AccessibilitySnapshot.Ref node = nodes.get(i);
            if (!wanted.isEmpty() && node != null && wanted.equals(node.ref) && fields.containsKey(keys.get(i))) return keys.get(i);
        }
        String want = selector == null ? "" : selector.trim();
        if (!want.isEmpty()) for (int i = 0; i < nodes.size(); i++) {
            String name = nodes.get(i).name == null ? "" : nodes.get(i).name.trim();
            if (want.equals(name) && fields.containsKey(keys.get(i))) return keys.get(i);
        }
        return null;
    }

    /** 输入计划套到字段表上：目标字段换成新值（追加模式是旧值 + 输入值），其它字段原样。不改传进来的表 */
    public static Map<String, FieldVal> withPlannedValue(Map<String, FieldVal> fields, String targetKey, String value, boolean append) {
        Map<String, FieldVal> out = new LinkedHashMap<String, FieldVal>(fields);
        String typed = value == null ? "" : value;
        String key = targetKey != null && out.containsKey(targetKey) ? targetKey : UNMATCHED_TARGET;
        FieldVal old = out.get(key);
        String base = append && old != null ? old.value : "";
        out.put(key, new FieldVal(base + typed, old != null && old.password));
        return out;
    }

    /** 页面状态哈希：按 key 排序，每行 {@code key的长度:key=值的SHA-256}，整体再算一次 SHA-256。只取决于页面现在的值 */
    public static String pageStateHash(Map<String, FieldVal> fields) {
        List<String> keys = new ArrayList<String>(fields.keySet());
        Collections.sort(keys);
        StringBuilder canonical = new StringBuilder();
        for (String key : keys) {
            String value = fields.get(key).value;
            canonical.append(key.length()).append(':').append(key).append('=')
                    .append(sha256Hex(value == null ? "" : value)).append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    /** 差异哈希：按 key 排序，每行 {@code key的长度:key=旧值的SHA-256|新值的SHA-256}，整体再算一次 SHA-256 */
    public static String diffHash(Map<String, FieldVal> oldFields, Map<String, FieldVal> newFields) {
        List<String> sorted = sortedUnion(oldFields.keySet(), newFields.keySet());
        StringBuilder canonical = new StringBuilder();
        for (String key : sorted) {
            canonical.append(key.length()).append(':').append(key).append('=')
                    .append(sha256Hex(value(oldFields, key))).append('|')
                    .append(sha256Hex(value(newFields, key))).append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    private static List<String> sortedUnion(Set<String> first, Set<String> second) {
        Set<String> union = new HashSet<String>(first);
        union.addAll(second);
        List<String> sorted = new ArrayList<String>(union);
        Collections.sort(sorted);
        return sorted;
    }

    private static String value(Map<String, FieldVal> fields, String key) {
        FieldVal field = fields.get(key);
        return field == null || field.value == null ? "" : field.value;
    }

    /** 文档的短标识：文档号（pageVersion 去掉末尾的修订号）的 SHA-256 前 12 位。pageVersion 里带地址和参数，不直接显示 */
    public static String docVersionShort(String pageVersion) {
        if (pageVersion == null || pageVersion.isEmpty()) return "";
        int revision = pageVersion.lastIndexOf('|');
        String document = revision > 0 ? pageVersion.substring(0, revision) : pageVersion;
        return sha256Hex(document).substring(0, 12);
    }

    /** 有变化的字段（值不一样，或只在一侧有）：{@code 字段「名称」: "旧值" → "新值"}。新增和清空各标明 */
    public static List<String> changeLines(Map<String, FieldVal> oldFields, Map<String, FieldVal> newFields) {
        List<String> out = new ArrayList<String>();
        List<String> keys = new ArrayList<String>(oldFields.keySet());
        for (String key : newFields.keySet()) if (!oldFields.containsKey(key)) keys.add(key);
        for (String key : keys) {
            FieldVal before = oldFields.get(key), after = newFields.get(key);
            boolean same = before == null ? after == null : before.equals(after);
            if (same) continue;
            String oldValue = before == null ? null : before.value, newValue = after == null ? null : after.value;
            String line = "字段「" + key + "」: ";
            if (before == null) line += "新增 \"" + shown(after) + "\"";
            else if (after == null) line += "删除 \"" + shown(before) + "\"";
            else if (oldValue.isEmpty()) line += "空 → \"" + shown(after) + "\"";
            else if (newValue.isEmpty()) line += "\"" + shown(before) + "\" → 清空";
            else line += "\"" + shown(before) + "\" → \"" + shown(after) + "\"";
            out.add(line);
        }
        return out;
    }

    /** 此刻有值的字段（回车提交的就是它们）：{@code 字段「名称」: 当前值 "..."} */
    public static List<String> currentLines(Map<String, FieldVal> fields) {
        List<String> out = new ArrayList<String>();
        for (Map.Entry<String, FieldVal> entry : fields.entrySet())
            if (!entry.getValue().value.isEmpty()) out.add("字段「" + entry.getKey() + "」: 当前值 \"" + shown(entry.getValue()) + "\"");
        return out;
    }

    private static String shown(FieldVal field) {
        if (field.password) return MASK;
        String value = field.value.replace('\r', ' ').replace('\n', ' ').trim();
        if (value.isEmpty()) return "";
        return value.length() > MAX_VALUE_CHARS ? value.substring(0, MAX_VALUE_CHARS) + "…" : value;
    }

    /**
     * 确认卡正文：标题一行 + 最多 {@link #MAX_LINES} 行（多出来的写「另有 N …」）+ 说明一行。总长不超过 {@link #MAX_TEXT_CHARS}。
     * 带凭据的地址参数（token=、password= 这类）一律打码。
     */
    public static String previewText(String targetId, String pageVersion, String actionNote, List<String> lines, String overflowWord) {
        String tab = targetId == null ? "" : targetId.trim();
        if (tab.length() > 12) tab = tab.substring(0, 12);
        StringBuilder out = new StringBuilder(MARK).append("（targetId=").append(tab)
                .append("，文档=").append(docVersionShort(pageVersion)).append("）：");
        List<String> shownLines = lines == null ? Collections.<String>emptyList() : lines;
        for (int i = 0; i < shownLines.size() && i < MAX_LINES; i++) out.append('\n').append(shownLines.get(i));
        if (shownLines.size() > MAX_LINES) out.append('\n').append("…另有 ").append(shownLines.size() - MAX_LINES).append(overflowWord);
        if (actionNote != null && !actionNote.isEmpty()) out.append('\n').append(actionNote);
        String text = SENSITIVE_PARAM.matcher(out.toString()).replaceAll("$1=" + MASK);
        return text.length() > MAX_TEXT_CHARS ? text.substring(0, MAX_TEXT_CHARS - 1) + "…" : text;
    }

    /** 文档里的文档号有没有变（跳转、重新加载之后会变；页面里的小改动不算） */
    public static boolean sameDocument(String before, String after) { return AccessibilitySnapshot.sameDocument(before, after); }

    public static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
