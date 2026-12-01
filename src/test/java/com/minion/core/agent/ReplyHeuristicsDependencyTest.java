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
}
