package com.minion.core.cli;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

/** 无界面模式发给宿主的会话状态。2026-12-01 审查：以前每次工具调用（含只读、已放行的）都发一次
 *  requires_action——那是“正在等人”的意思，按协议语义实现的 SDK 宿主会把每次调用都当成等待人工动作。 */
public class HeadlessUiStateTest {
    private static String states(String output) {
        StringBuilder states = new StringBuilder();
        for (String line : output.split("\n")) {
            if (line.trim().isEmpty()) continue;
            JsonObject event = JsonParser.parseString(line).getAsJsonObject();
            if (event.has("subtype") && "session_state_changed".equals(event.get("subtype").getAsString()))
                states.append(event.get("state").getAsString()).append(' ');
        }
        return states.toString().trim();
    }

    @Test public void toolCallsDoNotAnnounceRequiresActionOnlyQuestionsDo() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        StreamJsonProtocol protocol = new StreamJsonProtocol(new PrintStream(buffer, true, "UTF-8"), true);
        HeadlessUi ui = new HeadlessUi(protocol, "s1");
        ui.onToolCall("c1", "Read", new JsonObject());
        ui.onToolResult("c1", "Read", ToolResult.success("ok"));
        assertEquals("running", states(buffer.toString()));

        ui.onAskUserStart("要选哪个方案？");
        assertEquals("running requires_action", states(buffer.toString()));
        ui.onAskUserDone("方案 A");
        assertEquals("running requires_action running", states(buffer.toString()));
    }

    @Test public void streamJsonOutputIsUtf8WhenRedirected() throws Exception {
        PrintStream original = System.out;
        java.io.ByteArrayOutputStream pipe = new java.io.ByteArrayOutputStream();
        System.setOut(new PrintStream(pipe, false, "GBK"));
        try {
            PrintStream out = StreamJsonProtocol.outputFor(true);
            out.println("中文路径 D:/科室/文件.txt");
            out.flush();
            String utf8 = new String(pipe.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(utf8, utf8.contains("中文路径 D:/科室/文件.txt"));
            assertSame("非 stream-json 模式沿用 System.out", System.out, StreamJsonProtocol.outputFor(false));
        } finally {
            System.setOut(original);
        }
    }
}
