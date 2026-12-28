package com.minion.gui.input;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.ImagePart;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.ui.input.PromptHistoryStore;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.event.EventType;
import javafx.scene.Scene;
import javafx.scene.control.TextArea;
import javafx.scene.input.InputMethodEvent;
import javafx.scene.input.InputMethodHighlight;
import javafx.scene.input.InputMethodTextRun;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.MouseButton;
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
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 2.4.44 M1：真实 InputView 上的方向键首尾、Home/End 逻辑行、空输入翻历史输入、输入法组合中回车不发送。
 *  JFXPanel 起工具包，不开可见窗口；分发和发送都记在替身里，不真的执行；历史文件指向临时目录。 */
public class InputViewNavFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    /** 把分发、发送、回答都记下来，不真的执行 */
    private static final class Recording extends SessionManager {
        final List<String> dispatched = new ArrayList<String>(), userInputs = new ArrayList<String>(), answered = new ArrayList<String>();
        Recording(Config config, Path root, WorkspaceManager ws, ModelManager models) {
            super(request -> ConfirmUi.Decision.REJECT, config, root, ws, models, Collections.emptyList(), null, null);
        }
        @Override public String currentWorkspaceDir() { return null; }
        @Override public void dispatchCommand(SessionHandle h, String text) { dispatched.add(text); }
        @Override public void sendUserInput(SessionHandle h, String text, List<ImagePart> images) { userInputs.add(text); }
        @Override public boolean sendAnswer(SessionHandle h, String text, List<ImagePart> images, String expectedQuestionId) {
            answered.add(text);
            return true;
        }
    }

    private Recording manager;
    private Config config;
    private InputView view;
    private TextArea input;
    /** 派发的是事件副本，原对象的 isConsumed() 不会变：在输入框自己的过滤器之后再挂一个，读输入框那一段消费了没有 */
    private boolean consumedByInput;
    private SessionHandle h, other;
    private Path historyFile;
    private PromptHistoryStore store;

    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    @Before public void setup() throws Exception {
        Path root = temp.getRoot().toPath();
        Files.write(root.resolve("workspace.json"), "{\"workspaces\":[]}".getBytes(StandardCharsets.UTF_8));
        config = Config.load(root);
        manager = new Recording(config, root, WorkspaceManager.load(root), ModelManager.load(root));
        h = handle("nav-fx");
        other = handle("nav-other");
        historyFile = root.resolve("history").resolve("prompt-history.json");
        store = PromptHistoryStore.open(historyFile);
        store.add("更早的历史");                                      // 上次运行留下的历史
        view = fx(() -> new InputView(manager, config, store));
        input = (TextArea) field("input");
        fx(() -> { input.addEventFilter(KeyEvent.KEY_PRESSED, e -> consumedByInput = e.isConsumed()); return null; });
        fx(() -> { new Scene(view, 640, 320); view.applyCss(); view.layout(); view.bindSession(h); return null; });
        flush();
    }

    private SessionHandle handle(String id) {
        Session session = Session.create(temp.getRoot().toPath().toString(), "no-model");
        return new SessionHandle(id, "项目", session, null, new SessionController(), "项目", false, null);
    }

    @After public void close() throws Exception {
        if (view != null) { fx(() -> { view.bindSession(null); return null; }); ((ExecutorService) field("filePool")).shutdownNow(); }
        if (h != null) h.pool.shutdownNow();
        if (other != null) other.pool.shutdownNow();
        if (manager != null) manager.shutdown();
    }

    // ===== 夹具 =====

    private <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(15, TimeUnit.SECONDS); }
    private void flush() throws Exception { fx(() -> null); fx(() -> null); }
    private Object field(String name) throws Exception { Field f = InputView.class.getDeclaredField(name); f.setAccessible(true); return f.get(view); }
    private boolean composing() throws Exception { return (Boolean) field("composing"); }
    private String text() throws Exception { return fx(() -> input.getText()); }
    private int caret() throws Exception { return fx(() -> input.getCaretPosition()); }
    private int[] selection() throws Exception { return fx(() -> new int[]{input.getAnchor(), input.getCaretPosition()}); }

    /** 派发一次按键；按下时返回它有没有被输入框的过滤器消费（原生皮肤自己处理的算没消费） */
    private boolean fire(EventType<KeyEvent> type, KeyCode code, boolean ctrl, boolean shift, boolean alt, boolean meta) throws Exception {
        KeyEvent event = new KeyEvent(type, "", "", code, shift, ctrl, alt, meta);
        return fx(() -> { consumedByInput = false; input.fireEvent(event); return type == KeyEvent.KEY_PRESSED && consumedByInput; });
    }
    private boolean press(KeyCode code, boolean ctrl, boolean shift) throws Exception { return fire(KeyEvent.KEY_PRESSED, code, ctrl, shift, false, false); }
    private void release(KeyCode code) throws Exception { fire(KeyEvent.KEY_RELEASED, code, false, false, false, false); }

    /** 一次完整的按下 + 释放；返回按下有没有被输入框的过滤器消费 */
    private boolean tap(KeyCode code, boolean ctrl, boolean shift) throws Exception {
        return fx(() -> {
            consumedByInput = false;
            input.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, shift, ctrl, false, false));
            boolean consumed = consumedByInput;
            input.fireEvent(new KeyEvent(KeyEvent.KEY_RELEASED, "", "", code, shift, ctrl, false, false));
            return consumed;
        });
    }

    /** 设文本并定位光标。随后走一次布局：没有窗口的测试环境不会自动重排，皮肤要先知道光标在哪一行 */
    private void edit(String text, int caret) throws Exception {
        fx(() -> { input.setText(text); input.selectRange(caret, caret); view.layout(); return null; });
    }
    private void settle() throws Exception { fx(() -> { view.layout(); return null; }); }

    /** 默认配置下回车是发送键 */
    private void send(String text) throws Exception {
        fx(() -> { input.setText(text); return null; });
        assertTrue("回车应当被发送键那一段消费", press(KeyCode.ENTER, false, false));
        flush();
    }
    private void sendLikeTheButton() throws Exception {
        Method m = InputView.class.getDeclaredMethod("onAction");
        m.setAccessible(true);
        fx(() -> { m.invoke(view); return null; });
        flush();
    }
    private void running(boolean value) throws Exception {
        h.running = value;
        fx(() -> { view.onRunningChanged(h, value); return null; });
    }
    private void inputMethod(String composed, String committed) throws Exception {
        List<InputMethodTextRun> runs = new ArrayList<InputMethodTextRun>();
        if (!composed.isEmpty()) runs.add(new InputMethodTextRun(composed, InputMethodHighlight.UNSELECTED_RAW));
        InputMethodEvent event = new InputMethodEvent(InputMethodEvent.INPUT_METHOD_TEXT_CHANGED, runs, committed,
                Math.max(committed.length(), composed.length()));
        fx(() -> { input.fireEvent(event); return null; });
    }
    private void mousePress() throws Exception {
        fx(() -> {
            input.fireEvent(new MouseEvent(MouseEvent.MOUSE_PRESSED, 5, 5, 5, 5, MouseButton.PRIMARY, 1,
                    false, false, false, false, true, false, false, false, false, true, null));
            return null;
        });
    }

    // ===== 历史输入 =====

    @Test public void sentPromptsAreRecalledWithUpAndDownAndOvershootRestoresTheDraft() throws Exception {
        send("第一条");
        send("第二条");
        assertEquals("发送后输入框清空", "", text());
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("上一条已发送的正文", "第二条", text());
        assertEquals("替换文本时光标放到末尾", 3, caret());
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("第一条", text());
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("更早的历史", text());
        assertTrue("到第一条再往上不循环：吞掉", press(KeyCode.UP, false, false));
        assertEquals("更早的历史", text());
        assertTrue(press(KeyCode.DOWN, false, false));
        assertEquals("第一条", text());
        assertTrue(press(KeyCode.DOWN, false, false));
        assertEquals("第二条", text());
        assertTrue(press(KeyCode.DOWN, false, false));
        assertEquals("越过最新一条：恢复进入历史前的草稿", "", text());
        assertTrue("没有更新的：不交给原生", press(KeyCode.DOWN, false, false));
        assertEquals("", text());
        assertEquals(Arrays.asList("更早的历史", "第一条", "第二条"), PromptHistoryStore.open(historyFile).entries());
    }

    @Test public void aNonEmptyDraftIsNeverReplacedByHistory() throws Exception {
        edit("草稿内容", 2);
        assertFalse("第一次放行给原生", tap(KeyCode.UP, false, false));
        assertEquals("草稿内容", text());
        assertTrue("第二次消费", tap(KeyCode.UP, false, false));
        assertEquals("草稿不换，只是光标跳到全文开头", "草稿内容", text());
        assertEquals(0, caret());
        assertFalse(tap(KeyCode.DOWN, false, false));
        assertTrue(tap(KeyCode.DOWN, false, false));
        assertEquals("草稿内容", text());
        assertEquals(4, caret());
    }

    @Test public void slashCommandsAreNotRecordedButPlainTextAndDirectCommandsAre() throws Exception {
        fx(() -> { input.setText("/auto"); return null; });
        sendLikeTheButton();                                        // 弹层打开时回车归弹层，这里走按钮同款的入口
        assertEquals(Collections.singletonList("/auto"), manager.dispatched);
        send("!echo direct");
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("!echo direct", text());
        assertTrue("跳过斜杠控制命令", press(KeyCode.UP, false, false));
        assertEquals("更早的历史", text());
    }

    @Test public void supplementsSentWhileRunningAreNotRecorded() throws Exception {
        running(true);
        send("继续");
        assertEquals(Collections.singletonList("继续"), manager.userInputs);
        assertEquals("", text());
        running(false);
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("没有记运行中的补充", "更早的历史", text());
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("更早的历史", text());
    }

    @Test public void answersToQuestionsAreRecorded() throws Exception {
        h.running = true;                                             // 提问挂起时任务在等回答：回答模式要 running 和 askPending 同时成立
        h.askPending = true;
        fx(() -> { view.onRunningChanged(h, true); view.onAskChanged(h, true, "用哪个方案"); return null; });
        flush();
        send("用方案甲");
        assertEquals(Collections.singletonList("用方案甲"), manager.answered);
        assertTrue(manager.dispatched.isEmpty());
        assertEquals("", text());
        h.askPending = false;
        h.running = false;
        fx(() -> { view.onAskChanged(h, false, null); view.onRunningChanged(h, false); return null; });
        flush();
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("用方案甲", text());
    }

    @Test public void aDisabledSwitchWritesNothingAndDoesNotPageHistory() throws Exception {
        Files.delete(historyFile);
        fx(() -> { config.set("input.promptHistory.enabled", "false"); return null; });
        send("关着时发的");
        assertEquals(Collections.singletonList("关着时发的"), manager.dispatched);
        assertFalse("关着时不写磁盘", Files.exists(historyFile));
        press(KeyCode.UP, false, false);
        assertEquals("关着时上键不翻历史", "", text());
        fx(() -> { config.set("input.promptHistory.enabled", "true"); return null; });
        send("打开之后发的");
        assertEquals("重新打开之后接着用内存里的那份", Arrays.asList("更早的历史", "打开之后发的"),
                PromptHistoryStore.open(historyFile).entries());
    }

    @Test public void chipsWithoutTextDoNotPageHistory() throws Exception {
        Method add = InputView.class.getDeclaredMethod("addChip", InputChip.class);
        add.setAccessible(true);
        fx(() -> { add.invoke(view, InputChip.attachmentChip("附件内容", "a.txt")); return null; });
        assertEquals("", text());
        assertFalse("有块：交给原生，不进历史", press(KeyCode.UP, false, false));
        assertEquals("", text());
    }

    @Test public void browsingEndsWhenTheRecalledTextIsEdited() throws Exception {
        send("第一条");
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("第一条", text());
        fx(() -> { input.appendText("改"); return null; });
        assertEquals("第一条改", text());
        assertFalse("改过的草稿只编辑：上键不再替换", press(KeyCode.UP, false, false));
        assertEquals("第一条改", text());
    }

    @Test public void switchingTheConversationEndsBrowsingAndTheNextBrowseStartsAtTheNewest() throws Exception {
        send("第一条");
        send("第二条");
        assertTrue(press(KeyCode.UP, false, false));
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("第一条", text());
        fx(() -> { view.bindSession(other); return null; });
        assertEquals("", text());
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("换对话后从最新一条重新开始", "第二条", text());
    }

    @Test public void aMousePressEndsBrowsing() throws Exception {
        send("第一条");
        assertTrue(press(KeyCode.UP, false, false));
        assertEquals("第一条", text());
        mousePress();
        assertFalse(press(KeyCode.UP, false, false));
        assertEquals("点过输入框之后按编辑规则走：不替换", "第一条", text());
    }

    @Test public void isControlCommandRecognizesSlashInputOnly() {
        assertTrue(InputView.isControlCommand("/auto"));
        assertTrue(InputView.isControlCommand("  /skill 写周报 "));
        assertFalse(InputView.isControlCommand("普通文字里的 /auto"));
        assertFalse(InputView.isControlCommand("!echo direct"));
        assertFalse(InputView.isControlCommand("&echo background"));
        assertFalse(InputView.isControlCommand(""));
        assertFalse(InputView.isControlCommand(null));
    }

    // ===== 方向键首尾 =====

    @Test public void twoFullPressesJumpToTheStartAndTheEndOfTheWholeText() throws Exception {
        edit("abc", 3);
        assertFalse("第一次放行；第一行再按上原生不动", tap(KeyCode.UP, false, false));
        assertEquals(3, caret());
        assertTrue("第二次消费", tap(KeyCode.UP, false, false));
        assertEquals("全文开头", 0, caret());
        assertFalse(tap(KeyCode.DOWN, false, false));
        assertEquals(0, caret());
        assertTrue(tap(KeyCode.DOWN, false, false));
        assertEquals("全文末尾", 3, caret());
    }

    @Test public void aPressThatMovedTheCaretDoesNotCountAsTheBoundary() throws Exception {
        edit("a\nb", 2);                                             // 第二行行首
        assertFalse(tap(KeyCode.UP, false, false));
        assertEquals("原生把光标挪到了第一行", 0, caret());
        settle();
        assertFalse("移动过的那次不算边界：再按还是放行", tap(KeyCode.UP, false, false));
        assertEquals(0, caret());
        assertTrue(tap(KeyCode.UP, false, false));
        assertEquals(0, caret());
    }

    @Test public void armingDoesNotSurviveOtherKeys() throws Exception {
        edit("abc", 3);
        assertFalse(tap(KeyCode.DOWN, false, false));               // 已在末行：待机
        assertFalse(press(KeyCode.LEFT, false, false));             // 按了别的键：待机清掉
        assertEquals(2, caret());
        assertFalse(press(KeyCode.DOWN, false, false));
        release(KeyCode.DOWN);
        assertTrue(press(KeyCode.DOWN, false, false));
        assertEquals(3, caret());
    }

    // ===== Home / End 与修饰键 =====

    @Test public void homeAndEndLandOnTheLogicalLineEdges() throws Exception {
        edit("ab\ncd", 4);                                             // 第二行第 1 列
        assertTrue(press(KeyCode.HOME, false, false));
        assertEquals(3, caret());
        assertTrue(press(KeyCode.END, false, false));
        assertEquals(5, caret());
        edit("ab\ncd", 1);
        assertTrue(press(KeyCode.END, false, false));
        assertEquals("第一行的行尾停在换行符之前", 2, caret());
        assertTrue(press(KeyCode.HOME, false, false));
        assertEquals(0, caret());
        String longLine = "0123456789 0123456789 0123456789 0123456789 0123456789 0123456789";
        edit(longLine, 45);                                          // 软折行之后不在第一条视觉行上
        assertTrue(press(KeyCode.HOME, false, false));
        assertEquals("一条逻辑行的行首就是全文开头", 0, caret());
        assertTrue(press(KeyCode.END, false, false));
        assertEquals("逻辑行尾就是全文末尾", longLine.length(), caret());
    }

    @Test public void shiftExtendsTheSelectionFromTheAnchor() throws Exception {
        edit("ab\ncd", 4);
        assertTrue(press(KeyCode.END, false, true));
        assertArrayEquals(new int[]{4, 5}, selection());             // 正向：锚点在前
        assertTrue(press(KeyCode.HOME, false, true));
        assertArrayEquals(new int[]{4, 3}, selection());             // 反向：锚点留在原处
        assertTrue(press(KeyCode.HOME, true, true));
        assertArrayEquals(new int[]{4, 0}, selection());
        assertTrue(press(KeyCode.END, true, true));
        assertArrayEquals(new int[]{4, 5}, selection());
        assertTrue(press(KeyCode.HOME, false, false));
        assertArrayEquals("不带 Shift：收起选区", new int[]{3, 3}, selection());
    }

    @Test public void controlCombinationsJumpToTheDocumentEdgesWithoutPagingHistory() throws Exception {
        edit("ab\ncd", 4);
        assertTrue(press(KeyCode.HOME, true, false));
        assertEquals(0, caret());
        assertTrue(press(KeyCode.END, true, false));
        assertEquals(5, caret());
        assertTrue(press(KeyCode.UP, true, false));
        assertEquals(0, caret());
        assertTrue(press(KeyCode.DOWN, true, false));
        assertEquals(5, caret());
        edit("", 0);                                                 // 空输入、有历史：Ctrl 组合只动光标
        assertTrue(press(KeyCode.UP, true, false));
        assertEquals("", text());
        assertTrue(press(KeyCode.DOWN, true, false));
        assertEquals("", text());
    }

    @Test public void navigationStateIsResetWhenTheDraftIsRestored() throws Exception {
        edit("abc", 3);
        assertFalse(tap(KeyCode.DOWN, false, false));               // 末行没动：待机
        fx(() -> { view.bindSession(other); return null; });
        fx(() -> { view.bindSession(h); return null; });            // 草稿和光标一起恢复
        assertEquals("abc", text());
        assertEquals(3, caret());
        assertFalse("待机不跟着草稿走：重新走两阶段", tap(KeyCode.DOWN, false, false));
        assertTrue(tap(KeyCode.DOWN, false, false));
        assertEquals(3, caret());
    }

    // ===== 输入法组合态（2026-12-28 协调方裁决：组合中回车的按下事件一律消费，两种发送模式下都不发送、不插换行） =====

    @Test public void enterWhileComposingIsSwallowedSoNoHalfMessageIsSentAndNoNewlineAppears() throws Exception {
        inputMethod("ni", "");
        assertEquals("预编辑文本进输入框", "ni", text());
        assertTrue(composing());
        assertTrue("组合中回车被输入框消费", press(KeyCode.ENTER, false, false));
        assertEquals("不消费的话 JDK 8 的原生行为会在这里插一个换行（ni 后面多出一行）", "ni", text());
        assertEquals(2, caret());
        assertTrue("半截消息不会发出去", manager.dispatched.isEmpty());
        release(KeyCode.ENTER);
        inputMethod("", "你好");                                     // 选字提交：组合结束
        assertEquals("提交之后是干净的正文", "你好", text());
        assertFalse("没有组合时必须是假", composing());
        assertTrue(press(KeyCode.ENTER, false, false));
        assertEquals(Collections.singletonList("你好"), manager.dispatched);
        assertEquals("", text());
    }

    @Test public void ctrlEnterSendModeEnterWhileComposingNeitherInsertsANewlineNorSends() throws Exception {
        fx(() -> { config.set("input.enterSends", "false"); return null; });   // Ctrl+Enter 发送、Enter 换行
        inputMethod("ni", "");
        assertTrue(composing());
        assertTrue("普通回车：不消费就会插进换行，所以同样消费", press(KeyCode.ENTER, false, false));
        assertEquals("ni", text());
        assertTrue("Ctrl+回车是发送键：组合中消费但不发送", press(KeyCode.ENTER, true, false));
        assertEquals("ni", text());
        assertTrue(manager.dispatched.isEmpty());
        inputMethod("", "你好");
        assertEquals("你好", text());
        assertFalse("组合结束后普通回车照旧交给原生", press(KeyCode.ENTER, false, false));
        assertEquals("换行和原来一样", "你好\n", text());
        assertTrue("组合结束后 Ctrl+回车照旧发送", press(KeyCode.ENTER, true, false));
        assertEquals(Collections.singletonList("你好\n"), manager.dispatched);
    }

    @Test public void afterTheCompositionEndsEnterBehavesAsBefore() throws Exception {
        inputMethod("ni", "");
        inputMethod("", "");                                         // Esc 取掉输入法的预编辑
        assertFalse(composing());
        assertEquals("", text());
        press(KeyCode.ENTER, false, false);
        assertTrue("空输入照旧发不出去", manager.dispatched.isEmpty());
        edit("取消之后重新输入", 8);
        assertTrue(press(KeyCode.ENTER, false, false));
        assertEquals(Collections.singletonList("取消之后重新输入"), manager.dispatched);
    }

    @Test public void losingFocusClearsTheComposingFlag() throws Exception {
        inputMethod("ni", "");
        assertTrue(composing());
        setFocused(true);
        assertTrue(fx(() -> input.isFocused()));
        assertTrue("获得焦点不动组合态", composing());
        setFocused(false);                                           // 切到别的控件
        assertFalse("失焦后组合态是假：切走再回来，回车不会一直发不出去", composing());
    }

    private void setFocused(boolean value) throws Exception {
        Method setFocused = javafx.scene.Node.class.getDeclaredMethod("setFocused", boolean.class);
        setFocused.setAccessible(true);
        fx(() -> { setFocused.invoke(input, value); return null; });
    }

    @Test public void cancelledCompositionClearsTheFlag() throws Exception {
        inputMethod("ni", "");
        assertTrue(composing());
        inputMethod("", "");                                         // Esc 取掉输入法的预编辑
        assertFalse(composing());
        assertEquals("", text());
        press(KeyCode.ENTER, false, false);
        assertTrue("空输入照旧发不出去", manager.dispatched.isEmpty());
    }

    @Test public void navigationKeysPassThroughWhileComposing() throws Exception {
        edit("", 0);
        inputMethod("ni", "");
        assertFalse(press(KeyCode.UP, false, false));
        assertEquals("组合中上键不翻历史", "ni", text());
        assertFalse(press(KeyCode.HOME, true, false));
        assertEquals("ni", text());
    }

    @Test public void typingAndPastingAreNeverMistakenForComposition() throws Exception {
        edit("", 0);
        fx(() -> { input.appendText("中文abc"); input.insertText(0, "前缀"); input.end(); return null; });
        assertFalse(composing());
        fx(() -> { view.pasteFrom("粘贴的文字", Collections::emptyList, () -> { throw new AssertionError("bitmap requested"); }); return null; });
        assertFalse("打字、粘贴之后组合态仍是假", composing());
        assertEquals("前缀中文abc粘贴的文字", text());
        assertTrue(press(KeyCode.ENTER, false, false));
        assertEquals(Collections.singletonList("前缀中文abc粘贴的文字"), manager.dispatched);
        assertFalse(composing());
    }
}
