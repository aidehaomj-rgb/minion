package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.agent.Session;
import com.minion.core.llm.Message;
import org.junit.Test;

import static org.junit.Assert.*;

public class BriefToolTest {
    @Test public void summarizesRealRecentReceiptsWithLimitAndFailureState() throws Exception {
        Session session = Session.create("model", "test");
        session.messages.add(receipt("old", "Read", "旧结果", true));
        session.messages.add(receipt("read", "Read", "已读取 project.md", true));
        session.messages.add(receipt("bash", "Bash", "编译失败：缺少依赖", false));
        session.messages.add(receipt("self", "Brief", "不应摘要自己", true));
        JsonObject args = new JsonObject(); args.addProperty("limit", 2);

        ToolResult result = new BriefTool(session).execute(args);

        assertTrue(result.ok);
        assertTrue(result.output, result.output.startsWith("最近完成 2 项工具操作："));
        assertTrue(result.output, result.output.contains("Read 成功（已读取 project.md）"));
        assertTrue(result.output, result.output.contains("Bash 失败（编译失败：缺少依赖）"));
        assertFalse(result.output, result.output.contains("旧结果"));
        assertFalse(result.output, result.output.contains("不应摘要自己"));
    }

    @Test public void outputIsBoundedAndUnknownLegacyStateIsNotCalledSuccess() throws Exception {
        Session session = Session.create("model", "test");
        StringBuilder longOutput = new StringBuilder();
        for (int i = 0; i < 300; i++) longOutput.append('长');
        Message legacy = receipt("legacy", "Python", longOutput.toString(), true);
        legacy.toolSucceeded = null;
        session.messages.add(legacy);

        ToolResult result = new BriefTool(session).execute(new JsonObject());

        assertTrue(result.output, result.output.contains("Python 已返回"));
        assertFalse(result.output, result.output.contains("Python 成功"));
        assertTrue(result.output, result.output.length() < 130);
        assertTrue(result.output.endsWith("…）。"));
        assertEquals("integer", new BriefTool(session).schema()
                .getAsJsonObject("properties").getAsJsonObject("limit").get("type").getAsString());
    }

    @Test public void emptyHistoryIsExplicit() throws Exception {
        ToolResult result = new BriefTool().execute(new JsonObject());
        assertTrue(result.ok);
        assertEquals("暂无已完成的工具调用可供摘要。", result.output);
    }

    private static Message receipt(String id, String name, String content, boolean success) {
        Message message = Message.toolResult(id, name, content);
        message.toolSucceeded = success;
        return message;
    }
}
