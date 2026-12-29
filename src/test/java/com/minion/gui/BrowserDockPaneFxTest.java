package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActivity;
import com.minion.core.tools.browser.BrowserActivityFeed;
import com.minion.core.tools.browser.BrowserAudit;
import com.minion.core.tools.browser.BrowserHudModel;
import com.minion.core.tools.browser.BrowserMirror;
import com.minion.core.tools.browser.BrowserPick;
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
import javafx.scene.control.Button;
import javafx.scene.control.Tab;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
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

import static org.junit.Assert.*;

/**
 * 右侧工作区「浏览器」页（内网浏览器方案 BR13）的界面接线：JFXPanel 里搭起来，不开真窗口、不连 Chrome
 * （管理器是记录型的，镜像工厂把 Source / Listener 交给测试）。盯着的是：面板看不见就不建镜像、看得见才建、看不见就断；
 * 镜像问「看哪个页签」时按当前会话回答、换会话跟着换；镜像交来的帧进到画面里、状态进到状态行（连上时带 Chrome 版本）；
 * 会话在等人（登录 / 接管）时状态行说出来，按钮的结果不会被轮询顶掉；「接管」「继续」走管理器而且在后台线程上调；
 * 打开 / 后退 / 前进 / 刷新 / 截图是用户亲手点的（经 asUser），没有打开着的页面时只说一声；底部显示审计里最后几条操作记录；
 * 页签下拉里用户挑一个只改画面看哪一页（默认不动模型的句柄，进入手动查看；browser.mirrorFollowModel=false 才回到旧的改绑），
 * 程序自己改选中项不算；「接管」「继续」按内核真实的状态分流，在后台线程上调。
 */
