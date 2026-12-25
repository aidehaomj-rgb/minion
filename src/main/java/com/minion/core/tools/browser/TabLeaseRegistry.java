package com.minion.core.tools.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 页签租约表（浏览器对标优化 P0-1，2026-12-25）：哪个对话此刻专属用哪个页签。纯内存、不落盘。
 * 持有者（ownerKey）是建浏览器工具时登记的会话号；没有会话号的句柄（测试里的固定会话、无界面模式）不登记租约。
 *
 * <p>一个持有者同一时刻只有一张租约——换页签（new_tab / switch_tab / 显式 targetId）就是换租约；
 * 一个页签同一时刻最多一个持有者。条目数不超过 {@code browser.maxTabLeases}；目标页签关掉了、持有者放开之后条目就删，表不会只增不减。</p>
 */
public final class TabLeaseRegistry {
    /** 一张租约 */
    public static final class Lease {
        public final String targetId;
        public final String ownerKey;
        public final long createdAt;
        private volatile long lastUsedAt;
        Lease(String targetId, String ownerKey, long now) {
            this.targetId = targetId; this.ownerKey = ownerKey; this.createdAt = now; this.lastUsedAt = now;
        }
        public long lastUsedAt() { return lastUsedAt; }
    }

    private final ConcurrentMap<String, Lease> byTarget = new ConcurrentHashMap<String, Lease>();
    private final ConcurrentMap<String, String> targetByOwner = new ConcurrentHashMap<String, String>();

    /**
     * 把持有者的租约指到一个页签上。页签已经属于别的持有者：返回 false，什么也不改。
     * 持有者原来在别的页签上有租约：那张让出来（换页签就是换租约）。
     */
    public boolean bind(String ownerKey, String targetId) {
        if (blank(ownerKey) || blank(targetId)) return false;
        synchronized (this) {
            Lease other = byTarget.get(targetId);
            if (other != null && !other.ownerKey.equals(ownerKey)) return false;
            String previous = targetByOwner.get(ownerKey);
            if (previous != null && !previous.equals(targetId)) byTarget.remove(previous);
            Lease mine = byTarget.get(targetId);
            byTarget.put(targetId, mine == null ? new Lease(targetId, ownerKey, System.currentTimeMillis()) : mine);
            targetByOwner.put(ownerKey, targetId);
            return true;
        }
    }

    /** 这个页签属于谁；没有租约为 null */
    public String ownerOf(String targetId) {
        if (blank(targetId)) return null;
        Lease lease = byTarget.get(targetId);
        return lease == null ? null : lease.ownerKey;
    }

    /** 这个持有者此刻租着的页签；没有为 null */
    public String targetOf(String ownerKey) {
        if (blank(ownerKey)) return null;
        return targetByOwner.get(ownerKey);
    }

    /** 这个页签是不是别人的租约页（持有者为空的调用看谁都是别人） */
    public boolean leasedByOther(String ownerKey, String targetId) {
        String holder = ownerOf(targetId);
        return holder != null && (blank(ownerKey) || !holder.equals(ownerKey));
    }

    /** 持有者刚刚用过它的页签 */
    public void touch(String ownerKey) {
        if (blank(ownerKey)) return;
        String targetId = targetByOwner.get(ownerKey);
        if (targetId == null) return;
        Lease lease = byTarget.get(targetId);
        if (lease != null) lease.lastUsedAt = System.currentTimeMillis();
    }

    /** 持有者放开租约；有没有放开 */
    public boolean release(String ownerKey) {
        if (blank(ownerKey)) return false;
        synchronized (this) {
            String targetId = targetByOwner.remove(ownerKey);
            if (targetId == null) return false;
            Lease lease = byTarget.get(targetId);
            if (lease != null && lease.ownerKey.equals(ownerKey)) byTarget.remove(targetId);
            return true;
        }
    }

    /** 页签没了（关掉了）：它的租约作废 */
    public boolean releaseTarget(String targetId) {
        if (blank(targetId)) return false;
        synchronized (this) {
            Lease lease = byTarget.remove(targetId);
            if (lease == null) return false;
            targetByOwner.remove(lease.ownerKey);
            return true;
        }
    }

    /** 现在有几张租约 */
    public int size() { return byTarget.size(); }

    /** 全部租约的一份快照 */
    public List<Lease> snapshot() { return new ArrayList<Lease>(byTarget.values()); }

    /** 有界清理：页签已经不在了的租约删掉（{@code alive} 说这个 targetId 还在不在） */
    public void retain(java.util.function.Predicate<String> alive) {
        for (Lease lease : byTarget.values())
            if (!alive.test(lease.targetId)) releaseTarget(lease.targetId);
    }

    /** 全部清掉（会话放弃时） */
    public void clear() {
        synchronized (this) { byTarget.clear(); targetByOwner.clear(); }
    }

    private static boolean blank(String s) { return s == null || s.trim().isEmpty(); }
}
