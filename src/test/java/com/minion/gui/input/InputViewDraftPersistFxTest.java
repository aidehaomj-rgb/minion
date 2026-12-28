package com.minion.gui.input;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.ImagePart;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.ui.input.ComposerDraftStore;
import com.minion.core.ui.input.ComposerDraftStore.Chip;
import com.minion.core.ui.input.ComposerDraftStore.Saved;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.TextArea;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 2.4.44 M3：输入框草稿跨重启落盘。两个 InputView 实例先后接上同一个草稿目录，模拟关掉软件再打开。
 *  JFXPanel 起工具包，不开可见窗口；分发、发送记在替身里；防抖的定时器换成由测试触发的替身，不靠计时。 */
public class InputViewDraftPersistFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    /** 把分发、发送记下来，不真的执行 */
    private static final class Recording extends SessionManager {
        final List<String> dispatched = new ArrayList<String>(), userInputs = new ArrayList<String>();
        Recording(Config config, Path root, WorkspaceManager ws, ModelManager models) {
            super(request -> ConfirmUi.Decision.REJECT, config, root, ws, models, Collections.emptyList(), null, null);
        }
        @Override public String currentWorkspaceDir() { return null; }
        @Override public void dispatchCommand(SessionHandle h, String text) { dispatched.add(text); }
        @Override public void sendUserInput(SessionHandle h, String text, List<ImagePart> images) { userInputs.add(text); }
    }

    /** 防抖的替身：到没到点由测试说了算 */
    private static final class ManualDelay implements InputView.DraftDelay {
        long delay;
        Runnable fire;
        int scheduled;
        boolean closed;
        @Override public void schedule(long delayMillis, Runnable task) { delay = delayMillis; fire = task; scheduled++; }
        @Override public void cancel() { fire = null; }
        @Override public void close() { fire = null; closed = true; }
    }

    private Recording manager;
    private Config config;
    private InputView view;
    private TextArea input;
    private SessionHandle a, b;
    private Path drafts;
    private ManualDelay delay;
    private final List<InputView> opened = new ArrayList<InputView>();

    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    @Before public void setup() throws Exception {
        Path root = temp.getRoot().toPath();
        Files.write(root.resolve("workspace.json"), "{\"workspaces\":[]}".getBytes(StandardCharsets.UTF_8));
        config = Config.load(root);
        manager = new Recording(config, root, WorkspaceManager.load(root), ModelManager.load(root));
        a = handle("draft-a");
        b = handle("draft-b");
        drafts = root.resolve("drafts");
        delay = new ManualDelay();
        view = open();
        input = (TextArea) part(view, "input");
        fx(() -> { new Scene(view, 640, 320); view.bindSession(a); return null; });
        flush();
    }

    @After public void close() throws Exception {
        for (final InputView each : opened) fx(() -> { each.bindSession(null); each.closeDrafts(); return null; });
        for (final InputView each : opened) fx(() -> {
            ((ExecutorService) part(each, "filePool")).shutdownNow();
            ((ExecutorService) part(each, "attachmentPool")).shutdownNow();
            return null;
        });
        if (a != null) a.pool.shutdownNow();
        if (b != null) b.pool.shutdownNow();
        if (manager != null) manager.shutdown();
    }

    // ===== 夹具 =====

    /** 新开一个输入框并接上草稿目录（后开的那个相当于软件重新启动之后的） */
    private InputView open() throws Exception {
        final InputView fresh = fx(() -> new InputView(manager, config));
        fx(() -> { fresh.setDraftStore(ComposerDraftStore.open(drafts)); fresh.setDraftDelay(delay); return null; });
        opened.add(fresh);
        return fresh;
    }
    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(20, TimeUnit.SECONDS); }
    private void flush() throws Exception { fx(() -> null); fx(() -> null); }
    private static Object part(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
    private SessionHandle handle(String id) {
        Session session = Session.create(temp.getRoot().toPath().toString(), "no-model");
        return new SessionHandle(id, "项目", session, null, new SessionController(), "项目", false, null);
    }
    private static String text(TextArea box) throws Exception { return fx(() -> box.getText()); }
    private static int caret(TextArea box) throws Exception { return fx(() -> box.getCaretPosition()); }
    private static int[] selection(TextArea box) throws Exception { return fx(() -> new int[]{box.getAnchor(), box.getCaretPosition()}); }
    private void chip(final InputChip chip) throws Exception {
        java.lang.reflect.Method method = InputView.class.getDeclaredMethod("addChip", InputChip.class);
        method.setAccessible(true);
        fx(() -> { method.invoke(view, chip); return null; });
    }
    private Saved load(String sessionId) { return ComposerDraftStore.open(drafts).load(sessionId); }
    /** 落盘要在界面线程上做才同步完成：从别的线程调会转成 runLater */
    private void flush(InputView target) throws Exception { fx(() -> { target.flushDrafts(); return null; }); }
    private void close(InputView target) throws Exception { fx(() -> { target.closeDrafts(); return null; }); }
    private static List<String> listing(Path directory) throws Exception {
        List<String> names = new ArrayList<String>();
        if (Files.isDirectory(directory)) for (Path p : Files.newDirectoryStream(directory)) names.add(p.getFileName().toString());
        Collections.sort(names);
        return names;
    }
    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, c);
        return new String(chars);
    }

    // ===== 跨重启恢复 =====

    @Test public void textAndSelectionSurviveClosingAndReopeningTheComposer() throws Exception {
        fx(() -> { input.setText("重启后还在的草稿"); input.selectRange(2, 5); return null; });
        flush(view);
        InputView fresh = open();
        TextArea box = (TextArea) part(fresh, "input");
        fx(() -> { fresh.bindSession(a); return null; });
        assertEquals("重启后还在的草稿", text(box));
        assertArrayEquals(new int[]{2, 5}, selection(box));
    }

    @Test public void sendingRemovesTheSavedDraft() throws Exception {
        fx(() -> { input.setText("要发出去的"); return null; });
        flush(view);
        assertNotNull(load(a.id));
        fx(() -> { input.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false)); return null; });
        assertEquals(Collections.singletonList("要发出去的"), manager.dispatched);
        assertNull("发送成功后草稿文件删掉", load(a.id));
        assertEquals("", text(input));
        InputView fresh = open();
        TextArea box = (TextArea) part(fresh, "input");
        fx(() -> { fresh.bindSession(a); return null; });
        assertEquals("重启后也不会把发过的内容再带回来", "", text(box));
    }

    @Test public void clearingTheComposerRemovesTheSavedDraft() throws Exception {
        fx(() -> { input.setText("用户会清掉的"); return null; });
        flush(view);
        assertNotNull(load(a.id));
        fx(() -> { input.clear(); return null; });
        assertNull("用户清空输入框：草稿文件删掉", load(a.id));
    }

    @Test public void textChipsTravelWhileAttachmentsLeaveAPlaceholder() throws Exception {
        chip(InputChip.textChip(InputChip.Type.COMMAND, "/plan"));
        chip(InputChip.pasteChip("很长的粘贴正文", "[粘贴块1]"));
        chip(InputChip.imageChip("image/png", "U0VDUkVUX0JJTkFSWQ==", "图.png"));
        chip(InputChip.attachmentChip("上传文档里提取出来的机密正文", "报告.pdf"));
        chip(InputChip.selectionChip("X.java", 3, 5, "IDE 选区的代码"));
        fx(() -> { input.setText("见 [粘贴块1]"); input.positionCaret(4); return null; });
        flush(view);
        assertEquals(1, listing(drafts).size());
        String json = new String(Files.readAllBytes(drafts.resolve(listing(drafts).get(0))), StandardCharsets.UTF_8);
        assertFalse(json, json.contains("U0VDUkVUX0JJTkFSWQ=="));
        assertFalse(json, json.contains("机密正文"));
        assertFalse(json, json.contains("IDE 选区的代码"));
        assertTrue(json, json.contains("很长的粘贴正文") && json.contains("/plan"));

        InputView fresh = open();
        TextArea box = (TextArea) part(fresh, "input");
        fx(() -> { fresh.bindSession(a); return null; });
        assertEquals("见 [粘贴块1]\n[需重新添加附件:图.png]\n[需重新添加附件:报告.pdf]\n[需重新添加附件:X.java 第 3–5 行]", text(box));
        assertEquals(4, caret(box));
        List<?> chips = (List<?>) part(fresh, "chips");
        assertEquals("恢复不出来的附件不假装还在：只剩命令块和粘贴块", 2, chips.size());
        assertEquals("/plan", ((InputChip) chips.get(0)).content);
        assertEquals("[粘贴块1]", ((InputChip) chips.get(1)).placeholder);
        assertEquals("很长的粘贴正文", ((InputChip) chips.get(1)).content);
    }

    // ===== 保存时机 =====

    @Test public void typingIsDebouncedIntoASingleWrite() throws Exception {
        fx(() -> { input.setText("第"); input.appendText("二"); input.appendText("版"); return null; });
        assertEquals("每次变化都重新计时", 3, delay.scheduled);
        assertEquals(InputView.COMPOSER_DRAFT_DEBOUNCE_MILLIS, delay.delay);
        assertTrue("600–1000 毫秒合并一次: " + delay.delay, delay.delay >= 600 && delay.delay <= 1000);
        assertNull("还没到点，不落盘", load(a.id));
        fx(() -> { delay.fire.run(); return null; });
        assertEquals("到点只写一次，写的是最新的内容", "第二版", load(a.id).text);
    }

    @Test public void switchingSessionsSavesThePreviousDraftAtOnce() throws Exception {
        fx(() -> { input.setText("甲的草稿"); return null; });
        assertNull("防抖还没到点", load(a.id));
        fx(() -> { view.bindSession(b); return null; });
        assertEquals("切换会话：上一个会话的草稿立刻落盘", "甲的草稿", load(a.id).text);
        assertNull("已经落过盘，到点的那次作废", delay.fire);
    }

    @Test public void leavingTheAppFlushesWhatTheDebounceHasNotWrittenYet() throws Exception {
        fx(() -> { input.setText("退出前来不及防抖的"); return null; });
        assertNull(load(a.id));
        flush(view);
        assertEquals("退出前立刻落盘", "退出前来不及防抖的", load(a.id).text);
        assertNull("到点的那次作废", delay.fire);
        close(view);
        assertTrue("关闭时把定时器关掉", delay.closed);
    }

    /** 生产用的定时器（FX 的 PauseTransition）真跑一遍：不靠固定的 sleep，按条件等到文件出现为止 */
    @Test public void theRealTimerWritesTheDraftOnceTypingSettles() throws Exception {
        InputView live = fx(() -> new InputView(manager, config));
        opened.add(live);
        fx(() -> { live.setDraftStore(ComposerDraftStore.open(drafts)); live.bindSession(a); return null; });
        TextArea box = (TextArea) part(live, "input");
        fx(() -> { box.setText("真定时器到点写的"); return null; });
        assertNull("刚打完字还没到点，不落盘", load(a.id));
        assertEquals("真定时器到点写的", await(a.id).text);
    }

    /** 按条件等：草稿文件出现就返回，等到上限还没有才算失败 */
    private Saved await(String sessionId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            Saved saved = load(sessionId);
            if (saved != null) return saved;
            Thread.sleep(50);
        }
        throw new AssertionError("定时器到点后草稿没有落盘: " + sessionId + " / " + listing(drafts));
    }

    @Test public void addingOrRemovingAChipCountsAsAChange() throws Exception {
        fx(() -> { input.setText("正文"); return null; });
        int before = delay.scheduled;
        chip(InputChip.textChip(InputChip.Type.SKILL, "/skill:review"));
        assertEquals("加块也算草稿变了，触发防抖", before + 1, delay.scheduled);
    }

    // ===== 删除时机与上限 =====

    @Test public void deletingTheSessionDropsItsSavedDraft() throws Exception {
        fx(() -> { input.setText("会删掉的会话的草稿"); return null; });
        flush(view);
        assertNotNull(load(a.id));
        fx(() -> { input.appendText("（还会变）"); a.deleted = true; view.forgetDraft(a); return null; });
        assertNull("会话被删除：草稿文件删掉", load(a.id));
        assertNull("到点的那次也作废，不会再写回来", delay.fire);
        fx(() -> { view.bindSession(b); view.bindSession(a); return null; });
        assertEquals("内存里的那份也清掉", "", text(input));
    }

    @Test public void anOversizeDraftStaysInMemoryOnly() throws Exception {
        final String big = repeat('x', ComposerDraftStore.MAX_BYTES + 1);
        fx(() -> { input.setText(big); return null; });
        flush(view);
        assertNull("超过 256KiB 不落盘", load(a.id));
        fx(() -> { view.bindSession(b); view.bindSession(a); return null; });
        String back = text(input);
        assertEquals("只留在内存里，切会话还在", big.length(), back.length());
        assertEquals('x', back.charAt(back.length() - 1));
    }

    // ===== 回退开关 =====

    @Test public void switchingTheSwitchOffStopsPersistingAndRemovesTheOldFile() throws Exception {
        ComposerDraftStore.open(drafts).save(a.id,
                new Saved("开关关掉之前留下的", 0, 0, 0, Collections.<Chip>emptyList(), Collections.<String>emptyList()));
        assertEquals(1, listing(drafts).size());
        fx(() -> { config.set("composer.draft.persist.enabled", "false"); return null; });
        InputView fresh = open();
        TextArea box = (TextArea) part(fresh, "input");
        fx(() -> { fresh.bindSession(a); return null; });
        assertEquals("关着时不读：草稿不回来", "", text(box));
        assertEquals("关着时把这个会话已经落盘的删掉", Collections.emptyList(), listing(drafts));
        fx(() -> { box.setText("关着以后写的"); return null; });
        flush(fresh);
        assertEquals("关着时不写", Collections.emptyList(), listing(drafts));
        fx(() -> { config.set("composer.draft.persist.enabled", "true"); return null; });
        flush(fresh);
        assertEquals("重新打开后照常落盘", "关着以后写的", load(a.id).text);
    }
}
