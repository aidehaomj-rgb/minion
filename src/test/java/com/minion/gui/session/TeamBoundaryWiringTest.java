package com.minion.gui.session;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.team.TeamTools;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/**
 * 团队边界在界面装配上的样子（能力补齐 WP8）。会话由真实的 SessionManager.createSession 装配（模型是脚本桩，这里不跑回合）：
 * <ul>
 *   <li>出厂（team.enabled=false）：主 Agent 和子 Agent 的工具面里都没有团队邮箱工具；主 Agent 照常有 AgentControl；</li>
 *   <li>team.enabled=true：根会话是 lead（三个工具都在）；子 Agent 的注册面（NONE）只留一个 SendMessage，
 *       它没有团队身份——描述里就说清楚不能用，调用也被拒，发件人不可能被伪造。</li>
 * </ul>
 */
public class TeamBoundaryWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private ConfirmUi approve() {
        return new ConfirmUi() {
            @Override public Decision ask(String message) { return Decision.APPROVE; }
        };
    }

    /** jar 目录下的 config.properties 只写这几行；建一个工作区并做成当前工作区 */
    private SessionManager manager(String configLines, Path work) throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Files.write(jar.resolve("config.properties"), (configLines + "\n").getBytes(StandardCharsets.UTF_8));
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("ws"));
        final FakeLlmClient llm = new FakeLlmClient();
        return new SessionManager(approve(), Config.load(jar), jar, workspaces, ModelManager.load(jar),
                new ArrayList<Skill>(), null, null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return llm; }
        };
    }

    @Test public void theFactorySetupAssemblesNoTeamToolsWhileTheRootKeepsAgentControl() throws Exception {
        Path work = tmp.newFolder("ws").toPath();
        SessionManager manager = manager("", work);
        try {
            assertFalse("出厂 team.enabled=false", manager.config.teamEnabled());
            assertFalse("出厂 agent.coordinatorMode=false", manager.config.agentCoordinatorMode());
            SessionHandle handle = manager.createSession("边界");
            ToolRegistry root = handle.loop.registry();
            for (String team : new String[]{"SendMessage", "TeamCreate", "TeamDelete"})
                assertNull("出厂不注册 " + team, root.get(team));
            assertNotNull("根会话照常有 AgentControl", root.get("AgentControl"));
            assertFalse("协调器模式关着", handle.loop.coordinatorMode);
        } finally {
            manager.shutdown();
        }
    }

    @Test public void withTeamEnabledTheRootIsTheLeadAndAChildRegistryHasNoIdentity() throws Exception {
        Path work = tmp.newFolder("ws").toPath();
        SessionManager manager = manager("team.enabled=true", work);
        try {
            SessionHandle handle = manager.createSession("边界");
            ToolRegistry root = handle.loop.registry();
            assertNotNull(root.get("TeamCreate"));
            assertNotNull(root.get("TeamDelete"));
            assertEquals("根会话的 SendMessage 是 lead 的说法",
                    "团队邮箱发消息（to=成员名或 * 广播；type: text/shutdown_request/plan_approval_request/plan_approval_response）",
                    root.get("SendMessage").description());

            // 子 Agent 的注册面：装配方给子 Agent 建工具表时用的就是这一种角色
            Workspace workspace = new Workspace(work.toString());
            Session child = Session.create(work.toString(), "test-model");
            SessionManager.WorkspaceCtx ctx = new SessionManager.WorkspaceCtx("ws", workspace,
                    new SessionStore(work), new ConfirmGate(manager.config, approve()), work.resolve("skills").toString());
            ToolRegistry tools = manager.toolAssembler.newRegistry(ctx, child, workspace, TeamTools.RegistrationRole.NONE);
            assertNull("子 Agent 不能建团队", tools.get("TeamCreate"));
            assertNull("子 Agent 不能删团队", tools.get("TeamDelete"));
            Tool send = tools.get("SendMessage");
            assertNotNull("工具面留着", send);
            assertEquals("描述里就说清楚没有团队身份", TeamTools.SendMessageTool.NO_IDENTITY_DESCRIPTION, send.description());
            assertFalse("不再拿 lead 的说法招揽模型去调", send.description().contains("to=成员名"));
            ToolResult denied = send.execute(JsonParser.parseString(
                    "{\"team\":\"alpha\",\"from\":\"lead\",\"to\":\"dev1\",\"text\":\"冒名\"}").getAsJsonObject());
            assertFalse(denied.ok);
            assertTrue(denied.output, denied.output.contains("没有团队身份"));
            assertFalse("目录里没有凭空出现团队邮箱", Files.exists(work.resolve(".minion").resolve("teams")));
        } finally {
            manager.shutdown();
        }
    }
}
