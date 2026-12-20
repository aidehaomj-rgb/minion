package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.awt.Rectangle;

import static org.junit.Assert.*;

/** 键盘 type 带换行时会按出回车（2026-12-20 修复 \n 之后）：和 pressKey enter 一样，窗口级授权不覆盖，要单独确认 */
public class ComputerUseTypeGrantTest {
    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    private static ComputerUseSession granted() {
        ComputerUseSession session = new ComputerUseSession(System::currentTimeMillis, () -> "C:\\Tools\\oa.exe");
        session.observe(new Rectangle(0, 0, 100, 100), 1.0);
        JsonObject authorize = args("authorize");
        authorize.addProperty("inputTargetId", session.inputTarget().id);
        session.authorize(authorize, 5, 300);
        return session;
    }

    private static JsonObject typing(String text) {
        JsonObject o = args("type");
        o.addProperty("text", text);
        return o;
    }

    @Test public void ordinaryTextStaysInsideTheWindowGrant() {
        assertTrue(sessionCovers(granted(), typing("合同编号 2026-001")));
        assertTrue("不带 text 的调用照旧（真正的输入工具要求 text 非空）", sessionCovers(granted(), args("type")));
    }

    @Test public void textWithALineBreakIsNotCoveredBecauseItWouldPressEnter() {
        assertFalse("换行会按出回车，可能提交表单", sessionCovers(granted(), typing("第一行\n第二行")));
        assertFalse(sessionCovers(granted(), typing("第一行\r\n第二行")));
        assertFalse(sessionCovers(granted(), typing("只有回车\r")));
    }

    private static boolean sessionCovers(ComputerUseSession session, JsonObject call) {
        return session.grantCovers("Keyboard", call);
    }
}
