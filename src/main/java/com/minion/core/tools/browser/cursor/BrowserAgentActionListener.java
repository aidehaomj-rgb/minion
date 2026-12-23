package com.minion.core.tools.browser.cursor;

/**
 * 工作区可视化光标的订阅方（界面侧，见 {@link BrowserAgentActionHub#subscribe}）。
 *
 * <p>回调在 hub 自己的守护线程上按 {@link BrowserAgentActionEvent#seq} 顺序调用，<b>不拿</b>浏览器会话锁、浏览器锁，
 * 也不是发动作的那条线程。回调里不要调 {@code BrowserSession} 的 synchronized 方法（会和正在跑的动作互相等），
 * 界面更新请自己投递到界面线程，并在真正应用之前再按代次过滤一次（{@link BrowserAgentActionFilter}）。
 * 抛出的异常只计数（{@link BrowserAgentActionHub.Subscription#listenerErrors()}），不会传回动作线程。</p>
 */
public interface BrowserAgentActionListener {
    void onAgentAction(BrowserAgentActionEvent event);
}
