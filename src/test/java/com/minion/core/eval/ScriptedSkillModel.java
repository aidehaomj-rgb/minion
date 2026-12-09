package com.minion.core.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;

import java.util.List;

/**
 * 评测测试用的脚本化模型（挂在 MockWebServer 上）：不看提示词，只看对话进行到哪一步。
 * 输入里带「不调技能」的直接作答（技能没命中）；带「用错工具」的加载技能后调 Read 而不是 Write；
 * 其余：加载技能 → Write out.txt → 作答（最终答复里带一个换行，考「空白不敏感」）。
 */
public final class ScriptedSkillModel extends Dispatcher {

    public static final String SKILL = "invoice-demo";
    public static final String ANSWER = "这件事不用查技能，发票号 2026-77 已登记。";
    private static final String COMPLETE = com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER;

    /** 每个请求带来的 Authorization 头（没带 = "null"）：评测子进程拿没拿到密钥，从这里看 */
    public final List<String> authorizations = new java.util.concurrent.CopyOnWriteArrayList<String>();

    private final String skill;

    public ScriptedSkillModel() {
        this(SKILL);
    }

    public ScriptedSkillModel(String skill) {
        this.skill = skill;
    }

    @Override public MockResponse dispatch(RecordedRequest request) {
        authorizations.add(String.valueOf(request.getHeader("Authorization")));
        JsonObject body = new JsonParser().parseString(request.getBody().readUtf8()).getAsJsonObject();
        // 进度看对话里已经有什么，不看轮数：技能加载那一轮（Skill 调用 + 结果）随后会从请求历史里摘掉
        //（加载技能不算业务动作），按 assistant 消息数数的话永远是 0
        String user = "";
        boolean skillSeen = false, toolSeen = false;
        for (JsonElement message : body.getAsJsonArray("messages")) {
            JsonObject item = message.getAsJsonObject();
            String role = text(item, "role");
            if ("assistant".equals(role) || "tool".equals(role)) toolSeen = true;
            else if ("user".equals(role)) {
                String content = text(item, "content");
                user += content;
                if (content.startsWith("[origin=skill]")) skillSeen = true;
            }
        }
        JsonObject delta = new JsonObject();
        String finish = "stop";
        String call = null, arguments = null;
        if (user.contains("不调技能")) {
            delta.addProperty("content", ANSWER + COMPLETE);
        } else if (!skillSeen) {
            call = "Skill";
            arguments = "{\"name\":\"" + skill + "\"}";
        } else if (!toolSeen) {
            call = user.contains("用错工具") ? "Read" : "Write";
            arguments = user.contains("用错工具") ? "{\"path\":\"notes.txt\"}"
                    : "{\"path\":\"out.txt\",\"content\":\"发票号 2026-77 已登记\"}";
        } else {
            delta.addProperty("content", "登记好了，发票号\n2026-77 已写入 out.txt。" + COMPLETE);
        }
        if (call != null) {
            JsonObject function = new JsonObject();
            function.addProperty("name", call);
            function.addProperty("arguments", arguments);
            JsonObject toolCall = new JsonObject();
            toolCall.addProperty("index", 0);
            toolCall.addProperty("id", "call-" + System.nanoTime());
            toolCall.addProperty("type", "function");
            toolCall.add("function", function);
            JsonArray calls = new JsonArray();
            calls.add(toolCall);
            delta.add("tool_calls", calls);
            finish = "tool_calls";
        }
        String stream = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":15}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream);
    }

    private static String text(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || value.isJsonNull()) return "";
        if (value.isJsonPrimitive()) return value.getAsString();
        if (value.isJsonArray()) {
            StringBuilder out = new StringBuilder();
            for (JsonElement part : value.getAsJsonArray())
                if (part.isJsonObject() && part.getAsJsonObject().has("text"))
                    out.append(part.getAsJsonObject().get("text").getAsString());
            return out.toString();
        }
        return "";
    }
}
