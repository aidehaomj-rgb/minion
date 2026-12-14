package com.minion.core.team;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** SendMessage 的类型校验与高危判定（2026-12-01 审查） */
public class TeamToolsTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject args(String json) {
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }

    /** shutdown_request 会让成员当场停掉：按高危走确认；其它类型与缺省 text 不是 */
    @Test public void shutdownRequestIsHighRiskAndOtherTypesAreNot() {
        TeamTools.SendMessageTool send = new TeamTools.SendMessageTool(tmp.getRoot().toString());
        assertTrue(send.isHighRisk(args("{\"type\":\"shutdown_request\"}")));
        assertTrue(send.isHighRisk(args("{\"type\":\"Shutdown_Request\"}")));
        assertTrue(send.isHighRisk(args("{\"type\":\" SHUTDOWN_REQUEST \"}")));
        assertFalse(send.isHighRisk(args("{\"type\":\"text\"}")));
        assertFalse(send.isHighRisk(args("{\"type\":\"plan_approval_request\"}")));
        assertFalse(send.isHighRisk(args("{}")));
        assertFalse(send.isHighRisk(args("{\"type\":\"\"}")));
    }

    /** 类型写错以前照常投递：成员把它当普通消息跑一轮，并不会停。现在拒绝并列出可用类型 */
    @Test public void unknownTypeIsRejectedInsteadOfBeingDeliveredAsText() throws Exception {
        String workDir = tmp.getRoot().toString();
        assertTrue(new TeamTools.TeamCreateTool(workDir)
                .execute(args("{\"team\":\"alpha\",\"members\":[\"lead\",\"dev1\"]}")).ok);
        TeamMailbox mailbox = new TeamMailbox(TeamTools.teamsRoot(workDir), "alpha");
        TeamTools.SendMessageTool send = new TeamTools.SendMessageTool(workDir);
        for (String bad : new String[]{"shutdown", "stop", "SHUTDOWN", "通知"}) {
            ToolResult rejected = send.execute(args("{\"team\":\"alpha\",\"from\":\"lead\",\"to\":\"dev1\",\"type\":\""
                    + bad + "\",\"text\":\"收工\"}"));
            assertFalse(bad, rejected.ok);
            assertTrue(rejected.output, rejected.output.contains("type 不支持"));
            assertTrue(rejected.output, rejected.output.contains("shutdown_request"));
        }
        assertTrue(mailbox.inboxSnapshot("dev1").isEmpty());   // 一条都没投出去
        // 大小写不规范但语义正确的类型照常投递，落盘的是规范名
        assertTrue(send.execute(args("{\"team\":\"alpha\",\"from\":\"lead\",\"to\":\"dev1\","
                + "\"type\":\"Shutdown_Request\",\"text\":\"收工\"}")).ok);
        assertEquals("shutdown_request", mailbox.inboxSnapshot("dev1").get(0).type);
        // 空白类型按 text
        assertTrue(send.execute(args("{\"team\":\"alpha\",\"from\":\"lead\",\"to\":\"dev1\","
                + "\"type\":\"  \",\"text\":\"进度\"}")).ok);
        assertEquals("text", mailbox.inboxSnapshot("dev1").get(1).type);
    }

    /** 2026-12-03：from 只能是 lead（本工具只有主 Agent 能调），不能冒用成员名；省略 from 等同 lead */
    @Test public void senderMustBeTheLeadAndCannotBeSpoofed() throws Exception {
        String workDir = tmp.getRoot().toString();
        assertTrue(new TeamTools.TeamCreateTool(workDir)
                .execute(args("{\"team\":\"alpha\",\"members\":[\"lead\",\"dev1\"]}")).ok);
        TeamMailbox mailbox = new TeamMailbox(TeamTools.teamsRoot(workDir), "alpha");
        TeamTools.SendMessageTool send = new TeamTools.SendMessageTool(workDir);
        ToolResult spoofed = send.execute(args("{\"team\":\"alpha\",\"from\":\"dev1\",\"to\":\"lead\",\"text\":\"冒名\"}"));
        assertFalse(spoofed.ok);
        assertTrue(spoofed.output, spoofed.output.contains("lead"));
        assertTrue(mailbox.inboxSnapshot("lead").isEmpty());
        assertTrue(send.execute(args("{\"team\":\"alpha\",\"to\":\"dev1\",\"text\":\"省略 from\"}")).ok);
        assertEquals("lead", mailbox.inboxSnapshot("dev1").get(0).from);
        assertTrue(send.execute(args("{\"team\":\"alpha\",\"from\":\"LEAD\",\"to\":\"dev1\",\"text\":\"大小写\"}")).ok);
        assertEquals("lead", mailbox.inboxSnapshot("dev1").get(1).from);
        assertFalse("from 不再是必填", send.schema().getAsJsonArray("required").toString().contains("from"));
    }

    @Test public void onlyLeadRegistrationExposesManagementTools() throws Exception {
        String workDir = tmp.getRoot().toString();
        assertTrue(new TeamTools.TeamCreateTool(workDir)
                .execute(args("{\"team\":\"roles\",\"members\":[\"lead\",\"dev1\"]}")).ok);

        com.minion.core.tools.ToolRegistry lead = new com.minion.core.tools.ToolRegistry();
        TeamTools.register(lead, workDir, null, TeamTools.RegistrationRole.LEAD);
        assertNotNull(lead.get("TeamCreate"));
        assertNotNull(lead.get("TeamDelete"));
        assertTrue(lead.get("SendMessage").execute(args(
                "{\"team\":\"roles\",\"to\":\"dev1\",\"text\":\"lead 消息\"}")).ok);

        com.minion.core.tools.ToolRegistry child = new com.minion.core.tools.ToolRegistry();
        TeamTools.register(child, workDir, null, TeamTools.RegistrationRole.NONE);
        assertNull("普通结构化子 Agent 不能创建团队", child.get("TeamCreate"));
        assertNull("普通结构化子 Agent 不能删除团队", child.get("TeamDelete"));
        ToolResult denied = child.get("SendMessage").execute(args(
                "{\"team\":\"roles\",\"to\":\"dev1\",\"text\":\"冒用 lead\"}"));
        assertFalse(denied.ok);
        assertTrue(denied.output, denied.output.contains("没有团队身份"));
        assertEquals(1, new TeamMailbox(TeamTools.teamsRoot(workDir), "roles").inboxSnapshot("dev1").size());
    }

    /** 能力补齐 WP8：工具描述按注册面选——没有团队身份的那一份在描述里就说清楚不能用，不再拿 lead 的说法招揽模型去调 */
    @Test public void theDescriptionFollowsTheRegisteredRole() {
        String workDir = tmp.getRoot().toString();
        String lead = new TeamTools.SendMessageTool(workDir, null, "lead").description();
        String member = new TeamTools.SendMessageTool(workDir, null, "dev1").description();
        assertEquals(lead, member);
        assertTrue(lead, lead.contains("to=成员名"));
        String none = new TeamTools.SendMessageTool(workDir, null, null).description();
        assertEquals(TeamTools.SendMessageTool.NO_IDENTITY_DESCRIPTION, none);
        assertTrue(none, none.contains("没有团队身份") && none.contains("不能用"));
        assertFalse(none, none.contains("to=成员名"));
        assertEquals("省略身份 = 没有身份", none, new TeamTools.SendMessageTool(workDir, null, "  ").description());
    }
}
