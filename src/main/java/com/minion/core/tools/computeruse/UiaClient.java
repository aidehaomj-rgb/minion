package com.minion.core.tools.computeruse;

/** 一次 UIA 桥调用的抽象：生产环境是 {@link UiaBridge}（真的起 PowerShell），单测给一份写好的结果。 */
public interface UiaClient {
    UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis);
}
