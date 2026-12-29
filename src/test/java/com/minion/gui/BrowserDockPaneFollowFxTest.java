package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.tools.browser.BrowserMirror;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.event.ActionEvent;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 右侧「浏览器」页看哪一页、接管 / 继续（浏览器对标 P0-5、P0-6）：JFXPanel 里搭起来，不开真窗口、不连 Chrome
 * （管理器是记录型的，给一个连不上的端点让镜像线程照常回头查目标）。
 *
 * <p>盯着的是：下拉里手动选页签只改画面、绝不改模型工具的页签句柄，进入「手动查看」，「恢复跟随」回到跟随；
 * 跟随模式下模型换页画面自动跟、手动查看时不拽走用户正在看的画面；跟着的那一页被关掉了不拿列表第一个页签冒充；
 * 手动看别的页签时模型的光标不画在这张画面上；「接管」只置位一次；「继续」按内核真实的状态分流
 * （没在等谁不报错、登录暂停由用户确认、结果不确定让用户选、说的话和最终状态一致）。</p>
 */
public class BrowserDockPaneFollowFxTest {
    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        try { return f.get(30, TimeUnit.SECONDS); }
        catch (TimeoutException fxThreadBusy) {
            for (Thread thread : Thread.getAllStackTraces().keySet())
                if ("JavaFX Application Thread".equals(thread.getName()))
                    System.err.println("JavaFX Application Thread: " + Arrays.toString(thread.getStackTrace()));
            throw fxThreadBusy;
        }
    }

    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(20);
        }
        fail("等不到：" + what);
    }

    private static void eventually(Callable<Boolean> condition) throws Exception { eventually("条件成立", condition); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static boolean bool(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
    }

    /** 假浏览器会话：报页签清单、记接管 / 恢复（基线内核的样子：没有面板专用的状态 / 恢复入口） */
    private static class FakeSession extends BrowserSession {
        volatile String[][] rows = {};
        volatile boolean takenOver, resumeFails;
        /** 面板上用户亲手点的动作落在了哪个页签、开了什么地址 */
        volatile String lastHandleTarget, openedUrl, refreshedOn;
        final AtomicInteger sessionPauses = new AtomicInteger();
        final AtomicInteger sessionResumes = new AtomicInteger();
        final List<String> pauseThreads = Collections.synchronizedList(new ArrayList<String>());

        FakeSession() {
            super(new ChromeLauncher(Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString(), 1, Paths.get("."), false, 1000),
                    new CdpClient(1000, 1000));
        }
        @Override public List<String[]> tabSummaries() { return Arrays.asList(rows); }
        @Override public synchronized String currentTabId() { return "T-A"; }
        @Override public synchronized <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException {
            if (handle != null && handle.bound()) lastHandleTarget = handle.targetId();
            return call.run();
        }
        @Override public synchronized String open(String url) { openedUrl = url; return "已打开: " + url; }
        @Override public synchronized String refresh() { refreshedOn = lastHandleTarget; return "已刷新"; }
        @Override public synchronized JsonObject pauseForUserTakeover() {
            sessionPauses.incrementAndGet();
            pauseThreads.add(Thread.currentThread().getName());
            takenOver = true;
            return latchState();
        }
        @Override public synchronized JsonObject resumeFromUserTakeover() throws IOException {
            sessionResumes.incrementAndGet();
            if (resumeFails) throw new IOException("还在登录页上（路径里有一段是 sso）：登录完成后再点「继续」");
            takenOver = false;
            return json("status", "ready", "userTakeoverDone", "true");
        }
        @Override public synchronized JsonObject latchState() {
            return takenOver ? json("status", "waiting_user", "reason", "用户正在接管浏览器", "userTakeover", "true") : json("status", "ready");
        }
        @Override public String needsYouLabel(String targetId) { return takenOver ? "浏览器由你接管中" : null; }
        // 模拟只有基线入口的内核：类上继承来的真面板方法不读 takenOver，显式抛 UnsupportedOperationException 让网关回退基线分支
        @Override public JsonObject panelTakeoverStatus(String targetId, String ownerKey) { throw new UnsupportedOperationException("baseline fake kernel"); }
        @Override public JsonObject resumeFromPanel(String targetId, String ownerKey, String resolution) { throw new UnsupportedOperationException("baseline fake kernel"); }
    }

    /** 记录型的管理器：s1 这个会话登记着一个页签句柄；Chrome「在跑」（端点连不上，镜像线程会照常回头查目标） */
    private static class PanelManager extends BrowserManager {
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        final BrowserTabHandle handle = new BrowserTabHandle();
        final FakeSession fake = new FakeSession();
        volatile boolean takeoversFail;
        /** 轮询拿到的闩锁状态 */
        volatile JsonObject latch = json("status", "ready");
        PanelManager(String[][] rows) {
            super(new BrowserConfig());
            fake.rows = rows;
            bindTabHandle("s1", handle);
        }
        void rows(String[][] rows) { fake.rows = rows; }
        @Override public BrowserSession session() { return fake; }
        @Override public BrowserSession existingSession() { return fake; }
        @Override public String browserEndpointIfRunning() { return "ws://127.0.0.1:1/devtools/browser/none"; }
        @Override public String mirrorVersion() { return null; }
        @Override public boolean revealPlacedWindow() { return false; }
        @Override public String mirrorTargetId(String sessionId) { calls.add("目标:" + sessionId); return handle.bound() ? handle.targetId() : "T-A"; }
        @Override public BrowserTabHandle tabHandle(String sessionId) { return "s1".equals(sessionId) ? handle : null; }
        @Override public JsonObject latchState(String sessionId) { return latch.deepCopy(); }
        @Override public JsonObject pauseForUserTakeover(String sessionId) throws IOException {
            calls.add("管理器接管@" + Thread.currentThread().getName() + ":" + Thread.currentThread().isDaemon());
            if (takeoversFail) throw new IOException("还没有打开任何页面，没有可以接管的浏览器会话");
            return fake.pauseForUserTakeover();   // 真管理器最后也是落到会话上置位
        }
        @Override public JsonObject resumeFromUserTakeover(String sessionId) throws IOException {
            calls.add("管理器继续@" + Thread.currentThread().getName());
            return fake.resumeFromUserTakeover();
        }
        int count(String prefix) {
            synchronized (calls) {
                int n = 0;
                for (String call : calls) if (call.startsWith(prefix)) n++;
                return n;
            }
        }
    }

    /** 假的接管网关：状态和恢复的应答都由测试给，记下「继续」用了什么口径 */
    private static final class FakeGateway implements PanelTakeoverGateway {
        volatile JsonObject current = view(PanelTakeoverGateway.IDLE, true);
        volatile JsonObject answer = result(true, "", PanelTakeoverGateway.IDLE);
        /** 恢复成功之后内核变成什么状态；null = 不变 */
        volatile JsonObject afterSuccess = null;
        final List<String> resumes = Collections.synchronizedList(new ArrayList<String>());
        volatile int takeovers;
        volatile boolean failTakeover;
        @Override public JsonObject status(BrowserSession session, BrowserTabHandle tab) { return current.deepCopy(); }
        @Override public JsonObject resume(BrowserSession session, BrowserTabHandle tab, String resolution) {
            resumes.add(resolution);
            if (bool(answer, "ok") && afterSuccess != null) current = afterSuccess.deepCopy();
            return answer.deepCopy();
        }
        @Override public JsonObject requestTakeover(BrowserManager manager, String sessionId) throws IOException {
            takeovers++;
            if (failTakeover) throw new IOException("还没有打开任何页面，没有可以接管的浏览器会话");
            current = view(PanelTakeoverGateway.USER_TAKEOVER, true);
            return current;
        }
    }

    private static JsonObject view(String state, boolean panelApi) {
        JsonObject o = new JsonObject();
        o.addProperty("state", state);
        o.addProperty("latchState", "");
        o.addProperty("userTakeover", PanelTakeoverGateway.USER_TAKEOVER.equals(state));
        o.addProperty("panelApi", panelApi);
        return o;
    }

    private static JsonObject viewWithLine(String state, String line) {
        JsonObject o = view(state, true);
        o.addProperty("latchState", line);
        return o;
    }

    private static JsonObject result(boolean ok, String message, String state) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", ok);
        o.addProperty("message", message);
        o.addProperty("state", state);
        return o;
    }

    private static final class RecordingMirrors implements BrowserDockPane.Mirrors {
        final List<BrowserMirror.Source> sources = Collections.synchronizedList(new ArrayList<BrowserMirror.Source>());
        final List<BrowserMirror> made = Collections.synchronizedList(new ArrayList<BrowserMirror>());
        @Override public BrowserMirror create(BrowserMirror.Source source, BrowserMirror.Listener listener, int maxFps) {
            sources.add(source);
            BrowserMirror mirror = new BrowserMirror(source, listener, maxFps);
            made.add(mirror);
            return mirror;
        }
        BrowserMirror.Source lastSource() { return sources.isEmpty() ? null : sources.get(sources.size() - 1); }
    }

    private final List<BrowserDockPane> panes = new ArrayList<BrowserDockPane>();

    @After public void closePanes() { for (BrowserDockPane pane : panes) pane.close(); }

    private BrowserDockPane pane(final BrowserManager manager, final RecordingMirrors mirrors) throws Exception {
        return fx(() -> {
            BrowserDockPane pane = new BrowserDockPane(() -> manager, () -> null, () -> 2, mirrors);
            pane.setPrefSize(600, 400);
            panes.add(pane);
            return pane;
        });
    }

    private static boolean fireButton(Parent parent, String text) {
        for (Node node : parent.getChildrenUnmodifiable()) {
            if (node instanceof Button && text.equals(((Button) node).getText())) { ((Button) node).fire(); return true; }
            if (node instanceof Parent && fireButton((Parent) node, text)) return true;
        }
        return false;
    }

    private static void click(BrowserDockPane pane, String text) throws Exception {
        assertTrue("工具条上没有按钮「" + text + "」", fx(() -> fireButton((Parent) pane.getTop(), text)));
    }

    private static String status(BrowserDockPane pane) throws Exception { return fx(() -> pane.statusLabel().getText()); }

    private static void pickDropdown(BrowserDockPane pane, int index) throws Exception {
        fx(() -> {
            pane.tabBox().getSelectionModel().select(index);
            pane.tabBox().fireEvent(new ActionEvent(pane.tabBox(), pane.tabBox()));
            return null;
        });
    }

    private static void shownWith(BrowserDockPane pane, int tabs) throws Exception {
        fx(() -> { pane.setSession("s1"); pane.panelShown(); return null; });
        eventually("页签清单进了下拉框", () -> fx(() -> pane.tabBox().getItems().size()) == tabs);
    }

    private static boolean followOffered(BrowserDockPane pane) throws Exception {
        return fx(() -> pane.followButton().isVisible() && pane.followButton().isManaged());
    }

    private static final String IDLE = PanelTakeoverGateway.IDLE, USER_TAKEOVER = PanelTakeoverGateway.USER_TAKEOVER,
            PAUSED_LOGIN = PanelTakeoverGateway.PAUSED_LOGIN, UNCERTAIN_WRITE = PanelTakeoverGateway.UNCERTAIN_WRITE,
            PAUSED_OTHER = PanelTakeoverGateway.PAUSED_OTHER;
    private static final String[][] TWO_TABS = {{"T-A", "A页", "http://a/"}, {"T-B", "B页", "http://b/"}};
    private static final String[][] THREE_TABS = {{"T-A", "A页", "http://a/"}, {"T-B", "B页", "http://b/"}, {"T-C", "C页", "http://c/"}};

    // ==================== 看哪一页：手动查看 / 恢复跟随（P0-5） ====================

    /** 用户在下拉里选一个页签只是想看一眼：只改画面，模型的工具句柄一下都不碰；想跟回模型点「恢复跟随」 */
    @Test public void manualDropdownOnlyChangesThePictureAndNeverTheModelsHandle() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        manager.handle.bind("T-A");   // 模型的工具句柄绑在 A 页
        final AtomicInteger binds = new AtomicInteger();
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.tabBinder = (handle, target) -> { binds.incrementAndGet(); handle.bind(target); }; return null; });
        shownWith(pane, 2);
        eventually("跟随模式下画面就是模型句柄绑的那一页", () -> "T-A".equals(pane.displayTargetId()));
        assertEquals(BrowserDockPane.DisplayMode.FOLLOW_MODEL, fx(() -> pane.displayMode()));
        assertFalse("跟随时不出「恢复跟随」", followOffered(pane));

        pickDropdown(pane, 1);   // 用户选了 B 页
        assertEquals("模型工具的句柄没被改", "T-A", manager.handle.targetId());
        assertEquals("改绑句柄的调用一次都没有", 0, binds.get());
        assertEquals("T-B", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));
        assertEquals("镜像立刻按新目标解析", "T-B", fx(() -> pane.resolveMirrorTarget()));
        eventually("状态行写明在手动查看、模型还在原来的页签上", () -> status(pane).contains("正在手动查看：B页")
                && status(pane).contains("模型仍在原标签操作") && status(pane).contains("｜ 画面："));
        assertFalse("一上来就看别的页，不算模型切换了：" + status(pane), status(pane).contains("模型已切换到其它页"));
        assertTrue("「恢复跟随」出来了", followOffered(pane));

        // 模型换到了新开的一页（Chrome 的页签列表里也有了）
        manager.rows(THREE_TABS);
        manager.handle.bind("T-C");
        eventually("状态行提示模型切到了别的页", () -> status(pane).contains("模型已切换到其它页"));
        assertEquals("手动查看的画面不被拽走", "T-B", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));
        fx(() -> { pane.setSessionForDisplay("s1", "T-C"); return null; });   // 主窗口自动展开也不拽走
        assertEquals("T-B", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));
        eventually("下拉框还选着正在看的那一页", () -> "B页".equals(fx(() -> pane.tabBox().getValue().title)));

        click(pane, "恢复跟随");
        assertEquals(BrowserDockPane.DisplayMode.FOLLOW_MODEL, fx(() -> pane.displayMode()));
        eventually("画面立刻对齐模型正在操作的页签", () -> "T-C".equals(pane.displayTargetId()) && "T-C".equals(mirrors.lastSource().targetId()));
        eventually("状态行说了已恢复跟随", () -> status(pane).contains(BrowserDockPane.FOLLOW_RESUMED_TEXT));
        eventually("跟随时「恢复跟随」收起", () -> !followOffered(pane));
        assertEquals("模型的句柄自始至终没被面板碰过", "T-C", manager.handle.targetId());
        assertEquals(0, binds.get());
    }

    /**
     * 回退开关（browser.mirrorFollowModel=false）：2.4.40 的旧下拉逻辑。严格隔离（默认）下它也只改画面——把模型的句柄改绑到选中的页签上，
     * 等于让模型去操作一张不在它租约表里的页签；连同 browser.tabLeaseEnforced=false 一起关掉才回到旧的改绑
     */
    @Test public void withTheFollowSwitchOffTheOldDropdownLogicBindsTheModelsHandleAgain() throws Exception {
        PanelManager manager = new PanelManager(THREE_TABS);
        manager.config().mirrorFollowModel = false;
        manager.handle.bind("T-A");
        final AtomicInteger binds = new AtomicInteger();
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.tabBinder = (handle, target) -> { binds.incrementAndGet(); handle.bind(target); }; return null; });
        shownWith(pane, 3);
        pickDropdown(pane, 1);
        assertEquals("严格隔离（默认）：下拉只改画面，模型的工具句柄不被改绑", "T-A", manager.handle.targetId());
        assertEquals(0, binds.get());
        assertEquals("T-B", pane.displayTargetId());
        eventually("提示写明只改了画面", () -> status(pane).contains("已切到页签：B页") && status(pane).contains("仅查看画面；模型工具绑定不变"));
        manager.config().tabLeaseEnforced = false;   // 连同隔离回退开关一起关掉，才回到 2.4.40 的改绑
        pickDropdown(pane, 2);
        assertEquals("旧行为：模型的工具句柄被改绑到选中的页签", "T-C", manager.handle.targetId());
        assertEquals(1, binds.get());
        assertEquals("T-C", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.FOLLOW_MODEL, fx(() -> pane.displayMode()));
        eventually("旧的提示文案", () -> status(pane).contains("已切到页签：C页") && !status(pane).contains("手动查看"));
    }

    /** 跟随模式下没人碰面板，模型 switch_tab / 新开页签，画面自动跟过去 */
    /** 面板上用户亲手点的动作落在哪一页：跟随时是模型句柄绑的那一页（和以前一样）；手动查看看的是别的页签时，落在正在看的那一页上
     *  （一次性的临时句柄），模型的句柄不动 */
    @Test public void whileViewingAnotherTabThePanelsOwnActionsLandOnTheTabBeingViewed() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        manager.handle.bind("T-A");
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        shownWith(pane, 2);

        click(pane, "刷新");
        eventually(() -> "T-A".equals(manager.fake.refreshedOn));
        fx(() -> { ((javafx.scene.control.TextField) pane.lookup(".text-field")).setText("http://a/next"); return null; });
        click(pane, "打开");
        eventually(() -> "http://a/next".equals(manager.fake.openedUrl));
        assertEquals("跟随时：落在模型句柄绑的那一页", "T-A", manager.fake.lastHandleTarget);

        pickDropdown(pane, 1);   // 手动看 B 页，模型的句柄还在 A 页
        manager.fake.refreshedOn = "";
        click(pane, "刷新");
        eventually(() -> "T-B".equals(manager.fake.refreshedOn));
        fx(() -> { ((javafx.scene.control.TextField) pane.lookup(".text-field")).setText("http://b/next"); return null; });
        click(pane, "打开");
        eventually(() -> "http://b/next".equals(manager.fake.openedUrl));
        assertEquals("地址开在正在看的那一页", "T-B", manager.fake.lastHandleTarget);
        assertEquals("模型的句柄没被碰", "T-A", manager.handle.targetId());
    }

    @Test public void followModeTracksTheModelsTabWithoutAnyoneTouchingThePanel() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        manager.handle.bind("T-A");
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        shownWith(pane, 2);
        eventually(() -> "T-A".equals(pane.displayTargetId()) && "T-A".equals(mirrors.lastSource().targetId()));

        manager.handle.bind("T-B");   // 模型 switch_tab
        eventually("画面自动跟到 B 页", () -> "T-B".equals(pane.displayTargetId()) && "T-B".equals(mirrors.lastSource().targetId()));

        manager.rows(THREE_TABS);
        manager.handle.bind("T-C");   // 模型新开了一页：清单可能比句柄晚一步才列出来
        assertEquals("刚换过去、清单还没刷新：先按模型的目标来，不当成「已关闭」", "T-C", fx(() -> pane.resolveMirrorTarget()));
        eventually("跟上新页", () -> "T-C".equals(pane.displayTargetId()));
        Thread.sleep(600);
        assertEquals("T-C", fx(() -> pane.resolveMirrorTarget()));
        assertFalse("清单里有了就不误报已关闭：" + status(pane), status(pane).contains("已关闭或不存在"));
    }

    /** 跟着的那一页被关掉了（模型的句柄还指着它）：说明目标页签已关闭、给出「恢复跟随」，不拿列表里第一个页签冒充 */
    @Test public void aFollowedTabThatWasClosedIsNotReplacedByAnUnrelatedTab() throws Exception {
        PanelManager manager = new PanelManager(new String[][]{{"T-A", "A页", "http://a/"}, {"T-B", "B页", "http://b/"}, {"T-X", "模型那页", "http://x/"}});
        manager.handle.bind("T-X");
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        shownWith(pane, 3);
        eventually(() -> "T-X".equals(pane.displayTargetId()));

        manager.rows(TWO_TABS);   // 模型那一页被关掉了
        eventually("状态行说明目标页签已关闭、可以重新对齐", () -> status(pane).contains(BrowserDockPane.GONE_FOLLOWING_TEXT)
                && status(pane).contains("｜ 画面："));
        assertNull("解析不出可以显示的目标", fx(() -> pane.resolveMirrorTarget()));
        assertEquals("", mirrors.lastSource().targetId());
        assertEquals("画面目标不换成别的页", "T-X", pane.displayTargetId());
        assertTrue("「恢复跟随」出来了", followOffered(pane));

        manager.config().mirrorFallbackFirstTab = true;
        assertEquals("回退开关：找不到就拿列表第一个页签顶上（2.4.40 的旧行为）", "T-A", fx(() -> pane.resolveMirrorTarget()));
        manager.config().mirrorFallbackFirstTab = false;
        assertNull(fx(() -> pane.resolveMirrorTarget()));

        manager.handle.bind("T-B");   // 模型把句柄改到还在的那一页
        eventually("自动恢复跟随", () -> "T-B".equals(pane.displayTargetId()) && !status(pane).contains("已关闭或不存在"));
        eventually(() -> !followOffered(pane));
    }

    /** 手动查看的那一页被关掉了：同样说明、不跳页；换了会话回到跟随 */
    @Test public void aManuallyViewedTabThatWasClosedIsExplainedAndASessionChangeReturnsToFollowing() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        manager.handle.bind("T-A");
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        shownWith(pane, 2);
        eventually(() -> "T-A".equals(pane.displayTargetId()));
        pickDropdown(pane, 1);
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));

        manager.rows(new String[][]{{"T-A", "A页", "http://a/"}});
        eventually("状态行说明手动查看的页签已关闭", () -> status(pane).contains(BrowserDockPane.GONE_LOCKED_TEXT));
        assertNull(fx(() -> pane.resolveMirrorTarget()));
        assertEquals("不跳到 A 页", "T-B", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));

        fx(() -> { pane.setSession("s2"); return null; });   // 用户切到别的对话：手动查看随之清掉
        assertNull(pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.FOLLOW_MODEL, fx(() -> pane.displayMode()));
        eventually("提示收起", () -> !status(pane).contains("已关闭或不存在") && !followOffered(pane));
    }

    /** 自动展开给的页签只是画面的线索：这个会话自己的页签句柄绑到哪一页，画面最终跟那一页 */
    @Test public void anAutoShowHintIsOnlyAClueForThePictureAndTheSessionsOwnHandleWins() throws Exception {
        PanelManager manager = new PanelManager(THREE_TABS);
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        shownWith(pane, 3);
        assertEquals("没有句柄、没有线索：退回会话当前的页签", "T-A", fx(() -> pane.resolveMirrorTarget()));

        fx(() -> { pane.setSessionForDisplay("s1", "T-B"); return null; });
        assertEquals("T-B", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.FOLLOW_MODEL, fx(() -> pane.displayMode()));
        assertEquals("线索只是给画面用的：句柄没被绑", false, fx(() -> manager.handle.bound()));

        manager.handle.bind("T-C");   // 这个会话自己的句柄绑到了别的页：跟句柄走
        assertEquals("T-C", fx(() -> pane.resolveMirrorTarget()));
        assertEquals("T-C", pane.displayTargetId());
        fx(() -> { pane.setSessionForDisplay("s1", "T-A"); return null; });   // 主窗口又给了一条线索
        assertEquals("句柄绑着的那一页说了算（一条线索改不动它）", "T-C", fx(() -> pane.resolveMirrorTarget()));
    }

    @Test public void pickMirrorTargetDistinguishesNoTargetFromATargetThatIsGone() {
        List<String[]> list = Arrays.asList(new String[]{"T-A", "A", "u"}, new String[]{"T-2", "B", "u"});
        assertEquals("T-2", BrowserDockPane.pickMirrorTarget("T-2", true, list, false));
        assertEquals("T-2", BrowserDockPane.pickMirrorTarget(" T-2 ", true, list, true));
        assertNull("指定了、但那一页已经不在：不拿别的页冒充", BrowserDockPane.pickMirrorTarget("GONE", true, list, false));
        assertEquals("回退开关：拿列表第一个有效页", "T-A", BrowserDockPane.pickMirrorTarget("GONE", true, list, true));
        assertEquals("清单还不知道：按指定的来", "GONE", BrowserDockPane.pickMirrorTarget("GONE", true, null, false));
        assertEquals("没指定目标：列表第一个有效页", "T-A", BrowserDockPane.pickMirrorTarget("", false, list, false));
        assertEquals("没指定目标：开关无关", "T-A", BrowserDockPane.pickMirrorTarget(null, false, list, true));
        assertNull("没指定目标、清单还不知道", BrowserDockPane.pickMirrorTarget("", false, null, false));
        assertEquals("指定的是空白：等同没指定", "T-A", BrowserDockPane.pickMirrorTarget("  ", true, list, false));
        List<String[]> junk = Arrays.asList(new String[]{null, "x", "y"}, new String[0], new String[]{" ", "x", "y"}, null, new String[]{"T-OK", "z", "w"});
        assertEquals("T-OK", BrowserDockPane.pickMirrorTarget(null, false, junk, false));
        assertNull(BrowserDockPane.pickMirrorTarget("GONE", true, Collections.<String[]>emptyList(), false));
        assertNull(BrowserDockPane.pickMirrorTarget("", false, Collections.<String[]>emptyList(), true));
    }

    /** 手动看着别的页签时，模型（在另一页上）的光标不画在这张画面上；看的就是模型那一页时照画 */
    @Test public void theVirtualCursorIsNotDrawnWhileManuallyViewingAnotherTab() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        manager.handle.bind("T-A");
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = fx(() -> {
            BrowserDockPane p = new BrowserDockPane(() -> manager, () -> null, () -> 2, mirrors);
            p.setPrefSize(600, 400);
            new Scene(p, 600, 400);
            panes.add(p);
            return p;
        });
        shownWith(pane, 2);
        eventually("桥接订阅上了会话 hub", () -> fx(() -> pane.cursorBridge().isSubscribed()));
        eventually("模型的那一页：光标开着", () -> fx(() -> pane.agentCursorOverlay().isEnabled())
                && fx(() -> pane.agentCursorOverlay().view().isVisible()));
        eventually("解析到模型在 A 页", () -> "T-A".equals(pane.modelTargetForTest()));

        pickDropdown(pane, 1);
        eventually("手动看 B 页：模型（在 A 页）的光标不画在这张画面上", () -> !fx(() -> pane.agentCursorOverlay().isEnabled())
                && !fx(() -> pane.agentCursorOverlay().view().isVisible()));
        pickDropdown(pane, 0);   // 看的就是模型那一页
        eventually("看的是模型那一页：光标照画", () -> fx(() -> pane.agentCursorOverlay().isEnabled()));
    }

    // ==================== 接管 / 继续（P0-6） ====================

    /** 默认走内核原来的公开方法（基线：没有面板专用入口）：「接管」只置位一次，「继续」按真实状态说 */
    @Test public void takingOverGoesThroughOneChainOnlyAndResumeFollowsTheRealState() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        shownWith(pane, 2);

        click(pane, "接管");
        assertTrue("点击瞬间光标桥就闩上了（不等内核）", fx(() -> pane.cursorBridge().isTakeoverLatched()));
        eventually("管理器的接管入口被调到", () -> manager.count("管理器接管@") == 1);
        eventually("状态行说了正在接管", () -> status(pane).contains("你正在接管"));
        Thread.sleep(300);
        assertEquals("同一次点击只置位一次：会话上一次，没有光标桥那第二条链", 1, manager.fake.sessionPauses.get());
        assertEquals("在接管那条线程上（守护线程，不是界面线程）", Arrays.asList("minion-browser-takeover"), manager.fake.pauseThreads);
        assertTrue(manager.calls.get(manager.calls.size() - 1).endsWith(":true") || manager.count("管理器接管@minion-browser-takeover:true") == 1);

        click(pane, "继续");
        eventually("继续成功", () -> status(pane).contains(BrowserDockPane.RESUMED_TEXT));
        eventually("继续成功后光标闩锁释放", () -> !pane.cursorBridge().isTakeoverLatched());
        assertEquals("会话上的恢复入口被调到一次", 1, manager.fake.sessionResumes.get());
        assertEquals("新逻辑不再经过管理器那个只认「用户接管」的旧入口", 0, manager.count("管理器继续@"));

        manager.fake.resumeFails = true;   // 还停在登录页上
        click(pane, "接管");
        eventually(() -> manager.fake.sessionPauses.get() == 2);
        click(pane, "继续");
        eventually("内核拒绝：原因如实进状态行", () -> status(pane).contains("继续没有做成") && status(pane).contains("还在登录页上"));
        assertTrue("没继续成：光标照旧闩着", pane.cursorBridge().isTakeoverLatched());
        manager.fake.resumeFails = false;
        click(pane, "继续");
        eventually(() -> status(pane).contains(BrowserDockPane.RESUMED_TEXT));
        eventually(() -> !pane.cursorBridge().isTakeoverLatched());

        click(pane, "继续");   // 已经没在等谁了
        eventually("没在接管 / 暂停时点「继续」不是错误", () -> status(pane).contains(BrowserDockPane.IDLE_RESUME_TEXT));
        assertFalse(status(pane), status(pane).contains("继续没有做成"));

        manager.takeoversFail = true;
        click(pane, "接管");
        eventually("接管没做成：原因进状态行", () -> status(pane).contains("接管没有做成") && status(pane).contains("还没有打开任何页面"));
        eventually("接管没成：光标不再被拦", () -> !pane.cursorBridge().isTakeoverLatched());
    }

    /** 回退开关（browser.takeoverPanelUnifiedResume=false）：2.4.40 的面板按钮逻辑原样走——接管时光标桥和管理器各置位一次 */
    @Test public void withTheSwitchOffTheButtonsUseTheOldPanelLogic() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        manager.config().takeoverPanelUnifiedResume = false;
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        shownWith(pane, 2);

        click(pane, "接管");
        eventually("光标桥那条链（自己的守护线程）置位一次", () -> manager.fake.pauseThreads.contains("minion-browser-cursor-takeover"));
        eventually("管理器那条链（面板的后台线程）也置位一次", () -> manager.count("管理器接管@minion-browser-panel") == 1);
        assertEquals("旧行为：同一次点击置位两次", 2, manager.fake.sessionPauses.get());
        eventually("状态行说了正在接管", () -> status(pane).contains("你正在接管"));

        click(pane, "继续");
        eventually("旧的继续入口（管理器）", () -> manager.count("管理器继续@minion-browser-panel") == 1);
        eventually(() -> status(pane).contains(BrowserDockPane.RESUMED_TEXT));
    }

    private BrowserDockPane paneWithGateway(FakeGateway gateway, PanelManager manager) throws Exception {
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.takeoverGateway = gateway; return null; });
        shownWith(pane, 2);
        return pane;
    }

    @Test public void continuingWhenNothingIsWaitingIsNotAnError() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.current = view(IDLE, true);
        BrowserDockPane pane = paneWithGateway(gateway, manager);
        click(pane, "继续");
        eventually("没在等谁：直接说明，不报错", () -> status(pane).contains(BrowserDockPane.IDLE_RESUME_TEXT));
        assertEquals("内核有面板入口：让它自己收尾一次", Arrays.asList(""), gateway.resumes);
        assertFalse(status(pane), status(pane).contains("继续没有做成"));

        gateway.current = view(IDLE, false);
        click(pane, "继续");
        Thread.sleep(300);
        assertEquals("内核没有面板入口：不白调", Arrays.asList(""), gateway.resumes);
        eventually(() -> status(pane).contains(BrowserDockPane.IDLE_RESUME_TEXT));

        gateway.current = view(IDLE, true);
        gateway.answer = result(false, "当前没有「用户接管」，不能从面板上继续", IDLE);
        click(pane, "继续");
        eventually("内核还在按旧口径报「没有用户接管」：面板照样不当成错误", () -> status(pane).contains(BrowserDockPane.IDLE_RESUME_TEXT));
        assertEquals(Arrays.asList("", ""), gateway.resumes);
    }

    @Test public void aUserTakeoverIsResumedThroughTheGatewayAndTheCursorLatchIsReleased() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        BrowserDockPane pane = paneWithGateway(gateway, manager);

        click(pane, "接管");
        eventually("接管只经网关一次", () -> gateway.takeovers == 1);
        assertTrue(fx(() -> pane.cursorBridge().isTakeoverLatched()));
        eventually("状态行按内核给的状态说", () -> status(pane).contains("你正在接管"));
        assertEquals("管理器上没有第二条置位链", 0, manager.count("管理器接管@"));

        gateway.afterSuccess = view(IDLE, true);
        click(pane, "继续");
        eventually(() -> status(pane).contains(BrowserDockPane.RESUMED_TEXT));
        assertEquals(Arrays.asList(""), gateway.resumes);
        eventually(() -> !pane.cursorBridge().isTakeoverLatched());
        assertFalse("继续之后状态行不残留「正在接管」", status(pane).contains("你正在接管"));
    }

    /** 轮询到的等待状态：内核有面板入口、给了一句给面板用的话（带作用域的接管 / 登录 / 结果不确定）就用它；没有入口还是老的口径 */
    @Test public void theStatusLineShowsWhatTheKernelSaysAboutTheWaitOnlyWhenItHasThePanelApi() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        BrowserDockPane pane = paneWithGateway(gateway, manager);
        manager.latch = json("status", "waiting_user", "reason", "用户正在接管浏览器", "userTakeover", "true");

        gateway.current = viewWithLine(USER_TAKEOVER, "已暂停本会话页签的模型操作");
        fx(() -> { pane.setSession("s1"); return null; });   // 催一轮轮询
        eventually(() -> status(pane).contains("你正在接管：已暂停本会话页签的模型操作，做完点「继续」"));

        gateway.current = view(USER_TAKEOVER, false);   // 基线内核：没有给面板用的话
        fx(() -> { pane.setSession("s1"); return null; });
        eventually(() -> status(pane).contains(BrowserDockPane.TAKING_OVER));
        assertFalse(status(pane), status(pane).contains("已暂停本会话页签"));
    }

    @Test public void aRefusedResumeKeepsTheLatchAndSaysWhy() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.current = view(USER_TAKEOVER, true);
        gateway.answer = result(false, "还在登录页上（路径里有一段是 sso）：登录完成后再点「继续」", USER_TAKEOVER);
        BrowserDockPane pane = paneWithGateway(gateway, manager);
        fx(() -> { pane.cursorBridge().latchTakeover(); return null; });

        click(pane, "继续");
        eventually("内核拒绝：原因进状态行", () -> status(pane).contains("继续没有做成：还在登录页上"));
        assertEquals(Arrays.asList(""), gateway.resumes);
        assertTrue("没继续成：光标照旧闩着", pane.cursorBridge().isTakeoverLatched());
        assertFalse("不是要用户选一选的场面", fx(() -> pane.choiceBarBox().isVisible()));
    }

    /** 登录 / 验证码暂停：先直接恢复；内核要用户明确确认才放行时，出「已登录，继续」让人点 */
    @Test public void aLoginPauseLetsTheUserConfirmOnlyAfterTheKernelInsists() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.current = view(PAUSED_LOGIN, true);
        gateway.answer = result(false, "需要用户确认已经登录", PAUSED_LOGIN);
        BrowserDockPane pane = paneWithGateway(gateway, manager);

        click(pane, "继续");
        eventually("出了「已登录，继续」让人确认", () -> fx(() -> pane.choiceBarBox().isVisible()) && status(pane).contains(BrowserDockPane.LOGIN_ASK_TEXT));
        assertEquals("先直接试了一次", Arrays.asList(""), gateway.resumes);
        assertEquals("已登录，继续", fx(() -> pane.choicePrimaryButton().getText()));
        assertFalse("登录暂停只有两个选项", fx(() -> pane.choiceSecondaryButton().isVisible()));

        gateway.answer = result(true, "", IDLE);
        gateway.afterSuccess = view(IDLE, true);
        click(pane, "已登录，继续");
        eventually(() -> status(pane).contains("已确认登录：模型可以接着操作浏览器"));
        assertEquals(Arrays.asList("", "confirm_login"), gateway.resumes);
        eventually(() -> !fx(() -> pane.choiceBarBox().isVisible()));
    }

    /** 内核回「处理了」、页签却还停在登录暂停上（它要的就是用户明确确认）：照样让人点「已登录，继续」 */
    @Test public void aLoginPauseTheKernelClaimsToHandleButLeavesInPlaceStillAsksTheUser() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.current = view(PAUSED_LOGIN, true);
        gateway.answer = result(true, "需要用户明确确认已经登录", PAUSED_LOGIN);
        BrowserDockPane pane = paneWithGateway(gateway, manager);

        click(pane, "继续");
        eventually(() -> fx(() -> pane.choiceBarBox().isVisible()));
        assertEquals(Arrays.asList(""), gateway.resumes);
        gateway.answer = result(true, "", IDLE);
        gateway.afterSuccess = view(IDLE, true);
        click(pane, "已登录，继续");
        eventually(() -> status(pane).contains("已确认登录：模型可以接着操作浏览器"));
        assertEquals(Arrays.asList("", "confirm_login"), gateway.resumes);
    }

    @Test public void aLoginPauseThatTheKernelResumesDirectlyNeedsNoQuestion() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.current = view(PAUSED_LOGIN, true);
        gateway.answer = result(true, "", IDLE);
        gateway.afterSuccess = view(IDLE, true);
        BrowserDockPane pane = paneWithGateway(gateway, manager);

        click(pane, "继续");
        eventually(() -> status(pane).contains(BrowserDockPane.RESUMED_TEXT));
        assertEquals(Arrays.asList(""), gateway.resumes);
        assertFalse("内核直接放行：不用问", fx(() -> pane.choiceBarBox().isVisible()));
    }

    /** 结果不确定的动作：先让人核对选「已执行 / 未执行」，选了才按口径恢复；取消就什么都不动 */
    @Test public void anUncertainWriteMakesTheUserChooseBeforeAnythingIsCleared() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.current = view(UNCERTAIN_WRITE, true);
        BrowserDockPane pane = paneWithGateway(gateway, manager);

        click(pane, "继续");
        eventually("出了两项让人选", () -> fx(() -> pane.choiceBarBox().isVisible()) && status(pane).contains(BrowserDockPane.UNCERTAIN_ASK_TEXT));
        assertTrue("没选之前什么都不清、什么都不发", gateway.resumes.isEmpty());
        assertEquals("已执行（applied）", fx(() -> pane.choicePrimaryButton().getText()));
        assertEquals("未执行（not_applied）", fx(() -> pane.choiceSecondaryButton().getText()));
        assertTrue(fx(() -> pane.choiceSecondaryButton().isVisible()));

        gateway.answer = result(true, "", IDLE);
        gateway.afterSuccess = view(IDLE, true);
        click(pane, "未执行（not_applied）");
        eventually(() -> status(pane).contains("已记录你的核对（上一个动作未执行），模型可以接着操作浏览器"));
        assertEquals(Arrays.asList("not_applied"), gateway.resumes);
        eventually(() -> !fx(() -> pane.choiceBarBox().isVisible()));

        gateway.resumes.clear();
        gateway.current = view(UNCERTAIN_WRITE, true);
        click(pane, "继续");
        eventually(() -> fx(() -> pane.choiceBarBox().isVisible()));
        click(pane, "已执行（applied）");
        eventually(() -> status(pane).contains("已记录你的核对（上一个动作已执行），模型可以接着操作浏览器"));
        assertEquals(Arrays.asList("applied"), gateway.resumes);

        gateway.resumes.clear();
        gateway.current = view(UNCERTAIN_WRITE, true);
        click(pane, "继续");
        eventually(() -> fx(() -> pane.choiceBarBox().isVisible()));
        click(pane, "取消");
        eventually(() -> status(pane).contains(BrowserDockPane.CANCELLED_TEXT));
        assertTrue("取消：什么口径都不发", gateway.resumes.isEmpty());
        eventually(() -> !fx(() -> pane.choiceBarBox().isVisible()));
    }

    /** 结束了接管、页签上还留着暂停：不说「模型可以接着操作」，说清楚还在等什么 */
    @Test public void aResumeThatLeavesAPauseBehindDoesNotClaimTheModelCanContinue() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.current = view(USER_TAKEOVER, true);
        gateway.answer = result(true, "已结束接管", PAUSED_OTHER);
        gateway.afterSuccess = viewWithLine(PAUSED_OTHER, "需要登录（当前在登录页）");
        BrowserDockPane pane = paneWithGateway(gateway, manager);
        manager.latch = json("status", "waiting_user", "reason", "需要登录（当前在登录页）");   // 轮询也看得到还在等
        fx(() -> { pane.cursorBridge().latchTakeover(); return null; });

        click(pane, "继续");
        eventually(() -> status(pane).contains("已处理「继续」，但页面还在等待人工处理（需要人工处理的暂停）"));
        assertFalse(status(pane), status(pane).contains("模型可以接着操作"));
        eventually("接管标志已经不在了：光标闩锁照样放掉", () -> !pane.cursorBridge().isTakeoverLatched());
        eventually("状态行说的是还在等的那件事：" + status(pane), () -> status(pane).contains("等待用户：需要登录（当前在登录页）"));
    }

    @Test public void aTakeoverThatTheKernelRefusesRollsTheCursorLatchBack() throws Exception {
        PanelManager manager = new PanelManager(TWO_TABS);
        FakeGateway gateway = new FakeGateway();
        gateway.failTakeover = true;
        BrowserDockPane pane = paneWithGateway(gateway, manager);

        click(pane, "接管");
        eventually(() -> status(pane).contains("接管没有做成：还没有打开任何页面"));
        eventually(() -> !pane.cursorBridge().isTakeoverLatched());

        gateway.failTakeover = false;
        click(pane, "接管");
        eventually(() -> status(pane).contains("你正在接管"));
        assertEquals(2, gateway.takeovers);
        assertTrue(pane.cursorBridge().isTakeoverLatched());
    }

    // ==================== 「继续」怎么走、结果怎么说（纯函数） ====================

    private static String described(BrowserDockPane.ResumePlan plan) {
        return plan.state + "|" + plan.resolution + "|askFirst=" + plan.askFirst + "|confirm=" + plan.confirmAfterRefusal
                + "|call=" + plan.callKernel + "|" + plan.message;
    }

    @Test public void resumePlansFollowTheKernelsStateAndWhetherItHasThePanelApi() {
        String takeover = USER_TAKEOVER + "||askFirst=false|confirm=false|call=true|null";
        assertEquals(takeover, described(BrowserDockPane.planResume(view(USER_TAKEOVER, true))));
        assertEquals(takeover, described(BrowserDockPane.planResume(view(USER_TAKEOVER, false))));
        assertEquals(IDLE + "||askFirst=false|confirm=false|call=true|null", described(BrowserDockPane.planResume(view(IDLE, true))));
        assertEquals(IDLE + "||askFirst=false|confirm=false|call=false|" + BrowserDockPane.IDLE_RESUME_TEXT,
                described(BrowserDockPane.planResume(view(IDLE, false))));
        assertEquals("没有状态对象：按空闲、不白调", IDLE + "||askFirst=false|confirm=false|call=false|" + BrowserDockPane.IDLE_RESUME_TEXT,
                described(BrowserDockPane.planResume(null)));
        assertEquals(PAUSED_LOGIN + "||askFirst=false|confirm=true|call=true|null", described(BrowserDockPane.planResume(view(PAUSED_LOGIN, true))));
        assertEquals("结果不确定：先让人选", UNCERTAIN_WRITE + "||askFirst=true|confirm=false|call=true|null",
                described(BrowserDockPane.planResume(view(UNCERTAIN_WRITE, true))));
        assertEquals(PAUSED_OTHER + "||askFirst=false|confirm=false|call=true|null", described(BrowserDockPane.planResume(view(PAUSED_OTHER, true))));
        assertEquals("认不出的状态按「别的暂停」，不当成空闲", PAUSED_OTHER + "||askFirst=false|confirm=false|call=true|null",
                described(BrowserDockPane.planResume(view("SOMETHING_ELSE", true))));

        JsonObject login = view(PAUSED_LOGIN, false);
        login.addProperty("reason", "需要登录（验证码）");
        assertEquals("基线内核解除不了登录暂停：如实说明，不去乱碰",
                PAUSED_LOGIN + "||askFirst=false|confirm=false|call=false|还没能继续：登录 / 验证码暂停只能在对话里由模型按规矩 resume（当前浏览器内核没有给面板留解除它的入口）：需要登录（验证码）",
                described(BrowserDockPane.planResume(login)));
        assertFalse(BrowserDockPane.planResume(view(UNCERTAIN_WRITE, false)).callKernel);
        assertFalse(BrowserDockPane.planResume(view(PAUSED_OTHER, false)).callKernel);
    }

    @Test public void resumeMessagesFollowTheFinalStateNotTheAbsenceOfAnException() {
        BrowserDockPane.ResumePlan idle = BrowserDockPane.planResume(view(IDLE, true));
        BrowserDockPane.ResumePlan taken = BrowserDockPane.planResume(view(USER_TAKEOVER, true));
        BrowserDockPane.ResumePlan login = BrowserDockPane.planResume(view(PAUSED_LOGIN, true));
        BrowserDockPane.ResumePlan applied = new BrowserDockPane.ResumePlan(UNCERTAIN_WRITE, "applied", null, false, false, true);
        BrowserDockPane.ResumePlan notApplied = new BrowserDockPane.ResumePlan(UNCERTAIN_WRITE, "not_applied", null, false, false, true);
        BrowserDockPane.ResumePlan confirmed = new BrowserDockPane.ResumePlan(PAUSED_LOGIN, "confirm_login", null, false, false, true);

        assertEquals("本来就没在等谁：内核的「没有用户接管」不是错误", BrowserDockPane.IDLE_RESUME_TEXT,
                BrowserDockPane.resumeMessage(idle, result(false, "当前没有「用户接管」，不能从面板上继续", IDLE), ""));
        assertEquals(BrowserDockPane.IDLE_RESUME_TEXT, BrowserDockPane.resumeMessage(idle, result(true, "", IDLE), IDLE));
        assertEquals(BrowserDockPane.RESUMED_TEXT, BrowserDockPane.resumeMessage(taken, result(true, "", IDLE), IDLE));
        assertEquals("内核没说去哪了：按结果自己带的状态", BrowserDockPane.RESUMED_TEXT, BrowserDockPane.resumeMessage(taken, result(true, "", IDLE), ""));
        assertEquals("结束了接管、还留着暂停：不说能继续", "已处理「继续」，但页面还在等待人工处理（登录 / 验证码暂停）",
                BrowserDockPane.resumeMessage(taken, result(true, "", ""), PAUSED_LOGIN));
        assertEquals("带内核的话", "已处理「继续」，但页面还在等待人工处理（需要人工处理的暂停）：已结束接管",
                BrowserDockPane.resumeMessage(taken, result(true, "已结束接管", ""), PAUSED_OTHER));
        assertEquals("继续没有做成：还在登录页上（sso）：登录完成后再点「继续」",
                BrowserDockPane.resumeMessage(taken, result(false, "还在登录页上（sso）：登录完成后再点「继续」", USER_TAKEOVER), USER_TAKEOVER));
        assertEquals("内核没给原因：说还在等的是什么", "继续没有做成：登录 / 验证码暂停",
                BrowserDockPane.resumeMessage(login, result(false, "", ""), PAUSED_LOGIN));
        assertEquals("继续没有做成：内核没有应答", BrowserDockPane.resumeMessage(taken, null, ""));
        assertEquals("已记录你的核对（上一个动作已执行），模型可以接着操作浏览器",
                BrowserDockPane.resumeMessage(applied, result(true, "", IDLE), IDLE));
        assertEquals("已记录你的核对（上一个动作未执行），模型可以接着操作浏览器",
                BrowserDockPane.resumeMessage(notApplied, result(true, "", IDLE), IDLE));
        assertEquals("已确认登录：模型可以接着操作浏览器", BrowserDockPane.resumeMessage(confirmed, result(true, "", IDLE), IDLE));
        assertEquals("选了之后页签上还有别的暂停", "已处理「继续」，但页面还在等待人工处理（需要人工处理的暂停）",
                BrowserDockPane.resumeMessage(applied, result(true, "", ""), PAUSED_OTHER));
        assertEquals("继续没有做成：请到页面上确认", BrowserDockPane.resumeMessage(applied, result(false, "请到页面上确认", UNCERTAIN_WRITE), UNCERTAIN_WRITE));
    }

    @Test public void whetherTheKernelInsistsOnAConfirmedLoginIsReadFromItsAnswer() {
        assertFalse(BrowserDockPane.needsConfirm(null));
        assertFalse(BrowserDockPane.needsConfirm(result(true, "", IDLE)));
        assertTrue("没放行、还停在登录暂停上", BrowserDockPane.needsConfirm(result(false, "", PAUSED_LOGIN)));
        assertTrue("没放行、没说去哪了", BrowserDockPane.needsConfirm(result(false, "x", "")));
        JsonObject flagged = result(false, "x", PAUSED_OTHER);
        flagged.addProperty("needsConfirm", true);
        assertTrue("内核明说要确认", BrowserDockPane.needsConfirm(flagged));
        assertFalse("明确落到别的暂停上：不是在要登录确认", BrowserDockPane.needsConfirm(result(false, "x", PAUSED_OTHER)));
    }

    @Test public void theWaitingLineUsesTheKernelsOwnSentenceAndOnlyPromisesContinueWhenItCan() {
        assertEquals(IDLE, BrowserDockPane.stateOf(view(IDLE, true)));
        assertEquals(IDLE, BrowserDockPane.stateOf(null));
        assertEquals("认不出的状态不当成空闲", PAUSED_OTHER, BrowserDockPane.stateOf(view("WHATEVER", true)));
        assertNull(BrowserDockPane.waitingLine(null));
        assertNull(BrowserDockPane.waitingLine(view(IDLE, true)));
        assertEquals(BrowserDockPane.TAKING_OVER, BrowserDockPane.waitingLine(view(USER_TAKEOVER, true)));
        assertEquals("你正在接管：已暂停全浏览器模型操作，做完点「继续」", BrowserDockPane.waitingLine(viewWithLine(USER_TAKEOVER, "已暂停全浏览器模型操作")));
        assertEquals("等待用户：需要登录（验证码）——处理完点「继续」", BrowserDockPane.waitingLine(viewWithLine(PAUSED_LOGIN, "需要登录（验证码）")));
        JsonObject uncertain = view(UNCERTAIN_WRITE, true);
        uncertain.addProperty("reason", "动作结果不确定");
        assertEquals("等待用户：动作结果不确定——核对后点「继续」选择已执行 / 未执行", BrowserDockPane.waitingLine(uncertain));
        assertEquals("等待用户：需要人工处理的暂停（处理后点「继续」）", BrowserDockPane.waitingLine(view(PAUSED_OTHER, true)));
        JsonObject baseline = view(PAUSED_LOGIN, false);
        baseline.addProperty("reason", "需要登录");
        assertEquals("内核没有面板入口：只说在等什么，不让人白点「继续」", "等待用户：需要登录", BrowserDockPane.waitingLine(baseline));
        assertEquals("内核的话只取第一行", "等待用户：第一行——处理完点「继续」", BrowserDockPane.waitingLine(viewWithLine(PAUSED_LOGIN, "第一行\n第二行")));
    }
}
