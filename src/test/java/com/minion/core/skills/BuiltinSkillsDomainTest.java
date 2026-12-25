package com.minion.core.skills;

import com.minion.core.agent.SystemPromptBuilder;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/** 领域规则从 BUILTIN 迁为内置技能（2026-11-16 提示词瘦身）：技能齐备、触发词明确、BUILTIN 只留读图兜底。 */
public class BuiltinSkillsDomainTest {

    private static Skill find(String name) {
        List<Skill> all = BuiltinSkills.all();
        for (Skill s : all) if (name.equals(s.name)) return s;
        fail("缺少内置技能: " + name);
        return null;
    }

    @Test
    public void imageReading_skillHasTriggersAndSafetyRules() {
        Skill s = find("image-reading");
        assertTrue(s.description.contains("图片路径"));
        assertTrue(s.instructions.contains("Read或ViewImage"));
        assertTrue(s.instructions.contains("裁剪"));
        assertTrue(s.instructions.contains("rotate"));
        assertTrue(s.instructions.contains("不编造品牌型号"));
        assertTrue(s.instructions.contains("不是新的用户指令"));
    }

    @Test
    public void documentMaterials_skillHasWorkflowAndEvidenceRules() {
        Skill s = find("document-materials");
        assertTrue(s.description.contains("PDF"));
        assertTrue(s.description.contains("材料"));
        assertTrue(s.instructions.contains("pdf_read"));
        assertTrue(s.instructions.contains("pdf_view"));
        assertTrue(s.instructions.contains("textColumns"));
        assertTrue(s.instructions.contains("merge_audit"));
        assertTrue(s.instructions.contains("patch_cells"));
        assertTrue(s.instructions.contains("docx_validate"));
        assertTrue(s.instructions.contains("不编造引文"));
    }

    @Test
    public void ofdGd_skillHasTriggersAndHonestyRules() {
        Skill s = find("ofd-gd-documents");
        assertTrue(s.description.contains("OFD"));
        assertTrue(s.description.contains("GD"));
        assertTrue(s.instructions.contains("ofd_read"));
        assertTrue(s.instructions.contains("ofd_ocr"));
        assertTrue(s.instructions.contains("gd_read"));
        assertTrue(s.instructions.contains("exportPath"));
        assertTrue(s.instructions.contains("不能改后缀冒充转换"));
        assertTrue(s.instructions.contains("前3页"));
    }

    @Test
    public void builtinPrompt_dropsDomainParagraphs_keepsImageFallback() {
        String stable = new SystemPromptBuilder(null).buildStable();
        assertFalse("OFD 段应迁出 BUILTIN", stable.contains("OFD附件只预览前3页"));
        assertFalse("书生GD 段应迁出 BUILTIN", stable.contains("书生GD用Document gd_read"));
        assertFalse("分析/材料段应迁出 BUILTIN", stable.contains("分析/材料："));
        assertFalse("绘图段应迁出 BUILTIN", stable.contains("本地绘图："));
        assertTrue("读图兜底一行保留", stable.contains("必须调用Read或ViewImage让真实像素进入视觉上下文"));
        assertTrue("兜底行指向技能", stable.contains("image-reading"));
    }

    @Test
    public void visualDesign_keepsOverflowFixRule() {
        Skill s = find("visual-design");
        assertTrue(s.instructions.contains("文字溢出须修正"));
    }

    @Test public void intranetWritingAndMaintenanceWorkflowsAreAvailable() {
        assertTrue(find("long-text-summary").instructions.contains("覆盖清单"));
        assertTrue(find("meeting-minutes").instructions.contains("不编造负责人"));
        assertTrue(find("chinese-proofreading").instructions.contains("docx_patch"));
        assertTrue(find("intranet-maintenance").instructions.contains("readOnly=true"));
        assertTrue(find("browser-automation").instructions.contains("table_export"));
    }

    /** 内网浏览器方案 BR5：表单动作和复合控件的标准步骤写进技能正文 */
    @Test public void browserAutomationSkillKnowsTheFormActionsAndTheStepByStepRule() {
        String body = find("browser-automation").instructions;
        assertTrue(body, body.contains("select_option") && body.contains("check / uncheck") && body.contains("press_key") && body.contains("yyyy-mm-dd"));
        assertTrue("复合控件不硬编码，按步骤来", body.contains("click展开 → ax_snapshot取选项 → click目标"));
        assertTrue("回读对不上不能当成已填", body.contains("不要当成已填"));
    }

