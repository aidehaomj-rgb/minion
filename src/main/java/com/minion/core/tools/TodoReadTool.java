package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.agent.TodoList;

/**
 * 只读：读当前任务清单的权威快照（WP20 §9.4）。界面、/tasks、SDK 事件和完成度门禁读的都是同一份，
 * 这里原样给出：先一行 JSON（带 taskId / revision / listVersion，写清单时的 expected* 就从这里取），再是文本渲染。
 * 不改变任何状态，也不触发模型轮。
 */
public class TodoReadTool implements Tool {

    private final TodoList list;

    public TodoReadTool(TodoList list) { this.list = list; }

    @Override
    public String name() { return "TodoRead"; }

    @Override
    public String description() {
        return "读取当前任务清单（只读）：每项的 id、content、status（pending / in_progress / completed），以及任务修订和清单版本 listVersion。";
    }

    @Override public boolean isReadOnly(com.google.gson.JsonObject args) { return true; }
    @Override public boolean isConcurrencySafe(com.google.gson.JsonObject args) { return true; }
    @Override public boolean isDestructive(com.google.gson.JsonObject args) { return false; }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", description());
        schema.add("properties", new JsonObject());
        return schema;
    }

    @Override
    public ToolResult execute(JsonObject args) {
        JsonObject envelope = new JsonObject();
        envelope.add("todo_snapshot", list.snapshotJson());
        return ToolResult.success(envelope + "\n" + list.render());
    }
}
