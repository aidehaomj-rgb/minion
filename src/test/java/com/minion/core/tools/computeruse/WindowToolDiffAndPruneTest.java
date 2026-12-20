package com.minion.core.tools.computeruse;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * M0 余项首批（方案 A）：ui_tree 的 prune 默认值/安全剪枝、跨快照稳定 ref、runtimeId 身份比对与 diff=true 输出。
 * 桥给的是写好的脚本输出，窗口、缩放、鼠标都是替身：不碰真实桌面。
 */
public class WindowToolDiffAndPruneTest {
    private static final Pointer HWND = new Pointer(0x1234);
    private static final long HANDLE = 0x1234;
    private static final Pointer HWND_B = new Pointer(0x5678);
    private static final long HANDLE_B = 0x5678;

    // C: ref, depth, runtimeId, name, typeId, typeName, automationId, className, x, y, w, h, enabled, offscreen, patterns, hwnd
    private static final String ROOT = c(1, 0, "42.1", "业务系统", 50032, "Window", "", "Notepad", 200, 100, 800, 600, true, false, "", HANDLE);
    private static final String EDIT = c(2, 1, "42.2", "", 50033, "Pane", "15", "Edit", 250, 200, 400, 100, true, false, "", 5678);
    private static final String OK = c(3, 1, "42.3", "确定", 50000, "Button", "ok", "Button", 250, 320, 160, 80, true, false, "Invoke,", 5679);
    private static final String SAVE = c(4, 1, "42.4", "保存", 50000, "Button", "save", "Button", 250, 400, 160, 80, true, false, "Invoke,", 5670);
    private static final String NOTE = c(5, 1, "42.5", "备注", 50004, "Edit", "note", "Edit", 250, 480, 400, 100, true, false, "Value,", 0);
    private static final String STANDARD = tree(ROOT, EDIT, OK, SAVE, NOTE);
    private static final String EDIT_LOCATED = "T\t0\t1\t42.2\t\t50033\tPane\t15\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678\n"
            + "H\t1\t450\t250\t\tControlType.Pane\t15\tEdit\nZ\n";

