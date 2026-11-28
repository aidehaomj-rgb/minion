package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 路线图 T16：意图守卫在回合里的接线——GATE 武装与解除的规则、计划回合与“直接做”不武装、
 * 武装期间用户的下一句话当作澄清、没结论时什么都不留。
 */
public class IntentGateTest {
    private static final String REQUEST = "帮我优化一下登录流程";
    private static final String AMBIGUOUS =
            "{\"ambiguous\":true,\"complex\":false,\"missing\":[],\"questions\":[\"改登录还是注册？\"],\"reason\":\"\"}";

    /** 只会答 quickComplete 的模型桩：按脚本回答，或抛超时。 */
    private static LlmClient answering(final String json) {
        return new LlmClient() {
            @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis)
                    throws LlmException {
                if (json == null) throw new LlmException(LlmException.Type.TIMEOUT, "timeout", false);
                return json;
            }
            @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) {
                throw new UnsupportedOperationException();
            }
            @Override public String completeChat(List<Message> messages, String systemPrompt) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static IntentGate gate(String mode, LlmClient llm) {
        IntentGate gate = new IntentGate();
        gate.configure(mode, 3000);
        gate.beginTurn(REQUEST, null, llm, false, false);
        return gate;
    }

    @Test public void theGateBlocksSideEffectsUntilAClarifyingToolSucceeds() {
        IntentGate gate = gate("GATE", answering(AMBIGUOUS));
        assertNotNull(gate.adopt(true, REQUEST, false));
        assertTrue(gate.armed());
        assertTrue(gate.hint().startsWith("[意图检查]"));
        assertTrue(gate.blocks("Write", new JsonObject()));
        assertTrue(gate.blocks("Bash", new JsonObject()));
        assertFalse(gate.blocks("Read", new JsonObject()));
        for (String tool : new String[] {"AskUserQuestion", "EnterPlanMode", "ExitPlanMode"})
            assertFalse("澄清与计划流程本身永远放行：" + tool, gate.blocks(tool, new JsonObject()));
        assertTrue(gate.refusal().contains("可参考的问题：改登录还是注册？") && gate.refusal().contains("AskUserQuestion"));

        gate.noteResult("Write", true);            // 别的工具成功不算澄清
        assertTrue(gate.armed());
        gate.noteResult("AskUserQuestion", false); // 没问成也不算
        assertTrue(gate.armed());
        gate.noteResult("AskUserQuestion", true);  // 提问拿到答案（含走了问题台账缓存、没经 answerAskUser 的情况）
        assertFalse(gate.armed());
        assertNull(gate.hint());
        assertFalse(gate.blocks("Write", new JsonObject()));
    }

    @Test public void planTurnsGoAheadsAndNonGateModesNeverArm() {
        IntentGate plan = gate("GATE", answering(AMBIGUOUS));
        assertNull("已在计划模式：不再通知界面", plan.adopt(true, REQUEST, true));
        assertFalse(plan.armed());
        assertTrue("提示照给模型", plan.hint().startsWith("[意图检查]"));

        IntentGate goAhead = gate("GATE", answering(AMBIGUOUS));
        goAhead.beginTurn("帮我优化一下登录流程，直接做不用问", null, answering(AMBIGUOUS), false, false);
        assertNotNull(goAhead.adopt(true, "帮我优化一下登录流程，直接做不用问", false));
        assertFalse("用户明示直接做：只留提示", goAhead.armed());

        IntentGate hint = gate("HINT", answering(AMBIGUOUS));
        assertNotNull(hint.adopt(true, REQUEST, false));
        assertFalse(hint.armed());
    }

    @Test public void whateverTheUserSaysNextReleasesTheGateAndIsNotJudgedAgain() {
        LlmClient llm = answering(AMBIGUOUS);
        IntentGate gate = gate("GATE", llm);
        gate.adopt(true, REQUEST, false);
        assertTrue(gate.armed());

        gate.beginTurn("就改登录那一块，顺便把注册也优化一下", null, llm, false, false);   // 听着像个新需求，其实是用户对提问的回答
        assertNull(gate.adopt(true, "就改登录那一块，顺便把注册也优化一下", false));
        assertFalse("闸门不能因为这条回答又被武装", gate.armed());

        gate = gate("GATE", llm);
        gate.adopt(true, REQUEST, false);
        gate.beginTurn("就按你的理解做", null, llm, false, true);
        assertNull(gate.adopt(false, "就按你的理解做", false));
        assertFalse("同一任务里的续接也算澄清", gate.armed());
    }

    @Test public void noConclusionMeansNothingIsLeftBehind() {
        IntentGate timeout = gate("GATE", answering(null));
        assertNull(timeout.adopt(true, REQUEST, false));
        assertFalse(timeout.armed());
        assertNull(timeout.hint());

        IntentGate skipped = new IntentGate();
        skipped.configure("GATE", 3000);
        skipped.beginTurn("你好", null, answering(AMBIGUOUS), false, false);   // 预筛不通过：不送检
        assertNull(skipped.adopt(true, "你好", false));
        assertFalse(skipped.armed());
    }

    @Test public void reconfiguringReleasesTheGate() {
        IntentGate gate = gate("GATE", answering(AMBIGUOUS));
        gate.adopt(true, REQUEST, false);
        gate.configure("HINT", 3000);
        assertFalse(gate.armed());
        gate.configure("OFF", 3000);
        assertNull(gate.hint());
        gate.beginTurn(REQUEST, null, answering(AMBIGUOUS), false, false);
        assertNull(gate.adopt(true, REQUEST, false));
    }
}
