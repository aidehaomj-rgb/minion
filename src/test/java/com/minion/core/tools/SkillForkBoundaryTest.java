package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.team.TeamTools;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * 技能 fork 的工具面（能力补齐 WP8）。fork 一律不拿编排类工具（skill / task / agentcontrol）——那会绕过技能声明的工具面。
 * 团队邮箱工具是同一类：fork 里拿到的是主 Agent 的 lead 身份，白名单里写了它，就能以主 Agent 的名义发团队邮件
 * （shutdown_request 会让一个成员当场停掉）。以前只剥前三样。
 */
public class SkillForkBoundaryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 一个只报名字的工具 */
    private static Tool named(final String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public JsonObject schema() { return SchemaGenerator.objectSchema(name, new String[0], new String[0]); }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success(name); }
        };
    }

    @Test public void aForkNeverGetsTheTeamMailboxToolsEvenWhenTheSkillWhitelistsThem() {
        String workDir = tmp.getRoot().toString();
        ToolRegistry assembled = new ToolRegistry();
        assembled.register(named("Read"));
        assembled.register(named("Write"));
        assembled.register(named("Task"));
        assembled.register(named("AgentControl"));
        assembled.register(new TeamTools.TeamCreateTool(workDir));
        assembled.register(new TeamTools.TeamDeleteTool(workDir));
        assembled.register(new TeamTools.SendMessageTool(workDir, null, "lead"));

        ToolRegistry fork = SkillTool.forkRegistry(assembled,
                Arrays.asList("read", "SendMessage", "TeamCreate", "TeamDelete", "Write", "task", "agentcontrol"));
        assertNotNull("白名单里的普通工具照给", fork.get("Read"));
        assertNotNull(fork.get("Write"));
        for (String orchestration : Arrays.asList("SendMessage", "TeamCreate", "TeamDelete", "Task", "AgentControl"))
            assertNull("fork 不拿编排类工具: " + orchestration, fork.get(orchestration));
    }

    /** 没写白名单的默认 fork 只有三个读工具：团队邮箱工具本来就不在，这里钉住默认面没有变 */
    @Test public void theDefaultForkStaysReadOnly() {
        String workDir = tmp.getRoot().toString();
        ToolRegistry assembled = new ToolRegistry();
        assembled.register(named("Read"));
        assembled.register(named("Glob"));
        assembled.register(named("Grep"));
        assembled.register(new TeamTools.SendMessageTool(workDir, null, "lead"));
        ToolRegistry fork = SkillTool.forkRegistry(assembled, java.util.Collections.<String>emptyList());
        assertEquals(3, fork.all().size());
        assertNull(fork.get("SendMessage"));
    }
}
