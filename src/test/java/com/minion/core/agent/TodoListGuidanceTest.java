package com.minion.core.agent;

import com.google.gson.Gson;
import com.minion.core.agent.TodoList.Change;
import com.minion.core.agent.TodoList.ItemSpec;
import com.minion.core.agent.TodoList.TodoItem;
import com.minion.core.agent.TodoList.WriteResult;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * WP20 §9.2 / §9.3 / §9.4：带宿主的清单——修订 fence、引导与修订的事件顺序、先落盘后发事件、落盘失败回滚。
 * 宿主是内存里的假实现：修订由测试推进（等价于主循环在安全点排空用户补充之后 TaskState 形成新修订），
 * 落盘可以按需失败；不用睡眠等时间。
 */
public class TodoListGuidanceTest {

    /** 内存宿主：任务 / 修订由测试说了算，记下落盘与发事件的先后顺序 */
    private final class FakeHost implements TodoListHost {
        String task = "task-1";
        long revision = 1;
        boolean inTurn = true;
        boolean failPersist;
        int persists;
        String order = "";
        final Set<String> receipts = new HashSet<String>();
        final List<TaskBoardEvent> events = new ArrayList<TaskBoardEvent>();
        final TaskBoardEventBus bus = new TaskBoardEventBus(() -> "session-1");

        FakeHost() { bus.subscribe(events::add); }

        @Override public String taskId() { return task; }
        @Override public long revision() { return revision; }
        @Override public boolean inModelTurn() { return inTurn; }
        @Override public void persist() throws IOException {
            order += "P"; persists++;
            if (failPersist) throw new IOException("磁盘已满");
        }
        @Override public Set<String> successfulReceiptIds() { return new HashSet<String>(receipts); }
        @Override public void publish(TaskBoardEvent event) { order += "E"; bus.publish(event); }

        List<String> kinds() {
            List<String> out = new ArrayList<String>();
            for (TaskBoardEvent e : events) out.add(e.kind + ":" + e.reconciliationState);
            return out;
        }
    }

    private static ItemSpec item(String id, String content, String status) {
        ItemSpec s = new ItemSpec();
        s.id = id; s.content = content; s.status = status;
        return s;
    }

    private static ItemSpec fresh(String content, String status) { return item(null, content, status); }

    private static Change full(ItemSpec... items) {
        Change c = new Change();
        c.items.addAll(Arrays.asList(items));
        return c;
    }

    private static Change mark(String id, String status) {
        Change c = new Change();
        c.full = false; c.markId = id; c.markStatus = status;
        return c;
    }

    private static Change expecting(Change c, String task, long revision, long listVersion) {
        c.expectedTaskId = task; c.expectedRevision = revision; c.expectedListVersion = listVersion;
        return c;
    }

    private static TodoList seeded(FakeHost host) {
        TodoList list = new TodoList();
        list.bind(host);
        assertTrue(list.write(full(fresh("甲", TodoList.PENDING), fresh("乙", TodoList.COMPLETED))).ok);
        assertEquals(Arrays.asList("todo_updated:current"), host.kinds());
        return list;
    }

    private static String id(TodoList list, int index) { return list.items.get(index).id; }

    // ==================== 修订 fence ====================

