package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.team.TeamTools;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 协调器分工段的最后一句跟着实际注册的工具面走（能力补齐 WP8）。
 * 以前不分场合一律写「用 SendMessage 续用同一 worker」——团队开关关着（出厂）或无界面上根本没有这个工具，模型照着做只会得到「工具不存在」。
 * 真实的 AgentLoop + 脚本模型，看的是真正发给模型的请求。
 */
public class CoordinatorPromptSurfaceTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private AgentLoop loop(FakeLlmClient llm, ToolRegistry registry) {
        Path root = tmp.getRoot().toPath();
        Workspace workspace = new Workspace(root.toString());
        return new AgentLoop(llm, registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, workspace, Session.create(workspace.workDir(), "test-model"));
    }

    /** 跑一个回合，返回发给模型的请求里「[协调器模式]」那一段（到段尾为止）；没出现返回 null */
    private static String coordinatorSection(FakeLlmClient llm) {
        for (FakeLlmClient.RequestRecord record : llm.requests)
            for (Message message : record.messages) {
                if (message.content == null) continue;
                int at = message.content.indexOf("[协调器模式]");
                if (at >= 0) {
                    String rest = message.content.substring(at);
                    int end = rest.indexOf("]]>");
                    return end < 0 ? rest : rest.substring(0, end);
                }
            }
        return null;
    }

    private static String runAndGetSection(FakeLlmClient llm, AgentLoop loop) {
        llm.addTurn("完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("整理一份清单");
        return coordinatorSection(llm);
    }

    /** 出厂、无界面：没有团队邮箱工具，失败处理指向 AgentControl 的子任务动作，不提 SendMessage；动作名和参数都要是 AgentControl 真有、真认的 */
    @Test public void withoutTheTeamMailboxToolThePromptPointsAtTheChildActions() {
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = loop(llm, new ToolRegistry());
        loop.coordinatorMode = true;
        String section = runAndGetSection(llm, loop);
        assertNotNull("协调器模式开着就要有分工段", section);
        assertTrue(section, section.contains("worker 失败时" + AgentLoop.COORDINATOR_CHILD_FOLLOWUP));
        assertTrue(section, section.contains("child_cancel"));
        assertTrue("重试认的是协调队列的 stepId + attempt，不是 childId: " + section, section.contains("child_retry(stepId, attempt"));
        assertTrue("已返回的普通子 Agent 续跑是 child_continue: " + section, section.contains("child_continue(childId, note)"));
        assertFalse("child_retry 不认 childId: " + section, section.contains("child_retry(childId"));
        assertFalse("没有这个工具就不提它: " + section, section.contains("SendMessage"));
    }

    /** 提示词里点名的子任务动作必须真的在 AgentControl 的动作清单里（按整词比：child_resume_queue 不等于 child_resume） */
    @Test public void everyChildActionThePromptNamesIsOfferedByTheControlTool() throws Exception {
        AgentLoop loop = loop(new FakeLlmClient(), new ToolRegistry());
        com.minion.core.tools.AgentControlTool control=(com.minion.core.tools.AgentControlTool)loop.registry().get("AgentControl");
        JsonObject help=new JsonObject();help.addProperty("action","help");
        String disclosed=control.description()+control.execute(help).output;
        java.util.Set<String> offered = new java.util.HashSet<String>(
                java.util.Arrays.asList(disclosed.split("[^a-z_]+")));
        java.util.Set<String> named = new java.util.TreeSet<String>();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("child_[a-z_]+").matcher(AgentLoop.COORDINATOR_CHILD_FOLLOWUP);
        while (matcher.find()) named.add(matcher.group());
        assertEquals("点了重试、续跑、取消三样", new java.util.TreeSet<String>(java.util.Arrays.asList(
                "child_cancel", "child_continue", "child_retry")), named);
        for (String action : named) assertTrue("提示词点了 AgentControl 没有的动作 " + action, offered.contains(action));
    }

    /** 团队邮箱工具在（team.enabled=true）：措辞和以前逐字相同 */
    @Test public void withTheTeamMailboxToolThePromptKeepsTheTeamWording() {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new TeamTools.SendMessageTool(tmp.getRoot().toString(), null, "lead"));
        AgentLoop loop = loop(llm, registry);
        loop.coordinatorMode = true;
        String section = runAndGetSection(llm, loop);
        assertNotNull(section);
        assertTrue(section, section.contains("worker 失败时" + AgentLoop.COORDINATOR_TEAM_FOLLOWUP));
        assertFalse("有团队邮箱就不提子任务动作: " + section, section.contains("child_retry"));
    }

    /** 协调器模式关着（出厂）：整段都不出现 */
    @Test public void nothingAppearsWhileTheModeIsOff() {
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = loop(llm, new ToolRegistry());
        assertFalse("出厂是关的", loop.coordinatorMode);
        String section = runAndGetSection(llm, loop);
        assertNull("协调器模式关着就不该有分工段: " + section, section);
    }

    /** 判定只看注册表里真有的工具：注册表里没有 SendMessage 就算没有（AgentControl、Task 这些不算） */
    @Test public void theDecisionLooksOnlyAtWhatIsActuallyRegistered() {
        ToolRegistry registry = new ToolRegistry();
        AgentLoop loop = loop(new FakeLlmClient(), registry);
        assertTrue("构造时自己注册了编排类工具", registry.get("AgentControl") != null);
        assertEquals(AgentLoop.COORDINATOR_CHILD_FOLLOWUP, loop.coordinatorFollowup());
        registry.register(new TeamTools.SendMessageTool(tmp.getRoot().toString(), null, "lead"));
        assertEquals(AgentLoop.COORDINATOR_TEAM_FOLLOWUP, loop.coordinatorFollowup());
    }
}
