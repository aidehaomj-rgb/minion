package com.minion.core.tools.confirm;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 正在等待用户确认的会话计数（M4-B Needs You 聚合的 ConfirmGate 数据源）。
 *
 * <p>只在 {@link ConfirmGate} 真的把询问交给界面等待用户时登记（自动批准、非交互拒绝不计）；
 * 按会话号计数，支持同一会话多个线程 / 多张确认卡；等待结束（正常、拒绝、撤销、中断）都在 finally 里注销。
 * 纯内存、线程安全，不保存任何确认正文（Needs You 只显示数量与类型，不泄露敏感内容）。</p>
 */
public final class ConfirmWaitRegistry {
    public interface Listener { void changed(); }

    private static final ConcurrentHashMap<String, Integer> PENDING = new ConcurrentHashMap<String, Integer>();
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<Listener>();

    private ConfirmWaitRegistry() { }

    /** 某个会话开始一次界面确认等待；空白会话号忽略（无会话门 / 非 GUI 调用） */
    public static void begin(String sessionId) {
        String id = normalize(sessionId);
        if (id.isEmpty()) return;
        final boolean[] changed = {false};
        PENDING.compute(id, (key, current) -> {
            int before = current == null ? 0 : current;
            int next = before >= Integer.MAX_VALUE ? before : before + 1;
            changed[0] = next != before;
            return next;
        });
        if (changed[0]) notifyListeners();
    }

    /** 某个会话一次等待结束（幂等：没有登记时什么都不做，不会出现负数） */
    public static void end(String sessionId) {
        String id = normalize(sessionId);
        if (id.isEmpty()) return;
        final boolean[] changed = {false};
        PENDING.compute(id, (key, current) -> {
            if (current == null || current <= 1) {
                changed[0] = current != null;
                return null;
            }
            changed[0] = true;
            return current - 1;
        });
        if (changed[0]) notifyListeners();
    }

    /** 指定会话此刻等待中的确认数；没有返回 0 */
    public static int pendingFor(String sessionId) {
        String id = normalize(sessionId);
        if (id.isEmpty()) return 0;
        Integer count = PENDING.get(id);
        return count == null ? 0 : Math.max(0, count);
    }

    /** 所有等待中的会话快照（会话号 → 数量）；只读副本 */
    public static Map<String, Integer> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<String, Integer>(PENDING));
    }

    public static void addListener(Listener listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    /** 单测清理用（生产没有调用点；等待结束都会自行注销） */
    static void resetForTests() {
        boolean had = !PENDING.isEmpty();
        PENDING.clear();
        if (had) notifyListeners();
    }

    private static String normalize(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static void notifyListeners() {
        for (Listener listener : LISTENERS) {
            try { listener.changed(); }
            catch (Throwable ignored) { /* 聚合刷新失败不得影响确认流程 */ }
        }
    }
}
