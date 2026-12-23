package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** P1-C：开启 tools.orderedConcurrency.enabled 后 AgentLoop 端到端并行执行与按原调用序回填 tool 回执。 */
public class AgentLoopOrderedIntegrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void optInAgentLoopCommitsFourToolResultsInOriginalOrder() throws Exception {
        Config config = Config.load(tmp.newFolder("cfg").toPath());
        config.set("tools.orderedConcurrency.enabled", "true");
        config.set("tools.maxConcurrency", "4");

        final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
        final CountDownLatch all4 = new CountDownLatch(4);
        Tool fakeRead = new Tool() {
            @Override public String name() { return "P1cFakeRead"; }
            @Override public String description() { return "可控只读测试工具"; }
            @Override public JsonObject schema() { return com.minion.core.tools.SchemaGenerator.objectSchema("可控只读测试工具", new String[]{"key"}, new String[0]); }
            @Override public boolean isReadOnly(JsonObject args) { return true; }
            @Override public boolean isConcurrencySafe(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) throws Exception {
                int cur = active.incrementAndGet();
                peak.accumulateAndGet(cur, Math::max);
                all4.countDown();
                try {
                    all4.await(2, TimeUnit.SECONDS);
                    String key = args.has("key") ? args.get("key").getAsString() : "?";
                    int delay = "k0".equals(key) ? 60 : "k1".equals(key) ? 40 : "k2".equals(key) ? 20 : 5;
                    Thread.sleep(delay);
                    return ToolResult.success("read-" + key);
                } finally { active.decrementAndGet(); }
            }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(fakeRead);
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        FakeLlmClient llm = new FakeLlmClient();
        Workspace ws = new Workspace(tmp.getRoot().getPath());

        List<ToolCall> calls = new ArrayList<ToolCall>();
        String[] keys = {"k0", "k1", "k2", "k3"};
        for (int i = 0; i < 4; i++) {
            ToolCall tc = new ToolCall();
            tc.id = "call-" + i; tc.name = "P1cFakeRead"; tc.arguments = "{\"key\":\"" + keys[i] + "\"}";
            calls.add(tc);
        }
        llm.addTurnWithTools(calls, null);
        llm.addTurn("四路只读结果已核对完毕");

        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, new AgentUi() { }, null, ws,
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 6;
        try {
            assertTrue("config 开启后 AgentLoop 字段应开启", loop.orderedConcurrencyEnabled);
            loop.runUserTurn("并行读取四个键");

            List<String> toolMessageIds = new ArrayList<String>();
            List<String> toolMessageContents = new ArrayList<String>();
            for (Message m : loop.session().messages) {
                if (m.toolCallId != null) {
                    toolMessageIds.add(m.toolCallId);
                    toolMessageContents.add(m.content);
                }
            }
            assertEquals("4 个 tool_call 必须恰好对应 4 条 tool 结果", 4, toolMessageIds.size());
            assertEquals(Arrays.asList("call-0", "call-1", "call-2", "call-3"), toolMessageIds);
            assertEquals("read-k0", toolMessageContents.get(0));
            assertEquals("read-k3", toolMessageContents.get(3));
            assertTrue("实际并行度须 >=2，实测 " + peak.get(), peak.get() >= 2);
        } finally {
            loop.shutdown();
        }
    }
}
