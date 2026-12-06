package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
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

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class SubAgentDeadlineRegressionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void deadlineInterruptsRunningToolWithoutPretendingToKillIt() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        Tool blocking = new Tool() {
            @Override public String name() { return "blocking"; }
            @Override public String description() { return "blocks until released"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) {
                entered.countDown();
                boolean done = false;
                while (!done) {
                    try { release.await(); done = true; }
                    catch (InterruptedException timeout) { interrupted.set(true); }
                }
                return ToolResult.success("released");
            }
        };
        ToolRegistry tools = new ToolRegistry(); tools.register(blocking);
        FakeLlmClient llm = new FakeLlmClient();
        ToolCall call = new ToolCall(); call.id = "block"; call.name = "blocking"; call.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(call), null);
        SubAgentLoop sub = new SubAgentLoop("系统", "限时阻塞工具", tmp.getRoot().toString(), llm, tools,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi());
        sub.setExecutionTimeoutMillis(50);
        AtomicReference<String> result = new AtomicReference<String>();
        Thread runner = new Thread(() -> result.set(sub.run()), "test-uninterruptible-child");
        runner.start();
        assertTrue("tool actually started", entered.await(1, TimeUnit.SECONDS));
        Thread.sleep(180);
        assertTrue("an interrupt-ignoring tool remains physically active", runner.isAlive());
        assertTrue("the watchdog delivered cooperative interruption", interrupted.get());
        release.countDown();
        runner.join(2000);
        assertFalse("the run settles after the tool returns", runner.isAlive());
        assertNotNull(result.get());
        assertTrue(result.get(), result.get().contains("超时"));
        assertFalse(sub.succeeded());
    }

    @Test public void runtimeCloseReleasesChildRegistriesExactlyOnce() throws Exception {
        Workspace workspace = new Workspace(tmp.getRoot().toString());
        AgentRuntime runtime = new AgentRuntime(new FakeLlmClient(), "test", 32768, 0.8,
                new ToolRegistry(), workspace, false);
        AtomicInteger releases = new AtomicInteger();
        runtime.onClose(releases::incrementAndGet);
        runtime.close(); runtime.close();
        assertEquals(1, releases.get());
    }
}
