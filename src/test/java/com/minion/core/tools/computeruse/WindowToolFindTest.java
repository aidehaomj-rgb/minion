package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * Window ui_find：按关键词在控件树里直接找（2026-12-20 对标优化）。桥给的是写好的脚本输出（和 WindowToolUiaTest 同一份），
 * 窗口、缩放、鼠标都是替身：不碰真实桌面。
 */
public class WindowToolFindTest {
    private static final Pointer HWND = new Pointer(0x1234);
    private static final long HANDLE = 0x1234;
    // C: ref, depth, runtimeId, name, typeId, typeName, automationId, className, x, y, w, h, enabled, offscreen, patterns, hwnd
    private static final String TREE = "C\t1\t0\t42.1\t业务系统\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE + "\n"
            + "C\t2\t1\t42.2\t\t50033\tPane\t15\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678\n"
            + "C\t3\t1\t42.3\t确定\t50000\tButton\tok\tButton\t250\t320\t160\t80\tTrue\tFalse\tInvoke,\t5679\n"
            + "C\t4\t1\t42.4\t保存\t50000\tButton\tx\tButton\t0\t0\t0\t0\tFalse\tTrue\t\t5670\n"
            + "C\t5\t1\t42.5\t备注\t50004\tEdit\t\tEdit\t250\t420\t400\t100\tTrue\tFalse\tValue,\t0\n"
            + "S\t5\t0\nZ\n";

    private static final class FakeBridge implements UiaClient {
        int runs;
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            runs++;
            return UiaBridge.parse(TREE);
        }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final FakeBridge bridge = new FakeBridge();

    private WindowTool tool() {
        WindowTool tool = new WindowTool(session, bridge, (x, y) -> { });
        tool.foreground = () -> new Win32Gui.WindowInfo(HWND, "业务系统", 1, 100, 50, 400, 300);
        tool.scale = () -> 2.0;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>();
        return tool;
    }

    private static JsonObject find(String value) {
        JsonObject o = new JsonObject();
        o.addProperty("action", "ui_find");
        o.addProperty("value", value);
        return o;
    }

    private static String observationId(String output) {
        Matcher m = Pattern.compile("observationId=(\\S+)").matcher(output);
        assertTrue(output, m.find());
        return m.group(1);
    }

    @Test public void onlyTheMatchingControlsAreListedAndTheyCanStillBeOperatedByRef() throws Exception {
        WindowTool tool = tool();
        assertTrue(tool.isReadOnly(find("确定")));
        ToolResult out = tool.execute(find("确定"));
        assertTrue(out.output, out.ok);
        assertTrue(out.output, out.output.contains("命中 1 个"));
        assertTrue(out.output, out.output.contains("@c3 Button 「确定」"));
        assertFalse("没命中的控件不列出来", out.output.contains("「保存」") || out.output.contains("「备注」"));
        // ref 和同一时刻的 ui_tree 一致：命中的控件直接按 ref 调用
        JsonObject invoke = new JsonObject();
        invoke.addProperty("action", "ui_invoke");
        invoke.addProperty("ref", "@c3");
        invoke.addProperty("observationId", observationId(out.output));
        assertTrue(tool.execute(invoke).ok);
    }

    @Test public void theKeywordMatchesNameTypeNameClassAndAutomationIdIgnoringCase() throws Exception {
        WindowTool tool = tool();
        assertTrue(tool.execute(find("BUTTON")).output.contains("命中 2 个"));       // 类型名：确定、保存
        assertTrue(tool.execute(find("ok")).output.contains("命中 1 个"));             // 自动化ID
        assertTrue(tool.execute(find("notepad")).output.contains("命中 1 个"));        // 类名，不分大小写
        ToolResult none = tool.execute(find("不存在的字"));
        assertTrue(none.output, none.ok);
        assertTrue(none.output, none.output.contains("命中 0 个"));
    }

    @Test public void aMissingKeywordIsRejectedWithoutReadingTheTree() throws Exception {
        JsonObject missing = new JsonObject();
        missing.addProperty("action", "ui_find");
        ToolResult out = tool().execute(missing);
        assertFalse(out.ok);
        assertTrue(out.output, out.output.contains("ui_find 需要 value"));
        assertEquals(0, bridge.runs);
    }

    @Test public void findingIsReadOnlyAndStillWorksWhileTheDesktopIsPausedForTheUser() throws Exception {
        WindowTool tool = tool();
        session.markUncertain("Mouse.click");
        ToolResult out = new ComputerUseAuditor(tool, new ComputerUseConfig(), session).execute(find("确定"));
        assertTrue(out.output, out.ok);
        assertTrue(out.output, out.output.contains("@c3 Button 「确定」"));
        assertFalse("ui_find 的观察要留着（之后按 ref 操作控件靠它核对前台窗口）", session.latestObservationId().isEmpty());
    }
}
