package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP20 §9.4.7 / §9.4.8 / §9.6 第 8 条：TodoRead、任务面板（/tasks 与任务条摘要）、SDK 事件、StopGate 快照
 * 读的是同一份清单、同一个清单版本；旧 revision 的 superseded 项不被门禁当成欠账，新修订没重规划时门禁提醒一次。
 * 用真实装配的 AgentLoop（根清单挂着真宿主），只把界面回调换成记录器。
 */
public class TodoSurfaceParityTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private AgentLoop loop;
    private final List<TaskBoardEvent> events = new ArrayList<TaskBoardEvent>();

    @Before
    public void setup() throws Exception {
        Path root = tmp.newFolder("ws").toPath();
        Workspace workspace = new Workspace(root.toString());
        loop = new AgentLoop(new FakeLlmClient(), new ToolRegistry(),
                new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {
                    @Override public void onTaskBoardChanged(TaskBoardEvent event) { events.add(event); }
                }, null, workspace,
                Session.create(workspace.workDir(), "fake"));
    }

    @After
    public void cleanup() {
        try { loop.shutdown(); } catch (RuntimeException closed) { /* 会话已经关了 */ }
    }

    private ToolResult write(String json) throws Exception {
        loop.rootTurnActive = true;                      // 模型回合内的串行工具上下文
        try { return loop.registry().get("TodoWrite").execute(JsonParser.parseString(json).getAsJsonObject()); }
        finally { loop.rootTurnActive = false; }
    }

    private JsonObject readSnapshot() throws Exception {
        ToolResult result = loop.registry().get("TodoRead").execute(new JsonObject());
        assertTrue(result.output, result.ok);
        return JsonParser.parseString(result.output.substring(0, result.output.indexOf('\n'))).getAsJsonObject().getAsJsonObject("todo_snapshot");
    }

    private StopGate.Snapshot snapshot(String candidate) throws Exception {
        Method m = AgentLoop.class.getDeclaredMethod("stopSnapshot", String.class, List.class, int.class, int.class);
        m.setAccessible(true);
        return (StopGate.Snapshot) m.invoke(loop, candidate, new ArrayList<StopGate.Receipt>(), 0, 0);
    }

    private static JsonObject facts(StopGate.Snapshot s) {
        return JsonParser.parseString(s.input).getAsJsonObject().getAsJsonObject("facts");
    }

    private TaskBoardEvent lastUpdate() {
        TaskBoardEvent last = null;
        for (TaskBoardEvent e : events) if (TaskBoardEvent.TODO_UPDATED.equals(e.kind)) last = e;
        assertNotNull("没有收到清单事件", last);
        return last;
    }

    private static String tasksText(AgentLoop loop) {
        Session session = loop.session();
        return TaskBoardModel.render(TaskBoardModel.snapshot(session, null),
                TaskBoardModel.reconciliation(session), TaskBoardModel.listVersion(session));
    }

    @Test public void todoReadBoardSdkEventAndStopGateReadTheSameListVersion() throws Exception {
        loop.session().taskState.begin("三步任务", false);
        assertTrue(write("{\"items\":[{\"content\":\"甲\",\"status\":\"completed\"},{\"content\":\"乙\",\"status\":\"in_progress\","
                + "\"activeForm\":\"正在核对乙\"},{\"content\":\"丙\",\"status\":\"pending\"}]}").ok);

        JsonObject read = readSnapshot();
        assertEquals(1, read.get("listVersion").getAsLong());
        assertEquals(1, read.get("completed").getAsInt());
        assertEquals(3, read.get("total").getAsInt());
        assertEquals("current", read.get("reconciliationState").getAsString());
        assertEquals("乙", read.getAsJsonArray("items").get(1).getAsJsonObject().get("content").getAsString());
        assertEquals("正在核对乙", read.getAsJsonArray("items").get(1).getAsJsonObject().get("activeForm").getAsString());

        TaskBoardEvent event = lastUpdate();
        assertEquals("SDK 事件与 TodoRead 同版", 1, event.listVersion);
        assertEquals(loop.session().id, event.sessionId);
        assertEquals(loop.session().taskState.id, event.taskId);
        assertEquals("事件里的快照就是 TodoRead 那一份", read, event.snapshot);
        assertEquals("1/3 完成 · 1 进行中 · 1 待办", event.summary);

        String tasks = tasksText(loop);
        assertTrue(tasks, tasks.contains("清单版本 1"));
        assertTrue(tasks, tasks.contains("☑ 甲"));
        assertTrue(tasks, tasks.contains("◐ 乙（进行中：正在核对乙）"));
        assertTrue(tasks, tasks.contains("☐ 丙"));

        assertEquals("任务条摘要", "任务清单 1/3 完成 · 1 进行中  当前：正在核对乙",
                com.minion.gui.TaskStrip.summaryText(TaskBoardModel.currentSnapshot(loop.session(), null),
                        TaskBoardModel.reconciliation(loop.session())));

        StopGate.Snapshot gate = snapshot("做完了");
        JsonObject f = facts(gate);
        assertEquals("门禁快照里的清单版本", 1, f.get("todoListVersion").getAsLong());
        assertEquals("门禁的完成数与 TodoRead 一致（进行中算在分母里）", "主任务待办尚未完成（1/3）", gate.blocking);
        assertEquals(TodoList.CURRENT, f.get("todoReconciliation").getAsString());
    }

    @Test public void supersededItemsAreNotDebtAndTheGateAsksForAReplanOnce() throws Exception {
        loop.session().taskState.begin("三步任务", false);
        assertTrue(write("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"},{\"content\":\"乙\",\"status\":\"completed\"}]}").ok);
        assertEquals("主任务待办尚未完成（1/2）", snapshot("做完了").blocking);

        // 用户中途引导：修订推进，清单跟着转为「待重规划」（主循环在安全点排空补充之后调 sync）
        loop.session().taskState.addGuidance("改为按单号处理，甲不要了");
        loop.session().todos.sync();
        assertEquals(TodoList.REQUIRED, readSnapshot().get("reconciliationState").getAsString());
        assertEquals(0, readSnapshot().get("total").getAsInt());
        assertEquals("上一版的项列为 previousRevisionItems，不再是当前清单", 2, readSnapshot().getAsJsonArray("previousRevisionItems").size());
        String tasks = tasksText(loop);
        assertTrue(tasks, tasks.contains("待重规划"));
        assertTrue(tasks, tasks.contains("▨ 甲（已过期）"));

        StopGate.Snapshot first = snapshot("做完了");
        assertTrue(first.blocking, first.blocking.contains("请先用 TodoWrite 提交新修订的全量清单"));
        assertFalse("被取代的旧项不当成新目标的欠账", first.blocking.contains("主任务待办尚未完成"));
        assertEquals("只提醒一次，不无限重复旧项", "", snapshot("再做完了").blocking);

        // 模型提交新修订的清单：门禁恢复按新清单计数
        String kept = readSnapshot().getAsJsonArray("previousRevisionItems").get(1).getAsJsonObject().get("id").getAsString();
        assertTrue(write("{\"expectedRevision\":" + loop.session().taskState.revision() + ",\"items\":[{\"id\":\"" + kept
                + "\",\"content\":\"乙\",\"status\":\"completed\"},{\"content\":\"按单号重做\",\"status\":\"pending\"}]}").ok);
        assertEquals(TodoList.CURRENT, readSnapshot().get("reconciliationState").getAsString());
        assertEquals("主任务待办尚未完成（1/2）", snapshot("做完了").blocking);
        StopGate.Snapshot after = snapshot("做完了");
        assertEquals(readSnapshot().get("listVersion").getAsLong(), facts(after).get("todoListVersion").getAsLong());
    }

    @Test public void modelRequestRendersTheListOfTheCurrentRevision() throws Exception {
        loop.session().taskState.begin("三步任务", false);
        assertTrue(write("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}").ok);
        String rendered = loop.session().taskState.render(loop.session().todos);
        assertTrue(rendered, rendered.contains("主任务清单"));
        assertTrue("模型看得到稳定 id（按 id 改清单）", rendered.contains("（id " + loop.session().todos.items.get(0).id + "）"));

        // 修订推进了但还没人调 sync：渲染前自己对齐，模型不会把旧清单当最新计划
        loop.session().taskState.addGuidance("改为按单号处理");
        String stale = loop.session().taskState.render(loop.session().todos);
        assertTrue(stale, stale.contains("清单待重规划"));
        assertTrue("旧项标成已过期，只供参考", stale.contains("- [ ] 甲（已过期）"));
        assertEquals("主循环下一次 sync 把对账事件补发出去", TodoList.REQUIRED, loop.session().todos.reconciliationState());

        // 换了任务：旧任务的清单转历史，新任务从空清单开始
        loop.session().taskState.begin("另一件 unrelated 的事", false);
        String other = loop.session().taskState.render(loop.session().todos);
        assertFalse(other, other.contains("- [ ] 甲"));
        assertEquals(0, loop.session().todos.items.size());
    }

    @Test public void bothTodoToolsAreRegisteredAndTodoReadIsReadOnly() throws Exception {
        Tool read = loop.registry().get("TodoRead");
        assertNotNull(read);
        assertEquals("TodoRead", read.name());
        assertTrue(read.isReadOnly(new JsonObject()));
        assertTrue(read.isConcurrencySafe(new JsonObject()));
        assertFalse(read.isDestructive(new JsonObject()));
        assertNotNull(loop.registry().get("TodoWrite"));
        AgentToolPolicy readOnlyTurn = new AgentToolPolicy(true, "");
        assertTrue("只读（计划）回合里也读得到清单", readOnlyTurn.visible("TodoRead"));
        assertTrue("计划回合里能改清单（原有行为）", readOnlyTurn.visible("TodoWrite"));
        assertFalse(readOnlyTurn.visible("Bash"));
    }

    /**
     * WP20 §9.3 的顺序，走真实接线：引导被接受 → 立即 pending_guidance（不等主循环）→ 主循环在安全点排空补充、
     * 修订成了事实 → 清单转为「待重规划」并发事件。用户只说「继续」时修订不变：解除待确认，不制造重规划。
     */
    @Test public void drainingSupplementsRetiresTheListOnlyWhenTheRevisionActuallyMoves() throws Exception {
        loop.session().taskState.begin("三步任务", false);
        assertTrue(write("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}").ok);
        assertEquals(TodoList.CURRENT, loop.session().todos.reconciliationState());

        loop.offerSteering("继续", null);
        assertEquals("引导一被接受就标待确认", TodoList.PENDING_GUIDANCE, loop.session().todos.reconciliationState());
        loop.drainSupplements();
        assertEquals("「继续」不推进修订：解除待确认，清单还是那份清单", TodoList.CURRENT, loop.session().todos.reconciliationState());
        assertEquals(1, loop.session().todos.items.size());
        assertEquals("主任务待办尚未完成（0/1）", snapshot("做完了").blocking);

        loop.offerSteering("改为按单号处理", null);
        assertEquals(TodoList.PENDING_GUIDANCE, loop.session().todos.reconciliationState());
        loop.drainSupplements();
        assertEquals("修订推进：旧清单转「待重规划」", TodoList.REQUIRED, loop.session().todos.reconciliationState());
        assertEquals(0, loop.session().todos.items.size());
        List<String> kinds = new ArrayList<String>();
        for (TaskBoardEvent e : events) kinds.add(e.kind + ":" + e.reconciliationState);
        assertEquals(Arrays.asList("todo_updated:current", "reconciliation:pending_guidance", "reconciliation:current",
                "reconciliation:pending_guidance", "reconciliation:required"), kinds);
        assertTrue("新修订还没重规划：门禁提醒先更新清单，而不是重复旧项", snapshot("做完了").blocking.contains("请先用 TodoWrite"));
    }

    /**
     * 排空中途执行代际变了（落盘期间用户又发了新指令）：这次没排完，补充还在队列里。清单不能把「待确认」解掉——
     * 引导仍然挂着，要等它真被排空、而修订没变的那一次才解。
     */
    @Test public void anAbandonedDrainKeepsTheListPendingWhileTheSupplementIsStillQueued() throws Exception {
        loop.setSessionStore(new com.minion.core.storage.SessionStore(tmp.newFolder("sessions").toPath()) {
            @Override public void appendMessage(Session s, com.minion.core.llm.Message m) throws java.io.IOException {
                super.appendMessage(s, m);
                synchronized (loop.steeringFence) { loop.steeringEpoch++; }     // 写日志的功夫，代际变了
            }
        });
        loop.session().taskState.begin("三步任务", false);
        assertTrue(write("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}").ok);
        loop.offerSteering("继续", null);
        assertEquals(TodoList.PENDING_GUIDANCE, loop.session().todos.reconciliationState());
        long revision = loop.session().taskState.revision();

        loop.drainSupplements();

        assertEquals("没排完：补充还在队列里", 1, loop.session().pendingSupplements.size());
        assertEquals(revision, loop.session().taskState.revision());
        assertEquals("引导还挂着：仍是待确认", TodoList.PENDING_GUIDANCE, loop.session().todos.reconciliationState());

        loop.drainSupplements();        // 之后正常排空：「继续」不推进修订

        assertEquals(0, loop.session().pendingSupplements.size());
        assertEquals("真排空了、修订没变：这时才解除待确认", TodoList.CURRENT, loop.session().todos.reconciliationState());
        assertEquals(1, loop.session().todos.items.size());
    }

    /** WP20 §9.3：恢复会话时任务是从历史重建的（换了任务 ID）。清单要认回这个任务——重启前后是同一份清单，不是「换了任务」。 */
    @Test public void aRestoredListIsReboundToTheTaskRebuiltFromHistory() {
        final String[] beforeRestart = {"task-before-restart"};
        TodoList persisted = new TodoList();
        persisted.bind(new TodoListHost() {
            @Override public String taskId() { return beforeRestart[0]; }
            @Override public long revision() { return 1; }
            @Override public boolean inModelTurn() { return true; }
            @Override public void persist() { }
            @Override public java.util.Set<String> successfulReceiptIds() { return java.util.Collections.<String>emptySet(); }
            @Override public void publish(TaskBoardEvent event) { }
        });
        assertTrue(persisted.write(full(item(null, "写文档", TodoList.PENDING), item(null, "核对", TodoList.COMPLETED))).ok);
        String writer = persisted.items.get(0).id;
        Session saved = Session.create(loop.session().workDir, "fake");
        saved.messages.add(com.minion.core.llm.Message.realUser("写一份文档并核对"));
        saved.messages.add(com.minion.core.llm.Message.assistant("好的，先列个清单。"));
        saved.todos = persisted;

        loop.restoreSession(saved);

        TaskState rebuilt = loop.session().taskState;
        assertNotNull(rebuilt.id);
        assertNotEquals("历史重建换了任务 ID", "task-before-restart", rebuilt.id);
        assertEquals("重启前后是同一份清单", 2, loop.session().todos.items.size());
        assertEquals(writer, loop.session().todos.items.get(0).id);
        assertEquals(TodoList.CURRENT, loop.session().todos.reconciliationState());
        assertEquals("清单改认重建出来的任务", rebuilt.id, loop.session().todos.taskId);
        String rendered = rebuilt.render(loop.session().todos);
        assertTrue(rendered, rendered.contains("- [ ] 写文档"));
        assertFalse("不是「换了任务」，旧清单不会被转成历史", rendered.contains("清单待重规划"));
    }

    private static TodoList.ItemSpec item(String id, String content, String status) {
        TodoList.ItemSpec s = new TodoList.ItemSpec();
        s.id = id; s.content = content; s.status = status;
        return s;
    }

    private static TodoList.Change full(TodoList.ItemSpec... items) {
        TodoList.Change c = new TodoList.Change();
        c.items.addAll(Arrays.asList(items));
        return c;
    }
}