public class BrowserDockPaneFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        try { return f.get(30, TimeUnit.SECONDS); }
        catch (TimeoutException fxThreadBusy) {
            // 界面线程 30 秒都没空：把它的栈打出来，看得见它卡在哪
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

    private static byte[] jpeg(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < width; x++) for (int y = 0; y < height; y++) image.setRGB(x, y, 0x3366CC);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpeg", out);
        return out.toByteArray();
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    /**
     * 记录型的管理器：接管 / 继续 / 目标页签 / 闩锁状态都记一笔，不碰任何浏览器；session() 给一个只会报页签清单、记住按钮动作的假会话。
     * 接管 / 恢复的状态记在那个假会话上（面板的新逻辑直接问会话；管理器的两个入口最后也是落到会话上，和真管理器一样）。
     */
    private static final class RecordingManager extends BrowserManager {
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        final BrowserTabHandle handle = new BrowserTabHandle();
        final BrowserSession fake;
        /** 继续「做成」还是报错 */
        volatile boolean continueFails;
        /** 镜像面板上一次查到的 Chrome 版本（null = 没查到过） */
        volatile String version;
        /** 这个会话的闩锁状态；null = 没在等谁 */
        volatile JsonObject latch;
        /** 有没有打开着的页面（后退 / 前进 / 刷新 / 截图要先有） */
        volatile boolean pageOpen = true;
        /** minion 有没有把这个 Chrome 的窗口放到自己后面；面板说「被挡住就不出画面」时会要管理器把它放回前面 */
        volatile boolean placedBehindWindow;
        final java.util.concurrent.atomic.AtomicInteger reveals = new java.util.concurrent.atomic.AtomicInteger();
        /** 会话上被置位「用户接管」几次（同一次点击该是 1 次） */
        final java.util.concurrent.atomic.AtomicInteger sessionPauses = new java.util.concurrent.atomic.AtomicInteger();

        RecordingManager(String[][] tabRows) {
            super(new BrowserConfig());
            // 一个只会报页签清单、记住按钮动作的假会话。它身上会建连接的入口全部盖掉：真会话的 withHandle 在句柄没绑页签时会去
            // ensureConnected()，空路径 + 非附着模式 = 用本机真 Chrome 起一个有界面的实例（2026-12-16 出过一次这样的事故）。
            // 启动器再指到一个不存在的路径上兜底：就算哪条路漏了，也起不来真进程、不会往任何地方写 profile
            String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
            fake = new BrowserSession(new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
                /** 内核在「用户接管」里（基线内核的样子：状态只在会话上） */
                volatile boolean takenOver;
                @Override public List<String[]> tabSummaries() { return Arrays.asList(tabRows); }
                @Override public synchronized String currentTabId() { return pageOpen ? "T-1" : ""; }
                @Override public synchronized <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException { return call.run(); }
                @Override public synchronized String screenshot(String path, boolean fullPage) { calls.add("截图"); return "已截图: " + path; }
                @Override public synchronized <T> T asUser(java.util.concurrent.Callable<T> action) throws IOException {
                    calls.add("用户亲手@");
                    try { return action.call(); }
                    catch (Exception problem) { throw new IOException(problem); }
                }
                @Override public synchronized String back() { calls.add("后退"); return "已后退"; }
                @Override public synchronized String forward() { calls.add("前进"); return "已前进"; }
                @Override public synchronized String refresh() { calls.add("刷新"); return "已刷新"; }
                @Override public synchronized String open(String url) { calls.add("打开"); return "已打开: " + url; }
                @Override public synchronized JsonObject pauseForUserTakeover() {
                    sessionPauses.incrementAndGet();
                    takenOver = true;
                    return latchState();
                }
                @Override public synchronized JsonObject resumeFromUserTakeover() throws IOException {
                    calls.add("继续@" + Thread.currentThread().getName());
                    if (continueFails) throw new IOException("还在登录页上（路径里有一段是 sso）：登录完成后再点「继续」");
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
            };
            bindTabHandle("s1", handle);
        }

        /** 让内核进入「用户接管」（等价于有人在会话上点过接管） */
        void takeOverOnSession() throws IOException { fake.pauseForUserTakeover(); }

        @Override public BrowserSession session() { return fake; }
        @Override public BrowserSession existingSession() { return fake; }
        @Override public String browserEndpointIfRunning() { return null; }   // Chrome 没起来：镜像只报「未启动」
        @Override public boolean revealPlacedWindow() { reveals.incrementAndGet(); return placedBehindWindow; }
        @Override public String mirrorVersion() { return version; }
        @Override public String mirrorTargetId(String sessionId) { calls.add("目标:" + sessionId); return "T-" + sessionId; }
        @Override public BrowserTabHandle tabHandle(String sessionId) { return "s1".equals(sessionId) ? handle : null; }
        @Override public JsonObject latchState(String sessionId) {
            calls.add("闩锁");
            return latch == null ? json("status", "ready") : latch.deepCopy();
        }
        @Override public JsonObject pauseForUserTakeover(String sessionId) throws IOException {
            calls.add("接管@" + sessionId + "@" + Thread.currentThread().getName());
            return fake.pauseForUserTakeover();   // 真管理器最后也是落到会话上置位
        }
        @Override public JsonObject resumeFromUserTakeover(String sessionId) throws IOException {
            calls.add("继续@" + Thread.currentThread().getName());
            return fake.resumeFromUserTakeover();
        }
    }

    private static final class RecordingMirrors implements BrowserDockPane.Mirrors {
        final List<BrowserMirror.Source> sources = Collections.synchronizedList(new ArrayList<BrowserMirror.Source>());
        final List<BrowserMirror.Listener> listeners = Collections.synchronizedList(new ArrayList<BrowserMirror.Listener>());
        final List<BrowserMirror> made = Collections.synchronizedList(new ArrayList<BrowserMirror>());
        final List<Integer> frameLimits = Collections.synchronizedList(new ArrayList<Integer>());
        @Override public BrowserMirror create(BrowserMirror.Source source, BrowserMirror.Listener listener, int maxFps) {
            sources.add(source); listeners.add(listener); frameLimits.add(maxFps);
            BrowserMirror mirror = new BrowserMirror(source, listener, maxFps);
            made.add(mirror);
            return mirror;
        }
        BrowserMirror.Source lastSource() { return sources.isEmpty() ? null : sources.get(sources.size() - 1); }
        BrowserMirror.Listener lastListener() { return listeners.isEmpty() ? null : listeners.get(listeners.size() - 1); }
    }

    private final List<BrowserDockPane> panes = new ArrayList<BrowserDockPane>();

    @After public void closePanes() { for (BrowserDockPane pane : panes) pane.close(); }

    private BrowserDockPane pane(RecordingManager manager, RecordingMirrors mirrors) throws Exception {
        return pane((BrowserManager) manager, mirrors);
    }

    private BrowserDockPane pane(BrowserManager manager, RecordingMirrors mirrors) throws Exception {
        return fx(() -> {
            BrowserDockPane pane = new BrowserDockPane(() -> manager, () -> null, () -> 2, mirrors);
            pane.setPrefSize(600, 400);
            panes.add(pane);
            return pane;
        });
    }

    /** 同上，另外把「用户输入交给镜像」换成记下来（镜像自己没连上，真交给它是不会要的） */
    private BrowserDockPane pane(RecordingManager manager, RecordingMirrors mirrors, final List<JsonObject> sent) throws Exception {
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.inputSink = (mirror, input) -> { sent.add(input); return true; }; return null; });
        return pane;
    }

    /** 有没有一笔这样的调用，是在面板的后台线程（minion-browser-panel）上调的 */
    private static boolean calledOnPanelThread(RecordingManager manager, String prefix) {
        return calledOnThread(manager, prefix, "minion-browser-panel");
    }

    /** 面板默认把「接管 / 继续」的内核调用放在这一条线程上：不排在会等会话锁的状态轮询后面 */
    private static boolean calledOnTakeoverThread(RecordingManager manager, String prefix) {
        return calledOnThread(manager, prefix, "minion-browser-takeover");
    }

    private static boolean calledOnThread(RecordingManager manager, String prefix, String thread) {
        synchronized (manager.calls) {
            for (String call : manager.calls) if (call.startsWith(prefix) && call.endsWith("@" + thread)) return true;
        }
        return false;
    }

    /** 在工具条里（可能嵌在几层容器里）找文字对得上的按钮并点掉。找和点都在同一次跳转里，不在界面线程上再等界面线程 */
    private static boolean fireButton(Parent parent, String text) {
        for (Node node : parent.getChildrenUnmodifiable()) {
            if (node instanceof Button && text.equals(((Button) node).getText())) { ((Button) node).fire(); return true; }
            if (node instanceof Parent && fireButton((Parent) node, text)) return true;
        }
        return false;
    }

    private static void click(BrowserDockPane pane, String text) throws Exception {
        Boolean found = fx(() -> fireButton((Parent) pane.getTop(), text));
        assertTrue("工具条上没有按钮「" + text + "」", found);
    }

    private static String status(BrowserDockPane pane) throws Exception { return fx(() -> pane.statusLabel().getText()); }

    private static String logText(BrowserDockPane pane) throws Exception { return fx(() -> pane.logBox().getText()); }

    /** 面板看不见就不建镜像；看得见才建；再看不见就断 */
    @Test public void theMirrorOnlyRunsWhileThePaneIsVisible() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        assertTrue("看不见：不建镜像", mirrors.made.isEmpty());
        assertFalse(pane.mirroring());

        pane.panelShown();
        assertEquals(1, mirrors.made.size());
        assertTrue(pane.shown());
        eventually("镜像跑起来", () -> pane.mirroring());

        pane.panelHidden();
        assertFalse(pane.shown());
        eventually("看不见：镜像停下", () -> !pane.mirroring());

        pane.panelShown();
        eventually("再看得见：重新开始", () -> pane.mirroring());
    }

    /** 镜像问「看哪个页签」时按当前会话回答；换了会话跟着换；Chrome 没起来时它拿到的是空端点（面板不会去启动 Chrome）；帧率上限照配置传下去 */
    @Test public void theMirrorIsToldWhichTabOfWhichSession() throws Exception {
        RecordingManager manager = new RecordingManager(new String[][]{{"T-s1", "s1页", "http://s1/"}, {"T-s2", "s2页", "http://s2/"}});
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        BrowserMirror.Source source = mirrors.lastSource();
        assertNotNull(source);
        assertEquals("T-s1", source.targetId());
        assertNull("Chrome 没起来：空端点", source.browserEndpoint());
        assertTrue("实时画面出厂开着", source.screencastEnabled());
        assertEquals("帧率上限（browser.screencast.fps）跟着建镜像传下去", Collections.singletonList(2), mirrors.frameLimits);
        pane.setSession("s2");
        assertEquals("T-s2", source.targetId());
        assertTrue("镜像问过两个会话的目标页签", manager.calls.contains("目标:s1") && manager.calls.contains("目标:s2"));
    }

    /** 镜像交来的一帧进到画面里（后台解码，界面线程上贴图）；面板看不见了画面就清掉 */
    @Test public void aFrameFromTheMirrorEndsUpInTheImageView() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        mirrors.lastListener().frame(jpeg(12, 8), 0, 0, 800, 600);
        eventually("画面贴上去了", () -> fx(() -> pane.view().getImage()) != null);
        Image image = fx(() -> pane.view().getImage());
        assertEquals(12, (int) image.getWidth());
        assertEquals(8, (int) image.getHeight());
        pane.panelHidden();
        assertNull(fx(() -> pane.view().getImage()));
    }

    /** 镜像的状态进到状态行，连上时带上 Chrome 版本；镜像说「换到别的页签」时下拉框跟着选（程序改的，不算用户挑的） */
    @Test public void statusAndTargetFromTheMirrorReachTheToolbar() throws Exception {
        RecordingManager manager = new RecordingManager(new String[][]{
                {"T-A", "A", "http://a/"}, {"T-B", "B", "http://b/"}});
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        eventually("页签清单进了下拉框", () -> fx(() -> pane.tabBox().getItems().size()) == 2);
        eventually("镜像自己报了未启动", () -> status(pane).contains("未启动"));   // 先让镜像线程那一报落地，再从监听者这一侧灌状态
        manager.version = "109.0.5414.120";
        mirrors.lastListener().status("已连接", false);
        eventually("没连上就不带版本", () -> "已连接".equals(status(pane)));
        mirrors.lastListener().status("已连接", true);
        eventually("连上时带版本", () -> "Chrome 109.0.5414.120 · 已连接".equals(status(pane)));
        mirrors.lastListener().target("T-B");
        eventually("下拉框选中镜像正在看的页签", () -> fx(() -> pane.tabBox().getValue()) != null
                && "T-B".equals(fx(() -> pane.tabBox().getValue()).targetId));
        assertEquals("程序改选中项不绑句柄", "", manager.handle.targetId());
    }

    /** 镜像报来的连接状态一报就上状态行（不等 3 秒一轮的轮询顺手刷）；没连上时就算查到过版本号也不带版本 */
    @Test public void aStatusReportFromTheMirrorReachesTheLineAtOnce() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        eventually("镜像自己报了未启动", () -> status(pane).contains("未启动"));
        fx(() -> { pane.pausePolling(); return null; });   // 轮询停掉：后面状态行再变，只可能是镜像那一报带来的
        manager.version = "109.0.5414.120";
        mirrors.lastListener().status("已连接", true);
        fx(() -> null);   // 镜像那一报排进界面线程的重画排在前头：等界面线程把排着的做完再看
        assertEquals("连上的那一报立刻上状态行，带版本", "Chrome 109.0.5414.120 · 已连接", status(pane));
        mirrors.lastListener().status("未启动", false);
        fx(() -> null);
        assertEquals("没连上就不带版本", "未启动", status(pane));
    }

    /** 会话在等人（停在登录页上 / 用户在接管）：状态行轮询出来说清楚；不等了就回到镜像的连接状态 */
    @Test public void theStatusLineSaysWhenTheSessionIsWaitingForSomeone() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        // 镜像线程自己那一报先让它报完（它报的是「未启动」的长句子），再从监听者这一侧灌状态——不然两边谁后到看时序
        eventually("镜像自己报了未启动", () -> status(pane).contains("未启动"));
        manager.version = "109.0.5414.120";
        mirrors.lastListener().status("已连接", true);
        eventually("连上时带版本", () -> "Chrome 109.0.5414.120 · 已连接".equals(status(pane)));

        manager.latch = json("status", "waiting_user", "reason", "需要登录（更多说明）\n第二行不进状态行");
        eventually("等登录", () -> status(pane).startsWith("等待用户：需要登录（更多说明）") && status(pane).contains("｜ 画面："));
        JsonObject taking = json("status", "waiting_user", "reason", "需要登录（更多说明）");
        taking.addProperty("userTakeover", true);
        manager.latch = taking;
        eventually("用户在接管", () -> status(pane).startsWith("你正在接管：模型的浏览器动作已暂停，做完点「继续」") && status(pane).contains("｜ 画面："));

        manager.latch = null;
        eventually("不等了：回到镜像的连接状态", () -> "Chrome 109.0.5414.120 · 已连接".equals(status(pane)));
        assertTrue("轮询拿的是这个会话的闩锁状态", manager.calls.contains("闩锁"));
    }

    /** 按钮的报错不会被轮询顶掉：之后又轮询了一轮（操作记录刷出来了），状态行还是那句报错 */
    @Test public void aMessageFromAButtonStaysWhileThePollingKeepsRunning() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        manager.continueFails = true;
        manager.takeOverOnSession();   // 内核在「用户接管」里、页面还停在登录页上
        manager.latch = json("status", "waiting_user", "reason", "需要登录");
        click(pane, "继续");
        eventually("报错进了状态行", () -> status(pane).contains("继续没有做成") && status(pane).contains("还在登录页上"));

        BrowserAudit audit = new BrowserAudit(tmp.getRoot().toPath().resolve("audit.jsonl"));
        manager.bindAudit(audit);
        pane.setSession("s1");   // 审计还没有文件：底部是一句「还没有操作记录」
        eventually("审计还是空的", () -> BrowserDockPane.NO_LOG.equals(logText(pane)));
        JsonObject args = new JsonObject(); args.addProperty("action", "click"); args.addProperty("ref", "after-error");
        assertTrue(audit.record("", "http://127.0.0.1:1/", "Browser", args, true));
        pane.setSession("s1");   // 同一个会话再设一次：只催一轮轮询
        eventually("这一轮轮询跑完了", () -> logText(pane).contains("ref=after-error"));
        String shown = status(pane);
        assertTrue(shown, shown.contains("继续没有做成") && shown.contains("还在登录页上"));
    }

    /**
     * 用户在下拉框里挑了一个页签。默认（browser.mirrorFollowModel=true，浏览器对标 P0-5）：只改画面看哪一页、进入手动查看，
     * 模型的工具句柄一下都不碰——2.4.40 是有句柄就把它改绑到选中的页签上（用户只想看一眼别的页，模型的下一条动作却落到那一页上）。
     * 回退开关关掉才回到旧的改绑（旧行为已知的风险，只留作回退）。
     */
    @Test public void choosingATabOnlyChangesThePictureByDefaultAndBindsTheSessionsHandleOnlyWithTheFollowSwitchOff() throws Exception {
        RecordingManager manager = new RecordingManager(new String[][]{
                {"T-A", "A", "http://a/"}, {"T-B", "B", "http://b/"}});
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        eventually("页签清单进了下拉框", () -> fx(() -> pane.tabBox().getItems().size()) == 2);
        // 用户在下拉框里挑一个：选中项变了、下拉框发出动作事件（只靠程序改选中项不算用户挑的）
        fx(() -> { pane.tabBox().getSelectionModel().select(1); pane.tabBox().fireEvent(new ActionEvent(pane.tabBox(), pane.tabBox())); return null; });
        assertEquals("默认：模型的工具句柄没被改（本来就没绑过页签，现在也没绑）", "", manager.handle.targetId());
        assertEquals("只改了画面看哪一页", "T-B", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));

        manager.config().mirrorFollowModel = false;   // 回退开关：2.4.40 的旧下拉逻辑
        fx(() -> { pane.tabBox().getSelectionModel().select(0); pane.tabBox().fireEvent(new ActionEvent(pane.tabBox(), pane.tabBox())); return null; });
        assertEquals("严格隔离（默认）：下拉只改画面，句柄一下都不碰", "", manager.handle.targetId());
        assertEquals("T-A", pane.displayTargetId());
        manager.config().tabLeaseEnforced = false;   // 连同隔离回退开关一起关掉，才回到 2.4.40 的改绑
        fx(() -> { pane.tabBox().getSelectionModel().select(0); pane.tabBox().fireEvent(new ActionEvent(pane.tabBox(), pane.tabBox())); return null; });
        assertEquals("旧行为：这个会话的句柄被绑到选中的页签", "T-A", manager.handle.targetId());
    }

    /**
     * 「接管」「继续」（默认，浏览器对标 P0-6）：按当前会话走管理器的接管入口，只置位一次；继续按内核真实的状态来——
     * 都在后台线程上调（不占界面线程），结果或报错进状态行。
     */
    /**
     * 回退开关（browser.mirrorFollowModel=false）下没有模型句柄的会话：2.4.40 的「显示覆盖」逻辑原样回来——下拉选的页签直接是画面
     * 看的那一页（一直压着，直到换会话），提示文案也是旧的；覆盖指向的页签被关掉了，按 browser.mirrorFallbackFirstTab 决定
     * 是拿列表第一个顶上（旧行为）还是说明原因。
     */
    @Test public void withTheFollowSwitchOffAndNoModelHandleTheOldDisplayOverrideLogicIsBack() throws Exception {
        FamilyBrowserManager manager = new FamilyBrowserManager(new String[][]{
                {"T-YQ", "云擎", "http://yq.bigdata.h/"}, {"T-other", "其它页", "http://other/"}});
        manager.config().mirrorFollowModel = false;
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.setSession("s-main"); pane.panelShown(); return null; });
        eventually("页签清单进了下拉框", () -> fx(() -> pane.tabBox().getItems().size()) == 2);

        pickDropdown(pane, 0);
        assertEquals("T-YQ", pane.displayTargetId());
        assertEquals("没有模型句柄也不用改任何句柄", null, manager.tabHandle("s-main"));
        assertEquals("T-YQ", fx(() -> pane.resolveMirrorTarget()));
        eventually("旧的提示文案", () -> status(pane).contains("已切到页签：云擎") && status(pane).contains("仅查看画面；模型工具绑定不变"));
        assertEquals("回退模式下没有「手动查看」", BrowserDockPane.DisplayMode.FOLLOW_MODEL, fx(() -> pane.displayMode()));

        // 覆盖指向的页签被关掉了：默认说明原因、不冒充；另一个开关才拿列表第一个顶上（2.4.39 / 2.4.40 的兜底）
        fx(() -> { pane.setSessionForDisplay("s-main", "T-GONE"); return null; });
        eventually("T-GONE", () -> pane.resolveMirrorTarget() == null);
        assertTrue(status(pane), status(pane).contains(BrowserDockPane.GONE_FOLLOWING_TEXT));
        manager.config().mirrorFallbackFirstTab = true;
        assertEquals("T-YQ", pane.resolveMirrorTarget());
        assertEquals("覆盖本身还在（旧行为：一直压着，直到换会话）", "T-GONE", pane.displayTargetId());
    }

    @Test public void takeOverAndContinueGoThroughTheKernelOffTheFxThread() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();

        click(pane, "接管");
        eventually("接管到了管理器的会话入口（按会话、在接管的守护线程上）", () -> calledOnTakeoverThread(manager, "接管@s1@"));
        eventually("状态行说了正在接管", () -> status(pane).contains("你正在接管"));
        Thread.sleep(300);
        assertEquals("同一次点击只置位一次（2.4.40 是光标桥和管理器各一次）", 1, manager.sessionPauses.get());

        click(pane, "继续");
        eventually("继续到了会话，而且在后台线程上", () -> calledOnTakeoverThread(manager, "继续@"));
        eventually("状态行说了已继续", () -> status(pane).contains("已继续"));
        assertFalse(status(pane), status(pane).contains("你正在接管"));

        click(pane, "继续");   // 已经没在接管 / 暂停里了
        eventually("没在等谁的时候点「继续」不是错误", () -> status(pane).contains(BrowserDockPane.IDLE_RESUME_TEXT));
        assertFalse(status(pane), status(pane).contains("继续没有做成"));

        manager.continueFails = true;
        click(pane, "接管");   // 内核又进入「用户接管」，页面还停在登录页上
        eventually("内核又进入了「用户接管」", () -> manager.sessionPauses.get() == 2);
        click(pane, "继续");
        eventually("内核拒绝的原因进了状态行", () -> status(pane).contains("继续没有做成") && status(pane).contains("还在登录页上"));
    }

    /** 回退开关（browser.takeoverPanelUnifiedResume=false）：2.4.40 的面板按钮逻辑原样走——两个入口都在面板的后台线程上 */
    @Test public void withTheSwitchOffTakeOverAndContinueUseTheOldPanelLogic() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        manager.config().takeoverPanelUnifiedResume = false;
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();

        click(pane, "接管");
        eventually("接管到了管理器（按会话、在面板的后台线程上）", () -> manager.calls.contains("接管@s1@minion-browser-panel"));
        eventually("状态行说了正在接管", () -> status(pane).contains("你正在接管"));

        click(pane, "继续");
        eventually("继续到了管理器，而且在面板的后台线程上", () -> calledOnPanelThread(manager, "继续@"));
        eventually("状态行说了已继续", () -> status(pane).contains("已继续"));
    }

    /** 打开 / 前进 / 后退 / 刷新 是用户亲手点的：经 asUser 调会话（用户接管期间也照做），结果进状态行；地址栏里的地址原样交给 open */
    @Test public void theNavigationButtonsAreTheUsersOwnActions() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        click(pane, "前进");
        eventually("前进的结果进状态行", () -> status(pane).startsWith("前进：已前进"));
        assertTrue("经 asUser 调的", manager.calls.contains("前进") && manager.calls.contains("用户亲手@"));
        click(pane, "后退");
        eventually("后退的结果进状态行", () -> status(pane).startsWith("后退：已后退"));
        assertTrue(manager.calls.contains("后退"));
        click(pane, "刷新");
        eventually("刷新的结果进状态行", () -> status(pane).startsWith("刷新：已刷新"));
        assertTrue(manager.calls.contains("刷新"));

        fx(() -> { ((TextField) pane.lookup(".text-field")).setText("http://127.0.0.1:8080/oa/list"); return null; });
        click(pane, "打开");
        eventually("打开的结果进状态行", () -> status(pane).startsWith("打开：已打开: http://127.0.0.1:8080/oa/list"));
        assertTrue(manager.calls.contains("打开"));
    }

    /** 「截图」：经 asUser、在这个会话绑的页签上截，存到工作区的 browser-downloads 下，结果进状态行 */
    @Test public void theScreenshotButtonSavesUnderTheWorkspace() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final Workspace workspace = new Workspace(tmp.newFolder("ws").toString());
        BrowserDockPane pane = fx(() -> {
            BrowserDockPane p = new BrowserDockPane(() -> manager, () -> workspace, () -> 2, mirrors);
            panes.add(p);
            return p;
        });
        pane.setSession("s1");
        click(pane, "截图");
        eventually("截图的结果进状态行", () -> status(pane).startsWith("截图：已截图: "));
        assertTrue(status(pane), status(pane).contains("browser-downloads"));
        assertTrue(manager.calls.contains("截图") && manager.calls.contains("用户亲手@"));
    }

    /** 没有打开着的页面（Chrome 都还没起来）：前进 / 刷新 / 截图只说一声，不去碰会话——面板不能把浏览器拉起来 */
    @Test public void withoutAnOpenPageTheHistoryButtonsJustSaySo() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        manager.pageOpen = false;
        click(pane, "前进");
        eventually("前进说还没有页面", () -> status(pane).startsWith("前进：还没有打开任何页面（先在地址栏里打开一个）"));
        click(pane, "刷新");
        eventually("刷新说还没有页面", () -> status(pane).startsWith("刷新：还没有打开任何页面（先在地址栏里打开一个）"));
        click(pane, "截图");
        eventually("截图说还没有页面", () -> status(pane).startsWith("截图：还没有打开任何页面"));
        assertTrue("一次都没调到会话上", !manager.calls.contains("前进") && !manager.calls.contains("刷新") && !manager.calls.contains("用户亲手@"));
        // 「打开」不受这一条限制：没有页面正是要打开一个
        fx(() -> { ((TextField) pane.lookup(".text-field")).setText("http://127.0.0.1:8080/oa/list"); return null; });
        click(pane, "打开");
        eventually("打开照做", () -> status(pane).startsWith("打开：已打开: http://127.0.0.1:8080/oa/list"));
        assertTrue(manager.calls.contains("打开") && manager.calls.contains("用户亲手@"));
    }

    /** 底部的操作记录：审计里最后 20 条（已经是脱敏摘要），压成一行一条 */
    @Test public void theBottomShowsTheLastFewAuditLines() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        BrowserAudit audit = new BrowserAudit(tmp.getRoot().toPath().resolve("audit.jsonl"));
        manager.bindAudit(audit);
        for (int i = 1; i <= 23; i++) {
            JsonObject args = new JsonObject(); args.addProperty("action", i == 22 ? "click" : "open"); args.addProperty("ref", i < 10 ? "s0" + i : "s" + i);
            assertTrue(audit.record("sess-1", "http://127.0.0.1:8080/oa/list", "Browser", args, i != 22));
        }
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        assertEquals("看不见：不读审计", "", logText(pane));
        pane.panelShown();
        eventually("最后几条进了底部", () -> logText(pane).contains("ref=s23"));
        String text = logText(pane);
        assertEquals("只留最后 20 条", 20, text.split("\n").length);
        assertTrue(text, text.contains("Browser open") && text.contains("Browser click") && text.contains("失败"));
        assertTrue("第 4 条起", text.contains("ref=s04"));
        assertFalse("前 3 条不在", text.contains("ref=s03") || text.contains("ref=s02") || text.contains("ref=s01"));
        // 一条压成一行：时间 工具 动作 结果 参数
        assertTrue(text, text.matches("(?s).*\\d\\d:\\d\\d:\\d\\d  Browser open  action=open  ref=s23.*"));
    }

    /** 浏览器插件没配置（拿不到管理器）：面板照样能用，只是说一声 */
    @Test public void withoutAPluginThePaneJustSaysSo() throws Exception {
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = fx(() -> {
            BrowserDockPane p = new BrowserDockPane(() -> null, () -> null, () -> 2, mirrors);
            panes.add(p);
            return p;
        });
        pane.setSession("s1");
        pane.panelShown();
        assertEquals("", mirrors.lastSource().targetId());
        assertNull(mirrors.lastSource().browserEndpoint());
        click(pane, "后退");
        eventually("说插件没配置", () -> status(pane).contains("浏览器插件没有配置"));
    }

    /** 「显示窗口」平时不显示也不占地方；镜像说画面收不到、要用户处理（浏览器窗口最小化了 / 被挡住了）时才出来；点了是让镜像去显示；画面回来就收起来 */
    @Test public void theShowWindowButtonAppearsOnlyWhileThePictureIsStalledAndAsksTheMirror() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        eventually("镜像跑起来", () -> pane.mirroring());
        BrowserMirror mirror = mirrors.made.get(0);
        assertFalse("平时不显示", fx(() -> pane.showWindowButton().isVisible()));
        assertFalse("也不占位置", fx(() -> pane.showWindowButton().isManaged()));

        mirrors.lastListener().stalled(BrowserMirror.Stall.MINIMIZED);
        eventually("窗口最小化了：按钮出来", () -> fx(() -> pane.showWindowButton().isVisible()) && fx(() -> pane.showWindowButton().isManaged()));
        mirrors.lastListener().stalled(BrowserMirror.Stall.HIDDEN);
        fx(() -> null);
        assertTrue("换了原因：还在", fx(() -> pane.showWindowButton().isVisible()));

        int revealsBefore = manager.reveals.get();   // 前面报「被挡住」那一下已经让管理器试过一次
        click(pane, "显示窗口");
        eventually("镜像收到了请求", mirror::showWindowRequested);
        eventually("也让管理器把 minion 放到自己后面的窗口放回前面（看守不再压回去）", () -> manager.reveals.get() == revealsBefore + 1);

        mirrors.lastListener().stalled(BrowserMirror.Stall.NONE);
        eventually("画面回来了：收起来", () -> !fx(() -> pane.showWindowButton().isVisible()) && !fx(() -> pane.showWindowButton().isManaged()));
    }

    /** 被挡住就不出画面、而这个 Chrome 是 minion 放到自己后面的：面板先把它放回前面（管理器只放得了一次），状态行说一声；
     *  按钮照样留着，画面回来了才收。窗口是用户自己最小化的、或者不是 minion 放到后面的：不动窗口，只出按钮 */
    @Test public void aCoveredWindowThatMinionPutBehindItselfIsBroughtBackOnce() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        manager.placedBehindWindow = true;
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        eventually("镜像跑起来", () -> pane.mirroring());

        mirrors.lastListener().stalled(BrowserMirror.Stall.MINIMIZED);
        fx(() -> null);
        assertEquals("最小化是用户自己做的：不动窗口", 0, manager.reveals.get());
        assertTrue("只出按钮", fx(() -> pane.showWindowButton().isVisible()));

        mirrors.lastListener().stalled(BrowserMirror.Stall.HIDDEN);
        eventually("放回前面", () -> manager.reveals.get() == 1);
        eventually("状态行说了一声", () -> status(pane).contains("已把浏览器窗口放回前面"));
        assertTrue("按钮照样留着（画面回来了才收）", fx(() -> pane.showWindowButton().isVisible()));
        mirrors.lastListener().stalled(BrowserMirror.Stall.NONE);
        eventually("画面回来了：收起", () -> !fx(() -> pane.showWindowButton().isVisible()));
    }

    /** 被挡住就不出画面、但不是 minion 放到后面的（比如用户自己启动的 Chrome）：放不动，只出按钮、不说「放回前面」 */
    @Test public void aCoveredWindowMinionDidNotPlaceOnlyGetsTheButton() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        mirrors.lastListener().stalled(BrowserMirror.Stall.HIDDEN);
        eventually("试过放", () -> manager.reveals.get() == 1);
        fx(() -> null);
        assertTrue(fx(() -> pane.showWindowButton().isVisible()));
        assertFalse("没放成就不说放过了", status(pane).contains("已把浏览器窗口放回前面"));
    }

    private static String source(String path) throws IOException {
        return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 右侧栏把这一页接成第六个页签、看得见 / 看不见 / 收起 / 恢复 / 换会话 / 清空 / 关闭都带着它，运行页的「打开浏览器」通到它
     *  （WorkspaceDock 没有轻量的测试脚手架，和 TraceReplayPaneTest 一样按源码核对） */
    @Test public void theDockWiresThePaneInAsASixthTabAndOnlyMirrorsWhileItIsVisible() throws Exception {
        String dock = source("src/main/java/com/minion/gui/WorkspaceDock.java");
        assertTrue("要有「浏览器」页签", dock.contains("new Tab(\"浏览器\",browser)"));
        assertTrue(dock.contains("addAll(previewTab,filesTab,changesTab,runtimeTab,traceTab,browserTab)"));
        assertTrue("看不见就停镜像", dock.contains("if(a==browserTab)browser.panelHidden();"));
        assertTrue("看得见才开始镜像", dock.contains("if(b==browserTab)browser.panelShown();"));
        assertTrue("换会话：镜像跟到新会话绑定的页签", dock.contains("browser.setSession(handle==null?null:handle.id)"));
        assertTrue("右侧栏收起：镜像停", dock.contains("files.suspend();browser.panelHidden();"));
        assertTrue("右侧栏重新展开：只有正停在这一页才重新开始", dock.contains("if(tabs.getSelectionModel().getSelectedIndex()==5)browser.panelShown();"));
        assertTrue("运行页的「打开浏览器」通到这一页", dock.contains("runtime.setOpenBrowser(this::showBrowser);"));
        assertTrue(dock.contains("browser.setSession(owner==null?null:owner.id);tabs.getSelectionModel().select(5);"));
        assertTrue("清空要跟着清", dock.contains("browser.setSession(null);files.setRoot(null);"));
        assertTrue("关右侧栏要一起关（停镜像线程）", dock.contains("browser.close();files.close();"));
        assertTrue("经典界面（ui.chat.mode=classic）的右侧栏只有预览页，不建这一页", dock.contains("changes=null;runtime=null;files=null;trace=null;browser=null;"));
        assertTrue("帧率上限从配置读", dock.contains("()->manager.browserScreencastFps()"));
        String sessions = source("src/main/java/com/minion/gui/session/SessionManager.java");
        assertTrue("读的是配置里的 browser.screencast.fps（没有配置对象时按出厂值 2）",
                sessions.contains("config == null ? 2 : config.browserScreencastFps()"));
        String runtime = source("src/main/java/com/minion/gui/WorkspaceRuntimePane.java");
        assertTrue(runtime.contains("openBrowserButton=new Button(\"打开浏览器\")"));
        assertTrue("没接线时按钮是灰的", runtime.contains("openBrowserButton.setDisable(true)"));
        assertTrue(runtime.contains("openBrowserButton.setOnAction(e->{if(openBrowser!=null)openBrowser.run();});"));
        String assembler = source("src/main/java/com/minion/gui/session/ToolAssembler.java");
        assertTrue("工具上下文带着会话 id（面板按它找当前会话的页签）", assembler.contains("gate, manager.config, sessionId)"));
        String plugin = source("src/main/java/com/minion/core/tools/plugin/BrowserPlugin.java");
        assertTrue("插件建工具时把这个会话的页签句柄登记到管理器", plugin.contains("manager.bindTabHandle(ctx == null ? null : ctx.sessionId, handle)"));
    }

    /**
     * minion 一打开浏览器，工作区右侧就直接显示页面（2026-12-18 用户要求）：主窗口把主窗口句柄和「打开了页面」的监听交给浏览器管理器，
     * 模型打开页面 → 工作区展开、切到「浏览器」页；不是当前对话里打开的不弹；用户这一轮手动收起过工作区就不再弹、下一轮开始时恢复
     * （和交付物自动预览一个规矩）。MainWindow 没有轻量的测试脚手架，按源码核对
     */
    @Test public void theMainWindowShowsTheBrowserPaneWhenTheModelOpensAPage() throws Exception {
        String main = source("src/main/java/com/minion/gui/MainWindow.java");
        assertTrue("登记主窗口句柄（minion 自己启动的 Chrome 放到它后面）",
                main.contains("browsers.setMainWindow(()->com.minion.gui.icon.AppIcons.nativeHandle(stage));"));
        assertTrue("监听「打开了页面」，回到界面线程上做",
                main.contains("browsers.setListener(sessionId->Platform.runLater(()->showBrowserPane(sessionId)));"));
        assertTrue("拿的是插件那一个浏览器管理器",
                main.contains("com.minion.core.tools.plugin.BrowserManager browsers=manager.plugins()==null?null:manager.plugins().browserManager();"));
        assertTrue("不是当前对话或它的子 Agent 打开的不弹（后台任务 / 别的对话）",
                main.contains("if(!canAutoShowBrowserFor(h,sessionId))return;"));
        assertTrue("用户这一轮收起过工作区就不再弹",
                main.contains("if(h.suppressBrowserAutoShow||workspaceDock==null||workspaceSplit==null)return;"));
        int opens = main.split("workspaceSplit\\.getItems\\(\\)\\.add\\(workspaceDock\\);", -1).length - 1;
        assertTrue("工作区收起时先展开（和打开预览同一段）：实际 " + opens, opens >= 2);
        assertTrue("切到「浏览器」页", main.contains("workspaceDock.showBrowser();"));
        assertTrue("「工作区」按钮收起时记一笔", main.contains("{h.suppressArtifactAutoOpen=true;h.suppressBrowserAutoShow=true;}"));
        assertTrue("下一轮开始时恢复", main.contains("if(running){h.suppressArtifactAutoOpen=false;h.suppressBrowserAutoShow=false;}"));
        String pane = source("src/main/java/com/minion/gui/BrowserDockPane.java");
        assertTrue("被挡住就不出画面、而且是 minion 放到后面的：先放回前面",
                pane.contains("stall == BrowserMirror.Stall.HIDDEN && revealPlacedWindow()"));
    }

    /** 物理 Esc 急停（在任何程序里按 Esc 就停掉全部对话里正在跑的任务）的钩子只在「计算机使用」插件启用时才装：
     *  设置里一开一关跟着装卸，不再 minion 一启动就装（2026-12-19，打 2.4.30 包前的检查）。MainWindow 没有轻量的测试脚手架，按源码核对 */
    @Test public void thePhysicalEscHookIsOnlyArmedWhileComputerUseIsEnabled() throws Exception {
        String main = source("src/main/java/com/minion/gui/MainWindow.java");
        assertTrue("「计算机使用」插件开着才装",
                main.contains("if (plugins != null && plugins.computerUsePlugin().enabled()) physicalEsc.start();"));
        assertTrue("设置一变就跟着装卸", main.contains("escPlugins.addListener(physicalEscSync);")
                && main.contains("escPlugins.removeListener(physicalEscSync);"));
        int starts = main.split("physicalEsc\\.start\\(\\);", -1).length - 1;
        assertEquals("只在那一处装钩子（启动那一行不再直接装）：实际 " + starts, 1, starts);
        String hook = source("src/main/java/com/minion/core/tools/computeruse/PhysicalEscHook.java");
        assertTrue("回调里的异常到不了系统那边（钩子链照常往下传）", hook.contains("catch (RuntimeException | LinkageError ignored) { queued.set(false); }"));
        assertTrue("卸的是自己装的那一个", hook.contains("user32.UnhookWindowsHookEx(installed);"));
    }

    /** 画面里按下鼠标、拖到画面外面才松开：「松开」照样送到页面（位置按画面边缘算），不然页面一直当它按着；
     *  画面外面直接按下又松开的没按下过，什么都不送 */
    @Test public void aReleaseOutsideThePictureStillEndsThePressThatStartedInside() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        final List<JsonObject> sent = Collections.synchronizedList(new ArrayList<JsonObject>());
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors, sent);
        pane.setSession("s1");
        pane.panelShown();
        mirrors.lastListener().frame(jpeg(12, 8), 0, 0, 800, 600);
        eventually("画面贴上去了", () -> fx(() -> pane.view().getImage()) != null);

        fire(pane, javafx.scene.input.MouseEvent.MOUSE_PRESSED, 6, 4, true);
        fire(pane, javafx.scene.input.MouseEvent.MOUSE_DRAGGED, 60, 4, true);
        fire(pane, javafx.scene.input.MouseEvent.MOUSE_RELEASED, 60, 4, false);
        assertEquals(Arrays.asList("mousePressed", "mouseReleased"), actions(sent));
        JsonObject press = sent.get(0), release = sent.get(1);
        assertEquals(400, press.get("x").getAsDouble(), .001);
        assertEquals(300, press.get("y").getAsDouble(), .001);
        assertEquals("拖出画面后松开：位置夹到画面边缘", 800, release.get("x").getAsDouble(), .001);
        assertEquals(300, release.get("y").getAsDouble(), .001);
        assertEquals("left", release.get("button").getAsString());
        assertEquals("松开时没有按着的键", 0, release.get("buttons").getAsInt());

        fire(pane, javafx.scene.input.MouseEvent.MOUSE_PRESSED, 60, 4, true);
        fire(pane, javafx.scene.input.MouseEvent.MOUSE_RELEASED, 60, 4, false);
        assertEquals("画面外面直接按下又松开：不送", 2, sent.size());
    }

    /** M4-A：会话广播活动 → 面板顶部穿透 Canvas 的 HUD 状态（画面无操作 1.5s 后淡出由纯模型测试覆盖）；隐藏面板清理 */
    @Test public void activityBroadcastDrivesHudAndStopsWhenPaneHidden() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        mirrors.lastListener().frame(jpeg(12, 8), 0, 0, 800, 600);
        eventually("画面贴上去了", () -> fx(() -> pane.view().getImage()) != null);

        manager.fake.broadcastActivity(new BrowserActivity("click", "查询", 100, 100, 80, 30, 140, 115, "T-s1"));
        eventually("HUD 收到活动事件", () -> fx(() -> pane.hudModel().activity() != null));
        assertTrue("Canvas 透明穿透鼠标", fx(() -> pane.hudCanvas().isMouseTransparent()));
        assertEquals("查询", fx(() -> pane.hudModel().activity().targetLabel));
        assertEquals("Agent: 正在点击「查询」", fx(() -> pane.hudModel().activity().statusCapsuleText()));
        assertTrue("刚收到时可见", fx(() -> pane.hudModel().opacity(System.nanoTime()) > 0));
        assertTrue("可见时挂着活动监听", pane.activityAttached());

        pane.panelHidden();
        eventually("面板隐藏清 HUD / 摘监听", () -> fx(() -> pane.hudModel().activity() == null) && !pane.activityAttached());
        assertFalse("隐藏后不再挂着监听", pane.activityAttached());
    }

    /** M4-A：指选模式点画面只调镜像只读接口、不向页面发鼠标；结果可引用到输入框；Esc / 隐藏面板退出指选 */
    @Test public void pickModeOnlyReadsAndQuotesIntoInputThenEscExits() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        final List<JsonObject> sent = Collections.synchronizedList(new ArrayList<JsonObject>());
        final List<double[]> picks = Collections.synchronizedList(new ArrayList<double[]>());
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors, sent);
        fx(() -> {
            pane.pickSink = (mirror, x, y) -> { picks.add(new double[]{x, y}); return true; };
            return null;
        });
        pane.setSession("s1");
        pane.panelShown();
        mirrors.lastListener().frame(jpeg(12, 8), 0, 0, 800, 600);
        eventually("画面贴上去了", () -> fx(() -> pane.view().getImage()) != null);

        fx(() -> { pane.pickButton().setSelected(true); return null; });
        fire(pane, javafx.scene.input.MouseEvent.MOUSE_PRESSED, 6, 4, true);
        fire(pane, javafx.scene.input.MouseEvent.MOUSE_RELEASED, 6, 4, false);
        assertEquals("指选是只读的：不向页面发鼠标事件", 0, sent.size());
        assertEquals("只把画面坐标交给镜像", 1, picks.size());
        assertTrue(picks.get(0)[0] > 0 && picks.get(0)[1] > 0);

        mirrors.lastListener().picked(new BrowserPick("button", "导出Excel", "#btnExport", 100, 100, 80, 30), null);
        eventually("框选与引用条出现", () -> fx(() -> pane.pickBarBox().isVisible()));
        assertTrue(fx(() -> pane.pickLabelBox().getText().contains("导出Excel")));
        assertTrue("标签带选择器", fx(() -> pane.pickLabelBox().getText().contains("#btnExport")));
        final List<String> quoted = Collections.synchronizedList(new ArrayList<String>());
        fx(() -> {
            pane.setQuoteSink(quoted::add);
            pane.quoteButtonBox().fire();
            return null;
        });
        assertEquals(1, quoted.size());
        assertEquals("@page[button:\"导出Excel\" selector=\"#btnExport\"]", quoted.get(0));

        fx(() -> {
            javafx.scene.input.KeyEvent esc = new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED,
                    "", "", javafx.scene.input.KeyCode.ESCAPE, false, false, false, false);
            javafx.event.Event.fireEvent(pane.view(), esc);
            return null;
        });
        assertFalse("Esc 退出指选", fx(() -> pane.pickButton().isSelected()));
        assertFalse("引用条收起", fx(() -> pane.pickBarBox().isVisible()));
    }

    /** M4-A：无镜像连接 / 无画面时指选明确提示不崩；隐藏面板也退出指选 */
    @Test public void pickWithoutPictureSaysSoAndPanelHiddenExitsPickMode() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final List<JsonObject> sent = Collections.synchronizedList(new ArrayList<JsonObject>());
        final BrowserDockPane pane = pane(manager, mirrors, sent);
        pane.setSession("s1");
        pane.panelShown();
        fx(() -> { pane.pickButton().setSelected(true); return null; });
        fire(pane, javafx.scene.input.MouseEvent.MOUSE_PRESSED, 6, 4, true);
        fire(pane, javafx.scene.input.MouseEvent.MOUSE_RELEASED, 6, 4, false);
        eventually("没画面时明确提示", () -> status(pane).contains("画面还没出来"));
        assertEquals("不发页面输入", 0, sent.size());
        pane.panelHidden();
        assertFalse("隐藏面板退出指选", fx(() -> pane.pickButton().isSelected()));
    }

    /** M4-A：底部双 Tab 展示弹窗 / 文件摘要（去重、脱敏）；打开所在目录只由按钮触发，失败提示不崩 */
    @Test public void drawerShowsDialogsAndDownloadsAndFolderOpenFailureDoesNotCrash() throws Exception {
        RecordingManager manager = new RecordingManager(new String[0][0]);
        RecordingMirrors mirrors = new RecordingMirrors();
        final BrowserDockPane pane = pane(manager, mirrors);
        pane.setSession("s1");
        pane.panelShown();
        manager.fake.activityFeed().dialogOpened("S1", "https://oa.example/form?token=secret", "confirm", "继续导入？\n请确认");
        manager.fake.activityFeed().dialogAnswered("S1", "https://oa.example/form?token=secret", "confirm",
                "继续导入？\n请确认", "agent", "accept");
        manager.fake.activityFeed().recordDownload("g1", "https://oa.example/export?code=secret",
                "导出结果.xlsx", "completed", "C:\\下载 目录\\导出结果.xlsx");
        eventually("抽屉刷新到 2 条", () -> fx(() -> pane.drawerListBox().getItems().size() == 2));
        assertEquals(2, (int) fx(() -> pane.bottomTabBox().getTabs().size()));
        assertTrue(fx(() -> pane.bottomTabBox().getTabs().get(0).getText().contains("操作流水")));
        Tab filesTab = fx(() -> pane.bottomTabBox().getTabs().get(1));
        assertTrue(filesTab.getText().contains("弹窗与文件"));
        final List<String> texts = fx(() -> {
            List<String> out = new ArrayList<String>();
            for (BrowserActivityFeed.Entry entry : pane.drawerListBox().getItems()) out.add(entry.displayText());
            return out;
        });
        boolean sawDialog = false, sawDownload = false;
        for (String text : texts) {
            assertFalse("不泄露 URL 里的敏感参数", text.contains("secret"));
            if (text.contains("[弹窗]") && text.contains("继续导入？ 请确认") && text.contains("agent / accept")) sawDialog = true;
            if (text.contains("[文件]") && text.contains("导出结果.xlsx") && text.contains("C:\\下载 目录\\导出结果.xlsx")) sawDownload = true;
        }
        assertTrue("弹窗条目的来源 / 内容 / 应答结果", sawDialog);
        assertTrue("下载条目带文件路径", sawDownload);

        final List<List<String>> launched = Collections.synchronizedList(new ArrayList<List<String>>());
        fx(() -> {
            pane.folderLauncher = command -> launched.add(command);
            pane.openDownloadFolder("C:\\下载 目录\\导出结果.xlsx");
            pane.folderLauncher = command -> { throw new IOException("explorer 不可用"); };
            pane.openDownloadFolder("C:\\下载 目录\\导出结果.xlsx");
            return null;
        });
        assertEquals("只由按钮 / 方法触发一次成功启动", 1, launched.size());
        assertEquals("explorer.exe", launched.get(0).get(0));
        assertEquals("含空格路径不再手工加引号，交给 JDK8 ProcessBuilder 统一引用",
                "/select,C:\\下载 目录\\导出结果.xlsx", launched.get(0).get(1));
        eventually("失败只提示不崩", () -> status(pane).contains("打开所在目录没有做成"));
    }

    /** M4-A：引用到输入框的接线只走纯内存入口；回复卡不展示回执，运行页底部回执条保留 */
    @Test public void m4aWiringUsesMemoryOnlyBrowserAccessors() throws Exception {
        String main = source("src/main/java/com/minion/gui/MainWindow.java");
        assertTrue(main.contains("workspaceDock.setBrowserQuoteSink"));
        assertTrue(main.contains("inputView.appendBrowserReference"));
        String dock = source("src/main/java/com/minion/gui/WorkspaceDock.java");
        assertTrue(dock.contains("browser.setQuoteSink"));
        String action = source("src/main/java/com/minion/core/tools/browser/BrowserActionTool.java");
        assertTrue(action.contains("existingSessionForUi()"));
        assertTrue(action.contains("manager.existingSession()"));
        String flow = source("src/main/java/com/minion/gui/chat/FlowChatView.java");
        assertFalse("回复流不再给回复卡接浏览器回执", flow.contains("reply.setBrowserReceipts"));
        assertFalse("回复流不再读取回复卡回执缩略图", flow.contains("browserReceiptsForReply"));
        String replyCard = source("src/main/java/com/minion/gui/chat/ReplyCard.java");
        assertFalse("ReplyCard 不实例化回执折叠条", replyCard.contains("new BrowserReceiptStrip("));
        String runtime = source("src/main/java/com/minion/gui/WorkspaceRuntimePane.java");
        assertTrue("运行面板底部的回执条继续保留", runtime.contains("new BrowserReceiptStrip()"));
    }

    private static final class FamilyBrowserManager extends BrowserManager {
        final BrowserTabHandle childHandle = new BrowserTabHandle();
        final BrowserTabHandle modelHandle = new BrowserTabHandle();
        volatile String mirrorTargetValue;
        volatile String lastOpenedUrl, lastWithHandleTarget;
        final String[][] rows;
        final BrowserSession fake;

        FamilyBrowserManager(String[][] rows) {
            super(new BrowserConfig());
            this.rows = rows;
            childHandle.bind("T-child-bound");
            modelHandle.bind("T-model-orig");
            String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
            fake = new BrowserSession(new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
                @Override public List<String[]> tabSummaries() { return Arrays.asList(FamilyBrowserManager.this.rows); }
                @Override public synchronized String currentTabId() { return "T-SESSION-DEFAULT"; }
                @Override public synchronized <T> T withHandle(BrowserTabHandle h, TabCall<T> call) throws IOException {
                    lastWithHandleTarget = h == null ? null : h.targetId();
                    return call.run();
                }
                @Override public synchronized <T> T asUser(Callable<T> action) throws IOException {
                    try { return action.call(); } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
                }
                @Override public synchronized String open(String url) { lastOpenedUrl = url; return "已打开: " + url; }
            };
        }

        @Override public BrowserSession session() { return fake; }
        @Override public BrowserSession existingSession() { return fake; }
        @Override public String browserEndpointIfRunning() { return null; }
        @Override public String mirrorVersion() { return null; }
        @Override public boolean revealPlacedWindow() { return false; }
        @Override public BrowserTabHandle tabHandle(String sessionId) {
            if ("s-main-agent-c1".equals(sessionId)) return childHandle;
            if ("s-with-model".equals(sessionId)) return modelHandle;
            return null;   // s-main 本身没有模型工具句柄（子 Agent 正在驱动浏览器的情形）
        }
        @Override public String mirrorTargetId(String sessionId) {
            return mirrorTargetValue != null ? mirrorTargetValue : super.mirrorTargetId(sessionId);
        }
        @Override public JsonObject latchState(String sessionId) { return json("status", "ready"); }
        @Override public JsonObject resumeFromUserTakeover(String sessionId) throws IOException {
            throw new IOException("当前没有「用户接管」，不能从面板上继续");
        }
    }

    private static void pickDropdown(BrowserDockPane pane, int index) throws Exception {
        fx(() -> {
            pane.tabBox().getSelectionModel().select(index);
            pane.tabBox().fireEvent(new ActionEvent(pane.tabBox(), pane.tabBox()));
            return null;
        });
    }

    /**
     * 主会话自己没有模型工具句柄（子 Agent 正在驱动浏览器）时：下拉选页签只看画面、不改任何句柄；主窗口自动展开给的页签只是画面的线索，
     * 用户正手动看着别的页签时不拽走；线索 / 句柄指着的那一页被关掉了，不拿列表第一个页签顶上（回退开关才恢复 2.4.40 的兜底）。
     */
    @Test public void manualDropdownWithoutModelHandleAttachesDisplayTargetAndLeavesBindingsAlone() throws Exception {
        FamilyBrowserManager manager = new FamilyBrowserManager(new String[][]{
                {"T-YQ", "云擎", "http://yq.bigdata.h/"}, {"T-other", "其它页", "http://other/"}});
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.setSession("s-main"); pane.panelShown(); return null; });
        eventually("下拉框列出现有 Chrome 页签", () -> fx(() -> pane.tabBox().getItems().size()) == 2);

        pickDropdown(pane, 0);
        assertEquals("T-YQ", pane.displayTargetId());
        assertEquals("T-YQ", mirrors.lastSource().targetId());
        assertEquals("显示目标变了模型句柄不用来凑：子句柄原绑定不动", "T-child-bound", manager.childHandle.targetId());
        assertEquals("主会话仍无句柄", null, manager.tabHandle("s-main"));
        assertEquals("进入手动查看", BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));
        eventually("状态行写明在手动查看、模型还在原来的页签上，同时保留画面连接状态", () ->
                status(pane).contains("正在手动查看：云擎") && status(pane).contains("模型仍在原标签操作")
                        && status(pane).contains("｜ 画面："));
        assertTrue(pane.mirroring());

        // 主窗口自动展开要给的是别的页签：用户正手动看着云擎，不拽走画面
        fx(() -> { pane.setSessionForDisplay("s-main", "T-other"); return null; });
        assertEquals("T-YQ", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));

        // 点「恢复跟随」回到跟随。要跟的那一页（线索指向的 T-GONE、句柄指着的 T-child-bound）都不在 Chrome 页签列表里：
        // 2.4.39 / 2.4.40 拿列表第一个页签顶上，现在说明那一页已关闭、不冒充
        fx(() -> { pane.setSessionForDisplay("s-main", "T-GONE"); return null; });
        click(pane, "恢复跟随");
        assertEquals(BrowserDockPane.DisplayMode.FOLLOW_MODEL, fx(() -> pane.displayMode()));
        eventually("核对过清单之后解析不出目标，状态行说明那一页已关闭", () -> pane.resolveMirrorTarget() == null
                && status(pane).contains(BrowserDockPane.GONE_FOLLOWING_TEXT));
        assertFalse("不拿 T-YQ 顶上", "T-YQ".equals(pane.displayTargetId()));
        assertEquals("子 Agent 句柄绑定从头到尾没变", "T-child-bound", manager.childHandle.targetId());

        // 回退开关（browser.mirrorFallbackFirstTab=true）：找不到就拿列表第一个有效页签（旧的兜底）
        manager.config().mirrorFallbackFirstTab = true;
        assertEquals("T-YQ", pane.resolveMirrorTarget());
        manager.config().mirrorFallbackFirstTab = false;
        assertNull(pane.resolveMirrorTarget());

        // setSession 切到别的会话清理显示目标；切回再设显示线索后切会话也清理
        fx(() -> { pane.setSessionForDisplay("s-main", "T-other"); return null; });
        assertEquals("T-other", pane.displayTargetId());
        fx(() -> { pane.setSession("s-other"); return null; });
        assertNull(pane.displayTargetId());
        fx(() -> { pane.setSessionForDisplay("s-main", "T-other"); pane.setSession("s-main-agent-c1"); return null; });
        assertNull("会话真正变化后旧手动覆盖已清掉", pane.displayTargetId());
        assertEquals("子 Agent 句柄绑定从头到尾没变", "T-child-bound", manager.childHandle.targetId());

        // 有句柄时手动选页签：默认只改画面（2.4.40 是把模型的句柄改绑过去）
        fx(() -> { pane.setSession("s-with-model"); return null; });
        pickDropdown(pane, 1);
        assertEquals("模型句柄原绑定不动", "T-model-orig", manager.modelHandle.targetId());
        assertEquals("T-other", pane.displayTargetId());
        assertEquals(BrowserDockPane.DisplayMode.MANUAL_LOCKED, fx(() -> pane.displayMode()));
        manager.config().mirrorFollowModel = false;
        pickDropdown(pane, 0);
        assertEquals("严格隔离（默认）：下拉只改画面，模型句柄原绑定不动", "T-model-orig", manager.modelHandle.targetId());
        assertEquals("T-YQ", pane.displayTargetId());
        manager.config().tabLeaseEnforced = false;   // 连同隔离回退开关一起关掉，才回到 2.4.40 的改绑
        pickDropdown(pane, 0);
        assertEquals("回退开关：2.4.40 的旧逻辑把模型的句柄改绑到选中的页签", "T-YQ", manager.modelHandle.targetId());
    }

    /**
     * 页签清单是异步刷新的快照：没指定目标时，清单进来之前不连、进来之后取第一个有效页签（和 2.4.40 一样）。
     * 2.4.40 还有「指定了目标、但那一页不在列表里也兜底到第一个」——那是把被关掉的页签拿无关页冒充，现在（浏览器对标 P0-5）
     * 改成解析不出目标、状态行说明原因；只有 browser.mirrorFallbackFirstTab=true 才回到旧的兜底。
     */
    @Test public void withNoTargetTheFirstValidTabIsUsedOnceTheListArrivesAndAGoneTargetIsNotReplaced() throws Exception {
        FamilyBrowserManager manager = new FamilyBrowserManager(new String[][]{
                {"T-YQ", "云擎", "http://yq.bigdata.h/"}, {"T-2", "第二", "http://2/"}});
        manager.mirrorTargetValue = "";   // 句柄与 currentTabId 都解析不出有效目标
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.setSession("s-lonely"); pane.panelShown(); return null; });   // 这个会话家族里没有任何页签句柄：没指定目标
        BrowserMirror.Source source = mirrors.lastSource();
        eventually("清单进来之后取第一个有效页签", () -> "T-YQ".equals(source.targetId()));
        assertEquals("T-YQ", pane.displayTargetId());

        // 指定了目标（这个会话的页签句柄指着 T-model-orig）、但那一页不在 Chrome 页签列表里（被关掉了）
        fx(() -> { pane.setSession("s-with-model"); return null; });
        eventually("清单核对过之后解析不出目标", () -> pane.resolveMirrorTarget() == null);
        assertEquals("", source.targetId());
        assertTrue("T-model-orig", "T-model-orig".equals(pane.displayTargetId()));
        manager.config().mirrorFallbackFirstTab = true;
        assertEquals("回退开关：拿列表第一个顶上（2.4.40 的旧行为）", "T-YQ", pane.resolveMirrorTarget());

        FamilyBrowserManager emptyManager = new FamilyBrowserManager(new String[0][0]);
        emptyManager.mirrorTargetValue = "";
        RecordingMirrors emptyMirrors = new RecordingMirrors();
        BrowserDockPane emptyPane = pane(emptyManager, emptyMirrors);
        fx(() -> { emptyPane.setSession("s-lonely"); emptyPane.panelShown(); return null; });
        eventually("空列表解析不出目标", () -> emptyPane.resolveMirrorTarget() == null);
        assertEquals("空列表时 source.targetId 返回空串不抛异常", "", emptyMirrors.lastSource().targetId());
    }

    @Test public void openAddressWithoutHandleNavigatesOnDisplayTargetAndResumeErrorSharesStatusLine() throws Exception {
        FamilyBrowserManager manager = new FamilyBrowserManager(new String[][]{
                {"T-YQ", "云擎", "http://yq.bigdata.h/"}});
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = pane(manager, mirrors);
        fx(() -> { pane.setSession("s-main"); pane.panelShown(); return null; });
        eventually("页签清单已加载", () -> fx(() -> pane.tabBox().getItems().size()) == 1);
        pickDropdown(pane, 0);
        assertEquals("T-YQ", pane.displayTargetId());

        // 没在接管 / 暂停里点「继续」（浏览器对标 P0-6）：直接说明，不当成错误；画面状态照样同显
        click(pane, "继续");
        eventually("没在等谁时直接说明，与画面状态同显", () ->
                status(pane).contains(BrowserDockPane.IDLE_RESUME_TEXT) && status(pane).contains("画面："));
        assertFalse(status(pane), status(pane).contains("继续没有做成"));

        manager.config().takeoverPanelUnifiedResume = false;   // 回退开关：2.4.40 的面板逻辑，内核报「当前没有用户接管」
        click(pane, "继续");
        eventually("继续失败原因与镜像画面状态同显", () ->
                status(pane).contains("继续没有做成") && status(pane).contains("当前没有「用户接管」") && status(pane).contains("画面："));

        fx(() -> { ((TextField) pane.lookup(".text-field")).setText("http://yq.bigdata.h/next"); return null; });
        click(pane, "打开");
        eventually("无模型句柄时地址栏也能打开", () -> "http://yq.bigdata.h/next".equals(manager.lastOpenedUrl));
        assertEquals("导航发生在当前显示 target 上（临时句柄，不改模型句柄）", "T-YQ", manager.lastWithHandleTarget);
        assertEquals("显示目标仍在云擎页签上", "T-YQ", pane.displayTargetId());
        assertEquals("子 Agent 模型句柄未受影响", "T-child-bound", manager.childHandle.targetId());
    }

    /** 往画面的 ImageView 上发一次鼠标事件（主键） */
    private static void fire(BrowserDockPane pane, javafx.event.EventType<javafx.scene.input.MouseEvent> type, double x, double y,
                             boolean primaryDown) throws Exception {
        fx(() -> {
            javafx.scene.input.MouseEvent event = new javafx.scene.input.MouseEvent(type, x, y, x, y, javafx.scene.input.MouseButton.PRIMARY, 1,
                    false, false, false, false, primaryDown, false, false, false, false, true, null);
            javafx.event.Event.fireEvent(pane.view(), event);
            return null;
        });
    }

    private static List<String> actions(List<JsonObject> inputs) {
        List<String> out = new ArrayList<String>();
        synchronized (inputs) { for (JsonObject input : inputs) out.add(input.get("action").getAsString()); }
        return out;
    }
}
