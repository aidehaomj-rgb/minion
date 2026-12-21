package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.AgentControlTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * AgentControl 的参数校验（2026-12-05 审查）：
 * ① 历史参数压缩占位同样会被模型抄回来（ContextManager 对 AgentControl 的旧参数做同一种压缩），必须和 task 一样明确拒绝；
 * ② 参数类型不对时不能抛异常——工具抛出去会被兜成“有副作用”的错误，提示里也没有可照着改的内容；
 * ③ 什么都没做的校验失败一律按无副作用交回。
 */
public class AgentControlArgumentsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private AgentLoop loop;
    private AgentControlTool control;

    @Before public void setup() {
        loop = new AgentLoop(new com.minion.core.llm.FakeLlmClient(), new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        control = new AgentControlTool(loop, loop.workspace());
    }

    @Test public void compactionPlaceholderIsRefusedWithoutSideEffects() throws Exception {
        for (String value : new String[]{"true", "null", "false", "{\"a\":1}"}) {
            ToolResult result = control.execute(parse("{\"_minion_compacted\":" + value + ",\"_original_chars\":9000,\"_tool\":\"AgentControl\"}"));
            assertFalse(value, result.ok);
            assertTrue("拒绝占位必须是无副作用的: " + value, result.noSideEffect);
            assertTrue(result.output, result.output.contains("历史参数压缩占位") && result.output.contains("不能照抄"));
        }
    }

    @Test public void malformedArgumentsAreRefusedWithoutThrowingOrSideEffects() throws Exception {
        long revision = loop.session().taskState.revision();
        assertRefused("{\"action\":\"review\",\"childId\":\"nope\",\"note\":\"x\"}", "只能核对当前任务已返回");
        assertRefused("{\"action\":\"review\",\"childId\":\"nope\"}", "review需note");
        assertRefused("{\"action\":\"refresh_checkpoint\"}", "refresh_checkpoint需note");
        assertRefused("{\"action\":\"checkpoint\",\"files\":\"no-such-file.txt\"}", "断点文件不存在");
        assertRefused("{\"action\":\"plan_steps\",\"revision\":\"abc\",\"steps\":[]}", "任务修订已改变或未提供revision");
        assertRefused("{\"action\":\"plan_steps\",\"steps\":[]}", "任务修订已改变或未提供revision");
        assertRefused("{\"action\":\"plan_steps\",\"revision\":" + revision + ",\"steps\":\"not json\"}", "steps 不是合法 JSON");
        assertRefused("{\"action\":\"plan_steps\",\"revision\":" + revision + ",\"steps\":{\"id\":\"a\"}}", "steps 必须是数组");
        assertRefused("{\"action\":\"plan_steps\",\"revision\":" + revision + ",\"steps\":[\"a\"]}", null);   // 元素不是对象
        assertRefused("{\"action\":\"nonsense\"}", "action支持");
        assertRefused("{\"action\":{\"x\":1}}", "必须是标量");
        assertRefused("{\"action\":\"help\",\"topic\":[\"children\"]}", "topic 必须是标量");
        assertTrue(control.schema().getAsJsonObject("properties").has("topic"));
        assertTrue(control.execute(parse("{\"action\":\"help\",\"topic\":null}")).ok);
        assertRefused("{}", "action支持");
    }

    @Test public void oddlyTypedPagingArgumentsFallBackToDefaults() throws Exception {
        assertTrue(control.execute(parse("{\"action\":\"evidence\",\"offset\":\"abc\",\"limit\":{}}")).ok);
        assertTrue(control.execute(parse("{\"action\":\"evidence\",\"offset\":null,\"limit\":[1]}")).ok);
        assertTrue(control.execute(parse("{\"action\":\"workflow\",\"offset\":\"x\",\"limit\":null}")).ok);
        assertTrue(control.execute(parse("{\"action\":\"status\"}")).ok);
    }

    private void assertRefused(String json, String expected) throws Exception {
        ToolResult result = control.execute(parse(json));
        assertFalse(json, result.ok);
        assertTrue("参数校验失败必须是无副作用的: " + json + " -> " + result.output, result.noSideEffect);
        if (expected != null) assertTrue(json + " -> " + result.output, result.output.contains(expected));
    }

    private static JsonObject parse(String json) { return com.google.gson.JsonParser.parseString(json).getAsJsonObject(); }
}
