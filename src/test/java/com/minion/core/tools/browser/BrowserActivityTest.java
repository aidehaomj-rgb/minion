package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.*;

/** M4-A：活动事件形状、HUD 状态胶囊文案、标签清洗与截断 */
public class BrowserActivityTest {
    @Test public void selectorProbeBuildsRectPointAndStatusCapsule() {
        JsonObject probe = JsonParser.parseString("{\"text\":\"  查询\\n结果 \",\"tag\":\"BUTTON\",\"role\":\"button\","
                + "\"rect\":{\"x\":100,\"y\":80,\"width\":60,\"height\":24}}").getAsJsonObject();
        BrowserActivity activity = BrowserActivity.fromSelectorProbe("click", probe, "button", "T1");
        assertEquals("click", activity.action);
        assertEquals("查询 结果", activity.targetLabel);
        assertTrue(activity.hasRect());
        assertEquals(100, activity.x, 0.001);
        assertEquals(130, activity.centerX(), 0.001);
        assertEquals(92, activity.centerY(), 0.001);
        assertEquals("Agent: 正在点击「查询 结果」", activity.statusCapsuleText());
        JsonObject json = activity.toJson();
        assertEquals("click", json.get("action").getAsString());
        assertEquals("查询 结果", json.get("targetLabel").getAsString());
        assertEquals(60, json.getAsJsonObject("cssRect").get("width").getAsDouble(), 0.001);
        assertEquals(130, json.getAsJsonObject("cssPoint").get("x").getAsDouble(), 0.001);
        assertFalse("形状严格是 action/targetLabel/cssRect/cssPoint", json.has("targetId"));
    }

    @Test public void inputProbeDoesNotLeakTypedValueAsLabel() {
        JsonObject probe = JsonParser.parseString("{\"text\":\"\",\"tag\":\"INPUT\",\"role\":\"textbox\",\"value\":\"我的密码\","
                + "\"rect\":{\"x\":1,\"y\":2,\"width\":30,\"height\":20}}").getAsJsonObject();
        BrowserActivity activity = BrowserActivity.fromSelectorProbe("type", probe, "input", "T1");
        assertEquals("输入项", activity.targetLabel);
        assertEquals("Agent: 正在输入「输入项」", activity.statusCapsuleText());
        assertFalse(activity.statusCapsuleText().contains("我的密码"));
    }

    @Test public void verbsMatchActionsAndUnknownFallsBackToOperate() {
        assertEquals("Agent: 正在点击「a」", new BrowserActivity("click", "a", 0, 0, 1, 1, 1, 1, "").statusCapsuleText());
        assertEquals("Agent: 正在选择「a」", new BrowserActivity("select_option", "a", 0, 0, 1, 1, 1, 1, "").statusCapsuleText());
        assertEquals("Agent: 正在勾选「a」", new BrowserActivity("check", "a", 0, 0, 1, 1, 1, 1, "").statusCapsuleText());
        assertEquals("Agent: 正在取消勾选「a」", new BrowserActivity("uncheck", "a", 0, 0, 1, 1, 1, 1, "").statusCapsuleText());
        assertEquals("Agent: 正在按键「a」", new BrowserActivity("press_key", "a", 0, 0, 1, 1, 1, 1, "").statusCapsuleText());
        assertEquals("Agent: 正在悬停「a」", new BrowserActivity("hover", "a", 0, 0, 1, 1, 1, 1, "").statusCapsuleText());
        assertEquals("Agent: 正在滚动「页面」", new BrowserActivity("scroll", "页面", 0, 0, 0, 0, -1, -1, "").statusCapsuleText());
        assertEquals("Agent: 正在操作", new BrowserActivity("mystery", "", 0, 0, 0, 0, -1, -1, "").statusCapsuleText());
    }

    @Test public void longOrControlLabelsAreSanitizedAndTruncated() {
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 80; i++) longText.append("字");
        BrowserActivity activity = new BrowserActivity("click", "a\n\tb\u0000c\u202E" + longText, 0, 0, 1, 1, 1, 1, "");
        assertFalse(activity.targetLabel.contains("\n"));
        assertFalse(activity.targetLabel.contains("\u0000"));
        assertFalse(activity.targetLabel.contains("\u202E"));
        assertTrue(activity.targetLabel.endsWith("…"));
        assertTrue(activity.targetLabel.length() <= 32);
    }

    @Test public void pageActionHasNoRectOrPoint() {
        BrowserActivity page = BrowserActivity.page("scroll", "页面", "T1");
        assertFalse(page.hasRect());
        assertFalse(page.hasPoint());
        assertEquals("T1", page.targetId);
    }
}
