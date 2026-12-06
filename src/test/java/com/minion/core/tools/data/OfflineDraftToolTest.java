package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.junit.Assert.*;

public class OfflineDraftToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void emailCreatesMimeDraftWithAttachmentButDoesNotSend() throws Exception {
        Path root = tmp.newFolder("mail").toPath(); Files.write(root.resolve("附件.txt"), "材料".getBytes(StandardCharsets.UTF_8));
        OfflineDraftTool tool = new OfflineDraftTool(new Workspace(root.toString()));
        JsonObject args = args("email", "draft.eml");
        args.addProperty("data", "{\"from\":\"a@example.com\",\"to\":[\"b@example.com\"],\"subject\":\"中文主题\",\"text\":\"第一行\\n第二行\",\"attachments\":[\"附件.txt\"]}");
        ToolResult result = tool.execute(args); assertTrue(result.output, result.ok); assertTrue(result.output.contains("未发送"));
        String mime = new String(Files.readAllBytes(root.resolve("draft.eml")), StandardCharsets.US_ASCII);
        assertTrue(mime.contains("Subject: =?UTF-8?B?")); assertTrue(mime.contains("multipart/mixed"));
        assertTrue(mime.contains(Base64.getEncoder().encodeToString("材料".getBytes(StandardCharsets.UTF_8))));
        assertTrue(mime.contains("X-Minion-Draft: not-sent"));
    }

    @Test public void emailRejectsHeaderInjectionWithoutOutput() throws Exception {
        Path root = tmp.newFolder("injection").toPath(); OfflineDraftTool tool = new OfflineDraftTool(new Workspace(root.toString()));
        JsonObject args = args("email", "bad.eml");
        args.addProperty("data", "{\"to\":[\"b@example.com\\r\\nBcc:c@example.com\"],\"subject\":\"x\",\"text\":\"x\"}");
        try { tool.execute(args); fail("header injection must fail"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("邮件地址")); }
        assertFalse(Files.exists(root.resolve("bad.eml")));
    }

    @Test public void calendarConvertsTimezoneEscapesTextAndFoldsLines() throws Exception {
        Path root = tmp.newFolder("calendar").toPath(); OfflineDraftTool tool = new OfflineDraftTool(new Workspace(root.toString()));
        JsonObject args = args("calendar", "event.ics");
        args.addProperty("data", "{\"title\":\"项目例会，每周；评审\",\"start\":\"2026-12-06 09:00\",\"end\":\"2026-12-06 10:30\",\"timezone\":\"Asia/Shanghai\",\"description\":\"第一行\\n第二行\",\"location\":\"会议室\",\"reminderMinutes\":20}");
        ToolResult result = tool.execute(args); assertTrue(result.output, result.ok); assertTrue(result.output.contains("未邀请"));
        String ics = new String(Files.readAllBytes(root.resolve("event.ics")), StandardCharsets.UTF_8);
        assertTrue(ics.contains("DTSTART:20261206T010000Z")); assertTrue(ics.contains("DTEND:20261206T023000Z"));
        assertTrue(ics.contains("SUMMARY:项目例会")); assertTrue(ics.contains("DESCRIPTION:第一行\\n第二行"));
        assertTrue(ics.contains("TRIGGER:-PT20M")); assertTrue(ics.contains("METHOD:PUBLISH"));
        for (String line : ics.split("\\r\\n")) assertTrue("line exceeds 75 UTF-8 octets", line.getBytes(StandardCharsets.UTF_8).length <= 75);
    }

    @Test public void emailRejectsCrlfHeaderInjection() throws Exception {
        Path root = tmp.newFolder("crlf").toPath(); OfflineDraftTool tool = new OfflineDraftTool(new Workspace(root.toString()));
        JsonObject args = args("email", "bad.eml");
        args.addProperty("data", "{\"to\":[\"a@example.com\"],\"subject\":\"标题\\r\\nBcc: evil@example.com\",\"body\":\"正文\"}");
        try {
            tool.execute(args);
            fail("CRLF subject must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("换行"));
        }
    }

    private static JsonObject args(String action, String output) {
        JsonObject value = new JsonObject(); value.addProperty("action", action); value.addProperty("outputPath", output); return value;
    }
}
