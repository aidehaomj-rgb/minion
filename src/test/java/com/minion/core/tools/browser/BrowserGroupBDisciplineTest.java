package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentDefinitions;
import com.minion.core.skills.BuiltinSkills;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P1-1：操作纪律（action=help topic=discipline、内置技能 browser-automation、browser 子 Agent 的提示词）、
 * Schema 里补上的闭环参数、常驻描述里的「没有确认通道时哪些动作做不了」。全部是纯文本 / 静态检查，不连浏览器。
 */
public class BrowserGroupBDisciplineTest {
    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        assertTrue("应当成功: " + r.output, r.ok);
        return new JsonParser().parseString(r.output).getAsJsonObject();
    }

    private static Skill skill(List<Skill> all, String name) {
        for (Skill s : all) if (name.equals(s.name)) return s;
        fail("缺少内置技能: " + name);
        return null;
    }

    @Test public void helpHasADisciplineTopicThatIsReadOnlyAndPureStatic() {
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        JsonObject args = json("action", "help", "topic", "discipline");
        assertTrue("只读", tool.isReadOnly(args));
        assertFalse("不是高危", tool.isHighRisk(args));
        assertTrue(tool.validateInput(args).ok);
        ToolResult out = tool.execute(args);
        JsonObject o = parse(out);
        assertEquals("discipline", o.get("topic").getAsString());
        assertEquals(BrowserActionTool.DISCIPLINE_HELP, o.get("help").getAsString());
        assertTrue("help 不带图", out.images == null);
        assertEquals("discipline", parse(tool.execute(json("action", "help", "topic", "  DISCIPLINE "))).get("topic").getAsString());
        // 主题目录和 Schema 的枚举同步带着它；省略 topic 的 all 里也有
        assertEquals(BrowserActionTool.HELP_TOPICS.get(2), "discipline");
        JsonArray topics = o.getAsJsonArray("topics");
        JsonObject topic = tool.schema().getAsJsonObject("properties").getAsJsonObject("topic");
        JsonArray schemaTopics = topic.getAsJsonArray("enum");
        assertEquals(BrowserActionTool.HELP_TOPICS.size(), topics.size());
        assertEquals(BrowserActionTool.HELP_TOPICS.size(), schemaTopics.size());
        for (int i = 0; i < topics.size(); i++) {
            assertEquals(BrowserActionTool.HELP_TOPICS.get(i), topics.get(i).getAsString());
            assertEquals(BrowserActionTool.HELP_TOPICS.get(i), schemaTopics.get(i).getAsString());
        }
        assertTrue("省略 topic 的 all 里带着它", parse(tool.execute(json("action", "help"))).get("help").getAsString().contains(BrowserActionTool.DISCIPLINE_HELP));
        assertEquals(BrowserActionTool.DISCIPLINE_HELP, BrowserActionTool.helpText("discipline"));
        String overview = tool.execute(json("action", "help", "topic", "overview")).output;
        assertTrue(overview, overview.contains("discipline（操作纪律）") && overview.contains("ax_find/ax_subtree"));
    }

    /** 报告第 3.2.3 节的纪律：专属标签、快照是事实源、定位唯一、短超时、不原样重放、一个观察周期一个状态变更、canvas 才用坐标、登录由人 */
    @Test public void theDisciplineTextCoversEveryRule() {
        String text = BrowserActionTool.DISCIPLINE_HELP;
        for (String rule : new String[]{"专属标签", "不要 switch_tab 到别的对话正在用的页签", "登录态共享同一个浏览器 profile",
                "快照是唯一事实源", "ax_snapshot", "ax_find", "ax_subtree", "truncated=true", "BrowserEval",
                "定位必须唯一", "matches>1", "expectedVersion", "绝不默认点第一个", "nth-child",
                "短超时预算", "timeoutMs=15000~45000", "wait_text", "network_idle", "timeouts",
                "不原样重放", "stale_page", "stale_ax_snapshot", "禁止把刚才的 selector / ref 原封不动再发一遍", "reobserve=true",
                "一个观察周期一个状态变更", "canvas", "observationId", "xy_click", "坐标动作照常过危险动作确认",
                "登录与人工接管", "ensure_login", "不碰密码框和验证码"})
            assertTrue("纪律缺了 " + rule + "：" + text, text.contains(rule));
        int lines = text.split("\n").length;
        assertEquals("八条", 9, lines);
        for (int i = 1; i <= 8; i++) assertTrue(text, text.contains("\n" + i + ". "));
    }

    /** 代码一直在读、Schema 里却没声明的三个闭环参数现在声明了；新增的 appendNote / quickNote / precheckAll 也在 */
    @Test public void schemaDeclaresTheParametersTheCodeReads() {
        JsonObject props = new BrowserActionTool((BrowserSession) null).schema().getAsJsonObject("properties");
        assertEquals("boolean", props.getAsJsonObject("reobserve").get("type").getAsString());
        assertEquals("string", props.getAsJsonObject("expectTargetId").get("type").getAsString());
        assertEquals("integer", props.getAsJsonObject("expectedObservationEpoch").get("type").getAsString());
        assertTrue(props.getAsJsonObject("reobserve").get("description").getAsString().contains("重观察"));
        assertEquals("string", props.getAsJsonObject("appendNote").get("type").getAsString());
        assertEquals("boolean", props.getAsJsonObject("quickNote").get("type").getAsString());
        assertEquals("boolean", props.getAsJsonObject("precheckAll").get("type").getAsString());
        assertTrue("quickNote 的规则写在 Schema 里", props.getAsJsonObject("quickNote").get("description").getAsString().contains("只追加备注时免确认"));
        // 这几个参数出现数组 / 对象时和别的关键参数一样 fail-closed
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        for (String key : new String[]{"reobserve", "expectTargetId", "expectedObservationEpoch", "appendNote", "quickNote", "precheckAll"}) {
            JsonObject array = json("action", "help");
            JsonArray one = new JsonArray(); one.add("x"); array.add(key, one);
            assertFalse(key, tool.validateInput(array).ok);
            assertFalse(key, tool.execute(array).ok);
            assertTrue(key, tool.execute(array).noSideEffect);
        }
    }

    /** 常驻描述 ≤350 字符；写明没有确认通道时 upload 和要确认的 site_save 做不了；指向技能和 help（带 discipline 主题） */
    @Test public void theDescriptionSaysWhatCannotBeDoneWithoutAConfirmChannelAndWhereToReadMore() {
        String description = new BrowserActionTool((BrowserSession) null).description();
        assertTrue("长度 " + description.length(), description.length() <= 350);
        assertTrue(description, description.contains("无确认通道") && description.contains("upload") && description.contains("site_save"));
        assertTrue(description, description.contains("topic=\"discipline|form|wait|export|site|flow|visual\""));
        assertTrue(description, description.contains("browser-automation") && description.contains("BrowserAction(action=\"help\""));
        // 点名的动作都是真有的：看 / 读的那一串都在只读清单里，总览里不再有不是动作的 ax_click
        String overview = BrowserActionTool.HELP_OVERVIEW;
        assertFalse(overview, overview.contains("ax_click"));
        int from = overview.indexOf("看/读（"), to = overview.indexOf("）；", from);
        assertTrue(from > 0 && to > from);
        for (String name : overview.substring(from + "看/读（".length(), to).split("/")) {
            if (name.endsWith("*")) continue;
            assertTrue("看 / 读里列的 " + name + " 得是只读动作", BrowserActionTool.readOnlyAction(name));
        }
    }

    /** 内置技能：默认（disciplinePrompt 出厂 true）带纪律；开关关着时是 2.4.40 的原文；别的技能不受影响 */
    @Test public void theBrowserSkillCarriesTheDisciplineByDefaultAndKeepsTheOldTextWhenSwitchedOff() {
        boolean before = BuiltinSkills.disciplinePrompt, fastBefore = BuiltinSkills.fastLocatorTimeout;
        try {
            BuiltinSkills.disciplinePrompt = true;
            BuiltinSkills.fastLocatorTimeout = true;
            Skill v2 = skill(BuiltinSkills.all(), "browser-automation");
            Skill legacy = skill(BuiltinSkills.all(false), "browser-automation");
            assertTrue(v2.instructions, v2.instructions.endsWith("纪律：" + BrowserActionTool.disciplineHelp(true)));
            assertFalse(legacy.instructions, legacy.instructions.contains("纪律：") || legacy.instructions.contains("浏览器操作纪律"));
            assertTrue(legacy.instructions, legacy.instructions.contains("读动作不排队"));
            assertFalse(v2.instructions, v2.instructions.contains("读动作不排队"));
            // 原文只改了并发那一句和 help 主题清单，其余每一行都原样在
            for (String line : legacy.instructions.split("\n")) {
                if (line.startsWith("并发：") || line.startsWith("渐进披露：")) continue;
                assertTrue(line, v2.instructions.contains(line));
            }
            assertTrue(v2.instructions, v2.instructions.contains("policy/login/lock/discipline；省略或 all 返回全部说明"));
            assertEquals(v2.name, legacy.name);
            assertEquals(v2.description, legacy.description);
            List<Skill> on = BuiltinSkills.all(), off = BuiltinSkills.all(false);
            assertEquals(on.size(), off.size());
            for (int i = 0; i < on.size(); i++) {
                if ("browser-automation".equals(on.get(i).name)) continue;
                assertEquals(on.get(i).name, off.get(i).name);
                assertEquals(on.get(i).description, off.get(i).description);
                assertEquals(on.get(i).instructions, off.get(i).instructions);
            }
            BuiltinSkills.disciplinePrompt = false;
            assertEquals("all() 读的是开关", legacy.instructions, skill(BuiltinSkills.all(), "browser-automation").instructions);
        } finally { BuiltinSkills.disciplinePrompt = before; BuiltinSkills.fastLocatorTimeout = fastBefore; }
    }

    /** browser 子 Agent 的提示词：默认带纪律、没有确认通道时做不了什么、用 quickNote 当场记走法；开关关着时是 2.4.40 的原文 */
    @Test public void theBrowserChildPromptCarriesTheDisciplineByDefaultAndKeepsTheOldTextWhenSwitchedOff() {
        boolean before = BuiltinSkills.disciplinePrompt, fastBefore = BuiltinSkills.fastLocatorTimeout;
        try {
            BuiltinSkills.disciplinePrompt = true;
            BuiltinSkills.fastLocatorTimeout = true;
            String v2 = AgentDefinitions.browser().systemPrompt, legacy = AgentDefinitions.browser(false).systemPrompt;
            assertTrue(v2, v2.contains("操作纪律（每一条都要遵守）：\n" + BrowserActionTool.disciplineHelp(true)));
            // 2.4.46：确认会冒泡到用户界面，新的合同是等用户决定、不重复执行、拒绝后不换路径重试
            for (String rule : new String[]{"确认请求已冒泡", "等待用户决定", "不要让主 Agent 重复执行", "no-side-effect", "禁止换路径重试", "reobserve=true", "禁止复制旧 ref"})
                assertTrue(rule, v2.contains(rule));
            assertFalse(v2, v2.contains("需要的话写在 next 里请主 Agent 去做"));
            assertTrue(v2, v2.contains("site_save（siteId + appendNote，quickNote=true）") && v2.contains("不要写密码、token 或业务敏感数据"));
            for (String old : new String[]{"浏览器操作纪律", "没有确认通道", "quickNote"})
                assertFalse(old, legacy.contains(old));
            // 原文的每一句都还在（新加的三段只往里接，不改旧句子）
            for (String sentence : legacy.split("[。\n]"))
                if (!sentence.trim().isEmpty()) assertTrue(sentence, v2.contains(sentence));
            assertEquals(AgentDefinitions.BROWSER_TYPE, AgentDefinitions.browser(false).name);
            assertEquals(AgentDefinitions.BROWSER_TOOLS, AgentDefinitions.browser(false).tools);
            assertTrue("有上限意识", v2.length() <= 16 * 1024);
            BuiltinSkills.disciplinePrompt = false;
            assertEquals("browser() 读的是开关", legacy, AgentDefinitions.browser().systemPrompt);
        } finally { BuiltinSkills.disciplinePrompt = before; BuiltinSkills.fastLocatorTimeout = fastBefore; }
    }

    /** 纪律里那句短超时跟着 browser.fastLocatorTimeout 说实话：开着 3000 毫秒，关着 10000 毫秒 */
    @Test public void theShortTimeoutSentenceTellsTheTruthAboutTheFastLocatorSwitch() {
        String fast = BrowserActionTool.disciplineHelp(true), slow = BrowserActionTool.disciplineHelp(false);
        assertTrue(fast, fast.contains("3000 毫秒") && !fast.contains("10000 毫秒"));
        assertTrue(slow, slow.contains("10000 毫秒") && !slow.contains("3000 毫秒"));
        boolean before = BuiltinSkills.fastLocatorTimeout;
        try {
            BuiltinSkills.fastLocatorTimeout = false;
            assertTrue(AgentDefinitions.browser(true).systemPrompt.contains("10000 毫秒"));
            assertTrue(skill(BuiltinSkills.all(true), "browser-automation").instructions.contains("10000 毫秒"));
        } finally { BuiltinSkills.fastLocatorTimeout = before; }
        BuiltinSkills.fastLocatorTimeout = true;
        try { assertTrue("出厂：3000 毫秒", AgentDefinitions.browser(true).systemPrompt.contains("3000 毫秒")); }
        finally { BuiltinSkills.fastLocatorTimeout = before; }
    }
}
