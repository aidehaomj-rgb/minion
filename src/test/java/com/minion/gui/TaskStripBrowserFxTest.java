package com.minion.gui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Label;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR14 / P2-4：对话框上方的任务条在这个会话的浏览器正在动作时写「浏览器操作中：<动作>」，一步换一步就换字；
 * 清单是空的照旧整条不显示（不能让每一句浏览器调用把整条叫出来又叫回去）。
 * 会话、循环和接线都是 SessionManager 真实装配出来的（模型是桩；插件管理器是真的，浏览器插件没配路径——不连任何 Chrome）；
 * JFXPanel 里搭界面，不开窗口；任务条的 1 秒轮询一建好就停掉，刷新由测试在界面线程上直接调（不看时间）。
 */
public class TaskStripBrowserFxTest {
    @BeforeClass public static void startFx() { new JFXPanel(); javafx.application.Platform.setImplicitExit(false); }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi NOBODY = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private SessionManager manager;

    @After public void close() { if (manager != null) manager.shutdown(); }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        javafx.application.Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return (T) field.get(owner);
    }

    /** 在界面线程上调任务条自己的刷新（就是 1 秒轮询和清单事件到时调的那一个） */
    private static void refresh(TaskStrip strip) throws Exception {
        fx(() -> {
            Method refresh = TaskStrip.class.getDeclaredMethod("refresh");
            refresh.setAccessible(true);
            refresh.invoke(strip);
            return null;
        });
    }

    private static String summary(TaskStrip strip) throws Exception { return fx(() -> ((Label) field(strip, "summary")).getText()); }

    private static ToolResult commit(SessionHandle h, String content, String status) throws Exception {
        String readOutput = h.loop.registry().get("TodoRead").execute(new JsonObject()).output;
        JsonObject read = JsonParser.parseString(readOutput.substring(0, readOutput.indexOf('\n'))).getAsJsonObject();
        long version = read.getAsJsonObject("todo_snapshot").get("listVersion").getAsLong();
        JsonObject args = new JsonObject();
        com.google.gson.JsonArray items = new com.google.gson.JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("content", content);
        item.addProperty("status", status);
        items.add(item);
        args.add("items", items);
        args.addProperty("expectedListVersion", version);
        return h.loop.registry().get("TodoWrite").execute(args);
    }

    private SessionManager open() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = tmp.newFolder("project").toPath();
        assertTrue(ws.update("default", project.toString(), null, null));      // 项目放临时目录，不落在仓库里
        manager = new SessionManager(NOBODY, Config.load(jar), jar, ws, ModelManager.load(jar), new ArrayList<Skill>(),
                new ToolPluginManager(ToolStore.load(jar)), null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
        };
        return manager;
    }

    private static TaskStrip strip(SessionManager m, Path jar) throws Exception {
        return fx(() -> {
            TaskStrip strip = new TaskStrip(m, Config.load(jar), () -> { });
            strip.stop();   // 停轮询、摘监听：后面的每一次画面变化都只可能来自测试调的那次刷新
            return strip;
        });
    }

    /** 一条停在某个动作上的浏览器步骤：别的线程上开始，等到 release 才结束 */
    private static Thread stepInFlight(final BrowserTabHandle tab, final String label, final CountDownLatch started, final CountDownLatch release) {
        Thread worker = new Thread(() -> {
            try {
                BrowserTabHandle.around(tab, label, new Callable<ToolResult>() {
                    @Override public ToolResult call() throws Exception {
                        started.countDown();
                        release.await(20, TimeUnit.SECONDS);
                        return ToolResult.success("done");
                    }
                });
            } catch (Exception problem) { throw new IllegalStateException(problem); }
        }, "br14-fake-strip-step");
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    @Test public void theStripNamesTheBrowserStepInFlightAndFollowsIt() throws Exception {
        SessionManager m = open();
        SessionHandle h = m.createSession("浏览器操作中");
        m.activateSession(h);
        assertTrue(commit(h, "甲", "pending").ok);
        BrowserTabHandle tab = new BrowserTabHandle();
        m.plugins().browserManager().bindTabHandle(h.id, tab);
        TaskStrip strip = strip(m, tmp.getRoot().toPath().resolve("jar"));
        refresh(strip);
        assertEquals("任务清单 0/1 完成  当前：甲", summary(strip));

        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread click = stepInFlight(tab, "click", started, release);
        try {
            assertTrue("那一步真的在跑", started.await(10, TimeUnit.SECONDS));
            refresh(strip);
            assertEquals("任务清单 0/1 完成  当前：甲 · 浏览器操作中：click", summary(strip));
            assertTrue(fx(() -> ((Label) field(strip, "summary")).getTooltip().getText()).endsWith("浏览器操作中：click　（清单版本 1）"));
        } finally { release.countDown(); }
        click.join(10000);
        refresh(strip);
        assertEquals("这一步结束了：那一句没了", "任务清单 0/1 完成  当前：甲", summary(strip));

        // 清单没变、只是换了一个动作：也要换字（动作名在重绘签名里）
        CountDownLatch typeStarted = new CountDownLatch(1), typeRelease = new CountDownLatch(1);
        Thread type = stepInFlight(tab, "type", typeStarted, typeRelease);
        try {
            assertTrue(typeStarted.await(10, TimeUnit.SECONDS));
            refresh(strip);
            assertEquals("任务清单 0/1 完成  当前：甲 · 浏览器操作中：type", summary(strip));
        } finally { typeRelease.countDown(); }
        type.join(10000);
    }

    @Test public void withAnEmptyListTheStripStaysHiddenHoweverBusyTheBrowserIs() throws Exception {
        SessionManager m = open();
        SessionHandle h = m.createSession("没有清单");
        m.activateSession(h);
        BrowserTabHandle tab = new BrowserTabHandle();
        m.plugins().browserManager().bindTabHandle(h.id, tab);
        TaskStrip strip = strip(m, tmp.getRoot().toPath().resolve("jar"));
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread click = stepInFlight(tab, "click", started, release);
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertEquals("插件管理器那一边确实看得到这一步", "click", m.browserInFlight(h).label());
            refresh(strip);
            assertFalse("清单空着：任务条照旧不显示", fx(() -> strip.isVisible()));
            assertEquals("", summary(strip));
        } finally { release.countDown(); }
        click.join(10000);
        assertNull("结束了就没了", m.browserInFlight(h));
    }

    /** 会话没建过浏览器工具（没有登记句柄）、或者会话管理器没挂插件：都当作浏览器不在动作，不报错 */
    @Test public void sessionsWithoutBrowserToolsReportNoStepInFlight() throws Exception {
        SessionManager m = open();
        SessionHandle h = m.createSession("没动过浏览器");
        m.activateSession(h);
        assertNull(m.browserInFlight(h));
        assertNull(m.browserInFlight(null));
        Path bare = tmp.newFolder("bare").toPath();
        SessionManager plain = new SessionManager(NOBODY, Config.load(bare), bare,
                WorkspaceManager.load(bare), ModelManager.load(bare),
                new ArrayList<Skill>(), null, null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
        };
        try {
            SessionHandle untouched = plain.createSession("没挂插件");
            assertNotNull(untouched);
            assertNull("没挂插件管理器", plain.browserInFlight(untouched));
        } finally { plain.shutdown(); }
    }
}
