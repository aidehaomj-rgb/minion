package com.minion.core.agent;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ReplyHeuristicsDependencyTest {
    @Test public void onlyExplicitHardBlocksWaitForTheUser() {
        assertTrue(ReplyHeuristics.hasConcreteHumanDependency("缺少源文件，请上传后才能继续。", ""));
        assertTrue(ReplyHeuristics.hasConcreteHumanDependency("请上传需要核对的证据材料文件。", ""));
        assertTrue(ReplyHeuristics.hasConcreteHumanDependency("权限不足，请授权后才能继续。", "权限不足"));
        assertTrue(ReplyHeuristics.hasConcreteHumanDependency(
                "报告已生成。要导入生产库，请提供账号密码。", ""));
    }

    @Test public void politeFollowUpsAndCompletedDeliveryDoNotPause() {
        assertTrue(AgentLoop.looksLikeInterimAnswer("我继续核对全表。"));
        assertFalse(ReplyHeuristics.hasConcreteHumanDependency("文件已完成，请确认结果。", ""));
        assertFalse(ReplyHeuristics.hasConcreteHumanDependency("如需进一步分析，请确认是否继续。", ""));
        assertFalse(ReplyHeuristics.hasConcreteHumanDependency(
                "已完成。" + AgentLoop.TASK_COMPLETE_MARKER, ""));
    }

    /** 2026-12-01 审查：单独成句、但对象不在固定名词表里的明确请求，以前被“已生成/已完成”的收尾短路当成已交付 */
    @Test public void aStandaloneRequestForMaterialBlocksEvenAfterDeliveredWork() {
        assertTrue(ReplyHeuristics.hasConcreteHumanDependency("方案已生成。请补充项目的验收标准。", ""));
        assertTrue(ReplyHeuristics.hasConcreteHumanDependency("清单已生成。请上传原始记录。", ""));
        assertTrue(ReplyHeuristics.hasConcreteHumanDependency("三个方案已生成。请选择其一。", ""));
        // 逗号连着的礼貌性收尾仍不算等待
        assertFalse(ReplyHeuristics.hasConcreteHumanDependency("报告已生成，请确认结果。", ""));
        assertFalse(ReplyHeuristics.hasConcreteHumanDependency("已完成全部修改，如需修改配置请选择对应选项。", ""));
        assertFalse(ReplyHeuristics.hasConcreteHumanDependency("报告已生成。如需调整请告诉我。", ""));
    }
}
