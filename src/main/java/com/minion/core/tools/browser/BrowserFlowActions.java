package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code BrowserAction} 的流程动作（内网浏览器方案 BR16，2026-12-16）：{@code flow_list} / {@code flow_get} / {@code flow_save} / {@code flow_run}。
 * 做成动作而不是另开一个工具：{@code ToolExecutionGuard} 把「等页面的时候不占全进程文件锁」的那几个工具名写死成五个，
 * 另开一个工具就得去改那个安全边界类；{@code BrowserAction} 本来就在里面。逻辑放在这一个类里，{@link BrowserActionTool} 只做转手。
 *
 * <p>和站点档案（BR15）同一个规矩：前三个动作不碰页面、不走 {@code withHandle}（那个会去连浏览器、甚至把它起来）；
 * {@code flow_save} 一律要 {@code userConfirmed=true} + 用户在确认卡上同意（方案：用户确认入库）——卡片上写清站点、几步、每一步做什么、要什么参数。</p>
 */
final class BrowserFlowActions {
    private BrowserFlowActions() { }

    private static final String NO_STORE = "没有流程目录：这个浏览器会话不是由插件建出来的，或者没挂流程目录";
    private static final List<String> FIELDS = Arrays.asList("id", "name", "site", "notes", "inputs", "steps", "outputs");

    static ToolResult list(BrowserActionTool tool) {
        BrowserFlowStore store = store(tool);
        if (store == null) return ToolResult.error(NO_STORE);
        JsonArray list = new JsonArray();
        for (BrowserFlow flow : store.list()) {
            JsonObject one = new JsonObject();
            one.addProperty("id", flow.id);
            one.addProperty("name", flow.name);
            if (!flow.site.isEmpty()) one.addProperty("site", flow.site);
            if (!flow.notes.isEmpty()) one.addProperty("notes", flow.notes);
            one.add("inputs", inputList(flow));
            one.add("steps", strings(stepActions(flow)));
            one.addProperty("updatedAt", flow.updatedAt);
            list.add(one);
        }
        JsonObject out = new JsonObject();
        out.addProperty("dir", store.dir() == null ? "" : store.dir().toString());
        out.add("flows", list);
        out.add("problems", strings(store.problems()));
        out.addProperty("hint", "完整的用 flow_get（flowId）；跑用 flow_run（flowId + inputs）");
        return ToolResult.success(out.toString());
    }

    static ToolResult get(BrowserActionTool tool, JsonObject a) {
        BrowserFlowStore store = store(tool);
        if (store == null) return ToolResult.error(NO_STORE);
        String id = text(a, "flowId");
        if (id.isEmpty()) return ToolResult.error("flow_get 需要 flowId（先 flow_list 看有哪些）");
        BrowserFlow flow = store.get(id);
        if (flow == null) return ToolResult.error("没有这个流程：" + id + "（flow_list 看有哪些）");
        return ToolResult.success(flowJson(flow, store).toString());
    }

