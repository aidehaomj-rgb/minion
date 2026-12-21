package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** M3 UIA / Win32 后台通道：ui_set_range、后台 BM_CLICK、CB_SELECTSTRING+CBN_SELCHANGE、多行编辑框 EM_REPLACESEL。 */
public class WindowToolM3PatternsTest {
    private static final long HANDLE = 0x1234L;
    private static final Pointer HWND = new Pointer(HANDLE);
    private static final String ROOT = "C\t1\t0\t42.1\t业务窗口\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE;
    private static final String BUTTON_PLAIN = "C\t2\t1\t42.2\t提交\t50000\tButton\tok\tButton\t250\t320\t160\t80\tTrue\tFalse\t\t5679";
    private static final String BUTTON_INVOKE = "C\t3\t1\t42.3\t确定\t50000\tButton\tok2\tButton\t250\t420\t160\t80\tTrue\tFalse\tInvoke,\t5680";
    private static final String COMBO = "C\t4\t1\t42.4\t城市\t50009\tComboBox\tcmb\tComboBox\t250\t520\t200\t30\tTrue\tFalse\t\t5681";
    private static final String MULTI_EDIT = "C\t5\t1\t42.5\t备注\t50004\tEdit\tedit\tEdit\t250\t560\t400\t100\tTrue\tFalse\t\t5682";
    private static final String RANGE = "C\t6\t1\t42.6\t音量\t50015\tSlider\tvol\tSlider\t250\t700\t200\t30\tTrue\tFalse\tRange,\t5683";
    private static final String TREE = ROOT + "\n" + BUTTON_PLAIN + "\n" + BUTTON_INVOKE + "\n" + COMBO + "\n"
            + MULTI_EDIT + "\n" + RANGE + "\nS\t6\t0\nZ\n";