    @Test public void outOfTurnWriteNeedsExpectedValuesAndStaleOnesAreRefused() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0), b = id(list, 1);
        long version = list.listVersion();

        host.inTurn = false;
        WriteResult bare = list.write(full(item(a, "甲", TodoList.COMPLETED), item(b, "乙", TodoList.COMPLETED)));
        assertFalse("回合之外不带 expected：拒绝", bare.ok);
        assertTrue(bare.message.contains("必须带 expectedTaskId"));

        WriteResult right = list.write(expecting(full(item(a, "甲", TodoList.IN_PROGRESS), item(b, "乙", TodoList.COMPLETED)),
                "task-1", 1, version));
        assertTrue(right.ok);
        assertEquals(version + 1, list.listVersion());

        WriteResult staleVersion = list.write(expecting(full(item(a, "甲", TodoList.COMPLETED), item(b, "乙", TodoList.COMPLETED)),
                "task-1", 1, version));
        assertFalse("过期的清单版本：拒绝", staleVersion.ok);
        assertTrue(staleVersion.message.contains("当前版本是 " + (version + 1)));

        WriteResult staleTask = list.write(expecting(full(item(a, "甲", TodoList.COMPLETED), item(b, "乙", TodoList.COMPLETED)),
                "task-0", 1, version + 1));
        assertFalse(staleTask.ok);
        assertTrue(staleTask.message.contains("任务已是 task-1"));

        assertEquals("三次被拒都没改事实", TodoList.IN_PROGRESS, list.items.get(0).status);
        assertEquals(version + 1, list.listVersion());

        host.inTurn = true;
        assertTrue("回合内的串行工具上下文：缺省 allowed", list.write(mark(a, TodoList.COMPLETED)).ok);
    }

    @Test public void revisionFenceRejectsWritesPlannedAgainstAnOlderRevision() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0), b = id(list, 1);
        // 任务修订推进了，但清单还没跟上（比如模型在修订推进前就已经在读旧清单）
        host.revision = 2;
        WriteResult stale = list.write(expecting(full(item(a, "甲", TodoList.COMPLETED), item(b, "乙", TodoList.COMPLETED)), "task-1", 1, list.listVersion()));
        assertFalse(stale.ok);
        assertTrue(stale.message.contains("任务修订已是 2（提交时写的是 1）"));
        assertEquals("旧清单整体转历史，迟到的旧写入没有把旧项捞回来", 0, list.items.size());
        assertEquals(TodoList.REQUIRED, list.reconciliationState());
    }

    // ==================== 引导与修订的事件顺序 ====================

    @Test public void guidanceMarksPendingImmediatelyWithoutTouchingBusinessState() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        long version = list.listVersion();
        host.events.clear();

        list.guidancePending();

        assertEquals(TodoList.PENDING_GUIDANCE, list.reconciliationState());
        assertArrayEquals("业务状态一项没改", new int[]{1, 2}, list.progress());
        assertEquals(version, list.listVersion());
        assertEquals("引导一被接受就发对账事件，不等主循环排空", Arrays.asList("reconciliation:pending_guidance"), host.kinds());
        TaskBoardEvent event = host.events.get(0);
        assertEquals("session-1", event.sessionId);
        assertEquals(1, event.revision);
        assertTrue(event.boardVersion > 0);
        assertTrue(event.snapshot.get("reconciliationState").getAsString().equals(TodoList.PENDING_GUIDANCE));
        assertTrue(list.render().contains("用户刚补充了要求"));
        assertTrue("待确认时旧清单仍是最新的计划", list.render().contains("- [ ] 甲"));
    }

    @Test public void newRevisionRetiresTheOldListAndAsksForAReplan() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0), b = id(list, 1);
        long version = list.listVersion();
        list.guidancePending();
        host.events.clear();

        host.revision = 2;              // 主循环在安全点排空用户补充，TaskState 形成新修订
        list.sync();

        assertEquals(TodoList.REQUIRED, list.reconciliationState());
        assertEquals("当前清单空了：旧项转历史", 0, list.items.size());
        assertArrayEquals("被取代的旧项不算新修订的欠账", new int[]{0, 0}, list.progress());
        assertFalse(list.hasOpenItems());
        assertEquals(version, list.listVersion());
        List<TodoItem> retired = list.retiredItems();
        assertEquals(2, retired.size());
        assertEquals("甲", retired.get(0).content());
        assertTrue("未结的旧项标 superseded", retired.get(0).superseded);
        assertEquals("乙", retired.get(1).content());
        assertFalse("已完成的旧项留作审计，不是 superseded", retired.get(1).superseded);
        assertEquals(Arrays.asList("reconciliation:required"), host.kinds());
        TaskBoardEvent event = host.events.get(0);
        assertTrue(event.changeSet.contains("supersede " + a + " 甲"));
        assertTrue(event.changeSet.contains("retire " + b + " 乙"));
        assertEquals(2, event.snapshot.getAsJsonArray("previousRevisionItems").size());
        assertTrue(event.snapshot.get("previousRevisionSummary").getAsString().contains("修订 1 的清单 1/2 完成"));
        String render = list.render();
        assertTrue(render.contains("清单待重规划"));
        assertTrue("模型仍能看到上一版的项（带原 id，便于保留）", render.contains("（id " + a + "）"));
    }

    @Test public void continuationThatDoesNotChangeRevisionClearsPendingWithoutAReplan() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0);
        list.guidancePending();
        assertEquals(TodoList.PENDING_GUIDANCE, list.reconciliationState());

        list.sync();                    // 用户只说了「继续」：TaskState 没有推进修订

        assertEquals("修订没变就不制造无谓重规划", TodoList.CURRENT, list.reconciliationState());
        assertEquals(2, list.items.size());
        assertEquals(TodoList.PENDING, list.items.get(0).status);
        assertTrue("清单照常可写", list.write(mark(a, TodoList.COMPLETED)).ok);
    }

    /** 排空中途执行代际变了、这次没排成（补充还在队列里）：引导还挂着，「待确认」不能解，也不发事件 */
    @Test public void syncKeepsPendingGuidanceWhileSupplementsAreStillQueued() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        list.guidancePending();
        assertEquals(TodoList.PENDING_GUIDANCE, list.reconciliationState());

        list.sync(true);            // 排空没排成

        assertEquals("引导还挂着：仍是待确认", TodoList.PENDING_GUIDANCE, list.reconciliationState());
        assertEquals("这一步不发任何事件", Arrays.asList("todo_updated:current", "reconciliation:pending_guidance"), host.kinds());

        list.sync();                // 之后真排空了、修订没变

        assertEquals(TodoList.CURRENT, list.reconciliationState());
        assertEquals(Arrays.asList("todo_updated:current", "reconciliation:pending_guidance", "reconciliation:current"), host.kinds());
    }

    @Test public void afterANewRevisionTheOldTodoWriteCannotOverwriteAndOnlyAReplanIsAccepted() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0), b = id(list, 1);
        long version = list.listVersion();
        host.revision = 2;
        list.sync();
        assertEquals(TodoList.REQUIRED, list.reconciliationState());

        // 迟到的旧写入：带旧修订 → 拒
        WriteResult stale = list.write(expecting(full(fresh("旧目标的收尾", TodoList.PENDING)), "task-1", 1, version));
        assertFalse(stale.ok);
        assertTrue(stale.message.contains("任务修订已是 2"));
        // 只改一项（mark）：新修订还没有清单，不能在旧清单上打勾 → 拒
        WriteResult partial = list.write(mark(a, TodoList.COMPLETED));
        assertFalse(partial.ok);
        assertTrue(partial.message.contains("待重规划"));
        assertEquals("两次被拒都没把旧项捞回当前清单", 0, list.items.size());
        assertEquals(TodoList.REQUIRED, list.reconciliationState());

        // 新修订的全量清单：仍然适用的项带原 id 保留，其余不继承
        Change replan = full(item(b, "乙", TodoList.COMPLETED), item(a, "甲", TodoList.PENDING), fresh("丙", TodoList.PENDING));
        replan.updateReason = "用户补充后重规划：保留甲乙，新增丙";
        replan.expectedRevision = 2L;
        WriteResult accepted = list.write(replan);
        assertTrue(accepted.message, accepted.ok);
        assertEquals(TodoList.CURRENT, list.reconciliationState());
        assertEquals(Arrays.asList(b, a, id(list, 2)), Arrays.asList(id(list, 0), id(list, 1), id(list, 2)));
        assertEquals(version + 1, list.listVersion());
        assertTrue(accepted.changeSet.contains("keep " + b + " 乙"));
        assertTrue(accepted.changeSet.toString().contains("add " + id(list, 2) + " 丙"));
        assertArrayEquals("新修订的完成率只看新清单", new int[]{1, 3}, list.progress());
        assertEquals("用户补充后重规划：保留甲乙，新增丙", list.updateReason);
        assertEquals("建清单、修订推进、重规划：各发各的事件，没有多余的", Arrays.asList("todo_updated:current", "reconciliation:required", "todo_updated:current"), host.kinds());
        assertEquals("新清单提交之后没有「上一版」可列了", 0, list.snapshotJson().getAsJsonArray("previousRevisionItems").size());
        list.guidancePending();
        assertTrue("再次引导时不会把更早那批被取代的项当成上一版", list.retiredItems().isEmpty());
    }

    @Test public void completedHistoryIsKeptForAuditButNotCountedInTheNewRevision() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0);
        host.revision = 2;
        list.sync();
        assertTrue(list.write(expecting(full(item(a, "甲", TodoList.PENDING), fresh("丙", TodoList.PENDING)), "task-1", 2, list.listVersion())).ok);
        assertArrayEquals("上一修订已完成的乙不在新清单里：不计数", new int[]{0, 2}, list.progress());
        com.google.gson.JsonObject saved = new Gson().toJsonTree(list).getAsJsonObject();
        boolean kept = false;
        for (com.google.gson.JsonElement e : saved.getAsJsonArray("history"))
            if ("乙".equals(e.getAsJsonObject().get("content").getAsString()))
                kept = TodoList.COMPLETED.equals(e.getAsJsonObject().get("status").getAsString())
                        && !e.getAsJsonObject().get("superseded").getAsBoolean();
        assertTrue("乙留在历史里供审计，状态没被改判", kept);
        // 重规划没有把上一版的乙带进来：它只是历史。新清单一旦提交，「上一版」这一批就不该再被列出来
        assertEquals("新清单提交之后没有「上一版」可列了：没被新清单采用的旧项只是历史", 0,
                list.snapshotJson().getAsJsonArray("previousRevisionItems").size());
        list.guidancePending();
        assertTrue("再次引导时不会把更早那批被取代的项当成上一版", list.retiredItems().isEmpty());
    }

    @Test public void switchingToAnotherTaskStartsFromAnEmptyList() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        host.task = "task-2";
        list.sync();
        assertEquals(TodoList.CURRENT, list.reconciliationState());
        assertEquals(0, list.items.size());
        assertEquals("新任务的清单从空开始", 0, list.items.size());
    }

    // ==================== 先落盘、后发事件；落盘失败回滚 ====================

    @Test public void persistHappensBeforeTheEventIsPublished() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0);
        host.order = "";
        assertTrue(list.write(mark(a, TodoList.COMPLETED)).ok);
        assertEquals("先 P（落盘）后 E（发事件）", "PE", host.order);
    }

    @Test public void persistenceFailureRollsBackTheListAndPublishesNoCompletion() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        String a = id(list, 0);
        long version = list.listVersion();
        host.events.clear();
        host.failPersist = true;

        WriteResult failed = list.write(mark(a, TodoList.COMPLETED));

        assertFalse(failed.ok);
        assertTrue(failed.message.contains("已恢复到修改前"));
        assertEquals(TodoList.PENDING, list.items.get(0).status);   // 内存里没有「假完成」
        assertEquals(0, list.items.get(0).completedAt);
        assertEquals(version, list.listVersion());
        assertTrue("落盘失败不发事件——界面和 SDK 不会先看到完成、重启后又丢：" + host.events, host.events.isEmpty());

        host.failPersist = false;
        host.order = "";
        assertTrue(list.write(mark(a, TodoList.COMPLETED)).ok);
        assertEquals("PE", host.order);
        assertEquals(TodoList.COMPLETED, list.items.get(0).status);
    }

    @Test public void failedListenerDoesNotBreakTheWriteOrOtherListeners() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        final int[] seen = {0};
        host.bus.subscribe(event -> { throw new IllegalStateException("界面崩了"); });
        host.bus.subscribe(event -> seen[0]++);
        assertTrue(list.write(mark(id(list, 0), TodoList.COMPLETED)).ok);
        assertEquals(1, seen[0]);
    }

    @Test public void boardVersionKeepsGrowingAcrossSessionsSoALateEventNeverLooksNewer() {
        TaskBoardEventBus first = new TaskBoardEventBus(() -> "s");
        List<TaskBoardEvent> a = new ArrayList<TaskBoardEvent>();
        first.subscribe(a::add);
        first.publish(TaskBoardEvent.unstamped("t", 1, 1, TaskBoardEvent.TODO_UPDATED, TodoList.CURRENT, null, "",
                java.util.Collections.singletonList("add"), java.util.Collections.<TodoItem>emptyList(), null));
        // 同一个会话关掉再装载：新的一条总线从一个比旧事件更大的板面版本开始
        TaskBoardEventBus reloaded = new TaskBoardEventBus(() -> "s");
        List<TaskBoardEvent> b = new ArrayList<TaskBoardEvent>();
        reloaded.subscribe(b::add);
        reloaded.publish(TaskBoardEvent.unstamped("t", 1, 1, TaskBoardEvent.TODO_UPDATED, TodoList.CURRENT, null, "",
                java.util.Collections.singletonList("add"), java.util.Collections.<TodoItem>emptyList(), null));
        assertTrue(a.get(0).boardVersion > 0);
        assertTrue(b.get(0).boardVersion > a.get(0).boardVersion);
        assertEquals("s", b.get(0).sessionId);
    }

    // ==================== 证据引用只能来自当前任务 / 修订的真实回执 ====================

    @Test public void evidenceMustReferenceRealSuccessfulReceipts() {
        FakeHost host = new FakeHost();
        host.receipts.add("receipt-1");
        TodoList list = new TodoList();
        list.bind(host);

        ItemSpec forged = fresh("甲", TodoList.COMPLETED);
        forged.evidenceReceiptIds = Arrays.asList("made-up");
        WriteResult r1 = list.write(full(forged));
        assertFalse(r1.ok);
        assertTrue(r1.message.contains("证据回执不存在"));

        ItemSpec real = fresh("甲", TodoList.COMPLETED);
        real.evidenceReceiptIds = Arrays.asList("receipt-1");
        assertTrue(list.write(full(real)).ok);
        assertEquals(Arrays.asList("receipt-1"), list.items.get(0).evidenceReceiptIds);

        host.receipts.clear();          // 修订推进后旧回执不再属于当前修订
        ItemSpec stale = item(id(list, 0), "甲", TodoList.COMPLETED);
        stale.evidenceReceiptIds = Arrays.asList("receipt-1");
        WriteResult r2 = list.write(full(stale));
        assertFalse(r2.ok);
        assertTrue(r2.message.contains("不属于当前任务修订"));
    }

    // ==================== 恢复会话：历史重建换任务 ID，清单要认回同一个任务 ====================

    @Test public void restoredListKeepsItsVersionWhenTheTaskIsRebuiltFromHistory() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        host.revision = 2;
        list.sync();                                    // 待重规划状态保存下来
        TodoList saved = list.detachedCopy();
        long version = saved.listVersion();

        TodoList restored = new TodoList();             // 重启后：新实例、任务 ID 被 restoreFromHistory 换掉
        restored.bind(host);
        restored.adopt(saved);
        restored.rebind("task-1-rebuilt", 2);

        assertEquals("重启前后是同一份清单、同一个版本", version, restored.listVersion());
        assertEquals(TodoList.REQUIRED, restored.reconciliationState());
        assertEquals("待重规划的上一版项照样能列出来（换了任务 ID 也认得）", 2, restored.retiredItems().size());
        assertTrue(restored.snapshotJson().get("taskId").getAsString().equals("task-1-rebuilt"));

        // 仍然适用的项带原 id 提交新清单：历史里的 id 找得到（宿主报的也是重建后的任务）
        String a = restored.retiredItems().get(0).id;
        host.task = "task-1-rebuilt";
        Change replan = full(item(a, "甲", TodoList.PENDING));
        replan.expectedTaskId = "task-1-rebuilt";
        replan.expectedRevision = 2L;
        WriteResult accepted = restored.write(replan);
        assertTrue(accepted.message, accepted.ok);
        assertEquals(TodoList.CURRENT, restored.reconciliationState());
        assertEquals(Arrays.asList(a), Arrays.asList(id(restored, 0)));
        assertTrue(accepted.changeSet.contains("keep " + a + " 甲"));
    }

    @Test public void restoredListTurnsToReplanOnlyWhenTheRevisionActuallyDiffers() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);                   // current，修订 1
        TodoList restored = new TodoList();
        restored.bind(host);
        restored.adopt(list.detachedCopy());
        restored.rebind("task-1-rebuilt", 1);
        assertEquals(TodoList.CURRENT, restored.reconciliationState());
        assertEquals(2, restored.items.size());

        TodoList drifted = new TodoList();
        drifted.bind(host);
        drifted.adopt(list.detachedCopy());
        drifted.rebind("task-1-rebuilt", 3);            // 恢复时重放出的补充更多：修订对不上
        assertEquals("修订对不上就要求重规划，不把旧清单当新修订的计划", TodoList.REQUIRED, drifted.reconciliationState());
        assertEquals(0, drifted.items.size());
        assertEquals(2, drifted.retiredItems().size());
    }

    @Test public void newSessionClearsTheListAndKeepsVersionsMonotonic() {
        FakeHost host = new FakeHost();
        TodoList list = seeded(host);
        long version = list.listVersion();
        list.clear();
        assertEquals(0, list.items.size());
        assertEquals(TodoList.CURRENT, list.reconciliationState());
        assertEquals("清单版本不回退：迟到的旧事件仍然对不上号", version + 1, list.listVersion());
        assertTrue("清空之后落盘的还是新格式", new Gson().toJsonTree(list).getAsJsonObject().get("schemaVersion").getAsInt() == TodoList.SCHEMA_VERSION);
    }
}
