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
        volatile String detailText;
        volatile CountDownLatch detailLatch;
        final List<String> approvals = Collections.synchronizedList(new ArrayList<String>());
        @Override public String chooseArchive(Window owner) { return null; }
        @Override public boolean approve(Window owner, String plugin, String text) {
            approvals.add(plugin + "\n" + text);
            return approve;
        }
        @Override public void detail(Window owner, String plugin, String text) {
            detailText = plugin + "\n" + text;
            if (detailLatch != null) detailLatch.countDown();
        }
        @Override public boolean confirm(Window owner, String title, String message) { return confirm; }
        @Override public boolean markets(Window owner, PluginBridge bridge) { return false; }
    }

    private SessionManager manager;
    private ToolPluginManager plugins;
    private Path jar;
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
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", name);
        manifest.addProperty("version", version);
        manifest.addProperty("description", "测试插件");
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
            writePlugin(market.resolve("demo"), "demo", version);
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

    /** 线程哨兵：包着真桥。除只读内存的方法与 reload 外，哪个读盘的方法在界面线程上调了就记下来 */
    private PluginBridge guarded(final PluginBridge real) {
        return (PluginBridge) Proxy.newProxyInstance(PluginBridge.class.getClassLoader(),
                new Class<?>[]{PluginBridge.class}, (proxy, method, args) -> {
                    if (!OFF_FX_EXEMPT.contains(method.getName()) && Platform.isFxApplicationThread())
                        violations.add(method.getName());
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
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
