package com.minion.gui.command;

import com.minion.gui.session.SessionHandle;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 输入舱按钮改为命令驱动（2026-11-28）：/model 与 /auto、/full、/default 经 SessionControls 落到会话管理器。
 *  这里用假的 SessionControls 验证分发器自己的部分；真接线见 SessionManagerCommandControlsTest。 */
public class CommandDispatcherSessionControlsTest {
    /** 记录调用过程的假开关 */
    private static final class FakeControls implements CommandDispatcher.SessionControls {
        final List<String> switchedTo = new ArrayList<String>();
        final List<String> permissions = new ArrayList<String>();
        @Override public List<String> models() { return Arrays.asList("deepseek-v4-flash", "qwen3-max"); }
        @Override public String currentModel(SessionHandle h) { return "deepseek-v4-flash"; }
        @Override public String switchModel(SessionHandle h, String name) { switchedTo.add(name); return "已切换为：" + name; }
        @Override public String setPermission(String choice) { permissions.add(choice); return "对话权限：" + choice; }
    }

    @Test public void modelWithoutArgumentsListsWhatIsAvailable() {
        String text = new CommandDispatcher().sessionControls(new FakeControls()).dispatch(null, "/model");
        assertTrue(text, text.contains("当前模型：deepseek-v4-flash"));
        assertTrue(text, text.contains("deepseek-v4-flash、qwen3-max"));
        assertTrue(text, text.contains("/model <模型名>"));
    }

    @Test public void modelWithArgumentsHandsTheWholeNameToTheSession() {
        FakeControls controls = new FakeControls();
        CommandDispatcher dispatcher = new CommandDispatcher().sessionControls(controls);
        assertEquals("已切换为：qwen3-max", dispatcher.dispatch(null, "/model qwen3-max"));
        assertEquals("已切换为：my model", dispatcher.dispatch(null, "/model my model"));
        assertEquals("显示名里的空格不会被截断", Arrays.asList("qwen3-max", "my model"), controls.switchedTo);
        assertEquals("中文别名等价", "已切换为：qwen3-max", dispatcher.dispatch(null, "/模型 qwen3-max"));
        assertEquals(Arrays.asList("qwen3-max", "my model", "qwen3-max"), controls.switchedTo);
    }

    @Test public void permissionCommandsMapToTheThreeConversationLevels() {
        FakeControls controls = new FakeControls();
        CommandDispatcher dispatcher = new CommandDispatcher().sessionControls(controls);
        assertEquals("对话权限：auto", dispatcher.dispatch(null, "/auto"));
        assertEquals("对话权限：full", dispatcher.dispatch(null, "/full"));
        assertEquals("对话权限：default", dispatcher.dispatch(null, "/default"));
        assertEquals("对话权限：auto", dispatcher.dispatch(null, "/自动审批"));
        assertEquals("对话权限：full", dispatcher.dispatch(null, "/完全授权"));
        assertEquals("对话权限：default", dispatcher.dispatch(null, "/逐次确认"));
        assertEquals(Arrays.asList("auto", "full", "default", "auto", "full", "default"), controls.permissions);
    }

    @Test public void withoutWiringTheCommandsSaySoInsteadOfPretending() {
        CommandDispatcher dispatcher = new CommandDispatcher();
        assertTrue(dispatcher.dispatch(null, "/model").contains("未接线"));
        assertTrue(dispatcher.dispatch(null, "/model x").contains("未接线"));
        assertTrue(dispatcher.dispatch(null, "/auto").contains("未接线"));
        assertTrue(dispatcher.dispatch(null, "/full").contains("未接线"));
        assertTrue(dispatcher.dispatch(null, "/default").contains("未接线"));
    }

    @Test public void helpListsTheNewCommandsSoThePaletteGetsThemToo() {
        String help = new CommandDispatcher().dispatch(null, "/help");
        assertTrue(help, help.contains("/model [模型名]"));
        assertTrue(help, help.contains("/auto "));
        assertTrue(help, help.contains("/full "));
        assertTrue(help, help.contains("/default "));
        List<String> names = new ArrayList<String>();
        for (String[] entry : CommandDispatcher.helpCatalog()) {
            names.add(entry[0]);
            if (Arrays.asList("/model", "/auto", "/full", "/default").contains(entry[0]))
                assertFalse(entry[0] + " 没有说明", entry[1].trim().isEmpty());
        }
        assertTrue(names.toString(), names.containsAll(Arrays.asList("/model", "/auto", "/full", "/default")));
    }
}
