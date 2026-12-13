package com.minion.core.cli;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.agent.TaskBoardEventBus;
import com.minion.core.agent.TodoList;
import com.minion.core.agent.TodoListHost;
import com.minion.core.tools.TodoReadTool;
import com.minion.core.tools.TodoWriteTool;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * WP20 §9.4.1 / §9.4.6：无界面模式（SDK）看到的清单——stream-json 的版本化 todo_updated 事件，
 * 以及 TodoWrite 结果里给宿主读的结构化回执（宿主不用解析 [x] 文本）。真清单 + 假宿主，HeadlessUi 按真实接线订阅总线。
 */
public class TodoUpdatedStreamEventTest {

    private static JsonObject json(String line) { return JsonParser.parseString(line).getAsJsonObject(); }

    /** 假宿主：落盘只记一笔（可以按需失败），发布走总线 */
    private static final class Rig {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final StreamJsonProtocol protocol;
        final TaskBoardEventBus bus = new TaskBoardEventBus(() -> "session-7");
        final TodoList list = new TodoList();
        final TodoWriteTool write = new TodoWriteTool(list);
        final TodoReadTool read = new TodoReadTool(list);
        final List<String> order = new ArrayList<String>();
        boolean failPersist;

        Rig(boolean streamJson) throws IOException {
            protocol = new StreamJsonProtocol(new PrintStream(bytes, true, "UTF-8"), streamJson);
            bus.subscribe(new HeadlessUi(protocol, "session-7")::onTaskBoardChanged);
            list.bind(new TodoListHost() {
                @Override public String taskId() { return "task-1"; }
                @Override public long revision() { return 1; }
                @Override public boolean inModelTurn() { return true; }
                @Override public void persist() throws IOException {
                    order.add("persist");
                    if (failPersist) throw new IOException("磁盘已满");
                }
                @Override public Set<String> successfulReceiptIds() { return new HashSet<String>(); }
                @Override public void publish(TaskBoardEvent event) { order.add("publish"); bus.publish(event); }
            });
        }

        List<JsonObject> lines() {
            List<JsonObject> out = new ArrayList<JsonObject>();
            for (String line : new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).split("\\r?\\n"))
                if (!line.trim().isEmpty()) out.add(json(line));
            return out;
        }

