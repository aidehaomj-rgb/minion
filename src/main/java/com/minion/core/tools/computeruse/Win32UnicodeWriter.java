package com.minion.core.tools.computeruse;

import com.minion.core.tools.NativeLibraryBootstrap;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.Union;
import com.sun.jna.win32.StdCallLibrary;

import java.util.Arrays;
import java.util.List;

/**
 * Win7 可用的 Unicode 键盘输入；不经过剪贴板。每个 UTF-16 code unit 发送一对 KEYEVENTF_UNICODE。
 * 换行和制表符例外（2026-12-20 对标修复）：发真实的 VK_RETURN / VK_TAB。KEYEVENTF_UNICODE 的 0x0A / 0x0D 在 Win7 的
 * Edit / 记事本 / 老 ERP 的多行框里常不被当成换行，\r\n 还会变成两个换行；VK_PACKET 的 0x09 也不是 Tab。
 */
final class Win32UnicodeWriter implements KeyboardTool.UnicodeWriter {
    private static final int INPUT_KEYBOARD = 1, KEYEVENTF_KEYUP = 0x0002, KEYEVENTF_UNICODE = 0x0004;
    private static final int VK_TAB = 0x09, VK_RETURN = 0x0D, MAPVK_VK_TO_VSC = 0;
    /** 每发这么多普通字符让出 1 毫秒：老程序的消息队列来不及消化时会丢字 */
    static final int PACE_EVERY = 24;

    public static final class KEYBDINPUT extends Structure {
        public short wVk, wScan;
        public int dwFlags, time;
        public Pointer dwExtraInfo;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("wVk", "wScan", "dwFlags", "time", "dwExtraInfo");
        }
    }

    public static final class MOUSEINPUT extends Structure {
        public int dx, dy, mouseData, dwFlags, time;
        public Pointer dwExtraInfo;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("dx", "dy", "mouseData", "dwFlags", "time", "dwExtraInfo");
        }
    }

    public static final class INPUTUNION extends Union {
        public KEYBDINPUT ki;
        public MOUSEINPUT mi;
        public INPUTUNION() { setType(KEYBDINPUT.class); }
    }

    public static final class INPUT extends Structure {
        public int type;
        public INPUTUNION data;
        public INPUT() { data = new INPUTUNION(); }
        @Override protected List<String> getFieldOrder() { return Arrays.asList("type", "data"); }
    }

    interface User32 extends StdCallLibrary {
        int SendInput(int count, INPUT[] inputs, int size);
        int MapVirtualKeyW(int code, int mapType);
    }

    private static final User32 USER32;
    static {
        User32 loaded;
        try {
            NativeLibraryBootstrap.prepare();
            loaded = (User32) Native.loadLibrary("user32", User32.class);
        } catch (Throwable unavailable) { loaded = null; }
        USER32 = loaded;
    }

    @Override public boolean available() { return USER32 != null; }

    @Override public void type(String text) { type(text, USER32); }

    /** 输入的实现，库由调用方传入（测试里换成只记录调用的替身）。
     *  \r\n、\n、\r 各按一次回车（\r\n 是一个换行，不按两次）；\t 按 Tab；其余每个 code unit 一对 Unicode 键事件。 */
    static void type(String text, User32 lib) {
        if (lib == null) throw new IllegalStateException("Win32 Unicode 输入不可用");
        int run = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                sendVirtualKey(lib, VK_RETURN);
                run = 0;
                continue;
            }
            if (c == '\t') {
                sendVirtualKey(lib, VK_TAB);
                run = 0;
                continue;
            }
            sendUnicode(lib, c);
            if (++run >= PACE_EVERY) {
                run = 0;
                try { Thread.sleep(1); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("输入被中断，后面的文字没有发出", interrupted);
                }
            }
        }
    }

    private static void sendUnicode(User32 lib, char value) {
        INPUT[] pair = (INPUT[]) new INPUT().toArray(2);
        fillUnicode(pair[0], value, KEYEVENTF_UNICODE);
        fillUnicode(pair[1], value, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP);
        sendAll(lib, pair);
    }

    /** 真实的虚拟键：带上扫描码（有的程序只看扫描码），回车 / Tab 都不是扩展键 */
    private static void sendVirtualKey(User32 lib, int vk) {
        INPUT[] pair = (INPUT[]) new INPUT().toArray(2);
        short scan = (short) lib.MapVirtualKeyW(vk, MAPVK_VK_TO_VSC);
        fillVirtual(pair[0], vk, scan, 0);
        fillVirtual(pair[1], vk, scan, KEYEVENTF_KEYUP);
        sendAll(lib, pair);
    }

    private static void sendAll(User32 lib, INPUT[] pair) {
        int sent = lib.SendInput(2, pair, pair[0].size());
        if (sent != 2) throw new IllegalStateException("SendInput 只接受了 " + sent + "/2 个键盘事件");
    }

    private static void fillUnicode(INPUT input, char value, int flags) {
        input.type = INPUT_KEYBOARD;
        input.data.setType(KEYBDINPUT.class);
        input.data.ki.wVk = 0;
        input.data.ki.wScan = (short) value;
        input.data.ki.dwFlags = flags;
        input.data.ki.time = 0;
        input.data.ki.dwExtraInfo = null;
        input.write();
    }

    private static void fillVirtual(INPUT input, int vk, short scan, int flags) {
        input.type = INPUT_KEYBOARD;
        input.data.setType(KEYBDINPUT.class);
        input.data.ki.wVk = (short) vk;
        input.data.ki.wScan = scan;
        input.data.ki.dwFlags = flags;
        input.data.ki.time = 0;
        input.data.ki.dwExtraInfo = null;
        input.write();
    }
}
