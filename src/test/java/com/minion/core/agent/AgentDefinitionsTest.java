package com.minion.core.agent;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** §7.3 自定义子代理定义验收：frontmatter 解析、层级就近优先、非法跳过、find 匹配 */
public class AgentDefinitionsTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private void agent(Path dir, String name, String frontmatter) throws Exception {
        Files.createDirectories(dir);
        Files.write(dir.resolve(name + ".md"),
                ("---\n" + frontmatter + "\n---\n\n正文指导").getBytes(StandardCharsets.UTF_8));
    }

    @Test public void parsesFrontmatterAndFinds() throws Exception {
        Path root = tmp.newFolder().toPath();
        agent(root.resolve(".minion").resolve("agents"), "code-reviewer",
                "name: code-reviewer\ndescription: 代码审查\ntools: Read,Grep,Glob,CodeIndex\nmodel: deepseek");
        AgentDefinitions.Definition d = AgentDefinitions.find(root.toString(), "code-reviewer");
        assertNotNull(d);
        assertEquals("代码审查", d.description);
        assertEquals("Read,Grep,Glob,CodeIndex", d.tools);
        assertEquals("deepseek", d.model);
        // 大小写不敏感
        assertNotNull(AgentDefinitions.find(root.toString(), "Code-Reviewer"));
        assertNull(AgentDefinitions.find(root.toString(), "ghost"));
    }

    /** 层级就近优先：子目录同名定义覆盖父目录 */
    @Test public void nearestDefinitionWins() throws Exception {
        Path root = tmp.newFolder().toPath();
        Path sub = root.resolve("feature");
        Files.createDirectories(sub);
        agent(root.resolve(".minion").resolve("agents"), "tester", "name: tester\ndescription: 根级");
        agent(sub.resolve(".minion").resolve("agents"), "tester", "name: tester\ndescription: 子级");
        AgentDefinitions.Definition d = AgentDefinitions.find(sub.toString(), "tester");
        assertEquals("子级", d.description);
    }

    /** 缺 name / 非法 name / 无 frontmatter：跳过不炸 */
    @Test public void invalidDefinitionsSkipped() throws Exception {
        Path root = tmp.newFolder().toPath();
        Path agents = root.resolve(".minion").resolve("agents");
        Files.createDirectories(agents);
        Files.write(agents.resolve("noname.md"), "---\ndescription: 缺名\n---\n".getBytes(StandardCharsets.UTF_8));
        Files.write(agents.resolve("bad@name.md"), "---\nname: bad@name\n---\n".getBytes(StandardCharsets.UTF_8));
        Files.write(agents.resolve("nofm.md"), "没有 frontmatter".getBytes(StandardCharsets.UTF_8));
        assertTrue(AgentDefinitions.loadAll(root.toString()).isEmpty());
    }

    // ==================== 2026-12-07 W6：正文是角色提示词；modelTier；来源 ====================

    private AgentDefinitions.Definition parsed(String text, String source) throws Exception {
        Path file = tmp.newFolder().toPath().resolve("x.md");
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        return AgentDefinitions.parse(file, source);
    }

    /** 以前 frontmatter 之后的正文直接丢掉；现在它是该子代理的角色提示词（跳过开头的空行、去掉末尾换行，CRLF 也认） */
    @Test public void bodyAfterFrontmatterBecomesTheRolePrompt() throws Exception {
        AgentDefinitions.Definition d = parsed(
                "---\r\nname: reviewer\r\ndescription: 代码审查\r\ntools: Read,Grep\r\n---\r\n\r\n\r\n你是代码审查员。\r\n只读，不改文件。\r\n\r\n",
                AgentDefinitions.SOURCE_PROJECT);
        assertEquals("reviewer", d.name);
        assertEquals("你是代码审查员。\n只读，不改文件。", d.systemPrompt);
        assertEquals("Read,Grep", d.tools);
        assertEquals("", d.modelTier);
        assertEquals(AgentDefinitions.SOURCE_PROJECT, d.source);
        // 只有 frontmatter：正文为空，定义照常可用
        assertEquals("", parsed("---\nname: bare\ndescription: 只有头\n---\n", null).systemPrompt);
    }

    @Test public void bodyIsCappedAtSixteenKChars() throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < AgentDefinitions.MAX_SYSTEM_PROMPT_CHARS + 50; i++) body.append('字');
        AgentDefinitions.Definition d = parsed("---\nname: big\n---\n" + body, AgentDefinitions.SOURCE_PROJECT);
        assertEquals(AgentDefinitions.MAX_SYSTEM_PROMPT_CHARS, d.systemPrompt.length());
        // 截断点正好切在代理对（emoji）中间：丢掉孤立的高代理，不留下非法字符
        StringBuilder edge = new StringBuilder();
        for (int i = 0; i < AgentDefinitions.MAX_SYSTEM_PROMPT_CHARS - 1; i++) edge.append('字');
        AgentDefinitions.Definition emoji = parsed("---\nname: big\n---\n" + edge + "\uD83D\uDE00",
                AgentDefinitions.SOURCE_PROJECT);
        assertEquals(AgentDefinitions.MAX_SYSTEM_PROMPT_CHARS - 1, emoji.systemPrompt.length());
        assertFalse(Character.isHighSurrogate(emoji.systemPrompt.charAt(emoji.systemPrompt.length() - 1)));
    }

    /** 层级只认 inherit/fast/strong/vision：显式 modelTier，或老写法 model 恰好是层级名；model 是别的模型名时只记录 */
    @Test public void modelTierComesFromFrontmatterAndLegacyModelKeyword() throws Exception {
        assertEquals("fast", parsed("---\nname: a\nmodelTier: Fast\n---\n", null).modelTier);
        assertEquals("strong", parsed("---\nname: a\nmodel: strong\n---\n", null).modelTier);
        AgentDefinitions.Definition legacy = parsed("---\nname: a\nmodel: deepseek\n---\n", null);
        assertEquals("deepseek", legacy.model);
        assertEquals("外部模型名不当作层级", "", legacy.modelTier);
        // 显式写了清单以外的值：原样留着，由派发处的层级解析去拒绝（不悄悄换成主模型）
        assertEquals("gpt-4o", parsed("---\nname: a\nmodelTier: gpt-4o\n---\n", null).modelTier);
    }

    @Test public void pluginDefinitionsCarryTheirPluginSource() throws Exception {
        assertEquals("plugin:demo", parsed("---\nname: a\n---\n", AgentDefinitions.pluginSource("demo")).source);
        assertEquals(AgentDefinitions.SOURCE_PROJECT, parsed("---\nname: a\n---\n", null).source);
    }
}
