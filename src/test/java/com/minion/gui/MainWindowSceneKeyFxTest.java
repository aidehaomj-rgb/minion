package com.minion.gui;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.command.CommandPalette;
import com.minion.gui.command.PaletteModel.Item;
import com.minion.gui.input.InputView;
import com.minion.gui.search.GlobalSearchOverlay;
import com.minion.gui.session.EventList;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.layout.Region;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 2.4.44 M2：主窗口场景级按键过滤器里按焦点分派的三个动作——Alt+P 选模型、Ctrl+Home/End 滚动、焦点不在输入框时的 Ctrl+S。
 *  场景过滤器要真舞台才装得上，这里把主窗口的几个部件（面板、全局搜索、查找条、输入框、聊天滚动容器）接上后直接调过滤器的处理方法。
 *  JFXPanel 起工具包，不开可见窗口；会话和模型切换是真的（走 /model 那条路），模型客户端是假的。 */
public class MainWindowSceneKeyFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    /** 真的会话管理器：模型切换走真实的 /model 路径；模型客户端换成假的 */
    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(request -> ConfirmUi.Decision.REJECT, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private Manager manager;
    private SessionHandle h;
    private MainWindow window;
    private InputView view;
    private TextArea input;
    private CommandPalette palette;
    private GlobalSearchOverlay search;
    private HBox findBar;
    private ScrollPane chatScroll;
    /** 「焦点在输入框之外」的落点：输入框旁边的一个按钮 */
    private Button elsewhere;

    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    @Before public void setup() throws Exception {
        final Path jar = temp.newFolder("jar").toPath();
        final Config config = Config.load(jar);
        manager = new Manager(config, jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        h = manager.createSession("快捷键分派");
        manager.activateSession(h);
        fx(() -> {
            window = new MainWindow(null, manager);
            view = new InputView(manager, config);
            view.bindSession(h);
            input = (TextArea) part(view, "input");
            elsewhere = new Button("输入框之外的控件");
            new Scene(new VBox(view, elsewhere), 640, 320);
            palette = new CommandPalette();
            search = new GlobalSearchOverlay((query, allProjects, cancelled, done, failed) -> { });
            findBar = new HBox();
            findBar.setVisible(false);
            findBar.setManaged(false);
            chatScroll = new ScrollPane();
            Region tall = new Region();
            tall.setPrefHeight(2000);
            chatScroll.setContent(tall);
            wire("palette", palette);
            wire("globalSearch", search);
            wire("chatFindBar", findBar);
            wire("inputView", view);
            wire("chatScroll", chatScroll);
            return null;
        });
    }

    @After public void close() throws Exception {
        fx(() -> {
            if (view != null) {
                view.bindSession(null);
                ((ExecutorService) part(view, "filePool")).shutdownNow();
                ((ExecutorService) part(view, "attachmentPool")).shutdownNow();
            }
            return null;
        });
        if (manager != null) manager.shutdown();
    }

    // ===== 夹具 =====

    private <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(20, TimeUnit.SECONDS); }
    private static Object part(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
    /** 主窗口的这几个部件平时在 show() 里建；没有舞台就接不上，测试里直接装上 */
    private void wire(String name, Object value) throws Exception {
        Field f = MainWindow.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(window, value);
    }
    private static KeyEvent key(KeyCode code, boolean ctrl, boolean shift, boolean alt) {
        return new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, shift, ctrl, alt, false);
    }
    /** 过滤器处理这次按键后消费了没有（直接调处理方法，事件对象是同一个） */
    private boolean dispatch(KeyEvent event) throws Exception { return fx(() -> { window.sceneKeyFilter(event); return event.isConsumed(); }); }
    private String text() throws Exception { return fx(() -> input.getText()); }
    private void setText(String body) throws Exception { fx(() -> { input.setText(body); return null; }); }
    private List<String> systemLines() {
        List<String> out = new ArrayList<String>();
        for (EventList.Ev ev : h.controller.eventList().snapshot())
            if (ev.kind == EventList.Kind.SYSTEM) out.add(ev.text);
        return out;
    }
    /** 无窗口环境里 isFocused 不会变真，但 requestFocus 会改场景的焦点归属，输入框的 ownsFocus() 认的就是它 */
    private void focusComposer() throws Exception { fx(() -> { input.requestFocus(); return null; }); }
    private void focusElsewhere() throws Exception { fx(() -> { elsewhere.requestFocus(); return null; }); }
    @SuppressWarnings("unchecked")
    private List<Item> shown() throws Exception { return ((ListView<Item>) part(palette, "results")).getItems(); }
    private String currentModel() { return manager.modelForSession(h).displayName; }
    private static Item itemNamed(List<Item> items, String name) {
        for (Item item : items) if (item.label.startsWith(name)) return item;
        throw new AssertionError("面板里没有模型 " + name + "：" + items);
    }

    // ===== M2-3：Alt+P 复用命令面板选模型 =====

    @Test public void altPOpensThePaletteWithOnlyModelsAndEnterSwitchesTheSessionModel() throws Exception {
        List<ModelConfig> models = manager.models().list();
        String before = currentModel(), globalDefault = manager.models().defaultModel().displayName;
        int target = before.equals(models.get(0).displayName) ? 1 : 0;   // 上下键选中另一个模型
        assertTrue("Alt+P 归主窗口", dispatch(key(KeyCode.P, false, false, true)));
        assertTrue(palette.isShowing());
        List<Item> shown = shown();
        assertEquals("只列模型，不多不少", models.size(), shown.size());
        for (int i = 0; i < shown.size(); i++) {
            assertEquals("模型", shown.get(i).group);
            assertEquals(models.get(i).displayName, shown.get(i).label.substring(0, models.get(i).displayName.length()));
        }
        Item deepseek = itemNamed(shown, "deepseek-v4-flash");
        assertEquals("deepseek-v4-flash · deepseek", deepseek.label);

        if (target == 1) dispatch(key(KeyCode.DOWN, false, false, false));
        dispatch(key(KeyCode.ENTER, false, false, false));
        assertFalse("回车后面板关闭", palette.isShowing());
        assertEquals("回车切到选中的那个模型", models.get(target).displayName, currentModel());
        assertNotEquals(before, currentModel());
        assertEquals("只切本会话，新会话的默认模型不动", globalDefault, manager.models().defaultModel().displayName);
    }

    @Test public void escClosesTheModelPaletteWithoutSwitching() throws Exception {
        String before = currentModel();
        assertTrue(dispatch(key(KeyCode.P, false, false, true)));
        assertTrue(palette.isShowing());
        assertTrue("面板开着时按键归面板", dispatch(key(KeyCode.ESCAPE, false, false, false)));
        assertFalse(palette.isShowing());
        assertEquals(before, currentModel());
    }

    @Test public void modelItemsReadDisplayNameDotProviderAndMarkCurrentOrDefault() throws Exception {
        AtomicInteger hooks = new AtomicInteger();
        ModelConfig def = manager.models().defaultModel();
        String defName = def.displayName;
        List<Item> items = MainWindow.modelPaletteItems(manager, h, hooks::incrementAndGet);
        assertEquals(manager.models().list().size(), items.size());
        assertEquals(def.displayName + " · " + def.provider, itemNamed(items, defName).label);
        assertEquals("会话在用的就是默认模型", "当前 · 默认", itemNamed(items, defName).hint);
        Item other = null;
        for (Item item : items) if (!item.label.startsWith(defName)) other = item;
        assertNotNull(other);
        assertEquals("切换当前会话的模型", other.hint);

        other.action.run();                                    // 选中条目：与手输 /model 同一条路
        assertEquals(1, hooks.get());
        String switchedTo = currentModel();
        assertTrue(other.label.startsWith(switchedTo));
        assertEquals("只切本会话，新会话的默认模型不动", defName, manager.models().defaultModel().displayName);

        items = MainWindow.modelPaletteItems(manager, h, hooks::incrementAndGet);
        assertEquals("当前", itemNamed(items, switchedTo).hint);
        assertEquals("默认", itemNamed(items, defName).hint);

        manager.dispatchCommand(h, "/model " + defName);      // /model 文本命令照旧可用
        assertEquals(defName, currentModel());
    }

    @Test public void withoutALiveSessionThereAreNoModelItems() {
        AtomicInteger hooks = new AtomicInteger();
        assertTrue(MainWindow.modelPaletteItems(manager, null, hooks::incrementAndGet).isEmpty());
        SessionHandle dead = h;
        dead.deleted = true;
        assertTrue(MainWindow.modelPaletteItems(manager, dead, hooks::incrementAndGet).isEmpty());
        assertEquals(0, hooks.get());
    }

    // ===== M2-2：焦点不在输入框里时的 Ctrl+S =====

    @Test public void ctrlSStashesTheDraftWhenFocusIsOutsideTheComposerAndIsLeftToItOtherwise() throws Exception {
        focusElsewhere();
        assertFalse("焦点在输入框之外", view.ownsFocus());
        setText("从主窗口这条路暂存的草稿");
        assertTrue(dispatch(key(KeyCode.S, true, false, false)));
        assertEquals("", text());
        assertEquals(java.util.Collections.singletonList("已暂存草稿（Ctrl+S 恢复）"), systemLines());
        assertTrue("输入框空、暂存槽里有：恢复", view.toggleStashDraft());
        assertEquals("从主窗口这条路暂存的草稿", text());

        focusComposer();
        assertTrue("焦点进了输入框", view.ownsFocus());
        setText("焦点在输入框里");
        assertFalse("焦点在输入框里：主窗口不拦，留给输入框自己的过滤器", dispatch(key(KeyCode.S, true, false, false)));
        assertEquals("焦点在输入框里", text());
        assertEquals("主窗口没有动输入框", 2, systemLines().size());
    }

    @Test public void ctrlSIsNotTakenWhileThePaletteOrTheGlobalSearchIsUp() throws Exception {
        focusElsewhere();
        setText("面板开着时不抢");
        palette.show(new ArrayList<Item>());
        assertTrue(palette.isShowing());
        assertFalse(dispatch(key(KeyCode.S, true, false, false)));
        assertEquals("面板开着：Ctrl+S 不暂存", "面板开着时不抢", text());
        assertTrue(systemLines().isEmpty());
        palette.hide();

        search.show();
        assertFalse(dispatch(key(KeyCode.S, true, false, false)));
        assertEquals("全局搜索开着：Ctrl+S 不暂存", "面板开着时不抢", text());
        assertTrue(systemLines().isEmpty());
        search.hide();

        assertTrue("浮层都关了才归主窗口", dispatch(key(KeyCode.S, true, false, false)));
        assertEquals("", text());
    }

    @Test public void ctrlSWithNothingToDoConsumesNothing() throws Exception {
        focusElsewhere();
        assertFalse("输入框和暂存槽都空：主窗口什么也不做，也不吞按键", dispatch(key(KeyCode.S, true, false, false)));
        assertTrue(systemLines().isEmpty());
    }

    // ===== M2-1：Ctrl+Home / End 按焦点分派 =====

    @Test public void ctrlHomeAndEndScrollTheChatOnlyWhileFocusIsOutsideTheComposer() throws Exception {
        focusElsewhere();
        assertFalse(view.ownsFocus());
        setText("输入框里的稿子");
        assertEquals(0.0, chatScroll.getVvalue(), 0.0);
        assertTrue(dispatch(key(KeyCode.HOME, true, false, false)));
        assertEquals(0.0, chatScroll.getVvalue(), 0.0);
        chatScroll.setVvalue(0.5);
        assertTrue(dispatch(key(KeyCode.END, true, false, false)));
        assertEquals("焦点不在输入框里：Ctrl+End 把主聊天区滚到底", 1.0, chatScroll.getVvalue(), 0.0);

        chatScroll.setVvalue(0.25);
        findBar.setVisible(true);
        assertFalse("聊天查找条开着：不拦", dispatch(key(KeyCode.END, true, false, false)));
        assertEquals(0.25, chatScroll.getVvalue(), 0.0);
        findBar.setVisible(false);

        palette.show(new ArrayList<Item>());
        assertFalse("命令面板开着：按键归面板", dispatch(key(KeyCode.END, true, false, false)));
        assertEquals(0.25, chatScroll.getVvalue(), 0.0);
        palette.hide();

        focusComposer();
        assertTrue("焦点进了输入框", view.ownsFocus());
        assertFalse("焦点在输入框里：留给输入框（正文首尾）", dispatch(key(KeyCode.HOME, true, false, false)));
        assertEquals(0.25, chatScroll.getVvalue(), 0.0);
        assertEquals("稿子还在", "输入框里的稿子", text());

        chatScroll.setContent(null);
        assertFalse("拿不到滚动容器：不拦", dispatch(key(KeyCode.END, true, false, false)));
        assertEquals(0.25, chatScroll.getVvalue(), 0.0);
    }
}