    /** flow_save：新建 / 修改。flowId 指向已有的 = 修改（flow 里带了的字段整项替换、没带的保持原值） */
    static ToolResult save(BrowserActionTool tool, JsonObject a) {
        BrowserFlowStore store = store(tool);
        if (store == null) return ToolResult.error(NO_STORE);
        if (!a.has("flow") || !a.get("flow").isJsonObject())
            return ToolResult.error("flow_save 需要 flow（一份流程的 JSON 对象：id / name / site / inputs / steps / outputs / notes，可以只带要改的字段）");
        JsonObject patch = a.getAsJsonObject("flow");
        BrowserFlow merged;
        boolean created;
        List<String> changed = new ArrayList<String>(), ignored = new ArrayList<String>();
        try {
            String flowId = text(a, "flowId"), patchId = str(patch, "id");
            if (!flowId.isEmpty() && !patchId.isEmpty() && !flowId.equals(patchId))
                return ToolResult.error("flow_save：flow 里的 id（" + patchId + "）和 flowId（" + flowId + "）不一致；流程的 id 就是文件名，不能在这里改（要换显示的名字请带 flowId，只改 name）");
            String id = flowId.isEmpty() ? patchId : flowId;
            if (id.isEmpty()) return ToolResult.error("flow_save：流程要带 id（小写字母 / 数字 / 下划线 / 连字符，开头是字母或数字）");
            BrowserFlow old = store.get(id);
            created = old == null;
            merged = created ? BrowserFlow.of(id, "") : copy(old);
            for (Map.Entry<String, JsonElement> e : patch.entrySet()) {
                if (!FIELDS.contains(e.getKey())) { ignored.add(e.getKey()); continue; }
                if ("name".equals(e.getKey())) { merged.name = str(patch, "name"); changed.add("name"); }
                else if ("site".equals(e.getKey())) { merged.site = str(patch, "site"); changed.add("site"); }
                else if ("notes".equals(e.getKey())) { merged.notes = str(patch, "notes"); changed.add("notes"); }
                else if ("inputs".equals(e.getKey())) { merged.inputs = inputs(e.getValue()); changed.add("inputs"); }
                else if ("steps".equals(e.getKey())) { merged.steps = objects(e.getValue(), "flow 里的 steps"); changed.add("steps"); }
                else if ("outputs".equals(e.getKey())) { merged.outputs = strings(e.getValue(), "flow 里的 outputs"); changed.add("outputs"); }
            }
        } catch (IOException wrongShape) {
            return ToolResult.error("流程不合规，没有保存：\n- " + wrongShape.getMessage());
        }
        List<String> wrong = store.validate(merged);
        if (!wrong.isEmpty()) return ToolResult.error("流程不合规，没有保存：\n- " + String.join("\n- ", wrong));
        BrowserFlow clean = BrowserFlow.normalized(merged);   // 卡片上写的是存下去之后的样子
        String what = (created ? "新建流程「" : "修改流程「") + clean.title() + "」："
                + (clean.site.isEmpty() ? "不关联站点档案" : "站点 " + clean.site) + "；" + clean.steps.size() + " 步（" + String.join(" → ", stepActions(clean)) + "）"
                + "；参数 " + inputText(clean)
                + (clean.outputs.isEmpty() ? "" : "；输出 " + String.join("、", clean.outputs.keySet()))
                + (created ? "" : "；改的字段：" + String.join("、", changed)) + "。存在 " + store.fileOf(merged.id);
        if (!ToolArguments.bool(a, "userConfirmed", false))
            return ToolResult.error("流程没有保存：" + what + "。先向用户说明这个流程每一步做什么（尤其有业务后果的点击——跑的时候照旧每次都要用户在确认卡上点头），取得同意后带 userConfirmed=true 重新调用（会弹确认卡，由用户决定）");
        if (tool.gateOf() == null) return ToolResult.error("流程没有保存：" + what + "。这个会话没有用户确认通道");
        if (!tool.gateOf().check(BrowserDanger.card(what), new JsonObject()))
            return ToolResult.error("流程没有保存：" + what + "。用户没有确认，或者当前运行环境没有确认通道");
        try { store.save(merged); }
        catch (IOException failed) { return ToolResult.error("流程没有保存：" + what + "。" + failed.getMessage()); }
        JsonObject out = new JsonObject();
        out.addProperty("saved", true);
        out.addProperty("created", created);
        out.add("changed", strings(changed));
        out.add("ignored", strings(ignored));
        out.add("flow", flowJson(store.get(merged.id), store));
        out.addProperty("hint", "跑：flow_run，flowId=" + merged.id + "，inputs 里给全必填的参数");
        return ToolResult.success(out.toString());
    }

    /** flow_run：只能跑存进去的流程（存的时候用户在确认卡上同意过）；每一步调原来的工具，一步失败就停。执行在 {@link BrowserFlowRunner} */
    static ToolResult run(BrowserActionTool tool, BrowserSession session, JsonObject a) {
        BrowserFlowStore store = store(tool);
        if (store == null) return ToolResult.error(NO_STORE);
        String id = text(a, "flowId");
        if (id.isEmpty()) return ToolResult.error("flow_run 需要 flowId（先 flow_list 看有哪些；还没存的先 flow_save）");
        BrowserFlow flow = store.get(id);
        if (flow == null) return ToolResult.error("没有这个流程：" + id + "（flow_list 看有哪些）");
        com.google.gson.JsonElement inputs = null;
        if (a.has("inputs") && !a.get("inputs").isJsonNull()) inputs = a.get("inputs");
        // 发第一条命令之前先静态预检每一步（2026-12-25 对标优化 P2-1）：browser.macroPrecheckV2 开着才做，这一次带 precheckAll=false 可以关掉
        boolean precheck = tool.configOf().macroPrecheckV2 && ToolArguments.bool(a, "precheckAll", true);
        JsonObject report = new BrowserFlowRunner(tool, session.sites(), tool.workspaceOf()).precheck(precheck).run(flow, inputs);
        if ("completed".equals(text(report, "status"))) return ToolResult.success(report.toString());
        // 预检没过的那一步命令都没发：明确「未执行」
        return BrowserReliability.bool(report, "precheck") ? ToolResult.errorWithoutSideEffects(report.toString()) : ToolResult.error(report.toString());
    }

    private static BrowserFlowStore store(BrowserActionTool tool) {
        BrowserManager manager = tool.managerOf();
        return manager == null ? null : manager.flows();
    }

