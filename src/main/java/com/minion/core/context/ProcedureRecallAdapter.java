package com.minion.core.context;

import com.minion.core.tools.browser.BrowserFlow;
import com.minion.core.tools.browser.BrowserFlowStore;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserSiteStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 只读的流程召回（2.4.45 C1）：按当前要求在已有的浏览器流程里找「可能已有流程」，最多 {@link #MAX_HINTS} 条。
 * 只读流程的 id、名称、站点和备注，按站点别名、流程名称、备注做确定性匹配（分词与去重沿用记忆召回的同一套）；
 * 提示里只有流程 id、名称、站点、更新时间和匹配依据，步骤、输入值、地址里的查询参数一律不进入提示，也不会执行任何流程。
 */
public final class ProcedureRecallAdapter {
    public static final int MAX_HINTS = 2;

    public static final class ProcedureHint {
        public final String flowId, title, siteId, updatedAt, sourceHash, reason;
        ProcedureHint(String flowId, String title, String siteId, String updatedAt, String sourceHash, String reason) {
            this.flowId = flowId; this.title = title; this.siteId = siteId; this.updatedAt = updatedAt;
            this.sourceHash = sourceHash; this.reason = reason;
        }
        @Override public String toString() {
            return "flowId=" + flowId + " title=" + title + " siteId=" + siteId + " updatedAt=" + updatedAt
                    + " sourceHash=" + sourceHash + " reason=" + reason;
        }
    }

    private static final class Scored implements Comparable<Scored> {
        final ProcedureHint hint; final int score;
        Scored(ProcedureHint hint, int score) { this.hint = hint; this.score = score; }
        @Override public int compareTo(Scored other) {
            if (score != other.score) return Integer.compare(other.score, score);
            int byTime = String.valueOf(other.hint.updatedAt).compareTo(String.valueOf(hint.updatedAt));
            return byTime != 0 ? byTime : hint.flowId.compareTo(other.hint.flowId);
        }
    }

    private final BrowserFlowStore flows;
    private final BrowserSiteStore sites;

    public ProcedureRecallAdapter(BrowserFlowStore flows) { this(flows, null); }

    /** @param sites 用来取站点档案的名称和主机名做别名；null = 只按流程自己登记的站点 id 匹配 */
    public ProcedureRecallAdapter(BrowserFlowStore flows, BrowserSiteStore sites) {
        this.flows = flows; this.sites = sites;
    }

    /** @param limit 最多返回几条；超过 {@link #MAX_HINTS} 按 {@link #MAX_HINTS} 算 */
    public List<ProcedureHint> recall(MemoryRecallQuery query, int limit) {
        List<ProcedureHint> out = new ArrayList<ProcedureHint>();
        int max = limit < 0 ? MAX_HINTS : Math.min(limit, MAX_HINTS);
        if (max == 0 || query == null || query.isEmpty() || flows == null) return out;
        Set<String> units = new HashSet<String>();
        for (MemoryRecallQuery.Segment segment : query.segments()) units.addAll(LocalMemoryIndex.meaningfulQueryUnits(segment.text));
        if (units.isEmpty()) return out;
        List<BrowserFlow> stored;
        try { stored = flows.list(); } catch (RuntimeException unreadable) { return out; }
        List<Scored> scored = new ArrayList<Scored>();
        for (BrowserFlow flow : stored) {
            if (flow == null || flow.id == null || flow.id.trim().isEmpty()) continue;
            // 读不出或核不出内容的文件不提示：提示必须能对应到一份确实存在的流程文件
            String hash = hashOf(flows.fileOf(flow.id));
            if (hash == null) continue;
            Set<String> name = LocalMemoryIndex.meaningfulQueryUnits(flow.name), notes = LocalMemoryIndex.meaningfulQueryUnits(flow.notes);
            Set<String> aliases = siteAliases(flow.site);
            int siteHits = 0, nameHits = 0, noteHits = 0;
            for (String unit : units) {
                if (aliases.contains(unit)) siteHits++;
                if (name.contains(unit)) nameHits++;
                if (notes.contains(unit)) noteHits++;
            }
            // 只在备注里擦到一个词不算相关；备注命中再多也排在同站点/同名称的流程之后
            if (siteHits == 0 && nameHits == 0 && noteHits < 2) continue;
            StringBuilder reason = new StringBuilder();
            if (siteHits > 0) reason.append("站点别名");
            if (nameHits > 0) reason.append(reason.length() > 0 ? "+" : "").append("流程名称");
            if (noteHits > 0) reason.append(reason.length() > 0 ? "+" : "").append("流程备注");
            scored.add(new Scored(new ProcedureHint(flow.id, String.valueOf(flow.name), String.valueOf(flow.site),
                    String.valueOf(flow.updatedAt), hash, reason.toString()), siteHits * 3 + nameHits * 2 + Math.min(noteHits, 2)));
        }
        Collections.sort(scored);
        for (Scored s : scored) { if (out.size() >= max) break; out.add(s.hint); }
        return out;
    }

    private Set<String> siteAliases(String siteId) {
        Set<String> out = new HashSet<String>();
        if (siteId == null || siteId.trim().isEmpty()) return out;
        out.addAll(LocalMemoryIndex.meaningfulQueryUnits(siteId));
        if (sites == null) return out;
        BrowserSite site;
        try { site = sites.get(siteId.trim()); } catch (RuntimeException unreadable) { return out; }
        if (site == null) return out;
        out.addAll(LocalMemoryIndex.meaningfulQueryUnits(site.name));
        for (String origin : site.origins) {
            // 只取主机名部分；地址里的路径和查询参数不是站点别名
            String host = origin == null ? "" : origin.replaceAll("^[a-zA-Z][a-zA-Z0-9+.-]*://", "").replaceAll("[/?#].*$", "");
            out.addAll(LocalMemoryIndex.meaningfulQueryUnits(host));
        }
        out.remove("com"); out.remove("www");
        return out;
    }

    private static String hashOf(Path file) {
        if (file == null) return null;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b & 0xff));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException | IOException | RuntimeException missing) { return null; }
    }

    /** 测试与诊断用：把提示写成进入提示词的那一句，不含步骤与输入值 */
    public static String promptLine(ProcedureHint hint) {
        return "[流程提示 " + hint.flowId + " / " + hint.title + " / 站点 " + hint.siteId + " / 更新 " + hint.updatedAt + " / 依据 " + hint.reason
                + "] 可能已有流程 " + hint.flowId + "；先 flow_get 核对，再决定是否 flow_run。";
    }
}
