package com.minion.gui.plugin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import static org.junit.Assert.*;

/**
 * 设置页「插件与工具」（2026-12-07 W9）：内置工具插件与包插件同屏；启停经 PluginControl 落盘并对会话生效；
 * 卸载 / 回退之后列表跟着刷新；首次启用带可执行能力的插件弹审批；读盘的方法没有一个是在界面线程上调的；
 * 全程界面线程上不抛异常。
 *
 * <p>用的是真的装配方（{@code SessionManager#pluginBridge()}）和真的安装器：桥的外面裹一层线程哨兵，
 * 记下哪些读盘的方法被界面线程调了。
 */
public class PluginManagerPaneFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        try {
            return f.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {   // 界面线程上的断言失败原样抛出，报出来就是那一行
            Throwable cause = e.getCause();
            if (cause instanceof AssertionError) throw (AssertionError) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    private static void fx(Runnable r) throws Exception {
        fx(() -> {
            r.run();
            return null;
        });
    }

    /** 只读内存、不读盘的三个方法，界面线程上调是允许的；reload 自己会挪线程 */
    private static final List<String> OFF_FX_EXEMPT = Collections.unmodifiableList(
            Arrays.asList("lastInstalled", "pending", "approvalText", "reload"));

    /** 弹窗入口的记录器：审批与确认按开关走，不开真窗口 */
    private static final class Recorder implements PluginPackagesPane.Dialogs {
        volatile boolean approve = true;
        volatile boolean confirm = true;
        /** 「安装离线包」选到的文件；null = 取消 */
        volatile String archive;
        volatile String detailText;
        volatile CountDownLatch detailLatch;
        final List<String> approvals = Collections.synchronizedList(new ArrayList<String>());
        /** 详情窗弹了几次（每次一行） */
        final List<String> details = Collections.synchronizedList(new ArrayList<String>());
        @Override public String chooseArchive(Window owner) { return archive; }
        @Override public boolean approve(Window owner, String plugin, String text) {
            approvals.add(plugin + "\n" + text);
            return approve;
        }
        @Override public void detail(Window owner, String plugin, String text) {
            detailText = plugin + "\n" + text;
            details.add(detailText);
            if (detailLatch != null) detailLatch.countDown();
        }
        /** 最近一次确认弹窗的文字（卸载说明里要指明怎么清数据目录，WP16 第 5 条） */
        volatile String confirmText;
        @Override public boolean confirm(Window owner, String title, String message) {
            confirmText = message;
            return confirm;
        }
        @Override public boolean markets(Window owner, PluginBridge bridge) { return false; }
        /** WP16：「配置…」弹过几次（每次记插件名）；不开真窗口，按 configResult 回报 */
        volatile boolean configResult;
        final List<String> configs = Collections.synchronizedList(new ArrayList<String>());
        @Override public void config(Window owner, String plugin, PluginBridge bridge,
                java.util.function.Consumer<Boolean> onDone) {
            configs.add(plugin);
            onDone.accept(configResult);
        }
    }

    /** 测试里临时卡住某些后台方法的闸门（同一个方法按调用先后各卡一道）：用来把后台步骤的先后顺序排确定 */
    private final java.util.Map<String, java.util.concurrent.BlockingQueue<CountDownLatch>> gates =
            Collections.synchronizedMap(new java.util.HashMap<String, java.util.concurrent.BlockingQueue<CountDownLatch>>());
    /** 桥的每个方法被调过几次（后台线程进入方法之前先计数） */
    private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> calls =
            Collections.synchronizedMap(new java.util.HashMap<String, java.util.concurrent.atomic.AtomicInteger>());

    private SessionManager manager;
    private ToolPluginManager plugins;
    private Path jar;
    /** 当前用例里 demo 的用户配置声明（null = 不声明） */
    private String demoUserConfig;
    private final List<String> violations = Collections.synchronizedList(new ArrayList<String>());
    private final List<Throwable> fxErrors = Collections.synchronizedList(new ArrayList<Throwable>());
    private final Recorder recorder = new Recorder();

    @After public void tearDown() throws Exception {
        if (manager != null) manager.shutdown();
        fx(() -> Thread.currentThread().setUncaughtExceptionHandler(null));   // 还给后面的用例默认行为
        assertTrue("读盘的方法在界面线程上调了: " + violations, violations.isEmpty());
        assertTrue("界面线程上抛了异常: " + fxErrors, fxErrors.isEmpty());
    }

    // ==================== 夹具 ====================

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 一个带全套声明的测试插件目录：技能 / 子代理 / 命令 / 脚本工具 / Hook / MCP */
    private static void writePlugin(Path dir, String name, String version) throws Exception {
        writePlugin(dir, name, version, null);
    }

    /** 同上；userConfig 非 null 时 manifest 里带上这份用户配置声明（能力补齐 WP16） */
    private static void writePlugin(Path dir, String name, String version, String userConfig) throws Exception {
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", name);
        manifest.addProperty("version", version);
        manifest.addProperty("description", "测试插件");
        if (userConfig != null) manifest.add("userConfig", JsonParser.parseString(userConfig));
        manifest.add("mcpServers", JsonParser.parseString(
                "{\"echo\":{\"command\":\"cmd\",\"args\":[\"/c\",\"echo\",\"hi\"]}}"));
        write(dir.resolve(".minion-plugin/plugin.json"), manifest.toString());
        write(dir.resolve("skills/x/SKILL.md"), "---\nname: x\ndescription: 技能说明\n---\n技能正文\n");
        write(dir.resolve("commands/hello.md"), "这是 " + name + " 的命令，输出一句话。\n");
        write(dir.resolve("agents/helper.md"), "---\nname: helper\ndescription: 帮手\ntools: Read\n---\n你是帮手。\n");
        write(dir.resolve("tools/stamp.json"), "{\"name\":\"stamp\",\"description\":\"打标记\",\"runtime\":\"cmd\","
                + "\"entry\":\"scripts/stamp.cmd\",\"timeoutSeconds\":30,"
                + "\"parameters\":{\"type\":\"object\",\"properties\":{}}}");
        write(dir.resolve("scripts/stamp.cmd"), "@echo off\r\necho {\"ok\":true,\"output\":\"done\"}\r\n");
        write(dir.resolve("hooks/hooks.json"), "{\"hooks\":{\"PreToolUse\":[{\"matcher\":\"Bash\",\"hooks\":"
                + "[{\"type\":\"command\",\"command\":\"echo demo-hook\"}]}]}}");
    }

    /** 一个 jar 目录：登记一个本地目录市场（demo 与 extra 都带全套声明），把 demo 的指定版本依次装上，建好装配方 */
    private void jarWith(String... versions) throws Exception {
        jar = tmp.newFolder("jar").toPath();
        Path market = tmp.newFolder("market").toPath();
        writePlugin(market.resolve("extra"), "extra", "1.0.0");
        new PluginMarketplace(jar).add("local", "directory", market.toString());
        PluginInstaller installer = new PluginInstaller(jar, new PluginMarketplace(jar));
        for (String version : versions) {
            writePlugin(market.resolve("demo"), "demo", version, demoUserConfig);
            String installed = installer.install("demo");
            assertTrue(installed, installed.startsWith("已安装 demo@" + version));
        }
        plugins = new ToolPluginManager(ToolStore.load(tmp.newFolder("tools").toPath()));
        manager = new SessionManager(new ConfirmUi() {
            @Override public Decision ask(String message) { return Decision.APPROVE; }
        }, Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar),
                new ArrayList<Skill>(), plugins, null);
        // 界面线程上没被接住的异常都记下来（界面线程跨用例共用，每个用例重新指到自己的清单上）
        fx(() -> Thread.currentThread().setUncaughtExceptionHandler((t, e) -> fxErrors.add(e)));
    }

