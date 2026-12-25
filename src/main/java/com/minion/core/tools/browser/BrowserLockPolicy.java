package com.minion.core.tools.browser;

import com.minion.core.tools.plugin.BrowserConfig;

/**
 * 浏览器调用在执行守卫里怎么上锁（浏览器对标优化 P0-2，2026-12-25）。守卫是每个对话一份、拿不到浏览器插件的配置，
 * 所以由 {@code BrowserSession} 每次连上浏览器之后把「配置对象 + 是不是扁平模式」放在这里；守卫现读。
 *
 * <p>按页签分条带要同时满足两条：tools.json 的 {@code browser.lockMode} 是 tabStripe（或没写），
 * 并且这次连的是浏览器级端点（扁平模式：一条连接上多个页签各有会话）。直连模式切页签要断开重连，
 * 绝不能并发，一律回到全局串行。</p>
 */
public final class BrowserLockPolicy {
    public static final String TAB_STRIPE = "tabStripe";
    public static final String GLOBAL_LEGACY = "globalLegacy";

    private static volatile BrowserConfig config;
    private static volatile boolean flatten;

    private BrowserLockPolicy() { }

    /** {@code BrowserSession} 连上之后调；{@code source} 可以为 null（固定会话、测试）：按出厂配置算 */
    public static void attached(BrowserConfig source, boolean flattenConnected) {
        config = source;
        flatten = flattenConnected;
    }

    /** 现在要不要按页签分条带 */
    public static boolean striped() {
        BrowserConfig current = config;
        return flatten && (current == null || current.tabStripeLock());
    }
}
