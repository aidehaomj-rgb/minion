package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 面板「弹窗与文件」抽屉的数据源（M4-A，2026-12-20）：最多保留 50 条弹窗 / 下载活动，按 guid / 会话去重。
 *
 * <p>弹窗条目记来源地址（沿用 {@link BrowserAudit#maskUrl} 脱敏）、类型 / 内容摘要（去控制符、压缩空白、截断 200 字，
 * 不记 prompt 输入内容）和应答者（{@code agent} / {@code user}）与结果；下载条目按 guid 合并开始 / 进度 / 核验状态，
 * 留下文件路径供面板「打开所在目录」（仅用户点击时触发）。纯 Java，事件回调线程可直接调用（方法同步、很快）。</p>
 */
public final class BrowserActivityFeed {
    public static final int MAX_ENTRIES = 50;
    public static final int MAX_MESSAGE = 200;
    public static final int MAX_TITLE = 80;

    public static final class Entry {
        public final String kind, id, source, title, message, responder, result, status, path;
        public final long at;
        Entry(String kind, String id, String source, String title, String message,
              String responder, String result, String status, String path, long at) {
            this.kind = kind;
            this.id = id == null ? "" : id;
            this.source = source == null ? "" : source;
            this.title = title == null ? "" : title;
            this.message = message == null ? "" : message;
            this.responder = responder == null ? "" : responder;
            this.result = result == null ? "" : result;
            this.status = status == null ? "" : status;
            this.path = path == null ? "" : path;
            this.at = at;
        }

        public boolean isDialog() { return "dialog".equals(kind); }
        public boolean isDownload() { return "download".equals(kind); }
        public boolean canOpenFolder() { return isDownload() && path != null && !path.trim().isEmpty(); }

        /** 抽屉里展示的一行（多行文本）：来源、内容 / 状态、agent/user 应答结果 */
        public String displayText() {
            StringBuilder out = new StringBuilder(isDialog() ? "[弹窗]" : "[文件]");
            if (!source.isEmpty()) out.append(" 来源：").append(source);
            if (isDialog()) {
                out.append(' ').append(title.isEmpty() ? "dialog" : title);
                if (!message.isEmpty()) out.append("：").append(message);
                out.append("；应答：").append(responder.isEmpty() ? "待处理" : responder)
                        .append(result.isEmpty() ? "" : " / " + result);
                if ("open".equals(status)) out.append("（待处理）");
            } else {
                out.append(' ').append(title.isEmpty() ? "下载" : title);
                if (!status.isEmpty()) out.append("；状态：").append(status);
                if (!path.isEmpty()) out.append("；位置：").append(path);
            }
            return out.toString();
        }

        JsonObject toJson() {
            JsonObject out = new JsonObject();
            out.addProperty("kind", kind); out.addProperty("id", id);
            out.addProperty("source", source); out.addProperty("title", title);
            out.addProperty("message", message); out.addProperty("responder", responder);
            out.addProperty("result", result); out.addProperty("status", status);
            out.addProperty("path", path); out.addProperty("at", at);
            return out;
        }
    }

    private final List<Entry> entries = new ArrayList<Entry>();
    private final Map<String, Entry> pendingDialogs = new HashMap<String, Entry>();
    private final Map<String, Entry> downloads = new HashMap<String, Entry>();
    private long sequence;

    /** 弹窗出现：同一会话的同一个待处理弹窗不重复记；内容只留脱敏摘要 */
    public synchronized void dialogOpened(String sessionKey, String url, String type, String message) {
        String session = sessionKey == null ? "" : sessionKey;
        Entry pending = pendingDialogs.get(session);
        if (pending != null && pending.title.equals(clean(type, MAX_TITLE)) && pending.message.equals(clean(message, MAX_MESSAGE)))
            return;
        Entry entry = new Entry("dialog", "dialog-" + (++sequence), BrowserAudit.maskUrl(url == null ? "" : url),
                clean(type, MAX_TITLE), clean(message, MAX_MESSAGE), "", "", "open", "", System.currentTimeMillis());
        add(entry);
        pendingDialogs.put(session, entry);
    }

    /** 弹窗由 agent（工具动作或自动策略）应答；传入弹窗信息以防打开事件还没到 */
    public synchronized void dialogAnswered(String sessionKey, String url, String type, String message,
                                            String responder, String result) {
        String session = sessionKey == null ? "" : sessionKey;
        Entry previous = pendingDialogs.remove(session);
        String source = previous != null && !previous.source.isEmpty()
                ? previous.source : BrowserAudit.maskUrl(url == null ? "" : url);
        String title = previous != null && !previous.title.isEmpty() ? previous.title : clean(type, MAX_TITLE);
        String content = previous != null && !previous.message.isEmpty() ? previous.message : clean(message, MAX_MESSAGE);
        Entry answered = new Entry("dialog", previous == null ? "dialog-" + (++sequence) : previous.id,
                source, title, content, clean(responder, 20).toLowerCase(Locale.ROOT),
                clean(result, 40), "answered", "", System.currentTimeMillis());
        replace(previous, answered);
    }

    /** 弹窗关闭事件：若还没有被 agent 应答过，按 user 关闭记；result 是 CDP 的 true/false */
    public synchronized void dialogClosed(String sessionKey, String result) {
        String session = sessionKey == null ? "" : sessionKey;
        Entry previous = pendingDialogs.remove(session);
        if (previous == null) return;   // 已经由 agent 应答过，不重复记
        String responded = previous.responder.isEmpty() ? "user" : previous.responder;
        String outcome = previous.result.isEmpty() ? ("true".equalsIgnoreCase(String.valueOf(result).trim()) ? "accept" : "dismiss") : previous.result;
        Entry closed = new Entry("dialog", previous.id, previous.source, previous.title, previous.message,
                responded, outcome, "answered", "", System.currentTimeMillis());
        replace(previous, closed);
    }

    /** 下载开始 / 进度 / 核验：按 guid 合并成一条，不重复记 */
    public synchronized void recordDownload(String guid, String url, String fileName, String state, String filePath) {
        String key = guid == null ? "" : guid.trim();
        if (key.isEmpty()) key = "download-" + (++sequence);
        Entry previous = downloads.get(key);
        String source = previous != null && !previous.source.isEmpty() ? previous.source : BrowserAudit.maskUrl(url == null ? "" : url);
        String title = clean(fileName, MAX_TITLE);
        if (title.isEmpty() && previous != null) title = previous.title;
        if (title.isEmpty()) title = "下载";
        String status = clean(downloadState(state), 40);
        if (status.isEmpty() && previous != null) status = previous.status;
        String path = filePath == null ? "" : filePath.trim();
        if (path.isEmpty() && previous != null) path = previous.path;
        Entry updated = new Entry("download", key, source, title, "", "", "", status, path, System.currentTimeMillis());
        if (previous == null) {
            downloads.put(key, updated);
            add(updated);
        } else {
            downloads.put(key, updated);
            replace(previous, updated);
        }
    }

    static String downloadState(String state) {
        if (state == null) return "";
        String s = state.trim();
        if ("inProgress".equalsIgnoreCase(s)) return "下载中";
        if ("completed".equalsIgnoreCase(s)) return "已完成";
        if ("canceled".equalsIgnoreCase(s) || "cancelled".equalsIgnoreCase(s)) return "已取消";
        if ("failed".equalsIgnoreCase(s)) return "失败";
        if ("unknown".equalsIgnoreCase(s)) return "未知";
        return s;
    }

    public synchronized List<Entry> entries() {
        List<Entry> copy = new ArrayList<Entry>(entries);
        Collections.reverse(copy);   // 最新的在最上面
        return Collections.unmodifiableList(copy);
    }

    public synchronized int size() { return entries.size(); }

    public synchronized void clear() {
        entries.clear();
        pendingDialogs.clear();
        downloads.clear();
    }

    public synchronized JsonArray toJson() {
        JsonArray out = new JsonArray();
        for (Entry entry : entries()) out.add(entry.toJson());
        return out;
    }

    private void add(Entry entry) {
        entries.add(entry);
        while (entries.size() > MAX_ENTRIES) {
            Entry gone = entries.remove(0);
            if (gone.isDialog()) {
                Iterator<Map.Entry<String, Entry>> it = pendingDialogs.entrySet().iterator();
                while (it.hasNext()) {
                    if (it.next().getValue() == gone) it.remove();
                }
            } else if (gone.isDownload()) {
                if (downloads.get(gone.id) == gone) downloads.remove(gone.id);
            }
        }
    }

    private void replace(Entry previous, Entry updated) {
        if (previous == null) { add(updated); return; }
        int at = -1;
        for (int i = 0; i < entries.size(); i++) if (entries.get(i) == previous) { at = i; break; }
        if (at >= 0) entries.set(at, updated);
        else add(updated);
    }

    private static String clean(String raw, int max) {
        if (raw == null) return "";
        String s = raw.replaceAll("[\\p{Cc}\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]", " ")
                .replaceAll("\\s+", " ").trim();
        if (s.length() <= max) return s;
        int end = Math.max(0, max - 1);
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }
}
