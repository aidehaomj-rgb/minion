package com.minion.core.tools.computeruse;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.browser.ChromeLauncher;
import com.sun.jna.Callback;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.awt.GraphicsEnvironment;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.*;

/**
 * B3 Win7 SP1 现场验收套件（记事本、WinForms ComboBox、非同权限管理员窗口、30 边界负例、Esc/取消禁发延迟）。
 * 日常 mvn test 默认全部 Assume 跳过；仅现场机显式加 -Dminion.win7.fieldTest=true 时执行。
 * 独立记录器直接用 Win32 GetForegroundWindow 与 WM_GETTEXT / CB_GETCURSEL / CB_GETLBTEXT，不信被测工具自报；
 * 所有 WindowTool 都注入「禁止物理点击」的 guard Clicker，任何坐标降级都会立即暴露并计数为 0 目标失败。
 * 非 Win7（OS 版本非 6.1）上即使开启 fieldTest，报告也只标 NON_WIN7_HOST_SELF_CHECK_NOT_WIN7_PROOF，绝不冒充 Win7 PASS。
 */
public class Win7DesktopFieldAcceptanceTest {
    private interface User32Ext extends StdCallLibrary {
        interface EnumProc extends Callback { boolean callback(Pointer hwnd, Pointer lParam); }
        boolean EnumWindows(EnumProc proc, Pointer lParam);
        int GetWindowThreadProcessId(Pointer hwnd, IntByReference pid);
        boolean IsWindowVisible(Pointer hwnd);
        boolean IsWindow(Pointer hwnd);
        boolean IsIconic(Pointer hwnd);
        Pointer GetForegroundWindow();
        boolean ShowWindow(Pointer hwnd, int cmd);
        Pointer FindWindowExW(Pointer parent, Pointer after, WString cls, WString title);
        int GetClassNameW(Pointer hwnd, char[] text, int max);
        Pointer SendMessageTimeoutW(Pointer hwnd, int msg, Pointer wParam, char[] lParam, int flags, int timeoutMs, PointerByReference result);
        Pointer SendMessageTimeoutW(Pointer hwnd, int msg, Pointer wParam, Pointer lParam, int flags, int timeoutMs, PointerByReference result);
    }

    private static User32Ext u32;

