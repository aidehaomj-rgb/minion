package com.minion.core.tools.computeruse;

import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 换行 / 制表符发真实的回车 / Tab 键（2026-12-20 对标修复）：KEYEVENTF_UNICODE 的 0x0A / 0x0D 在 Win7 的老控件里常不换行，
 * \r\n 还会变成两个换行。user32 是只记录 SendInput 的替身，不动真实键盘。
 */
public class Win32UnicodeWriterTest {
    private static final String ENTER_DOWN = "down vk 13 scan 28", ENTER_UP = "up vk 13 scan 28";
    private static final String TAB_DOWN = "down vk 9 scan 15", TAB_UP = "up vk 9 scan 15";

    private static final class Fake implements InvocationHandler {
        final List<String> events = new ArrayList<String>();
        int accepted = 2;
        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("MapVirtualKeyW".equals(name)) return ((Integer) args[0]) == 0x0D ? 0x1C : 0x0F;
            if ("SendInput".equals(name)) {
                Win32UnicodeWriter.INPUT[] inputs = (Win32UnicodeWriter.INPUT[]) args[1];
                int sent = Math.min(accepted, inputs.length);
                for (int i = 0; i < sent; i++) {
                    Win32UnicodeWriter.KEYBDINPUT ki = inputs[i].data.ki;
                    events.add(((ki.dwFlags & 0x0002) != 0 ? "up " : "down ") + ((ki.dwFlags & 0x0004) != 0
                            ? "unicode " + (int) (ki.wScan & 0xFFFF) : "vk " + ki.wVk + " scan " + ki.wScan));
                }
                return sent;
            }
            return method.getReturnType() == int.class ? 0 : null;
        }
    }

    private static List<String> typed(String text) {
        Fake f = new Fake();
        Win32UnicodeWriter.type(text, (Win32UnicodeWriter.User32) Proxy.newProxyInstance(Win32UnicodeWriter.User32.class.getClassLoader(),
                new Class<?>[]{Win32UnicodeWriter.User32.class}, f));
        return f.events;
    }

    @Test public void everyLineBreakBecomesExactlyOneRealEnterKey() {
        assertEquals(Arrays.asList("down unicode 97", "up unicode 97", ENTER_DOWN, ENTER_UP,
                "down unicode 98", "up unicode 98", ENTER_DOWN, ENTER_UP,
                "down unicode 99", "up unicode 99", ENTER_DOWN, ENTER_UP), typed("a\r\nb\nc\r"));
    }

    @Test public void aTabBecomesARealTabKey() {
        assertEquals(Arrays.asList("down unicode 120", "up unicode 120", TAB_DOWN, TAB_UP,
                "down unicode 121", "up unicode 121"), typed("x\ty"));
    }

    @Test public void plainTextIsStillSentAsUnicodeEventsOnly() {
        assertEquals(Arrays.asList("down unicode 20013", "up unicode 20013", "down unicode 25991", "up unicode 25991"), typed("中文"));
    }

    @Test public void droppedEventsAndAMissingLibraryAreReported() {
        Fake f = new Fake();
        f.accepted = 1;
        Win32UnicodeWriter.User32 dropping = (Win32UnicodeWriter.User32) Proxy.newProxyInstance(Win32UnicodeWriter.User32.class.getClassLoader(),
                new Class<?>[]{Win32UnicodeWriter.User32.class}, f);
        try {
            Win32UnicodeWriter.type("ab", dropping);
            fail("SendInput 少收了事件必须报错");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("1/2"));
        }
        try {
            Win32UnicodeWriter.type("a", null);
            fail("没有 user32 不能假装输入了");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("不可用"));
        }
    }
}
