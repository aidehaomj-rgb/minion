package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.context.SessionCostLedger;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Usage;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * P3-4：会话成本账本在 /new（Session.regenerateId）之后自动重建。前一半直接用 Session，后一半用真实 AgentLoop 跑真实回合
 * （临时工作区、loop 自己的 Config），全部走调用方已有的判断，不改调用方。
 */
public class SessionCostLedgerResetTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();
    private static final List<String> COUNTERS = Arrays.asList("requests", "reportedRequests", "estimatedOnlyRequests", "apiInputTokens",
            "apiOutputTokens", "apiReasoningTokens", "estimatedInputTokens", "cacheHitTokens", "toolResultChars", "toolResultBytes",
            "compactions", "compactionSavedTokens");

    @After public void tearDown() {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
    }

    private static Usage reported(int in, int out) {
        Usage u = new Usage();
        u.inputTokens = in; u.outputTokens = out; u.reasoningTokens = 0;
        u.cacheHitTokens = 0; u.cacheReported = false; u.estimated = false;
        u.totalTokens = in + out;
        return u;
    }

    private static long counter(JsonObject json, String key) { return json.get(key).getAsLong(); }

    /** 真实 AgentLoop：临时工作区、loop 自己的 Config（ConfirmGate 持有同一份） */
    private static final class Rig {
        final FakeLlmClient llm = new FakeLlmClient();
        final Config cfg;
        final AgentLoop loop;
        Rig(Path root) throws IOException {
            Workspace ws = new Workspace(root.toString());
            cfg = Config.load(root.resolve("cfg"));
            ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null), gate, new AgentUi() { }, null, ws,
                    Session.create(ws.workDir(), "fake"));
            loop.roundLimit = 10;
        }
    }

    private Rig newRig(String folder) throws Exception {
        Rig rig = new Rig(tmp.newFolder(folder).toPath());
        loops.add(rig.loop);
        return rig;
    }

    /** 一个真实回合：模型只回一句话 */
    private static void answerTurn(Rig rig) {
        rig.llm.addTurn("好了。");
        rig.llm.stopStatuses.add("completed");
        rig.loop.runUserTurn("看一眼");
    }

    /** 记过用量的账本：/new 给同一个 Session 对象换了号之后，旧的不再算这个会话的；再取时是新的实例、各项计数都是 0 */
    @Test public void afterNewTheSessionGetsAFreshLedgerAndTheOldOneKeepsItsNumbers() throws Exception {
        Session s = Session.create(tmp.getRoot().toString(), "t");
        String oldId = s.id;
        SessionCostLedger before = s.costLedger();
        before.recordUsage(reported(100, 20));
        before.recordUsage(reported(50, 10));
        before.recordToolResult("ab中");
        before.recordCompaction(1000, 400);
        assertSame("没换号时一直是同一个", before, s.costLedger());
        assertSame(before, s.existingCostLedger());
        assertTrue(before.belongsTo(s.id));
        JsonObject used = before.toJson(0);
        assertEquals(2L, counter(used, "requests"));
        assertEquals(150L, counter(used, "apiInputTokens"));
        assertEquals(3L, counter(used, "toolResultChars"));
        assertEquals(1L, counter(used, "compactions"));

        s.regenerateId();
        assertNotEquals(oldId, s.id);
        assertNull("换号之后旧账本不再算这个会话的", s.existingCostLedger());
        assertFalse("旧账本只属于换号前的那个会话号", before.belongsTo(s.id));
        assertTrue(before.belongsTo(oldId));

        SessionCostLedger after = s.costLedger();
        assertNotSame(before, after);
        assertSame("之后一直是新的这一个", after, s.costLedger());
        assertSame(after, s.existingCostLedger());
        assertTrue(after.belongsTo(s.id));
        assertFalse(after.belongsTo(oldId));
        JsonObject fresh = after.toJson(0);
        for (String key : COUNTERS) assertEquals(key, 0L, counter(fresh, key));
        assertEquals("旧账本上的数字没被动到", used, before.toJson(0));

        after.recordUsage(reported(7, 3));
        assertEquals(1L, counter(after.toJson(0), "requests"));
        assertEquals(7L, counter(after.toJson(0), "apiInputTokens"));
        assertEquals("新账本记的不会漏回旧账本", 2L, counter(before.toJson(0), "requests"));
    }

    /** 无参构造的账本不认会话号，对任何会话号都算属于（既有测试直接 new 它）；带会话号建的只属于那一个 */
    @Test public void aLedgerWithoutASessionIdBelongsToEverySessionAndOneWithItBelongsToThatSessionOnly() {
        SessionCostLedger free = new SessionCostLedger();
        assertTrue(free.belongsTo("s-1"));
        assertTrue(free.belongsTo("s-2"));
        assertTrue(free.belongsTo(null));
        SessionCostLedger owned = new SessionCostLedger("s-1");
        assertTrue(owned.belongsTo("s-1"));
        assertFalse(owned.belongsTo("s-2"));
        assertFalse(owned.belongsTo(null));
    }

    /** 开关关着（出厂值）：跑真实回合不会创建账本，/new 之后再跑真实回合也一样 */
    @Test public void withTheSwitchOffARealTurnNeverCreatesALedgerEvenAfterNew() throws Exception {
        Rig rig = newRig("ws-off");
        assertFalse(rig.cfg.costLedgerEnabled());
        assertFalse(rig.loop.costLedgerEnabled());
        assertNull(rig.loop.session.existingCostLedger());
        answerTurn(rig);
        assertNull(rig.loop.session.existingCostLedger());
        rig.loop.session.regenerateId();
        assertNull(rig.loop.session.existingCostLedger());
        answerTurn(rig);
        assertNull("开关关着：/new 之后的真实回合也不创建账本", rig.loop.session.existingCostLedger());
    }

    /** 开关开着：真实回合的用量记进账本；/new 之后的真实回合记进新的账本，旧账本的数字不再涨 */
    @Test public void withTheSwitchOnUsageAfterNewGoesToANewLedger() throws Exception {
        Rig rig = newRig("ws-on");
        rig.cfg.set("cost.ledger.enabled", "true");
        assertTrue(rig.loop.costLedgerEnabled());
        answerTurn(rig);
        SessionCostLedger first = rig.loop.session.existingCostLedger();
        assertNotNull(first);
        long firstRequests = counter(first.toJson(0), "requests");
        assertTrue("真实回合里有模型调用被记账: " + firstRequests, firstRequests > 0);
        JsonObject used = first.toJson(0);
        String oldId = rig.loop.session.id;
        rig.loop.session.regenerateId();
        assertNull(rig.loop.session.existingCostLedger());
        answerTurn(rig);
        SessionCostLedger second = rig.loop.session.existingCostLedger();
        assertNotSame(first, second);
        assertNotNull(second);
        assertEquals("旧账本不再涨", used, first.toJson(0));
        long secondRequests = counter(second.toJson(0), "requests");
        assertTrue("新账本只记换号之后的: " + secondRequests, secondRequests > 0 && secondRequests <= firstRequests);
        assertNotEquals(oldId, rig.loop.session.id);
    }
}
