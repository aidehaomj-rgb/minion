package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static com.minion.core.agent.AutomationGrants.DELIVER;
import static org.junit.Assert.*;

/**
 * W14 计划任务的扩展授权在两道闸上各认一次：执行守卫决定计划任务回合里这个调用能不能执行，
 * 确认门决定要不要问用户。两道闸都只放行授权范围内的；deny 规则压过授权；回合结束两边都清掉。
 */
public class ScheduledGrantTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path root, deliver;

    @Before public void directories() throws Exception {
        root = tmp.newFolder("project").toPath();
        deliver = Files.createDirectories(root.resolve("deliver"));
        Files.createDirectories(root.resolve("other"));
    }

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private static JsonObject write(String outputPath) { return args("{\"action\":\"docx_report\",\"outputPath\":\"" + outputPath + "\"}"); }

    /** 假的 Document：读动作不带 outputPath；写动作把一句话落进 outputPath（真的工具同样只许写工作区内） */
    private static Tool document(final Path projectRoot) {
        return new Tool() {
            @Override public String name() { return "Document"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isReadOnly(JsonObject args) { return !args.has("outputPath"); }
            @Override public boolean isHighRisk(JsonObject args) { return args.has("outputPath"); }
            @Override public ToolResult execute(JsonObject args) {
                if (!args.has("outputPath")) return ToolResult.success("read");
                try {
                    Path out = com.minion.core.tools.PathsGuard.resolve(projectRoot.toString(), args.get("outputPath").getAsString());
                    if (!com.minion.core.tools.PathsGuard.inside(projectRoot.toString(), out)) return ToolResult.error("路径在工作路径之外，已拒绝");
                    Files.createDirectories(out.getParent());
                    Files.write(out, "日报".getBytes(StandardCharsets.UTF_8));
                    return ToolResult.success("written " + out.getFileName());
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }
        };
    }

    // ---------- 执行守卫 ----------

    @Test public void guardLetsAScheduledTurnWriteDocumentsOnlyInsideTheDeliveryDirectory() throws Exception {
        ToolExecutionGuard guard = new ToolExecutionGuard(new Workspace(root.toString()), false);
        guard.scheduledReadOnly(new HashSet<String>(Arrays.asList("Read", "Document")));
        Tool doc = document(root);
        assertTrue("读动作照旧", guard.execute(doc, args("{\"action\":\"docx_read\",\"path\":\"src/a.docx\"}")).ok);
        assertFalse("没有授权：计划任务回合里写不了", guard.execute(doc, write("deliver/日报.md")).ok);

        guard.scheduledGrant(Collections.singletonList(DELIVER), deliver, root);
        assertTrue(guard.execute(doc, write("deliver/日报.md")).ok);
        assertEquals("日报", read(root.resolve("deliver/日报.md")));
        ToolResult outside = guard.execute(doc, write("other/日报.md"));
        assertFalse(outside.ok);
        assertTrue(outside.output, outside.output.contains("计划任务不允许此工具动作"));
        assertFalse("被拦的调用没有执行", Files.exists(root.resolve("other/日报.md")));

        guard.scheduledReadOnly(new HashSet<String>(Arrays.asList("Read", "Document")));   // 不先 clearScheduled，直接开下一回合
        assertFalse("开新回合时上一回合的授权不跟过来", guard.execute(doc, write("deliver/再来一份.md")).ok);
        assertFalse(Files.exists(root.resolve("deliver/再来一份.md")));

        guard.scheduledGrant(Collections.singletonList(DELIVER), deliver, root);
        guard.clearScheduled();
        guard.scheduledReadOnly(new HashSet<String>(Arrays.asList("Read", "Document")));
        assertFalse("回合结束授权清掉：再开回合也是只读", guard.execute(doc, write("deliver/再来一份.md")).ok);
        assertFalse(Files.exists(root.resolve("deliver/再来一份.md")));
    }

    @Test public void guardKeepsTheReadonlyWhitelistForEverythingElse() throws Exception {
        ToolExecutionGuard guard = new ToolExecutionGuard(new Workspace(root.toString()), false);
        guard.scheduledReadOnly(new HashSet<String>(Arrays.asList("Document")));
        guard.scheduledGrant(Arrays.asList(DELIVER, AutomationGrants.DATABASE, AutomationGrants.SEARCH), deliver, root);
        Tool shell = new Tool() {
            @Override public String name() { return "Bash"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ran"); }
        };
        assertFalse("授权里没有的东西（执行命令）照旧拦", guard.execute(shell, args("{\"command\":\"dir\"}")).ok);
        Tool read = new Tool() {
            @Override public String name() { return "Read"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isReadOnly(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        };
        assertFalse("不在只读清单里的工具，即使它自己说是只读的，也不因为授权放行", guard.execute(read, new JsonObject()).ok);
    }

    // ---------- 确认门 ----------

    /** 问了也没人答（无人值守的那种门）：记录问过什么，一律拒绝 */
    private static class NobodyThere implements ConfirmUi {
        final List<String> asked = new ArrayList<String>();
        @Override public Decision ask(String message) { asked.add(message); return Decision.REJECT; }
    }

    @Test public void gateStopsAskingOnlyForCallsInsideTheGrant() throws Exception {
        NobodyThere ui = new NobodyThere();
        ConfirmGate gate = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), ui);
        Tool doc = document(root);
        assertFalse("没有授权：问了也没人答，拒绝", gate.check(doc, write("deliver/日报.md")));
        assertEquals(1, ui.asked.size());

        gate.setScheduledGrant((name, args) -> AutomationGrants.covers(Collections.singletonList(DELIVER), deliver, root, name, args));
        assertTrue("授权范围内的调用不再惊动用户", gate.check(doc, write("deliver/日报.md")));
        assertTrue("读动作本来就不问", gate.check(doc, args("{\"action\":\"docx_read\",\"path\":\"src/a.docx\"}")));
        assertEquals("还是只问过那一次", 1, ui.asked.size());
        assertFalse("授权范围外的照旧要问", gate.check(doc, write("other/日报.md")));
        assertEquals(2, ui.asked.size());

        gate.setScheduledGrant(null);
        assertFalse("回合结束清掉之后又回到要问", gate.check(doc, write("deliver/日报.md")));
        assertEquals(3, ui.asked.size());

        JsonArray deny = new JsonArray();
        JsonObject rule = new JsonObject();
        rule.addProperty("behavior", "deny");
        rule.addProperty("tool", "Document");
        deny.add(rule);
        gate.applySessionPermissionUpdates(deny);
        gate.setScheduledGrant((name, args) -> AutomationGrants.covers(Collections.singletonList(DELIVER), deliver, root, name, args));
        assertFalse("deny 规则压过授权", gate.check(doc, write("deliver/日报.md")));
        assertEquals("deny 不问", 3, ui.asked.size());
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
