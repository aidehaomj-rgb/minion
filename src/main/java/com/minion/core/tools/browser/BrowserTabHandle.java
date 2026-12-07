package com.minion.core.tools.browser;

/**
 * 一个 minion 会话绑定的页签。同一会话的 5 个浏览器工具共用一个 handle（每次建工具注册表时新建），
 * 所以两个 Agent 各自 switch_tab 时互不抢页签：谁切的页签归谁，另一个仍停在原来的页签上。
 *
 * <p>没有显式切换过时，第一次调用会绑定当时的默认页签；绑定的页签被关掉后自动解绑，
 * 下一次调用回到默认页签。</p>
 */
public final class BrowserTabHandle {
    private volatile String targetId = "";
    private volatile boolean bound;

    /** 已绑定的页签；没绑定为空串 */
    public String targetId() { return targetId; }

    public boolean bound() { return bound; }

    public void bind(String id) {
        targetId = id == null ? "" : id;
        bound = !targetId.isEmpty();
    }

    public void reset() {
        targetId = "";
        bound = false;
    }
}
