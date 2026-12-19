package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class BrowserInputTest {
    @Test public void mapsOnlyTheRealImageContentToCssCoordinates() {
        double[] point = BrowserInput.map(1000, 800, 1000, 500, 800, 400, 500, 400);
        assertNotNull(point);
        assertArrayEquals(new double[]{400, 200}, point, .001);
        assertArrayEquals(new double[]{0, 0}, BrowserInput.map(1000, 800, 1000, 500, 800, 400, 0, 150), .001);
        assertNull("上方留白不能当成页面边缘", BrowserInput.map(1000, 800, 1000, 500, 800, 400, 20, 20));
        assertNull(BrowserInput.map(0, 800, 1000, 500, 800, 400, 20, 200));
    }

    /** 拖到画面外面才松开：落在画面外的点夹回画面边缘（留白和四边之外都算）；画面里面的点和 map 一样；尺寸非法还是 null */
    @Test public void clampedMappingKeepsAnOutsideReleaseOnTheEdgeOfThePicture() {
        assertArrayEquals(new double[]{800, 200}, BrowserInput.mapClamped(1000, 800, 1000, 500, 800, 400, 1400, 400), .001);
        assertArrayEquals("上方留白夹到画面上边", new double[]{16, 0}, BrowserInput.mapClamped(1000, 800, 1000, 500, 800, 400, 20, 20), .001);
        assertArrayEquals("左下角外面夹到左下角", new double[]{0, 400}, BrowserInput.mapClamped(1000, 800, 1000, 500, 800, 400, -50, 900), .001);
        assertArrayEquals("画面里面和 map 一样", BrowserInput.map(1000, 800, 1000, 500, 800, 400, 500, 400),
                BrowserInput.mapClamped(1000, 800, 1000, 500, 800, 400, 500, 400), .001);
        assertNull(BrowserInput.mapClamped(0, 800, 1000, 500, 800, 400, 20, 200));
    }

    @Test public void mouseSequenceKeepsButtonsAndCoordinates() {
        JsonObject event = new JsonObject();
        event.addProperty("action", "mouseMoved"); event.addProperty("x", 12.5); event.addProperty("y", 30);
        event.addProperty("button", "left"); event.addProperty("buttons", 1); event.addProperty("modifiers", 8);
        List<BrowserInput.Call> calls = BrowserInput.calls(event);
        assertEquals(1, calls.size());
        assertEquals("Input.dispatchMouseEvent", calls.get(0).method);
        assertEquals("mouseMoved", calls.get(0).params.get("type").getAsString());
        assertEquals(0, calls.get(0).params.get("clickCount").getAsInt());
        assertEquals(1, calls.get(0).params.get("buttons").getAsInt());
        assertEquals(12.5, calls.get(0).params.get("x").getAsDouble(), 0);
    }

    @Test public void unicodeTextUsesOneTrustedInsertWithoutKeyEcho() {
        JsonObject event = new JsonObject(); event.addProperty("action", "insertText"); event.addProperty("text", "中文😀\n下一行");
        List<BrowserInput.Call> calls = BrowserInput.calls(event);
        assertEquals(1, calls.size());
        assertEquals("Input.insertText", calls.get(0).method);
        assertEquals("中文😀\n下一行", calls.get(0).params.get("text").getAsString());
        assertTrue(BrowserInput.specialKey("F1"));
        assertTrue(BrowserInput.specialKey("ENTER"));
        assertFalse("普通字符由 KEY_TYPED 输入", BrowserInput.specialKey("A") || BrowserInput.specialKey("D1") || BrowserInput.specialKey("DIGIT1"));
        assertEquals('1', BrowserInput.virtualKey("DIGIT1"));
        assertEquals(97, BrowserInput.virtualKey("NUMPAD1"));
    }

    @Test public void malformedOrIncompleteInputProducesNoCommand() {
        assertTrue(BrowserInput.calls(null).isEmpty());
        JsonObject mouse = new JsonObject(); mouse.addProperty("action", "mousePressed");
        assertTrue("缺坐标不能按 0,0 点击", BrowserInput.calls(mouse).isEmpty());
        mouse.addProperty("x", -1); mouse.addProperty("y", 2);
        assertTrue("负坐标不能钳到边缘", BrowserInput.calls(mouse).isEmpty());
        mouse.addProperty("x", Double.NaN);
        assertTrue("NaN 不能变成 0", BrowserInput.calls(mouse).isEmpty());
        JsonObject text = new JsonObject(); text.addProperty("action", "insertText"); text.addProperty("text", "");
        assertTrue(BrowserInput.calls(text).isEmpty());
        BrowserMirror mirror = new BrowserMirror(new BrowserMirror.Source() {
            @Override public String browserEndpoint() { return null; }
            @Override public String targetId() { return ""; }
            @Override public boolean screencastEnabled() { return true; }
        }, new BrowserMirror.Listener() {
            @Override public void frame(byte[] jpeg, int x, int y, int w, int h) { }
            @Override public void status(String text, boolean connected) { }
            @Override public void target(String targetId) { }
        });
        assertFalse("未连接不能缓存输入，恢复后也不得重放旧动作", mirror.input(text));
        assertEquals(0, mirror.pendingInputs());
    }

    @Test public void displayNamesAndEnumNamesBothWorkAndEnterCarriesText() {
        assertEquals(8, BrowserInput.virtualKey("Backspace"));
        assertEquals(8, BrowserInput.virtualKey("BACK_SPACE"));
        assertEquals(27, BrowserInput.virtualKey("Esc"));
        assertEquals(33, BrowserInput.virtualKey("Page Up"));
        assertEquals(17, BrowserInput.virtualKey("Ctrl"));
        JsonObject enter = new JsonObject(); enter.addProperty("action", "keyDown"); enter.addProperty("code", "ENTER");
        BrowserInput.Call call = BrowserInput.calls(enter).get(0);
        assertEquals("keyDown", call.params.get("type").getAsString());
        assertEquals("\r", call.params.get("text").getAsString());
        assertEquals("\r", call.params.get("unmodifiedText").getAsString());
        assertEquals("Enter", call.params.get("key").getAsString());
    }

    @Test public void modifierBitsMatchCdp() {
        assertEquals(15, BrowserInput.modifiers(true, true, true, true));
        assertEquals(10, BrowserInput.modifiers(false, true, false, true));
    }
}
