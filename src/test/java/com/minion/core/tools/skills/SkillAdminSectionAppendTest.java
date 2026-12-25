package com.minion.core.tools.skills;

import com.google.gson.JsonObject;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillManager;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P2-2：SkillAdmin 的 update 带 section 时按小节追加——frontmatter 和别的小节一个字节不动，
 * 照旧先备份到 history、可以 rollback。开关 browser.skillAdminAppendEnabled。全部在测试自己的临时目录里。
 */
public class SkillAdminSectionAppendTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 带高级字段的 frontmatter（更新时这些要逐字保留） */
    private static final String FRONT =
            "---\nname: report-check\ndescription: 报告复核\nversion: 3\nallowed-tools:\n  - Read\n  - Document\nwhen_to_use: 写完报告之后\n---\n\n";
    /** 三个小节的正文 */
    private static final String BODY = "# 报告复核\n\n## 准备\n先列大纲。\n\n## 步骤\n1. 读原文\n2. 核对数字\n\n## 交付\n- 报告.md\n";

    private Path work, skills, file;
    private SkillAdminTool tool;
    /** 这个开关是静态副本（BrowserConfig 同步过来的）：用例里按出厂值 true 跑，跑完改回原样 */
    private boolean appendBefore;

    @Before public void setUp() throws Exception {
        appendBefore = SkillAdminTool.appendEnabled;
        SkillAdminTool.appendEnabled = true;
        work = tmp.newFolder("work").toPath();
        skills = tmp.newFolder("skills").toPath();
        file = skills.resolve("report-check").resolve("SKILL.md");
        tool = new SkillAdminTool(skills.toString(), new Workspace(work.toString()));
    }

    @After public void restoreSwitch() { SkillAdminTool.appendEnabled = appendBefore; }

    private void write(String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private String read() throws IOException { return new String(Files.readAllBytes(file), StandardCharsets.UTF_8); }

    private static JsonObject update(String section, String content) {
        JsonObject args = new JsonObject();
        args.addProperty("action", "update");
        args.addProperty("name", "report-check");
        if (section != null) args.addProperty("section", section);
        args.addProperty("content", content);
        return args;
    }

    /** {@code text} 开头 / 结尾那几行的字节和原来一样 */
    private static void assertSameHead(byte[] was, byte[] now, String head) {
        byte[] headBytes = head.getBytes(StandardCharsets.UTF_8);
        assertTrue("前面这些字节没变：" + head, Arrays.equals(headBytes, Arrays.copyOf(now, headBytes.length)));
        assertTrue("原来的开头也还是它", Arrays.equals(headBytes, Arrays.copyOf(was, headBytes.length)));
    }

    private static void assertSameTail(byte[] was, byte[] now, String tail) {
        byte[] tailBytes = tail.getBytes(StandardCharsets.UTF_8);
        assertTrue("结尾这些字节没变：" + tail, Arrays.equals(tailBytes, Arrays.copyOfRange(now, now.length - tailBytes.length, now.length)));
        assertTrue(Arrays.equals(tailBytes, Arrays.copyOfRange(was, was.length - tailBytes.length, was.length)));
    }

    /** 三个小节的文档：只往「步骤」里加了一段；frontmatter（连高级字段）和另外两个小节字节不变；有 history 备份，能回滚 */
    @Test public void appendingOnlyTouchesThatSection() throws Exception {
        write(FRONT + BODY);
        byte[] was = (FRONT + BODY).getBytes(StandardCharsets.UTF_8);
        ToolResult out = tool.execute(update("步骤", "  3. 核对引文\n4. 核对来源  "));
        assertTrue(out.output, out.ok);
        assertTrue(out.output, out.output.contains("已追加到技能 report-check 的小节「步骤」") && out.output.contains("修改前版本: "));
        assertEquals(FRONT + "# 报告复核\n\n## 准备\n先列大纲。\n\n## 步骤\n1. 读原文\n2. 核对数字\n\n3. 核对引文\n4. 核对来源\n\n## 交付\n- 报告.md\n", read());
        byte[] now = Files.readAllBytes(file);
        assertSameHead(was, now, FRONT + "# 报告复核\n\n## 准备\n先列大纲。\n\n## 步骤\n1. 读原文\n2. 核对数字\n");
        assertSameTail(was, now, "\n## 交付\n- 报告.md\n");
        // 技能还是合法的，名字、描述和高级字段都在
        List<Skill> skillsNow = new SkillManager(skills.toString()).scan();
        assertEquals(1, skillsNow.size());
        assertEquals("report-check", skillsNow.get(0).name);
        assertEquals("报告复核", skillsNow.get(0).description);
        assertTrue(read(), read().contains("version: 3\nallowed-tools:\n  - Read\n  - Document\nwhen_to_use: 写完报告之后"));
        JsonObject audit = new JsonObject();
        audit.addProperty("action", "audit");
        audit.addProperty("name", "report-check");
        assertTrue(tool.execute(audit).ok);
    }

    /** 带 BOM、CRLF 的文件：新加的行跟着用 CRLF，BOM 和其余字节不动 */
    @Test public void aByteOrderMarkAndCrlfSurviveAndTheNewLinesFollowTheFile() throws Exception {
        String crlf = ("\ufeff" + FRONT + BODY).replace("\n", "\r\n");
        write(crlf);
        ToolResult out = tool.execute(update("准备", "再确认范围\r\n再确认口径\n"));
        assertTrue(out.output, out.ok);
        assertEquals(crlf.replace("先列大纲。\r\n\r\n## 步骤", "先列大纲。\r\n\r\n再确认范围\r\n再确认口径\r\n\r\n## 步骤"), read());
    }

    /** 文档里没有这个小节：在文件末尾新建一个 */
    @Test public void aMissingSectionIsCreatedAtTheEnd() throws Exception {
        write(FRONT + BODY);
        ToolResult out = tool.execute(update("常见问题", "数字对不上时回到原文。"));
        assertTrue(out.output, out.ok);
        assertTrue(out.output, out.output.contains("技能 report-check 没有小节「常见问题」，已在末尾新建并追加: "));
        assertEquals(FRONT + BODY + "\n## 常见问题\n\n数字对不上时回到原文。\n", read());
        // 再追加一次就落在刚建的小节里
        assertTrue(tool.execute(update("常见问题", "引文对不上先查页码。")).ok);
        assertEquals(FRONT + BODY + "\n## 常见问题\n\n数字对不上时回到原文。\n\n引文对不上先查页码。\n", read());
        // 正文末尾没有换行也不丢最后一行
        write(FRONT + BODY.trim());
        assertTrue(tool.execute(update("备注", "一句话")).ok);
        assertEquals(FRONT + BODY.trim() + "\n\n## 备注\n\n一句话\n", read());
    }

    /** 改之前整份进了 history；rollback 回到逐字节一样的原文 */
    @Test public void historyKeepsThePreviousBytesAndRollbackRestoresThem() throws Exception {
        write(FRONT + BODY);
        byte[] was = Files.readAllBytes(file);
        assertTrue(tool.execute(update("步骤", "3. 核对引文")).ok);
        assertFalse(Arrays.equals(was, Files.readAllBytes(file)));
        JsonObject ask = new JsonObject();
        ask.addProperty("action", "history");
        ask.addProperty("name", "report-check");
        ToolResult history = tool.execute(ask);
        assertTrue(history.output, history.ok && history.output.contains("update"));
        Path versions = skills.resolveSibling("skills.history").resolve("report-check");
        boolean snapshot = false;
        try (Stream<Path> dirs = Files.list(versions)) {
            for (Path version : (Iterable<Path>) dirs::iterator)
                if (Arrays.equals(was, Files.readAllBytes(version.resolve("snapshot").resolve("SKILL.md")))) snapshot = true;
        }
        assertTrue("修改前的那一份在 history 里", snapshot);
        JsonObject rollback = new JsonObject();
        rollback.addProperty("action", "rollback");
        rollback.addProperty("name", "report-check");
        assertTrue(tool.execute(rollback).ok);
        assertEquals(FRONT + BODY, read());
    }

    /** 代码块里的 # 行不算标题；小节里有 ### 子标题时，追加的接在小节最后一行内容后面 */
    @Test public void aHeadingInsideACodeBlockIsNotASectionAndSubHeadingsBelongToTheSection() throws Exception {
        String body = "# T\n\n## 示例\n```\n## 步骤\n```\n\n## 步骤\n正式的\n\n### 子项\n- 甲\n\n## 交付\n- 乙\n";
        write(FRONT + body);
        assertTrue(tool.execute(update("步骤", "新增一条")).ok);
        assertEquals(FRONT + "# T\n\n## 示例\n```\n## 步骤\n```\n\n## 步骤\n正式的\n\n### 子项\n- 甲\n\n新增一条\n\n## 交付\n- 乙\n", read());
        // 标题不分大小写、收尾的对齐 # 和模型多写的 # 都认
        write(FRONT + BODY);
        assertTrue(tool.execute(update("  ## 交付 ###  ", "附上核对表")).ok);
        assertTrue(read().endsWith("## 交付\n- 报告.md\n\n附上核对表\n"));
    }

    /** 开关关着：带了 section 直接拒绝、不写（不悄悄变成整篇覆盖）；不带 section 照旧整篇更新 */
    @Test public void withTheSwitchOffASectionIsRefusedInsteadOfOverwritingTheWholeSkill() throws Exception {
        write(FRONT + BODY);
        boolean before = SkillAdminTool.appendEnabled;
        try {
            SkillAdminTool.appendEnabled = false;
            ToolResult refused = tool.execute(update("步骤", "3. 核对引文"));
            assertFalse(refused.output, refused.ok);
            assertTrue(refused.output, refused.output.contains("按小节追加没有启用") && refused.output.contains("去掉 section"));
            assertEquals(FRONT + BODY, read());
        } finally { SkillAdminTool.appendEnabled = before; }
        assertTrue("开关出厂开着", SkillAdminTool.appendEnabled);
        assertTrue("不带 section 还是原来的整篇更新", tool.execute(update(null, "整篇换掉")).ok);
        assertTrue("不带 section：整篇更新（frontmatter 里原有的高级字段照旧保留）", read().endsWith("---\n\n整篇换掉\n") && read().contains("version: 3"));
    }

    /** 新建的技能不能按小节追加；一次追加的内容有上限；schema 里声明了 section */
    @Test public void aSectionNeedsAnExistingSkillAndBoundedContent() throws Exception {
        JsonObject create = update("步骤", "一句话");
        create.addProperty("action", "create");
        ToolResult out = tool.execute(create);
        assertFalse(out.output, out.ok);
        assertTrue(out.output, out.output.contains("只能用在已有的技能上") || out.output.contains("缺少 description"));
        assertFalse(Files.exists(file));
        write(FRONT + BODY);
        char[] big = new char[SkillAdminTool.MAX_SECTION_CHARS + 1];
        Arrays.fill(big, '字');
        assertFalse(tool.execute(update("步骤", new String(big))).ok);
        assertEquals(FRONT + BODY, read());
        JsonObject section = tool.schema().getAsJsonObject("properties").getAsJsonObject("section");
        assertEquals("string", section.get("type").getAsString());
        assertTrue(section.get("description").getAsString().contains("追加"));
        assertEquals("带 section 的 update 仍是会改动技能的动作", true, tool.isHighRisk(update("步骤", "x")));
    }

    /** P2-5：追加内容单段没超上限，但拼到原文后超过 SKILL.md 10MB 总上限——拒绝且不备份、不写盘 */
    @Test public void appendRejectsWhenCombinedFileWouldExceedTenMegabytes() throws Exception {
        long max = 10L * 1024 * 1024;
        byte[] head = FRONT.getBytes(StandardCharsets.UTF_8);
        byte[] big = new byte[(int) max - 16];
        Arrays.fill(big, (byte) 'a');
        System.arraycopy(head, 0, big, 0, head.length);
        Files.createDirectories(file.getParent());
        Files.write(file, big);
        ToolResult out = tool.execute(update("步骤", "这一小段本身很短，但加上去就会超十兆"));
        assertFalse(out.output, out.ok);
        assertTrue(out.output, out.output.contains("10MB") && out.output.contains("没有保存"));
        assertEquals("原文件大小一字节没变", max - 16, Files.size(file));
        try (java.util.stream.Stream<Path> walk = Files.walk(skills)) {
            assertEquals("拒绝在备份之前就发生：目录里没有多出任何备份文件", 1L, walk.filter(Files::isRegularFile).count());
        }
    }
}
