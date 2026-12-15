package com.minion.gui;

import com.minion.core.agent.TaskState;
import org.junit.Test;
import static org.junit.Assert.*;

/** 内网浏览器方案 BR14 / P2-4：运行页上，经 subagent_type=browser 派出去的子 Agent 那一行要说它是浏览器子 Agent，详情里留出浏览器步骤的位置
 *  （纯函数部分，不需要 JavaFX 工具包）。这里的用例只用派发之前就有的入口（`Row.child` 只带一个参数的版本），为的是能在旧代码上原样跑出红：
 *  以前哪种子 Agent 的行都写「[子Agent …]」。 */
public class WorkspaceRuntimePaneBrowserRowTest {
    private static TaskState.Child child(String type, String status) {
        TaskState.Child c = new TaskState.Child();
        c.id = "01234567-abcd"; c.assignment = "打开 OA 查本周待办"; c.status = status; c.mode = "worker"; c.model = "model";
        c.subagentType = type;
        return c;
    }

    @Test public void aBrowserChildSaysSoInItsRow() {
        WorkspaceRuntimePane.Row row = WorkspaceRuntimePane.Row.child(child("browser", "running"));
        assertEquals("01234567  [浏览器子Agent running]  打开 OA 查本周待办", row.label);
        assertTrue(row.detail, row.detail.startsWith("类型: 浏览器子 Agent\nID: 01234567-abcd\n状态: running\n模式: worker\n模型: model\n浏览器: 还没有动过页面\n"));
        assertTrue("没有步骤就不列", !row.detail.contains("最近步骤"));
        assertTrue("后面几行和别的子 Agent 一样", row.detail.endsWith("\n结果:\n\n记录: "));
    }

    @Test public void anyOtherChildLooksExactlyAsBefore() {
        WorkspaceRuntimePane.Row plain = WorkspaceRuntimePane.Row.child(child(null, "running"));
        assertEquals("01234567  [子Agent running]  打开 OA 查本周待办", plain.label);
        assertEquals("类型: 子 Agent\nID: 01234567-abcd\n状态: running\n模式: worker\n模型: model\n结果:\n\n记录: ", plain.detail);
        WorkspaceRuntimePane.Row named = WorkspaceRuntimePane.Row.child(child("reviewer", "returned_needs_review"));
        assertEquals("01234567  [子Agent returned_needs_review]  打开 OA 查本周待办", named.label);
        assertTrue("不是 browser 的定义名不改标签", named.detail.startsWith("类型: 子 Agent\n"));
    }
}