        List<String> order() { return Collections.unmodifiableList(order); }
    }

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    @Test public void aCommittedListArrivesAsAVersionedTodoUpdatedEventAfterPersistence() throws Exception {
        Rig rig = new Rig(true);

        ToolResult result = rig.write.execute(args("{\"items\":[{\"content\":\"甲\",\"status\":\"completed\"},{\"content\":\"乙\",\"status\":\"pending\"}]}"));

        assertTrue(result.output, result.ok);
        List<JsonObject> lines = rig.lines();
        assertEquals(1, lines.size());
        JsonObject event = lines.get(0);
        assertEquals("todo_updated", event.get("type").getAsString());
        assertEquals(StreamJsonProtocol.PROTOCOL_VERSION, event.get("protocolVersion").getAsInt());
        assertEquals("session-7", event.get("session_id").getAsString());
        assertEquals("task-1", event.get("task_id").getAsString());
        assertEquals(1, event.get("revision").getAsLong());
        assertEquals(1, event.get("list_version").getAsLong());
        assertTrue("板面版本带着：宿主据此丢弃迟到、重复的事件", event.get("board_version").getAsLong() > 0);
        assertEquals("todo_updated", event.get("kind").getAsString());
        assertEquals("current", event.get("reconciliation_state").getAsString());
        assertEquals("1/2 完成 · 1 待办", event.get("summary").getAsString());
        JsonObject snapshot = event.getAsJsonObject("snapshot");
        assertEquals(TodoList.SCHEMA_VERSION, snapshot.get("schemaVersion").getAsInt());
        assertEquals(1, snapshot.get("listVersion").getAsLong());
        assertEquals(1, snapshot.get("completed").getAsInt());
        assertEquals("甲", snapshot.getAsJsonArray("items").get(0).getAsJsonObject().get("content").getAsString());
        assertEquals("completed", snapshot.getAsJsonArray("items").get(0).getAsJsonObject().get("status").getAsString());
        assertEquals(2, event.getAsJsonArray("change_set").size());
        assertEquals("先落盘、后发事件", Arrays.asList("persist", "publish"), rig.order());
    }

    @Test public void rewritingTheSameListSucceedsWithoutASecondEventOrAPersistence() throws Exception {
        Rig rig = new Rig(true);
        String items = "{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}";
        assertTrue(rig.write.execute(args(items)).ok);
        int events = rig.lines().size();
        rig.order.clear();

        ToolResult again = rig.write.execute(args(items));

        assertTrue("重复写相同清单：成功", again.ok);
        assertFalse("但不算变更", lastLine(again).getAsJsonObject("todo_update").get("changed").getAsBoolean());
        assertEquals("不发第二个事件", events, rig.lines().size());
        assertEquals("也不落盘", Collections.<String>emptyList(), rig.order());
    }

    @Test public void aFailedPersistenceProducesAnErrorResultAndNoEvent() throws Exception {
        Rig rig = new Rig(true);
        assertTrue(rig.write.execute(args("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}")).ok);
        int events = rig.lines().size();
        rig.failPersist = true;

        ToolResult failed = rig.write.execute(args("{\"items\":[{\"content\":\"甲\",\"status\":\"completed\"}]}"));

        assertFalse(failed.ok);
        assertTrue(failed.output, failed.output.contains("已恢复到修改前"));
        assertEquals("宿主不会先收到「完成」、重启后又丢", events, rig.lines().size());
        assertEquals(TodoList.PENDING, rig.list.items.get(0).status);
    }

    @Test public void guidanceAndReplanArriveAsReconciliationEvents() throws Exception {
        Rig rig = new Rig(true);
        assertTrue(rig.write.execute(args("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}")).ok);

        rig.list.guidancePending();

        List<JsonObject> lines = rig.lines();
        assertEquals(2, lines.size());
        assertEquals("todo_updated", lines.get(1).get("type").getAsString());
        assertEquals("reconciliation", lines.get(1).get("kind").getAsString());
        assertEquals("pending_guidance", lines.get(1).get("reconciliation_state").getAsString());
        assertEquals("版本没变：只是对账状态变了", lines.get(0).get("list_version").getAsLong(), lines.get(1).get("list_version").getAsLong());
    }

    @Test public void plainOutputModeStaysSilent() throws Exception {
        Rig rig = new Rig(false);
        assertTrue(rig.write.execute(args("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}")).ok);
        assertEquals("非 stream-json 模式不写协议行", 0, rig.lines().size());
    }

    @Test public void todoWriteResultEndsWithAStructuredEnvelopeTheHostCanRead() throws Exception {
        Rig rig = new Rig(true);
        ToolResult first = rig.write.execute(args("{\"items\":[{\"content\":\"甲\",\"status\":\"in_progress\"},{\"content\":\"乙\",\"status\":\"pending\"}]}"));
        assertTrue(first.output, first.ok);
        JsonObject update = lastLine(first).getAsJsonObject("todo_update");
        assertTrue(update.get("ok").getAsBoolean());
        assertTrue(update.get("changed").getAsBoolean());
        assertEquals(1, update.get("listVersion").getAsLong());
        assertEquals("current", update.get("reconciliationState").getAsString());
        assertEquals(2, update.getAsJsonArray("changeSet").size());
        String id = rig.list.items.get(0).id;

        ToolResult marked = rig.write.execute(args("{\"action\":\"mark\",\"id\":\"" + id + "\",\"status\":\"completed\"}"));

        assertTrue(marked.output, marked.ok);
        JsonObject mark = lastLine(marked).getAsJsonObject("todo_update");
        assertEquals(2, mark.get("listVersion").getAsLong());
        assertEquals(1, mark.getAsJsonArray("changeSet").size());
        assertTrue(mark.getAsJsonArray("changeSet").get(0).getAsString().startsWith("status " + id + " in_progress → completed"));

        // 被拒的写入：结构化结果里没有 ok=true，清单版本不变
        ToolResult rejected = rig.write.execute(args("{\"action\":\"mark\",\"id\":\"" + id + "\",\"status\":\"completed\",\"expectedListVersion\":1}"));
        assertFalse(rejected.ok);
        assertTrue(rejected.output, rejected.output.contains("当前版本是 2"));
        assertFalse(rejected.output.contains("\"ok\":true"));
        assertEquals(2, rig.list.listVersion());
    }

    @Test public void todoReadGivesTheSnapshotTodoWriteIsFencedAgainst() throws Exception {
        Rig rig = new Rig(true);
        assertTrue(rig.write.execute(args("{\"items\":[{\"content\":\"甲\",\"status\":\"pending\"}]}")).ok);

        ToolResult read = rig.read.execute(new JsonObject());

        assertTrue(read.output, read.ok);
        JsonObject snapshot = json(read.output.substring(0, read.output.indexOf('\n'))).getAsJsonObject("todo_snapshot");
        assertEquals("与最近一次事件同版", rig.lines().get(0).get("list_version").getAsLong(), snapshot.get("listVersion").getAsLong());
        assertEquals("甲", snapshot.getAsJsonArray("items").get(0).getAsJsonObject().get("content").getAsString());
        assertTrue("后面是给人看的文本渲染", read.output.contains("- [ ] 甲（id "));
        assertEquals("只读：不发事件", 1, rig.lines().size());
    }

    private static JsonObject lastLine(ToolResult result) {
        String[] lines = result.output.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) if (!lines[i].trim().isEmpty()) return json(lines[i]);
        throw new AssertionError("结果里没有结构化回执：" + result.output);
    }
}
