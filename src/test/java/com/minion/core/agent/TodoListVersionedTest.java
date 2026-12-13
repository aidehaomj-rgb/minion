package com.minion.core.agent;

import com.google.gson.Gson;
import com.minion.core.agent.TodoList.Change;
import com.minion.core.agent.TodoList.ItemSpec;
import com.minion.core.agent.TodoList.TodoItem;
import com.minion.core.agent.TodoList.WriteResult;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP20 §9.6 第 1–3 条：版本化清单领域模型（不带宿主，纯内存）。
 * 旧 JSON 迁移后 ID 稳定且重启不变；非法输入 fail-closed；按 id 更新、重排后 mark 不错项；
 * 清单版本单调，过期的 expectedRevision / expectedListVersion 被拒且不改变事实。
 */
public class TodoListVersionedTest {

    private static final Gson GSON = new Gson();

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

    private static String id(TodoList list, int index) { return list.items.get(index).id; }

    private static List<String> ids(TodoList list) {
        List<String> out = new ArrayList<String>();
        for (TodoItem item : list.items) out.add(item.id);
        return out;
    }

    private static TodoList create(String... contents) {
        TodoList list = new TodoList();
        ItemSpec[] specs = new ItemSpec[contents.length];
        for (int i = 0; i < contents.length; i++) specs[i] = fresh(contents[i], TodoList.PENDING);
        assertTrue(list.write(full(specs)).ok);
        return list;
    }

    // ==================== 1. 迁移与 fail-closed ====================

    @Test public void legacySessionMigratesToStableIdsThatSurviveRestart() {
        String legacy = "{\"items\":[{\"text\":\"写文档\",\"done\":false},{\"text\":\"核对\",\"done\":true},null,{}]}";
        TodoList first = GSON.fromJson(legacy, TodoList.class);
        assertEquals("旧会话文件没有 schemaVersion", 0, first.schemaVersion);
        List<TodoItem> items = first.currentItems();
        assertEquals("空值项丢掉，其余原样保留", 3, items.size());
        String writer = items.get(0).id, checker = items.get(1).id;
        assertTrue(writer.matches("[0-9a-f]{8}"));
        assertTrue(checker.matches("[0-9a-f]{8}"));
        assertNotEquals(writer, checker);
        assertEquals("写文档", items.get(0).content());
        assertEquals("旧字段 done=true → completed", TodoList.COMPLETED, items.get(1).status);
        assertTrue(items.get(1).done);
        assertEquals(TodoList.SCHEMA_VERSION, first.schemaVersion);
        assertTrue("旧数据里内容为空的项在迁移说明里点名，不替用户删", first.migrationNotes.toString().contains("内容为空"));

        // 落盘再读回（重启）：ID 不变
        TodoList restarted = GSON.fromJson(GSON.toJson(first), TodoList.class);
        assertEquals(writer, restarted.currentItems().get(0).id);
        assertEquals(checker, restarted.currentItems().get(1).id);
        assertEquals(TodoList.SCHEMA_VERSION, restarted.schemaVersion);

        // 同一份旧数据迁移两次得到同样的 ID（按内容确定性生成，不是随机数）
        assertEquals(writer, GSON.fromJson(legacy, TodoList.class).currentItems().get(0).id);
        // 两条内容一样的旧项靠序号区分，不会撞 ID
        TodoList twins = GSON.fromJson("{\"items\":[{\"text\":\"重复\"},{\"text\":\"重复\"}]}", TodoList.class);
        assertNotEquals(twins.currentItems().get(0).id, twins.currentItems().get(1).id);
    }

    @Test public void legacyListWithSeveralInProgressIsKeptAndReportedNotRejudged() {
        TodoList legacy = GSON.fromJson("{\"items\":[{\"text\":\"甲\",\"status\":\"in_progress\"},{\"text\":\"乙\",\"status\":\"in_progress\"}]}", TodoList.class);
        assertEquals(2, legacy.currentItems().size());
        for (TodoItem item : legacy.currentItems()) assertEquals(TodoList.IN_PROGRESS, item.status);
        assertTrue(legacy.migrationNotes.toString().contains("同时有 2 个进行中"));
    }

    @Test public void oldVersionProjectionKeepsTextAndDone() {
        TodoList list = create("写文档");
        com.google.gson.JsonObject saved = GSON.toJsonTree(list).getAsJsonObject();
        com.google.gson.JsonObject first = saved.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("写文档", first.get("text").getAsString());   // 旧版本只认 text / done
        assertFalse(first.get("done").getAsBoolean());
        assertTrue(first.has("content") && first.has("status") && first.has("id"));
    }