    /**
     * 线程哨兵：包着真桥。除只读内存的方法与 reload 外，哪个读盘的方法在界面线程上调了就记下来；
     * 进方法之前先计数，测试用 {@link #arm} 给它设的闸门也在这里等
     */
    private PluginBridge guarded(final PluginBridge real) {
        return (PluginBridge) Proxy.newProxyInstance(PluginBridge.class.getClassLoader(),
                new Class<?>[]{PluginBridge.class}, (proxy, method, args) -> {
                    if (!OFF_FX_EXEMPT.contains(method.getName()) && Platform.isFxApplicationThread())
                        violations.add(method.getName());
                    synchronized (calls) {
                        java.util.concurrent.atomic.AtomicInteger counter = calls.get(method.getName());
                        if (counter == null) { counter = new java.util.concurrent.atomic.AtomicInteger(); calls.put(method.getName(), counter); }
                        counter.incrementAndGet();
                    }
                    java.util.concurrent.BlockingQueue<CountDownLatch> queue = gates.get(method.getName());
                    CountDownLatch gate = queue == null ? null : queue.poll();
                    if (gate != null) try { gate.await(30, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 给桥的某个方法设闸：之后它的第 1、2、… 次调用分别卡在这几道闸上（都只在后台线程上调，界面线程上调会卡死） */
    private void arm(String method, CountDownLatch... latches) {
        gates.put(method, new java.util.concurrent.LinkedBlockingQueue<CountDownLatch>(Arrays.asList(latches)));
    }

    private int callsOf(String method) {
        java.util.concurrent.atomic.AtomicInteger counter = calls.get(method);
        return counter == null ? 0 : counter.get();
    }

    private void awaitCalls(String method, int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 30000;
        while (callsOf(method) < expected) {
            if (System.currentTimeMillis() > deadline) fail(method + " 没有在 30 秒内被调到 " + expected + " 次（实际 " + callsOf(method) + "）");
            Thread.sleep(20);
        }
    }

    /** 等到某个条件成立（最多 timeoutMs；不成立就带着说明失败） */
    private static void until(java.util.function.BooleanSupplier satisfied, long timeoutMs, String message) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!satisfied.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) fail(message);
            Thread.sleep(20);
        }
    }

    /** 在界面线程上建好这一页（装配方与安装器都是真的） */
    private PluginManagerPane.Page open(String... versions) throws Exception {
        jarWith(versions);
        final PluginBridge bridge = guarded(manager.pluginBridge());
        PluginManagerPane.Page page = fx(() -> PluginManagerPane.build(plugins, bridge, null, recorder));
        settled(page.packages);
        return page;
    }

    /** 等到在飞的后台步骤数归零（动作在界面线程上同步地把步骤数加上去了，所以不会早退） */
    private static void settled(PluginPackagesPane pane) throws Exception {
        settled(pane::inFlight);
    }

    private static void settled(PluginMarketDialog.View view) throws Exception {
        settled(view::inFlight);
    }

    private static void settled(IntSupplier inFlight) throws Exception {
        long deadline = System.currentTimeMillis() + 30000;
        while (inFlight.getAsInt() != 0) {
            if (System.currentTimeMillis() > deadline) fail("后台步骤没有在 30 秒内做完");
            Thread.sleep(20);
        }
    }

    // ==================== 用例 ====================

    /** WP16：声明了用户配置的插件，行上才有「配置…」；缺必填项时健康检查一栏说明缺什么；表单关下来时报「保存了」才重载 */
    @Test public void theConfigButtonBelongsToPluginsWithUserConfigAndSavingReloads() throws Exception {
        demoUserConfig = "{\"apiKey\":{\"type\":\"string\",\"required\":true,\"sensitive\":true}}";
        PluginManagerPane.Page page = open("1.0.0");
        final PluginPackagesPane pane = page.packages;
        // 对照组：再装一个不带用户配置的插件 extra，重载列表
        assertTrue(new PluginInstaller(jar, new PluginMarketplace(jar)).install("extra").startsWith("已安装 extra@1.0.0"));
        fx(() -> buttonWith(pane.node(), "重载全部").fire());
        settled(pane);
        fx(() -> {
            VBox demo = row(pane, "demo"), extra = row(pane, "extra");
            assertNotNull("声明了用户配置：行上有「配置…」", buttonWith(demo, "配置…"));
            assertNull("没声明的插件没有这个按钮", buttonWith(extra, "配置…"));
            assertTrue("健康检查一栏说明缺什么", allText(demo).contains("健康检查：异常："));
            assertTrue(allText(demo).contains("缺少必填配置: apiKey"));
        });

        // 表单关下来、没有保存改动：不重载
        recorder.configResult = false;
        fx(() -> buttonWith(row(pane, "demo"), "配置…").fire());
        until(() -> recorder.configs.size() == 1, 30_000, "配置表单没有弹出来");
        settled(pane);
        fx(() -> assertEquals(java.util.Collections.singletonList("demo"), recorder.configs));
        fx(() -> assertFalse(pane.statusText(), pane.statusText().startsWith("已保存")));

        // 保存了改动：重载，结果一句话里带着重载说明
        recorder.configResult = true;
        fx(() -> buttonWith(row(pane, "demo"), "配置…").fire());
        until(() -> recorder.configs.size() == 2, 30_000, "配置表单没有第二次弹出来");
        settled(pane);
        fx(() -> assertTrue(pane.statusText(), pane.statusText().startsWith("已保存 demo 的用户配置，已按新配置重载：")));
    }

    @Test public void builtinAndPackagePluginsShareOnePage() throws Exception {
        PluginManagerPane.Page page = open("1.0.0");
        final PluginPackagesPane pane = page.packages;
        fx(() -> {
            VBox content = (VBox) page.node.getContent();
            assertEquals("内置工具插件", ((Label) content.getChildren().get(0)).getText());
            VBox builtins = (VBox) content.getChildren().get(1);
            assertEquals("原来「工具」页的 6 行原样保留", 6, builtins.getChildren().size());
            for (Node line : builtins.getChildren())
                assertTrue("内置插件的每一行还是「启用」开关打头", ((HBox) line).getChildren().get(0) instanceof CheckBox);
            assertEquals("扩展插件包", ((Label) content.getChildren().get(3)).getText());
            assertSame("「扩展插件包」区块就在同一页的下半屏", pane.node(), content.getChildren().get(4));

            VBox row = row(pane, "demo");
            HBox head = (HBox) row.getChildren().get(0);
            assertTrue("安装即启用", ((CheckBox) head.getChildren().get(0)).isSelected());
            assertEquals("demo 1.0.0", ((Label) head.getChildren().get(1)).getText());
            assertEquals("来源：本地目录", ((Label) head.getChildren().get(2)).getText());
            Label contributions = (Label) row.getChildren().get(1);
            assertTrue(contributions.getText(), contributions.getText().startsWith(
                    "贡献：技能 1、子代理 1、命令 1、脚本工具 1、Hook 1、MCP 1"));
            Button approve = buttonWith(row, "项未获批准");
            assertNotNull("Hook / 脚本工具 / MCP 三项没批准，行上要提示", approve);
            assertTrue(approve.getText(), approve.getText().startsWith("3 项未获批准"));
            assertTrue("只装了一个版本，没有可回退的", buttonWith(row, "回退上一版本").isDisabled());
        });
        // 「重载全部」
        fx(() -> buttonWith(pane.node(), "重载全部").fire());
        settled(pane);
        fx(() -> assertTrue(pane.statusText(), pane.statusText().startsWith("已按当前落盘状态重载")));
    }

    @Test public void theSwitchGoesThroughPluginControlAndTakesEffectOnOpenSessions() throws Exception {
        PluginManagerPane.Page page = open("1.0.0");
        final PluginPackagesPane pane = page.packages;
        assertTrue("装载时 /demo:hello 命令在", hasCommand("demo:hello"));

        // 停用：落盘（settings.json 不再有 demo）+ 对会话生效（命令快照里没有它了）+ 列表跟着变
        fx(() -> switchOf(pane, "demo").fire());
        settled(pane);
        fx(() -> {
            assertTrue(pane.statusText(), pane.statusText().startsWith("已停用 demo"));
            assertFalse(switchOf(pane, "demo").isSelected());
        });
        assertFalse("settings.json 里不该再有 demo",
                new String(Files.readAllBytes(jar.resolve(".minion/plugins/settings.json")), StandardCharsets.UTF_8)
                        .contains("\"demo\""));
        assertFalse("停用后命令对所有会话立即生效", hasCommand("demo:hello"));

        // 再启用：带着没批准的 Hook / 脚本工具 / MCP → 弹审批 → 批准 → 重载后待批准项归零
        fx(() -> switchOf(pane, "demo").fire());
        settled(pane);
        assertEquals("启用后弹了一次审批", 1, recorder.approvals.size());
        assertTrue(recorder.approvals.get(0), recorder.approvals.get(0).startsWith("demo\n"));
        assertTrue("审批正文逐项列出要执行什么", recorder.approvals.get(0).contains("echo demo-hook"));
        assertTrue(recorder.approvals.get(0), recorder.approvals.get(0).contains("MCP 服务 echo"));
        fx(() -> {
            assertTrue(pane.statusText(), pane.statusText().startsWith("已批准插件 demo 的 3 项"));
            assertNull("批准之后行上不再有未获批准的提示", buttonWith(row(pane, "demo"), "项未获批准"));
            assertTrue(switchOf(pane, "demo").isSelected());
            assertFalse("按钮都恢复了", buttonWith(pane.node(), "重载全部").isDisable());
        });
        assertTrue("批准后命令回来了", hasCommand("demo:hello"));
    }

    @Test public void decliningTheApprovalLeavesTheCapabilitiesBlocked() throws Exception {
        recorder.approve = false;
        PluginManagerPane.Page page = open("1.0.0");
        final PluginPackagesPane pane = page.packages;
        fx(() -> switchOf(pane, "demo").fire());
        settled(pane);
        fx(() -> switchOf(pane, "demo").fire());
        settled(pane);
        assertEquals(1, recorder.approvals.size());
        fx(() -> {
            assertTrue(pane.statusText(), pane.statusText().startsWith("没有批准 demo"));
            assertNotNull("没批准：行上继续提示", buttonWith(row(pane, "demo"), "项未获批准"));
            assertTrue(switchOf(pane, "demo").isSelected());
        });
    }

    @Test public void uninstallAndRollbackRefreshTheList() throws Exception {
        PluginManagerPane.Page page = open("1.0.0", "1.0.1");
        final PluginPackagesPane pane = page.packages;
        fx(() -> {
            assertEquals("demo 1.0.1", title(pane, "demo"));
            assertFalse("缓存里有 1.0.0，可以回退", buttonWith(row(pane, "demo"), "回退上一版本").isDisabled());
        });

        fx(() -> buttonWith(row(pane, "demo"), "回退上一版本").fire());
        settled(pane);
        fx(() -> {
            assertTrue(pane.statusText(), pane.statusText().startsWith("已回退 demo: 1.0.1 → 1.0.0"));
            assertEquals("列表跟着换成回退后的版本", "demo 1.0.0", title(pane, "demo"));
            assertTrue("回退之后没有更早的版本了", buttonWith(row(pane, "demo"), "回退上一版本").isDisabled());
            assertFalse(buttonWith(pane.node(), "重载全部").isDisable());
        });
        assertEquals("1.0.0", installedVersion("demo"));

        fx(() -> buttonWith(row(pane, "demo"), "卸载").fire());
        settled(pane);
        fx(() -> {
            assertTrue(pane.statusText(), pane.statusText().startsWith("已卸载 demo"));
            assertNull("卸载之后这一行没了", row(pane, "demo"));
            assertTrue(allText(pane.node()).contains("还没有安装扩展插件包"));
            assertFalse(buttonWith(pane.node(), "重载全部").isDisable());
        });
        assertTrue(new PluginInstaller(jar, new PluginMarketplace(jar)).installed().isEmpty());
        assertTrue("卸载的说明里写明数据目录保留、怎么清: " + recorder.confirmText,
                recorder.confirmText.contains("数据目录都保留") && recorder.confirmText.contains("/plugin data purge demo"));
    }

    @Test public void detailListsPermissionsAndEveryExecutable() throws Exception {
        PluginManagerPane.Page page = open("1.0.0");
        final PluginPackagesPane pane = page.packages;
        recorder.detailLatch = new CountDownLatch(1);
        fx(() -> buttonWith(row(pane, "demo"), "查看权限与详情").fire());
        assertTrue("详情没有弹出来", recorder.detailLatch.await(30, TimeUnit.SECONDS));
        assertTrue(recorder.detailText, recorder.detailText.startsWith("demo\n"));
        assertTrue(recorder.detailText, recorder.detailText.contains("来源：本地目录"));
        assertTrue(recorder.detailText, recorder.detailText.contains("权限声明: （没有声明 permissions）"));
        assertTrue(recorder.detailText,
                recorder.detailText.contains("[未获批准] Hook PreToolUse（Bash） — 命令: echo demo-hook"));
        assertTrue(recorder.detailText, recorder.detailText.contains("[未获批准] 脚本工具 plugin_demo_stamp"));
        assertTrue(recorder.detailText, recorder.detailText.contains("[未获批准] MCP 服务 echo"));
    }

    @Test public void marketSourcesCanBeRegisteredAndInstalledFrom() throws Exception {
        jarWith("1.0.0");
        final Path market = tmp.getRoot().toPath().resolve("market");
        final PluginBridge bridge = guarded(manager.pluginBridge());
        final PluginMarketDialog.View view = fx(
                () -> new PluginMarketDialog.View(bridge, () -> market.toString()));
        settled(view);   // 先等市场源清单回来，再选
        fx(() -> view.sources.getSelectionModel().select(0));
        settled(view);
        fx(() -> {
            assertEquals(1, view.sources.getItems().size());
            assertTrue(view.sources.getItems().get(0), view.sources.getItems().get(0).startsWith("local（本地目录）"));
            assertEquals(2, view.plugins.getItems().size());
            assertTrue(view.plugins.getItems().get(0), view.plugins.getItems().get(0).startsWith("demo@1.0.0"));
            assertTrue(view.plugins.getItems().get(1), view.plugins.getItems().get(1).startsWith("extra@1.0.0"));
        });

        // 登记第二个市场源（选目录的入口直接给路径）
        fx(() -> {
            view.nameField.setText("second");
            view.locationField.setText(market.toString());
            view.add.fire();
        });
        settled(view);
        fx(() -> {
            assertTrue(view.note.getText(), view.note.getText().startsWith("已登记市场 second"));
            assertTrue("登记了市场源，关窗要让外面的页重载", view.changed);
            assertEquals(2, view.sources.getItems().size());
        });

        // 从市场装 extra
        fx(() -> {
            view.sources.getSelectionModel().select(0);
        });
        settled(view);
        fx(() -> view.plugins.getSelectionModel().select(1));
        fx(() -> view.install.fire());
        settled(view);
        fx(() -> assertTrue(view.note.getText(), view.note.getText().startsWith("已安装 extra@1.0.0")));
        assertEquals("1.0.0", installedVersion("extra"));

        // 移除刚登记的市场源
        fx(() -> {
            view.sources.getSelectionModel().select(1);
            view.remove.fire();
        });
        settled(view);
        fx(() -> {
            assertTrue(view.note.getText(), view.note.getText().startsWith("已移除市场 second"));
            assertEquals(1, view.sources.getItems().size());
        });
    }

    // ==================== 2026-12-09 审计 P1 #18 ====================

    /** 把一个插件目录打成离线包（插件根就是压缩包的根） */
    private static Path zipOf(Path pluginDir, Path zip) throws Exception {
        List<Path> files = new ArrayList<Path>();
        Files.walk(pluginDir).filter(Files::isRegularFile).sorted().forEach(files::add);
        try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip))) {
            for (Path file : files) {
                out.putNextEntry(new java.util.zip.ZipEntry(pluginDir.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
        return zip;
    }

    /**
     * 导入一个坏包失败之后，不该去问“刚装上的是谁”——那问出来的是上一次装成功的那个插件，
     * 弹出来的是它的审批框。装得好的那一次，审批框弹的才是刚装上的插件
     */
    @Test public void aBrokenArchiveDoesNotOfferApprovalForThePluginInstalledEarlier() throws Exception {
        PluginManagerPane.Page page = open("1.0.0");
        final PluginPackagesPane pane = page.packages;
        recorder.approve = false;   // 两次都不批：刚装上的插件一直带着没批准的可执行能力
        Path good = zipOf(tmp.getRoot().toPath().resolve("market").resolve("extra"),
                tmp.newFolder("zips").toPath().resolve("extra.zip"));
        Path broken = tmp.getRoot().toPath().resolve("zips").resolve("broken.zip");
        Files.write(broken, "这不是 zip".getBytes(StandardCharsets.UTF_8));

        // 装得好的那一次：弹的是刚装上的 extra 的审批框
        recorder.archive = good.toString();
        fx(() -> buttonWith(pane.node(), "安装离线包").fire());
        settled(pane);
        fx(() -> assertTrue(pane.statusText(), pane.statusText().startsWith("没有批准 extra")));
        assertEquals(1, recorder.approvals.size());
        assertTrue(recorder.approvals.get(0), recorder.approvals.get(0).startsWith("extra\n"));
        assertEquals("1.0.0", installedVersion("extra"));

        // 坏包：导入失败，什么都没变，不该再弹 extra 的审批框
        recorder.archive = broken.toString();
        fx(() -> buttonWith(pane.node(), "安装离线包").fire());
        settled(pane);
        fx(() -> assertTrue(pane.statusText(), pane.statusText().startsWith("安装失败")));
        assertEquals("导入失败不该弹先前装好的那个插件的审批框", 1, recorder.approvals.size());

        // 之后再装好一次：审批框照旧弹给刚装上的插件
        recorder.archive = good.toString();
        fx(() -> buttonWith(pane.node(), "安装离线包").fire());
        settled(pane);
        assertEquals(2, recorder.approvals.size());
        assertTrue(recorder.approvals.get(1), recorder.approvals.get(1).startsWith("extra\n"));
    }

    /**
     * 首屏列表比正在做的动作先回来：列表画完不能把按钮放开——动作还在做，放开就能接着点出第二个动作。
     * 用两道闸把顺序排死：首屏列表卡在第一道，重载自己的那次取列表卡在第二道
     */
    @Test public void theFirstListDoesNotUnGreyButtonsWhileAnActionIsStillRunning() throws Exception {
        jarWith("1.0.0");
        final PluginBridge bridge = guarded(manager.pluginBridge());
        final CountDownLatch firstList = new CountDownLatch(1), secondList = new CountDownLatch(1);
        arm("rows", firstList, secondList);
        final PluginManagerPane.Page page = fx(() -> PluginManagerPane.build(plugins, bridge, null, recorder));
        final PluginPackagesPane pane = page.packages;
        awaitCalls("rows", 1);   // 首屏列表已经发出去了（卡着）

        fx(() -> buttonWith(pane.node(), "重载全部").fire());
        // 重载已生效，它自己的那次取列表也发出去了（卡在第二道闸上）：在飞的只剩这两次取列表
        until(() -> callsOf("rows") >= 2 && pane.inFlight() == 2, 30000,
                "重载没有在 30 秒内走到取列表那一步（rows 调用 " + callsOf("rows") + " 次，在飞 " + pane.inFlight() + "）");

        firstList.countDown();   // 首屏列表这时才回来
        until(() -> pane.inFlight() == 1, 30000, "首屏列表没有回来");
        fx(() -> {
            assertEquals("重载自己的那次取列表还没回来", 1, pane.inFlight());
            assertTrue("动作还在做：首屏列表画完不能把按钮放开", buttonWith(pane.node(), "重载全部").isDisable());
            assertTrue(switchOf(pane, "demo").isDisable());
        });

        secondList.countDown();
        settled(pane);
        fx(() -> {
            assertFalse("动作做完了：按钮恢复", buttonWith(pane.node(), "重载全部").isDisable());
            assertFalse(switchOf(pane, "demo").isDisable());
        });
    }

    /** 详情还在取的时候连点几下，只取一次、只弹一个详情窗 */
    @Test public void theDetailButtonIgnoresRepeatedClicksWhileADetailIsPending() throws Exception {
        PluginManagerPane.Page page = open("1.0.0");
        final PluginPackagesPane pane = page.packages;
        final CountDownLatch fetching = new CountDownLatch(1);
        arm("detail", fetching);
        fx(() -> {
            Button detail = buttonWith(row(pane, "demo"), "查看权限与详情");
            detail.fire();
            detail.fire();
            detail.fire();
        });
        awaitCalls("detail", 1);
        // 连点是在界面线程上同步处理的：要是每次都接了，这时候早就有三个线程在取详情了
        long settle = System.currentTimeMillis() + 1500;
        while (System.currentTimeMillis() < settle && callsOf("detail") < 3) Thread.sleep(20);
        assertEquals("详情在取的时候再点不接", 1, callsOf("detail"));

        recorder.detailLatch = new CountDownLatch(1);
        fetching.countDown();
        assertTrue("详情没有弹出来", recorder.detailLatch.await(30, TimeUnit.SECONDS));
        assertEquals("只弹一个详情窗", 1, recorder.details.size());
        assertTrue(recorder.detailText, recorder.detailText.startsWith("demo\n"));
    }

    /** 市场弹窗里有动作在做（登记 git 源要克隆、移除、安装）时关不掉：做完的改动外面的页才看得到 */
    @Test public void aMarketDialogStaysOpenWhileAnActionIsRunning() throws Exception {
        jarWith("1.0.0");
        final PluginBridge bridge = guarded(manager.pluginBridge());
        final CountDownLatch removing = new CountDownLatch(1);
        arm("removeMarket", removing);
        final javafx.scene.control.Dialog<javafx.scene.control.ButtonType> dialog =
                fx(() -> PluginMarketDialog.dialog(null, bridge, () -> null));
        final PluginMarketDialog.View view = PluginMarketDialog.viewOf(dialog);
        settled(view);
        fx(() -> view.sources.getSelectionModel().select(0));
        settled(view);

        fx(() -> view.remove.fire());
        awaitCalls("removeMarket", 1);   // 后台线程已经进了移除、卡在闸上
        fx(() -> {
            javafx.scene.Node close = dialog.getDialogPane().lookupButton(javafx.scene.control.ButtonType.CLOSE);
            assertNotNull(close);
            assertTrue("动作在做：关闭按钮要置灰", close.isDisabled());
            assertFalse("动作在做：关窗请求要拦下", view.allowClose());
            assertTrue(view.note.getText(), view.note.getText().contains("做完再关"));
        });

        removing.countDown();
        settled(view);
        fx(() -> {
            assertFalse("动作做完：关闭按钮恢复", dialog.getDialogPane().lookupButton(
                    javafx.scene.control.ButtonType.CLOSE).isDisabled());
            assertTrue(view.allowClose());
            assertTrue("做完才关窗：外面的页这次能看到改动", view.changed);
        });
    }

    // ==================== 小件 ====================

    private boolean hasCommand(String qualified) {
        for (com.minion.core.plugins.PluginLoader.PluginCommand c : manager.pluginCommandsSnapshot())
            if (qualified.equals(c.qualified())) return true;
        return false;
    }

    private String installedVersion(String name) {
        for (PluginInstaller.Installed i : new PluginInstaller(jar, new PluginMarketplace(jar)).installed())
            if (i.name.equals(name)) return i.version;
        return null;
    }

    /** 某个插件的那一行（没有 = null） */
    private static VBox row(PluginPackagesPane pane, String plugin) {
        for (Node node : descendants(pane.node()))
            if (node instanceof VBox && plugin.equals(node.getUserData())) return (VBox) node;
        return null;
    }

    /** 这一行的「启用」开关 */
    private static CheckBox switchOf(PluginPackagesPane pane, String plugin) {
        return (CheckBox) ((HBox) row(pane, plugin).getChildren().get(0)).getChildren().get(0);
    }

    /** 这一行的「名字 版本」 */
    private static String title(PluginPackagesPane pane, String plugin) {
        return ((Label) ((HBox) row(pane, plugin).getChildren().get(0)).getChildren().get(1)).getText();
    }

    /** 文字里带这段的按钮（没有 = null） */
    private static Button buttonWith(Node root, String part) {
        for (Node node : descendants(root))
            if (node instanceof Button && ((Button) node).getText().contains(part)) return (Button) node;
        return null;
    }

    private static List<Node> descendants(Node node) {
        List<Node> out = new ArrayList<Node>();
        out.add(node);
        if (node instanceof Parent)
            for (Node child : ((Parent) node).getChildrenUnmodifiable()) out.addAll(descendants(child));
        return out;
    }

    private static String allText(Node node) {
        StringBuilder sb = new StringBuilder();
        for (Node n : descendants(node))
            if (n instanceof Label) sb.append(((Label) n).getText()).append('\n');
        return sb.toString();
    }
}
