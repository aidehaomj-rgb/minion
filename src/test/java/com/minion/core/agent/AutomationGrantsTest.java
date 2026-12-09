package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.minion.core.agent.AutomationGrants.*;
import static org.junit.Assert.*;

/**
 * W14 计划任务的扩展授权：运行期只对“比只读多出来的那几类调用”放行，而且严格限定在授予的范围内；
 * 创建期出一张清单卡由用户点，只读 / 计划模式和 deny 规则照旧能把授权挡回去。
 */
public class AutomationGrantsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path root, deliver, other;

    @Before public void directories() throws Exception {
        root = tmp.newFolder("project").toPath();
        deliver = Files.createDirectories(root.resolve("deliver"));
        other = Files.createDirectories(root.resolve("other"));
    }

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private static JsonObject action(String action) { return args("{\"action\":\"" + action + "\"}"); }

    // ---------- 运行期：这次调用在不在授权范围里 ----------

    @Test public void databaseGrantCoversQueriesOnly() {
        List<String> grants = Collections.singletonList(DATABASE);
        assertTrue(covers(grants, null, root, "Database", action("query")));
        assertTrue(covers(grants, null, root, "Database", action("schema")));
        assertTrue(covers(grants, null, root, "Database", action("drivers")));
        assertFalse("execute 改数据：不在“只读查询”里", covers(grants, null, root, "Database", action("execute")));
        assertFalse("export 往工作区落文件：不在“只读查询”里", covers(grants, null, root, "Database", action("export")));
        assertFalse("别的授权管不着数据库", covers(Collections.singletonList(SEARCH), null, root, "Database", action("query")));
        assertFalse("没授权什么都不多放行", covers(Collections.<String>emptyList(), null, root, "Database", action("query")));
        assertFalse(covers(null, null, root, "Database", action("query")));
    }

    @Test public void searchGrantCoversSearchAndStatusNotRefresh() {
        List<String> grants = Collections.singletonList(SEARCH);
        assertTrue(covers(grants, null, root, "SiteSearch", action("search")));
        assertTrue(covers(grants, null, root, "SiteSearch", action("status")));
        assertFalse("refresh 要出去抓站：不在“检索”里", covers(grants, null, root, "SiteSearch", action("refresh")));
        assertFalse(covers(grants, null, root, "Database", action("query")));
    }

    @Test public void deliverGrantCoversDocumentsWrittenIntoTheDeliveryDirectoryOnly() {
        List<String> grants = Collections.singletonList(DELIVER);
        assertTrue("相对路径按调用方给的基准解析（对话的当前目录；这里就是项目根）", covers(grants, deliver, root, "Document",
                args("{\"action\":\"docx_report\",\"outputPath\":\"deliver/日报.docx\"}")));
        assertTrue("绝对路径也认", covers(grants, deliver, root, "Document",
                args("{\"outputPath\":\"" + deliver.resolve("日报.docx").toString().replace('\\', '/') + "\"}")));
        assertTrue(covers(grants, deliver, root, "Excel", args("{\"action\":\"patch_cells\",\"outputPath\":\"deliver/台账.xlsx\"}")));
        assertTrue(covers(grants, deliver, root, "OfflineDraft", args("{\"action\":\"mail\",\"outputPath\":\"deliver/邮件.eml\"}")));
        assertFalse("交付目录外面的不认", covers(grants, deliver, root, "Document", args("{\"outputPath\":\"other/日报.docx\"}")));
        assertFalse("借 .. 绕出去的不认", covers(grants, deliver, root, "Document", args("{\"outputPath\":\"deliver/../other/日报.docx\"}")));
        assertFalse("名字像而已（deliver2）不算在里面", covers(grants, deliver, root, "Document", args("{\"outputPath\":\"deliver2/日报.docx\"}")));
        assertFalse("没带产出路径的写动作不算“写交付目录”", covers(grants, deliver, root, "Document", args("{\"action\":\"docx_patch\",\"path\":\"src/a.docx\"}")));
        assertFalse("别的工具往交付目录里写也不行", covers(grants, deliver, root, "Write", args("{\"path\":\"deliver/说明.md\"}")));
        assertFalse("交付目录没了就不再放行", covers(grants, root.resolve("missing"), root, "Document", args("{\"outputPath\":\"deliver/日报.docx\"}")));
        assertFalse("没给交付目录的路径就不放行", covers(grants, null, root, "Document", args("{\"outputPath\":\"deliver/日报.docx\"}")));
    }

    /** 2026-12-10 审计 P1 #28：交付目录给得再大（比如以前存下来的项目根），.minion / .git 里面的产出也不放行 */
    @Test public void nothingInsideMinionOrGitIsEverCoveredByTheDeliveryGrant() {
        List<String> grants = Collections.singletonList(DELIVER);
        assertTrue(covers(grants, root, root, "Document", args("{\"outputPath\":\"deliver/日报.docx\"}")));
        assertFalse("程序自己的状态目录", covers(grants, root, root, "Document", args("{\"outputPath\":\".minion/settings.json\"}")));
        assertFalse("大小写不同的写法也一样", covers(grants, root, root, "Document", args("{\"outputPath\":\".MINION/settings.json\"}")));
        assertFalse("仓库内部目录", covers(grants, root, root, "Document", args("{\"outputPath\":\".GIT/config\"}")));
        assertFalse("交付目录里面再套一层也不行", covers(grants, deliver, root, "Document", args("{\"outputPath\":\"deliver/.minion/reliability/s1/jobs.json\"}")));
        assertTrue("正常产出照旧放行", covers(grants, deliver, root, "Document", args("{\"outputPath\":\"deliver/日报.docx\"}")));
        assertTrue("Sensitive 判断只看 base 到 path 之间的一段", !crossesSensitiveDir(deliver, deliver.resolve("日报.docx")));
        assertTrue(crossesSensitiveDir(root, root.resolve(".minion/git-worktrees/wt")));
        assertTrue("path 不在 base 里面时看整条路径", crossesSensitiveDir(root, root.resolve("..").resolve(".git").resolve("x")));
        assertTrue("没有基准就当越界", crossesSensitiveDir(null, root));
    }

    @Test public void recordProblemsAreReportedBeforeAnythingRuns() {
        assertNull(problem(Arrays.asList(DATABASE, DELIVER), "deliver"));
        assertNull(problem(Collections.<String>emptyList(), ""));
        assertTrue(problem(Collections.singletonList("shell.anything"), "").contains("不认识的扩展授权"));
        assertTrue(problem(Arrays.asList(DATABASE, DATABASE), "").contains("重复"));
        assertTrue(problem(Collections.singletonList(DELIVER), ""), problem(Collections.singletonList(DELIVER), "").contains("交付目录"));
        assertTrue("没选写交付目录却填了目录", problem(Collections.singletonList(DATABASE), "deliver").contains("不要填交付目录"));
        assertEquals("只读数据库查询、写交付目录里的文档（Document / Excel / OfflineDraft）", describe(Arrays.asList(DATABASE, DELIVER)));
        assertEquals("无", describe(Collections.<String>emptyList()));
    }

    // ---------- 创建期：一张清单卡 ----------

    /** 记下确认门问了什么；决定由测试给 */
    private static class RecordingUi implements ConfirmUi {
        final List<String> asked = new ArrayList<String>();
        volatile Decision answer = Decision.APPROVE;
        @Override public Decision ask(String message) { asked.add(message); return answer; }
    }

    private ConfirmGate gate(ConfirmUi ui) throws Exception {
        return new ConfirmGate(Config.load(tmp.newFolder("cfg-" + (configs++)).toPath()), ui);
    }

    private int configs;

    @Test public void oneCardListsEverythingTheJobWillBeAllowedToDo() throws Exception {
        RecordingUi ui = new RecordingUi();
        assertTrue(confirmWith(gate(ui), "每日日报", Arrays.asList(DATABASE, SEARCH, DELIVER), "deliver"));
        assertEquals("新建与编辑各授权一次只问这一张卡", 1, ui.asked.size());
        String card = ui.asked.get(0);
        assertTrue(card, card.startsWith("! 高危操作 自动化「每日日报」扩展授权：只读数据库查询、内网站点检索、写交付目录里的文档"));
        assertTrue(card, card.contains("交付目录：deliver"));
        assertTrue(card, card.contains("不再逐次确认"));
        assertEquals("AutomationGrant", CARD_TOOL);
    }

    @Test public void theUserCanSayNo() throws Exception {
        RecordingUi ui = new RecordingUi();
        ui.answer = ConfirmUi.Decision.REJECT;
        assertFalse(confirmWith(gate(ui), "每日日报", Collections.singletonList(DELIVER), "deliver"));
        assertFalse("没有门可问就不放行", confirmWith(null, "每日日报", Collections.singletonList(DELIVER), "deliver"));
        assertFalse("没授权没什么可确认", confirmWith(gate(ui), "每日日报", Collections.<String>emptyList(), "deliver"));
        assertEquals(1, ui.asked.size());
    }

    @Test public void aDenyRuleOnTheRealToolBlocksTheGrantWithoutAsking() throws Exception {
        RecordingUi ui = new RecordingUi();
        ConfirmGate gate = gate(ui);
        JsonArray deny = new JsonArray();
        JsonObject rule = new JsonObject();
        rule.addProperty("behavior", "deny");
        rule.addProperty("tool", "Document");
        deny.add(rule);
        gate.applySessionPermissionUpdates(deny);
        assertFalse("项目 / 本对话拒了 Document：交付目录的授权给不了", confirmWith(gate, "每日日报", Collections.singletonList(DELIVER), "deliver"));
        assertTrue("直接拒，不弹卡", ui.asked.isEmpty());
        assertFalse("几类授权里有一类被拒，整张就不给", confirmWith(gate, "每日日报", Arrays.asList(DATABASE, DELIVER), "deliver"));
        assertTrue(ui.asked.isEmpty());
    }

    @Test public void aReadOnlyConversationCannotHandOutGrants() throws Exception {
        RecordingUi ui = new RecordingUi();
        ConfirmGate gate = gate(ui);
        assertTrue(gate.setSessionPermissionMode("plan"));
        assertFalse("只读 / 计划模式的对话自己都不许写，更不能把写的权限授给计划任务", confirmWith(gate, "每日日报", Arrays.asList(DELIVER, DATABASE), "deliver"));
        assertTrue(ui.asked.isEmpty());
    }

    @Test public void aConversationThatAlreadySkipsConfirmsGetsNoCard() throws Exception {
        RecordingUi ui = new RecordingUi();
        ConfirmGate gate = gate(ui);
        assertTrue(gate.setSessionPermissionMode("full"));
        assertTrue("免确认模式的确认门照旧不出卡", confirmWith(gate, "每日日报", Collections.singletonList(DELIVER), "deliver"));
        assertTrue(ui.asked.isEmpty());
    }
}
