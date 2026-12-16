package com.minion.core.tools.browser;

/**
 * 批量作业的作用域（内网浏览器方案 BR17）：批量线程上每一行都在这里面跑（{@link BrowserBatchRunner}）。
 * 期间{@link BrowserDanger} 拒绝危险点击时把话说清是批量——不逐行弹确认卡，默认不放行；要放行得把会话切到「自动批准 / 完全授权」。
 * 只是「话怎么说」的标记：放不放行仍由原来那道确认门决定（{@code ConfirmGate.check}），这里不另开一条执行路径。
 */
final class BrowserBatchScope {
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<String>();

    private BrowserBatchScope() { }

    /** 这条线程正在替哪个批次跑；不在批量里 = null */
    static String current() { return CURRENT.get(); }

    /** 在批量的作用域里跑一段；出来的时候一定清掉（嵌套时恢复外面那一层） */
    static <T> T within(String batchId, java.util.concurrent.Callable<T> body) throws Exception {
        if (batchId == null || batchId.isEmpty()) throw new IllegalArgumentException("批量作用域要带批次 id（说得出是哪一批）");
        String previous = CURRENT.get();
        CURRENT.set(batchId);
        try { return body.call(); }
        finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
}
