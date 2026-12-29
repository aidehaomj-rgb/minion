package com.minion.core.tools.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** 一个页签所在的窗口，和这个窗口是怎么来的 */
final class WindowBinding {
    /** 浏览器给的窗口号；还解析不出来时是空串 */
    final String windowId;
    final String targetId;
    /** 建出这个窗口的对话；不是对话建的是空串 */
    final String ownerKey;
    /** 打开它的那个页签（window.open 的 opener）；没有是空串 */
    final String openerTargetId;
    /** 是不是模型用 new_tab(newWindow=true) 建的 */
    final boolean agentCreated;
    /** 是不是用户自己的窗口：不是模型建的、也不是从某个页签弹出来的。只登记、不接管 */
    final boolean userOwned;

    WindowBinding(String windowId, String targetId, String ownerKey, String openerTargetId, boolean agentCreated, boolean userOwned) {
        this.windowId = windowId == null ? "" : windowId;
        this.targetId = targetId == null ? "" : targetId;
        this.ownerKey = ownerKey == null ? "" : ownerKey;
        this.openerTargetId = openerTargetId == null ? "" : openerTargetId;
        this.agentCreated = agentCreated;
        this.userOwned = agentCreated ? false : userOwned;
    }
}

/**
 * 页签 → 窗口的对照表（规格 35 的 A2）。只回答「这个页签在哪个窗口里、窗口是谁的」，是 {@link TabLeaseRegistry} 之外的补充：
 * 谁能操作哪个页签仍然只由页签租约决定（{@link BrowserSession#refuseForeignLease}），这里没有任何放行的能力，
 * 也没有「按窗口号切过去」的入口——别的对话知道 windowId 也操作不了别人的页签。
 *
 * <p>纯内存、不落盘；Chrome 断开时随会话一起清掉。监听线程（target 事件）和调用线程都会写，方法可以并发调。</p>
 */
final class BrowserWindowRegistry {
    private final ConcurrentMap<String, WindowBinding> byTarget = new ConcurrentHashMap<String, WindowBinding>();

    /**
     * 登记一个页签。同一个页签已经登记过时不新增第二条，只把这次新知道的信息补上：
     * 窗口号、归属、opener 哪个原来空着就用这次的；agentCreated / userOwned 两边只要有一边认过就算。
     * 返回登记之后的那一条
     */
    synchronized WindowBinding register(String windowId, String targetId, String ownerKey, String openerTargetId,
                                        boolean agentCreated, boolean userOwned) {
        if (targetId == null || targetId.trim().isEmpty()) return null;
        WindowBinding old = byTarget.get(targetId);
        WindowBinding merged = new WindowBinding(pick(old == null ? "" : old.windowId, windowId), targetId,
                pick(old == null ? "" : old.ownerKey, ownerKey), pick(old == null ? "" : old.openerTargetId, openerTargetId),
                agentCreated || old != null && old.agentCreated, userOwned || old != null && old.userOwned);
        byTarget.put(targetId, merged);
        return merged;
    }

    /** 后来才知道某个页签的窗口号（Browser.getWindowForTarget 的结果）：补到它那一条上 */
    WindowBinding attachWindow(String targetId, String windowId) {
        if (targetId == null || windowId == null || windowId.isEmpty()) return ofTarget(targetId);
        return register(windowId, targetId, "", "", false, false);
    }

    /** 某个对话开始用这个页签（句柄绑上去）：记下归属；从这一刻起它不再是「用户自己的窗口」 */
    synchronized WindowBinding claim(String targetId, String ownerKey) {
        if (targetId == null || targetId.trim().isEmpty()) return null;
        WindowBinding old = byTarget.get(targetId);
        if (old == null) return register("", targetId, ownerKey, "", false, false);
        WindowBinding claimed = new WindowBinding(old.windowId, targetId, pick(old.ownerKey, ownerKey), old.openerTargetId, old.agentCreated, false);
        byTarget.put(targetId, claimed);
        return claimed;
    }

    WindowBinding ofTarget(String targetId) {
        return targetId == null ? null : byTarget.get(targetId);
    }

    String windowIdOf(String targetId) {
        WindowBinding binding = ofTarget(targetId);
        return binding == null ? "" : binding.windowId;
    }

    /** 页签关了：它的那一条跟着清掉。返回被清掉的那一条（本来就没有时是 null） */
    synchronized WindowBinding closed(String targetId) {
        return targetId == null ? null : byTarget.remove(targetId);
    }

    List<WindowBinding> snapshot() {
        List<WindowBinding> out = new ArrayList<WindowBinding>();
        for (WindowBinding binding : byTarget.values()) out.add(binding);
        return out;
    }

    int size() { return byTarget.size(); }

    void clear() { byTarget.clear(); }

    private static String pick(String old, String fresh) { return fresh == null || fresh.isEmpty() ? old == null ? "" : old : fresh; }
}
