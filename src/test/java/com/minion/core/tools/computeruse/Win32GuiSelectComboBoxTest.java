package com.minion.core.tools.computeruse;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import static org.junit.Assert.*;

/** P1-1：Win32Gui.selectComboBox 的 WM_COMMAND wParam 必须 LOWORD=控件 ID、HIWORD=CBN_SELCHANGE。 */
public class Win32GuiSelectComboBoxTest {
    private static final int WM_COMMAND = 0x0111, CB_SELECTSTRING = 0x014D, CB_GETCURSEL = 0x0147;
    private static final int CBN_SELCHANGE = 1;

    private static final class Recorder implements InvocationHandler {
        final int id;
        final Pointer combo = new Pointer(0x1100L);
        final Pointer parent = new Pointer(0x2200L);
        long commandWParam = -1;
        Pointer commandLParam;
        int commandCalls;
        int selectCalls;
        int curSelCalls;

        Recorder(int id) { this.id = id; }

        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            if ("IsWindow".equals(method.getName())) return Boolean.TRUE;
            if ("GetParent".equals(method.getName())) return parent;
            if ("GetDlgCtrlID".equals(method.getName())) return id;
            if ("SendMessageTimeoutW".equals(method.getName())) {
                int msg = ((Integer) args[1]).intValue();
                PointerByReference result = (PointerByReference) args[6];
                if (msg == CB_SELECTSTRING) {
                    selectCalls++;
                    result.setValue(new Pointer(1));
                    return new Pointer(1);
                }
                if (msg == CB_GETCURSEL) {
                    curSelCalls++;
                    result.setValue(new Pointer(1));
                    return new Pointer(1);
                }
                if (msg == WM_COMMAND) {
                    commandCalls++;
                    commandWParam = Pointer.nativeValue((Pointer) args[2]);
                    commandLParam = (Pointer) args[3];
                    return new Pointer(1);
                }
                throw new AssertionError("unexpected message 0x" + Integer.toHexString(msg));
            }
            if ("toString".equals(method.getName())) return "FakeUser32";
            throw new AssertionError("unexpected User32 call: " + method.getName());
        }
    }

    private static Win32Gui.User32Lib fake(final Recorder recorder) {
        return (Win32Gui.User32Lib) Proxy.newProxyInstance(Win32Gui.User32Lib.class.getClassLoader(),
                new Class<?>[]{Win32Gui.User32Lib.class}, recorder);
    }

    private static long low(int v) { return v & 0xFFFFL; }
    private static long high(int v) { return (v >>> 16) & 0xFFFFL; }

    @Test public void wParamUsesLowordControlIdAndHiwordCbnSelchange() {
        Recorder rec = new Recorder(0x0123);
        assertNull(Win32Gui.selectComboBox(rec.combo, "北京", fake(rec)));
        assertEquals(1, rec.selectCalls);
        assertEquals(1, rec.curSelCalls);
        assertEquals(1, rec.commandCalls);
        assertEquals("控件 ID 放 LOWORD", 0x0123L, low((int) rec.commandWParam));
        assertEquals("CBN_SELCHANGE 放 HIWORD", (long) CBN_SELCHANGE, high((int) rec.commandWParam));
        assertEquals(((long) CBN_SELCHANGE << 16) | 0x0123L, rec.commandWParam);
        assertSame(rec.combo, rec.commandLParam);
    }

    @Test public void zeroControlIdMustNotLookLikeIdokOrBnClicked() {
        Recorder rec = new Recorder(0);
        assertNull(Win32Gui.selectComboBox(rec.combo, "上海", fake(rec)));
        assertEquals(1, rec.commandCalls);
        assertEquals("id=0 时 LOWORD(wParam) 必须是 0，不能误命中 IDOK(1)", 0L, low((int) rec.commandWParam));
        assertEquals("HIWORD 仍是 CBN_SELCHANGE", (long) CBN_SELCHANGE, high((int) rec.commandWParam));
        assertNotEquals("不能构造出 IDOK/BN_CLICKED 的 wParam=1", 1L, rec.commandWParam);
    }

    @Test public void highBitsOfControlIdAreMaskedToLoword() {
        Recorder rec = new Recorder(0x12345);
        assertNull(Win32Gui.selectComboBox(rec.combo, "广州", fake(rec)));
        assertEquals(0x2345L, low((int) rec.commandWParam));
        assertEquals((long) CBN_SELCHANGE, high((int) rec.commandWParam));
        assertEquals(((long) CBN_SELCHANGE << 16) | 0x2345L, rec.commandWParam);
    }
}