    @Test public void duplicateIdsEmptyContentsAndBadStatusAreRejectedWholeWrite() {
        TodoList list = create("甲");
        String id = id(list, 0);
        long version = list.listVersion();

        WriteResult duplicates = list.write(full(item(id, "甲", TodoList.PENDING), item(id, "冒充甲", TodoList.PENDING)));
        assertFalse(duplicates.ok);
        assertTrue(duplicates.message.contains("id 重复"));

        WriteResult empty = list.write(full(item(id, "甲", TodoList.PENDING), fresh("  ", TodoList.PENDING)));
        assertFalse(empty.ok);
        assertTrue(empty.message.contains("内容不能为空"));

        WriteResult status = list.write(full(item(id, "甲", "已完工")));
        assertFalse(status.ok);
        assertTrue(status.message.contains("非法状态"));

        WriteResult unknownId = list.write(full(item("deadbeef", "凭空出现的项", TodoList.PENDING)));
        assertFalse(unknownId.ok);
        assertTrue(unknownId.message.contains("不在当前清单或历史里"));

        WriteResult unknownStatusValue = list.write(full(item(id, "甲", "done")));
        assertFalse(unknownStatusValue.ok);

        for (TodoList.TodoItem item : list.items) assertEquals("清单一个字都没动", "甲", item.content());
        assertEquals(1, list.items.size());
        assertEquals("被拒的写入不递增清单版本", version, list.listVersion());
    }

