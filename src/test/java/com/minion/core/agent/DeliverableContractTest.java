package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/** 完成合同里的交付物（开发说明 §10.3 第 4 步，2026-12-17 审计修复第三批）：从用户目标和补充里认「点名要的东西」。
 *  只认写得明白的，不猜：点名的文件、明确要的测试；取消了的要跟着去掉，换了范围的按新的重算。 */
public class DeliverableContractTest {
    private static DeliverableContract from(String goal,String... guidance) {
        return DeliverableContract.from(goal,Arrays.asList(guidance));
    }
    private static void files(String expected,DeliverableContract c) {
        assertEquals(expected,String.join(",",c.files));
    }

    // ---------- 点名的文件 ----------

    @Test public void namedFilesAreTheNamesAfterTheCreationVerb() {
        files("report.xlsx",from("根据 data.csv 生成 report.xlsx"));        // 动作词前面的 data.csv 是输入
        files("summary.md",from("读取 a.md 并总结要点写入 summary.md"));
        files("a.md,b.md",from("生成 a.md 和 b.md 并核对内容"));
        files("report.md",from("生成 report.md 并验证结果"));
        files("parser.py",from("写 parser.py 处理 data.csv"));            // 动作词后面遇到输入类的词就停
        files("notes.md",from("把结果保存到 C:\\out\\notes.md"));
        files("readme.md",from("创建 docs/README.md"));
        files("b.xlsx",from("把 a.csv 转成 b.xlsx"));
        files("报表.xlsx",from("生成报表.xlsx"));
        files("a.md",from("写一个a.md"));                       // 动作词和文件名之间的量词不是文件名
        files("report.xlsx",from("生成名为report.xlsx，内容自定"));
        files("notes.md",from("写一份说明 notes.md"));
        files("report.xlsx",from("create the report.xlsx"));
        files("a.md,b.md,diff.md",from("生成 a.md 和 b.md 的区别对比 diff.md"));   // 「区别」不是取消
    }

    @Test public void nothingIsInventedWhenNoFileIsNamed() {
        for(String goal:new String[]{"总结 a.md 的要点","生成一份报告","修改 app.py 里的 bug","不要修改原始数据",
                "修复登录 bug 并编写测试","你好","解释一下 a.md 的结构"})
            files("",from(goal));
        assertTrue(from("你好").isEmpty());
        assertFalse(from("修复登录 bug 并编写测试").isEmpty());
    }

    /** 问做法的不是要文件：问到的文件名、测试不算（分几部分回答的数量留着；补充里点名的照算） */
    @Test public void aQuestionAboutHowToMakeSomethingAsksForNoFile() {
        for(String goal:new String[]{"如何生成报告.xlsx？","怎么写 unit tests？","如何生成 a.md 和 b.md 并核对内容？"})
            files("",from(goal));
        assertFalse(from("如何生成报告.xlsx？").tests);assertFalse(from("怎么写 unit tests？").tests);
        assertTrue(from("如何生成报告.xlsx？").isEmpty());
        assertEquals(3,from("分三项解释，不要修改文件").parts);
        files("报告.xlsx",from("生成报告.xlsx"));                                    // 同一个文件名，要操作的就是交付物
        files("report.xlsx",from("如何生成报告.xlsx？","那帮我生成 report.xlsx"));   // 问着问着让人做了：补充里点名的照算
    }

    // ---------- 取消、换范围、追加 ----------

    @Test public void cancelledFilesDropOutAndAScopeReplacementStartsOver() {
        files("",from("生成 b.md，不用生成 b.md 了"));
        files("a.md",from("生成 a.md 和 b.md","b.md 先不用管"));
        files("a.md",from("生成 a.md 和 b.md","b.md 不要了"));
        files("a.md",from("generate a.md and b.md","skip b.md for now"));
        files("c.md",from("生成 a.md 和 b.md","改为只生成 c.md"));           // 用户换了范围：之前的清单作废
        files("a.md,b.md,c.md",from("生成 a.md","另外生成 b.md 和 c.md"));  // 追加式补充：累加
        files("b.md",from("生成 b.md",null,""));
    }

    // ---------- 明确要的测试 ----------

    @Test public void onlyAnExplicitTestRequirementCounts() {
        for(String goal:new String[]{"修复登录 bug 并编写测试","重构 parser.py，单元测试也要补","写两个脚本并写测试",
                "fix the parser and add unit tests","测试通过后生成 report.md"})
            assertTrue("「"+goal+"」",from(goal).tests);
        for(String goal:new String[]{"输出测试报告","根据测试计划生成 report.md","分析单元测试覆盖率并生成报告",
                "测试一下生成的 report.md","生成 report.md 并核对内容","读取 a.md 并总结"})
            assertFalse("「"+goal+"」",from(goal).tests);
        files("",from("重构 parser.py，单元测试也要补"));
    }

    // ---------- 数量：只记下来给核验器看，程序不按数量硬卡 ----------

    @Test public void countsAreRecordedButNotInvented() {
        DeliverableContract three=from("生成三个文件");
        assertEquals(3,three.fileCount);files("",three);assertEquals(0,three.parts);
        assertEquals(2,from("生成 a.md 和 b.md，一共两个文件").fileCount);
        assertEquals(0,from("生成一个文件").fileCount);       // 「一个」不算数量要求
        assertEquals(0,from("不用生成三个文件").fileCount);   // 取消了的不算
        assertEquals(2,from("写两个脚本并写测试").fileCount);
        assertEquals(0,from("生成 a.md 和 b.md").fileCount);  // 没说数量就是没说
    }

    @Test public void answerPartsAreRecognisedInChineseAndEnglish() {
        assertEquals(3,from("分三项解释，不要修改文件").parts);
        assertEquals(3,from("回答分成 3 个部分").parts);
        assertEquals(2,from("从两个方面分析").parts);
        assertEquals(3,from("in three parts explain the design").parts);
        assertEquals(0,from("分点说明").parts);
        assertEquals(0,from("给出一个要点").parts);
        files("",from("分三项解释，不要修改文件"));
        assertEquals(3,DeliverableContract.numeral("三"));assertEquals(10,DeliverableContract.numeral("十"));
        assertEquals(7,DeliverableContract.numeral("seven"));assertEquals(12,DeliverableContract.numeral("12"));
        assertEquals(0,DeliverableContract.numeral("几"));
    }
}
