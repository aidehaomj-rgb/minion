package com.minion.core.tools.browser;

/**
 * 2.4.46 委托批：内置 browser 子 Agent 继承父页面租约的一次委托（不可变值对象，纯内存）。
 *
 * <p>子 Agent 用的是它自己的页签句柄（仍按子会话号登记在 BrowserManager 里，面板和回执照旧按「父会话号-agent-」认出它属于这个家族），
 * 只是句柄的归属改成父会话：页签租约的归属校验一律按 {@link #leaseOwnerKey} 算，所以子 Agent 在父租约的页上动作不会被当成外人挡回去，
 * 它新开的页也登记在父会话名下。真正下命令的是谁记在 {@link #actorKey}：同页单写者按它区分父和子。</p>
 *
 * <p>只描述「谁委托给谁」，不持有句柄、确认门或任何浏览器连接。</p>
 */
public final class BrowserDelegation {
    /** 子会话号的拼法：父会话号 + 这个 + 子任务号（RuntimeConfigurer 建子 Session 时就是这么拼的） */
    public static final String CHILD_INFIX = "-agent-";

    /** 子 Agent 的完整会话号 */
    public final String childSessionId;
    /** 父会话（派出它的那个对话）的会话号 */
    public final String parentSessionId;
    /** 页签租约登记在谁名下：固定是父会话号 */
    public final String leaseOwnerKey;
    /** 实际下命令的是谁（actor）：固定是子会话号 */
    public final String actorKey;
    /** 建立委托那一刻父会话正在用的页签（可为 null）：建子句柄时的后备，以实时查到的租约页为准 */
    public final String initialTargetId;

    /**
     * @throws IllegalArgumentException 子会话号或父会话号空白，或者子会话号不是「父会话号-agent-子任务号」
     *         （防跨工作区、跨根会话，也防伪造前缀）
     */
    public BrowserDelegation(String childSessionId, String parentSessionId, String initialTargetId) {
        String child = childSessionId == null ? "" : childSessionId.trim();
        String parent = parentSessionId == null ? "" : parentSessionId.trim();
        if (child.isEmpty() || parent.isEmpty()
                || !child.startsWith(parent + CHILD_INFIX) || child.length() <= (parent + CHILD_INFIX).length())
            throw new IllegalArgumentException("浏览器委托要求子会话号是「父会话号" + CHILD_INFIX + "子任务号」");
        this.childSessionId = child;
        this.parentSessionId = parent;
        this.leaseOwnerKey = parent;
        this.actorKey = child;
        this.initialTargetId = initialTargetId == null || initialTargetId.trim().isEmpty() ? null : initialTargetId.trim();
    }

    @Override public String toString() {
        return "BrowserDelegation[child=" + childSessionId + ", leaseOwner=" + leaseOwnerKey + ", target=" + initialTargetId + "]";
    }
}