    private static final class FakeBridge implements UiaClient {
        final List<UiaBridge.Request> requests = new ArrayList<UiaBridge.Request>();
        String rangeResult = "R\trange:50.0|0|100|5\nZ\n";
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            requests.add(request);
            if ("tree".equals(request.op)) return UiaBridge.parse(TREE);
            if ("range".equals(request.op)) return UiaBridge.parse(rangeResult);
            return UiaBridge.parse("R\t" + request.op + ":done\nZ\n");
        }
    }

    private static final class FakeBackground implements WindowTool.BackgroundWin32 {
        final List<String> calls = new ArrayList<String>();
        final List<String> texts = new ArrayList<String>();
        String clickError, comboError, editError;
        @Override public String clickButton(Pointer hwnd, String className) {
            calls.add("click:" + Pointer.nativeValue(hwnd) + ":" + className);
            return clickError;
        }
        @Override public String selectCombo(Pointer hwnd, String className, String itemText) {
            calls.add("combo:" + Pointer.nativeValue(hwnd) + ":" + className);
            texts.add(itemText);
            return comboError;
        }
        @Override public String replaceMultilineEdit(Pointer hwnd, String className, String text) {
            calls.add("edit:" + Pointer.nativeValue(hwnd) + ":" + className);
            texts.add(text);
            return editError;
        }
    }

    private static final class FakeText implements WindowTool.ControlText {
        final List<String> writes = new ArrayList<String>();
        String stored = "第一行\r\n第二行";
        int getCalls;
        @Override public boolean set(Pointer hwnd, String value) { writes.add(value); stored = value; return true; }
        @Override public String get(Pointer hwnd) { getCalls++; return stored; }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final FakeBridge bridge = new FakeBridge();
    private final FakeBackground background = new FakeBackground();
    private final FakeText text = new FakeText();
    private final List<int[]> clicks = new ArrayList<int[]>();
    private final int[] style = {0};
    private final boolean[] childAlive = {true};
    private final boolean[] rootOwned = {true};
    private WindowTool tool;

    private WindowTool tool() {
        session.setForegroundFingerprint(() -> "fg");
        tool = new WindowTool(session, bridge, (x, y) -> clicks.add(new int[] {x, y}));
        final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND, "业务窗口 - 测试", 4242, 200, 100, 800, 600);
        tool.windows = title -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
        tool.byHandle = handle -> handle == HANDLE ? target : null;
        tool.foreground = () -> target;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>();
        tool.scale = () -> 1.0;
        tool.windowClass = hwnd -> {
            long v = Pointer.nativeValue(hwnd);
            if (v == 5679L || v == 5680L) return "Button";
            if (v == 5681L) return "ComboBox";
            if (v == 5682L) return "Edit";
            return "Slider";
        };
        tool.hitTest = (x, y, root) -> true;
        tool.belongsToRoot = (child, root) -> rootOwned[0];
        tool.isWindow = hwnd -> Pointer.nativeValue(hwnd) != 5679L || childAlive[0];
        tool.isHung = hwnd -> false;
        tool.isIconic = hwnd -> false;
        tool.foregroundFingerprint = () -> "fg";
        tool.modalDialogs = w -> new ArrayList<Win32Gui.WindowInfo>();
        tool.windowStyle = hwnd -> Pointer.nativeValue(hwnd) == 5682L ? style[0] : 0;
        tool.text = text;
        tool.backgroundWin32 = background;
        return tool;
    }

    private static JsonObject args(String action, String ref, String observationId) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        if (ref != null) o.addProperty("ref", ref);
        if (observationId != null) o.addProperty("observationId", observationId);
        return o;
    }

    private void tree() {
        JsonObject tree = new JsonObject();
        tree.addProperty("action", "ui_tree");
        tree.addProperty("hwnd", "0x1234");
        ToolResult listed = tool.execute(tree);
        assertTrue(listed.output, listed.ok);
    }

    private JsonObject background(String action, String ref) {
        JsonObject o = args(action, ref, tool.tree().observationId);
        o.addProperty("background", true);
        return o;
    }

    @Test public void setRangeDispatchesRangePatternAndVerifiesReadback() {
        tool();
        tree();
        JsonObject range = background("ui_set_range", "@c6");
        range.addProperty("value", 50);
        ToolResult result = tool.execute(range);
        assertTrue(result.output, result.ok);
        UiaBridge.Request sent = bridge.requests.get(bridge.requests.size() - 1);
        assertEquals("range", sent.op);
        assertEquals("50.0", sent.value);
        assertTrue(result.output, result.output.contains("数值=50.0"));
        assertTrue(result.output, result.output.contains("范围 0–100"));
        assertTrue(result.output, result.output.contains("步长 5"));
        assertTrue(result.output, result.output.contains("回读核验通过"));
        assertTrue(result.output, result.output.contains("后台静默"));
        assertTrue(clicks.isEmpty());
        assertTrue("M1：Window 常驻描述 ≤250 字符", tool.description().length() <= 250);
        String prompt = com.minion.core.agent.AgentDefinitions.computer().systemPrompt;
        assertTrue("详细范式沉淀到 COMPUTER_PROMPT", prompt.contains("ui_set_range") && prompt.contains("RangeValuePattern"));
        assertTrue(tool.isHighRisk(args("ui_set_range", "@c6", null)));
        assertFalse(tool.isReadOnly(args("ui_set_range", "@c6", null)));
        String detail = tool.riskDetail(range);
        assertNotNull(detail);
        assertTrue(detail, detail.startsWith("【后台静默】设置窗口里控件 @c6 的数值"));
        assertTrue(detail, detail.contains("业务窗口"));
        String script = UiaBridge.script();
        assertTrue(script.contains("RangeValuePattern"));
        assertTrue(script.matches("[\\x00-\\x7F]+"));
        assertTrue("脚本长度=" + script.length(), script.length() <= 11000);
        String daemon = UiaBridge.daemonScript();
        assertTrue("常驻脚本长度=" + daemon.length(), daemon.length() <= 11000);
    }

    @Test public void setRangeRejectsBadValuesAndReportsScriptValidationErrors() {
        tool();
        tree();
        int before = bridge.requests.size();
        JsonObject missing = background("ui_set_range", "@c6");
        ToolResult rejected = tool.execute(missing);
        assertFalse(rejected.ok);
        assertTrue(rejected.noSideEffect);
        JsonObject array = background("ui_set_range", "@c6");
        JsonArray values = new JsonArray(); values.add(50);
        array.add("value", values);
        ToolResult badType = tool.execute(array);
        assertFalse(badType.ok);
        assertTrue(badType.noSideEffect);
        JsonObject textValue = background("ui_set_range", "@c6");
        textValue.addProperty("value", "abc");
        assertFalse(tool.execute(textValue).ok);
        assertEquals("非法参数不调桥", before, bridge.requests.size());

        bridge.rangeResult = "E\tout of range: 0.0..100.0\nZ\n";
        JsonObject out = background("ui_set_range", "@c6");
        out.addProperty("value", 120);
        ToolResult outResult = tool.execute(out);
        assertFalse(outResult.output, outResult.ok);
        assertTrue(outResult.output, outResult.output.contains("数值超出控件范围"));
        assertTrue(outResult.output, outResult.output.contains("out of range"));

        tree();
        bridge.rangeResult = "E\tnot on step: 5\nZ\n";
        JsonObject step = background("ui_set_range", "@c6");
        step.addProperty("value", 7);
        ToolResult stepResult = tool.execute(step);
        assertFalse(stepResult.output, stepResult.ok);
        assertTrue(stepResult.output, stepResult.output.contains("步长"));

        tree();
        bridge.rangeResult = "R\trange:40.0|0|100|5\nZ\n";
        JsonObject mismatch = background("ui_set_range", "@c6");
        mismatch.addProperty("value", 50);
        ToolResult mismatchResult = tool.execute(mismatch);
        assertFalse(mismatchResult.output, mismatchResult.ok);
        assertTrue(mismatchResult.output, mismatchResult.output.contains("回读核验不一致"));

        tree();
        bridge.rangeResult = "E\tno RangeValuePattern\nZ\n";
        JsonObject noPattern = background("ui_set_range", "@c6");
        noPattern.addProperty("value", 5);
        ToolResult noPatternResult = tool.execute(noPattern);
        assertFalse(noPatternResult.ok);
        assertTrue(noPatternResult.output, noPatternResult.output.contains("不支持 RangeValuePattern"));

        tree();
        bridge.rangeResult = "E\tthe control is read-only\nZ\n";
        JsonObject readOnly = background("ui_set_range", "@c6");
        readOnly.addProperty("value", 5);
        assertTrue(tool.execute(readOnly).output.contains("只读"));
        assertTrue("绝不回退物理点击", clicks.isEmpty());
    }

    @Test public void backgroundInvokePrefersInvokePatternThenFallsBackToWmClickForButtons() {
        tool();
        tree();
        JsonObject plain = background("ui_invoke", "@c2");
        ToolResult clicked = tool.execute(plain);
        assertTrue(clicked.output, clicked.ok);
        assertEquals(Arrays.asList("click:5679:Button"), background.calls);
        assertTrue(clicked.output, clicked.output.contains("Win32 BM_CLICK"));
        assertTrue("不调桥的 invoke", bridge.requests.size() == 1);
        assertTrue("绝不回退物理点击", clicks.isEmpty());

        tree();
        JsonObject invoke = background("ui_invoke", "@c3");
        ToolResult invoked = tool.execute(invoke);
        assertTrue(invoked.output, invoked.ok);
        assertEquals("InvokePattern 优先：不调 BM_CLICK", 1, background.calls.size());
        assertEquals("invoke", bridge.requests.get(bridge.requests.size() - 1).op);
        assertTrue(invoked.output, invoked.output.contains("InvokePattern"));

        tree();
        rootOwned[0] = false;
        JsonObject notOwned = background("ui_invoke", "@c2");
        ToolResult refused = tool.execute(notOwned);
        assertFalse(refused.ok);
        assertTrue(refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("归属"));
        assertEquals("归属核验失败不发送 BM_CLICK", 1, background.calls.size());
        rootOwned[0] = true;

        tree();
        childAlive[0] = false;
        JsonObject dead = background("ui_invoke", "@c2");
        ToolResult deadResult = tool.execute(dead);
        assertFalse(deadResult.ok);
        assertTrue(deadResult.noSideEffect);
        assertTrue(deadResult.output, deadResult.output.contains("句柄已失效"));
        childAlive[0] = true;

        tree();
        background.clickError = "目标没有响应";
        ToolResult failed = tool.execute(background("ui_invoke", "@c2"));
        assertFalse(failed.ok);
        assertTrue(failed.output, failed.output.contains("BM_CLICK") && failed.output.contains("目标没有响应"));
        assertTrue("失败也不回退物理点击", clicks.isEmpty());
    }

    @Test public void backgroundSelectUsesComboSelectStringAndNotifiesChange() {
        tool();
        tree();
        JsonObject select = background("ui_select", "@c4");
        select.addProperty("value", "北京");
        ToolResult result = tool.execute(select);
        assertTrue(result.output, result.ok);
        assertEquals(Arrays.asList("combo:5681:ComboBox"), background.calls);
        assertEquals(Arrays.asList("北京"), background.texts);
        assertTrue(result.output, result.output.contains("CB_SELECTSTRING"));
        assertTrue(result.output, result.output.contains("CBN_SELCHANGE"));
        assertTrue(background.clickError == null);
        assertTrue("只调了读树的桥", bridge.requests.size() == 1);

        tree();
        JsonObject missing = background("ui_select", "@c4");
        ToolResult refused = tool.execute(missing);
        assertFalse(refused.ok);
        assertTrue(refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("value"));
        assertEquals(1, background.calls.size());

        tree();
        JsonObject notCombo = background("ui_select", "@c2");
        notCombo.addProperty("value", "x");
        ToolResult noFallback = tool.execute(notCombo);
        assertFalse(noFallback.ok);
        assertTrue(noFallback.noSideEffect);
        assertTrue(noFallback.output, noFallback.output.contains("ComboBox"));
        assertEquals(1, background.calls.size());

        tree();
        background.comboError = "下拉框没有匹配项";
        JsonObject comboFail = background("ui_select", "@c4");
        comboFail.addProperty("value", "不存在");
        ToolResult failed = tool.execute(comboFail);
        assertFalse(failed.ok);
        assertTrue(failed.output, failed.output.contains("CB_SELECTSTRING") && failed.output.contains("没有匹配项"));
        assertTrue(clicks.isEmpty());
    }

    @Test public void backgroundSelectRejectsTooLongComboItemValue() {
        tool();
        tree();
        JsonObject tooLong = background("ui_select", "@c4");
        StringBuilder longItem = new StringBuilder();
        for (int i = 0; i < UiaBridge.VALUE_LIMIT + 1; i++) longItem.append('x');
        tooLong.addProperty("value", longItem.toString());
        ToolResult result = tool.execute(tooLong);
        assertFalse("超长 value 必须拒绝", result.ok);
        assertTrue(result.noSideEffect);
        assertTrue(result.output, result.output.contains("太长"));
        assertTrue("超长 value 不调后台原生", background.calls.isEmpty());
    }

    @Test public void backgroundSelectRejectsNulComboItemValue() {
        tool();
        tree();
        JsonObject nul = background("ui_select", "@c4");
        nul.addProperty("value", "北\u0000京");
        ToolResult result = tool.execute(nul);
        assertFalse("含 NUL 的 value 必须拒绝（WString 会截断）", result.ok);
        assertTrue(result.noSideEffect);
        assertTrue(result.output, result.output.contains("NUL"));
        assertTrue("含 NUL value 不调后台原生", background.calls.isEmpty());
    }

    @Test public void backgroundMultilineEditUsesEmReplaceSelAfterReadOnlyOwnershipAndMultilineChecks() {
        style[0] = 0x0004;   // ES_MULTILINE
        tool();
        tree();
        JsonObject write = background("ui_set_value", "@c5");
        write.addProperty("value", "第一行\n第二行");
        ToolResult result = tool.execute(write);
        assertTrue(result.output, result.ok);
        assertEquals(Arrays.asList("edit:5682:Edit"), background.calls);
        assertEquals(Arrays.asList("第一行\n第二行"), background.texts);
        assertTrue(result.output, result.output.contains("EM_REPLACESEL"));
        assertTrue(result.output, result.output.contains("第一行\r\n第二行"));
        assertTrue("走 EM_REPLACESEL 时不再调 WM_SETTEXT", text.writes.isEmpty());
        assertEquals("a\r\nb\r\nc", Win32Gui.normalizeMultilineText("a\nb\r\nc"));
        assertEquals("a\r\nb", Win32Gui.normalizeMultilineText("a\r\nb"));

        tree();
        style[0] = 0x0004 | 0x0800;   // ES_READONLY
        JsonObject readOnly = background("ui_set_value", "@c5");
        readOnly.addProperty("value", "x");
        ToolResult readOnlyResult = tool.execute(readOnly);
        assertFalse(readOnlyResult.ok);
        assertTrue(readOnlyResult.output, readOnlyResult.output.contains("只读"));
        assertEquals(1, background.calls.size());

        tree();
        style[0] = 0x0004;
        rootOwned[0] = false;
        JsonObject notOwned = background("ui_set_value", "@c5");
        notOwned.addProperty("value", "x");
        ToolResult refused = tool.execute(notOwned);
        assertFalse(refused.ok);
        assertTrue(refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("归属"));
        assertEquals(1, background.calls.size());
        rootOwned[0] = true;

        tree();
        style[0] = 0;   // 单行编辑框保持既有 WM_SETTEXT 路径
        JsonObject single = background("ui_set_value", "@c5");
        single.addProperty("value", "单行");
        ToolResult singleResult = tool.execute(single);
        assertTrue(singleResult.output, singleResult.ok);
        assertEquals(Arrays.asList("单行"), text.writes);
        assertEquals("单行不走 EM_REPLACESEL", 1, background.calls.size());

        tree();
        style[0] = 0x0004;
        background.editError = "EM_REPLACESEL 未返回";
        JsonObject failed = background("ui_set_value", "@c5");
        failed.addProperty("value", "x");
        ToolResult failedResult = tool.execute(failed);
        assertFalse(failedResult.ok);
        assertTrue(failedResult.output, failedResult.output.contains("写入") && failedResult.output.contains("EM_REPLACESEL 未返回"));
    }

    @Test public void win32HelperClassificationIsPureAndSafe() {
        assertTrue(Win32Gui.isButtonClass("Button"));
        assertTrue(Win32Gui.isButtonClass("WindowsForms10.BUTTON.app.0.1"));
        assertFalse(Win32Gui.isButtonClass("Edit"));
        assertTrue(Win32Gui.isComboBoxClass("ComboBox"));
        assertTrue(Win32Gui.isComboBoxClass("WindowsForms10.COMBOBOX.app.0.1"));
        assertFalse(Win32Gui.isComboBoxClass("Edit"));
        assertTrue(Win32Gui.isMultilineStyle(0x0004));
        assertTrue(Win32Gui.isReadOnlyStyle(0x0800));
        assertTrue(Win32Gui.isPasswordStyle(0x0020));
        assertFalse(Win32Gui.isMultilineStyle(0x0020));
        assertTrue(Win32Gui.ownedVisibleDialogs(null).isEmpty());
        assertTrue(Win32Gui.ownedVisibleDialogs(new Win32Gui.WindowInfo(null, "x", 1, 0, 0, 1, 1)).isEmpty());
    }

    @Test public void hungWindowIsRejectedBeforeReadingTreeOrControlAction() {
        tool();
        tool.isHung = hwnd -> true;
        JsonObject tree = new JsonObject();
        tree.addProperty("action", "ui_tree");
        tree.addProperty("hwnd", "0x1234");
        ToolResult listed = tool.execute(tree);
        assertFalse(listed.ok);
        assertTrue(listed.noSideEffect);
        assertTrue(listed.output, listed.output.contains("假死"));
        assertEquals("假死窗口不再启动 UIA 桥等 30 秒", 0, bridge.requests.size());

        tool.isHung = hwnd -> false;
        tree();
        tool.isHung = hwnd -> true;
        JsonObject set = args("ui_set_value", "@c5", tool.tree().observationId);
        set.addProperty("value", "x");
        ToolResult action = tool.execute(set);
        assertFalse(action.ok);
        assertTrue(action.noSideEffect);
        assertTrue(action.output, action.output.contains("假死"));
        assertTrue("假死预检在派发之前，不写控件", text.writes.isEmpty());
        assertTrue("假死预检不调桥动作", bridge.requests.size() == 1);
    }
}
