package com.minion.core.tools.browser;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 2.4.46 委托批：同页单写者。父会话和它委托的 browser 子 Agent 共用父的页面租约，两边同时写同一页会互相踩
 * （一方填到一半的表单被另一方提交、确认卡对应的页面已经变了）。有活跃委托的父会话名下，写动作进页之前先在这里占位：
 * 同一页（同一租约归属、同一页签）同一时刻只有一个 actor 在写，别人来写立刻被告知「没发出命令」，不排队等。
 *
 * <p>规矩：</p>
 * <ul>
 *   <li>不等待、不做 I/O：占位和释放各是一次 {@code ConcurrentHashMap.compute}，冲突当场返回 false。</li>
 *   <li>同一线程、同一个 actor 可以重复进入（流程里的步骤套在外面那一步里面），退出时逐层释放。</li>
 *   <li>别的线程、或者同一个线程上的别的 actor：一律进不来。计数减到零条目就从表里拿掉，不留空壳。</li>
 *   <li>键是「租约归属 + 页签」，不含 actor：父和子落在同一个键上才会互斥。归属、actor、页签任一为空就不拦
 *       （没有会话、没有目标作用域的调用照旧）。</li>
 * </ul>
 *
 * <p>纯内存、有界（每个正在写的页一条）、不依赖 CDP。生产里只在没有活跃委托的会话上完全不介入：调用方先问
 * {@link BrowserDelegationRegistry#hasActiveDelegationForOwner}。</p>
 */
public final class BrowserFamilyWriteGate {

    /** 进程里共用的一份：键里已经带了租约归属和页签，不同对话、不同页互不相干 */
    public static final BrowserFamilyWriteGate SHARED = new BrowserFamilyWriteGate();

    private static final class Holder {
        final Thread ownerThread;
        final String ownerActor;
        int depth = 1;

        Holder(Thread ownerThread, String ownerActor) {
            this.ownerThread = ownerThread;
            this.ownerActor = ownerActor;
        }
    }

    private final ConcurrentMap<String, Holder> holders = new ConcurrentHashMap<String, Holder>();

    public BrowserFamilyWriteGate() { }

    /**
     * 想在这一页上写：占到位子返回 true；这一页正被别的线程或别的 actor 写着返回 false（什么都不改）。
     * 归属、actor、页签任一空白直接返回 true（不拦）。
     */
    public boolean tryEnter(String ownerKey, String actorKey, String targetId) {
        if (blank(ownerKey) || blank(actorKey) || blank(targetId)) return true;
        final String key = key(ownerKey, targetId);
        final String actor = actorKey.trim();
        final boolean[] ok = {false};
        holders.compute(key, (k, old) -> {
            if (old == null) {
                ok[0] = true;
                return new Holder(Thread.currentThread(), actor);
            }
            if (old.ownerThread == Thread.currentThread() && actor.equals(old.ownerActor)) {
                old.depth++;
                ok[0] = true;
            }
            return old;
        });
        return ok[0];
    }

    /**
     * 这一页写完了：减一层，减到零条目移除。只有「当前线程 + 这个 actor」正持有这一页时才减；
     * 没占到位子的调用不要调（调用方只在 {@link #tryEnter} 成功之后的 finally 里调）。
     */
    public void exit(String ownerKey, String actorKey, String targetId) {
        if (blank(ownerKey) || blank(actorKey) || blank(targetId)) return;
        final String key = key(ownerKey, targetId);
        final String actor = actorKey.trim();
        holders.compute(key, (k, old) -> {
            if (old == null) return null;
            if (old.ownerThread != Thread.currentThread() || !actor.equals(old.ownerActor)) return old;
            old.depth--;
            return old.depth <= 0 ? null : old;
        });
    }

    /** 测试用：此刻还占着的页数（全部配对释放后是 0） */
    public int trackedKeysForTest() { return holders.size(); }

    private static String key(String ownerKey, String targetId) { return ownerKey.trim() + "\n" + targetId.trim(); }

    private static boolean blank(String s) { return s == null || s.trim().isEmpty(); }
}
