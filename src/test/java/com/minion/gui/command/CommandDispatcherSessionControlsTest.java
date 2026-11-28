package com.minion.gui.command;

import com.minion.gui.session.SessionHandle;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 输入舱按钮改为命令驱动（2026-11-28）：/model、/auto、/full、/default 与 /new 经 SessionControls 落到会话管理器。
 *  这里用假的 SessionControls 验证分发器自己的部分；真接线见 SessionManagerCommandControlsTest、SessionManagerNewConversationTest。 */
public class CommandDispatcherSessionControlsTest {
    /** 记录调用过程的假开关 */
    private static final class FakeControls implements CommandDispatcher.SessionControls {
        final List<String> switchedTo = new ArrayList<String>();
        final List<String> permissions = new ArrayList<String>();
        final List<String> createdIn = new ArrayList<String>();
        @Override public List<String> models() { return Arrays.asList("deepseek-v4-flash", "qwen3-max"); }
        @Override public String currentModel(SessionHandle h) { return "deepseek-v4-flash"; }
        @Override public String switchModel(SessionHandle h, String name) { switchedTo.add(name); return "已切换为：" + name; }
        @Override public String setPermission(String choice) { permissions.add(choice); return "对话权限：" + choice; }
        @Override public String newConversation(String projectQuery) { createdIn.add(projectQuery); return "已在「" + projectQuery + "」新建对话"; }
    }

    @Test public void newHandsTheProjectNameToTheSessionManager() {
        FakeControls controls = new FakeControls();
        CommandDispatcher dispatcher = new CommandDispatcher().sessionControls(controls);
        assertEquals("已在「科室材料」新建对话", dispatcher.dispatch(null, "/new 科室材料"));
        assertEquals("不带参数 = 当前项目（传空串，不是 null）", "已在「」新建对话", dispatcher.dispatch(null, "/new"));
        assertEquals("项目名里的空格不会被截断", "已在「财务 报表」新建对话", dispatcher.dispatch(null, "/new 财务 报表"));
        assertEquals("中文别名等价", "已在「科室材料」新建对话", dispatcher.dispatch(null, "/新对话 科室材料"));
        assertEquals(Arrays.asList("科室材料", "", "财务 报表", "科室材料"), controls.createdIn);
        assertTrue("没接线时如实说明", new CommandDispatcher().dispatch(null, "/new 科室材料").contains("未接线"));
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

    /** /help 清单里的命令在任务运行中也要能立即执行（见 InputViewRunningCommandFxTest） */
    @Test public void documentedCommandsAreRecognisedWithOrWithoutArguments() {
        for (String text : new String[]{"/auto", "/model", "/model qwen3-max", "/PLAN", "/new 科室材料", "  /compact  "})
            assertTrue(text, CommandDispatcher.isDocumented(text));
        for (String text : new String[]{"/autox", "/notacommand", "/skill-brainstorming", "auto", "", "  ", "/"})
            assertFalse(text, CommandDispatcher.isDocumented(text));
        assertFalse(CommandDispatcher.isDocumented(null));
    }

    @Test public void theHelpSaysThePermissionCommandsCoverEveryConversationOfTheProject() {
        String help = new CommandDispatcher().dispatch(null, "/help");
        assertTrue(help, help.contains("/auto            本项目全部对话自动审批"));
        assertTrue(help, help.contains("/full            本项目全部对话完全授权"));
        assertTrue(help, help.contains("/default         本项目全部对话恢复逐次确认"));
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
            if (Arrays.asList("/model", "/auto", "/full", "/default", "/new").contains(entry[0]))
                assertFalse(entry[0] + " 没有说明", entry[1].trim().isEmpty());
        }
        assertTrue(names.toString(), names.containsAll(Arrays.asList("/model", "/auto", "/full", "/default", "/new")));
    }
}
