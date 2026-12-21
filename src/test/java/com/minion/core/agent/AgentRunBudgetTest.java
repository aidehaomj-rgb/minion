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

    @Test public void consumableBudgetsStopRunsWhileAdmissionLimitsOnlyRefuseNewWork(){
        AgentRunBudget requests=AgentRunBudget.of(0,0,1,0,0);
        requests.beginRequest();assertTrue(requests.exhaustedReason().contains("请求数"));

        AgentRunBudget children=AgentRunBudget.of(0,0,0,2,0);
        assertTrue("上限 2 必须恰好放行第 1 个",children.tryStartChild());assertNull(children.exhaustedReason());
        assertTrue("上限 2 必须恰好放行第 2 个",children.tryStartChild());
        assertNull("拿到名额的子 Agent 不算预算耗尽：它必须跑完，主 Agent 也不能因此整轮暂停",children.exhaustedReason());
        assertFalse("第 3 个不得先加计数再拒绝",children.tryStartChild());
        assertEquals(2,children.children());
        assertNull("被拒绝的是第 3 次启动，不是在途执行",children.exhaustedReason());

        AgentRunBudget tokens=AgentRunBudget.of(1000,0,0,0,0);
        tokens.record(usage(600));tokens.record(usage(500));
        assertTrue(tokens.exhaustedReason().contains("token"));

        AgentRunBudget retries=AgentRunBudget.of(0,0,0,0,1);
        assertTrue(retries.tryManualRetry());assertNull(retries.exhaustedReason());
        assertFalse(retries.tryManualRetry());
        assertNull(retries.exhaustedReason());
    }

    @Test public void wallClockBoundaryIsObservable()throws Exception{
        AgentRunBudget budget=AgentRunBudget.of(0,30,0,0,0);
        Thread.sleep(50);
        assertTrue(budget.exhaustedReason().contains("运行时间"));
        assertTrue(budget.describe().contains("wall="));
    }

    /** 拒绝 / 暂停文案要说清是哪个上限、上限是多少：模型和用户才知道该调哪个键 */
    @Test public void exhaustionMessagesNameTheKeyAndTheLimit()throws Exception{
        AgentRunBudget requests=AgentRunBudget.of(0,0,1,0,0);
        requests.beginRequest();
        assertTrue(requests.exhaustedReason().contains("agent.run.maxRequests=1"));
        AgentRunBudget tokens=AgentRunBudget.of(1000,0,0,0,0);
        tokens.record(usage(2000));
        assertTrue(tokens.exhaustedReason().contains("agent.run.maxTokens=1000"));
        AgentRunBudget wall=AgentRunBudget.of(0,30,0,0,0);
        assertNull("还没到上限就不能报耗尽",wall.exhaustedReason());
        Thread.sleep(50);
        assertTrue(wall.exhaustedReason().contains("agent.run.maxWallMillis=30"));
        assertTrue("时长要写成人能读的数，不是只有裸毫秒",wall.exhaustedReason().contains("30 毫秒"));
        assertEquals("2 小时",AgentRunBudget.humanMillis(7_200_000L));
        assertEquals("24 小时",AgentRunBudget.humanMillis(86_400_000L));
        assertEquals("1 分钟 30 秒",AgentRunBudget.humanMillis(90_000L));
        assertEquals("45 秒",AgentRunBudget.humanMillis(45_000L));
        assertEquals("3 小时 5 分钟",AgentRunBudget.humanMillis((3*60+5)*60_000L));
        assertEquals("0 毫秒",AgentRunBudget.humanMillis(0));
    }

    @Test public void limitsAreReadableSoRefusalMessagesCanQuoteThem(){
        AgentRunBudget budget=AgentRunBudget.of(11,22,33,24,6);
        assertEquals(24,budget.maxChildren());
        assertEquals(6,budget.maxManualRetries());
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

    @Test public void wallClockDoesNotRunWhileWaitingForTheUser(){
        long[] now={0};
        AgentRunBudget budget=AgentRunBudget.ofWithClock(60_000,()->now[0]);
        now[0]=10_000_000_000L;
        budget.userWait(true);
        now[0]+=2L*3600*1_000_000_000L;
        budget.userWait(false);
        assertNull(budget.exhaustedReason());
        assertEquals(10_000,budget.elapsedMillis());
        assertEquals(7_200_000,budget.userWaitMillis());
        assertTrue(budget.describe().contains("userWait=7200000ms"));
        now[0]+=51_000_000_000L;
        String reason=budget.exhaustedReason();
        assertTrue(reason,reason.contains("不含等用户确认")&&reason.contains("已等用户 2 小时"));
    }

    @Test public void waitingIsExcludedWhileInProgressAndNestingCountsOnce(){
        long[] now={0};
        AgentRunBudget budget=AgentRunBudget.ofWithClock(60_000,()->now[0]);
        budget.userWait(true);budget.userWait(true);
        now[0]=3L*3600*1_000_000_000L;
        assertNull(budget.exhaustedReason());
        assertEquals(0,budget.elapsedMillis());
        budget.userWait(false);
        assertEquals(10_800_000,budget.userWaitMillis());
        now[0]+=1_000_000_000L;
        budget.userWait(false);
        assertEquals(10_801_000,budget.userWaitMillis());
        assertNull(budget.exhaustedReason());
    }

    @Test public void rootRunStartAndAStrayEndResetTheWaitAccounting(){
        long[] now={0};
        AgentRunBudget budget=AgentRunBudget.ofWithClock(60_000,()->now[0]);
        budget.userWait(false);
        now[0]=5_000_000_000L;
        assertNull(budget.exhaustedReason());
        budget.userWait(true);
        now[0]=10_000_000_000L;
        budget.beginRootRun();
        budget.userWait(false);
        assertEquals(0,budget.userWaitMillis());
        now[0]+=61_000_000_000L;
        assertNotNull(budget.exhaustedReason());
    }

    private static final long HOUR=3_600_000_000_000L;   // 纳秒

    /** 2026-12-10 审计 P1 #26：子 Agent 等用户，只有整个任务都停在它身上时才暂停墙钟。
     *  以前任何一段等待都暂停——后台一张没人点的确认卡，就能让还在干活的根任务不受运行时间上限约束 */
    @Test public void aChildWaitingDoesNotPauseTheWallClockWhileAnyoneKeepsWorking(){
        long[] now={0};
        AgentRunBudget budget=AgentRunBudget.ofWithClock(3_600_000,()->now[0]);   // 根任务墙钟上限 1 小时
        budget.beginRootRun();
        budget.rootTurn(true);                 // 主 Agent 的回合在跑
        budget.childTurn(true);                // 后台子 Agent 在跑
        budget.childWait(true);                // 它冒泡了一张确认卡，用户没点
        assertFalse(budget.wallClockPaused());
        now[0]=2*HOUR;
        assertEquals("主 Agent 还在干活：这两个小时照常计时",7_200_000,budget.elapsedMillis());
        assertTrue(budget.exhaustedReason().contains("根任务运行时间达到上限"));

        budget.rootTurn(false);                // 主 Agent 的回合结束了，只剩这个子 Agent 在等用户
        assertTrue("整个任务停在等用户上：墙钟暂停",budget.wallClockPaused());
        now[0]+=2*HOUR;
        assertEquals(7_200_000,budget.elapsedMillis());

        budget.childTurn(true);                // 另一个子 Agent 还在干活
        assertFalse(budget.wallClockPaused());
        now[0]+=HOUR/2;
        assertEquals(7_200_000+1_800_000,budget.elapsedMillis());

        budget.rootTurn(true);budget.rootBlockedOnChild(true);   // 主 Agent 回来了，在 child_wait 里等那个在等用户的
        // 2026-12-10 复核：另一个子 Agent 还在干活。以前这时就把墙钟停了——它照样在消耗 token 和模型请求，
        // 根任务的运行时间上限却管不到它
        assertFalse("还有别的子 Agent 在干活：主 Agent 阻塞着也照常计时",budget.wallClockPaused());
        now[0]+=HOUR;
        assertEquals(7_200_000+1_800_000+3_600_000,budget.elapsedMillis());

        budget.childTurn(false);               // 另一个也干完了：整个任务停在等用户上，主 Agent 正阻塞着等它
        assertTrue("没有别的子 Agent 在干活了：墙钟暂停",budget.wallClockPaused());
        now[0]+=HOUR;
        assertEquals(7_200_000+1_800_000+3_600_000,budget.elapsedMillis());
        budget.rootBlockedOnChild(false);
        assertFalse(budget.wallClockPaused());

        budget.childWait(false);               // 用户点了
        now[0]+=HOUR;
        assertEquals("2 小时 + 半小时 + 1 小时 + 1 小时照常计时",7_200_000+1_800_000+3_600_000+3_600_000,budget.elapsedMillis());
        assertEquals("不计时的时间都记着：2 小时 + 1 小时",10_800_000,budget.userWaitMillis());
    }

    @Test public void theWallClockStillStopsWhenTheRootItselfIsWaitingOrTheTaskIsIdle(){
        long[] now={0};
        AgentRunBudget budget=AgentRunBudget.ofWithClock(3_600_000,()->now[0]);
        budget.beginRootRun();
        budget.rootTurn(true);
        budget.childTurn(true);budget.childWait(true);budget.childWait(true);   // 两个子 Agent 都在等用户
        assertFalse("主 Agent 还在跑：不暂停",budget.wallClockPaused());
        budget.rootTurn(false);
        assertTrue(budget.wallClockPaused());
        now[0]=5*HOUR;
        assertEquals(0,budget.elapsedMillis());
        assertNull(budget.exhaustedReason());
        budget.childWait(false);               // 一个不等了：另一个还在等，仍然暂停
        assertTrue(budget.wallClockPaused());
        now[0]+=HOUR;
        budget.childWait(false);
        now[0]+=HOUR;
        assertEquals("没人等用户了：从停下的地方接着计时",3_600_000,budget.elapsedMillis());
        budget.rootTurn(true);
        budget.userWait(true);                 // 主 Agent 自己要问用户：不管谁在干活都暂停
        assertTrue(budget.wallClockPaused());
        now[0]+=HOUR;
        budget.userWait(false);
        assertEquals(3_600_000,budget.elapsedMillis());
        budget.rootTurn(false);budget.childTurn(false);
    }

    /** WP21 §10.5：额度用到 80% 就把越线的项说出来（每项各自判）；没设上限的项不提；每次根任务运行只提示一次，额度重开后重新提示 */
    @Test public void nearingLimitNamesWhatCrossedTheLineAndNotifiesOncePerRun(){
        assertNull("不限额度：没有可提示的",AgentRunBudget.unlimited().nearingLimit(AgentRunBudget.NEARING_LIMIT));
        assertEquals(0.8,AgentRunBudget.NEARING_LIMIT,0.0001);

        AgentRunBudget requests=AgentRunBudget.of(0,0,5,0,0);
        for(int i=0;i<3;i++)requests.beginRequest();                 // 60%
        assertNull(requests.nearingLimit(0.8));
        requests.beginRequest();                                     // 80%
        assertEquals("请求 4/5",requests.nearingLimit(0.8));
        assertTrue("第一次：要提示",requests.markNearingNotified());
        assertFalse("同一次运行不提示第二遍",requests.markNearingNotified());
        assertEquals("面板要随时看得到越线的项", "请求 4/5",requests.nearingLimit(0.8));
        assertNull("比例是参数：按 81% 算 4/5 还没越线",requests.nearingLimit(0.81));
        requests.beginRequest();                                     // 100%
        assertEquals("请求 5/5",requests.nearingLimit(0.8));
        assertFalse(requests.markNearingNotified());
        requests.beginRootRun();                                     // 额度重开：重新提示
        assertNull(requests.nearingLimit(0.8));
        for(int i=0;i<4;i++)requests.beginRequest();
        assertTrue(requests.markNearingNotified());

        AgentRunBudget tokens=AgentRunBudget.of(1000,0,0,0,0);
        tokens.record(usage(799));
        assertNull(tokens.nearingLimit(0.8));
        tokens.record(usage(1));
        assertEquals("token 800/1,000",tokens.nearingLimit(0.8));

        final long[] now={0};
        AgentRunBudget wall=AgentRunBudget.ofWithClock(3_600_000,()->now[0]);   // 上限 1 小时
        assertNull(wall.nearingLimit(0.8));
        now[0]=47*60*1_000_000_000L+999_999_999L;                          // 47 分钟不到
        assertNull(wall.nearingLimit(0.8));
        now[0]=48*60*1_000_000_000L;                                        // 48 分钟 = 80%
        assertEquals("运行时间 48 分钟/1 小时",wall.nearingLimit(0.8));
    }

    /** 几项同时越线：一起说；用户等待的时间不算在运行时间里 */
    @Test public void nearingLimitJoinsEveryDimensionThatCrossedAndSkipsTheTimeTheUserTook(){
        final long[] now={0};
        AgentRunBudget budget=AgentRunBudget.ofWithClock(1000,3_600_000,10,()->now[0]);
        budget.record(usage(850));budget.beginRequest();budget.beginRequest();budget.beginRequest();budget.beginRequest();
        budget.beginRequest();budget.beginRequest();budget.beginRequest();budget.beginRequest();     // 8/10
        budget.userWait(true);now[0]=3_600_000_000_000L;budget.userWait(false);                       // 等了 1 小时：不计
        assertEquals("运行时间还没越线，只说另外两项", "请求 8/10、token 850/1,000",budget.nearingLimit(0.8));
        now[0]+=48*60*1_000_000_000L;
        assertEquals("请求 8/10、token 850/1,000、运行时间 48 分钟/1 小时",budget.nearingLimit(0.8));
    }

    private static Usage usage(int total){
        Usage u=new Usage();u.inputTokens=total;u.totalTokens=total;return u;
    }
}