    private static final class FakeBridge implements UiaClient {
        final List<UiaBridge.Request> requests = new ArrayList<UiaBridge.Request>();
        String tree;
        String locate = "";
        String invoke = "R\tinvoke\nZ\n";
        String setValue = "R\tsetValue\nZ\n";
        String other = "R\ttoggle:On\nZ\n";

        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            requests.add(request);
            if ("tree".equals(request.op)) return UiaBridge.parse(tree);
            if ("locate".equals(request.op)) return UiaBridge.parse(locate);
            if ("invoke".equals(request.op)) return UiaBridge.parse(invoke);
            if ("setValue".equals(request.op)) return UiaBridge.parse(setValue);
            return UiaBridge.parse(other);
        }
    }

    private static final class RecordingClicker implements WindowTool.Clicker {
        final List<int[]> clicks = new ArrayList<int[]>();

        @Override public void click(int x, int y) { clicks.add(new int[] {x, y}); }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final FakeBridge bridge = new FakeBridge();
    private final RecordingClicker clicker = new RecordingClicker();
    private final List<Win32Gui.MenuItem> menu = new ArrayList<Win32Gui.MenuItem>();
    private final List<String> written = new ArrayList<String>();
    private final List<Win32Gui.WindowInfo> windows = new ArrayList<Win32Gui.WindowInfo>();
    private WindowTool tool;

    private static String c(int ref, int depth, String rid, String name, int typeId, String type, String auto, String cls,
                            int x, int y, int width, int height, boolean enabled, boolean offscreen, String patterns, long hwnd) {
        return "C\t" + ref + "\t" + depth + "\t" + rid + "\t" + name + "\t" + typeId + "\t" + type + "\t" + auto
                + "\t" + cls + "\t" + x + "\t" + y + "\t" + width + "\t" + height + "\t" + (enabled ? "True" : "False")
                + "\t" + (offscreen ? "True" : "False") + "\t" + patterns + "\t" + hwnd;
    }

    private static String tree(String... controls) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < controls.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(controls[i]);
        }
        return sb.append("\nS\t").append(controls.length).append("\t0\nZ\n").toString();
    }

    private static Win32Gui.WindowInfo window(Pointer hwnd, String title) {
        return new Win32Gui.WindowInfo(hwnd, title, 4242, 200, 100, 800, 600);
    }

    private WindowTool tool() {
        tool = new WindowTool(session, bridge, clicker);
        bridge.requests.clear();
        if (windows.isEmpty()) windows.add(window(HWND, "业务系统"));
        tool.windows = title -> {
            List<Win32Gui.WindowInfo> out = new ArrayList<Win32Gui.WindowInfo>();
            for (Win32Gui.WindowInfo w : windows) if (w.title.contains(title)) out.add(w);
            return out;
        };
        tool.byHandle = handle -> {
            for (Win32Gui.WindowInfo w : windows) if (Pointer.nativeValue(w.hwnd) == handle) return w;
            return null;
        };
        tool.foreground = () -> windows.isEmpty() ? null : windows.get(0);
        tool.scale = () -> 1.0;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>(menu);
        tool.windowClass = hwnd -> hwnd.equals(new Pointer(5678)) ? "Edit" : "?";
        tool.text = new WindowTool.ControlText() {
            @Override public boolean set(Pointer hwnd, String value) { written.add(value); return true; }
            @Override public String get(Pointer hwnd) { return written.isEmpty() ? "" : written.get(written.size() - 1); }
        };
        tool.hitTest = (x, y, root) -> true;
        tool.belongsToRoot = (child, root) -> true;
        return tool;
    }

    private static JsonObject arg(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    private static JsonObject treeArgs(String title) {
        JsonObject o = arg("ui_tree");
        o.addProperty("title", title);
        return o;
    }

    private static JsonObject flag(JsonObject o, String key, boolean value) {
        o.addProperty(key, value);
        return o;
    }

    private static JsonObject withValue(JsonObject o, String value) {
        o.addProperty("value", value);
        return o;
    }

    private JsonObject action(String action, String ref) {
        JsonObject o = arg(action);
        o.addProperty("ref", ref);
        o.addProperty("observationId", tool.tree().observationId);
        return o;
    }

    private static void seedTree(WindowTool tool, WindowTool.Tree tree) throws Exception {
        Field field = WindowTool.class.getDeclaredField("tree");
        field.setAccessible(true);
        field.set(tool, tree);
    }

    private static WindowTool.Tree withMaxRef(WindowTool.Tree old, int maxRef) {
        return new WindowTool.Tree(old.observationId, old.title, old.pid, old.hwnd, old.entries, old.uiaCount,
                old.truncated, old.menuCount, old.factor, old.coordsTrusted, old.pruned, old.refsCarried, maxRef,
                old.allByKey, old.visibleByKey, old.partialView);
    }

    private static String[] manyControls(int count) {
        String[] out = new String[count];
        for (int i = 0; i < count; i++) {
            if (i == 0) out[i] = ROOT;
            else out[i] = c(i + 1, 1, "60." + i, "按钮" + i, 50000, "Button", "a" + i, "Button",
                    10, 10, 100, 40, true, false, "Invoke,", 0);
        }
        return out;
    }

    private static boolean hasDiffLine(String output, char sign, String ref, String text) {
        for (String line : output.split("\n"))
            if (line.startsWith(sign + " ") && line.contains(ref) && line.contains(text)) return true;
        return false;
    }

    private static WindowTool.Entry entryAt(WindowTool tool, String ref) {
        assertNotNull("应存在控件 " + ref, tool.tree().find(ref));
        return tool.tree().find(ref);
    }

    private static WindowTool.Entry entry(UiaBridge.Control control, int[] rect) {
        return new WindowTool.Entry("@c1", 1, control, null, rect);
    }

    private static UiaBridge.Control control(String rid, String name, int typeId, String type, String auto, String cls,
                                             boolean enabled, boolean offscreen, String patterns) {
        UiaBridge.Control c = new UiaBridge.Control();
        c.runtimeId = rid;
        c.name = name;
        c.typeId = typeId;
        c.controlType = type;
        c.automationId = auto;
        c.className = cls;
        c.enabled = enabled;
        c.offscreen = offscreen;
        c.patterns = patterns;
        return c;
    }

    // ---- prune 默认值、容错、剪枝与 Edit 保护 ----

    @Test public void pruneDefaultsToFalseAndToleratesOddArgumentTypes() {
        String plain = c(6, 1, "42.6", "", 50033, "Pane", "", "", 250, 560, 400, 100, true, false, "", 0);
        bridge.tree = tree(ROOT, EDIT, OK, SAVE, NOTE, plain);
        tool();
        ToolResult r = tool.execute(treeArgs("业务系统"));
        assertTrue(r.output, r.ok);
        assertTrue("不传 prune 默认保留完整树", r.output.contains("@c6 Pane"));
        assertFalse("默认不出现剪枝提示", r.output.contains("已剪枝"));
        assertFalse(tool.tree().pruned);

        JsonObject nullPrune = treeArgs("业务系统");
        nullPrune.add("prune", JsonNull.INSTANCE);
        r = tool.execute(nullPrune);
        assertTrue(r.output, r.ok);
        assertTrue("prune=null 按缺失处理，回退默认 false", r.output.contains("@c6 Pane"));
        assertFalse(tool.tree().pruned);

        for (String raw : new String[] {"{}", "[true]"}) {
            JsonObject odd = treeArgs("业务系统");
            odd.add("prune", JsonParser.parseString(raw));
            r = tool.execute(odd);
            assertTrue(raw + ": " + r.output, r.ok);
            assertTrue("非法类型回退默认 false: " + raw, r.output.contains("@c6 Pane"));
            assertFalse(tool.tree().pruned);
        }

        JsonObject stringFalse = treeArgs("业务系统");
        stringFalse.addProperty("prune", "false");
        r = tool.execute(stringFalse);
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("@c6 Pane"));
        assertFalse(tool.tree().pruned);

        JsonObject stringTrue = treeArgs("业务系统");
        stringTrue.addProperty("prune", "true");
        r = tool.execute(stringTrue);
        assertTrue(r.output, r.ok);
        assertFalse(r.output.contains("@c6 Pane"));
        assertTrue(tool.tree().pruned);

        r = tool.execute(flag(treeArgs("业务系统"), "prune", true));
        assertTrue(r.output, r.ok);
        assertFalse(r.output.contains("@c6 Pane"));
        assertTrue(tool.tree().pruned);

        r = tool.execute(flag(treeArgs("业务系统"), "prune", false));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("@c6 Pane"));
        assertFalse(tool.tree().pruned);

        JsonObject nullDiff = treeArgs("业务系统");
        nullDiff.add("diff", JsonNull.INSTANCE);
        r = tool.execute(nullDiff);
        assertTrue(r.output, r.ok);
        assertFalse("diff=null 按 false 处理，不抛异常", r.output.contains("UIA Diff"));

        JsonObject oddDiff = treeArgs("业务系统");
        oddDiff.add("diff", JsonParser.parseString("{}"));
        r = tool.execute(oddDiff);
        assertTrue(r.output, r.ok);
        assertFalse("diff 非法类型回退默认 false", r.output.contains("UIA Diff"));
    }

    @Test public void pruneKeepsTraditionalWin32EditBoxesAndOnlyReportsActualFiltering() {
        String plain = c(6, 1, "42.6", "", 50033, "Pane", "", "", 250, 560, 400, 100, true, false, "", 0);
        String group = c(7, 1, "42.7", "", 50033, "Group", "", "", 250, 660, 400, 100, true, false, "", 0);
        bridge.tree = tree(ROOT, EDIT, OK, SAVE, NOTE, plain, group);
        tool();
        ToolResult r = tool.execute(flag(treeArgs("业务系统"), "prune", true));
        assertTrue(r.output, r.ok);
        assertTrue("传统 Win32 编辑框（空名 + Pane + Edit）必须保留", r.output.contains("@c2 Pane 「」 类=Edit"));
        assertTrue("头部显示显示数量 / 总数 / 已剪枝数量", r.output.contains("prune=true 显示 5 / 共 7 个，已剪枝 2 个，传 prune=false 看完整树"));
        assertFalse(r.output.contains("@c6 Pane"));
        assertFalse(r.output.contains("@c7 Group"));
        assertTrue(tool.tree().pruned);
        assertEquals(5, tool.tree().entries.size());
        assertEquals(7, tool.tree().uiaCount);

        // prune=true 但没有发生过滤：保持原头部格式，不提示剪枝
        bridge.tree = STANDARD;
        r = tool.execute(flag(treeArgs("业务系统"), "prune", true));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("UIA 控件 5 个 | observationId="));
        assertFalse("没有过滤时不出现剪枝提示", r.output.contains("已剪枝"));

        r = tool.execute(treeArgs("业务系统"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("UIA 控件 5 个 | observationId="));
        assertFalse(r.output.contains("已剪枝"));
    }

    @Test public void descriptionAndSchemaMatchTheDefaultPruneFalseBehavior() {
        bridge.tree = STANDARD;
        WindowTool t = tool();
        String description = t.description();
        assertTrue("M1：Window 常驻描述 ≤250 字符", description.length() <= 250);
        String prompt = com.minion.core.agent.AgentDefinitions.computer().systemPrompt;
        assertTrue(prompt, prompt.contains("默认保留完整树（prune=false）"));
        assertTrue(prompt, prompt.contains("传 prune=true 可剪掉无名无交互的布局容器（保留编辑框类控件）"));
        assertTrue(prompt, prompt.contains("diff=true"));
        assertTrue(prompt, prompt.contains("+ 新增、~ 变化、- 消失"));
        assertTrue(prompt, prompt.contains("切换 prune 不重置 ref，但 diff=true 会回退完整树"));
        assertTrue(prompt, prompt.contains("前一次为 ui_find 局部查找"));
        JsonObject props = t.schema().getAsJsonObject("properties");
        for (String key : new String[] {"prune", "diff"}) {
            assertTrue(key, props.has(key));
            assertEquals(key, "boolean", props.getAsJsonObject(key).get("type").getAsString());
            assertTrue(key + " 应该有 description", props.getAsJsonObject(key).has("description"));
            assertTrue(key + " 应标明默认 false",
                    props.getAsJsonObject(key).get("description").getAsString().contains("默认 false"));
        }
        assertTrue(props.getAsJsonObject("diff").get("description").getAsString().contains("前一次为 ui_find 局部查找"));
    }

    // ---- 跨快照稳定 ref ----

    @Test public void unchangedControlsKeepTheirRefsWhenNewControlsAppearAtTheFront() {
        bridge.tree = STANDARD;
        tool();
        ToolResult first = tool.execute(treeArgs("业务系统"));
        assertTrue(first.output, first.ok);
        String firstObservation = tool.tree().observationId;

        String added = c(6, 1, "42.6", "新按钮", 50000, "Button", "new", "Button", 250, 560, 160, 80, true, false, "Invoke,", 5680);
        bridge.tree = tree(ROOT, added, EDIT, OK, SAVE, NOTE);
        ToolResult second = tool.execute(treeArgs("业务系统"));
        assertTrue(second.output, second.ok);
        assertTrue(second.output, second.output.contains("@c6 Button 「新按钮」"));
        assertEquals("@c6", entryAt(tool, "@c6").ref);
        assertEquals("@c1", entryAt(tool, "@c1").ref);
        assertEquals("@c2", entryAt(tool, "@c2").ref);
        assertEquals("@c3", entryAt(tool, "@c3").ref);
        assertEquals("确定", entryAt(tool, "@c3").name());
        assertEquals("@c4", entryAt(tool, "@c4").ref);
        assertEquals("@c5", entryAt(tool, "@c5").ref);
        assertTrue(tool.tree().refsCarried);
        assertEquals(6, tool.tree().maxRef);
        assertNotEquals("每次 ui_tree 都产出新观察", firstObservation, tool.tree().observationId);

        // 模型拿上一份里的旧 @c3 + 新 observationId 仍能准确操作原控件
        ToolResult invoked = tool.execute(action("ui_invoke", "@c3"));
        assertTrue(invoked.output, invoked.ok);
        UiaBridge.Request request = bridge.requests.get(bridge.requests.size() - 1);
        assertEquals("invoke", request.op);
        assertEquals("42.3", request.runtimeId);
    }

    @Test public void refsStayStableAcrossPruneTogglesAndUiFind() {
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        ToolResult pruned = tool.execute(flag(treeArgs("业务系统"), "prune", true));
        assertTrue(pruned.output, pruned.ok);
        for (String ref : new String[] {"@c1", "@c2", "@c3", "@c4", "@c5"})
            assertNotNull("prune 只过滤展示列表，不重排编号: " + ref, tool.tree().find(ref));
        assertTrue(tool.tree().refsCarried);
        assertTrue(pruned.output, pruned.output.contains("@c3 Button 「确定」"));

        JsonObject find = arg("ui_find");
        find.addProperty("value", "确定");
        ToolResult found = tool.execute(find);
        assertTrue(found.output, found.ok);
        assertTrue(found.output, found.output.contains("@c3 Button 「确定」"));
        assertEquals("ui_find 与同一时刻 ui_tree 的 ref 一致", "@c3", entryAt(tool, "@c3").ref);
    }

    @Test public void refsResetWhenTheWindowChangesOrNumberingApproachesTheLimit() throws Exception {
        windows.add(window(HWND, "业务系统"));
        windows.add(window(HWND_B, "另一个窗口"));
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);

        String bRoot = c(1, 0, "99.1", "另一个窗口", 50032, "Window", "", "Notepad", 200, 100, 800, 600, true, false, "", HANDLE_B);
        String bEdit = c(2, 1, "99.2", "", 50033, "Pane", "15", "Edit", 250, 200, 400, 100, true, false, "", 5678);
        String bOk = c(3, 1, "99.3", "确定", 50000, "Button", "ok", "Button", 250, 320, 160, 80, true, false, "Invoke,", 5679);
        String bSave = c(4, 1, "99.4", "保存", 50000, "Button", "save", "Button", 250, 400, 160, 80, true, false, "Invoke,", 5670);
        String bNote = c(5, 1, "99.5", "备注", 50004, "Edit", "note", "Edit", 250, 480, 400, 100, true, false, "Value,", 0);
        String bAdded = c(6, 1, "99.6", "新按钮", 50000, "Button", "new", "Button", 250, 560, 160, 80, true, false, "Invoke,", 5680);
        bridge.tree = tree(bRoot, bEdit, bOk, bSave, bNote, bAdded);
        ToolResult switched = tool.execute(treeArgs("另一个窗口"));
        assertTrue(switched.output, switched.ok);
        assertFalse("切换窗口重置 ref", tool.tree().refsCarried);
        assertTrue(switched.output, switched.output.contains("@c1 Window 「另一个窗口」"));
        assertTrue(switched.output, switched.output.contains("@c6 Button 「新按钮」"));

        windows.clear();
        windows.add(window(HWND, "业务系统"));
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        WindowTool.Tree old = tool.tree();
        WindowTool.Tree nearLimit = withMaxRef(old, WindowTool.MAX_REF_NUMBER);
        seedTree(tool, nearLimit);
        ToolResult reset = tool.execute(treeArgs("业务系统"));
        assertTrue(reset.output, reset.ok);
        assertFalse("编号接近上限重置 ref", tool.tree().refsCarried);
        assertTrue(tool.tree().maxRef < 100);
    }

    @Test public void uiTreeDiffAfterUiFindFallsBackToFullTreeInsteadOfSwallowingChanges() {
        // ui_find 未命中
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        String added = c(6, 1, "42.6", "新按钮", 50000, "Button", "new", "Button", 250, 560, 160, 80, true, false, "Invoke,", 5680);
        String okChanged = c(3, 1, "42.3", "确定(已改)", 50000, "Button", "ok", "Button", 250, 320, 160, 80, true, false, "Invoke,", 5679);
        bridge.tree = tree(ROOT, added, EDIT, okChanged, NOTE);   // SAVE 移除、OK 变化、新增控件
        JsonObject findMissing = arg("ui_find");
        findMissing.addProperty("value", "没有这个关键字");
        ToolResult missing = tool.execute(findMissing);
        assertTrue(missing.output, missing.ok);
        assertTrue(missing.output, missing.output.contains("命中 0 个"));
        assertFalse("ui_find 无命中提示不再推荐 diff=true", missing.output.contains("diff=true"));
        assertTrue(tool.tree().partialView);
        ToolResult diff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(diff.output, diff.ok);
        assertTrue(diff.output, diff.output.contains("（前一次为 ui_find 局部查找，已返回完整树）"));
        assertFalse("不能在 ui_find 后误报无变化", diff.output.contains("@no_change"));
        assertTrue(diff.output, diff.output.contains("控件树：窗口「业务系统」"));
        assertTrue(diff.output, diff.output.contains("新按钮"));
        assertTrue(diff.output, diff.output.contains("确定(已改)"));
        assertFalse("ui_tree 是完整视图", tool.tree().partialView);
        ToolResult again = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(again.output, again.ok);
        assertTrue("回退后恢复完整基线，下一次 diff 可正常判定无变化", again.output.contains("@no_change"));

        // ui_find 仅部分命中
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        bridge.tree = tree(ROOT, EDIT, OK, added);   // SAVE / NOTE 移除、新增控件
        JsonObject findPartial = arg("ui_find");
        findPartial.addProperty("value", "确定");
        ToolResult partial = tool.execute(findPartial);
        assertTrue(partial.output, partial.ok);
        assertTrue(partial.output, partial.output.contains("命中 1 个"));
        assertFalse(partial.output.contains("新按钮"));
        assertTrue(tool.tree().partialView);
        ToolResult partialDiff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(partialDiff.output, partialDiff.ok);
        assertTrue(partialDiff.output, partialDiff.output.contains("（前一次为 ui_find 局部查找，已返回完整树）"));
        assertFalse(partialDiff.output.contains("@no_change"));
        assertTrue(partialDiff.output, partialDiff.output.contains("新按钮"));
        assertFalse(partialDiff.output, partialDiff.output.contains("保存"));
    }

    @Test public void maxRefStaysMonotonicSoRetiredRefsAreNotReused() {
        String a = c(2, 1, "42.6", "A", 50000, "Button", "a", "Button", 250, 200, 100, 40, true, false, "Invoke,", 0);
        String b = c(3, 1, "42.7", "B", 50000, "Button", "b", "Button", 250, 260, 100, 40, true, false, "Invoke,", 0);
        String cNew = c(4, 1, "42.8", "C", 50000, "Button", "c", "Button", 250, 320, 100, 40, true, false, "Invoke,", 0);
        bridge.tree = tree(ROOT, a, b);
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertEquals(3, tool.tree().maxRef);
        bridge.tree = tree(ROOT, a);   // 尾部 B 消失
        ToolResult removed = tool.execute(treeArgs("业务系统"));
        assertTrue(removed.output, removed.ok);
        assertTrue(tool.tree().refsCarried);
        assertEquals("旧号不复用，maxRef 单调", 3, tool.tree().maxRef);
        bridge.tree = tree(ROOT, a, cNew);
        ToolResult added = tool.execute(treeArgs("业务系统"));
        assertTrue(added.output, added.ok);
        assertTrue(added.output, added.output.contains("@c4 Button 「C」"));
        assertEquals(4, tool.tree().maxRef);
        assertNull("新控件不占用已退役的 @c3", tool.tree().find("@c3"));
    }

    @Test public void carryLimitAccountsForAllCandidatesIncludingMenus() throws Exception {
        String[] controls = manyControls(300);
        bridge.tree = tree(controls);
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        WindowTool.Tree base = tool.tree();
        assertEquals(300, base.maxRef);

        seedTree(tool, withMaxRef(base, 9698));
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertTrue("9698 + 300 <= 9999 应沿用", tool.tree().refsCarried);
        assertEquals(9698, tool.tree().maxRef);

        seedTree(tool, withMaxRef(tool.tree(), 9699));
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertTrue("9699 + 300 <= 9999 应沿用", tool.tree().refsCarried);
        assertEquals(9699, tool.tree().maxRef);

        seedTree(tool, withMaxRef(tool.tree(), 9700));
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertFalse("9700 + 300 > 9999 应重置", tool.tree().refsCarried);
        assertEquals(300, tool.tree().maxRef);

        // 含 1 个传统菜单项：候选数 301，9698 可沿用、9699 必须重置
        menu.clear();
        menu.add(new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true));
        bridge.tree = tree(controls);
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        WindowTool.Tree withMenu = tool.tree();
        assertEquals(301, withMenu.maxRef);
        seedTree(tool, withMaxRef(withMenu, 9698));
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertTrue("9698 + 301 个候选 <= 9999 应沿用", tool.tree().refsCarried);
        assertEquals(9698, tool.tree().maxRef);
        seedTree(tool, withMaxRef(tool.tree(), 9699));
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertFalse("9699 + 301 个候选 > 9999 应重置", tool.tree().refsCarried);
        assertEquals(301, tool.tree().maxRef);
    }

    // ---- diff=true ----

    @Test public void diffListsAddedChangedAndRemovedControlsAndKeepsUnchangedRefsUsable() {
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertEquals("@c2", entryAt(tool, "@c2").ref);

        String added = c(6, 1, "42.6", "新按钮", 50000, "Button", "new", "Button", 250, 560, 160, 80, true, false, "Invoke,", 5680);
        String okChanged = c(3, 1, "42.3", "确定(已选)", 50000, "Button", "ok", "Button", 250, 320, 160, 80, true, true, "Invoke,", 5679);
        bridge.tree = tree(ROOT, added, EDIT, okChanged, NOTE);
        ToolResult diff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(diff.output, diff.ok);
        String out = diff.output;
        assertTrue(out, out.contains("UIA Diff：新增 1、变化 1、消失 1、未变 3"));
        assertTrue(out, hasDiffLine(out, '+', "@c6", "Button 「新按钮」"));
        assertTrue(out, hasDiffLine(out, '~', "@c3", "Button 「确定(已选)」"));
        assertTrue(out, hasDiffLine(out, '-', "@c4", "Button 「保存」"));
        assertFalse("未变控件不列出", out.contains("@c2 Pane") || out.contains("@c5 Edit"));
        assertTrue(out, out.contains("observationId=" + tool.tree().observationId));
        assertTrue(out, out.contains("inputTargetId="));
        assertTrue(out, out.contains("dpiScale=1.00"));

        bridge.locate = EDIT_LOCATED;
        ToolResult clicked = tool.execute(action("click_control", "@c2"));
        assertTrue(clicked.output, clicked.ok);
        assertEquals(1, clicker.clicks.size());
        UiaBridge.Request locate = bridge.requests.get(bridge.requests.size() - 1);
        assertEquals("locate", locate.op);
        assertEquals("未变控件用上一份的旧 ref 仍指向原控件", "42.2", locate.runtimeId);
    }

    @Test public void diffWithNoChangesReportsNoChangeInsteadOfAnEmptyShell() {
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        ToolResult diff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(diff.output, diff.ok);
        assertTrue(diff.output, diff.output.contains("@no_change 与前一次同窗口控件树相比没有变化"));
        assertTrue(diff.output, diff.output.contains("UIA Diff：新增 0、变化 0、消失 0、未变 5"));
        assertFalse(diff.output.contains("\n+ ") || diff.output.contains("\n~ ") || diff.output.contains("\n- "));
        assertTrue(diff.output, diff.output.contains("observationId=" + tool.tree().observationId));
    }

    @Test public void diffFallsBackToTheFullTreeWithAReasonWhenUnavailable() throws Exception {
        bridge.tree = STANDARD;
        tool();
        ToolResult first = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(first.output, first.ok);
        assertTrue(first.output, first.output.contains("控件树：窗口「业务系统」"));
        assertTrue(first.output, first.output.contains("（首次读取该窗口控件树，已返回完整树）"));
        assertTrue(first.output, first.output.contains("@c1 Window 「业务系统」"));
        assertFalse(tool.tree().refsCarried);

        // 切换窗口
        windows.clear();
        windows.add(window(HWND, "业务系统"));
        windows.add(window(HWND_B, "另一个窗口"));
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        String bRoot = c(1, 0, "99.1", "另一个窗口", 50032, "Window", "", "Notepad", 200, 100, 800, 600, true, false, "", HANDLE_B);
        String bEdit = c(2, 1, "99.2", "", 50033, "Pane", "15", "Edit", 250, 200, 400, 100, true, false, "", 5678);
        bridge.tree = tree(bRoot, bEdit);
        ToolResult switched = tool.execute(flag(treeArgs("另一个窗口"), "diff", true));
        assertTrue(switched.output, switched.ok);
        assertTrue(switched.output, switched.output.contains("（目标窗口已切换，已返回完整树）"));
        assertTrue(switched.output, switched.output.contains("@c1 Window 「另一个窗口」"));
        assertFalse(tool.tree().refsCarried);

        // 切换 prune 模式
        windows.clear();
        windows.add(window(HWND, "业务系统"));
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        JsonObject modeChanged = treeArgs("业务系统");
        modeChanged.addProperty("diff", true);
        modeChanged.addProperty("prune", true);
        ToolResult prunedDiff = tool.execute(modeChanged);
        assertTrue(prunedDiff.output, prunedDiff.ok);
        assertTrue(prunedDiff.output, prunedDiff.output.contains("（prune 过滤模式已变化，已返回完整树）"));
        assertTrue(prunedDiff.output, prunedDiff.output.contains("@c1 Window 「业务系统」"));
        assertTrue(tool.tree().refsCarried);
        assertTrue(tool.tree().pruned);

        // 编号接近上限导致 ref 重置
        windows.clear();
        windows.add(window(HWND, "业务系统"));
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        WindowTool.Tree old = tool.tree();
        WindowTool.Tree nearLimit = withMaxRef(old, WindowTool.MAX_REF_NUMBER);
        seedTree(tool, nearLimit);
        ToolResult reset = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(reset.output, reset.ok);
        assertTrue(reset.output, reset.output.contains("（控件引用编号已重置，已返回完整树）"));
        assertFalse(tool.tree().refsCarried);
    }

    @Test public void diffOutputKeepsThe28000CharacterTruncationLimit() {
        int count = 220;
        String[] before = new String[count];
        String[] after = new String[count];
        before[0] = ROOT;
        after[0] = ROOT;
        String longName = "很长很长的控件名称用于撑开每行输出长度以便触发截断上限保护很长很长的控件名称用于撑开每行输出长度";
        String longClass = "VeryLongClassNameForTruncationProtectionTestingVeryLongClassNameForTrunc";
        String longAuto = "automation-identifier-for-truncation-protection-test";
        for (int i = 1; i < count; i++) {
            int type = i == 1 ? 50033 : 50000;
            String typeName = i == 1 ? "Pane" : "Button";
            String cls = i == 1 ? "Edit" : "Button";
            String patterns = i == 1 ? "" : "Invoke,";
            before[i] = c(i + 1, 1, "50." + i, longName + i, type, typeName, longAuto + i, cls, 10, 10, 100, 40, true, false, patterns, 0);
            after[i] = c(i + 1, 1, "50." + i, longName + i + "改", type, typeName, longAuto + i, cls, 10, 10, 100, 40, true, false, patterns, 8);
        }
        bridge.tree = tree(before);
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        bridge.tree = tree(after);
        ToolResult diff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(diff.output, diff.ok);
        assertTrue(diff.output, diff.output.contains("控件太多，已截断"));
        assertTrue(diff.output, diff.output.contains("UIA Diff：新增 0、变化 " + (count - 1)));
        assertTrue("保留观察元数据", diff.output.contains("observationId=" + tool.tree().observationId));
        assertTrue("输出受 28000 上限保护，实际长度=" + diff.output.length(), diff.output.length() < 32000);
    }

    @Test public void diffWithPruneShowsTheSamePruneCountInTheHeader() {
        String plain = c(6, 1, "42.6", "", 50033, "Pane", "", "", 250, 560, 400, 100, true, false, "", 0);
        String added = c(7, 1, "42.7", "新按钮", 50000, "Button", "new", "Button", 250, 660, 160, 80, true, false, "Invoke,", 0);
        bridge.tree = tree(ROOT, EDIT, OK, SAVE, NOTE, plain);
        tool();
        assertTrue(tool.execute(flag(treeArgs("业务系统"), "prune", true)).ok);
        assertTrue(tool.tree().pruned);
        bridge.tree = tree(ROOT, EDIT, OK, SAVE, NOTE, plain, added);
        ToolResult diff = tool.execute(flag(flag(treeArgs("业务系统"), "diff", true), "prune", true));
        assertTrue(diff.output, diff.ok);
        assertTrue("diff 头部也显示剪枝计数", diff.output.contains("prune=true 显示 6 / 共 7 个，已剪枝 1 个，传 prune=false 看完整树"));
        assertTrue(diff.output, diff.output.contains("UIA Diff：新增 1、变化 0、消失 0、未变 5"));
        assertTrue(diff.output, hasDiffLine(diff.output, '+', "@c7", "Button 「新按钮」"));
        assertFalse(diff.output.contains("@c6 Pane"));
    }

    // ---- 兜底身份键、重复 runtimeId、跨类型复用、菜单项 ----

    @Test public void controlsWithoutRuntimeIdFallBackToCompositeKeysWithoutColliding() {
        String p1 = c(2, 1, "", "", 50033, "Pane", "", "", 250, 200, 100, 50, true, false, "", 0);
        String p2 = c(3, 1, "", "", 50033, "Pane", "", "", 250, 260, 100, 50, true, false, "", 0);
        bridge.tree = tree(ROOT, p1, p2);
        tool();
        ToolResult first = tool.execute(treeArgs("业务系统"));
        assertTrue(first.output, first.ok);
        assertEquals(3, tool.tree().entries.size());
        assertEquals("同类多个无名兜底控件不碰撞", 3, tool.tree().visibleByKey.size());
        int fallback = 0;
        for (String key : tool.tree().visibleByKey.keySet()) {
            if (!key.startsWith("fb:")) continue;
            fallback++;
            assertTrue(key, key.endsWith("#0") || key.endsWith("#1"));
        }
        assertEquals(2, fallback);
        assertEquals("@c2", entryAt(tool, "@c2").ref);
        assertEquals("@c3", entryAt(tool, "@c3").ref);

        String p1Moved = c(2, 1, "", "", 50033, "Pane", "", "", 250, 200, 120, 50, true, false, "", 0);
        bridge.tree = tree(ROOT, p1Moved, p2);
        ToolResult diff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(diff.output, diff.ok);
        assertTrue(diff.output, hasDiffLine(diff.output, '~', "@c2", "Pane"));
        assertTrue(diff.output, diff.output.contains("新增 0、变化 1、消失 0、未变 2"));
        assertEquals("@c2", entryAt(tool, "@c2").ref);
        assertEquals("@c3", entryAt(tool, "@c3").ref);
    }

    @Test public void duplicateRuntimeIdsInOneTreeGetDistinctKeysAndRefs() {
        String dup1 = c(2, 1, "42.9", "第一", 50000, "Button", "d1", "Button", 250, 200, 100, 40, true, false, "Invoke,", 0);
        String dup2 = c(3, 1, "42.9", "第二", 50000, "Button", "d2", "Button", 250, 260, 100, 40, true, false, "Invoke,", 0);
        bridge.tree = tree(ROOT, dup1, dup2);
        tool();
        ToolResult first = tool.execute(treeArgs("业务系统"));
        assertTrue(first.output, first.ok);
        assertEquals(3, tool.tree().visibleByKey.size());
        assertTrue(tool.tree().visibleByKey.containsKey("rid:42.9"));
        assertTrue(tool.tree().visibleByKey.containsKey("rid:42.9#1"));
        assertEquals("@c2", entryAt(tool, "@c2").ref);
        assertEquals("@c3", entryAt(tool, "@c3").ref);

        ToolResult same = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(same.output, same.ok);
        assertTrue(same.output, same.output.contains("@no_change"));
        assertEquals("@c3", entryAt(tool, "@c3").ref);

        String dup2Renamed = c(3, 1, "42.9", "第二改", 50000, "Button", "d2", "Button", 250, 260, 100, 40, true, false, "Invoke,", 0);
        bridge.tree = tree(ROOT, dup1, dup2Renamed);
        ToolResult changed = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(changed.output, changed.ok);
        assertTrue(changed.output, hasDiffLine(changed.output, '~', "@c3", "Button 「第二改」"));
    }

    @Test public void aRuntimeIdReusedByADifferentKindOfControlIsNotCarriedOver() {
        String oldTarget = c(2, 1, "42.7", "旧按钮", 50000, "Button", "ok", "Button", 250, 200, 160, 80, true, false, "Invoke,", 0);
        bridge.tree = tree(ROOT, oldTarget);
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        assertEquals("@c2", entryAt(tool, "@c2").ref);

        String newTarget = c(2, 1, "42.7", "输入框", 50033, "Pane", "changed", "Edit", 250, 200, 400, 100, true, false, "", 5678);
        bridge.tree = tree(ROOT, newTarget);
        ToolResult diff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(diff.output, diff.ok);
        assertNull("跨类型复用不复用旧 ref", tool.tree().find("@c2"));
        assertEquals("@c3", entryAt(tool, "@c3").ref);
        assertEquals("Edit", entryAt(tool, "@c3").control.className);
        assertTrue(diff.output, hasDiffLine(diff.output, '-', "@c2", "Button 「旧按钮」"));
        assertTrue(diff.output, hasDiffLine(diff.output, '+', "@c3", "Pane 「输入框」"));
        assertTrue(diff.output, diff.output.contains("新增 1、变化 0、消失 1、未变 1"));

        // 直接校验 sameControlKind 的三个维度
        int[] rect = {0, 0, 10, 10};
        WindowTool.Entry base = entry(control("42.8", "按钮", 50000, "Button", "a", "Button", true, false, "Invoke,"), rect);
        assertTrue(WindowTool.sameControlKind(base,
                entry(control("42.8", "按钮", 50000, "Button", "a", "Button", true, false, "Invoke,"), rect)));
        assertFalse("typeId 变化不算同类", WindowTool.sameControlKind(base,
                entry(control("42.8", "按钮", 50001, "Button", "a", "Button", true, false, "Invoke,"), rect)));
        assertFalse("className 变化不算同类", WindowTool.sameControlKind(base,
                entry(control("42.8", "按钮", 50000, "Button", "a", "Other", true, false, "Invoke,"), rect)));
        assertFalse("automationId 变化不算同类", WindowTool.sameControlKind(base,
                entry(control("42.8", "按钮", 50000, "Button", "b", "Button", true, false, "Invoke,"), rect)));
        Win32Gui.MenuItem item = new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true);
        WindowTool.Entry menuEntry = new WindowTool.Entry("@c6", 1, null, item, new int[] {104, 76, 53, 19});
        assertTrue("两边都是菜单项（control 为 null）视为同类", WindowTool.sameControlKind(menuEntry, menuEntry));
        assertFalse("UIA 控件与菜单项不算同类", WindowTool.sameControlKind(base, menuEntry));
    }

    @Test public void traditionalMenuItemsParticipateInDiffWithoutNullPointer() {
        menu.add(new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true));
        menu.add(new Win32Gui.MenuItem(1, "编辑(E)", 157, 76, 53, 19, true));
        menu.add(new Win32Gui.MenuItem(2, "帮助(H)", 210, 76, 53, 19, true));
        bridge.tree = STANDARD;
        tool();
        ToolResult first = tool.execute(treeArgs("业务系统"));
        assertTrue(first.output, first.ok);
        assertTrue(first.output, first.output.contains("| 菜单栏 3 项"));
        assertEquals(8, tool.tree().entries.size());
        assertEquals("@c6", entryAt(tool, "@c6").ref);
        assertEquals("@c7", entryAt(tool, "@c7").ref);
        assertEquals("@c8", entryAt(tool, "@c8").ref);

        menu.clear();
        menu.add(new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, false));
        menu.add(new Win32Gui.MenuItem(1, "Edit(E)", 157, 76, 53, 19, true));
        menu.add(new Win32Gui.MenuItem(2, "帮助(H)", 210, 76, 53, 19, true));
        menu.add(new Win32Gui.MenuItem(3, "查看(V)", 263, 76, 53, 19, true));
        bridge.tree = STANDARD;
        ToolResult diff = tool.execute(flag(treeArgs("业务系统"), "diff", true));
        assertTrue(diff.output, diff.ok);
        assertTrue(diff.output, hasDiffLine(diff.output, '~', "@c6", "MenuItem 「文件(F)」 菜单栏"));
        assertTrue(diff.output, hasDiffLine(diff.output, '-', "@c7", "MenuItem 「编辑(E)」 菜单栏"));
        assertTrue(diff.output, hasDiffLine(diff.output, '+', "@c9", "MenuItem 「Edit(E)」 菜单栏"));
        assertTrue(diff.output, hasDiffLine(diff.output, '+', "@c10", "MenuItem 「查看(V)」 菜单栏"));
        assertFalse("未变的菜单项不列出", diff.output.contains("@c8 MenuItem"));
        assertTrue(diff.output, diff.output.contains("新增 2、变化 1、消失 1、未变 6"));
        assertEquals("@c8", entryAt(tool, "@c8").ref);
    }

    // ---- signature 字段 ----

    @Test public void signatureCoversEveryVisibleAndInteractiveField() {
        int[] rect = {10, 20, 30, 40};
        String baseSig = WindowTool.signature(entry(control("42.1", "确定", 50000, "Button", "ok", "Button", true, false, "Invoke,"), rect));
        assertNotEquals("typeId", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50001, "Button", "ok", "Button", true, false, "Invoke,"), rect)));
        assertNotEquals("controlType", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50000, "Edit", "ok", "Button", true, false, "Invoke,"), rect)));
        assertNotEquals("name", baseSig,
                WindowTool.signature(entry(control("42.1", "取消", 50000, "Button", "ok", "Button", true, false, "Invoke,"), rect)));
        assertNotEquals("className", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50000, "Button", "ok", "Other", true, false, "Invoke,"), rect)));
        assertNotEquals("automationId", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50000, "Button", "ok2", "Button", true, false, "Invoke,"), rect)));
        assertNotEquals("enabled", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50000, "Button", "ok", "Button", false, false, "Invoke,"), rect)));
        assertNotEquals("offscreen", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50000, "Button", "ok", "Button", true, true, "Invoke,"), rect)));
        assertNotEquals("patterns", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50000, "Button", "ok", "Button", true, false, "Invoke,Value,"), rect)));
        assertNotEquals("rect", baseSig,
                WindowTool.signature(entry(control("42.1", "确定", 50000, "Button", "ok", "Button", true, false, "Invoke,"), new int[] {10, 20, 30, 41})));

        UiaBridge.Control nulls = new UiaBridge.Control();
        nulls.typeId = 1;
        nulls.name = null;
        nulls.controlType = null;
        nulls.className = null;
        nulls.automationId = null;
        nulls.patterns = null;
        String nullSig = WindowTool.signature(new WindowTool.Entry("@c1", 1, nulls, null, null));
        assertNotNull(nullSig);

        // 菜单项安全处理：文字 / 启用 / 矩形变化都能感知
        Win32Gui.MenuItem item = new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true);
        WindowTool.Entry menuEntry = new WindowTool.Entry("@c6", 1, null, item, new int[] {104, 76, 53, 19});
        String menuSig = WindowTool.signature(menuEntry);
        assertNotEquals("菜单文字", menuSig, WindowTool.signature(new WindowTool.Entry("@c6", 1, null,
                new Win32Gui.MenuItem(0, "编辑(E)", 104, 76, 53, 19, true), new int[] {104, 76, 53, 19})));
        assertNotEquals("菜单启用", menuSig, WindowTool.signature(new WindowTool.Entry("@c6", 1, null,
                new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, false), new int[] {104, 76, 53, 19})));
        assertNotEquals("菜单矩形", menuSig, WindowTool.signature(new WindowTool.Entry("@c6", 1, null,
                new Win32Gui.MenuItem(0, "文件(F)", 105, 76, 53, 19, true), new int[] {105, 76, 53, 19})));
    }

    // ---- 空 runtimeId 前置拒绝与 WM_SETTEXT 兜底 ----

    @Test public void actionsWithAnEmptyRuntimeIdAreRejectedBeforeCallingTheBridgeButWmSetTextStillWorks() {
        String noRidEdit = c(2, 1, "", "", 50033, "Pane", "15", "Edit", 250, 200, 400, 100, true, false, "", 5678);
        String noRidButton = c(3, 1, "bad..id", "确定", 50000, "Button", "ok", "Button", 250, 320, 160, 80, true, false, "Invoke,", 0);
        String noRidToggle = c(4, 1, " ", "开关", 50000, "Button", "sw", "Button", 250, 400, 160, 80, true, false, "Toggle,", 0);
        String noRidValue = c(5, 1, "", "值", 50004, "Edit", "v", "Edit", 250, 480, 400, 100, true, false, "Value,", 0);
        bridge.tree = tree(ROOT, noRidEdit, noRidButton, noRidToggle, noRidValue);
        tool();
        ToolResult listed = tool.execute(treeArgs("业务系统"));
        assertTrue(listed.output, listed.ok);
        int before = bridge.requests.size();
        assertEquals(1, before);
        assertEquals("非法 runtimeId 解析时归一为空", "", entryAt(tool, "@c3").control.runtimeId);
        assertEquals("空白 runtimeId 解析时归一为空", "", entryAt(tool, "@c4").control.runtimeId);

        for (String[] call : new String[][] {{"click_control", "@c3"}, {"ui_invoke", "@c3"}, {"ui_toggle", "@c4"},
                {"ui_select", "@c4"}, {"ui_expand", "@c4"}, {"ui_collapse", "@c4"}}) {
            ToolResult r = tool.execute(action(call[0], call[1]));
            assertFalse(call[0] + ": " + r.output, r.ok);
            assertTrue(call[0] + ": " + r.output, r.output.contains("缺少有效的 UIA RuntimeId"));
            assertTrue(call[0] + " 前置拒绝应为无副作用结果", r.noSideEffect);
            assertEquals("空 runtimeId 在调桥前拒绝: " + call[0], before, bridge.requests.size());
        }
        ToolResult valueRejected = tool.execute(withValue(action("ui_set_value", "@c5"), "x"));
        assertFalse(valueRejected.output, valueRejected.ok);
        assertTrue(valueRejected.output, valueRejected.output.contains("缺少有效的 UIA RuntimeId"));
        assertTrue("ValuePattern 前置拒绝应为无副作用结果", valueRejected.noSideEffect);
        assertEquals("ValuePattern 路径也在调桥前拒绝", before, bridge.requests.size());
        assertTrue(clicker.clicks.isEmpty());
        assertTrue(written.isEmpty());

        // 无 runtimeId 的传统编辑框仍可走 WM_SETTEXT 兜底
        ToolResult writtenEdit = tool.execute(withValue(action("ui_set_value", "@c2"), "直接写入"));
        assertTrue(writtenEdit.output, writtenEdit.ok);
        assertEquals(Arrays.asList("直接写入"), written);
        assertEquals("WM_SETTEXT 不依赖桥", before, bridge.requests.size());
        assertTrue(writtenEdit.output, writtenEdit.output.contains("已直接写入 @c2「」（Edit）"));
    }

    @Test public void alwaysOnTopToleratesOddOnValuesWithDefaultTrue() {
        bridge.tree = STANDARD;
        tool();
        final List<Boolean> calls = new ArrayList<Boolean>();
        tool.topMost = (w, on) -> { calls.add(on); return true; };

        ToolResult r = tool.execute(alwaysOnTopArgs(null));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("已置顶：业务系统"));
        assertEquals(Boolean.TRUE, calls.get(calls.size() - 1));

        JsonObject nullOn = alwaysOnTopArgs(JsonNull.INSTANCE);
        r = tool.execute(nullOn);
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("已置顶：业务系统"));
        assertEquals(Boolean.TRUE, calls.get(calls.size() - 1));

        for (String raw : new String[] {"{}", "[false]"}) {
            JsonObject odd = alwaysOnTopArgs(JsonParser.parseString(raw));
            r = tool.execute(odd);
            assertTrue(raw + ": " + r.output, r.ok);
            assertTrue(raw + ": " + r.output, r.output.contains("已置顶：业务系统"));
            assertEquals(raw, Boolean.TRUE, calls.get(calls.size() - 1));
        }

        r = tool.execute(alwaysOnTopArgs(false));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("已取消置顶：业务系统"));
        assertEquals(Boolean.FALSE, calls.get(calls.size() - 1));
    }

    private static JsonObject alwaysOnTopArgs(Object on) {
        JsonObject o = arg("alwaysOnTop");
        o.addProperty("title", "业务系统");
        if (on == null) return o;
        if (on instanceof com.google.gson.JsonElement) o.add("on", (com.google.gson.JsonElement) on);
        else o.addProperty("on", (Boolean) on);
        return o;
    }

    @Test public void anOutOfRangeRefDoesNotClaimAContiguousNumberRange() {
        bridge.tree = STANDARD;
        tool();
        assertTrue(tool.execute(treeArgs("业务系统")).ok);
        ToolResult r = tool.execute(action("click_control", "@c99"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("不在这次控件树里"));
        assertTrue(r.output, r.output.contains("当前树共 5 个控件"));
        assertFalse("编号跨快照稳定后不能说范围 @c1 到 @cN", r.output.contains("范围 @c1 到 @c"));
    }
}
