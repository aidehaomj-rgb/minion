package com.minion.gui.plugin;

import com.minion.core.diagnostics.DiagnosticLog;
import javafx.application.Platform;

import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * 插件界面的后台小件（2026-12-07 W9）：扫盘、解压、健康检查（要算整包的 SHA-256）、克隆市场都在后台线程上跑，
 * 结果回到界面线程再动控件——界面线程上不读盘。
 */
final class PluginTasks {

    private PluginTasks() { }

    /**
     * work 在后台线程上跑，结果回到界面线程交给 onFx；work 抛了异常时交给 onFx 的是 null（异常文案由调用方决定怎么显示）。
     * 不管后台步骤怎么失败的都一定回到界面线程收尾：面板靠这一步把置灰的按钮恢复回来。
     * 调用方自己负责「一次只跑一个」：这里不排队，也不合并。
     */
    static <T> void run(final Callable<T> work, final Consumer<T> onFx) {
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                T result = null;
                try {
                    result = work.call();
                } catch (Exception ignored) { /* 结果按 null 带回去 */ }
                catch (Error serious) {      // 不吞掉不记：只是记一笔，照样回到界面线程收尾
                    DiagnosticLog.error("plugins", "插件界面的后台步骤出错: " + serious);
                }
                final T outcome = result;
                Platform.runLater(new Runnable() {
                    @Override public void run() { onFx.accept(outcome); }
                });
            }
        }, "minion-plugin-ui");
        worker.setDaemon(true);
        worker.start();
    }

    /** 动作类的调用：work 返回一句结果，抛了异常就把异常变成一句「失败：…」，界面拿到的一定不是 null */
    static void message(final Callable<String> work, final Consumer<String> onFx) {
        PluginTasks.<String>run(() -> {
            try {
                return work.call();
            } catch (Exception e) {
                return "失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }, text -> onFx.accept(text == null ? "" : text));
    }
}
