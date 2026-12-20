package com.minion.gui.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.computeruse.ComputerUseConfig;
import com.minion.core.tools.plugin.DbPlugin;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolStore;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 设置窗「插件与工具」页每行的配置入口（2026-12-07 W4）：以前除数据库和 ssh 外的行全走 else 打开浏览器配置框，
 * 点「计算机使用」的「配置」弹出来的是浏览器设置。弹窗入口换成记录器，不开真窗口。
 */
public class ToolsPaneTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        return f.get(30, TimeUnit.SECONDS);
    }

    /** 记录点的是哪一个弹窗 */
    private static final class Recorder implements ToolsPane.Dialogs {
        final List<String> opened = new ArrayList<String>();
        ComputerUseConfig infoConfig;
        @Override public void browserConfig(Window owner, ToolPluginManager plugins) { opened.add("browser"); }
        @Override public void computerUseInfo(Window owner, ComputerUseConfig config) {
            opened.add("computerUse");
            infoConfig = config;
        }
    }

    private static ToolPlugin fake(final String id) {
        return new ToolPlugin() {
            @Override public String id() { return id; }
            @Override public String displayName() { return id; }
            @Override public String statusText() { return ""; }
            @Override public boolean canEnable() { return true; }
            @Override public boolean enabled() { return false; }
            @Override public void setEnabled(boolean on) { }
            @Override public List<Tool> createTools(ToolContext ctx) { return new ArrayList<Tool>(); }
        };
    }

    @Test public void theComputerUseRowOpensItsOwnInfoNotTheBrowserDialog() throws Exception {
        Path dir = tmp.newFolder("tools").toPath();
        final ToolPluginManager plugins = new ToolPluginManager(ToolStore.load(dir));
        final Recorder recorder = new Recorder();
        fx(() -> {
            VBox root = (VBox) ToolsPane.build(plugins, null, recorder);
            // 行顺序：浏览器 / mysql / postgresql / oracle / ssh / 计算机使用
            assertEquals(6, root.getChildren().size());
            HBox computerUse = (HBox) root.getChildren().get(5);
            assertEquals("计算机使用（屏幕/鼠标/键盘/窗口）", ((Label) computerUse.getChildren().get(1)).getText());
            HBox area = (HBox) computerUse.getChildren().get(3);
            assertEquals("这一行只有一个「说明」按钮", 1, area.getChildren().size());
            Button info = (Button) area.getChildren().get(0);
            assertEquals("说明", info.getText());
            info.fire();
            assertEquals("点「说明」不开浏览器配置框", Arrays.asList("computerUse"), recorder.opened);
            assertSame("说明里显示的是当前生效的参数", plugins.store().computerUseConfig(), recorder.infoConfig);
            assertFalse("计算机使用没有前置配置，「启用」不置灰", ((CheckBox) computerUse.getChildren().get(0)).isDisabled());

            // 浏览器行照旧
            Button cfg = (Button) ((HBox) ((HBox) root.getChildren().get(0)).getChildren().get(3)).getChildren().get(0);
            assertEquals("配置", cfg.getText());
            cfg.fire();
            assertEquals(Arrays.asList("computerUse", "browser"), recorder.opened);

            // 数据库与 ssh 行不变：下拉框 + 管理按钮
            for (int i = 1; i <= 4; i++) {
                List<Node> controls = ((HBox) ((HBox) root.getChildren().get(i)).getChildren().get(3)).getChildren();
                assertTrue(controls.get(0) instanceof ComboBox);
                Button manage = (Button) controls.get(1);
                assertEquals(i == 4 ? "连接管理" : "数据源管理", manage.getText());
            }
            assertEquals("数据库与 ssh 的按钮不在这里开弹窗", 2, recorder.opened.size());
            return null;
        });
    }

    @Test public void configEntryIsDecidedByPluginIdAndUnknownPluginsGetNone() throws Exception {
        Path dir = tmp.newFolder("entry").toPath();
        ToolPluginManager plugins = new ToolPluginManager(ToolStore.load(dir));
        DbPlugin mysql = plugins.dbPlugin("mysql");
        assertEquals(ToolsPane.ConfigEntry.DATA_SOURCE_MANAGE, ToolsPane.configEntry(mysql, mysql));
        assertEquals(ToolsPane.ConfigEntry.SSH_MANAGE, ToolsPane.configEntry(plugins.plugin("ssh"), null));
        assertEquals(ToolsPane.ConfigEntry.BROWSER_CONFIG, ToolsPane.configEntry(plugins.plugin("browser"), null));
        assertEquals(ToolsPane.ConfigEntry.COMPUTER_USE_INFO, ToolsPane.configEntry(plugins.plugin("computerUse"), null));
        // 不认识的插件：没有配置入口（以前会拿浏览器的配置框顶上）
        assertEquals(ToolsPane.ConfigEntry.NONE, ToolsPane.configEntry(fake("team-mcp"), null));
        assertEquals(ToolsPane.ConfigEntry.NONE, ToolsPane.configEntry(null, null));
    }

    @Test public void infoContentShowsEffectiveValuesAndHowToChangeThem() throws Exception {
        ComputerUseConfig config = new ComputerUseConfig();
        config.maxScreenshotEdge = 2000;
        config.maxActionsPerSession = 50;
        config.multiMonitorEnabled = true;
        String text = fx(() -> allText(ComputerUseInfoDialog.content(config)));
        assertTrue(text, text.contains("2000 px"));
        assertTrue(text, text.contains("50 次"));
        assertTrue(text, text.contains("开启"));
        assertTrue(text, text.contains("tools.json"));
        assertTrue(text, text.contains("确认"));
        assertTrue("说明里要显示操控边框提示默认开启及颜色约定：" + text,
                text.contains("操控边框提示") && text.contains("琥珀橙") && text.contains("青蓝"));
        // 越界值按安全值显示，与工具实际用的是同一套口径
        ComputerUseConfig broken = new ComputerUseConfig();
        broken.maxScreenshotEdge = 100000;
        broken.maxActionsPerSession = -3;
        String safe = fx(() -> allText(ComputerUseInfoDialog.content(broken)));
        assertTrue(safe, safe.contains("1280 px"));
        assertTrue(safe, safe.contains("不限"));
        assertTrue(safe, safe.contains("关闭"));
        ComputerUseConfig noBorder = new ComputerUseConfig();
        noBorder.borderOverlayEnabled = false;
        String borderOff = fx(() -> allText(ComputerUseInfoDialog.content(noBorder)));
        assertTrue("关闭边框开关时说明里明确显示关闭：" + borderOff, borderOff.contains("关闭（不显示桌面操控边框）"));
    }

    /** 没装 Chrome 的机器：探测函数回答「什么都没探到」 */
    private static com.minion.core.tools.browser.ChromeLauncher.Detection nothing() {
        return com.minion.core.tools.browser.ChromeLauncher.detect(new com.minion.core.tools.browser.ChromeLauncher.Probes() {
            @Override public boolean isFile(String path) { return false; }
            @Override public String env(String name) { return null; }
            @Override public String property(String name) { return null; }
            @Override public String registry(String key, String value) { return null; }
            @Override public List<String> directories(String dir) { return new ArrayList<String>(); }
        });
    }

    /** 有上限地等条件成立（在测试线程上轮询，不占 FX 线程；到上限让断言失败，不是按时间蒙） */
    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(20);
        }
        fail("等不到：" + what);
    }

    private static Object[] browserRow(ToolPluginManager plugins, ToolsPane.ChromeDetector detector) throws Exception {
        return fx(() -> {
            VBox root = (VBox) ToolsPane.build(plugins, null, new Recorder(), detector);
            HBox row = (HBox) root.getChildren().get(0);
            return new Object[]{row.getChildren().get(0), row.getChildren().get(2)};
        });
    }

    /** 内网浏览器方案 BR11：浏览器行路径空着时「启用」不置灰；点了先在后台探测本机 Chrome，探到就填上路径并启用（落盘） */
    @Test public void enablingTheBrowserRowWithNoPathDetectsChromeFirstAndFillsItIn() throws Exception {
        Path dir = tmp.newFolder("autodetect").toPath();
        ToolPluginManager plugins = new ToolPluginManager(ToolStore.load(dir));
        com.minion.core.tools.plugin.BrowserPlugin browser = (com.minion.core.tools.plugin.BrowserPlugin) plugins.plugin("browser");
        browser.setEnabled(false);   // 模拟用户在出厂开启后手动关闭，再验证“点击启用先探测”
        Object[] controls = browserRow(plugins, () -> com.minion.core.tools.browser.ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", "109.0.5414.120"));
        final CheckBox box = (CheckBox) controls[0];
        final Label status = (Label) controls[1];
        assertEquals("", browser.config().path);
        fx(() -> { assertFalse("路径空着也不置灰：点了会自动探测", box.isDisabled()); return null; });
        fx(() -> { assertTrue("悬停说明讲了会自动探测", box.getTooltip() != null && box.getTooltip().getText().contains("自动探测") && box.getTooltip().getText().contains("配置")); return null; });
        fx(() -> { box.fire(); return null; });
        eventually("探到之后启用", () -> browser.enabled());
        fx(() -> {
            assertTrue("开关显示成已启用", box.isSelected());
            assertEquals("C:\\Chrome\\chrome.exe", browser.config().path);
            assertTrue("状态文案是端口，不再是「未配置」: " + browser.statusText(), browser.statusText().startsWith("端口 "));
            assertEquals(browser.statusText(), status.getText());
            return null;
        });
        String saved = new String(java.nio.file.Files.readAllBytes(dir.resolve("tools.json")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(saved, saved.contains("\"enabled\": true") && saved.contains("chrome.exe"));
    }

    /** 探不到：这一行保持没启用、开关回到没勾、状态文案说去「配置」选择，还能再点；之后路径被填上，提示就没了 */
    @Test public void whenNoChromeIsFoundTheBrowserRowStaysOffAndSaysSo() throws Exception {
        Path dir = tmp.newFolder("nodetect").toPath();
        ToolPluginManager plugins = new ToolPluginManager(ToolStore.load(dir));
        com.minion.core.tools.plugin.BrowserPlugin browser = (com.minion.core.tools.plugin.BrowserPlugin) plugins.plugin("browser");
        browser.setEnabled(false);
        Object[] controls = browserRow(plugins, ToolsPaneTest::nothing);
        final CheckBox box = (CheckBox) controls[0];
        final Label status = (Label) controls[1];
        fx(() -> { box.fire(); return null; });
        eventually("提示没探到", () -> browser.statusText().contains("没探测到 Chrome"));
        fx(() -> {
            assertFalse("没探到就不启用", browser.enabled());
            assertFalse("开关回到没勾", box.isSelected());
            assertTrue(status.getText(), status.getText().contains("没探测到 Chrome") && status.getText().contains("配置"));
            assertFalse("仍然可以再点", box.isDisabled());
            return null;
        });
        browser.config().path = "D:\\chrome.exe";
        assertEquals("路径填上之后提示消失", "端口 9222", browser.statusText());
    }

    /** 探测还在跑的这一会儿，这一行不能显示成已启用（探不到的话会先闪成勾上再弹回）；探到之后才勾上 */
    @Test public void whileTheProbeIsRunningTheRowIsNotShownAsEnabled() throws Exception {
        Path dir = tmp.newFolder("probing").toPath();
        ToolPluginManager plugins = new ToolPluginManager(ToolStore.load(dir));
        com.minion.core.tools.plugin.BrowserPlugin browser = (com.minion.core.tools.plugin.BrowserPlugin) plugins.plugin("browser");
        browser.setEnabled(false);
        // 用闩锁把探测函数卡在半路：测试看完中间态再放行（有上限地等，不按时间蒙）
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Object[] controls = browserRow(plugins, () -> {
            entered.countDown();
            try { release.await(15, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            return com.minion.core.tools.browser.ChromeLauncher.Detection.known("C:\\Chrome\\chrome.exe", "109.0.5414.120");
        });
        final CheckBox box = (CheckBox) controls[0];
        final Label status = (Label) controls[1];
        fx(() -> { box.fire(); return null; });
        assertTrue("探测函数被调用", entered.await(15, java.util.concurrent.TimeUnit.SECONDS));
        try {
            fx(() -> {
                assertFalse("探测期间开关不显示成已启用", box.isSelected());
                assertEquals("正在探测本机的 Chrome…", status.getText());
                return null;
            });
        } finally { release.countDown(); }
        eventually("探到之后启用", () -> browser.enabled());
        fx(() -> { assertTrue("探到之后开关才勾上", box.isSelected()); return null; });
    }

    private static String allText(Node node) {
        StringBuilder sb = new StringBuilder();
        collect(node, sb);
        return sb.toString();
    }

    private static void collect(Node node, StringBuilder out) {
        if (node instanceof Label) out.append(((Label) node).getText()).append('\n');
        if (node instanceof Parent)
            for (Node child : ((Parent) node).getChildrenUnmodifiable()) collect(child, out);
    }
}
