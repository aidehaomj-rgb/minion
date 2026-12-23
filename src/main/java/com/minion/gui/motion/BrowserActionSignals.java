package com.minion.gui.motion;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** 浏览器智能体动作只读信号：true=动作事件活跃，false=人工接管等立即让路。回调可能在非 FX 线程触发。 */
public final class BrowserActionSignals {

    private static final CopyOnWriteArrayList<Consumer<Boolean>> LISTENERS = new CopyOnWriteArrayList<Consumer<Boolean>>();

    private BrowserActionSignals() { }

    public static void add(Consumer<Boolean> listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void remove(Consumer<Boolean> listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    public static void fire(boolean active) {
        for (Consumer<Boolean> listener : LISTENERS) {
            try {
                listener.accept(active);
            } catch (Throwable ignored) {
                // 装饰信号异常不影响浏览器控制链路
            }
        }
    }
}
