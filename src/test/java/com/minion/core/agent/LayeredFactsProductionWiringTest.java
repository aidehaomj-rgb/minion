package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.context.LayeredCompactor;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmWaitRegistry;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * P1-3 生产接线：分层压缩的「授权已收回 / 待确认 / 否定要求」取自真实生产状态（会话权限模式、会话层拒绝规则、
 * 正在等用户的确认登记、任务状态），经生产压缩入口 compressSnapshot + adoptCompaction 落到强事实区；
 * 不手工 setExtraLayeredFacts，也不往动作账本塞属性。
 */
public class LayeredFactsProductionWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static String factBlock(List<Message> messages) {
        for (Message m : messages)
            if (m.content != null && m.content.startsWith(LayeredCompactor.FACT_BLOCK_HEADER)) return m.content;
        return "";
    }

    /** 取某个 § 小节的正文（到下一条以 § 开头的行为止；节与节之间的空行不算）。 */
    private static String section(String block, String title) {
        StringBuilder sb = new StringBuilder();
        boolean in = false;
        for (String line : block.split("\n")) {
            if (line.startsWith("§")) {
                if (in) break;
                in = line.startsWith(title);
                continue;
            }
            if (in && !line.isEmpty()) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    @Test public void productionCompactionCarriesTheLivePermissionAndPendingConfirmState() throws Exception {
        Path dir = tmp.newFolder().toPath();
        Config config = Config.load(dir);
        config.set("context.layeredCompaction.enabled", "true");   // 2.4.35 起默认开，这里显式开启
        FakeLlmClient llm = new FakeLlmClient();
        Session session = Session.create(dir.toString(), "test-model");
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.REJECT));
        ContextManager cm = new ContextManager(200000, 0.8, 24, llm, 0);
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(dir.resolve("project.md").toString()),
                confirm, ui, cm, new Workspace(dir.toString()), session);
        assertTrue(cm.layeredCompactionEnabled());
        session.taskState.begin("整理季度报表", true);
        // 更早的一条用户补充带着否定要求，对应的消息早已被压掉；最新一条补充的原文还在历史里（采纳闸要求它在场）
        session.taskState.guidance.add("补充要求：严禁删除数据库里的任何表 NEG_FROM_TASKSTATE_MARK");
        session.taskState.guidance.add("开始整理");
        session.messages.add(Message.realUser("整理季度报表"));
        session.messages.add(Message.assistant("开始整理"));
        // 与生产 maybeAutoCompact 一致：压缩与采纳都直接作用在 session.messages 上（围栏票认的就是这份列表）
        List<Message> before = session.messages;
        assertTrue("压缩前没有在等的确认", ConfirmWaitRegistry.pendingFor(session.id) == 0);

        // 真实生产状态：用户把会话切到 plan 只读；宿主给本会话写了拒绝规则；一项高危确认正在等用户
        assertTrue(confirm.setSessionPermissionMode("plan"));
        JsonObject deny = new JsonObject();
        deny.addProperty("behavior", "deny"); deny.addProperty("tool", "Bash"); deny.addProperty("pattern", "rm -rf");
        JsonArray updates = new JsonArray(); updates.add(deny);
        confirm.applySessionPermissionUpdates(updates);
        ConfirmWaitRegistry.begin(session.id);
        try {
            List<Message> compacted = loop.compaction.compressSnapshot(before, false);
            assertTrue("生产采纳闸没有采纳: warnings=" + ui.warnings,
                    loop.compaction.adoptCompaction(before, compacted));
            String block = factBlock(session.messages);
            String revoked = section(block, "§被撤回的授权与审批");
            assertTrue("切到 plan 只读后压缩，强事实区要写明授权已收回: " + revoked, revoked.contains("PLAN"));
            assertTrue("会话层拒绝规则也是收回了的授权: " + revoked, revoked.contains("Bash"));
            String pending = section(block, "§待用户确认与审批事项");
            assertTrue("正在等用户的高危确认要留在强事实区: " + pending, pending.contains("1 项") && pending.contains("不得替用户批准"));
            assertTrue(section(block, "§否定性约束").contains("NEG_FROM_TASKSTATE_MARK"));
        } finally {
            ConfirmWaitRegistry.end(session.id);
        }

        // 状态变了强事实跟着变：确认已处理、切回默认模式 → 再压缩后不沿用上一代的现状行；拒绝规则还在，撤回事实保留
        confirm.clearSessionPermissionMode();
        String after = factBlock(loop.compaction.compressSnapshot(session.messages, false));
        String revokedAfter = section(after, "§被撤回的授权与审批");
        assertFalse(revokedAfter, revokedAfter.contains("PLAN"));
        assertTrue(revokedAfter, revokedAfter.contains("Bash"));
        assertEquals("（无）\n", section(after, "§待用户确认与审批事项"));
    }
}
