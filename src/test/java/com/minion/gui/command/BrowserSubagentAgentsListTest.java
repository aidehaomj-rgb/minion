package com.minion.gui.command;

import com.minion.core.agent.AgentDefinitions;
import org.junit.Test;

import java.util.ArrayList;

import static org.junit.Assert.*;

/** 内网浏览器方案 BR12：/agents 的子代理清单和 /agents 用到的来源标签 */
public class BrowserSubagentAgentsListTest {

    /** 内置的 browser 子代理只在浏览器插件启用时列进 /agents，带上工具白名单和 /browser 的用法；另外三个内置的照旧 */
    @Test public void theBrowserSubagentIsListedOnlyWhileTheBrowserPluginIsOn() {
        String off = CommandDispatcher.agentsText(new ArrayList<AgentDefinitions.Definition>(), false);
        assertTrue(off, off.contains("[内置] general-purpose — 通用子代理，完整工具集")
                && off.contains("[内置] Explore — 只读调查（不改文件）") && off.contains("[内置] Plan — 只读规划"));
        assertFalse("插件没启用就不列 browser", off.contains("browser"));
        String on = CommandDispatcher.agentsText(new ArrayList<AgentDefinitions.Definition>(), true);
        assertTrue(on, on.contains("\n  [内置] browser — 浏览器专用子代理")
                && on.contains("（tools: Browser,BrowserAction,BrowserEval,BrowserScreenshot,BrowserDebug,Read；/browser <任务> 直接交给它）"));
        assertTrue("排在另外三个内置的后面", on.indexOf("[内置] Plan") < on.indexOf("[内置] browser"));
    }

    /** 来源标签：内置 / 项目 / 插件 */
    @Test public void builtinIsItsOwnSourceLabel() {
        assertEquals("内置", CommandDispatcher.sourceLabel(AgentDefinitions.SOURCE_BUILTIN));
        assertEquals("项目", CommandDispatcher.sourceLabel(AgentDefinitions.SOURCE_PROJECT));
        assertEquals("项目", CommandDispatcher.sourceLabel(null));
        assertEquals("插件 demo", CommandDispatcher.sourceLabel(AgentDefinitions.pluginSource("demo")));
    }
}