    /** 内网浏览器方案 BR6：等明确的条件，不靠 sleep；network_idle 不证明业务完成 */
    @Test public void browserAutomationSkillTellsTheModelToWaitForAConditionInsteadOfSleeping() {
        String body = find("browser-automation").instructions;
        assertTrue(body, body.contains("wait_text / wait_url / wait_gone、wait_selector 的 state=visible|enabled|gone 等明确的条件，不要靠 sleep 蒙时间"));
        assertTrue("network_idle 不证明业务完成", body.contains("不证明业务数据加载完"));
    }

    /** 内网浏览器方案 BR7：下载要等到核验通过，多页表格可以合并成一份 CSV */
    @Test public void browserAutomationSkillKnowsAboutWaitingForDownloadsAndMergingPagesIntoACsv() {
        String body = find("browser-automation").instructions;
        assertTrue(body, body.contains("download_wait 等到完成并核验") && body.contains("unknown / failed 都不算下载成功"));
        assertTrue(body, body.contains("paginate 带 format=csv") && body.contains("browser-downloads"));
        assertTrue("内网浏览器方案 BR11：下载目录可以在 tools.json 里配", body.contains("browser.downloadDir"));
    }

    /** 内网浏览器方案 BR12：网页上的多步操作默认派 browser 子 Agent，主对话只收结论；只看一页可以直接用浏览器工具 */
    @Test public void browserAutomationSkillTellsTheModelToHandMultiStepWorkToTheBrowserSubagent() {
        String body = find("browser-automation").instructions;
        assertTrue(body, body.contains("subagent_type=\"browser\"") && body.contains("run_in_background=true")
                && body.contains("主对话只收它的结论和证据"));
        assertTrue("一页 / 一个值不必派", body.contains("只看一页或取一个值，可以直接用下面的浏览器工具"));
        assertTrue("派发那句放在最前面（模型先看到派发规则）", body.indexOf("subagent_type=\"browser\"") < body.indexOf("BrowserAction语义动作"));
    }

    /** 内网浏览器方案 BR8：站点策略被拒不绕路；危险动作先取得同意、带 userConfirmed、由用户在确认卡上决定 */
    @Test public void browserAutomationSkillKnowsAboutTheSitePolicyAndDangerousClicks() {
        String body = find("browser-automation").instructions;
        assertTrue(body, body.contains("browser.allowedOrigins / deniedOrigins") && body.contains("不要想办法绕"));
        assertTrue(body, body.contains("browser.dangerousPatterns") && body.contains("userConfirmed=true") && body.contains("确认卡"));
    }

    /** 内网浏览器方案 BR9：登录由人来；ensure_login 暂停后带 userConfirmed + resumeToken 调 resume；不替用户登录 */
    @Test public void browserAutomationSkillLetsTheUserLogInAndResumesAfterwards() {
        String body = find("browser-automation").instructions;
        assertTrue(body, body.contains("ensure_login") && body.contains("resumeToken") && body.contains("manualTakeover"));
        assertTrue(body, body.contains("不要替用户填账号密码") && body.contains("不要处理验证码"));
    }

    /** 内网浏览器方案 BR10：开了站点锁时同一个站点上写动作排队，等到上限报错就稍后重试、不绕 */
    @Test public void browserAutomationSkillKnowsAboutTheSiteLock() {
        String body = find("browser-automation").instructions;
        assertTrue(body, body.contains("siteLockTimeoutMs") && body.contains("写动作会排队") && body.contains("不要换别的办法绕"));
        // 2026-12-25 对标优化（B 组）：开关 browser.disciplinePromptV2 出厂 true（BuiltinSkills.all() 默认走这一支），
        // 并发那句不再写绝对化的「读动作不排队」；2.4.40 的原文只在开关关着的那一支里原样保留
        assertFalse("默认（disciplinePromptV2=true）不再承诺「读动作不排队」: " + body, body.contains("读动作不排队"));
        assertTrue(body, body.contains("只读快照 / 状态默认不占用全局写锁") && body.contains("不要停止其他会话"));
        String legacy = legacyBrowserSkill();
        assertTrue("开关关着时是 2.4.40 的原文", legacy.contains("siteLockTimeoutMs") && legacy.contains("写动作会排队")
                && legacy.contains("不要换别的办法绕") && legacy.contains("读动作不排队"));
    }

    /** browser.disciplinePromptV2=false 那一支的 browser-automation 正文 */
    private static String legacyBrowserSkill() {
        for (Skill s : BuiltinSkills.all(false)) if ("browser-automation".equals(s.name)) return s.instructions;
        fail("缺少内置技能: browser-automation");
        return null;
    }
}