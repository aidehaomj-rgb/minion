package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.agent.TodoList;
import com.minion.core.agent.TodoList.Change;
import com.minion.core.agent.TodoList.ItemSpec;
import com.minion.core.agent.TodoList.WriteResult;

/**
 * 任务清单跟踪（WP20 §9.4）。
 * <ul>
 *   <li>省略 action / create / update：按 items 全量替换。每项 {id?, content|text, status?, done?, priority?, activeForm?,
 *       evidenceReceiptIds?, note?}；保留仍然适用的项要带它的原 id（改名、完成、删除才追得上），新项不要带 id。</li>
 *   <li>mark：{"id": "…", "status": "completed|in_progress|pending"}，按 id 改一项的状态（缺省 completed）。
 *       下标 index 已弃用：清单重排后会错项。</li>
 * </ul>
 * 修订与版本的 fence：expectedTaskId / expectedRevision / expectedListVersion 可选；给了就必须和当前一致，否则整条拒绝并告知当前版本。
 * 都省略时只在模型回合的串行工具上下文里允许。校验、落盘、发事件都在 {@link TodoList#write} 里，这里只解析参数。
 * 输出先是给人 / 模型看的文本，最后一行是结构化结果（宿主读 JSON，不用解析 [x]）。
 */
public class TodoWriteTool implements Tool {

    private final TodoList list;

    public TodoWriteTool(TodoList list) { this.list = list; }

    @Override
    public String name() { return "TodoWrite"; }

    /** §2.1 显式标注：全量替换任务列表，必须串行（默认 fail-closed 亦为串行，此处落档防误标） */
    @Override public boolean isConcurrencySafe(com.google.gson.JsonObject args) { return false; }

    @Override
    public String description() {
        return "维护任务清单：create/update 按 items 全量替换（每项 content、status=pending|in_progress|completed，可带 priority、activeForm；"
                + "保留的项带原 id）；mark 按 id 改一项的状态。同一清单最多一个进行中。";
    }