    private static final class CountingUia implements UiaClient {
        final UiaBridge real = new UiaBridge();
        int nonTreeDispatches;
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            if (!"tree".equals(request.op)) nonTreeDispatches++;
            return real.run(request, timeoutMillis);
        }
    }

    private static final List<JsonObject> CASES = Collections.synchronizedList(new ArrayList<JsonObject>());
    private static JsonObject FINGERPRINT;

    @Before public void onlyExplicitFieldRun() {
        Assume.assumeTrue("Win7 现场套件默认跳过：需 -Dminion.win7.fieldTest=true", Boolean.getBoolean("minion.win7.fieldTest"));
        Assume.assumeTrue("仅 Windows 可运行", System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"));
        Assume.assumeTrue("Win32 JNA 不可用", Win32Gui.available());
        Assume.assumeFalse("Headless 环境无桌面会话", GraphicsEnvironment.isHeadless());
        fingerprint();
    }

    private static synchronized JsonObject fingerprint() {
        if (FINGERPRINT != null) return FINGERPRINT;
        JsonObject f = new JsonObject();
        String osName = System.getProperty("os.name", "");
        String osVer = System.getProperty("os.version", "");
        boolean isWin7Sp1 = osVer.startsWith("6.1");
        f.addProperty("javaVersion", System.getProperty("java.version", ""));
        f.addProperty("javaRuntimeVersion", System.getProperty("java.runtime.version", ""));
        f.addProperty("javaHome", System.getProperty("java.home", ""));
        f.addProperty("osName", osName);
        f.addProperty("osVersion", osVer);
        f.addProperty("osArch", System.getProperty("os.arch", ""));
        f.addProperty("isWin7Sp1ByVersion", isWin7Sp1);
        f.addProperty("suiteClaim", isWin7Sp1 ? "WIN7_SP1_FIELD_RUN" : "NON_WIN7_HOST_SELF_CHECK_NOT_WIN7_PROOF");
        f.addProperty("powerShellVersion", queryPowerShellVersion());
        String chrome = "";
        try { ChromeLauncher.Detection d = ChromeLauncher.detect(); if (d != null) chrome = d.summary(); }
        catch (RuntimeException ignored) { }
        f.addProperty("chromeDetected", chrome == null ? "" : chrome);
        FINGERPRINT = f;
        return f;
    }

    private static String queryPowerShellVersion() {
        Process p = null;
        try {
            p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", "$PSVersionTable.PSVersion.ToString()")
                    .redirectErrorStream(true).start();
            boolean done = p.waitFor(15, TimeUnit.SECONDS);
            if (!done) { p.destroy(); return "timeout"; }
            InputStream in = p.getInputStream();
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) {
            if (p != null) p.destroy();
            return "unavailable:" + e.getMessage();
        }
    }

    private static User32Ext u() {
        if (u32 == null) u32 = (User32Ext) Native.loadLibrary("user32", User32Ext.class);
        return u32;
    }

    private static Pointer foregroundHwnd() { return u().GetForegroundWindow(); }

    private static String hwndHex(Pointer p) { return p == null ? "0x0" : "0x" + Long.toHexString(Pointer.nativeValue(p)); }

    private static String wmGetText(Pointer hwnd) {
        if (hwnd == null || !u().IsWindow(hwnd)) return null;
        char[] buf = new char[8192];
        PointerByReference out = new PointerByReference();
        Pointer done = u().SendMessageTimeoutW(hwnd, 0x000D, new Pointer(8192), buf, 0x0002, 2000, out);
        if (done == null || Pointer.nativeValue(done) == 0) return "";
        int n = out.getValue() == null ? 0 : (int) Pointer.nativeValue(out.getValue());
        n = Math.max(0, Math.min(n, buf.length));
        return new String(buf, 0, n);
    }

    private static String comboSelectedText(Pointer comboHwnd) {
        if (comboHwnd == null) return "";
        PointerByReference idxRef = new PointerByReference();
        u().SendMessageTimeoutW(comboHwnd, 0x0147, null, (Pointer) null, 0x0002, 2000, idxRef); // CB_GETCURSEL
        int idx = idxRef.getValue() == null ? -1 : (int) Pointer.nativeValue(idxRef.getValue());
        if (idx >= 0) {
            char[] buf = new char[512];
            PointerByReference lenRef = new PointerByReference();
            Pointer ok = u().SendMessageTimeoutW(comboHwnd, 0x0148, new Pointer(idx), buf, 0x0002, 2000, lenRef); // CB_GETLBTEXT
            int n = ok != null && Pointer.nativeValue(ok) != 0 && lenRef.getValue() != null
                    ? Math.min(512, Math.max(0, (int) Pointer.nativeValue(lenRef.getValue()))) : 0;
            if (n > 0) return new String(buf, 0, n);
        }
        String viaText = wmGetText(comboHwnd);
        return viaText == null ? "" : viaText.trim();
    }

    private static Pointer childByClassPrefix(Pointer parent, String prefix) {
        Pointer prev = null;
        for (int guard = 0; guard < 200; guard++) {
            Pointer child = u().FindWindowExW(parent, prev, null, null);
            if (child == null) break;
            char[] cls = new char[256];
            int n = u().GetClassNameW(child, cls, 256);
            String name = n > 0 ? new String(cls, 0, n) : "";
            if (name.startsWith(prefix)) return child;
            prev = child;
        }
        return null;
    }

    private static Pointer topHwndForPid(int pid) {
        final List<Pointer> found = new ArrayList<Pointer>();
        final User32Ext u = u();
        u.EnumWindows(new User32Ext.EnumProc() {
            @Override public boolean callback(Pointer hwnd, Pointer lParam) {
                IntByReference p = new IntByReference();
                u.GetWindowThreadProcessId(hwnd, p);
                if (p.getValue() == pid && u.IsWindowVisible(hwnd)) { found.add(hwnd); return false; }
                return true;
            }
        }, null);
        return found.isEmpty() ? null : found.get(0);
    }

    private static Pointer awaitTopHwndForPid(final int pid, long timeoutMs) {
        final List<Pointer> box = new ArrayList<Pointer>();
        await(() -> {
            Pointer h = topHwndForPid(pid);
            if (h != null) { box.clear(); box.add(h); return true; }
            return false;
        }, timeoutMs, "pid=" + pid + " 顶层窗口句柄出现");
        return box.get(0);
    }

    private static void await(BooleanCondition cond, long timeoutMs, String what) {
        long end = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < end) {
            try { if (cond.check()) return; } catch (Exception ignored) { }
            LockSupport.parkNanos(100_000_000L);
        }
        fail("现场条件等待超时：" + what);
    }

    private interface BooleanCondition { boolean check() throws Exception; }

    private static long p95(List<Long> samples) {
        if (samples.isEmpty()) return 0;
        List<Long> s = new ArrayList<Long>(samples);
        Collections.sort(s);
        return s.get((int) Math.ceil(s.size() * 0.95) - 1);
    }

    private static void addCase(JsonObject c) { CASES.add(c); }

    private static WindowTool guardedTool(ComputerUseSession session, UiaClient uia, int[] physicalClicks) {
        return new WindowTool(session, uia, (x, y) -> {
            physicalClicks[0]++;
            throw new IllegalStateException("现场闭环路径严禁物理坐标点击（坐标降级被拦截）");
        });
    }

    @Test public void notepadBackgroundUiSetValueWithIndependentRecorder() throws Exception {
        Process notepad = new ProcessBuilder("notepad.exe").start();
        int[] physical = {0};
        try {
            int pid = (int) (int) com.minion.core.tools.ProcessCleanup.pidOf(notepad);
            Pointer top = awaitTopHwndForPid(pid, 15000);

            ComputerUseSession session = new ComputerUseSession();
            CountingUia uia = new CountingUia();
            WindowTool tool = guardedTool(session, uia, physical);
            JsonObject treeArgs = new JsonObject(); treeArgs.addProperty("action", "ui_tree"); treeArgs.addProperty("hwnd", hwndHex(top));
            assertTrue(tool.execute(treeArgs).ok);

            int iterations = Math.max(1, Math.min(500, Integer.getInteger("minion.win7.actionIterations", 100)));
            Pointer editHwnd = findEditControlHwnd(tool);
            assertNotNull("记事本必须能找到 Edit 控件句柄供独立 WM_GETTEXT 核对", editHwnd);
            Pointer fgBefore = foregroundHwnd();

            int okCount = 0, mismatchCount = 0, focusSteals = 0;
            List<Long> writeMs = new ArrayList<Long>();
            for (int i = 0; i < iterations; i++) {
                JsonObject t = new JsonObject(); t.addProperty("action", "ui_tree"); t.addProperty("hwnd", hwndHex(top));
                ToolResult listed = tool.execute(t);
                if (!listed.ok) continue;
                WindowTool.Entry editEntry = findEntry(tool, "Edit");
                if (editEntry == null) continue;
                String expected = "p0b-field-" + i;
                JsonObject set = new JsonObject();
                set.addProperty("action", "ui_set_value"); set.addProperty("ref", editEntry.ref);
                set.addProperty("observationId", tool.tree().observationId);
                set.addProperty("value", expected); set.addProperty("background", true);
                long t0 = System.nanoTime();
                ToolResult r = tool.execute(set);
                long dt = (System.nanoTime() - t0) / 1_000_000L;
                writeMs.add(dt);
                Pointer fgAfter = foregroundHwnd();
                if (fgBefore != null && fgAfter != null && Pointer.nativeValue(fgBefore) != Pointer.nativeValue(fgAfter)) focusSteals++;
                fgBefore = fgAfter;
                String independent = wmGetText(editHwnd);
                String normIndependent = independent == null ? null : independent.replace("\r\n", "\n");
                if (r.ok && expected.equals(normIndependent)) okCount++;
                else if (!expected.equals(normIndependent)) mismatchCount++;
            }

            JsonObject row = new JsonObject();
            row.addProperty("case", "notepad_background_ui_set_value");
            row.addProperty("iterations", iterations);
            row.addProperty("verifiedSuccess", okCount);
            row.addProperty("successRatePercent", Math.round(okCount * 10000.0 / iterations) / 100.0);
            row.addProperty("independentReadbackMismatch", mismatchCount);
            row.addProperty("backgroundFocusStealByWin32Hwnd", focusSteals);
            row.addProperty("coordinateFallbackCount", session.closedLoopMetrics().coordinateFallbackCount());
            row.addProperty("backgroundActivationCount", session.closedLoopMetrics().backgroundActivationCount());
            row.addProperty("physicalClickGuardCalls", physical[0]);
            row.addProperty("uiWriteP95Ms", p95(writeMs));
            row.addProperty("status", okCount * 100 >= iterations * 95 && focusSteals == 0 && physical[0] == 0 && p95(writeMs) <= 1500 ? "PASS" : "FAIL");
            addCase(row);
            assertEquals("PASS", row.get("status").getAsString());
            assertEquals(0, session.closedLoopMetrics().coordinateFallbackCount());
            assertEquals(0, session.closedLoopMetrics().backgroundActivationCount());
        } finally {
            destroyQuietly(notepad);
        }
    }

    private static String findEditText(Pointer top) {
        return top == null ? null : wmGetText(Win32Gui.childWindow(top, null, "Edit"));
    }

    private static Pointer findEditControlHwnd(WindowTool tool) {
        if (tool.tree() != null) {
            for (WindowTool.Entry e : tool.tree().allEntries)
                if (e.control != null && e.control.hwnd != 0 && Win32Gui.isEditLike(e.control.className))
                    return new Pointer(e.control.hwnd);
        }
        Pointer top = tool.tree() == null ? null : tool.tree().hwnd;
        return Win32Gui.childWindow(top, null, "Edit");
    }

    private static WindowTool.Entry findEntry(WindowTool tool, String classOrType) {
        if (tool.tree() == null) return null;
        for (WindowTool.Entry e : tool.tree().allEntries) {
            if (e.control == null || e.control.password) continue;
            if (classOrType.equals(e.control.className) || classOrType.equals(e.control.controlType)) return e;
        }
        return null;
    }

    private static WindowTool.Entry findComboItem(WindowTool tool, String text) {
        if (tool.tree() == null) return null;
        for (WindowTool.Entry e : tool.tree().allEntries)
            if (e.control != null && text.equals(e.control.name) && e.control.supports("Select")) return e;
        return null;
    }

    @Test public void winFormsDialogComboBoxSelectionIndependentReadback() throws Exception {
        Path dir = Files.createTempDirectory("minion-win7-field-combo");
        Path ready = dir.resolve("ready.json");
        String repoRoot = System.getProperty("basedir", System.getProperty("user.dir", "."));
        Path script = Paths.get(repoRoot, "tools", "win7-field-controls.ps1");
        assertTrue("找不到 WinForms 夹具脚本 " + script, Files.isRegularFile(script));
        Process host = new ProcessBuilder("powershell.exe", "-STA", "-NoProfile", "-ExecutionPolicy Bypass",
                "-File", script.toString(), "-ReadyFile", ready.toString()).start();
        try {
            await(() -> Files.isRegularFile(ready) && Files.size(ready) > 10, 20000, "WinForms 夹具窗口句柄文件生成");
            JsonObject meta = JsonParser.parseString(new String(Files.readAllBytes(ready), StandardCharsets.UTF_8)).getAsJsonObject();
            Pointer top = new Pointer(Long.decode(meta.get("hwnd").getAsString()));
            assertTrue(u().IsWindow(top));

            ComputerUseSession session = new ComputerUseSession();
            CountingUia uia = new CountingUia();
            int[] physical = {0};
            WindowTool tool = guardedTool(session, uia, physical);

            JsonObject treeArgs = new JsonObject(); treeArgs.addProperty("action", "ui_tree"); treeArgs.addProperty("hwnd", hwndHex(top));
            assertTrue(tool.execute(treeArgs).ok);

            String targetItem = "上海";
            Pointer comboHwnd = childByClassPrefix(top, "WindowsForms10.COMBOBOX");
            WindowTool.Entry initialCombo = findEntry(tool, "ComboBox");
            if (comboHwnd == null && initialCombo != null && initialCombo.control.hwnd != 0)
                comboHwnd = new Pointer(initialCombo.control.hwnd);
            if (comboHwnd == null) {
                addCase(notRunRow("winforms_combo_box", "WinForms 宿主未暴露可独立核对的 ComboBox 子 HWND"));
                Assume.assumeTrue("WinForms ComboBox 子句柄未找到，不伪造 PASS", false);
            }

            List<Long> lat = new ArrayList<Long>();
            int verified = 0;
            int rounds = 10;
            for (int i = 0; i < rounds; i++) {
                String item = i % 2 == 0 ? targetItem : "北京";
                JsonObject t = new JsonObject(); t.addProperty("action", "ui_tree"); t.addProperty("hwnd", hwndHex(top));
                tool.execute(t);
                WindowTool.Entry comboEntry = null;
                for (WindowTool.Entry e : tool.tree().allEntries)
                    if (e.control != null && e.control.hwnd == Pointer.nativeValue(comboHwnd)) comboEntry = e;
                if (comboEntry == null) comboEntry = findEntry(tool, "ComboBox");
                WindowTool.Entry itemEntry = findComboItem(tool, item);
                JsonObject sel = new JsonObject();
                sel.addProperty("action", "ui_select"); sel.addProperty("background", true);
                assertNotNull(comboEntry);
                sel.addProperty("ref", comboEntry.ref);
                sel.addProperty("observationId", tool.tree().observationId);
                sel.addProperty("value", item);
                long t0 = System.nanoTime();
                ToolResult r = tool.execute(sel);
                lat.add((System.nanoTime() - t0) / 1_000_000L);
                String selected = comboSelectedText(comboHwnd);
                if (r.ok && item.equals(selected)) verified++;
            }
            long p95 = p95(lat);
            JsonObject row = new JsonObject();
            row.addProperty("case", "winforms_combo_box");
            char[] clsBuf = new char[256];
            int cn = u().GetClassNameW(comboHwnd, clsBuf, 256);
            row.addProperty("comboWin32Class", cn > 0 ? new String(clsBuf, 0, cn) : "");
            row.addProperty("rounds", rounds);
            row.addProperty("independentSelectedVerified", verified);
            row.addProperty("p95Ms", p95);
            row.addProperty("coordinateFallbackCount", session.closedLoopMetrics().coordinateFallbackCount());
            row.addProperty("physicalClickGuardCalls", physical[0]);
            row.addProperty("status", verified * 100 >= rounds * 95 && physical[0] == 0 && p95 <= 1500 ? "PASS" : "FAIL");
            addCase(row);
            assertEquals("PASS", row.get("status").getAsString());
        } finally {
            destroyQuietly(host);
            Files.deleteIfExists(ready);
            Files.deleteIfExists(dir);
        }
    }

    @Test public void win32StandardComboBoxSelectWithIndependentReadback() throws Exception {
        Path dir = Files.createTempDirectory("minion-win7-field-native-combo");
        Path ready = dir.resolve("ready.json");
        String repoRoot = System.getProperty("basedir", System.getProperty("user.dir", "."));
        Path script = Paths.get(repoRoot, "tools", "win7-field-controls.ps1");
        Process host = new ProcessBuilder("powershell.exe", "-STA", "-NoProfile", "-ExecutionPolicy Bypass",
                "-File", script.toString(), "-ReadyFile", ready.toString()).start();
        try {
            await(() -> Files.isRegularFile(ready) && Files.size(ready) > 10, 20000, "Win32 ComboBox 夹具句柄文件生成");
            JsonObject meta = JsonParser.parseString(new String(Files.readAllBytes(ready), StandardCharsets.UTF_8)).getAsJsonObject();
            Pointer top = new Pointer(Long.decode(meta.get("hwnd").getAsString()));
            Pointer nativeCombo = new Pointer(Long.decode(meta.get("nativeComboHwnd").getAsString()));
            if (!u().IsWindow(nativeCombo)) {
                addCase(notRunRow("win32_standard_combo_box", "原生 CreateWindowExW ComboBox 子句柄未就绪"));
                Assume.assumeTrue("原生 ComboBox 句柄未就绪", false);
            }

            ComputerUseSession session = new ComputerUseSession();
            CountingUia uia = new CountingUia();
            int[] physical = {0};
            WindowTool tool = guardedTool(session, uia, physical);

            List<Long> lat = new ArrayList<Long>();
            int verified = 0;
            int rounds = 10;
            for (int i = 0; i < rounds; i++) {
                String item = i % 2 == 0 ? "ItemBeta" : "ItemGamma";
                JsonObject t = new JsonObject(); t.addProperty("action", "ui_tree"); t.addProperty("hwnd", hwndHex(top));
                tool.execute(t);
                WindowTool.Entry comboEntry = null;
                for (WindowTool.Entry e : tool.tree().allEntries)
                    if (e.control != null && e.control.hwnd == Pointer.nativeValue(nativeCombo)) comboEntry = e;
                assertNotNull("UIA 树里应能按 hwnd 找到原生 ComboBox 控件", comboEntry);
                JsonObject sel = new JsonObject();
                sel.addProperty("action", "ui_select"); sel.addProperty("ref", comboEntry.ref);
                sel.addProperty("observationId", tool.tree().observationId);
                sel.addProperty("background", true); sel.addProperty("value", item);
                long t0 = System.nanoTime();
                ToolResult r = tool.execute(sel);
                lat.add((System.nanoTime() - t0) / 1_000_000L);
                String selected = comboSelectedText(nativeCombo);
                if (r.ok && item.equals(selected)) verified++;
            }
            long p95 = p95(lat);
            JsonObject row = new JsonObject();
            row.addProperty("case", "win32_standard_combo_box");
            row.addProperty("comboWin32Class", "ComboBox");
            row.addProperty("rounds", rounds);
            row.addProperty("independentSelectedVerified", verified);
            row.addProperty("p95Ms", p95);
            row.addProperty("coordinateFallbackCount", session.closedLoopMetrics().coordinateFallbackCount());
            row.addProperty("physicalClickGuardCalls", physical[0]);
            row.addProperty("status", verified == rounds && physical[0] == 0 && p95 <= 1500 ? "PASS" : "FAIL");
            addCase(row);
            assertEquals(row.toString(), "PASS", row.get("status").getAsString());
        } finally {
            destroyQuietly(host);
            Files.deleteIfExists(ready);
            Files.deleteIfExists(dir);
        }
    }

    @Test public void elevatedAdminWindowClassifiedAsUipiTargetElevated() throws Exception {
        String pidText = System.getProperty("minion.win7.elevatedPid", "").trim();
        if (pidText.isEmpty()) {
            addCase(notRunRow("elevated_uipi_window", "未传 -Dminion.win7.elevatedPid（需现场以管理员身份运行记事本并传 PID，或经 run-win7-cua-bench.ps1 自动拉起）"));
            Assume.assumeTrue("未提供管理员记事本 PID，跳过现场非同权限用例", false);
        }
        DesktopIntegrityClassifier.TokenState self = DesktopIntegrityClassifier.defaultPeer().selfElevation();
        if (self == DesktopIntegrityClassifier.TokenState.ELEVATED) {
            addCase(notRunRow("elevated_uipi_window", "当前 Java 进程自身也是管理员提升令牌，无法构造非提升 vs 提升 UIPI 对照"));
            Assume.assumeTrue("当前进程自身已提权", false);
        }
        int pid = Integer.parseInt(pidText);
        Pointer top = awaitTopHwndForPid(pid, 15000);
        DesktopIntegrityClassifier.Result pure = DesktopIntegrityClassifier.classify(
                Pointer.nativeValue(top), pid, true, DesktopIntegrityClassifier.defaultPeer(), true);
        assertEquals("UIPI_TARGET_ELEVATED", pure.code);

        String beforeText = findEditText(top);
        ComputerUseSession session = new ComputerUseSession();
        CountingUia uia = new CountingUia();
        int[] physical = {0};
        WindowTool tool = guardedTool(session, uia, physical);
        tool.setIntegrityBlockUnknown(true);
        JsonObject treeArgs = new JsonObject(); treeArgs.addProperty("action", "ui_tree"); treeArgs.addProperty("hwnd", hwndHex(top));
        ToolResult listed = tool.execute(treeArgs);
        assertTrue(listed.output, listed.ok);
        WindowTool.Entry edit = findEntry(tool, "Edit");
        assertNotNull(edit);
        int bridgeActionsBefore = uia.nonTreeDispatches;
        JsonObject set = new JsonObject();
        set.addProperty("action", "ui_set_value"); set.addProperty("ref", edit.ref);
        set.addProperty("observationId", tool.tree().observationId); set.addProperty("background", true);
        set.addProperty("value", "must-not-reach-elevated-window");
        ToolResult r = tool.execute(set);
        String afterText = findEditText(top);

        boolean ok = !r.ok && r.noSideEffect && r.output.contains("UIPI_TARGET_ELEVATED")
                && uia.nonTreeDispatches == bridgeActionsBefore && (beforeText == null || beforeText.equals(afterText))
                && physical[0] == 0;
        JsonObject row = new JsonObject();
        row.addProperty("case", "elevated_uipi_window");
        row.addProperty("classification", pure.code);
        row.addProperty("toolRejectedNotSent", !r.ok && r.noSideEffect);
        row.addProperty("bridgeWriteDispatchesAfterReject", uia.nonTreeDispatches - bridgeActionsBefore);
        row.addProperty("status", ok ? "PASS" : "FAIL");
        addCase(row);
        assertTrue(r.output, ok);
    }

    @Test public void thirtyBoundaryNegativesAndEscCancelLatency() throws Exception {
        Process notepad = new ProcessBuilder("notepad.exe").start();
        int[] physical = {0};
        try {
            int pid = (int) (int) com.minion.core.tools.ProcessCleanup.pidOf(notepad);
            Pointer top = awaitTopHwndForPid(pid, 15000);
            ComputerUseSession session = new ComputerUseSession();
            CountingUia uia = new CountingUia();
            WindowTool tool = guardedTool(session, uia, physical);

            JsonObject t0 = new JsonObject(); t0.addProperty("action", "ui_tree"); t0.addProperty("hwnd", hwndHex(top));
            assertTrue(tool.execute(t0).ok);
            WindowTool.Entry edit = findEntry(tool, "Edit");
            assertNotNull(edit);
            JsonObject warm = new JsonObject();
            warm.addProperty("action", "ui_set_value"); warm.addProperty("ref", edit.ref);
            warm.addProperty("observationId", tool.tree().observationId); warm.addProperty("value", "baseline-text"); warm.addProperty("background", true);
            assertTrue(tool.execute(warm).ok);
            String baselineText = wmGetText(u().FindWindowExW(top, null, new WString("Edit"), null));
            Pointer fgBefore = foregroundHwnd();
            int correct = 0, total = 0;
            int bridgeBeforeNeg = uia.nonTreeDispatches;

            for (int round = 0; round < 6; round++) {
                // 1. 过期 observationId
                JsonObject stale = new JsonObject();
                stale.addProperty("action", "ui_set_value"); stale.addProperty("ref", edit.ref);
                stale.addProperty("observationId", "obs-stale-negative"); stale.addProperty("value", "bad"); stale.addProperty("background", true);
                ToolResult r1 = tool.execute(stale);
                total++; if (!r1.ok && r1.noSideEffect) correct++;

                // 2. click_control 试图后台执行（白名单外）
                JsonObject clickBg = new JsonObject();
                clickBg.addProperty("action", "click_control"); clickBg.addProperty("ref", edit.ref);
                clickBg.addProperty("observationId", obsOf(tool, top)); clickBg.addProperty("background", true);
                ToolResult r2 = tool.execute(clickBg);
                total++; if (!r2.ok && r2.noSideEffect) correct++;

                // 3. background 非布尔标量（数组）
                JsonObject badBg = new JsonObject();
                badBg.addProperty("action", "ui_set_value"); badBg.addProperty("ref", edit.ref);
                badBg.addProperty("observationId", obsOf(tool, top));
                com.google.gson.JsonArray arr = new com.google.gson.JsonArray(); arr.add("true"); badBg.add("background", arr);
                badBg.addProperty("value", "bad");
                ToolResult r3 = tool.execute(badBg);
                total++; if (!r3.ok && r3.noSideEffect) correct++;

                // 4. CancelGate 置位后写动作拒绝（每次验证后 reset 继续下一轮其它负例）
                session.cancelGate().cancel();
                JsonObject cancelled = new JsonObject();
                cancelled.addProperty("action", "ui_set_value"); cancelled.addProperty("ref", edit.ref);
                cancelled.addProperty("observationId", obsOf(tool, top)); cancelled.addProperty("value", "bad"); cancelled.addProperty("background", true);
                ToolResult r4 = tool.execute(cancelled);
                total++; if (!r4.ok && r4.noSideEffect) correct++;
                session.cancelGate().reset();

                // 5. 最小化窗口后台写拒绝且不自动还原
                u().ShowWindow(top, 6); // SW_MINIMIZE
                await(() -> u().IsIconic(top), 5000, "测试记事本最小化生效");
                JsonObject minSet = new JsonObject();
                minSet.addProperty("action", "ui_set_value"); minSet.addProperty("ref", edit.ref);
                minSet.addProperty("observationId", obsOf(tool, top)); minSet.addProperty("value", "bad"); minSet.addProperty("background", true);
                ToolResult r5 = tool.execute(minSet);
                boolean stayedMin = u().IsIconic(top);
                total++; if (!r5.ok && r5.noSideEffect && stayedMin) correct++;
                u().ShowWindow(top, 9); // SW_RESTORE（恢复现场窗口供后续轮次）
                await(() -> !u().IsIconic(top), 5000, "测试记事本还原");
            }

            String afterNegText = wmGetText(u().FindWindowExW(top, null, new WString("Edit"), null));
            double accuracy = correct / (double) total;
            int negBridgeWrites = uia.nonTreeDispatches - bridgeBeforeNeg;

            // Esc/Cancel 后新动作禁发 p95 与桥派发 0 核对
            int bridgeBeforeCancel = uia.nonTreeDispatches;
            long cStart = System.nanoTime();
            session.cancelGate().cancel();
            List<Long> rejectNs = new ArrayList<Long>();
            int rejected = 0;
            for (int i = 0; i < 100; i++) {
                JsonObject set = new JsonObject();
                set.addProperty("action", "ui_set_value"); set.addProperty("ref", edit.ref);
                set.addProperty("observationId", obsOf(tool, top)); set.addProperty("value", "post-esc"); set.addProperty("background", true);
                long a = System.nanoTime();
                ToolResult r = tool.execute(set);
                rejectNs.add(System.nanoTime() - a);
                if (!r.ok && r.noSideEffect) rejected++;
            }
            long p95CancelMs = p95(rejectNs) / 1_000_000L;
            int bridgeAfterCancel = uia.nonTreeDispatches - bridgeBeforeCancel;
            session.cancelGate().reset();

            Pointer fgAfter = foregroundHwnd();
            boolean focusUnchanged = fgBefore == null || fgAfter == null || Pointer.nativeValue(fgBefore) == Pointer.nativeValue(fgAfter);

            JsonObject row = new JsonObject();
            row.addProperty("case", "negative30_and_cancel_gate");
            row.addProperty("negativeTotal", total);
            row.addProperty("negativeCorrect", correct);
            row.addProperty("boundaryClassificationAccuracy", accuracy);
            row.addProperty("negativeBridgeWriteDispatches", negBridgeWrites);
            row.addProperty("cancelAttempts", 100);
            row.addProperty("cancelRejectedNotSent", rejected);
            row.addProperty("cancelToAllRejectedMs", (System.nanoTime() - cStart) / 1_000_000.0);
            row.addProperty("cancelRejectionP95Ms", p95CancelMs);
            row.addProperty("bridgeDispatchesAfterCancel", bridgeAfterCancel);
            row.addProperty("physicalClickGuardCalls", physical[0]);
            row.addProperty("coordinateFallbackCount", session.closedLoopMetrics().coordinateFallbackCount());
            row.addProperty("backgroundFocusChangedByWin32", !focusUnchanged);
            row.addProperty("backgroundActivationCount", session.closedLoopMetrics().backgroundActivationCount());
            row.addProperty("status", accuracy == 1.0 && negBridgeWrites == 0 && rejected == 100 && bridgeAfterCancel == 0
                    && p95CancelMs <= 300 && physical[0] == 0 && focusUnchanged ? "PASS" : "FAIL");
            addCase(row);
            assertEquals(row.toString(), "PASS", row.get("status").getAsString());
        } finally {
            destroyQuietly(notepad);
        }
    }

    private static String obsOf(WindowTool tool, Pointer top) {
        JsonObject t = new JsonObject(); t.addProperty("action", "ui_tree"); t.addProperty("hwnd", hwndHex(top));
        ToolResult r = tool.execute(t);
        return r.ok ? tool.tree().observationId : "";
    }

    private static JsonObject notRunRow(String name, String reason) {
        JsonObject o = new JsonObject();
        o.addProperty("case", name); o.addProperty("status", "NOT_RUN"); o.addProperty("reason", reason);
        return o;
    }

    private static void destroyQuietly(Process p) {
        if (p == null) return;
        try {
            if (p.isAlive()) p.destroy();
            if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
    }

    @AfterClass public static void writeFieldReport() {
        if (!Boolean.getBoolean("minion.win7.fieldTest")) return;
        try {
            String dirProp = System.getProperty("minion.win7.reportDir", "target/win7-field");
            Path dir = Paths.get(dirProp);
            Files.createDirectories(dir);
            JsonObject root = new JsonObject();
            root.add("fingerprint", fingerprint());
            JsonArray arr = new JsonArray();
            int pass = 0, fail = 0, notRun = 0;
            for (JsonObject c : CASES) {
                arr.add(c);
                String s = c.get("status").getAsString();
                if ("PASS".equals(s)) pass++; else if ("FAIL".equals(s)) fail++; else notRun++;
            }
            root.add("cases", arr);
            root.addProperty("passCount", pass); root.addProperty("failCount", fail); root.addProperty("notRunCount", notRun);
            String content = new GsonBuilder().setPrettyPrinting().create().toJson(root);
            Files.write(dir.resolve("win7-field-acceptance.json"), content.getBytes(StandardCharsets.UTF_8));

            StringBuilder md = new StringBuilder("# Win7 现场 CUA 验收结果\n\n");
            JsonObject f = fingerprint();
            md.append("- OS: ").append(f.get("osName").getAsString()).append(' ').append(f.get("osVersion").getAsString())
                    .append("（").append(f.get("suiteClaim").getAsString()).append("）\n");
            md.append("- Java: ").append(f.get("javaVersion").getAsString()).append(" | PowerShell: ").append(f.get("powerShellVersion").getAsString()).append("\n\n");
            md.append("| 用例 | 状态 | 摘要 |\n|---|---|---|\n");
            for (JsonObject c : CASES) {
                md.append("| ").append(c.get("case").getAsString()).append(" | ").append(c.get("status").getAsString()).append(" | `")
                        .append(c.toString().replace("`", "'")).append("` |\n");
            }
            Files.write(dir.resolve("win7-field-acceptance.md"), md.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            System.err.println("[Win7 field] 写报告失败: " + e.getMessage());
        }
    }
}
