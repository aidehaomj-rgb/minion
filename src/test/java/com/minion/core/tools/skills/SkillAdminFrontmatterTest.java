package com.minion.core.tools.skills;

import com.google.gson.JsonParser;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillManager;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W3-3：SkillAdmin 更新已有技能时保留没被显式修改的 frontmatter 键（以前只重写 name 和 description，
 * when_to_use / paths / context / allowed-tools / version / agent / model 一改就丢）；技能集变化后通知装配方。
 */
public class SkillAdminFrontmatterTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String ADVANCED =
            "---\nname: deploy\ndescription: 旧的说明\n# 发布流程，先读这一行\nwhen_to_use: 发布前\npaths:\n  - deploy/**\ncontext: fork\n"
            + "allowed-tools: [Read, Bash]\nargument-hint: <环境>\narguments:\n  env: 目标环境\nmodel: inherit\n"
            + "version: 3\nagent: ops\ndisable-model-invocation: true\n---\n\n旧正文\n";

    private Path existingSkill() throws Exception {
        Path file = tmp.newFolder("skills").toPath().resolve("deploy").resolve("SKILL.md");
        Files.createDirectories(file.getParent());
        Files.write(file, ADVANCED.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static SkillAdminTool tool(Path skills, Path work) {
        return new SkillAdminTool(skills.toString(), new Workspace(work.toString()));
    }

    private static ToolResult run(SkillAdminTool tool, String json) throws Exception {
        return tool.execute(JsonParser.parseString(json).getAsJsonObject());
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test public void updateKeepsEveryFrontmatterFieldItWasNotAskedToChange() throws Exception {
        Path file = existingSkill();
        SkillAdminTool tool = tool(file.getParent().getParent(), tmp.newFolder("work").toPath());
        ToolResult updated = run(tool, "{\"action\":\"update\",\"name\":\"deploy\",\"content\":\"新正文\"}");
        assertTrue(updated.output, updated.ok);
        String saved = read(file);
        assertTrue(saved, saved.endsWith("---\n\n新正文\n"));
        assertTrue("没传 description 就沿用原来的", saved.contains("description: 旧的说明"));
        for (String kept : new String[]{
                "# 发布流程，先读这一行", "when_to_use: 发布前", "paths:\n  - deploy/**", "context: fork",
                "allowed-tools: [Read, Bash]", "argument-hint: <环境>", "arguments:\n  env: 目标环境",
                "model: inherit", "version: 3", "agent: ops", "disable-model-invocation: true"})
            assertTrue("应逐字保留: " + kept + "\n----\n" + saved, saved.contains(kept));

        // 解析回来：高级字段都还在（以前这里只剩 name 和 description）
        Skill deployed = null;
        for (Skill s : new SkillManager(file.getParent().getParent().toString()).scan())
            if (s.name.equals("deploy")) deployed = s;
        assertNotNull(deployed);
        assertEquals("发布前", deployed.whenToUse);
        assertEquals("fork", deployed.context);
        assertEquals(java.util.Arrays.asList("Read", "Bash"), deployed.allowedTools);
        assertEquals(java.util.Arrays.asList("deploy/**"), deployed.paths);
        assertEquals("3", deployed.version);
        assertEquals("ops", deployed.agent);
        assertEquals("inherit", deployed.model);
        assertEquals("<环境>", deployed.argumentHint);
        assertEquals("目标环境", deployed.arguments.get("env"));
        assertTrue(deployed.disableModelInvocation);
        assertEquals("新正文", deployed.instructions);
    }

    @Test public void descriptionAndNameChangeOnlyWhenTheyArePassed() throws Exception {
        Path file = existingSkill();
        SkillAdminTool tool = tool(file.getParent().getParent(), tmp.newFolder("work").toPath());
        assertTrue(run(tool, "{\"action\":\"update\",\"name\":\"deploy\",\"content\":\"正文2\",\"description\":\"新说明: 更清楚了\"}").ok);
        String saved = read(file);
        assertTrue(saved, saved.contains("description: '新说明: 更清楚了'"));   // 含冒号的值由 SnakeYAML 加引号
        assertFalse(saved, saved.contains("旧的说明"));
        assertTrue("其余键仍在", saved.contains("context: fork") && saved.contains("version: 3"));
        // 没有 frontmatter 的旧文件：update 补上 name 与 description
        Path plain = file.getParent().getParent().resolve("plain").resolve("SKILL.md");
        Files.createDirectories(plain.getParent());
        Files.write(plain, "只有正文\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(run(tool, "{\"action\":\"update\",\"name\":\"plain\",\"content\":\"新正文\"}").ok);
        assertTrue(read(plain), read(plain).startsWith("---\nname: plain\ndescription: 本地自定义技能\n---\n\n新正文\n"));
        // create 的格式不变
        assertTrue(run(tool, "{\"action\":\"create\",\"name\":\"fresh\",\"description\":\"说明\",\"content\":\"正文\"}").ok);
        Path fresh = file.getParent().getParent().resolve("fresh").resolve("SKILL.md");
        assertEquals("---\nname: fresh\ndescription: 说明\n---\n\n正文\n", read(fresh));
    }

    /** 说明超过 80 列：写成一个键一行（不折行），扫描回来说明原样、别的高级字段都在。
     *  SnakeYAML 默认到 80 列折行（续行带缩进，其实还能解析）；这里明确关掉折行，每个键一行、不依赖它的折行实现 */
    @Test public void longDescriptionsStayOnOneLineAndKeepEveryOtherField() throws Exception {
        Path file = existingSkill();
        SkillAdminTool tool = tool(file.getParent().getParent(), tmp.newFolder("work").toPath());
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 30; i++) text.append("发布前先核对环境与版本再执行第").append(i).append("步 ");
        String description = text.toString().trim();
        assertTrue(description.length() > 300);
        ToolResult updated = run(tool, "{\"action\":\"update\",\"name\":\"deploy\",\"content\":\"新正文\",\"description\":"
                + new com.google.gson.Gson().toJson(description) + "}");
        assertTrue(updated.output, updated.ok);

        String saved = read(file);
        assertTrue("说明要写在一行里", saved.contains("description: " + description + "\n"));

        Skill deployed = null;
        for (Skill s : new SkillManager(file.getParent().getParent().toString()).scan())
            if (s.name.equals("deploy")) deployed = s;
        assertNotNull(deployed);
        assertEquals(description, deployed.description);
        assertEquals("说明变长不能带丢别的高级字段", "fork", deployed.context);
        assertEquals(java.util.Arrays.asList("deploy/**"), deployed.paths);
        assertTrue(deployed.disableModelInvocation);
        assertEquals("发布前", deployed.whenToUse);
    }

    /** 带 UTF-8 BOM、CRLF 换行的技能文件：update 也要认出它的 frontmatter，其余的键照旧保留 */
    @Test public void aByteOrderMarkAndCrlfDoNotMakeTheFrontmatterDisappear() throws Exception {
        Path file = existingSkill();
        Files.write(file, ("\uFEFF" + ADVANCED.replace("\n", "\r\n")).getBytes(StandardCharsets.UTF_8));
        SkillAdminTool tool = tool(file.getParent().getParent(), tmp.newFolder("work").toPath());
        assertTrue(run(tool, "{\"action\":\"update\",\"name\":\"deploy\",\"content\":\"新正文\"}").ok);
        String saved = read(file);
        assertTrue("存回去的文件不再带 BOM", saved.startsWith("---\nname: deploy\n"));
        for (String kept : new String[]{"when_to_use: 发布前", "paths:\n  - deploy/**", "context: fork", "version: 3",
                "disable-model-invocation: true"})
            assertTrue("应保留: " + kept + "\n----\n" + saved, saved.contains(kept));
        assertFalse("CRLF 要统一成 LF: " + saved.replace("\r", "<CR>").replace("\n", "<LF>"), saved.contains("\r"));

        Skill deployed = null;
        for (Skill s : new SkillManager(file.getParent().getParent().toString()).scan())
            if (s.name.equals("deploy")) deployed = s;
        assertNotNull(deployed);
        assertEquals("fork", deployed.context);
        assertEquals(java.util.Arrays.asList("deploy/**"), deployed.paths);
    }

    /** 技能集变化后通知装配方一次（会话据此让技能快照缓存失效）；失败的操作不通知 */
    @Test public void skillSetChangesNotifyTheAssembler() throws Exception {
        Path skills = tmp.newFolder("skills").toPath(), work = tmp.newFolder("work").toPath();
        AtomicInteger notifications = new AtomicInteger();
        SkillAdminTool tool = new SkillAdminTool(skills.toString(), new Workspace(work.toString()),
                notifications::incrementAndGet);
        assertEquals(0, notifications.get());
        assertTrue(run(tool, "{\"action\":\"create\",\"name\":\"s1\",\"description\":\"说明\",\"content\":\"正文\"}").ok);
        assertEquals(1, notifications.get());
        assertTrue(run(tool, "{\"action\":\"update\",\"name\":\"s1\",\"content\":\"正文2\"}").ok);
        assertEquals(2, notifications.get());
        assertFalse("重复 create 失败", run(tool, "{\"action\":\"create\",\"name\":\"s1\",\"content\":\"x\"}").ok);
        assertEquals("失败的操作不通知", 2, notifications.get());
        assertTrue(run(tool, "{\"action\":\"disable\",\"name\":\"s1\"}").ok);
        assertTrue(run(tool, "{\"action\":\"enable\",\"name\":\"s1\"}").ok);
        assertTrue(run(tool, "{\"action\":\"rollback\",\"name\":\"s1\"}").ok);
        assertEquals(5, notifications.get());
    }
}