    @Override
    public JsonObject schema() {
        // 手写精确 schema：SchemaGenerator.objectSchema 全按 string 生成，
        // 曾把 items 声明为 string，误导模型传字符串数组导致 execute 抛 Not a JSON Object
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.addProperty("description", description());

        JsonObject props = new JsonObject();

        // action 可选、默认 create：与 Claude Code 语义一致（省略 action 即创建列表），
        // 曾设为 required 且枚举缺 create，模型按习惯省略 action 时收到"未知 action: "错误
        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        action.addProperty("description", "操作类型（可省略，默认 create）：create/update 按 items 全量替换任务列表，mark 按 id 改一项状态");
        JsonArray actionEnum = new JsonArray();
        actionEnum.add("create");
        actionEnum.add("update");
        actionEnum.add("mark");
        action.add("enum", actionEnum);
        props.add("action", action);

        JsonObject items = new JsonObject();
        items.addProperty("type", "array");
        items.addProperty("description", "update 时的新任务列表（全量）：每项为 {content, status, priority, activeForm, id, note, evidenceReceiptIds}；"
                + "兼容旧的 {text, done} 和纯字符串项。仍然适用的项带上它的原 id，新项不要带 id");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject itemProps = new JsonObject();
        JsonObject content = new JsonObject();
        content.addProperty("type", "string");
        content.addProperty("description", "任务内容（旧字段 text 同义）");
        itemProps.add("content", content);
        JsonObject text = new JsonObject();
        text.addProperty("type", "string");
        text.addProperty("description", "任务内容（旧字段，与 content 同义）");
        itemProps.add("text", text);
        JsonObject status = new JsonObject();
        status.addProperty("type", "string");
        JsonArray statusEnum = new JsonArray();
        statusEnum.add("pending");
        statusEnum.add("in_progress");
        statusEnum.add("completed");
        status.add("enum", statusEnum);
        status.addProperty("description", "三态：待办 / 进行中（同一清单最多一个）/ 已完成。缺省按 done，都没有就是 pending");
        itemProps.add("status", status);
        JsonObject done = new JsonObject();
        done.addProperty("type", "boolean");
        done.addProperty("description", "旧字段：是否已完成（等价于 status=completed），默认 false");
        itemProps.add("done", done);
        JsonObject id = new JsonObject();
        id.addProperty("type", "string");
        id.addProperty("description", "保留仍然适用的项时带上它的原 id（取自清单渲染或 TodoRead）；新项不要带");
        itemProps.add("id", id);
        JsonObject priority = new JsonObject();
        priority.addProperty("type", "string");
        JsonArray priorityEnum = new JsonArray();
        priorityEnum.add("high");
        priorityEnum.add("medium");
        priorityEnum.add("low");
        priority.add("enum", priorityEnum);
        priority.addProperty("description", "优先级");
        itemProps.add("priority", priority);
        JsonObject activeForm = new JsonObject();
        activeForm.addProperty("type", "string");
        activeForm.addProperty("description", "进行中时的说法（例如「正在核对第 3 章」）");
        itemProps.add("activeForm", activeForm);
        JsonObject note = new JsonObject();
        note.addProperty("type", "string");
        note.addProperty("description", "备注");
        itemProps.add("note", note);
        JsonObject evidence = new JsonObject();
        evidence.addProperty("type", "array");
        evidence.addProperty("description", "支撑这一项的实际成功工具回执 ID（只能是当前任务修订里真实存在的，不能新造）");
        JsonObject evidenceItem = new JsonObject();
        evidenceItem.addProperty("type", "string");
        evidence.add("items", evidenceItem);
        itemProps.add("evidenceReceiptIds", evidence);
        item.add("properties", itemProps);
        items.add("items", item);
        props.add("items", items);

        JsonObject itemId = new JsonObject();
        itemId.addProperty("type", "string");
        itemId.addProperty("description", "mark 时要改的那一项的 id");
        props.add("id", itemId);

        JsonObject index = new JsonObject();
        index.addProperty("type", "integer");
        index.addProperty("description", "mark 时的任务下标（从 0 开始）。已弃用：清单重排后会错项，请改用 id");
        props.add("index", index);

        JsonObject updateReason = new JsonObject();
        updateReason.addProperty("type", "string");
        updateReason.addProperty("description", "这次为什么改清单（例如「用户补充后重规划：保留 1、2，新增 4」）");
        props.add("updateReason", updateReason);

        JsonObject expectedTaskId = new JsonObject();
        expectedTaskId.addProperty("type", "string");
        expectedTaskId.addProperty("description", "修订 fence（可选）：提交时以为的任务 ID；和当前不一致则整条拒绝");
        props.add("expectedTaskId", expectedTaskId);
        JsonObject expectedRevision = new JsonObject();
        expectedRevision.addProperty("type", "integer");
        expectedRevision.addProperty("description", "修订 fence（可选）：提交时以为的任务修订；用户补充之后修订会变，旧值被拒绝");
        props.add("expectedRevision", expectedRevision);
        JsonObject expectedListVersion = new JsonObject();
        expectedListVersion.addProperty("type", "integer");
        expectedListVersion.addProperty("description", "版本 fence（可选）：提交时以为的清单版本（TodoRead 给出）；被别的写入改过则拒绝");
        props.add("expectedListVersion", expectedListVersion);

        schema.add("properties", props);
        // action 非必填：省略时默认 create
        return schema;
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (args == null) args = new JsonObject();
        String action = text(args, "action");
        Change change = new Change();
        change.updateReason = optionalText(args, "updateReason");
        change.expectedTaskId = optionalText(args, "expectedTaskId");
        change.expectedRevision = optionalLong(args, "expectedRevision");
        change.expectedListVersion = optionalLong(args, "expectedListVersion");
        if (NOT_A_NUMBER.equals(change.expectedRevision)) return ToolResult.errorWithoutSideEffects("expectedRevision 必须是整数（任务修订）");
        if (NOT_A_NUMBER.equals(change.expectedListVersion)) return ToolResult.errorWithoutSideEffects("expectedListVersion 必须是整数（清单版本）");

        if ("mark".equals(action)) {
            change.full = false;
            change.markId = optionalText(args, "id");
            if (change.markId == null) {
                if (!args.has("index")) return ToolResult.errorWithoutSideEffects("mark 需要 id（下标 index 已弃用）");
                try { change.markIndex = args.get("index").getAsInt(); }
                catch (RuntimeException notNumber) { return ToolResult.errorWithoutSideEffects("index 必须是整数"); }
            }
            change.markStatus = optionalText(args, "status");
        } else if (action.isEmpty() || action.equals("create") || action.equals("update")) {
            JsonArray arr = args.has("items") && args.get("items").isJsonArray() ? args.getAsJsonArray("items") : new JsonArray();
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                ItemSpec spec = new ItemSpec();
                if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                    // 容错：模型可能把 items 传成字符串数组（schema 修复前的历史行为）
                    spec.content = el.getAsString();
                } else if (el.isJsonObject()) {
                    JsonObject o = el.getAsJsonObject();
                    spec.content = optionalText(o, "content") != null ? optionalText(o, "content") : optionalText(o, "text");
                    spec.id = optionalText(o, "id");
                    spec.status = optionalText(o, "status");
                    if (o.has("done") && o.get("done").isJsonPrimitive() && o.get("done").getAsJsonPrimitive().isBoolean()) {
                        spec.doneGiven = true;
                        spec.done = o.get("done").getAsBoolean();
                    }
                    spec.priority = optionalText(o, "priority");
                    spec.activeForm = optionalText(o, "activeForm");
                    spec.note = optionalText(o, "note");
                    if (o.has("evidenceReceiptIds") && o.get("evidenceReceiptIds").isJsonArray()) {
                        spec.evidenceReceiptIds = new java.util.ArrayList<String>();
                        for (JsonElement receipt : o.getAsJsonArray("evidenceReceiptIds"))
                            if (receipt.isJsonPrimitive()) spec.evidenceReceiptIds.add(receipt.getAsString());
                    }
                } else {
                    return ToolResult.errorWithoutSideEffects("清单项格式不对（第 " + (i + 1) + " 项）：每项是对象 {content, status, …}，或字符串");
                }
                change.items.add(spec);
            }
        } else {
            return ToolResult.errorWithoutSideEffects("未知 action: " + action + "（应为 create、update 或 mark）");
        }

        WriteResult result = list.write(change);
        if (!result.ok) return ToolResult.errorWithoutSideEffects(result.message);

        JsonObject structured = new JsonObject();
        structured.addProperty("ok", true);
        structured.addProperty("changed", result.changed);
        structured.addProperty("listVersion", result.listVersion);
        structured.addProperty("reconciliationState", list.reconciliationState());
        JsonArray changeSet = new JsonArray();
        for (String entry : result.changeSet) changeSet.add(entry);
        structured.add("changeSet", changeSet);
        JsonObject envelope = new JsonObject();
        envelope.add("todo_update", structured);
        return ToolResult.success("任务清单:\n" + list.render() + envelope + "\n");
    }

    private static String text(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive()) return "";
        try { return o.get(key).getAsString(); } catch (RuntimeException notText) { return ""; }
    }

    private static String optionalText(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull() || !o.get(key).isJsonPrimitive()) return null;
        try {
            String value = o.get(key).getAsString();
            return value.trim().isEmpty() ? null : value;
        } catch (RuntimeException notText) { return null; }
    }

    /** 缺省 = null；不是整数 = {@link #NOT_A_NUMBER}（调用方报错，不拿它去比对） */
    private static final Long NOT_A_NUMBER = Long.MIN_VALUE;

    private static Long optionalLong(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull() || !o.get(key).isJsonPrimitive()) return null;
        try { return o.get(key).getAsLong(); } catch (RuntimeException notNumber) { return NOT_A_NUMBER; }
    }
}
