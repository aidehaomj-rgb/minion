package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/** 系统提示词：临时文件目录注入 + Git Bash 规则说明 + 技能来源标注（[项目]/[内置]）与项目级技能目录行 */
public class SystemPromptBuilderTest {

    @Test
    public void build_withTmpDir_injectsTmpDirAndDevNullRules() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/app/.session/tmp/s1")
                .build(Collections.emptyList());
        assertTrue(p.contains("C:/app/.session/tmp/s1"));
        assertTrue(p.contains("不要在工作空间创建临时文件"));
        assertTrue(p.contains("/dev/null"));
        assertTrue(p.contains("nul"));
        assertTrue(p.contains("[[MINION_TASK_COMPLETE]]"));
        assertTrue(p.contains("全部正文的最后"));
        assertTrue(p.contains("每轮最多生成一个工具调用"));
        assertTrue(p.contains("mode=append"));
    }

    /** 用户反馈：让 Minion 打开网页时走了系统默认浏览器（OpenUrl），没有出现在右侧工作区。
     *  指引要明确：有 Browser 工具就优先 Browser；OpenUrl 只在用户明确要求用系统默认浏览器或没有 Browser 工具时用 */
    @Test
    public void openPageGuidancePrefersBrowserAndUsesSystemBrowserOnlyWhenAsked() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work").build(Collections.emptyList());
        assertTrue(p.contains("只要本次会话有 Browser 工具，就用 Browser(action=open,url)"));
        assertTrue(p.contains("只有用户明确要求用系统默认浏览器打开、或没有 Browser 工具时才用 OpenUrl(url)"));
        assertTrue(p.contains("设置 → 插件与工具 → 浏览器操作"));
        String description = new com.minion.core.tools.system.OpenUrlTool().description();
        assertTrue(description.contains("不是 Minion 右侧工作区的「浏览器」面板"));
        assertTrue(description.contains("只在用户明确要求用系统默认浏览器打开、或没有 Browser 工具时使用"));
    }

    @Test
    public void build_withoutTmpDir_noTmpSection() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work").build(Collections.emptyList());
        assertFalse(p.contains("/dev/null"));
    }

    /** 办公室实测（2026-12-01）：5 个子 Agent 各读 23 条超长记录，上下文涨到 85K 后全部撞输出上限。
     *  派发指引要教模型按体量切分，并说明子任务失败后不要原样重试 */
    @Test
    public void dispatchGuidanceTellsTheModelToSplitByInputSizeAndNotRetryBlindly() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work").build(Collections.emptyList());
        assertTrue(p.contains("分工按输入体量切分"));
        assertTrue(p.contains("缩小该分工的体量后重派"));
        String description = new com.minion.core.tools.TaskTool((AgentLoop) null).description();
        assertTrue(description.contains("分工按输入体量切分"));
        assertTrue(description.contains("output_limit"));
    }

    /** 空输出占位开关：开启时追加第 9 条规则（占位含义说明），关闭时不追加 */
    @Test
    public void build_emptyOutputPlaceholder_togglesRule() {
        String on = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", true)
                .build(Collections.emptyList());
        assertTrue(on.contains("「输出内容为空」"));
        assertTrue(on.contains("不要视为失败或重复调用同一工具"));

        String off = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false)
                .build(Collections.emptyList());
        assertFalse(off.contains("「输出内容为空」"));

        // 旧 3 参构造默认关闭（无该配置行为一致）
        String legacy = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp")
                .build(Collections.emptyList());
        assertFalse(legacy.contains("「输出内容为空」"));
    }

    private static com.minion.core.skills.Skill skill(String name, String desc, String source) {
        return new com.minion.core.skills.Skill(name, desc, "正文", "C:/x/" + name + "/SKILL.md", source);
    }

    /** 项目技能在前并标 [项目]，内置标 [内置]，段末给出项目技能目录（模型据此知道去哪儿找） */
    @Test
    public void build_annotatesSourceAndAppendsProjectDir() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false, "D:/proj/skills")
                .build(Arrays.asList(
                        skill("deploy", "部署", com.minion.core.skills.Skill.SOURCE_PROJECT),
                        skill("think", "思考", com.minion.core.skills.Skill.SOURCE_GLOBAL)));
        assertTrue(p.contains("- [项目] deploy — 部署（C:/x/deploy/SKILL.md）"));
        assertTrue(p.contains("- [内置] think — 思考（C:/x/think/SKILL.md）"));
        assertTrue(p.contains("项目级技能目录: D:/proj/skills"));
        assertTrue(p.contains("[项目] 来自当前工作空间的项目级技能路径"));
    }

    /** 未配置项目目录：不输出目录末行（来源说明行始终存在，它只是解释标注含义） */
    @Test
    public void build_withoutProjectDir_hasNoProjectLines() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false, null)
                .build(Arrays.asList(
                        skill("think", "思考", com.minion.core.skills.Skill.SOURCE_GLOBAL)));
        assertFalse(p.contains("项目级技能目录:"));
        assertTrue(p.contains("- [内置] think — 思考"));
    }

    /** 无技能时整段缺席（含项目目录也不应单独输出） */
    @Test
    public void build_noSkills_noCatalogSection() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false, "D:/proj/skills")
                .build(java.util.Collections.<com.minion.core.skills.Skill>emptyList());
        assertFalse(p.contains("=== 可用技能 ==="));
        assertFalse(p.contains("项目级技能目录:"));
    }

    /**
     * 主说明文件未配置（null/空白）：不抛 NPE、不注入「项目介绍」段；
     * 只有指向真实文件时才注入（留空即彻底不用主说明文件，不再隐式回落 <项目路径>/project.md）。
     */
    @Test
    public void build_projectMdSection_followsConfig() throws Exception {
        assertFalse("projectMd 为 null 不得抛 NPE",
                new SystemPromptBuilder(null, "C:/work").build(Collections.<com.minion.core.skills.Skill>emptyList())
                        .contains("=== 项目介绍 ==="));
        assertFalse(new SystemPromptBuilder("   ", "C:/work")
                .build(Collections.<com.minion.core.skills.Skill>emptyList()).contains("=== 项目介绍 ==="));

        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("mdcase");
        java.nio.file.Path md = dir.resolve("CLAUDE.md");
        java.nio.file.Files.write(md, "中文注释约定".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String p = new SystemPromptBuilder(md.toString(), dir.toString())
                .build(Collections.<com.minion.core.skills.Skill>emptyList());
        assertTrue(p.contains("=== 项目介绍 ==="));
        assertTrue(p.contains("中文注释约定"));
    }

    /** J3：派发引导把批量并行放在最前，弱模型不再逐个派发逐个等 */
    @Test
    public void build_dispatchGuidanceTeachesBatchParallel() {
        String p = new SystemPromptBuilder(null, "C:/work").build(Collections.<com.minion.core.skills.Skill>emptyList());
        assertTrue(p.contains("task(assignments="));
        assertTrue(p.contains("一次登记，依赖就绪即并行执行"));
        assertTrue(p.contains("不要逐个派发逐个等"));
        assertTrue(p.contains("assignments 数组一次登记、依赖就绪即并行"));
    }

    /** 2026-12-07 W1：project.md 每轮请求都会重读。没改过走缓存；改过（大小或 mtime 变化）下一次读就是新内容 */
    @Test
    public void loadProjectMd_isCachedWhileUnchangedAndReloadedOnceEdited() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("mdcache");
        java.nio.file.Path md = dir.resolve("project.md");
        java.nio.file.Files.write(md, "缓存前".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.nio.file.Files.setLastModifiedTime(md,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 60_000));
        com.minion.core.tools.CachedTextFile.clear();
        assertEquals("缓存前", SystemPromptBuilder.loadProjectMd(md.toString()));
        assertEquals("稳定文件应当进了缓存", 1, com.minion.core.tools.CachedTextFile.cachedEntries());
        assertEquals("缓存前", SystemPromptBuilder.loadProjectMd(md.toString()));
        java.nio.file.Files.write(md, "缓存后（改长了）".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.nio.file.Files.setLastModifiedTime(md,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 30_000));
        assertEquals("缓存后（改长了）", SystemPromptBuilder.loadProjectMd(md.toString()));
    }

    /** 2026-12-07 W3-1：disable-model-invocation 的技能只许用户经 /skill 调用，不向模型暴露 */
    @Test
    public void skillsHiddenFromTheModelAreNotListed() {
        com.minion.core.skills.Skill visible = new com.minion.core.skills.Skill("visible-skill", "谁都能调用",
                "正文", "/skills/visible-skill/SKILL.md");
        com.minion.core.skills.Skill hidden = new com.minion.core.skills.Skill("hidden-skill", "只许用户调用",
                "正文", "/skills/hidden-skill/SKILL.md", com.minion.core.skills.Skill.SOURCE_GLOBAL,
                null, null, null, null, null, null, true, true, "inline", null, null);
        SystemPromptBuilder builder = new SystemPromptBuilder(null);
        String both = builder.buildDynamic(Arrays.asList(visible, hidden));
        assertTrue(both, both.contains("visible-skill"));
        assertFalse("隐藏技能不该出现在给模型的清单里", both.contains("hidden-skill"));
        String onlyHidden = builder.buildDynamic(Collections.singletonList(hidden));
        assertFalse("全是隐藏技能时整段技能清单都不出", onlyHidden.contains("可用技能"));
    }
}
