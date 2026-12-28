package com.minion.gui.command;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.llm.ModelErrorAdvisor;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserSiteStore;
import com.minion.core.tools.plugin.BrowserConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 2.4.44 M8：/sites list 末尾追加的「站点健康摘要」（纯只读）。
 *
 * <p>只输出计数、布尔与脱敏 host：不打印 selector 表达式、paths 值、notes、entryUrl 的 query、Cookie 或页面文本，
 * 也不编造任何未实测的 selector 档案。不改原 sitesList 的任何一行。</p>
 */
public final class SitesHealthSummary {
    private SitesHealthSummary() { }

    public static String render(List<BrowserSite> sites, BrowserConfig cfg) {
        return render(sites, cfg, null);
    }

    /** 带档案目录取原始 JSON 时把 truthUrlContains 等真值键的「是否存在」也算上（只输出布尔，不输出值） */
    public static String render(List<BrowserSite> sites, BrowserConfig cfg, BrowserSiteStore store) {
        BrowserConfig c = cfg == null ? new BrowserConfig() : cfg;
        int count = sites == null ? 0 : sites.size();
        StringBuilder sb = new StringBuilder("站点健康摘要：站点档案总数=").append(count)
                .append("；浏览器启用=").append(c.enabled)
                .append("；文件回执(fileReceiptEnabled)=").append(c.fileReceiptEnabled)
                .append("；业务真值回执(truthReceiptEnabled)=").append(c.truthReceiptEnabled);
        if (sites == null || sites.isEmpty()) {
            sb.append("\n  暂无已保存站点档案，可在浏览器打开站点后用 site_save 保存");
            return sb.toString();
        }
        for (BrowserSite site : sites) {
            if (site == null) continue;
            int pathCount = site.paths == null ? 0 : site.paths.size();
            int selectorCount = site.selectors == null ? 0 : site.selectors.size();
            boolean truthMarker = hasTruthMarkerInFile(store == null ? null : store.fileOf(site.id));
            sb.append("\n  - id=").append(clean(site.id, 40))
                    .append(" name=").append(clean(site.name, 40))
                    .append(" host=").append(hostsOf(site.origins))
                    .append(" 选择器: paths=").append(pathCount).append(" selectors=").append(selectorCount)
                    .append(" 已配选择器=").append(pathCount > 0 || selectorCount > 0)
                    .append(" 真值标记(truthUrlContains等)=").append(truthMarker);
        }
        return sb.toString();
    }

    /** 地址只保留 host[:port]：去 scheme、userinfo（含口令）、path、query、fragment */
    static String hostOnly(String origin) {
        if (origin == null) return "";
        String s = origin.trim();
        int scheme = s.indexOf("://");
        String rest = scheme >= 0 ? s.substring(scheme + 3) : s;
        int at = rest.lastIndexOf('@');
        if (at >= 0) rest = rest.substring(at + 1);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char ch = rest.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#' || ch == '\\' || Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                end = i;
                break;
            }
        }
        return rest.substring(0, end).trim();
    }

    static String hostsOf(List<String> origins) {
        if (origins == null || origins.isEmpty()) return "-";
        Set<String> hosts = new LinkedHashSet<String>();
        for (String origin : origins) {
            String host = hostOnly(origin);
            if (!host.isEmpty()) hosts.add(host);
        }
        if (hosts.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String h : hosts) {
            if (shown++ >= 8) { sb.append("等").append(hosts.size()).append("个源"); break; }
            if (sb.length() > 0) sb.append(",");
            sb.append(h);
        }
        return sb.toString();
    }

    private static boolean hasTruthMarkerInFile(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) return false;
            com.google.gson.JsonElement el = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            if (!el.isJsonObject()) return false;
            JsonObject obj = el.getAsJsonObject();
            if (truthKeyPresent(obj)) return true;
            return obj.has("truth") && obj.get("truth").isJsonObject() && truthKeyPresent(obj.getAsJsonObject("truth"));
        } catch (Exception unreadable) {
            return false;
        }
    }

    private static boolean truthKeyPresent(JsonObject obj) {
        for (String key : new String[]{"truthUrlContains", "truthSuccessText", "truthFailText"})
            if (obj.has(key) && !obj.get(key).isJsonNull() && obj.get(key).isJsonPrimitive()
                    && !obj.get(key).getAsString().trim().isEmpty()) return true;
        return false;
    }

    private static String clean(String raw, int max) {
        String masked = ModelErrorAdvisor.mask(raw == null ? "" : raw);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < masked.length() && out.length() < max + 8; i++) {
            char c = masked.charAt(i);
            if (Character.isISOControl(c) || (c >= '\u200B' && c <= '\u200F') || (c >= '\u202A' && c <= '\u202E')) {
                out.append(' ');
            } else if (Character.isWhitespace(c)) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') out.append(' ');
            } else {
                out.append(c);
            }
        }
        String s = out.toString().trim();
        return s.isEmpty() ? "-" : (s.length() > max ? s.substring(0, max - 1) + "…" : s);
    }
}