    @Test public void oversizedListAndTooLongContentAreRejected() {
        TodoList list = create("甲");
        ItemSpec[] tooMany = new ItemSpec[TodoList.MAX_ITEMS + 1];
        for (int i = 0; i < tooMany.length; i++) tooMany[i] = fresh("第 " + i + " 项", TodoList.PENDING);
        WriteResult many = list.write(full(tooMany));
        assertFalse(many.ok);
        assertTrue(many.message.contains("清单太长"));

        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < TodoList.MAX_CONTENT_CHARS + 1; i++) longText.append('长');
        WriteResult longItem = list.write(full(fresh(longText.toString(), TodoList.PENDING)));
        assertFalse(longItem.ok);
        assertTrue(longItem.message.contains("太长"));
        assertEquals(1, list.items.size());
    }

    @Test public void atMostOneInProgressPerList() {
        TodoList list = create("甲", "乙");
        String a = id(list, 0), b = id(list, 1);
        WriteResult two = list.write(full(item(a, "甲", TodoList.IN_PROGRESS), item(b, "乙", TodoList.IN_PROGRESS)));
        assertFalse(two.ok);
        assertTrue(two.message.contains("最多一个进行中"));
        assertEquals("整条拒绝：甲也没被标成进行中", TodoList.PENDING, list.items.get(0).status);
        assertTrue(list.write(full(item(a, "甲", TodoList.IN_PROGRESS), item(b, "乙", TodoList.PENDING))).ok);
    }

    // ==================== 2. 按 id 更新、重排、全量替换保留 ID ====================

    @Test public void createInProgressCompletedById() {
        TodoList list = create("写文档");
        String doc = id(list, 0);

        WriteResult running = list.write(mark(doc, TodoList.IN_PROGRESS));
        assertTrue(running.ok);
        assertEquals(TodoList.IN_PROGRESS, list.items.get(0).status);
        assertFalse(list.items.get(0).done);
        assertTrue(running.changeSet.contains("status " + doc + " pending → in_progress"));

        WriteResult done = list.write(mark(doc, TodoList.COMPLETED));
        assertTrue(done.ok);
        assertTrue(list.items.get(0).isCompleted());
        assertTrue(list.items.get(0).done);
        assertTrue(list.items.get(0).completedAt > 0);
        assertArrayEquals(new int[]{1, 1}, list.progress());
    }

    @Test public void markByIdAfterReorderHitsTheRightItem() {
        TodoList list = create("甲", "乙", "丙");
        String a = id(list, 0), b = id(list, 1), c = id(list, 2);
        // 重排：丙、甲、乙
        assertTrue(list.write(full(item(c, "丙", TodoList.PENDING), item(a, "甲", TodoList.PENDING), item(b, "乙", TodoList.PENDING))).ok);
        assertEquals(Arrays.asList(c, a, b), ids(list));

        assertTrue(list.write(mark(a, TodoList.COMPLETED)).ok);
        assertEquals("按 id 标的是甲", TodoList.COMPLETED, list.items.get(1).status);
        assertEquals("下标 0 的丙不受影响", TodoList.PENDING, list.items.get(0).status);
        assertEquals(TodoList.PENDING, list.items.get(2).status);

        // 下标入口已弃用但保持老行为：它改的就是那个位置的项（现在是丙）
        assertTrue(list.markDone(0));
        assertEquals(TodoList.COMPLETED, list.items.get(0).status);
        assertFalse("id 不在清单里就报错，不悄悄改别人", list.write(mark("deadbeef", TodoList.COMPLETED)).ok);
    }

    @Test public void fullReplacementKeepsIdsAndRecordsRenameStatusAndRemoval() {
        TodoList list = create("甲", "乙", "丙");
        String a = id(list, 0), b = id(list, 1), c = id(list, 2);
        long version = list.listVersion();

        Change replan = full(item(c, "丙", TodoList.COMPLETED), item(a, "甲（改名）", TodoList.IN_PROGRESS), fresh("丁", TodoList.PENDING));
        replan.updateReason = "重排并改名";
        WriteResult result = list.write(replan);
        assertTrue(result.ok);
        assertTrue(result.changed);
        assertEquals("仍然适用的项带原 id", Arrays.asList(c, a, ids(list).get(2)), ids(list));
        assertNotEquals("新项拿到新 id，不沿用被删的乙", b, ids(list).get(2));
        assertEquals("甲（改名）", list.items.get(1).content());
        assertTrue(result.changeSet.contains("rename " + a + " 甲 → 甲（改名）"));
        assertTrue(result.changeSet.contains("remove " + b + " 乙"));
        assertTrue(result.changeSet.toString().contains("add " + ids(list).get(2)));
        assertEquals(version + 1, list.listVersion());
        assertEquals("重排并改名", list.updateReason);

        // 被删的未结项进历史、标 superseded；拿原 id 重新采用时把它拿回来
        assertTrue(list.write(full(item(b, "乙", TodoList.PENDING), item(a, "甲（改名）", TodoList.IN_PROGRESS))).ok);
        assertFalse(list.items.get(0).superseded);
        assertEquals(TodoList.PENDING, list.items.get(0).status);
    }

    // ==================== 3. 版本单调、过期版本被拒 ====================

    @Test public void listVersionIsMonotonicAndIdenticalRewriteDoesNotBump() {
        TodoList list = create("甲");
        String a = id(list, 0);
        long v1 = list.listVersion();
        assertTrue(list.write(full(item(a, "甲", TodoList.IN_PROGRESS))).ok);
        long v2 = list.listVersion();
        assertTrue(v2 > v1);

        WriteResult same = list.write(full(item(a, "甲", TodoList.IN_PROGRESS)));
        assertTrue("重复写相同清单：成功", same.ok);
        assertFalse("但不算变更", same.changed);
        assertEquals("版本不递增", v2, same.listVersion);
        assertEquals(v2, list.listVersion());
    }

    @Test public void staleExpectedListVersionIsRejectedWithoutChangingFacts() {
        TodoList list = create("甲", "乙");
        String a = id(list, 0), b = id(list, 1);
        long version = list.listVersion();

        Change stale = full(item(a, "甲", TodoList.COMPLETED), item(b, "乙", TodoList.COMPLETED));
        stale.expectedListVersion = version - 1;
        WriteResult r1 = list.write(stale);
        assertFalse(r1.ok);
        assertTrue(r1.message.contains("清单已被别的写入改过"));
        assertTrue(r1.message.contains("当前版本是 " + version));
        assertEquals("被拒不改版本", version, list.listVersion());
        for (TodoItem item : list.items) assertEquals(TodoList.PENDING, item.status);

        Change right = full(item(a, "甲", TodoList.COMPLETED), item(b, "乙", TodoList.COMPLETED));
        right.expectedListVersion = version;
        WriteResult r2 = list.write(right);
        assertTrue(r2.ok);
        assertEquals(version + 1, list.listVersion());

        WriteResult again = list.write(stale);
        assertFalse("同一个旧版本再提交还是被拒", again.ok);
        assertEquals("版本只涨了一次", version + 1, list.listVersion());
    }

    private static Change mark(String id, String status) {
        Change c = new Change();
        c.full = false; c.markId = id; c.markStatus = status;
        return c;
    }
}
