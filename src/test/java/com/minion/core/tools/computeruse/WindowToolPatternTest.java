package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class WindowToolPatternTest {
    private static final class Bridge implements UiaClient {
        final UiaBridge.Control control = new UiaBridge.Control();
        final List<String> operations = new ArrayList<String>();
        Bridge() {
            control.ref = 1; control.runtimeId = "1.2"; control.name = "选项"; control.typeId = 50000;
            control.controlType = "CheckBox"; control.automationId = "option"; control.className = "CheckBox";
            control.x = 0; control.y = 0; control.w = 100; control.h = 100; control.enabled = true;
            control.patterns = "Toggle,Select,Expand,";
        }
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            UiaBridge.Result result = new UiaBridge.Result(); result.complete = true;
            if ("tree".equals(request.op)) { result.controls.add(control); result.count = 1; }
            else { operations.add(request.op); result.action = request.op + ":done"; }
            return result;
        }
    }

    @Test public void semanticPatternsAreDispatchedAndReadBackWithoutCoordinateClicks() {
        ComputerUseSession session = new ComputerUseSession();
        Bridge bridge = new Bridge();
        WindowTool tool = new WindowTool(session, bridge, (x, y) -> fail("Pattern 动作不应退回坐标点击"));
        Win32Gui.WindowInfo window = new Win32Gui.WindowInfo(new Pointer(123), "测试窗口", 7, 0, 0, 100, 100);
        tool.foreground = () -> window;
        tool.menu = hwnd -> Collections.emptyList();
        tool.scale = () -> 1.0;
        for (String action : new String[]{"ui_toggle", "ui_select", "ui_expand", "ui_collapse"}) {
            JsonObject tree = new JsonObject(); tree.addProperty("action", "ui_tree");
            ToolResult listed = tool.execute(tree);
            assertTrue(listed.output, listed.ok);
            JsonObject args = new JsonObject(); args.addProperty("action", action); args.addProperty("ref", "@c1");
            args.addProperty("observationId", tool.tree().observationId);
            ToolResult result = tool.execute(args);
            assertTrue(result.output, result.ok);
            assertTrue(result.output, result.output.contains(action.substring(3) + ":done"));
        }
        assertEquals("[toggle, select, expand, collapse]", bridge.operations.toString());
        String script = UiaBridge.script();
        assertTrue(script.contains("TogglePattern"));
        assertTrue(script.contains("SelectionItemPattern"));
        assertTrue(script.contains("ExpandCollapsePattern"));
    }
}
