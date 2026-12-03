package com.minion.core.agent;

import com.minion.core.llm.Usage;
import org.junit.Test;

import static org.junit.Assert.*;

public class AgentRunBudgetTest {
    @Test public void unlimitedBudgetNeverStopsLegacyRuns(){
        AgentRunBudget budget=AgentRunBudget.unlimited();
        for(int i=0;i<100;i++)budget.beginRequest();
        assertTrue(budget.tryStartChild());assertTrue(budget.tryManualRetry());budget.record(usage(1000000));
        assertNull(budget.exhaustedReason());
    }

    @Test public void sharedCountersStopAtEveryConfiguredBoundary(){
        AgentRunBudget requests=AgentRunBudget.of(0,0,1,0,0);
        requests.beginRequest();assertTrue(requests.exhaustedReason().contains("请求数"));

        AgentRunBudget children=AgentRunBudget.of(0,0,0,2,0);
        assertTrue("上限 2 必须恰好放行第 1 个",children.tryStartChild());assertNull(children.exhaustedReason());
        assertTrue("上限 2 必须恰好放行第 2 个",children.tryStartChild());assertTrue(children.exhaustedReason().contains("子 Agent"));
        assertFalse("第 3 个不得先加计数再拒绝",children.tryStartChild());
        assertEquals(2,children.children());

        AgentRunBudget tokens=AgentRunBudget.of(1000,0,0,0,0);
        tokens.record(usage(600));tokens.record(usage(500));
        assertTrue(tokens.exhaustedReason().contains("token"));

        AgentRunBudget retries=AgentRunBudget.of(0,0,0,0,1);
        assertTrue(retries.tryManualRetry());assertTrue(retries.exhaustedReason().contains("手工重试"));
        assertFalse(retries.tryManualRetry());
    }

    @Test public void wallClockBoundaryIsObservable()throws Exception{
        AgentRunBudget budget=AgentRunBudget.of(0,30,0,0,0);
        Thread.sleep(50);
        assertTrue(budget.exhaustedReason().contains("运行时间"));
        assertTrue(budget.describe().contains("wall="));
    }

    @Test public void reasoningTokensAreNotLostWhenProviderTotalOmitsThem(){
        AgentRunBudget budget=AgentRunBudget.of(1000,0,0,0,0);
        Usage u=new Usage();u.inputTokens=100;u.outputTokens=10;u.reasoningTokens=50;u.totalTokens=110;
        budget.record(u);
        assertEquals("total 与 input+output+reasoning 取较大值，不能重复累加也不能漏 reasoning",160,budget.tokens());
    }

    @Test public void rootRunStartResetsWallAndCounters(){
        AgentRunBudget budget=AgentRunBudget.of(1000,10000,10,2,1);
        budget.beginRequest();budget.tryStartChild();budget.tryManualRetry();budget.record(usage(600));
        budget.beginRootRun();
        assertEquals(0,budget.requests());
        assertEquals(0,budget.children());
        assertEquals(0,budget.manualRetries());
        assertEquals(0,budget.tokens());
    }

    private static Usage usage(int total){
        Usage u=new Usage();u.inputTokens=total;u.totalTokens=total;return u;
    }
}
