package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** M4-B：ConfirmGate 真正等用户时按会话登记确认等待数（Needs You 的确认数据源），结束后清理。 */
public class ConfirmWaitRegistryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static Tool risky() {
        return new Tool() {
            @Override public String name() { return "Write"; }
            @Override public String description() { return "高危探针"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ran"); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
        };
    }

    @Test public void countsAreNestedSafeIdempotentAndNotified() {
        ConfirmWaitRegistry.resetForTests();
        final AtomicInteger changes = new AtomicInteger();
        ConfirmWaitRegistry.Listener listener = new ConfirmWaitRegistry.Listener() {
            @Override public void changed() { changes.incrementAndGet(); }
        };
        ConfirmWaitRegistry.addListener(listener);
        try {
            ConfirmWaitRegistry.begin("s1");
            ConfirmWaitRegistry.begin("s1");
            assertEquals(2, ConfirmWaitRegistry.pendingFor("s1"));
            assertEquals(0, ConfirmWaitRegistry.pendingFor("other"));
            ConfirmWaitRegistry.end("s1");
            assertEquals(1, ConfirmWaitRegistry.pendingFor("s1"));
            ConfirmWaitRegistry.end("s1");
            assertEquals(0, ConfirmWaitRegistry.pendingFor("s1"));
            assertEquals(4, changes.get());
            ConfirmWaitRegistry.end("s1");   // 没有登记：幂等，不通知
            assertEquals(4, changes.get());
            ConfirmWaitRegistry.begin("  ");
            ConfirmWaitRegistry.end(null);
            assertEquals(4, changes.get());
            ConfirmWaitRegistry.begin("s2");
            assertEquals(1, ConfirmWaitRegistry.snapshot().get("s2").intValue());
            assertFalse(ConfirmWaitRegistry.snapshot().containsKey("s1"));
        } finally {
            ConfirmWaitRegistry.removeListener(listener);
            ConfirmWaitRegistry.resetForTests();
        }
    }

    @Test public void confirmGateRegistersOnlyWhileActuallyWaitingUserForThatSession() throws Exception {
        ConfirmWaitRegistry.resetForTests();
        final int[] seenDuringAsk = {-1};
        ConfirmUi ui = new ConfirmUi() {
            @Override public ConfirmUi.Decision ask(String message) {
                seenDuringAsk[0] = ConfirmWaitRegistry.pendingFor("session-A");
                return ConfirmUi.Decision.APPROVE;
            }
        };
        Config config = Config.load(tmp.newFolder("cfg").toPath());
        ConfirmGate gate = new ConfirmGate(config, ui).forSession("session-A");
        assertTrue(gate.check(risky(), new JsonObject()));
        assertEquals("等待确认期间该会话计数为 1", 1, seenDuringAsk[0]);
        assertEquals("问完后（无论批准或拒绝）必须归零", 0, ConfirmWaitRegistry.pendingFor("session-A"));
        gate.setSessionAutoApprove(true);
        assertTrue(gate.check(risky(), new JsonObject()));
        assertEquals("自动批准不经过界面等待，不计入", 0, ConfirmWaitRegistry.pendingFor("session-A"));
        // 项目门没有会话号：不登记任何会话
        ConfirmGate project = new ConfirmGate(config, new ConfirmUi() {
            @Override public ConfirmUi.Decision ask(String message) {
                assertEquals(0, ConfirmWaitRegistry.snapshot().size());
                return ConfirmUi.Decision.APPROVE;
            }
        });
        assertTrue(project.check(risky(), new JsonObject()));
        assertEquals(0, ConfirmWaitRegistry.snapshot().size());
    }
}