    private static JsonObject flowJson(BrowserFlow flow, BrowserFlowStore store) {
        JsonObject out = new JsonParser().parse(store.toJson(flow)).getAsJsonObject();
        java.nio.file.Path file = store.fileOf(flow.id);
        out.addProperty("file", file == null ? "" : file.toString());
        return out;
    }

    private static JsonArray inputList(BrowserFlow flow) {
        JsonArray out = new JsonArray();
        for (BrowserFlow.Input in : flow.inputs) {
            JsonObject one = new JsonObject();
            one.addProperty("name", in.name);
            one.addProperty("required", in.required);
            one.addProperty("description", in.description);
            out.add(one);
        }
        return out;
    }

    /** 每一步做了什么（动作名；截图那一步写 screenshot） */
    private static List<String> stepActions(BrowserFlow flow) {
        List<String> out = new ArrayList<String>();
        for (JsonElement e : flow.steps) {
            if (!e.isJsonObject()) continue;
            JsonObject step = e.getAsJsonObject();
            String action = text(step, "action");
            out.add(action.isEmpty() ? "screenshot" : action);
        }
        return out;
    }

    private static String inputText(BrowserFlow flow) {
        if (flow.inputs.isEmpty()) return "（没有）";
        StringBuilder sb = new StringBuilder();
        for (BrowserFlow.Input in : flow.inputs) {
            if (sb.length() > 0) sb.append("、");
            sb.append(in.name).append(in.required ? "（必填）" : "");
        }
        return sb.toString();
    }

    private static BrowserFlow copy(BrowserFlow in) {
        BrowserFlow out = BrowserFlow.of(in.id, in.name);
        out.site = in.site; out.notes = in.notes; out.updatedAt = in.updatedAt;
        out.inputs = new ArrayList<BrowserFlow.Input>(in.inputs);
        out.steps = in.steps == null ? new JsonArray() : in.steps.deepCopy();
        out.outputs = new LinkedHashMap<String, String>(in.outputs);
        return out;
    }

    /** inputs：数组，每项是一个对象（name / required / description） */
    private static List<BrowserFlow.Input> inputs(JsonElement value) throws IOException {
        if (value.isJsonNull()) return new ArrayList<BrowserFlow.Input>();
        if (!value.isJsonArray()) throw new IOException("flow 里的 inputs 要是数组");
        List<BrowserFlow.Input> out = new ArrayList<BrowserFlow.Input>();
        for (JsonElement e : value.getAsJsonArray()) {
            if (!e.isJsonObject()) throw new IOException("flow 里的 inputs 每一项要是对象（name / required / description）");
            JsonObject o = e.getAsJsonObject();
            BrowserFlow.Input in = new BrowserFlow.Input();
            in.name = str(o, "name");
            in.description = str(o, "description");
            if (o.has("required") && !o.get("required").isJsonNull()) {
                if (!o.get("required").isJsonPrimitive() || !o.get("required").getAsJsonPrimitive().isBoolean()) throw new IOException("flow 里 inputs 的 required 要是 true / false");
                in.required = o.get("required").getAsBoolean();
            }
            out.add(in);
        }
        return out;
    }

    /** steps：数组，每一项是对象（一次工具调用的参数） */
    private static JsonArray objects(JsonElement value, String field) throws IOException {
        if (value.isJsonNull()) return new JsonArray();
        if (!value.isJsonArray()) throw new IOException(field + " 要是数组");
        JsonArray out = new JsonArray();
        for (JsonElement e : value.getAsJsonArray()) {
            if (!e.isJsonObject()) throw new IOException(field + " 每一项要是对象（一次工具调用的参数）");
            out.add(e);
        }
        return out;
    }

    private static Map<String, String> strings(JsonElement value, String field) throws IOException {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (value.isJsonNull()) return out;
        if (!value.isJsonObject()) throw new IOException(field + " 要是对象");
        for (Map.Entry<String, JsonElement> e : value.getAsJsonObject().entrySet()) {
            if (!isString(e.getValue())) throw new IOException(field + " 的值要是字符串");
            out.put(e.getKey(), e.getValue().getAsString());
        }
        return out;
    }

    private static JsonArray strings(List<String> items) {
        JsonArray out = new JsonArray();
        for (String item : items) out.add(new JsonPrimitive(item));
        return out;
    }

    private static boolean isString(JsonElement v) { return v.isJsonPrimitive() && v.getAsJsonPrimitive().isString(); }

    private static String str(JsonObject o, String key) throws IOException {
        JsonElement v = o.get(key);
        if (v == null || v.isJsonNull()) return "";
        if (!isString(v)) throw new IOException("flow 里的 " + key + " 要是字符串");
        return v.getAsString();
    }

    private static String text(JsonObject o, String key) {
        JsonElement v = o.get(key);
        return v == null || v.isJsonNull() || !v.isJsonPrimitive() ? "" : v.getAsString().trim();
    }
}
