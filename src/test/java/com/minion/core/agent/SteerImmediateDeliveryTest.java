package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.llm.*;
import com.minion.core.storage.HistoryArchive;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * steer.immediateDelivery（2.4.38 起默认开）：模型正在输出、或工具正在执行的时候，用户在运行中发来的引导不等这一步做完——
 * 在最近的安全检查点打断它并立即让模型读到；旧时机要等当前这一步执行完、下一个排空点才读。
 * 这里走真实链路（AgentLoop 主循环 + 工具批次 + 模型桩），断言的是发给模型的请求和写进会话的历史。
 */
public class SteerImmediateDeliveryTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();

    private static final String STEER="改为只做A";
    private static final String FINAL="好的，改为只做 A。"+AgentLoop.TASK_COMPLETE_MARKER;

    /**
     * 模型桩。hangAtAttempt 那一次请求先吐 hangText，然后一直挂着，直到 cancel() 或测试放行。被 cancel() 叫醒的，按
     * DeepSeekClient 的形态以「已取消」结束这条流（默认直接抛；cancelReportsError 时经 onError 报错后正常返回）。
     */
    private static final class Model extends FakeLlmClient {
        @FunctionalInterface interface Reply { void run(int attempt,StreamHandler handler)throws LlmException; }
        final List<List<Message>> wire=Collections.synchronizedList(new ArrayList<List<Message>>());
        final AtomicInteger attempts=new AtomicInteger();
        final CountDownLatch hangEntered=new CountDownLatch(1),hangRelease=new CountDownLatch(1);
        final AtomicInteger cancelCalls=new AtomicInteger();
        volatile Reply reply;
        volatile int hangAtAttempt=-1;
        volatile String hangText;
        /** 模拟已经收到工具调用增量的流：取消不生效，这条流照常收尾 */
        volatile boolean ignoreCancel;
        volatile boolean cancelReportsError;
        private volatile boolean cancelRequested;
        @Override public void streamChat(List<Message> messages,List<JsonObject> tools,StreamHandler handler)throws LlmException {
            int attempt=attempts.incrementAndGet();
            wire.add(new ArrayList<Message>(messages));
            if(attempt==hangAtAttempt) {
                if(hangText!=null)handler.onContent(hangText);
                hangEntered.countDown();
                try { hangRelease.await(20,TimeUnit.SECONDS); }
                catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                if(cancelRequested) {
                    if(cancelReportsError) { handler.onError(cancelled()); return; }
                    throw cancelled();
                }
            }
            Reply script=reply;
            if(script!=null)script.run(attempt,handler);
        }
        @Override public void cancel() {
            cancelCalls.incrementAndGet();
            if(ignoreCancel)return;
            cancelRequested=true;
            hangRelease.countDown();
        }
        /** 本桩模拟 DeepSeekClient：定向取消当前线程在飞流等价于唤醒挂起的 streamChat 并按取消收尾 */
        @Override public void cancelStreamOf(Thread owner) { cancel(); }
    }

    /** 可取消的长工具：一直等到测试放行；线程被中断（引导打断 / 用户停止）就抛出去，finished 保持 false */
    private static final class LongTool implements Tool {
        final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        volatile boolean wasInterrupted,finished;
        @Override public String name(){return "LongBuild";}
        @Override public String description(){return "长任务夹具";}
        @Override public JsonObject schema(){return new JsonObject();}
        @Override public ToolResult execute(JsonObject args)throws Exception {
            entered.countDown();
            try { release.await(30,TimeUnit.SECONDS); }
            catch(InterruptedException interrupted) { wasInterrupted=true;Thread.currentThread().interrupt();throw interrupted; }
            finished=true;
            return ToolResult.success("长任务原始后续步骤全部完成");
        }
    }

    private final class Fixture implements AutoCloseable {
        final Path root;final Session s;final Model model=new Model();final RecordingUi ui=new RecordingUi();
        final ToolRegistry tools=new ToolRegistry();final AgentLoop loop;
        Fixture()throws Exception {
            root=temp.newFolder().toPath();s=Session.create(root.toString(),"fake");
            Config config=Config.load(root);
            loop=new AgentLoop(model,tools,new SystemPromptBuilder(null),new ConfirmGate(config,new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),ui,null,
                    new Workspace(root.toString()),s);
            loop.setSessionStore(new SessionStore(root.resolve("sessions")));
            for(int i=0;i<6;i++)model.stopStatuses.add("completed");
        }
        SteeringReceipt receipt(String id) {
            for(SteeringReceipt r:s.steeringSnapshot())if(id.equals(r.id))return r;
            return null;
        }
        @Override public void close(){loop.shutdown();}
    }

    /** 长工具执行期间来了引导：不等它做完，模型的下一次请求里就已经带着这条引导。工具被请求中断、回执说明结果未确认，配对完整 */
    @Test public void steerArrivesDuringLongToolOrStreamIsReadImmediately() throws Exception {
        try(Fixture f=new Fixture()) {
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"build-1",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue("长工具没有开始执行",tool.entered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue("长工具一直没放行，引导却没有被及时读到（模型请求数="+f.model.wire.size()+"）",
                        await(()->f.model.wire.size()>=2,5000));
                assertFalse("读到引导的时候长工具还没做完",tool.finished);
                assertFalse("引导不是用户停止",f.loop.wasInterrupted());
                assertEquals("没有模型流在飞：不去取消模型客户端",0,f.model.cancelCalls.get());
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            Message sent=steerIn(f.model.wire.get(1),id);
            assertNotNull("发给模型的第二次请求里要有这条引导",sent);
            assertSteerInRequest(sent);
            assertTrue("可取消的长工具被请求中断",await(()->tool.wasInterrupted,5000));
            assertTrue("引导只入历史一次",oneSupplement(f.s.messages,STEER));
            assertTrue(f.s.pendingSupplements.isEmpty());
            assertNotNull(f.receipt(id));
            assertTrue("回执记为已读",f.receipt(id).isRead());
            assertTrue(toolResult(f.s.messages,"build-1").content,toolResult(f.s.messages,"build-1").content.contains("结果未确认"));
            assertPaired(f.s.messages);
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 模型正在输出时来了引导：正在飞的那条流被取消，已经输出的正文留在历史里、紧接着就是引导。这不是故障：不报错、不重试 */
    @Test public void steerCutsTheInFlightModelStreamAndKeepsPartialText() throws Exception {
        try(Fixture f=new Fixture()) {
            f.model.hangAtAttempt=1;f.model.hangText="先写到一半";
            f.model.reply=(n,h)->finalTurn(h,FINAL);
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(f.model.hangEntered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue("模型输出期间的引导没有被及时读到（模型请求数="+f.model.wire.size()+"）",
                        await(()->f.model.wire.size()>=2,5000));
                assertFalse("引导不是用户停止",f.loop.wasInterrupted());
                assertEquals("正在飞的模型流被取消了一次",1,f.model.cancelCalls.get());
            } finally { f.model.hangRelease.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertEquals(2,f.model.wire.size());
            List<Message> request=f.model.wire.get(1);
            Message supplement=steerIn(request,id);
            int partial=indexOfContent(request,"先写到一半");
            assertTrue("截断前已经输出的正文留在请求里",partial>=0);
            assertNotNull("第二次请求里要有这条引导",supplement);
            assertTrue("引导排在截断的正文之后",request.indexOf(supplement)>partial);
            assertEquals(1,countAssistant(f.s.messages,"先写到一半"));
            assertTrue(f.receipt(id).isRead());
            assertTrue("打断不是故障，不该报错："+f.ui.errors,f.ui.errors.isEmpty());
            assertTrue(f.loop.lastTurnSucceeded());
            assertFalse("请求结束后可打断标记要复位",f.loop.streamInFlight);
        }
    }

    /** 同一件事的另一种客户端形态：取消不是抛异常，而是经 onError 回调报错后正常返回。收尾必须一样 */
    @Test public void steerReportedThroughOnErrorStillEndsTheCutResponse() throws Exception {
        try(Fixture f=new Fixture()) {
            f.model.hangAtAttempt=1;f.model.hangText="先写到一半";f.model.cancelReportsError=true;
            f.model.reply=(n,h)->finalTurn(h,FINAL);
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(f.model.hangEntered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue(await(()->f.model.wire.size()>=2,5000));
            } finally { f.model.hangRelease.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertEquals(2,f.model.wire.size());
            assertSteerInRequest(steerIn(f.model.wire.get(1),id));
            assertEquals(1,countAssistant(f.s.messages,"先写到一半"));
            assertTrue("经回调报出来的取消同样不当故障处理："+f.ui.errors,f.ui.errors.isEmpty());
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 这条流已经收到工具调用增量、取消不生效：它完整收尾后，模型在没看到引导的情况下要的那次调用不执行，补「未执行」回执后先读引导 */
    @Test public void steerDuringModelRequestSkipsTheStaleToolCallsItProduced() throws Exception {
        try(Fixture f=new Fixture()) {
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.hangAtAttempt=1;f.model.hangText="先输出一点";f.model.ignoreCancel=true;
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"build-1",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(f.model.hangEntered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertEquals("这条流取消不生效：引导发出时它还没结束",1,f.model.wire.size());
            } finally { f.model.hangRelease.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertEquals(2,f.model.wire.size());
            assertEquals("模型是在没看到引导的情况下要的这次调用：不执行",1,tool.entered.getCount());
            assertSteerInRequest(steerIn(f.model.wire.get(1),id));
            assertTrue(toolResult(f.s.messages,"build-1").content,toolResult(f.s.messages,"build-1").content.contains("未执行"));
            assertPaired(f.s.messages);
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 建请求的途中来了引导（这里是取历史原文的时候）：手上这个请求已经旧了，不发；真正发出去的第一个请求就带着引导 */
    @Test public void steerArrivingWhileTheRequestIsBeingBuiltIsReadByTheVeryFirstRequest() throws Exception {
        try(Fixture f=new Fixture()) {
            f.s.taskState.begin("原任务",true);
            final AtomicReference<String> id=new AtomicReference<String>();
            final AtomicInteger searches=new AtomicInteger();
            f.loop.setSessionStore(new SessionStore(f.root.resolve("sessions")) {
                @Override public List<HistoryArchive.Hit> searchHistory(String session,String query,int limit,String task)throws IOException {
                    if(searches.getAndIncrement()==0)id.set(f.loop.offerSteering(STEER,null));
                    return super.searchHistory(session,query,limit,task);
                }
            });
            f.model.reply=(n,h)->finalTurn(h,FINAL);
            f.loop.runUserTurn("继续执行");   // 接着原任务做：建请求时会取一次历史原文
            assertNotNull(id.get());
            assertTrue("挂钩点真的走到了：这个回合取过历史原文",searches.get()>=2);
            assertEquals("旧请求不发：整个回合只发了一次模型请求",1,f.model.wire.size());
            assertSteerInRequest(steerIn(f.model.wire.get(0),id.get()));
            assertTrue(f.receipt(id.get()).isRead());
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 排队等端点放行、建请求的途中来了引导：手上这个旧请求不发出去（按「已取消、不发请求」处理），可打断标记保持复位，引导原样留在队列里 */
    @Test public void aSteerThatArrivesBeforeTheRequestGoesOutAbortsThatSend() throws Exception {
        try(Fixture f=new Fixture()) {
            assertNotNull(f.loop.offerSteering(STEER,null));
            f.loop.steerRoundBaseline=f.loop.steerSignal.get()-1;   // 模拟「这一轮开头排空之后才来」
            LlmException failure=null;
            try { send(f,Collections.singletonList(Message.user("旧请求"))); }
            catch(LlmException e) { failure=e; }
            assertNotNull("旧请求不发：以「已取消」结束",failure);
            assertEquals(LlmRecovery.Category.CANCELLED,LlmRecovery.classify(failure));
            assertEquals("没有真的发给模型",0,f.model.wire.size());
            assertFalse(f.loop.streamInFlight);
            assertEquals("引导原样留在挂起队列里",1,f.s.pendingSupplements.size());
        }
    }

    /** 开关关着（steer.immediateDelivery=false）：不提前打断当前执行，保持旧的排队时机——工具做完，引导在它之后才被读 */
    @Test public void flagOffKeepsLegacyQueuedBehavior() throws Exception {
        try(Fixture f=new Fixture()) {
            f.loop.confirmGate.config().setTransient("steer.immediateDelivery","false");
            assertFalse(f.loop.steerDeliveredImmediately());
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"build-1",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertFalse("开关关着：不提前打断正在执行的工具",tool.wasInterrupted);
                assertEquals("开关关着：工具没返回之前不发带着引导的下一次请求",1,f.model.wire.size());
                assertEquals("unread",f.receipt(id).state);
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertTrue("旧时机：工具照常做完",tool.finished);
            List<Message> history=f.s.messages;
            Message result=toolResult(history,"build-1"),supplement=steerIn(history,id);
            assertTrue(result.content,result.content.contains("长任务原始后续步骤全部完成"));
            assertNotNull(supplement);
            assertTrue("旧时机：引导排在工具结果之后才入历史",history.indexOf(supplement)>history.indexOf(result));
            assertEquals(STEER,supplement.content);
            assertSteerInRequest(steerIn(f.model.wire.get(1),id));
            assertTrue(f.receipt(id).isRead());
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 连续快速发三条：每条都进历史一次、都被模型读到，不丢不重；被它们打断的长工具不会做完 */
    @Test public void rapidMultipleSteersDeliveredOnceWithoutLoss() throws Exception {
        try(Fixture f=new Fixture()) {
            LongTool tool=new LongTool();f.tools.register(tool);
            String[] texts={"第一条引导","第二条引导","第三条引导"};
            CountDownLatch offered=new CountDownLatch(texts.length);
            f.model.reply=(n,h)->{
                if(n==1) { toolTurn(h,"build-1",tool); return; }   // 三条都发出之前，模型不给最终答复
                try { offered.await(5,TimeUnit.SECONDS); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); }
                finalTurn(h,"三条引导都收到了。"+AgentLoop.TASK_COMPLETE_MARKER);
            };
            Thread runner=runner(f,"原任务");runner.start();
            List<String> ids=new ArrayList<String>();
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                for(String text:texts)ids.add(f.loop.offerSteering(text,null));
                for(int i=0;i<texts.length;i++)offered.countDown();
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            List<Message> last=f.model.wire.get(f.model.wire.size()-1);
            for(int i=0;i<texts.length;i++) {
                String text=texts[i];
                assertNotNull(ids.get(i));
                assertTrue(text+" 在历史里恰好一条",oneSupplement(f.s.messages,text));
                assertTrue(text+" 必须进模型请求",containsSupplement(last,text));
                assertTrue(text+" 的回执记为已读",f.receipt(ids.get(i)).isRead());
            }
            assertTrue(f.s.pendingSupplements.isEmpty());
            assertTrue("长工具被请求中断",await(()->tool.wasInterrupted,5000));
            assertTrue("长工具没有做完",!tool.finished);
            assertPaired(f.s.messages);
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 引导打断不是用户取消：任务不记成中断 / 失败，之后的回合照常完成 */
    @Test public void steerDoesNotMarkTaskUserCancelled() throws Exception {
        try(Fixture f=new Fixture()) {
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"build-1",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue(await(()->f.model.wire.size()>=2,5000));
                assertFalse("打断的是当前这一步，不是整个任务",f.loop.wasInterrupted());
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertSteerInRequest(steerIn(f.model.wire.get(1),id));
            assertTrue("任务正常做完，不是被取消："+f.s.taskState.status,f.loop.lastTurnSucceeded());
            assertEquals("completed",f.s.taskState.status);
            assertTrue("没有报错："+f.ui.errors,f.ui.errors.isEmpty());
            for(String warning:f.ui.warnings)assertFalse("不该出现中断提示："+warning,warning.contains("中断"));
            f.model.reply=(n,h)->finalTurn(h,"第二个问题回答完了。"+AgentLoop.TASK_COMPLETE_MARKER);
            f.loop.runUserTurn("再回答一个问题");
            assertTrue("之后的回合照常完成",f.loop.lastTurnSucceeded());
            assertEquals("completed",f.s.taskState.status);
            assertFalse(f.loop.wasInterrupted());
        }
    }

    /** tools.orderedConcurrency.enabled=true 的那条调度路径：被取消的槽位由调度器补「未确认」回执，同样配对完整、同样立即读到引导 */
    @Test public void steerCutsAnOrderedBatchAndKeepsEveryCallPaired() throws Exception {
        try(Fixture f=new Fixture()) {
            f.loop.orderedConcurrencyEnabled=true;
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"build-1",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue(await(()->f.model.wire.size()>=2,5000));
                assertFalse(tool.finished);
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertSteerInRequest(steerIn(f.model.wire.get(1),id));
            assertTrue(await(()->tool.wasInterrupted,5000));
            assertTrue(toolResult(f.s.messages,"build-1").content,toolResult(f.s.messages,"build-1").content.contains("未确认"));
            assertPaired(f.s.messages);
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 工具批次里有一张确认卡正在等用户点头：不打断（那是用户马上要做的决定），引导排在它的结果之后读，仍然不丢 */
    @Test public void steerDoesNotInterruptAToolThatIsWaitingForTheUser() throws Exception {
        try(Fixture f=new Fixture()) {
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"build-1",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                ConfirmWaitRegistry.begin(f.s.id);
                try {
                    id=f.loop.offerSteering(STEER,null);
                    assertNotNull(id);
                    assertFalse("等用户决定的工具批次不打断",tool.wasInterrupted);
                    assertEquals(1,f.model.wire.size());
                } finally { ConfirmWaitRegistry.end(f.s.id); }
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertTrue("工具照常做完",tool.finished);
            assertSteerInRequest(steerIn(f.model.wire.get(1),id));
            assertTrue(f.receipt(id).isRead());
            assertTrue(f.loop.lastTurnSucceeded());
        }
    }

    /** 提交与 inFlight 登记之间来了引导、由登记后补取消那一行处理时：等确认卡或 AskUserQuestion 回答不取消在途 Future，否则照常取消 */
    @Test public void catchUpCancelAfterRegistrationHonorsUserDecisionGuard() throws Exception {
        assertFalse("正在等确认卡审批：补取消不取消在途工具批次", catchUpCancelledInWindow(true, false));
        assertFalse("正在等 AskUserQuestion 回答：补取消不取消在途工具批次", catchUpCancelledInWindow(false, true));
        assertTrue("非等待用户决策：登记后补取消照常取消在途工具批次", catchUpCancelledInWindow(false, false));
    }

    private boolean catchUpCancelledInWindow(boolean confirmWait, boolean askWait) throws Exception {
        try(Fixture f=new Fixture()) {
            f.s.taskState.begin("原任务",true);
            LongTool tool=new LongTool();f.tools.register(tool);
            if(confirmWait)ConfirmWaitRegistry.begin(f.s.id);
            java.lang.reflect.Field qField=AskUserQuestionTool.class.getDeclaredField("pendingQuestionId");
            qField.setAccessible(true);
            if(askWait)qField.set(f.loop.askUserTool,"q-pending-test");
            java.lang.reflect.Field poolField=AgentLoop.class.getDeclaredField("pool");
            poolField.setAccessible(true);
            final ExecutorService realPool=f.loop.pool;
            ExecutorService hookPool=new AbstractExecutorService() {
                private final AtomicBoolean fired=new AtomicBoolean();
                @Override public void execute(Runnable command) {
                    // 在 pool.execute 投递工作这一刻放入引导信号与挂起补充：此时 1562 行预检已过、inFlight 尚未登记，必然走 1591 补取消
                    if(fired.compareAndSet(false,true)) {
                        f.loop.steerSignal.incrementAndGet();
                        synchronized(f.s.pendingSupplements) { f.s.pendingSupplements.add(STEER); }
                    }
                    realPool.execute(command);
                }
                @Override public void shutdown(){realPool.shutdown();}
                @Override public List<Runnable> shutdownNow(){return realPool.shutdownNow();}
                @Override public boolean isShutdown(){return realPool.isShutdown();}
                @Override public boolean isTerminated(){return realPool.isTerminated();}
                @Override public boolean awaitTermination(long timeout,TimeUnit unit)throws InterruptedException{return realPool.awaitTermination(timeout,unit);}
            };
            poolField.set(f.loop,hookPool);
            final Throwable[] failure=new Throwable[1];
            Thread batch=new Thread(()->{
                try {
                    ToolCall call=new ToolCall();call.id="build-1";call.name=tool.name();call.arguments="{}";
                    java.lang.reflect.Method m=AgentLoop.class.getDeclaredMethod("dispatchToolBatch",
                            List.class,String.class,com.minion.core.llm.ModelCapabilityProfile.class,
                            List.class,StopGate.Progress.class,List.class,ToolLoopDetector.class);
                    m.setAccessible(true);
                    m.invoke(f.loop,Collections.singletonList(call),"tool_calls",null,
                            new ArrayList<StopGate.Receipt>(),new StopGate.Progress(),new ArrayList<String>(),new ToolLoopDetector());
                } catch(Throwable t) { failure[0]=t; }
            },"steer-catchup-cancel-test");
            batch.setDaemon(true);
            try {
                batch.start();
                if(!confirmWait&&!askWait) {
                    batch.join(5000);
                    assertFalse("非等待用户状态时补取消应结束在途工具批次",batch.isAlive());
                    if(failure[0]!=null)throw new AssertionError(failure[0]);
                    Message r=toolResult(f.s.messages,"build-1");
                    assertTrue(r.content,r.content.contains("结果未确认"));
                    assertFalse(tool.finished);
                    return true;
                }
                assertTrue("工具应当进入执行",tool.entered.await(5,TimeUnit.SECONDS));
                Thread.sleep(150);
                assertTrue("等待用户决策时在途工具批次不得被取消",batch.isAlive());
                assertFalse(tool.wasInterrupted);
                tool.release.countDown();
                batch.join(5000);
                assertFalse(batch.isAlive());
                if(failure[0]!=null)throw new AssertionError(failure[0]);
                Message r=toolResult(f.s.messages,"build-1");
                assertTrue(r.content,r.content.contains("长任务原始后续步骤全部完成"));
                assertTrue(tool.finished);
                return false;
            } finally {
                tool.release.countDown();
                poolField.set(f.loop,realPool);
                if(confirmWait)ConfirmWaitRegistry.end(f.s.id);
                qField.set(f.loop.askUserTool,null);
            }
        }
    }

    /** 开关名、默认值与回退方式：配置文件里没有这一行按开；写 false（含 --config 这类运行期覆盖）回到旧排队时机；循环跟着配置走 */
    @Test public void switchShipsOnAndExplicitFalseRollsBack() throws Exception {
        Path dir=temp.newFolder("old-config").toPath();
        // 从老版本升上来的配置文件：没有这个键（Config 先装出厂模板、再叠这份文件，所以取到的是模板里的 true）
        Files.write(dir.resolve("config.properties"),"model.thinking=true\n".getBytes(StandardCharsets.UTF_8));
        Config legacy=Config.load(dir);
        assertEquals("true",legacy.get("steer.immediateDelivery",null));
        assertTrue("老配置里没有这一行：按默认开",legacy.steerImmediateDelivery());
        assertTrue(FeatureFlags.known("steer.immediateDelivery"));
        assertEquals("开关目录里的默认值也是开","true",new FeatureFlags(legacy).value("steer.immediateDelivery"));
        legacy.setTransient("steer.immediateDelivery","false");
        assertFalse("写 false 回退旧排队时机",legacy.steerImmediateDelivery());
        assertFalse(new FeatureFlags(legacy).enabled("steer.immediateDelivery"));
        Files.write(dir.resolve("config.properties"),"steer.immediateDelivery=false\n".getBytes(StandardCharsets.UTF_8));
        assertFalse("写进配置文件同样回退",Config.load(dir).steerImmediateDelivery());
        assertTrue("出厂模板里写明这个键、默认开",new String(Files.readAllBytes(Paths.get("src/resource/config.properties")),StandardCharsets.UTF_8)
                .contains("steer.immediateDelivery=true"));
        try(Fixture f=new Fixture()) {
            assertTrue("循环跟着配置走",f.loop.steerDeliveredImmediately());
            f.loop.confirmGate.config().setTransient("steer.immediateDelivery","false");
            assertFalse(f.loop.steerDeliveredImmediately());
            f.loop.confirmGate.config().setTransient("steer.immediateDelivery","true");
            assertTrue(f.loop.steerDeliveredImmediately());
            assertNotNull(f.loop.offerSteering(STEER,null));
            assertEquals("没有回合在跑：引导只入队，不去取消任何东西",0,f.model.cancelCalls.get());
            assertEquals(1,f.s.pendingSupplements.size());
        }
    }

    /** 硬打断前台 ProcessTool 进程（真实子进程）与所有 DbTool 的同步/前台取消：revision 不被 executionGeneration 干扰，
     *  interrupted 保持 false、子 Agent 不被取消、引导进入下一次模型请求且 tool_call/结果配对完整 */
    @Test public void hardCancelKillsForegroundProcessToolProcessAndCancelsJdbcWithoutTouchingChildren() throws Exception {
        try(Fixture f=new Fixture()) {
            LongTool tool=new LongTool();f.tools.register(tool);
            final AtomicInteger dbSyncCancel=new AtomicInteger(),dbFgCancel=new AtomicInteger();
            final List<Long> dbFgRevisions=Collections.synchronizedList(new ArrayList<Long>());
            final List<String> dbFgTasks=Collections.synchronizedList(new ArrayList<String>());
            com.minion.core.tools.db.DbTool db=new com.minion.core.tools.db.DbTool(
                    com.minion.core.tools.db.DbType.MYSQL,null,f.root){
                @Override public java.util.concurrent.CompletableFuture<Integer> cancelForeground(String taskId,long revision,String reason) {
                    dbFgCancel.incrementAndGet();dbFgRevisions.add(revision);dbFgTasks.add(taskId);
                    return java.util.concurrent.CompletableFuture.completedFuture(1);
                }
                @Override public int cancelSynchronousQueries() { return dbSyncCancel.incrementAndGet(); }
            };
            f.loop.boundDatabaseTools.add(db);
            SubAgentLoop child=new SubAgentLoop("sys","子任务",f.root.toString(),new FakeLlmClient(),new ToolRegistry(),
                    new com.minion.core.tools.confirm.ConfirmGate(f.loop.confirmGate.config(),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),f.ui);
            f.loop.activeChildren.put("child-steer-hard-test",child);
            java.lang.reflect.Field cancelledField=SubAgentLoop.class.getDeclaredField("cancelled");
            cancelledField.setAccessible(true);

            com.minion.core.tools.dev.ProcessTool process=new com.minion.core.tools.dev.ProcessTool(f.loop.workspace);
            process.bind(process.runtimeJobs(),()->f.loop.session.taskState.id,()->f.loop.session.taskState.revision(),null);
            f.loop.boundProcessTool=process;
            boolean windows=System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win");
            String sleepCmd=windows?"ping -n 31 127.0.0.1":"sleep 30";

            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"build-hard",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id=null;long pid=-1;String taskId;long revision;
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                taskId=f.loop.session.taskState.id;revision=f.loop.session.taskState.revision();
                assertNotNull(taskId);
                JsonObject args=new JsonObject();args.addProperty("action","start");args.addProperty("command",sleepCmd);args.addProperty("waitForCompletion",true);
                ToolResult started=process.execute(args);
                assertTrue("前台进程启动失败: "+started.output,started.ok);
                for(com.minion.core.agent.RuntimeJobRegistry.JobRecord r:process.runtimeJobs().list()) {
                    if(r.externalInstanceId!=null&&r.externalInstanceId.startsWith("local-pid:"))
                        pid=Long.parseLong(r.externalInstanceId.substring("local-pid:".length()));
                }
                assertTrue("前台子进程 pid 没取到",pid>0);
                final long fpid=pid;
                assertTrue(com.minion.core.tools.ProcessCleanup.isAlive((int)fpid));

                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue("steer 后模型没有及时读到新引导",await(()->f.model.wire.size()>=2,5000));
                assertEquals("同步 JDBC cancelSynchronousQueries 被调用一次",1,dbSyncCancel.get());
                assertEquals("DbTool 前台取消入口被调用一次",1,dbFgCancel.get());
                assertEquals(Long.valueOf(revision),dbFgRevisions.get(0));
                assertEquals(taskId,dbFgTasks.get(0));
                assertTrue("前台 ProcessTool 子进程必须被物理杀掉（不依赖工作线程响应 interrupt）",
                        await(()->!com.minion.core.tools.ProcessCleanup.isAlive((int)fpid),8000));
                assertFalse("steer 绝不置 interrupted",f.loop.wasInterrupted());
                assertFalse("steer 绝不取消子 Agent",cancelledField.getBoolean(child));
                assertSteerInRequest(steerIn(f.model.wire.get(1),id));
                assertTrue(oneSupplement(f.s.messages,STEER));
                assertPaired(f.s.messages);
                assertTrue(f.receipt(id).isRead());
            } finally {
                tool.release.countDown();
                try{process.shutdown();}catch(Exception ignored){}
            }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
            assertTrue("steer 打断后任务正常完成而非用户取消",f.loop.lastTurnSucceeded());
        }
    }

    /** 前台 BashTool 硬杀：不中断执行线程本身，进程树照样被杀；且只杀本作用域，别的会话/子 Agent 作用域不动 */
    @Test public void bashHardKillTerminatesShellTreeWithoutInterruptAndOnlyForOwnScope() throws Exception {
        try(Fixture f=new Fixture()) {
            com.minion.core.tools.BashTool bash=new com.minion.core.tools.BashTool(f.loop.workspace,f.root,f.loop.confirmGate.config());
            boolean windows=System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win");
            String sleepCmd=windows?"ping -n 31 127.0.0.1":"sleep 30";
            JsonObject args=new JsonObject();args.addProperty("command",sleepCmd);args.addProperty("timeoutSeconds",60);
            final Object otherScope=new Object();
            final AtomicBoolean rootReturned=new AtomicBoolean(),otherReturned=new AtomicBoolean();
            Thread rootThread=new Thread(()->{
                com.minion.core.tools.BashTool.enterForegroundScope(f.loop);
                try{bash.execute(args);}catch(Exception ignored){}finally{rootReturned.set(true);}
            },"bash-hard-root");
            Thread otherThread=new Thread(()->{
                com.minion.core.tools.BashTool.enterForegroundScope(otherScope);
                try{bash.execute(args);}catch(Exception ignored){}finally{otherReturned.set(true);}
            },"bash-hard-other");
            rootThread.setDaemon(true);otherThread.setDaemon(true);
            try {
                rootThread.start();otherThread.start();
                assertTrue("根作用域前台 shell 没开始",await(()->bash.activeForegroundCount(f.loop)==1,8000));
                assertTrue("另一作用域前台 shell 没开始",await(()->bash.activeForegroundCount(otherScope)==1,8000));
                assertEquals(1,bash.cancelForegroundForScope(f.loop,"steer hard kill test"));
                assertTrue("未中断工作线程的情况下，前台 shell 进程树被强杀使 execute 立即退出",await(rootReturned::get,8000));
                assertEquals("另一作用域（如子 Agent）的 shell 绝不被误杀",1,bash.activeForegroundCount(otherScope));
                assertFalse(otherReturned.get());
            } finally {
                bash.cancelForegroundForScope(f.loop,"cleanup");
                bash.cancelForegroundForScope(otherScope,"cleanup");
            }
            rootThread.join(8000);otherThread.join(8000);
            assertFalse(rootThread.isAlive());assertFalse(otherThread.isAlive());
        }
    }

    /** 模型发起的 Bash 前台工具经 ToolExecutor 绑定根循环作用域：steer 后进程被杀、下一次请求带引导、回执配对 */
    @Test public void modelBashForegroundCallIsKilledBySteerAndReadImmediately() throws Exception {
        try(Fixture f=new Fixture()) {
            com.minion.core.tools.BashTool bash=new com.minion.core.tools.BashTool(f.loop.workspace,f.root,f.loop.confirmGate.config());
            f.tools.register(bash);
            boolean windows=System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win");
            String sleepCmd=windows?"ping -n 31 127.0.0.1":"sleep 30";
            String argJson="{\"command\":\""+sleepCmd+"\"}";
            f.model.reply=(n,h)->{
                if(n==1) {
                    ToolCall call=new ToolCall();call.id="bash-steer-1";call.name="Bash";call.arguments=argJson;
                    h.onFinish("tool_calls",new Usage(),Collections.singletonList(call));
                } else finalTurn(h,FINAL);
            };
            Thread runner=runner(f,"跑一个命令");runner.start();
            String id;
            try {
                assertTrue("Bash 工具前台进程没有进入根循环作用域",await(()->bash.activeForegroundCount(f.loop)==1,10000));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue("模型没在等待 Bash 结束的情况下立即读到引导",await(()->f.model.wire.size()>=2,5000));
                assertTrue("steer 后根循环前台 Bash 进程退出并注销",await(()->bash.activeForegroundCount(f.loop)==0,8000));
                assertFalse(f.loop.wasInterrupted());
                assertSteerInRequest(steerIn(f.model.wire.get(1),id));
                assertPaired(f.s.messages);
                assertTrue(f.receipt(id).isRead());
            } finally {
                bash.cancelForegroundForScope(f.loop,"cleanup");
            }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
        }
    }

    /** 工具工作线程完全忽略 Thread.interrupt：Future.cancel(true) 仍让主循环立刻从 futures.get 脱出，补配对回执并先读引导 */
    @Test public void uninterruptibleToolThreadDoesNotHoldMainLoopAfterSteer() throws Exception {
        try(Fixture f=new Fixture()) {
            final CountDownLatch entered=new CountDownLatch(1);
            final AtomicBoolean released=new AtomicBoolean(),returned=new AtomicBoolean();
            Tool stubborn=new Tool() {
                @Override public String name(){return "StubbornTool";}
                @Override public String description(){return "忽略中断的测试工具";}
                @Override public JsonObject schema(){return new JsonObject();}
                @Override public ToolResult execute(JsonObject args){
                    entered.countDown();
                    try {
                        while(!released.get()) {
                            try { Thread.sleep(50); } catch(InterruptedException ignored) { /* 故意忽略中断 */ }
                        }
                    } finally { returned.set(true); }
                    return ToolResult.success("晚到的原始结果");
                }
            };
            f.tools.register(stubborn);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"stubborn-1",stubborn);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            String id;
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                id=f.loop.offerSteering(STEER,null);
                assertNotNull(id);
                assertTrue("工作线程不响应中断时主循环也必须立刻让路读引导",await(()->f.model.wire.size()>=2,5000));
                assertFalse("工具工作线程根本没返回",returned.get());
                assertFalse(f.loop.wasInterrupted());
                assertSteerInRequest(steerIn(f.model.wire.get(1),id));
                Message r=toolResult(f.s.messages,"stubborn-1");
                assertTrue(r.content,r.content.contains("结果未确认"));
                assertPaired(f.s.messages);
                assertTrue(f.receipt(id).isRead());
            } finally {
                released.set(true);
            }
            runner.join(20000);assertFalse("回合没有结束",runner.isAlive());
        }
    }

    /** 硬打断只在 steer.immediateDelivery=true 且非等用户决策、非用户已停止时触发；用户停止后引导绝不复活任务 */
    @Test public void hardCancelHonorsFlagOffDecisionGuardAndUserStopPriority() throws Exception {
        // 开关关闭：即使回合在跑也不触发 JDBC/进程硬取消
        try(Fixture f=new Fixture()) {
            final AtomicInteger dbSyncCancel=new AtomicInteger();
            f.loop.boundDatabaseTools.add(new com.minion.core.tools.db.DbTool(com.minion.core.tools.db.DbType.MYSQL,null,f.root) {
                @Override public int cancelSynchronousQueries(){return dbSyncCancel.incrementAndGet();}
            });
            f.loop.confirmGate.config().setTransient("steer.immediateDelivery","false");
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"g-1",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                f.loop.offerSteering(STEER,null);
                assertEquals(0,dbSyncCancel.get());
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse(runner.isAlive());
        }
        // 等确认卡决策：不取消工具也不硬杀进程/JDBC
        try(Fixture f=new Fixture()) {
            final AtomicInteger dbSyncCancel=new AtomicInteger();
            f.loop.boundDatabaseTools.add(new com.minion.core.tools.db.DbTool(com.minion.core.tools.db.DbType.MYSQL,null,f.root) {
                @Override public int cancelSynchronousQueries(){return dbSyncCancel.incrementAndGet();}
            });
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"g-2",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                ConfirmWaitRegistry.begin(f.s.id);
                try {
                    f.loop.offerSteering(STEER,null);
                    Thread.sleep(150);
                    assertEquals("确认卡等待期间绝不硬取消 JDBC",0,dbSyncCancel.get());
                    assertFalse(tool.wasInterrupted);
                } finally { ConfirmWaitRegistry.end(f.s.id); }
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse(runner.isAlive());
        }
        // 用户已明确停止后：后续引导不得清除 interrupted，也不得再触发 steer 硬取消
        try(Fixture f=new Fixture()) {
            final AtomicInteger dbSyncCancel=new AtomicInteger();
            f.loop.boundDatabaseTools.add(new com.minion.core.tools.db.DbTool(com.minion.core.tools.db.DbType.MYSQL,null,f.root) {
                @Override public int cancelSynchronousQueries(){return dbSyncCancel.incrementAndGet();}
            });
            LongTool tool=new LongTool();f.tools.register(tool);
            f.model.reply=(n,h)->{if(n==1)toolTurn(h,"g-3",tool);else finalTurn(h,FINAL);};
            Thread runner=runner(f,"原任务");runner.start();
            try {
                assertTrue(tool.entered.await(5,TimeUnit.SECONDS));
                f.loop.interrupt();
                int afterUserStop=dbSyncCancel.get();
                f.loop.offerSteering(STEER,null);
                Thread.sleep(150);
                assertTrue("用户停止优先级最高：steer 不得清除 interrupted",f.loop.wasInterrupted());
                assertEquals("用户停止后 steer 不再追加硬取消",afterUserStop,dbSyncCancel.get());
            } finally { tool.release.countDown(); }
            runner.join(20000);assertFalse(runner.isAlive());
        }
    }

    // ==================== 夹具与断言辅助 ====================

    /** 与 DeepSeekClient 被取消时抛的是同一种异常 */
    private static LlmException cancelled() {
        return new LlmRecovery.Failure(LlmRecovery.Category.CANCELLED,LlmException.Type.NETWORK,"请求已取消",false,0,null);
    }

    private static Thread runner(Fixture f,String input) {
        Thread thread=new Thread(()->f.loop.runUserTurn(input),"steer-immediate-runner");
        thread.setDaemon(true);
        return thread;
    }

    /** 按条件等（10 毫秒一查）；到点还没成立返回 false */
    private static boolean await(BooleanSupplier condition,long timeoutMs)throws InterruptedException {
        long deadline=System.currentTimeMillis()+timeoutMs;
        while(!condition.getAsBoolean()) {
            if(System.currentTimeMillis()>=deadline)return false;
            Thread.sleep(10);
        }
        return true;
    }

    /** 直接走主循环发请求的那一个入口（AgentLoop.streamChat），不经主循环 */
    private static void send(Fixture f,List<Message> request)throws Exception {
        java.lang.reflect.Method method=AgentLoop.class.getDeclaredMethod("streamChat",List.class,StreamHandler.class,boolean.class,boolean.class);
        method.setAccessible(true);
        try { method.invoke(f.loop,request,new StreamHandler(){public void onFinish(String reason,Usage usage,List<ToolCall> calls){}},false,false); }
        catch(java.lang.reflect.InvocationTargetException e) {
            if(e.getCause() instanceof Exception)throw (Exception)e.getCause();
            throw e;
        }
    }

    private static void toolTurn(StreamHandler handler,String id,Tool tool) {
        ToolCall call=new ToolCall();call.id=id;call.name=tool.name();call.arguments="{}";
        handler.onContent("先执行 "+tool.name());
        handler.onFinish("tool_calls",new Usage(),Collections.singletonList(call));
    }

    private static void finalTurn(StreamHandler handler,String text) {
        handler.onContent(text);
        handler.onFinish("stop",new Usage(),Collections.<ToolCall>emptyList());
    }

    private static Message steerIn(List<Message> messages,String id) {
        if(id==null)return null;
        for(Message m:messages)if(m!=null&&id.equals(m.steeringId))return m;
        return null;
    }

    private static Message toolResult(List<Message> history,String callId) {
        for(Message m:history)if(m!=null&&m.role==Message.Role.TOOL&&callId.equals(m.toolCallId))return m;
        throw new AssertionError("历史里没有这次调用的工具回执: "+callId);
    }

    private static int indexOfContent(List<Message> messages,String content) {
        for(int i=0;i<messages.size();i++) {
            Message m=messages.get(i);
            if(m!=null&&m.role==Message.Role.ASSISTANT&&content.equals(m.content))return i;
        }
        return -1;
    }

    private static int countAssistant(List<Message> history,String content) {
        int n=0;
        for(Message m:history)if(m.role==Message.Role.ASSISTANT&&content.equals(m.content))n++;
        return n;
    }

    private static boolean oneSupplement(List<Message> history,String text) {
        int n=0;
        for(Message m:history)if(m.supplement&&text.equals(m.content))n++;
        return n==1;
    }

    /** 请求尾部动态控制块（&lt;minion_context&gt;）拼在最后一条用户消息正文之后：引导原文在开头，且 steeringId / supplement 标记不变 */
    private static void assertSteerInRequest(Message m) {
        assertNotNull(m);
        assertNotNull(m.content);
        assertTrue("请求里的引导正文开头就是引导原文: "+m.content.substring(0,Math.min(m.content.length(),80)),m.content.startsWith(STEER));
    }

    private static boolean containsSupplement(List<Message> request,String text) {
        for(Message m:request)if(m!=null&&m.supplement&&m.content!=null&&m.content.startsWith(text))return true;
        return false;
    }

    /** 每条带 toolCalls 的 assistant 消息，紧跟其后的 TOOL 消息必须与它一一对应（不多不少）——否则下一次请求会被接口 400 */
    private static void assertPaired(List<Message> history) {
        for(int i=0;i<history.size();i++) {
            Message assistant=history.get(i);
            if(assistant.toolCalls==null||assistant.toolCalls.isEmpty())continue;
            Set<String> expected=new HashSet<String>(),seen=new HashSet<String>();
            for(ToolCall toolCall:assistant.toolCalls)expected.add(toolCall.id);
            for(int j=i+1;j<history.size()&&history.get(j).role==Message.Role.TOOL;j++)
                assertTrue("同一个调用出现了两条回执: "+history.get(j).toolCallId,seen.add(history.get(j).toolCallId));
            assertEquals("assistant 的工具调用与 tool 回执必须一一配对",expected,seen);
        }
    }
}
