package com.minion.core.agent;

import com.minion.core.llm.Usage;
import org.junit.Test;

import static org.junit.Assert.*;

public class AgentRunBudgetTest {
    @Test public void unlimitedBudgetNeverStopsLegacyRuns(){
        AgentRunBudget budget=AgentRunBudget.unlimited();
        for(int i=0;i<100;i++)budget.beginRequest();
        budget.childStarted();budget.manualRetry();budget.record(usage(1000000));
        assertNull(budget.exhaustedReason());
    }

    @Test public void sharedCountersStopAtEveryConfiguredBoundary(){
        AgentRunBudget requests=AgentRunBudget.of(0,0,1,0,0);
        requests.beginRequest();assertTrue(requests.exhaustedReason().contains("请求数"));

        AgentRunBudget children=AgentRunBudget.of(0,0,0,2,0);
        children.childStarted();assertNull(children.exhaustedReason());
        children.childStarted();assertTrue(children.exhaustedReason().contains("子 Agent"));

        AgentRunBudget tokens=AgentRunBudget.of(1000,0,0,0,0);
        tokens.record(usage(600));tokens.record(usage(500));
        assertTrue(tokens.exhaustedReason().contains("token"));

        AgentRunBudget retries=AgentRunBudget.of(0,0,0,0,1);
        retries.manualRetry();assertTrue(retries.exhaustedReason().contains("手工重试"));
    }

    @Test public void wallClockBoundaryIsObservable()throws Exception{
        AgentRunBudget budget=AgentRunBudget.of(0,30,0,0,0);
        Thread.sleep(50);
        assertTrue(budget.exhaustedReason().contains("运行时间"));
        assertTrue(budget.describe().contains("wall="));
    }

    private static Usage usage(int total){
        Usage u=new Usage();u.inputTokens=total;u.totalTokens=total;return u;
    }
}
