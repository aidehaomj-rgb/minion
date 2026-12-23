package com.minion.core.context;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.context.MemoryTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

/**
 * 总审返工 P1-4 生产接线：来源凭证的登记、召回核对、失效降核验都挂在 ProjectMemoryStore 的公开入口上
 * （召回统一经过 evaluated，索引更新经过 rebuildIndex，写入 rememberRule），记忆工具走同一条路。
 * 测试只调生产公开方法，不 new DualDomainMemoryService 的门面来绕过入口。
 */
public class DualDomainMemoryWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String RULE = "发布前必须跑全量回归";

    private static Path write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static List<String> ids(List<ProjectMemoryStore.Entry> entries) {
        List<String> out = new ArrayList<String>();
        for (ProjectMemoryStore.Entry e : entries) out.add(e.id);
        return out;
    }

    private static ProjectMemoryStore.Entry byId(List<ProjectMemoryStore.Entry> entries, String id) {
        for (ProjectMemoryStore.Entry e : entries) if (e.id.equals(id)) return e;
        return null;
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    @Test public void sourceChangeRemovesTheRuleFromEveryProductionRecallPathAndDowngradesIt() throws Exception {
        Path ws = tmp.newFolder().toPath();
        Path source = write(ws.resolve("docs/rules.md"), "发布之前要跑全量回归");
        ProjectMemoryStore store = new ProjectMemoryStore(ws);
        ProjectMemoryStore.Entry rule = store.rememberRule("project", RULE, "规范文档", "发布前回归", source, 1L, null);
        assertTrue(rule.verified);
        assertTrue(ids(store.verifiedIndex(6)).contains(rule.id));
        assertTrue(ids(store.search(RULE, 10)).contains(rule.id));
        assertTrue(ids(store.verifiedPool(50, new ProjectMemoryStore.Scope(), null)).contains(rule.id));
        assertTrue("派生索引里有这条规则", MemoryIndex.loadBounded(ws).contains(rule.id));

        // 来源文件改了：每条生产召回路径当场不再返回它
        write(source, "发布之前只跑冒烟");
        assertFalse(ids(store.verifiedIndex(6)).contains(rule.id));
        assertFalse(ids(store.search(RULE, 10)).contains(rule.id));
        assertFalse(ids(store.verifiedPool(50, new ProjectMemoryStore.Scope(), null)).contains(rule.id));
        assertFalse("新实例读同一个库也一样", ids(new ProjectMemoryStore(ws).search(RULE, 10)).contains(rule.id));
        // 已降核验，派生索引不再留旧结论
        assertFalse(store.read(rule.id).verified);
        ProjectMemoryStore.Entry shown = byId(store.list(), rule.id);
        assertFalse(shown.verified);
        assertEquals("changed", shown.state);
        assertFalse(MemoryIndex.loadBounded(ws).contains(rule.id));
    }

    @Test public void editingTheRuleTextItselfAlsoInvalidatesTheProvenance() throws Exception {
        Path ws = tmp.newFolder().toPath();
        Path source = write(ws.resolve("docs/rules.md"), "来源内容");
        ProjectMemoryStore store = new ProjectMemoryStore(ws);
        ProjectMemoryStore.Entry rule = store.rememberRule("project", RULE, "规范文档", "发布前回归", source, 1L, null);
        assertTrue(ids(store.verifiedIndex(6)).contains(rule.id));
        // 条目正文被改了，登记时的文本哈希对不上：来源凭证不再成立
        store.edit(rule.id, "发布前什么都不用跑", "手改");
        assertTrue(store.read(rule.id).text.equals("发布前什么都不用跑"));
        assertFalse(ids(store.verifiedIndex(6)).contains(rule.id));
        assertFalse("改过的条目被降核验", store.read(rule.id).verified);
    }

    @Test public void legacyEntriesWithoutProvenanceKeepTheirBehavior() throws Exception {
        Path ws = tmp.newFolder().toPath();
        ProjectMemoryStore store = new ProjectMemoryStore(ws);
        ProjectMemoryStore.Entry legacy = store.remember("decision", "旧记忆：接口统一走 JSON", "早期约定");
        assertFalse(legacy.verified);
        assertTrue(store.setVerified(legacy.id, true).verified);
        assertFalse("没有登记过来源凭证，就没有账本文件",
                Files.exists(ws.resolve(".minion").resolve("memory").resolve(DualDomainMemoryService.Ledger.fileName(false))));
        assertTrue(ids(store.verifiedIndex(6)).contains(legacy.id));
        assertTrue(ids(store.search("接口统一", 10)).contains(legacy.id));
        // 存量记忆旁边登记一条规则：旧记忆照常召回，规则按来源凭证管
        ProjectMemoryStore.Entry rule = store.rememberRule("project", RULE, "规范文档", "发布前回归",
                write(ws.resolve("docs/rules.md"), "来源内容"), 1L, null);
        List<String> index = ids(store.verifiedIndex(6));
        assertTrue(index.containsAll(Arrays.asList(legacy.id, rule.id)));
        assertEquals("排序沿用既有的「新条目在前」，不因带不带凭证而变", rule.id, index.get(0));
    }

    @Test public void workspaceScopedPersonalRuleIsOnlyRecalledForItsOwnWorkspace() throws Exception {
        Path appRoot = tmp.newFolder().toPath(), wsA = tmp.newFolder().toPath(), wsB = tmp.newFolder().toPath();
        Path source = write(appRoot.resolve("notes.md"), "个人笔记");
        ProjectMemoryStore personal = ProjectMemoryStore.global(appRoot);
        ProjectMemoryStore.Entry scoped = personal.rememberRule("user", "在甲项目里周报用中文", "团队约定", "周报语言", source, 1L, wsA, null);
        ProjectMemoryStore.Entry shared = personal.rememberRule("feedback", "回答要简洁", "用户纠正", "回答风格", source, 1L, null);

        assertTrue(ids(ProjectMemoryStore.global(appRoot).viewing(wsA).verifiedIndex(20)).contains(scoped.id));
        assertFalse("换了工作区还返回就是越权",
                ids(ProjectMemoryStore.global(appRoot).viewing(wsB).verifiedIndex(20)).contains(scoped.id));
        assertFalse("不知道是哪个工作区在问：按不合格算", ids(ProjectMemoryStore.global(appRoot).verifiedIndex(20)).contains(scoped.id));
        assertFalse(ids(ProjectMemoryStore.global(appRoot).viewing(wsB).search("周报", 10)).contains(scoped.id));
        // 个人共享的规则哪个工作区都能用
        assertTrue(ids(ProjectMemoryStore.global(appRoot).viewing(wsB).verifiedIndex(20)).contains(shared.id));
        assertTrue(ids(ProjectMemoryStore.global(appRoot).verifiedIndex(20)).contains(shared.id));
        // 显式传 Scope 也一样
        ProjectMemoryStore.Scope asA = new ProjectMemoryStore.Scope();
        asA.workspaceId = wsA.toRealPath().toString();
        assertTrue(ids(ProjectMemoryStore.global(appRoot).verifiedIndex(20, asA)).contains(scoped.id));
    }

    @Test public void sameRuleKeyKeepsOnlyTheLatestAndTheProjectDomainWinsOverPersonal() throws Exception {
        Path appRoot = tmp.newFolder().toPath(), wsA = tmp.newFolder().toPath(), wsB = tmp.newFolder().toPath();
        ProjectMemoryStore project = new ProjectMemoryStore(wsA);
        ProjectMemoryStore.Entry first = project.rememberRule("project", "周报先用英文写", "旧规范", "周报语言",
                write(wsA.resolve("docs/old.md"), "旧来源"), 1L, null);
        ProjectMemoryStore.Entry second = project.rememberRule("project", "周报先用中文写", "新规范", "周报语言",
                write(wsA.resolve("docs/new.md"), "新来源"), 1L, null);
        assertFalse(ids(project.search("周报先用英文写", 10)).contains(first.id));
        assertTrue(ids(project.search("周报先用中文写", 10)).contains(second.id));

        // 项目域已有同名规则：个人域的同名规则让位；没有项目规则的工作区照常拿到个人规则
        ProjectMemoryStore.Entry personalRule = ProjectMemoryStore.global(appRoot).rememberRule("user", "周报语言用个人习惯", "个人习惯",
                "周报语言", write(appRoot.resolve("note.md"), "个人来源"), 1L, null);
        assertFalse(ids(ProjectMemoryStore.global(appRoot).viewing(wsA).search("周报语言", 10)).contains(personalRule.id));
        assertTrue(ids(ProjectMemoryStore.global(appRoot).viewing(wsB).search("周报语言", 10)).contains(personalRule.id));
    }

    @Test public void sourceOutsideWorkspaceIsRejectedAndInsideIsJudgedByRealPath() throws Exception {
        Path ws = tmp.newFolder().toPath();
        Path outside = write(tmp.newFolder().toPath().resolve("outside.md"), "工作区外的文件");
        Path inside = write(ws.resolve("docs/rules.md"), "工作区内的文件");
        try {
            new ProjectMemoryStore(ws).rememberRule("project", RULE, "外部文件", "k", outside, 1L, null);
            fail("工作区外的文件不能当项目域规则的来源");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("工作区内"));
        }
        // 路径写法不同（短路径 / 长路径）但真实位置在工作区内：按真实路径算，照常接受
        Path realWs = ws.toRealPath(), realInside = inside.toRealPath();
        assertTrue(DualDomainMemoryService.requireInsideWorkspace(realWs, inside).equals(realInside));
        ProjectMemoryStore.Entry ok = new ProjectMemoryStore(realWs).rememberRule("project", RULE, "内部文件", "k", inside, 1L, null);
        assertTrue(ok.verified);
        try {
            DualDomainMemoryService.requireInsideWorkspace(realWs, outside);
            fail("真实路径在工作区外必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("工作区内"));
        }
    }

    @Test public void linkInsideWorkspacePointingOutsideIsRejected() throws Exception {
        assumeTrue("目录联接夹具只在 Windows 上造", System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"));
        Path ws = tmp.newFolder().toPath();
        Path outsideDir = tmp.newFolder().toPath(), outside = write(outsideDir.resolve("outside.md"), "工作区外的文件");
        // 先试符号链接；没有权限就退到目录联接（junction 不需要特权）：都是「词法在工作区内、真实位置在外部」的路径
        Path link = ws.resolve("link.md");
        Path junction = null;
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException noPrivilege) {
            junction = ws.resolve("linked");
            Process maker = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), outsideDir.toString())
                    .redirectErrorStream(true).start();
            java.io.InputStream output = maker.getInputStream();
            byte[] buffer = new byte[1024];
            while (output.read(buffer) != -1) { /* 只为排空输出，避免子进程阻塞 */ }
            try { maker.waitFor(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            if (!Files.isRegularFile(junction.resolve("outside.md"))) assumeNoException(noPrivilege);
            link = junction.resolve("outside.md");
        }
        try {
            assertTrue("词法上在工作区内，真实位置在外部", link.toAbsolutePath().normalize().startsWith(ws.toAbsolutePath().normalize())
                    && !link.toRealPath().startsWith(ws.toRealPath()));
            try {
                new ProjectMemoryStore(ws).rememberRule("project", RULE, "外部文件", "k", link, 1L, null);
                fail("项目内的链接指向工作区外文件，必须拒绝");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("工作区内"));
            }
            // 门面 putRule 同样按真实路径拦
            DualDomainMemoryService facade = new DualDomainMemoryService(Collections.singletonMap("ws", ws),
                    tmp.newFolder().toPath(), tmp.newFolder().toPath().resolve("manifest.json"));
            DualDomainMemoryService.RuleSpec spec = new DualDomainMemoryService.RuleSpec();
            spec.domain = "project"; spec.workspaceId = "ws"; spec.ruleKey = "k"; spec.type = "project";
            spec.text = RULE; spec.sourceLabel = "外部文件"; spec.sourceFile = link;
            try {
                facade.putRule(spec);
                fail("门面 putRule 也必须拒绝链接越界");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("工作区内"));
            }
        } finally {
            // 只删链接本身，不穿透到目标（目标由临时目录统一清理）
            if (junction != null) Files.deleteIfExists(junction);
        }
    }

    @Test public void memoryToolModeRuleRegistersThroughTheSameProductionEntry() throws Exception {
        Path ws = tmp.newFolder().toPath();
        Path source = write(ws.resolve("docs/rules.md"), "发布之前要跑全量回归");
        MemoryTool tool = new MemoryTool(new Workspace(ws.toString()), null, null, "s1", null);
        JsonObject remember = json("action", "remember", "mode", "rule", "content", RULE, "type", "project", "source", "规范文档");
        JsonArray aliases = new JsonArray(); aliases.add("发布前回归"); remember.add("aliases", aliases);
        JsonArray sources = new JsonArray(); sources.add("docs/rules.md"); remember.add("source_paths", sources);
        ToolResult registered = tool.execute(remember);
        assertTrue(registered.output, registered.ok);
        assertTrue(registered.output, registered.output.contains("已登记项目域规则"));

        ToolResult found = tool.execute(json("action", "search", "query", RULE));
        assertTrue(found.output, found.ok && found.output.contains("[project/已核验] " + RULE));

        // 来源文件改了：工具的召回入口当场拿不到这条规则
        write(source, "发布之前只跑冒烟");
        ToolResult gone = tool.execute(json("action", "search", "query", RULE));
        assertTrue(gone.output, gone.ok && !gone.output.contains(RULE));
    }

    @Test public void memoryToolModeRuleWithoutACompleteSpecReturnsTheUsage() throws Exception {
        Path ws = tmp.newFolder().toPath();
        write(ws.resolve("docs/rules.md"), "来源内容");
        MemoryTool tool = new MemoryTool(new Workspace(ws.toString()), null, null, "s1", null);
        ToolResult missingKey = tool.execute(json("action", "remember", "mode", "rule", "content", RULE, "type", "project",
                "source", "规范文档"));
        assertFalse(missingKey.ok);
        assertTrue(missingKey.output, missingKey.output.contains("mode=rule 登记带来源的规则") && missingKey.output.contains("aliases 首项=规则名"));
        assertTrue("没登记成功", new ProjectMemoryStore(ws).list().isEmpty());
    }
}
