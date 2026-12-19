package com.minion.core.tools.computeruse;

import com.minion.core.tools.NativeLibraryBootstrap;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.Union;
import com.sun.jna.win32.StdCallLibrary;

import java.util.Arrays;
import java.util.List;

/** Win7 可用的 Unicode 键盘输入；不经过剪贴板。每个 UTF-16 code unit 发送一对 KEYEVENTF_UNICODE。 */
final class Win32UnicodeWriter implements KeyboardTool.UnicodeWriter {
    private static final int INPUT_KEYBOARD = 1, KEYEVENTF_KEYUP = 0x0002, KEYEVENTF_UNICODE = 0x0004;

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

    @Override public void type(String text) {
        if (USER32 == null) throw new IllegalStateException("Win32 Unicode 输入不可用");
        for (int i = 0; i < text.length(); i++) {
            INPUT[] pair = (INPUT[]) new INPUT().toArray(2);
            fill(pair[0], text.charAt(i), KEYEVENTF_UNICODE);
            fill(pair[1], text.charAt(i), KEYEVENTF_UNICODE | KEYEVENTF_KEYUP);
            int sent = USER32.SendInput(2, pair, pair[0].size());
            if (sent != 2) throw new IllegalStateException("SendInput 只接受了 " + sent + "/2 个 Unicode 键盘事件");
        }
    }

    private static void fill(INPUT input, char value, int flags) {
        input.type = INPUT_KEYBOARD;
        input.data.setType(KEYBDINPUT.class);
        input.data.ki.wVk = 0;
        input.data.ki.wScan = (short) value;
        input.data.ki.dwFlags = flags;
        input.data.ki.time = 0;
        input.data.ki.dwExtraInfo = null;
        input.write();
    }
}
