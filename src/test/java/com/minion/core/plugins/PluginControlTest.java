package com.minion.core.plugins;

import com.minion.core.tools.db.DataSourceConfig;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** 内置工具插件与包插件统一命令入口的行为契约。 */
public class PluginControlTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void builtinEnableUsesRealToolPluginState() throws Exception {
        ToolPluginManager tools = new ToolPluginManager(ToolStore.load(tmp.getRoot().toPath()));
        PluginInstaller packages = new PluginInstaller(tmp.getRoot().toPath(),
                new PluginMarketplace(tmp.getRoot().toPath()));
        PluginControl control = new PluginControl(packages, tools);
        assertTrue(control.isBuiltin("mysql"));
        assertFalse(control.isBuiltin("missing"));
        assertTrue(control.builtinHealth("mysql").contains("停用"));
        assertNull(control.builtinHealth("missing"));
        assertNull(control.setBuiltinEnabled("missing", true));

        String unconfigured = control.setBuiltinEnabled("mysql", true);
        assertTrue(unconfigured, unconfigured.contains("尚未完成必要配置"));
        assertFalse(tools.plugin("mysql").enabled());
        tools.dbPlugin("mysql").addDataSource(
                new DataSourceConfig("local", "jdbc:mysql://127.0.0.1/test", "u", "p"));
        assertTrue(control.setBuiltinEnabled("mysql", true).contains("已启用内置工具插件"));
        assertTrue(tools.enabled("mysql"));
        assertTrue(control.builtinHealth("mysql").contains("启用"));
        assertEquals(6, control.builtinHealth().size());
        assertTrue(control.setBuiltinEnabled("mysql", false).contains("已停用"));
        assertFalse(tools.enabled("mysql"));
    }
}
