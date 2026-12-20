package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** M3：同 PID 且 GW_OWNER == 目标窗口的可见模态子弹窗自动发现与提示，异常安全降级。 */
public class WindowToolModalDialogTest {
    private static final long HANDLE = 0x1234L;
    private static final Pointer HWND = new Pointer(HANDLE);
    private static final String ROOT = "C\t1\t0\t42.1\t业务系统\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE;
    private static final String EDIT = "C\t2\t1\t42.2\t备注\t50004\tEdit\tnote\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678";
    private static final String TREE = ROOT + "\n" + EDIT + "\nS\t2\t0\nZ\n";

    private static final class FakeBridge implements UiaClient {
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            if ("tree".equals(request.op)) return UiaBridge.parse(TREE);
            return UiaBridge.parse("R\t" + request.op + ":done\nZ\n");
        }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final List<String> writes = new ArrayList<String>();
    private final List<Win32Gui.WindowInfo> dialogs = new ArrayList<Win32Gui.WindowInfo>();
    private RuntimeException dialogFailure;
    private WindowTool tool;

    private WindowTool tool() {
        session.setForegroundFingerprint(() -> "fg");
        tool = new WindowTool(session, new FakeBridge(), (x, y) -> { });
        final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND, "业务系统 - 记账", 4242, 200, 100, 800, 600);
        tool.windows = title -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
        tool.byHandle = handle -> handle == HANDLE ? target : null;
        tool.foreground = () -> target;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>();
        tool.scale = () -> 1.0;
        tool.isWindow = hwnd -> true;
        tool.isHung = hwnd -> false;
        tool.isIconic = hwnd -> false;
        tool.belongsToRoot = (child, root) -> true;
        tool.windowClass = hwnd -> "Edit";
        tool.windowStyle = hwnd -> 0;
        tool.modalDialogs = window -> {
            if (dialogFailure != null) throw dialogFailure;
            return new ArrayList<Win32Gui.WindowInfo>(dialogs);
        };
        tool.text = new WindowTool.ControlText() {
            @Override public boolean set(Pointer hwnd, String value) { writes.add(value); return true; }
            @Override public String get(Pointer hwnd) { return writes.isEmpty() ? "" : writes.get(writes.size() - 1); }
        };
        return tool;
    }

    private void appendTree() {
        JsonObject tree = new JsonObject();
        tree.addProperty("action", "ui_tree");
        tree.addProperty("title", "业务系统");
        assertTrue(tool.execute(tree).ok);
    }

    @Test public void uiTreeAndFindPromptModalDialog() {
        tool();
        dialogs.add(new Win32Gui.WindowInfo(new Pointer(0x9001L), "确认保存", 4242, 300, 300, 320, 160));
        JsonObject tree = new JsonObject();
        tree.addProperty("action", "ui_tree");
        tree.addProperty("title", "业务系统");
        ToolResult listed = tool.execute(tree);
        assertTrue(listed.output, listed.ok);
        assertTrue(listed.output, listed.output.contains("modalDialog={hwnd=0x9001, title=「确认保存」}"));
        JsonObject find = new JsonObject();
        find.addProperty("action", "ui_find");
        find.addProperty("title", "业务系统");
        find.addProperty("value", "备注");
        ToolResult found = tool.execute(find);
        assertTrue(found.output, found.ok);
        assertTrue(found.output, found.output.contains("modalDialog={hwnd=0x9001, title=「确认保存」}"));

        dialogs.clear();
        JsonObject quiet = new JsonObject();
        quiet.addProperty("action", "ui_tree");
        quiet.addProperty("title", "业务系统");
        ToolResult noDialog = tool.execute(quiet);
        assertTrue(noDialog.output, noDialog.ok);
        assertFalse("没有弹窗就不提示", noDialog.output.contains("modalDialog="));
    }

    @Test public void controlAndLayoutActionsAlsoAppendModalHint() {
        tool();
        dialogs.add(new Win32Gui.WindowInfo(new Pointer(0x9001L), "确认保存", 4242, 300, 300, 320, 160));
        appendTree();
        JsonObject set = new JsonObject();
        set.addProperty("action", "ui_set_value");
        set.addProperty("ref", "@c2");
        set.addProperty("observationId", tool.tree().observationId);
        set.addProperty("value", "x");
        set.addProperty("background", true);
        ToolResult updated = tool.execute(set);
        assertTrue(updated.output, updated.ok);
        assertTrue(updated.output, updated.output.contains("modalDialog={hwnd=0x9001, title=「确认保存」}"));

        tool.activator = w -> Win32Gui.ActivateStatus.FOREGROUND_LOCKED;
        JsonObject activate = new JsonObject();
        activate.addProperty("action", "activate");
        activate.addProperty("title", "业务系统");
        ToolResult blocked = tool.execute(activate);
        assertFalse(blocked.output, blocked.ok);
        assertTrue(blocked.output, blocked.output.contains("激活失败"));
        assertTrue("失败结果也带弹窗提示", blocked.output.contains("modalDialog={hwnd=0x9001, title=「确认保存」}"));
    }

    @Test public void dialogScanFailureDegradesSafelyAndIsBounded() {
        tool();
        dialogFailure = new RuntimeException("access denied");
        JsonObject tree = new JsonObject();
        tree.addProperty("action", "ui_tree");
        tree.addProperty("title", "业务系统");
        ToolResult safe = tool.execute(tree);
        assertTrue(safe.output, safe.ok);
        assertFalse(safe.output, safe.output.contains("modalDialog="));
        dialogFailure = null;

        for (int i = 0; i < 8; i++)
            dialogs.add(new Win32Gui.WindowInfo(new Pointer(0x9100L + i), "弹窗" + i, 4242, 0, 0, 10, 10));
        ToolResult bounded = tool.execute(tree);
        assertTrue(bounded.output, bounded.ok);
        int count = bounded.output.split("modalDialog=", -1).length - 1;
        assertTrue("提示最多列 5 个弹窗，实际 " + count, count <= 5);
        assertTrue(count >= 1);
    }
}
