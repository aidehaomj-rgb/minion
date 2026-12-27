package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.action.ActionEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 多会话页签归属与操作审计日志（P1-1）：纯内存有界环形缓冲，只记归属、动作名与脱敏原因，
 * 绝不记录输入文本正文。默认由 {@code browser.tabAuditEnabled=false} 关闭，关闭时生产钩子直接早退不写。
 */
public final class TabAuditJournal {
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s\"'<>]+");
    private static final int MAX_DETAIL = 200;

    private static final TabAuditJournal GLOBAL = new TabAuditJournal(500);

    public static TabAuditJournal shared() { return GLOBAL; }

    /** 单条审计事件（字段不可变）。 */
    public static final class Entry {
        public final long seq;
        public final long at;
        public final String eventType;
        public final String ownerKey;
        public final String sessionId;
        public final String targetId;
        public final String action;
        public final String releaseReason;
        public final String detail;

        Entry(long seq, long at, String eventType, String ownerKey, String sessionId, String targetId,
              String action, String releaseReason, String detail) {
            this.seq = seq; this.at = at; this.eventType = safe(eventType); this.ownerKey = safe(ownerKey);
            this.sessionId = safe(sessionId); this.targetId = safe(targetId); this.action = safe(action);
            this.releaseReason = safe(releaseReason); this.detail = safe(detail);
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("seq", seq);
            o.addProperty("at", at);
            o.addProperty("eventType", eventType);
            o.addProperty("ownerKey", ownerKey);
            o.addProperty("sessionId", sessionId);
            o.addProperty("targetId", targetId);
            o.addProperty("action", action);
            o.addProperty("releaseReason", releaseReason);
            o.addProperty("detail", detail);
            return o;
        }

        private static String safe(String s) { return s == null ? "" : s; }
    }

    private final int capacity;
    private final ArrayDeque<Entry> ring = new ArrayDeque<Entry>();
    private long seq;
    private long total;

    public TabAuditJournal(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("容量必须为正整数");
        this.capacity = capacity;
    }

    public synchronized void record(String eventType, String ownerKey, String sessionId, String targetId,
                                    String action, String releaseReason, String detail, String url) {
        StringBuilder body = new StringBuilder(sanitize(detail));
        if (url != null && !url.trim().isEmpty()) {
            if (body.length() > 0) body.append(' ');
            body.append(BrowserAudit.maskUrl(url.trim()));
        }
        String clean = ActionEvent.redactSecrets(body.toString());
        if (clean.length() > MAX_DETAIL) clean = clean.substring(0, MAX_DETAIL);
        seq++;
        total++;
        ring.offerLast(new Entry(seq, System.currentTimeMillis(), eventType, ownerKey, sessionId, targetId,
                action, releaseReason, clean));
        while (ring.size() > capacity) ring.pollFirst();
    }

    private static String sanitize(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = URL_PATTERN.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(BrowserAudit.maskUrl(m.group())));
        m.appendTail(sb);
        return sb.toString();
    }

    /** 最近 limit 条（按时间先后排列，最新在最后）。 */
    public synchronized JsonArray recentJson(int limit) {
        JsonArray arr = new JsonArray();
        int take = Math.max(0, Math.min(limit, ring.size()));
        int skip = ring.size() - take;
        int i = 0;
        for (Entry e : ring) {
            if (i++ >= skip) arr.add(e.toJson());
        }
        return arr;
    }

    public synchronized List<Entry> snapshot() { return new ArrayList<Entry>(ring); }

    public synchronized int size() { return ring.size(); }

    public synchronized long totalCount() { return total; }

    public synchronized void clear() { ring.clear(); seq = 0; total = 0; }
}
