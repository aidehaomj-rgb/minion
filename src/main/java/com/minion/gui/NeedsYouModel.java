package com.minion.gui;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「等你处理（Needs You）」纯聚合模型（M4-B；无 JavaFX 依赖，可脱离窗口单测）。
 *
 * <p>输入是各数据源上报的 {@link Signal}：会话号、会话标题、等待类型、数量。模型按
 * {@code sessionId + kind} 去重（重复上报取较大数量）、清理空白标题 / 控制字符 / 超长文本，
 * 只保留安全摘要（不保存确认正文、浏览器暂停原因、桌面 resumeToken 等敏感内容），输出按会话
 * 标题 / 会话号 / 类型稳定排序的 {@link Snapshot}。关闭或删除的会话通过下一次整体
 * {@link #update(Collection)} 或 {@link #prune(Collection)} / {@link #removeSession(String)} 清理。</p>
 */
public final class NeedsYouModel {
    public static final int MAX_TITLE_CHARS = 40;
    public static final int MAX_SIGNAL_COUNT = 99;
    public static final int MAX_ITEMS = 100;

    /** 等待类型；urgent=true 的用红色角标（确认 / 提问卡住线程），其余用琥珀色 */
    public enum Kind {
        CONFIRM("等待确认", true),
        QUESTION("等待回答", true),
        BROWSER("浏览器等待处理", false),
        DESKTOP("桌面等待接管", false),
        CHILD_RESULT("子任务结果待回看", false);

        public final String label;
        public final boolean urgent;

        Kind(String label, boolean urgent) {
            this.label = label;
            this.urgent = urgent;
        }
    }

    /** 一个数据源上报的等待信号；模型负责清洗与去重，不直接信任调用方给的长度 / 数量 */
    public static final class Signal {
        public final String sessionId;
        public final String sessionTitle;
        public final Kind kind;
        public final int count;
        /** 可选的短摘要（仅 CHILD_RESULT 填，已清洗截断；其它类型恒为空串） */
        public final String detail;

        public Signal(String sessionId, String sessionTitle, Kind kind, int count) {
            this(sessionId, sessionTitle, kind, count, "");
        }

        public Signal(String sessionId, String sessionTitle, Kind kind, int count, String detail) {
            this.sessionId = sessionId;
            this.sessionTitle = sessionTitle;
            this.kind = kind;
            this.count = count;
            this.detail = detail == null ? "" : detail;
        }
    }

    /** 聚合后的一个等待项（同一会话同一类型只有一项） */
    public static final class Item {
        public final String sessionId;
        public final String title;
        public final Kind kind;
        public final int count;
        public final String detail;

        Item(String sessionId, String title, Kind kind, int count) {
            this(sessionId, title, kind, count, "");
        }

        Item(String sessionId, String title, Kind kind, int count, String detail) {
            this.sessionId = sessionId;
            this.title = title;
            this.kind = kind;
            this.count = Math.max(1, Math.min(MAX_SIGNAL_COUNT, count));
            this.detail = detail == null ? "" : detail;
        }

        public String key() { return sessionId + "\u0000" + kind.name(); }

        /** 给角标 tooltip / 菜单用的安全摘要：标题 + 类型 + 数量（不含任何确认正文） */
        public String line() {
            String base = title + " · " + kind.label + (count > 1 ? " ×" + count : "");
            return kind == Kind.CHILD_RESULT && !detail.isEmpty() ? base + "：" + detail : base;
        }
    }

    /** 某一刻的只读聚合结果（不可变视图；0 项时 UI 隐藏角标） */
    public static final class Snapshot {
        public final List<Item> items;
        public final int total;
        public final int sessionCount;
        public final boolean urgent;
        private final Map<Kind, Integer> counts;

        private Snapshot(List<Item> items, int total, int sessionCount, boolean urgent, Map<Kind, Integer> counts) {
            this.items = Collections.unmodifiableList(items);
            this.total = total;
            this.sessionCount = sessionCount;
            this.urgent = urgent;
            this.counts = Collections.unmodifiableMap(counts);
        }

        public static Snapshot empty() {
            return new Snapshot(new ArrayList<Item>(), 0, 0, false, new EnumMap<Kind, Integer>(Kind.class));
        }

        public boolean isEmpty() { return total <= 0 || items.isEmpty(); }

        public int count(Kind kind) {
            Integer n = counts.get(kind);
            return n == null ? 0 : n;
        }

        public List<Item> forSession(String sessionId) {
            List<Item> out = new ArrayList<Item>();
            if (sessionId == null) return out;
            for (Item item : items) if (sessionId.equals(item.sessionId)) out.add(item);
            return out;
        }
    }

    private final Map<String, Item> items = new LinkedHashMap<String, Item>();

    /** 用完整的新信号集合替换当前快照（重复信号按 sessionId+kind 去重取较大 count） */
    public synchronized void update(Collection<Signal> signals) {
        items.clear();
        if (signals == null || signals.isEmpty()) return;
        for (Signal signal : signals) {
            if (signal == null || signal.kind == null) continue;
            String sessionId = signal.sessionId == null ? "" : signal.sessionId.trim();
            if (sessionId.isEmpty() || signal.count <= 0) continue;
            String key = sessionId + "\u0000" + signal.kind.name();
            int count = Math.min(MAX_SIGNAL_COUNT, signal.count);
            String title = cleanTitle(signal.sessionTitle);
            String detail = signal.kind == Kind.CHILD_RESULT ? cleanDetail(signal.detail) : "";
            Item prior = items.get(key);
            if (prior == null) {
                if (items.size() >= MAX_ITEMS) continue;
                items.put(key, new Item(sessionId, title, signal.kind, count, detail));
            } else if (count > prior.count || (count == prior.count && detail.length() > prior.detail.length())) {
                items.put(key, new Item(sessionId, prior.title, signal.kind, count, detail));
            }
        }
    }

    /** 清理已关闭 / 删除的会话：只保留 activeSessionIds 里的会话 */
    public synchronized void prune(Collection<String> activeSessionIds) {
        Set<String> active = new HashSet<String>();
        if (activeSessionIds != null) active.addAll(activeSessionIds);
        List<String> remove = new ArrayList<String>();
        for (Map.Entry<String, Item> entry : items.entrySet())
            if (!active.contains(entry.getValue().sessionId)) remove.add(entry.getKey());
        for (String key : remove) items.remove(key);
    }

    public synchronized void removeSession(String sessionId) {
        if (sessionId == null) return;
        java.util.Iterator<Map.Entry<String, Item>> iterator = items.entrySet().iterator();
        while (iterator.hasNext())
            if (sessionId.equals(iterator.next().getValue().sessionId)) iterator.remove();
    }

    public synchronized void clear() {
        items.clear();
    }

    public synchronized int size() { return items.size(); }

    /** 只读聚合快照：按标题（忽略大小写）/ 会话号 / 类型顺序稳定排序 */
    public synchronized Snapshot snapshot() {
        List<Item> sorted = new ArrayList<Item>(items.values());
        Collections.sort(sorted, new Comparator<Item>() {
            @Override public int compare(Item a, Item b) {
                int byTitle = a.title.toLowerCase(Locale.ROOT).compareTo(b.title.toLowerCase(Locale.ROOT));
                if (byTitle != 0) return byTitle;
                int byId = a.sessionId.compareTo(b.sessionId);
                if (byId != 0) return byId;
                return a.kind.ordinal() - b.kind.ordinal();
            }
        });
        int total = 0;
        boolean urgent = false;
        Set<String> sessions = new HashSet<String>();
        Map<Kind, Integer> counts = new EnumMap<Kind, Integer>(Kind.class);
        for (Item item : sorted) {
            total += item.count;
            urgent |= item.kind.urgent;
            sessions.add(item.sessionId);
            Integer prior = counts.get(item.kind);
            counts.put(item.kind, (prior == null ? 0 : prior) + item.count);
        }
        return new Snapshot(sorted, total, sessions.size(), urgent, counts);
    }

    /** 清洗会话标题：去控制符 / BiDi / 零宽字符、合并空白、截断（绝不显示确认正文或长文本） */
    static String cleanTitle(String raw) {
        if (raw == null) return "未命名会话";
        StringBuilder out = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < raw.length() && out.length() < MAX_TITLE_CHARS + 8; i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c) || isInvisible(c)) { space = out.length() > 0; continue; }
            if (Character.isWhitespace(c)) { space = out.length() > 0; continue; }
            if (space && out.length() < MAX_TITLE_CHARS + 8) out.append(' ');
            space = false;
            out.append(c);
        }
        String clean = out.toString().trim();
        if (clean.isEmpty()) return "未命名会话";
        if (clean.length() > MAX_TITLE_CHARS) clean = clean.substring(0, MAX_TITLE_CHARS - 1) + "…";
        return clean;
    }

    /** 清洗待回看摘要：去控制符/BiDi/零宽、合并空白，最长 60 字 */
    static String cleanDetail(String raw) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < raw.length() && out.length() < 68; i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c) || isInvisible(c)) { space = out.length() > 0; continue; }
            if (Character.isWhitespace(c)) { space = out.length() > 0; continue; }
            if (space && out.length() > 0) out.append(' ');
            space = false;
            out.append(c);
        }
        String clean = out.toString().trim();
        return clean.length() > 60 ? clean.substring(0, 59) + "…" : clean;
    }

    private static boolean isInvisible(char c) {
        return (c >= '\u200B' && c <= '\u200F') || (c >= '\u202A' && c <= '\u202E')
                || (c >= '\u2060' && c <= '\u206F') || c == '\uFEFF' || c == '\u00AD';
    }
}
