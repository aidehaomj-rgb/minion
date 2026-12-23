package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 可复用流程（内网浏览器方案 BR16，2026-12-16）：在一个站点上「怎么走」的一串步骤，存成
 * {@code <程序目录>/.minion/browser/flows/<id>.json}（全局、跨项目，读写和校验在 {@link BrowserFlowStore}）。
 *
 * <p>每一步就是一次浏览器工具调用的参数（{@code tool} / {@code action} / 其余参数），字符串里可以写 {@code ${变量}}：
 * 输入参数（{@link #inputs}）、前面带 {@code name} 的步骤的结果（{@code ${snap.pageVersion}}）、关联站点的档案
 * （{@code ${site.entryUrl}}、{@code ${site.paths.我的待办}}）、这一轮的输出目录 {@code ${out}}。执行在 {@link BrowserFlowRunner}。</p>
 *
 * <p>这一份是纯数据 + 校验（{@link #problems}）+ 规范化（{@link #normalized}），不碰文件、不碰浏览器。字段都是公开的，由 Gson 直接读写。</p>
 */
public final class BrowserFlow {
    static final int MAX_NAME = 80, MAX_NOTES = 2000, MAX_STEPS = 60, MAX_INPUTS = 20, MAX_INPUT_NAME = 40, MAX_INPUT_DESC = 200,
            MAX_OUTPUTS = 20, MAX_STEP_NAME = 40;
    /** 变量名的样子：字母或下划线开头（输入参数的名字、步骤的 name） */
    static final Pattern VAR = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,39}");
    /** 一个变量路径：名字.名字.名字（后面的各段允许连字符，档案里 paths 的键可能有中文，所以路径里的中文也认） */
    static final Pattern PATH = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[^{}.\\s]+)*");
    static final Pattern TEMPLATE = Pattern.compile("\\$\\{([^{}]*)\\}");
    static final Set<String> TOOLS = new LinkedHashSet<String>(java.util.Arrays.asList("Browser", "BrowserAction", "BrowserScreenshot", "BrowserDebug"));
    /** 这几个留给模型在对话里做，流程里不写 */
    private static final Set<String> NOT_IN_A_FLOW = new LinkedHashSet<String>(java.util.Arrays.asList("manual_takeover", "resume", "batch"));

    public String id = "", name = "", site = "", notes = "", updatedAt = "";
    /** 跑之前要给的参数；每个是一段文字 */
    public List<Input> inputs = new ArrayList<Input>();
    /** 每一步是一次工具调用的参数对象：{@code tool}（不带时：open / refresh / back 算 Browser，其余算 BrowserAction）、{@code action}、其余参数、可选的 {@code name} */
    public JsonArray steps = new JsonArray();
    /** 跑完交出来的东西：名字 → 一段可以带 ${变量} 的文字（多半是 ${out}/xxx.csv） */
    public Map<String, String> outputs = new LinkedHashMap<String, String>();

    public static final class Input {
        public String name = "", description = "";
        public boolean required = true;
    }

    /** 校验这份流程：返回问题清单（给模型 / 用户看的一句话一条），空 = 没问题。判的是去掉首尾空白之后的样子 */
    public static List<String> problems(BrowserFlow flow) {
        List<String> out = new ArrayList<String>();
        if (flow == null) { out.add("流程是空的"); return out; }
        BrowserFlow f = trimmed(flow);
        if (!BrowserJsonStore.ID.matcher(f.id).matches()) out.add("id 只能是小写字母、数字、下划线、连字符，开头是字母或数字，最长 40 个字符（现在是「" + f.id + "」）");
        if (f.name.isEmpty()) out.add("name 不能为空");
        else if (f.name.length() > MAX_NAME) out.add("name 最长 " + MAX_NAME + " 个字符");
        if (!f.site.isEmpty() && !BrowserJsonStore.ID.matcher(f.site).matches()) out.add("site「" + brief(f.site) + "」不是合法的站点档案 id");
        if (f.notes.length() > MAX_NOTES) out.add("notes 最长 " + MAX_NOTES + " 个字符（现在 " + f.notes.length() + "）");
        Set<String> inputNames = new LinkedHashSet<String>();
        if (f.inputs.size() > MAX_INPUTS) out.add("inputs 最多 " + MAX_INPUTS + " 个");
        for (int i = 0; i < f.inputs.size(); i++) {
            Input in = f.inputs.get(i);
            String where = "inputs 第 " + (i + 1) + " 项";
            if (in.name.isEmpty()) out.add(where + "没有 name");
            else if (!VAR.matcher(in.name).matches()) out.add(where + "的 name「" + brief(in.name) + "」要是字母 / 下划线开头，只用字母、数字、下划线，最长 40 个字符");
            else if (!inputNames.add(in.name)) out.add(where + "的 name「" + in.name + "」和前面的重复");
            if (in.description.length() > MAX_INPUT_DESC) out.add(where + "的 description 最长 " + MAX_INPUT_DESC + " 个字符");
        }
        if (f.steps.size() == 0) out.add("steps 至少要有一步");
        if (f.steps.size() > MAX_STEPS) out.add("steps 最多 " + MAX_STEPS + " 步");
        // 能当变量根的名字：输入参数、保留的 site / out、前面带 name 的步骤
        Set<String> roots = new LinkedHashSet<String>(inputNames);
        roots.add("out");
        roots.add("step");
        if (!f.site.isEmpty()) roots.add("site");
        Set<String> stepNames = new LinkedHashSet<String>();
        Set<String> stepIds = new LinkedHashSet<String>();
        for (int i = 0; i < f.steps.size(); i++) {
            String where = "steps 第 " + (i + 1) + " 步";
            JsonElement e = f.steps.get(i);
            if (!e.isJsonObject()) { out.add(where + "要是对象（一次工具调用的参数）"); continue; }
            JsonObject step = e.getAsJsonObject();
            // tool / action / name 是字面量（不替换）：类型不对就只报这一条，这一步不再往下判
            boolean literal = true;
            for (String key : new String[]{"tool", "action", "name"})
                if (step.has(key) && !step.get(key).isJsonNull() && !isString(step.get(key))) {
                    out.add(where + "的 " + key + " 要是字符串");
                    literal = false;
                }
            if (!literal) continue;
            String tool = text(step, "tool"), action = text(step, "action");
            if (!step.has("tool") && isNavigation(action)) tool = "Browser";
            if (step.has("id") && !step.get("id").isJsonNull()) {
                if (!isString(step.get("id")) || !step.get("id").getAsString().matches("[A-Za-z_][A-Za-z0-9_-]{0,39}")
                        || !step.get("id").getAsString().trim().equals(step.get("id").getAsString())) {
                    out.add(where + "的 id 要是字母 / 下划线开头的字符串（字母数字下划线，最长 40 字符，首尾无空格）");
                } else if (!stepIds.add(step.get("id").getAsString())) out.add(where + "的 id「" + step.get("id").getAsString() + "」和前面步骤的 id 重复了");
            }
            if (step.has("onError") && !step.get("onError").isJsonNull()) {
                if (!isString(step.get("onError")) || !("stop".equals(step.get("onError").getAsString()) || "continue_readonly".equals(step.get("onError").getAsString())))
                    out.add(where + "的 onError 只能是 stop（默认停止）或 continue_readonly（失败后只继续只读步）");
            }
            if (step.has("expect") && !step.get("expect").isJsonNull()) {
                try { com.minion.core.p2.BatchExpectation.validate(step.get("expect")); }
                catch (com.minion.core.p2.BatchStepException badExpect) { out.add(where + "的 expect 不合法：" + badExpect.getMessage()); }
            }
            if (step.has("tool") && !TOOLS.contains(tool)) out.add(where + "的 tool「" + brief(tool) + "」不认识（可以是 " + String.join(" / ", TOOLS) + "）");
            if ("Browser".equals(tool)) {
                if (!isNavigation(action)) out.add(where + "：Browser 这一步的 action 只能是 open / refresh / back");
                if ("open".equals(action) && text(step, "url").isEmpty()) out.add(where + "的 open 要带 url");
            } else if ("BrowserDebug".equals(tool)) {
                if (!java.util.Arrays.asList("network", "console", "page").contains(action)) out.add(where + "：BrowserDebug 这一步的 action 只能是 network / console / page");
            } else if ("BrowserScreenshot".equals(tool)) {
                if (text(step, "path").isEmpty()) out.add(where + "的截图要带 path");
            } else if (tool.isEmpty() || "BrowserAction".equals(tool)) {
                if (action.isEmpty()) out.add(where + "没有 action");
                else if (!action.matches("[a-z][a-z0-9_]{0,39}")) out.add(where + "的 action「" + brief(action) + "」写法不对（小写字母、数字、下划线）");
                else if (action.startsWith("flow_") || action.startsWith("site_") || NOT_IN_A_FLOW.contains(action))
                    out.add(where + "的 action「" + action + "」不能写进流程（流程里只放页面上的动作；站点档案、流程本身、人工接管留给对话里做）");
                // click 的两条路（选择器 / ref）都要版本和回执选择器——动作那一头是硬性要求，存之前就说清，不要等跑起来才在那一步失败
                else if ("click".equals(action)) {
                    if (text(step, "expectedVersion").isEmpty())
                        out.add(where + "的 click 要带 expectedVersion（取前面带 name 的 ax_snapshot：ref 动作用 ${名字.snapshotVersion}，选择器动作用 ${名字.pageVersion}）");
                    if (text(step, "receiptSelector").isEmpty()) out.add(where + "的 click 要带 receiptSelector（动作之后在哪个元素上核对回执）");
                    // ref 动作核对的是快照版本：写成 pageVersion 跑的时候会被「页面快照已改变」拒绝，存之前就提醒
                    if (!text(step, "ref").isEmpty() && text(step, "expectedVersion").matches("\\$\\{[A-Za-z_][A-Za-z0-9_]*\\.pageVersion}"))
                        out.add(where + "：ref 动作的 expectedVersion 要用那份快照的 ${名字.snapshotVersion}（ax_snapshot 给的快照版本），不是 ${名字.pageVersion}");
                }
            }
            String stepName = text(step, "name");
            if (!stepName.isEmpty()) {
                if (!VAR.matcher(stepName).matches()) out.add(where + "的 name「" + brief(stepName) + "」要是字母 / 下划线开头，只用字母、数字、下划线，最长 40 个字符");
                else if (inputNames.contains(stepName) || "site".equals(stepName) || "out".equals(stepName) || "step".equals(stepName)) out.add(where + "的 name「" + stepName + "」和输入参数 / 保留的名字重了");
                else if (!stepNames.add(stepName)) out.add(where + "的 name「" + stepName + "」和前面的步骤重了");
            }
            JsonObject rest = step.deepCopy();
            for (String key : new String[]{"tool", "action", "name", "id", "expect", "onError"}) rest.remove(key);
            out.addAll(templateProblems(rest, roots, where));
            if (!stepName.isEmpty() && VAR.matcher(stepName).matches()) roots.add(stepName);
        }
        if (f.outputs.size() > MAX_OUTPUTS) out.add("outputs 最多 " + MAX_OUTPUTS + " 项");
        int i = 0;
        for (Map.Entry<String, String> e : f.outputs.entrySet()) {
            i++;
            String where = "outputs 第 " + i + " 项";
            if (e.getKey().isEmpty()) out.add(where + "没有名字");
            else if (e.getKey().length() > MAX_STEP_NAME) out.add(where + "的名字最长 " + MAX_STEP_NAME + " 个字符");
            if (e.getValue().isEmpty()) out.add(where + "的值是空的");
            else out.addAll(templateProblems(value(e.getValue()), roots, where));
        }
        return out;
    }

    /** 一个值里用到的 ${变量} 都写对了、根名字都有定义；字符串以外的值不看 */
    static List<String> templateProblems(JsonElement value, Set<String> roots, String where) {
        List<String> out = new ArrayList<String>();
        collect(value, roots, where, out);
        return out;
    }

    private static void collect(JsonElement value, Set<String> roots, String where, List<String> out) {
        if (value == null || value.isJsonNull() || value.isJsonPrimitive()) {
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                String text = value.getAsString();
                Matcher m = TEMPLATE.matcher(text);
                int end = 0;
                while (m.find()) {
                    end = m.end();
                    String path = m.group(1);
                    if (!PATH.matcher(path).matches()) out.add(where + "里的 ${" + brief(path) + "} 写法不对（${名字.名字}，名字之间用点）");
                    else if (!roots.contains(root(path))) out.add(where + "用到了没有定义的变量 " + root(path) + "（能用的：输入参数、前面带 name 的步骤、" + (roots.contains("site") ? "site、" : "") + "out）");
                }
                if (text.indexOf("${", end) >= 0) out.add(where + "里有没写完的 ${");
            }
            return;
        }
        if (value.isJsonArray()) {
            for (JsonElement e : value.getAsJsonArray()) collect(e, roots, where, out);
            return;
        }
        if (value.isJsonObject()) for (Map.Entry<String, JsonElement> e : value.getAsJsonObject().entrySet()) collect(e.getValue(), roots, where, out);
    }

    private static boolean isNavigation(String action) { return "open".equals(action) || "refresh".equals(action) || "back".equals(action); }

    static String root(String path) { int dot = path.indexOf('.'); return dot < 0 ? path : path.substring(0, dot); }

    /** 规范化（不改传入的那份）：各项去掉首尾空白、null 当成空的；有问题的流程只去空白就返回——调用方要先看 problems */
    public static BrowserFlow normalized(BrowserFlow flow) {
        if (flow == null) return null;
        BrowserFlow out = trimmed(flow);
        if (!problems(flow).isEmpty()) return out;
        for (int i = 0; i < out.steps.size(); i++) {
            if (!out.steps.get(i).isJsonObject()) continue;
            JsonObject step = out.steps.get(i).getAsJsonObject();
            if (!step.has("tool") && isNavigation(text(step, "action"))) step.addProperty("tool", "Browser");
        }
        return out;
    }

    /** 去掉各项首尾空白的拷贝（步骤里的参数值也去）；null 的表 / 字段当成空的 */
    private static BrowserFlow trimmed(BrowserFlow in) {
        BrowserFlow out = new BrowserFlow();
        out.id = cut(in.id); out.name = cut(in.name); out.site = cut(in.site); out.updatedAt = cut(in.updatedAt);
        out.notes = in.notes == null ? "" : in.notes;
        if (in.inputs != null) for (Input input : in.inputs) {
            if (input == null) continue;
            Input copy = new Input();
            copy.name = cut(input.name); copy.description = cut(input.description); copy.required = input.required;
            out.inputs.add(copy);
        }
        if (in.steps != null) for (JsonElement e : in.steps) {
            if (e != null && e.isJsonObject()) out.steps.add((JsonElement) trimmedValue(e));
            else if (e != null) out.steps.add(e);
        }
        if (in.outputs != null) for (Map.Entry<String, String> e : in.outputs.entrySet()) out.outputs.put(cut(e.getKey()), cut(e.getValue()));
        return out;
    }

    private static JsonElement trimmedValue(JsonElement e) {
        if (e == null || e.isJsonNull()) return e;
        if (e.isJsonPrimitive()) return e.getAsJsonPrimitive().isString() ? new JsonPrimitive(e.getAsString().trim()) : e;
        if (e.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement item : e.getAsJsonArray()) out.add(trimmedValue(item));
            return out;
        }
        JsonObject out = new JsonObject();
        for (Map.Entry<String, JsonElement> item : e.getAsJsonObject().entrySet()) out.add(item.getKey(), trimmedValue(item.getValue()));
        return out;
    }

    private static boolean isString(JsonElement v) { return v.isJsonPrimitive() && v.getAsJsonPrimitive().isString(); }

    private static String text(JsonObject o, String key) {
        JsonElement v = o.get(key);
        return v == null || v.isJsonNull() || !isString(v) ? "" : v.getAsString().trim();
    }

    private static JsonElement value(String text) { return new JsonPrimitive(text); }

    private static String cut(String s) { return s == null ? "" : s.trim(); }

    private static String brief(String s) { return s == null ? "" : s.length() <= 60 ? s : s.substring(0, 60) + "…"; }

    /** 给列表 / 确认卡用的一行：「OA请假记录导出（oa-leave-export）」 */
    public String title() { return (name == null ? "" : name) + "（" + id + "）"; }

    /** 一份只有 id 和名字的流程（测试和别处拼一份用的） */
    public static BrowserFlow of(String id, String name) {
        BrowserFlow f = new BrowserFlow();
        f.id = id; f.name = name;
        return f;
    }
}
