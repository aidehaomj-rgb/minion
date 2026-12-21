package com.minion.core.llm;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 缓存打破检测（开发说明 v2.4 §1.1，cost.cachebreak.detect 默认 true）。
 *
 * <p>调用前：对稳定前缀（system 串 + 工具 schema 串）做 SHA-256 记录模型名。
 * 调用后：仅在同一模型且相邻两次响应都明确提供缓存字段时比较——本次 cacheHit
 * &lt; 上次×95% 且绝对降幅 ≥2000 token 记一次 break；字段缺失是 unknown 不按 0 触发；
 * 模型变化重置基线。归因：前缀 hash 变→「客户端变更」；未变且距上次 &gt;1h→「缓存 TTL
 * 过期」；&gt;5min→「短 TTL 过期」；否则「服务端原因」。microcompact 主动清理可经
 * {@link #expectBreak} 预约标记避免误报。
 */
public final class PromptCacheBreakDetector {

    /** 一次 break 事件（供 /cost verbose 与会话事件日志展示） */
    public static final class Break {
        public final long at;
        public final long prevHit, hit;
        public final String cause;
        Break(long at, long prevHit, long hit, String cause) {
            this.at = at; this.prevHit = prevHit; this.hit = hit; this.cause = cause;
        }
    }

    private String lastModel;
    private String lastPrefixHash;
    private long lastHit = -1;
    private long lastRequestAt;
    private final List<Break> breaks = new ArrayList<Break>();
    /** microcompact / 压缩前预约的「预期打破」标记：只对紧接着的下一次带缓存字段的响应生效 */
    private boolean breakExpected;

    /** 稳定前缀相对上一轮请求变了时的归因文案（界面时间轴直接复用） */
    public static final String PREFIX_CHANGED_CAUSE = "客户端变更（稳定前缀变化）";

    /** 兼容旧调用：单段前缀按 system 归因。 */
    public synchronized void beforeRequest(String model, String stablePrefix) {
        beforeRequest(model,stablePrefix,"","");
    }
    /** 三段独立哈希，缓存下降时能定位到 system、项目上下文或工具表。 */
    public synchronized void beforeRequest(String model,String system,String projectContext,String tools) {
        String systemHash=sha256(system==null?"":system),projectHash=sha256(projectContext==null?"":projectContext),toolsHash=sha256(tools==null?"":tools);
        notePrefix(sha256(systemHash+projectHash+toolsHash));
        this.lastPrefixHash=sha256(systemHash+projectHash+toolsHash);
        if(prefixChanged) {
            List<String> changed=new ArrayList<String>();
            if(lastSystemHash!=null&&!lastSystemHash.equals(systemHash))changed.add("systemHash");
            if(lastProjectHash!=null&&!lastProjectHash.equals(projectHash))changed.add("projectCtxHash");
            if(lastToolsHash!=null&&!lastToolsHash.equals(toolsHash))changed.add("toolsHash");
            prefixCause="客户端变更（"+String.join("/",changed)+"）";
        } else prefixCause=null;
        lastSystemHash=systemHash;lastProjectHash=projectHash;lastToolsHash=toolsHash;
        if(model==null||!model.equals(lastModel)){lastModel=model;lastHit=-1;}
    }
    private String lastSystemHash,lastProjectHash,lastToolsHash,prefixCause;

    /** microcompact / 压缩 / 显式清理前预约：紧接着的响应若出现缓存命中下降，视为预期，不记事件 */
    public synchronized void expectBreak() { breakExpected = true; }

    /** 调用后判定；返回本次归因的 break（未触发返回 null） */
    public synchronized Break afterResponse(Usage usage, long now) {
        if (usage == null || usage.estimated) return null;
        if (!usage.cacheReported) {   // unknown：不按 0 触发，但推进时间基线
            lastRequestAt = now;
            lastHit = -1;
            return null;
        }
        Break detected = null;
        // 预约只管这一次响应：以前 breakExpected 只在真的检测到打破时才复位，预约后没发生打破的话，
        // 下一次真正的打破会被当成“预期”吞掉（2026-12-01 审查）
        boolean expected = breakExpected;
        breakExpected = false;
        if (lastHit >= 0 && usage.cacheHitTokens < lastHit * 0.95
                && lastHit - usage.cacheHitTokens >= 2000) {
            if (!expected) {
                detected = new Break(now, lastHit, usage.cacheHitTokens, attribute(now));
                breaks.add(detected);
            }
        }
        lastHit = usage.cacheHitTokens;
        lastRequestAt = now;
        return detected;
    }

    private String attribute(long now) {
        long gap = now - lastRequestAt;
        // hash 变化判定由调用方对比（beforeRequest 已更新）——此处用「上次前缀 hash 与
        // 本次是否相同」需要双份保存；简化：保留双 hash（prevPrefixHash）
        if (prefixChanged) return prefixCause==null?PREFIX_CHANGED_CAUSE:prefixCause;
        if (gap > 3600_000L) return "缓存 TTL 过期（>1h 未请求）";
        if (gap > 300_000L) return "短 TTL 过期（>5min 未请求）";
        return "服务端原因";
    }

    private boolean prefixChanged;
    private String prevPrefixHash;
    /** 自上次取走以来稳定前缀是否变过（见 consumePrefixChange，取走即清零） */
    private boolean changedSinceLastTake;

    /** beforeRequest 内部调用的双 hash 记录（attribute 用） */
    synchronized void notePrefix(String hash) {
        prefixChanged = prevPrefixHash != null && !prevPrefixHash.equals(hash);
        changedSinceLastTake |= prefixChanged;
        prevPrefixHash = hash;
    }

    public synchronized List<Break> breaks() { return new ArrayList<Break>(breaks); }

    /** 自上一次取走以来，稳定前缀是否变过（W18 时间轴逐轮标注用；只读判定状态）。重试的后续尝试没再变也不丢；取走即清零 */
    public synchronized boolean consumePrefixChange() {
        boolean changed = changedSinceLastTake;
        changedSinceLastTake = false;
        return changed;
    }

    private static String sha256(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
