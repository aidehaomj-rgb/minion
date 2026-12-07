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
        // 越界值按安全值显示，与工具实际用的是同一套口径
        ComputerUseConfig broken = new ComputerUseConfig();
        broken.maxScreenshotEdge = 100000;
        broken.maxActionsPerSession = -3;
        String safe = fx(() -> allText(ComputerUseInfoDialog.content(broken)));
        assertTrue(safe, safe.contains("1280 px"));
        assertTrue(safe, safe.contains("不限"));
        assertTrue(safe, safe.contains("关闭"));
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
