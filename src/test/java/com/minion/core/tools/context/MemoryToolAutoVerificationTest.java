package com.minion.core.tools.context;

import com.google.gson.JsonObject;
import com.minion.core.context.AutoDreamExtractor;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** 能力补齐 WP5：自动核验的记忆怎么撤销——记忆工具的 unverify 说得清撤的是哪一次自动核验 */
public class MemoryToolAutoVerificationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject args(String action, String id) {
        JsonObject a = new JsonObject();
        a.addProperty("action", action);
        if (id != null) a.addProperty("id", id);
        return a;
    }

    /** 列表里标得出哪几条是自动核验的；unverify 之后回报编号、条目回到待核验、不再召回；之后 list 标成已撤销 */
    @Test public void unverifyNamesTheAutoVerificationItRevokes() throws Exception {
        MemoryTool tool = new MemoryTool(new Workspace(tmp.getRoot().getPath()), null);
        ProjectMemoryStore store = new ProjectMemoryStore(tmp.getRoot().toPath());
        ProjectMemoryStore.Entry entry = store.proposeDreamCandidate("feedback", "回答先给结论，再给依据", "会话 s1", null, "依据", 0.95);
        ProjectMemoryStore.AutoVerification record = new ProjectMemoryStore.AutoVerification();
        record.id = java.util.UUID.randomUUID().toString();
        record.rule = AutoDreamExtractor.AUTO_APPROVE_RULE;
        store.autoVerify(entry.id, record);

        String listed = tool.execute(args("list", null)).output;
        assertTrue(listed, listed.contains("自动核验=" + record.id));
        assertTrue(listed, !listed.contains("已撤销"));
        assertEquals(1, store.verifiedIndex(10).size());

        ToolResult revoked = tool.execute(args("unverify", entry.id));
        assertTrue(revoked.ok);
        assertTrue(revoked.output, revoked.output.contains("自动核验 " + record.id + " 已撤销"));
        ProjectMemoryStore.Entry after = store.read(entry.id);
        assertFalse(after.verified);
        assertEquals(record.id, after.autoVerification.id);
        assertTrue(after.autoVerification.revokedAt > 0);
        assertTrue("撤销后不再召回", store.verifiedIndex(10).isEmpty());

        String again = tool.execute(args("list", null)).output;
        assertTrue(again, again.contains("自动核验=" + record.id + "（已撤销）"));
        ToolResult repeated = tool.execute(args("unverify", entry.id));
        assertTrue(repeated.ok);
        assertTrue(repeated.output, !repeated.output.contains("自动核验"));
    }

    /** 人工核验的条目没有自动核验记录：unverify 的回报里不多这一句 */
    @Test public void manuallyVerifiedEntriesDoNotMentionAnAutoVerification() throws Exception {
        MemoryTool tool = new MemoryTool(new Workspace(tmp.getRoot().getPath()), null);
        ProjectMemoryStore store = new ProjectMemoryStore(tmp.getRoot().toPath());
        String id = store.remember("project", "人工核对过的约定", "用户确认").id;
        tool.execute(args("verify", id));
        ToolResult revoked = tool.execute(args("unverify", id));
        assertTrue(revoked.ok);
        assertTrue(revoked.output, !revoked.output.contains("自动核验"));
        String listed = tool.execute(args("list", null)).output;
        assertTrue(listed, !listed.contains("自动核验="));
    }
}
