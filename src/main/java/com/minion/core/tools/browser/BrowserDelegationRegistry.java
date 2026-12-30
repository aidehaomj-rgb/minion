package com.minion.core.tools.browser;

import com.minion.core.tools.confirm.ConfirmGate;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 2.4.46 委托批：正在执行的浏览器委托（纯内存、随进程消失）。
 *
 * <p>条目在子任务执行之前登记、子任务收尾时移除，所以子任务建工具注册表的那一刻按子会话号一定查得到；
 * 不靠线程传递（建注册表和派子任务的未必是同一个线程）。</p>
 *
 * <p>生产里只由 {@code ChildOrchestrationFacade} 登记和移除；{@link #clearForTest()} 只给测试隔离用。</p>
 */
public final class BrowserDelegationRegistry {

    /** 一次委托：委托本身，和给这个子的浏览器工具用的派生确认门（同一个实例也交给子 Agent 循环的外层检查） */
    public static final class Entry {
        public final BrowserDelegation delegation;
        public final ConfirmGate derivedGate;

        Entry(BrowserDelegation delegation, ConfirmGate derivedGate) {
            this.delegation = delegation;
            this.derivedGate = derivedGate;
        }
    }

    private static final ConcurrentMap<String, Entry> ENTRIES = new ConcurrentHashMap<String, Entry>();

    private BrowserDelegationRegistry() { }

    /** 登记一次委托（键是子会话号）；委托为 null 什么都不做 */
    public static synchronized void register(BrowserDelegation d, ConfirmGate derivedGate) {
        if (d == null) return;
        ENTRIES.put(d.childSessionId, new Entry(d, derivedGate));
    }

    /** 子任务结束了：移除它的委托。没有就什么都不做 */
    public static void remove(String childSessionId) {
        if (childSessionId == null || childSessionId.trim().isEmpty()) return;
        ENTRIES.remove(childSessionId.trim());
    }

    /** 根会话没了（关闭、删除）时把它名下还挂着的委托一起收走：只按租约归属精确相等，不碰别的会话。
     *  不去动写门里正被持有的占位——正在写的那个线程照旧由自己的 finally 释放；这里只让之后的调用不再进写门 */
    public static void removeFamilyForOwner(String ownerKey) {
        if (ownerKey == null || ownerKey.trim().isEmpty()) return;
        String owner = ownerKey.trim();
        for (java.util.Map.Entry<String, Entry> e : ENTRIES.entrySet())
            if (e.getValue() != null && e.getValue().delegation != null && owner.equals(e.getValue().delegation.leaseOwnerKey))
                ENTRIES.remove(e.getKey());
    }

    /** 这个子会话的委托；子会话号空白或没有委托是 null */
    public static Entry find(String childSessionId) {
        if (childSessionId == null || childSessionId.trim().isEmpty()) return null;
        return ENTRIES.get(childSessionId.trim());
    }

    /** 这个子会话的派生确认门；没有委托是 null */
    public static ConfirmGate derivedGateFor(String childSessionId) {
        Entry e = find(childSessionId);
        return e == null ? null : e.derivedGate;
    }

    /** 这个会话名下有没有正在执行的委托子（子任务执行期间为 true）。只做精确相等：「s1」不会匹配「s10」或「s1-agent2」 */
    public static boolean hasActiveDelegationForOwner(String ownerKey) {
        if (ownerKey == null || ownerKey.trim().isEmpty()) return false;
        String owner = ownerKey.trim();
        for (Entry e : ENTRIES.values())
            if (e != null && e.delegation != null && owner.equals(e.delegation.leaseOwnerKey)) return true;
        return false;
    }

    /** 这个会话自己是不是一个正在执行的委托子（防子再委托） */
    public static boolean hasActiveDelegationForSession(String sessionId) {
        return find(sessionId) != null;
    }

    /** 测试用：此刻登记着的委托数 */
    public static int sizeForTest() { return ENTRIES.size(); }

    /** 测试隔离用；生产禁止调用 */
    public static void clearForTest() { ENTRIES.clear(); }
}
