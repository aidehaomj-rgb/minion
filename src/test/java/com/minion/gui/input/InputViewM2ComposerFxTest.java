package com.minion.gui.input;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.EventList;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.TextArea;
import javafx.scene.input.InputMethodEvent;
import javafx.scene.input.InputMethodHighlight;
import javafx.scene.input.InputMethodTextRun;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.Window;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 2.4.44 M2：输入框里的 Ctrl+S 暂存与恢复草稿，以及输入法组合中按 Esc 不终止运行。
 *  JFXPanel 起工具包，不开可见窗口；停止等动作记在替身里，不真的执行。 */
public class InputViewM2ComposerFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    /** 把停止记下来，不真的执行 */
    private static final class Recording extends SessionManager {
        final List<SessionHandle> stopped = new ArrayList<SessionHandle>();
        Recording(Config config, Path root, WorkspaceManager ws, ModelManager models) {
            super(request -> ConfirmUi.Decision.REJECT, config, root, ws, models, Collections.emptyList(), null, null);
        }
        @Override public String currentWorkspaceDir() { return null; }
        @Override public void stop(SessionHandle h) { stopped.add(h); }
    }

    /** 补全弹层替身：无窗口环境里真弹层显示不出来，由测试说它开没开 */
    private static final class StubPopup extends SuggestionPopup {
        boolean up;
        @Override public boolean isShowing() { return up; }
        @Override public void hide() { up = false; }
    }

    private Recording manager;
    private InputView view;
    private TextArea input;
    private SessionHandle h, other;
    /** 派发的是事件副本：在输入框自己的过滤器之后再挂一个，读它消费了没有 */
    private boolean consumedByInput;

    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    @Before public void setup() throws Exception {
        Path root = temp.getRoot().toPath();
        Files.write(root.resolve("workspace.json"), "{\"workspaces\":[]}".getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(root);
        manager = new Recording(config, root, WorkspaceManager.load(root), ModelManager.load(root));
        h = handle("m2-composer-a");
        other = handle("m2-composer-b");
        view = fx(() -> new InputView(manager, config));
        input = (TextArea) field("input");
        fx(() -> { input.addEventFilter(KeyEvent.KEY_PRESSED, e -> consumedByInput = e.isConsumed()); return null; });
        fx(() -> { new Scene(view, 640, 320); view.bindSession(h); return null; });
        flush();
    }

    @After public void close() throws Exception {
        if (view != null) {
            fx(() -> { view.bindSession(null); return null; });
            ((ExecutorService) field("filePool")).shutdownNow();
            ((ExecutorService) field("attachmentPool")).shutdownNow();
        }
        if (h != null) h.pool.shutdownNow();
        if (other != null) other.pool.shutdownNow();
        if (manager != null) manager.shutdown();
    }

    // ===== 夹具 =====

    private <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(15, TimeUnit.SECONDS); }
    private void flush() throws Exception { fx(() -> null); fx(() -> null); }
    private Object field(String name) throws Exception { Field f = InputView.class.getDeclaredField(name); f.setAccessible(true); return f.get(view); }
    private SessionHandle handle(String id) {
        Session session = Session.create(temp.getRoot().toPath().toString(), "no-model");
        return new SessionHandle(id, "项目", session, null, new SessionController(), "项目", false, null);
    }
    /** 派发一次按键，返回输入框自己的过滤器消费了没有 */
    private boolean press(KeyCode code, boolean ctrl, boolean shift, boolean alt) throws Exception {
        KeyEvent event = new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, shift, ctrl, alt, false);
        return fx(() -> { consumedByInput = false; input.fireEvent(event); return consumedByInput; });
    }
    /** 输入框自己的过滤器消费了最近一次派发的按键没有（直接派发、不看返回值时用） */
    private Boolean consumed() throws Exception { return fx(() -> consumedByInput); }
    private boolean ctrlS() throws Exception { return press(KeyCode.S, true, false, false); }
    private String text() throws Exception { return fx(() -> input.getText()); }
    private int[] selection() throws Exception { return fx(() -> new int[]{input.getAnchor(), input.getCaretPosition()}); }
    private void type(String body, int anchor, int caret) throws Exception { fx(() -> { input.setText(body); input.selectRange(anchor, caret); return null; }); }
    private void switchTo(SessionHandle target) throws Exception { fx(() -> { view.bindSession(target); return null; }); }
    private List<?> chips() throws Exception { return (List<?>) field("chips"); }
    private void chip(final InputChip chip) throws Exception {
        Method add = InputView.class.getDeclaredMethod("addChip", InputChip.class);
        add.setAccessible(true);
        fx(() -> { add.invoke(view, chip); return null; });
    }
    /** 这个会话收到的系统行 */
    private List<String> systemLines(SessionHandle handle) {
        List<String> out = new ArrayList<String>();
        for (EventList.Ev ev : handle.controller.eventList().snapshot())
            if (ev.kind == EventList.Kind.SYSTEM) out.add(ev.text);
        return out;
    }
    private int windows() throws Exception {
        return fx(() -> { int n = 0; for (Iterator<Window> it = Window.impl_getWindows(); it.hasNext(); it.next()) n++; return n; });
    }
    /** 输入法组合事件：composed 非空 = 组合中；空 = 这一段组合结束 */
    private void compose(String composed) throws Exception {
        List<InputMethodTextRun> runs = composed.isEmpty() ? Collections.<InputMethodTextRun>emptyList()
                : Collections.singletonList(new InputMethodTextRun(composed, InputMethodHighlight.UNSELECTED_RAW));
        fx(() -> { input.fireEvent(new InputMethodEvent(InputMethodEvent.INPUT_METHOD_TEXT_CHANGED, runs, "", 0)); return null; });
    }

    // ===== M2-2：Ctrl+S 暂存与恢复 =====

    private static final String STASHED = "已暂存草稿（Ctrl+S 恢复）";
    private static final String RESTORED = "已恢复暂存草稿";

    @Test public void ctrlSStashesTheDraftThenRestoresItWithItsSelection() throws Exception {
        type("甲的未发送草稿", 2, 5);
        ctrlS();
        assertEquals("暂存后输入框清空", "", text());
        assertEquals(Collections.singletonList(STASHED), systemLines(h));
        ctrlS();
        assertEquals("再按一次恢复暂存", "甲的未发送草稿", text());
        assertArrayEquals(new int[]{2, 5}, selection());
        assertEquals(Arrays.asList(STASHED, RESTORED), systemLines(h));
        assertTrue("焦点在输入框里，Ctrl+S 归输入框自己的过滤器", ctrlS());
    }

    @Test public void theStashCarriesChipsAndThePastePlaceholder() throws Exception {
        chip(InputChip.textChip(InputChip.Type.COMMAND, "/plan"));
        chip(InputChip.pasteChip("很长的粘贴正文", "[粘贴块3]"));
        type("见 [粘贴块3] 说明", 1, 4);
        ctrlS();
        assertEquals("", text());
        assertTrue(chips().isEmpty());
        ctrlS();
        assertEquals("见 [粘贴块3] 说明", text());
        assertArrayEquals(new int[]{1, 4}, selection());
        List<?> restored = chips();
        assertEquals(2, restored.size());
        assertEquals(InputChip.Type.COMMAND, ((InputChip) restored.get(0)).type);
        assertEquals("/plan", ((InputChip) restored.get(0)).content);
        InputChip paste = (InputChip) restored.get(1);
        assertEquals(InputChip.Type.PASTE, paste.type);
        assertEquals("很长的粘贴正文", paste.content);
        assertEquals("[粘贴块3]", paste.placeholder);
    }

    @Test public void aFullComposerOverwritesTheStashAndAnEmptySlotStaysEmpty() throws Exception {
        type("先暂存的旧稿", 0, 0);
        ctrlS();
        type("后写的新稿", 0, 0);
        ctrlS();                                                 // 输入框和暂存槽都有内容：用新稿覆盖暂存槽
        assertEquals("", text());
        assertEquals(Arrays.asList(STASHED, STASHED), systemLines(h));
        ctrlS();
        assertEquals("恢复出来的是新稿", "后写的新稿", text());
        type("", 0, 0);
        ctrlS();                                                 // 槽已经清空、输入框也空：什么都不做
        assertEquals("", text());
        assertEquals(Arrays.asList(STASHED, STASHED, RESTORED), systemLines(h));
    }

    @Test public void nothingHappensWhenTheComposerAndTheStashAreBothEmpty() throws Exception {
        ctrlS();
        assertEquals("", text());
        assertTrue(systemLines(h).isEmpty());
        assertTrue("两边都空也归输入框处理（消费掉），只是什么都不做", ctrlS());
        assertTrue(systemLines(h).isEmpty());
    }

    @Test public void stashSlotsAreKeptPerSession() throws Exception {
        type("甲的暂存", 0, 0);
        ctrlS();
        switchTo(other);
        ctrlS();                                                // 乙的槽是空的、输入框也空
        assertEquals("", text());
        assertTrue("乙这边没有暂存过，不动作", systemLines(other).isEmpty());
        type("乙的暂存", 0, 0);
        ctrlS();
        switchTo(h);
        ctrlS();
        assertEquals("甲的暂存", text());
        switchTo(other);
        ctrlS();
        assertEquals("乙的暂存", text());
        assertEquals(Arrays.asList(STASHED, RESTORED), systemLines(h));
        assertEquals(Arrays.asList(STASHED, RESTORED), systemLines(other));
    }

    @Test public void ctrlSIsLeftAloneWhileTheCompletionPopupIsUp() throws Exception {
        StubPopup popup = new StubPopup();
        Field slot = InputView.class.getDeclaredField("popup");
        slot.setAccessible(true);
        fx(() -> { slot.set(view, popup); return null; });
        type("/pl", 0, 0);
        popup.up = true;
        assertFalse("弹层开着：Ctrl+S 不归暂存，输入框的过滤器也不消费", ctrlS());
        assertEquals("/pl", text());
        assertTrue(systemLines(h).isEmpty());
    }

    @Test public void shiftAltAndPlainSDoNotStash() throws Exception {
        type("带修饰键的稿子", 0, 0);
        assertFalse(press(KeyCode.S, true, true, false));
        assertFalse(press(KeyCode.S, false, false, true));
        assertFalse(press(KeyCode.S, false, false, false));
        assertEquals("带修饰键的稿子", text());
        assertTrue(systemLines(h).isEmpty());
    }

    @Test public void stashAndRestoreOpenNoWindow() throws Exception {
        int before = windows();
        type("不弹任何对话框", 0, 0);
        ctrlS();
        ctrlS();
        assertEquals("不弹任何对话框", text());
        assertEquals("暂存和恢复都不弹窗", before, windows());
    }

    // ===== 输入法组合中按 Esc =====

    @Test public void escWhileTheImeIsComposingDoesNotStopTheRunningTask() throws Exception {
        fx(() -> { h.running = true; view.onRunningChanged(h, true); return null; });
        flush();
        compose("nihao");
        assertEquals(Boolean.TRUE, field("composing"));
        press(KeyCode.ESCAPE, false, false, false);
        assertEquals("输入法没有吞掉 Esc 时，也不能把正在跑的任务停掉", Collections.emptyList(), manager.stopped);
        assertEquals("组合中的 Esc 不归输入框的终止分支", Boolean.FALSE, consumed());
        compose("");
        assertEquals(Boolean.FALSE, field("composing"));
        assertTrue("组合结束后 Esc 照旧归终止分支", press(KeyCode.ESCAPE, false, false, false));
        assertEquals(Collections.singletonList(h), manager.stopped);
    }
}
