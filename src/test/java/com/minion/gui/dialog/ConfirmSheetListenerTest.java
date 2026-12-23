package com.minion.gui.dialog;

import org.junit.Test;

import java.util.function.Consumer;

import static org.junit.Assert.*;

/** P1-5：ConfirmSheet 静态 visibilityListener 按引用注销，旧窗口关闭不误清后注册窗口的回调。 */
public class ConfirmSheetListenerTest {

    @Test public void clearVisibilityListenerOnlyRemovesMatchingReference() {
        Consumer<Boolean> previous = ConfirmSheet.visibilityListenerForTest();
        Consumer<Boolean> l1 = showing -> { };
        Consumer<Boolean> l2 = showing -> { };
        try {
            ConfirmSheet.setVisibilityListener(l1);
            assertSame(l1, ConfirmSheet.visibilityListenerForTest());
            ConfirmSheet.setVisibilityListener(l2);
            ConfirmSheet.clearVisibilityListener(l1);
            assertSame("旧窗口注销不得清掉后注册的窗口 listener", l2, ConfirmSheet.visibilityListenerForTest());
            ConfirmSheet.clearVisibilityListener(l2);
            assertNull(ConfirmSheet.visibilityListenerForTest());
        } finally {
            ConfirmSheet.setVisibilityListener(previous);
        }
    }
}
