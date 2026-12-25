package com.minion.core.tools.browser;

/**
 * 这一次浏览器调用在工具线程上的两个标记（浏览器对标优化 P0-1 / P0-4，2026-12-25）。执行守卫、Browser 工具在调工具之前设，
 * {@code BrowserSession} 在句柄第一次绑页签的时候读：只读调用不专门去建专属页签，导航调用换到新建的专属页签之后照常往下走。
 * 没有标记（没经过守卫的直接调用）按「不知道」算：当成会改页面的调用。
 */
public final class BrowserCallContext {
    private static final ThreadLocal<Boolean> READ_ONLY = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> NAVIGATION = new ThreadLocal<Boolean>();

    private BrowserCallContext() { }

    /** 这次调用只读（不改页面） */
    public static boolean readOnly() { return Boolean.TRUE.equals(READ_ONLY.get()); }

    /** 这次调用只读还是会改页面的标记：null = 没设过（不经执行守卫的直接调用） */
    static Boolean readOnlyMark() { return READ_ONLY.get(); }

    /** 这次调用是导航（open / back / refresh / forward） */
    public static boolean navigation() { return Boolean.TRUE.equals(NAVIGATION.get()); }

    /** 设只读标记，返回原来的值（null = 原来没有）；用完按返回值还原 */
    public static Boolean readOnly(Boolean value) {
        Boolean previous = READ_ONLY.get();
        if (value == null) READ_ONLY.remove(); else READ_ONLY.set(value);
        return previous;
    }

    /** 设导航标记，返回原来的值（null = 原来没有）；用完按返回值还原 */
    public static Boolean navigation(Boolean value) {
        Boolean previous = NAVIGATION.get();
        if (value == null) NAVIGATION.remove(); else NAVIGATION.set(value);
        return previous;
    }
}
