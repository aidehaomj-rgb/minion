package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;

import static org.junit.Assert.*;

/** W12：Screen 声明只读。以前它没声明，守卫把它当成写操作——计划回合与意图守卫会拦截图，截图还会去拿主目录的写锁。
 *  这里不截图：只用不依赖桌面的 windows 清单走一遍守卫。 */
public class ComputerUseReadOnlyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject action(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    @Test public void screenIsReadOnlyForEveryAction() {
        ScreenTool screen = new ScreenTool(new ComputerUseConfig());
        for (String action : new String[] {"screenshot", "windows", "ocr", "diff", "nope"})
            assertTrue(action, screen.isReadOnly(action(action)));
        assertTrue(screen.isReadOnly(new JsonObject()));
        assertTrue(screen.isReadOnly(null));
        assertFalse("只读不等于高危：截图从来不用确认", screen.isHighRisk(action("screenshot")));
    }

    @Test public void aPlanTurnLetsScreenThroughAndStillBlocksTheMouse() throws Exception {
        ComputerUseConfig config = new ComputerUseConfig();
        ComputerUseSession session = new ComputerUseSession();
        Tool screen = new ComputerUseAuditor(new ScreenTool(config, "tesseract", "chi_sim+eng", null, session), config, session);
        Tool mouse = new ComputerUseAuditor(new MouseTool(config, session), config, session);
        ToolExecutionGuard guard = new ToolExecutionGuard(new Workspace(tmp.getRoot().toString()), false);
        guard.setReadOnlyTurn(true);
        ToolResult windows = guard.execute(screen, action("windows"));
        assertTrue("计划回合里 Screen 应当放行: " + windows.output, windows.ok);
        JsonObject click = action("click");
        click.addProperty("x", 1);
        click.addProperty("y", 1);
        ToolResult blocked = guard.execute(mouse, click);
        assertFalse("Mouse 点击照旧被拦", blocked.ok);
        assertTrue(blocked.output, blocked.output.contains("计划/审查只读回合"));
        guard.setReadOnlyTurn(false);
        // 定时任务只放行选中的只读动作：Screen 在名单里就能用，不在就不能
        guard.scheduledReadOnly(Collections.singleton("Screen"));
        assertTrue(guard.execute(screen, action("windows")).ok);
        guard.scheduledReadOnly(Collections.singleton("Mouse"));
        assertFalse("Screen 不在名单里：即使动作本身只读也不放行", guard.execute(screen, action("windows")).ok);
        guard.clearScheduled();
    }

    @Test public void ocrOutputExplainsThatDpiScaleIsInformationalOnly() {
        java.util.List<OcrBoxes.Line> lines = OcrBoxes.lines(OcrBoxes.parse(
                "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
                        + "5\t1\t1\t1\t1\t1\t100\t50\t40\t20\t95\t登录\n"));
        String text = OcrBoxes.render(lines, 0, 0, 1.0, 1.5);
        assertTrue(text, text.contains("dpiScale=1.50"));
        assertTrue(text, text.contains("上面两份坐标都已换算好，直接用"));
        assertTrue("缩放系数是真实的物理/逻辑比例，不再恒为 1.0", Win32Gui.dpiScale() == Win32Gui.screenScale());
        assertTrue(Win32Gui.screenScale() >= 0.5 && Win32Gui.screenScale() <= 8);
    }
}
