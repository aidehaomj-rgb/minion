package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** M3 可选安全行为：前台模拟点击/拖拽/滚动后还原用户鼠标原位；move 本就要移动不还原；失败也还原。 */
public class MouseCursorRestoreTest {
    private static final class FakeDriver implements MouseTool.PointerDriver {
        final List<String> calls = new ArrayList<String>();
        boolean failOnPress;
        @Override public void move(int x, int y) { calls.add("move:" + x + "," + y); }
        @Override public void press(int mask) {
            calls.add("press");
            if (failOnPress) throw new RuntimeException("simulated press failure");
        }
        @Override public void release(int mask) { calls.add("release"); }
        @Override public void wheel(int amount) { calls.add("wheel:" + amount); }
        @Override public void delay(int millis) { }
    }

    private static final class FakeCursor implements MouseTool.CursorAccess {
        final int[] position;
        final List<String> restores = new ArrayList<String>();
        FakeCursor(int x, int y) { this.position = new int[] {x, y}; }
        @Override public int[] position() { return position; }
        @Override public boolean restore(int x, int y) {
            restores.add(x + "," + y);
            return true;
        }
    }

    private static MouseTool tool(ComputerUseSession session, FakeDriver driver, FakeCursor cursor) {
        MouseTool mouse = new MouseTool(new ComputerUseConfig(), session);
        mouse.pointerDriver = driver;
        mouse.cursor = cursor;
        return mouse;
    }

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    @Test public void clickRestoresTheUserCursorAfterSyntheticClick() {
        ComputerUseSession session = new ComputerUseSession();
        session.setForegroundFingerprint(() -> "fg");
        ComputerUseSession.Observation observation = session.observeWindow(new Rectangle(10, 20, 200, 150), 1.0, 0x1234L, 1, "目标");
        FakeDriver driver = new FakeDriver();
        FakeCursor cursor = new FakeCursor(123, 456);
        JsonObject click = args("click");
        click.addProperty("x", 5);
        click.addProperty("y", 6);
        click.addProperty("observationId", observation.id);
        ToolResult result = tool(session, driver, cursor).execute(click);
        assertTrue(result.output, result.ok);
        assertEquals(Arrays.asList("move:15,26", "press", "release"), driver.calls);
        assertEquals("点击后把用户鼠标还原原位", Arrays.asList("123,456"), cursor.restores);
    }

    @Test public void moveIsNotRestoredButDragScrollAndFailureRestore() {
        ComputerUseSession session = new ComputerUseSession();
        session.setForegroundFingerprint(() -> "fg");
        FakeDriver driver = new FakeDriver();
        FakeCursor cursor = new FakeCursor(9, 8);
        MouseTool mouse = tool(session, driver, cursor);
        JsonObject move = args("move");
        move.addProperty("x", 30);
        move.addProperty("y", 40);
        ToolResult moved = mouse.execute(move);
        assertTrue(moved.output, moved.ok);
        assertTrue("move 动作本就要移动鼠标，不还原", cursor.restores.isEmpty());

        ComputerUseSession.Observation observation = session.observeWindow(new Rectangle(0, 0, 100, 100), 1.0, 0x1234L, 1, "目标");
        JsonObject scroll = args("scroll");
        scroll.addProperty("x", 10);
        scroll.addProperty("y", 20);
        scroll.addProperty("direction", "down");
        scroll.addProperty("amount", 2);
        scroll.addProperty("observationId", observation.id);
        assertTrue(mouse.execute(scroll).ok);
        assertEquals(Arrays.asList("9,8"), cursor.restores);

        ComputerUseSession.Observation second = session.observeWindow(new Rectangle(0, 0, 100, 100), 1.0, 0x1234L, 1, "目标");
        driver.failOnPress = true;
        JsonObject click = args("click");
        click.addProperty("x", 1);
        click.addProperty("y", 2);
        click.addProperty("observationId", second.id);
        ToolResult failed = mouse.execute(click);
        assertFalse(failed.ok);
        assertEquals("失败路径也要还原鼠标原位", 2, cursor.restores.size());
    }
}
