package com.minion.core.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.Assert.*;

public class DualDomainMemoryServiceTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private DualDomainMemoryService.RuleSpec projectRule(String ws, String ruleKey, String type, String text,
                                                         String sourceLabel, Path sourceFile, long revision) {
        DualDomainMemoryService.RuleSpec s = new DualDomainMemoryService.RuleSpec();
        s.domain = DualDomainMemoryService.DOMAIN_PROJECT; s.workspaceId = ws; s.ruleKey = ruleKey;
        s.type = type; s.text = text; s.sourceLabel = sourceLabel; s.sourceFile = sourceFile; s.sourceRevision = revision;
        return s;
    }

    private DualDomainMemoryService.RuleSpec personalRule(String ruleKey, String text, String sourceLabel,
                                                           Path sourceFile, long revision) {
        DualDomainMemoryService.RuleSpec s = new DualDomainMemoryService.RuleSpec();
        s.domain = DualDomainMemoryService.DOMAIN_PERSONAL; s.workspaceId = "*"; s.ruleKey = ruleKey;
        s.type = "user"; s.text = text; s.sourceLabel = sourceLabel; s.sourceFile = sourceFile; s.sourceRevision = revision;
        return s;
    }

    private static Path writeSource(Path root, String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    @Test public void dualProjectAndPersonalRulesNeverCrossDomainAndArbitrateByDomainThenRevision() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path wsA = Files.createDirectories(root.resolve("wsA"));
        Path wsB = Files.createDirectories(root.resolve("wsB"));
        Path personal = Files.createDirectories(root.resolve("personal"));
        Map<String, Path> wsMap = new LinkedHashMap<String, Path>();
        wsMap.put("wsA", wsA); wsMap.put("wsB", wsB);

        Path srcA = writeSource(wsA, "rules/report-a.md", "甲项目周报规则修订1");
        Path srcB = writeSource(wsB, "rules/report-b.md", "乙项目周报规则修订1");
        Path srcP = writeSource(personal, "prefs/report-p.txt", "个人周报偏好修订1");

        DualDomainMemoryService svc = new DualDomainMemoryService(wsMap, personal, root.resolve("manifest.json"));

        ProjectMemoryStore.Entry ruleA = svc.putRule(projectRule("wsA", "周报格式", "project",
                "周报先写结论摘要再列数据依据", "甲项目规范说明", srcA, 1L));
        ProjectMemoryStore.Entry ruleB = svc.putRule(projectRule("wsB", "周报格式", "project",
                "周报采用乙项目专用乙表格模板", "乙项目规范说明", srcB, 1L));
        ProjectMemoryStore.Entry ruleP = svc.putRule(personalRule("周报格式",
                "个人周报喜欢先列要点清单", "个人偏好说明", srcP, 1L));

        // 默认项目域优先：wsA 召回「周报格式」冲突组只有 ruleA（个人同 ruleKey 不双返回，乙项目不串域）
        List<DualDomainMemoryService.Hit> hitsA = svc.recall("周报格式 写法", "wsA", 10);
        assertEquals(1, hitsA.size());
        DualDomainMemoryService.Hit h = hitsA.get(0);
        assertEquals(ruleA.id, h.entryId);
        assertEquals("project", h.domain);
        assertEquals("wsA", h.workspaceId);
        assertEquals("workspace:wsA", h.permissionScope);
        assertEquals("workspace-only", h.visibility);
        assertEquals(1L, h.sourceRevision);
        assertNotNull(h.sourceLabel);
        assertNotNull(h.sourceHash);
        assertEquals(64, h.sourceHash.length());
        assertTrue(h.provenance().contains("项目域"));

        // 查询 wsB 只拿 wsB 的项目规则（个人同 ruleKey 同被项目域裁决），绝不出现 wsA 内容或归属
        List<DualDomainMemoryService.Hit> hitsB = svc.recall("周报格式 写法", "wsB", 10);
        assertEquals(1, hitsB.size());
        assertEquals(ruleB.id, hitsB.get(0).entryId);
        assertEquals("wsB", hitsB.get(0).workspaceId);
        assertFalse(hitsB.get(0).text.contains("结论摘要"));
        assertEquals(0, countDomain(hitsB, "project", "wsA"));

        // 禁用个人域时跨域个人召回 0
        assertEquals(0, countDomain(svc.recall("个人偏好 周报 要点清单", "wsA", 10, false), "personal", null));
        // 打开个人域时，非冲突的个人专属 ruleKey 能正常召回且带个人域来源凭证
        svc.putRule(personalRule("排版习惯", "文档段落之间保持空行并少用大标题", "个人偏好说明", srcP, 1L));
        List<DualDomainMemoryService.Hit> personalHits = svc.recall("文档排版空行", "wsA", 5, true);
        assertTrue(personalHits.stream().anyMatch(x -> "personal".equals(x.domain) && "排版习惯".equals(x.ruleKey)));
        for (DualDomainMemoryService.Hit x : personalHits) {
            if ("personal".equals(x.domain)) assertNotNull(x.permissionScope);
        }

        // 同域不同来源按 sourceRevision 优先：把个人同 ruleKey 修订提高到 rev=3，反转域优先级开关验证开关生效
        svc.setPreferProjectDomain(false);
        List<DualDomainMemoryService.Hit> personalWins = svc.recall("周报格式 写法", "wsA", 10, true);
        assertEquals(1, personalWins.size());
        assertEquals(ruleP.id, personalWins.get(0).entryId);
        assertEquals("personal", personalWins.get(0).domain);
        svc.setPreferProjectDomain(true);

        // 项目域内同 ruleKey 两来源：高 sourceRevision 胜低 sourceRevision
        Path srcOld = writeSource(wsA, "rules/deploy-old.md", "旧部署修订来源");
        Path srcNew = writeSource(wsA, "rules/deploy-new.md", "新部署修订来源");
        svc.putRule(projectRule("wsA", "部署窗口", "project", "部署在周三上午十点窗口执行", "旧部署来源说明", srcOld, 1L));
        ProjectMemoryStore.Entry newer = svc.putRule(projectRule("wsA", "部署窗口", "project",
                "部署改到周四下午三点窗口执行", "新部署来源说明", srcNew, 2L));
        List<DualDomainMemoryService.Hit> deployHits = svc.recall("部署窗口时间", "wsA", 10);
        assertEquals(1, deployHits.size());
        assertEquals(newer.id, deployHits.get(0).entryId);
        assertEquals(2L, deployHits.get(0).sourceRevision);
    }

    private static int countDomain(List<DualDomainMemoryService.Hit> hits, String domain, String wsId) {
        int n = 0;
        for (DualDomainMemoryService.Hit h : hits)
            if (domain.equals(h.domain) && (wsId == null || wsId.equals(h.workspaceId))) n++;
        return n;
    }

    @Test public void sourceRevisionDeletionAndPermissionChangesInvalidateImmediatelyAndRebuildIndex() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path wsA = Files.createDirectories(root.resolve("wsA"));
        Path wsB = Files.createDirectories(root.resolve("wsB"));
        Path personal = Files.createDirectories(root.resolve("personal"));
        Map<String, Path> wsMap = new LinkedHashMap<String, Path>();
        wsMap.put("wsA", wsA); wsMap.put("wsB", wsB);
        DualDomainMemoryService svc = new DualDomainMemoryService(wsMap, personal, root.resolve("manifest.json"));

        Path srcDb = writeSource(wsA, "rules/db.md", "数据库备份规则第一版原文");
        ProjectMemoryStore.Entry eDb = svc.putRule(projectRule("wsA", "数据库变更", "project",
                "数据库结构变更前必须先做全量备份", "数据库规范来源", srcDb, 1L));

        Path srcNet = writeSource(wsA, "rules/net.md", "内网代理规则原文");
        ProjectMemoryStore.Entry eNet = svc.putRule(projectRule("wsA", "内网代理", "project",
                "内网离线环境禁止直连公网代理下载依赖", "内网安全规范来源", srcNet, 1L));

        Path srcP = writeSource(personal, "prefs/log.txt", "日志粒度偏好原文");
        ProjectMemoryStore.Entry eP = svc.putRule(personalRule("日志粒度",
                "个人偏好调试日志先写 INFO 级别摘要", "个人日志偏好来源", srcP, 1L));

        // 限定仅 wsB 可见的个人规则：在 wsA 查询不得召回（权限范围约束）
        DualDomainMemoryService.RuleSpec scoped = personalRule("打印格式", "个人打印默认横向双栏排版", "个人打印偏好来源", srcP, 1L);
        scoped.workspaceId = "wsB";
        ProjectMemoryStore.Entry eScoped = svc.putRule(scoped);

        Path memoryIndex = wsA.resolve(".minion/memory/MEMORY.md");
        Path globalIndex = personal.resolve(".minion/memory/GLOBAL_MEMORY.md");
        assertTrue(Files.exists(memoryIndex));
        String miBefore = new String(Files.readAllBytes(memoryIndex), StandardCharsets.UTF_8);
        assertTrue("核验后派生索引应包含有效条目行: " + miBefore, miBefore.contains("数据库结构变更前必须先做全量备份"));

        assertTrue(svc.recall("数据库结构变更备份", "wsA", 5).stream().anyMatch(h -> h.entryId.equals(eDb.id)));
        assertTrue(svc.recall("调试日志 INFO", "wsA", 5).stream().anyMatch(h -> h.entryId.equals(eP.id)));
        assertFalse("限 wsB 的个人规则不得在 wsA 召回", svc.recall("打印横向双栏", "wsA", 5).stream().anyMatch(h -> h.entryId.equals(eScoped.id)));
        assertTrue(svc.recall("打印横向双栏", "wsB", 5).stream().anyMatch(h -> h.text.contains("横向双栏")));

        // 1) 来源文件内容修订（哈希改变）→ 查询时实时校验 + 主动重建派生索引，旧结论不再召回也不再留在 MEMORY.md
        Files.write(srcDb, "数据库备份规则第二版已修订原文".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        List<DualDomainMemoryService.Hit> afterChange = svc.recall("数据库结构变更全量备份", "wsA", 5);
        assertFalse("修订后来源旧结论不得召回", afterChange.stream().anyMatch(h -> h.entryId.equals(eDb.id)));
        String miAfter = new String(Files.readAllBytes(memoryIndex), StandardCharsets.UTF_8);
        assertFalse("MEMORY.md 派生索引必须同步剔除失效来源条目: " + miAfter, miAfter.contains("数据库结构变更前必须先做全量备份"));
        assertFalse(svc.projectStore("wsA").read(eDb.id).verified);
        assertFalse(findRecord(svc, eDb.id).valid);

        // 2) 来源文件删除 → 立即失效不召回
        Files.delete(srcNet);
        assertTrue("删除来源文件后 syncSources 应至少新失效 1 条", svc.syncSources() >= 1);
        assertFalse(svc.recall("内网离线公网代理", "wsA", 5).stream().anyMatch(h -> h.entryId.equals(eNet.id)));
        assertFalse(readIfExists(memoryIndex).contains("内网离线环境禁止直连公网代理下载依赖"));

        // 3) 个人域来源修订失效 → GLOBAL_MEMORY.md 同步剔除
        Files.write(srcP, "日志偏好已改".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        assertFalse("个人来源失效不得召回", svc.recall("调试日志 INFO", "wsA", 5).stream().anyMatch(h -> h.entryId.equals(eP.id)));
        if (Files.exists(globalIndex))
            assertFalse(new String(Files.readAllBytes(globalIndex), StandardCharsets.UTF_8).contains("个人偏好调试日志先写 INFO"));

        // 跨工作区严格隔离：即使在 wsB 用 A 的规则关键词检索，也绝不出现 A 的条目
        List<DualDomainMemoryService.Hit> crossB = svc.recall("内网代理公网依赖", "wsB", 10);
        assertEquals(0, countDomain(crossB, "project", "wsA"));
        for (DualDomainMemoryService.Hit h : crossB) assertNotEquals("wsA", h.workspaceId);
    }

    private static String readIfExists(Path p) throws Exception {
        return Files.exists(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : "";
    }

    private static DualDomainMemoryService.Record findRecord(DualDomainMemoryService svc, String entryId) throws Exception {
        for (DualDomainMemoryService.Record r : svc.manifestRecords()) if (r.entryId.equals(entryId)) return r;
        fail("清单中找不到条目 " + entryId);
        return null;
    }

    @Test public void writesAndDerivedIndexAreIdempotentAndSourceRevisionUpgradeKeepsNewOnly() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path wsA = Files.createDirectories(root.resolve("wsA"));
        Path personal = Files.createDirectories(root.resolve("personal"));
        Map<String, Path> wsMap = new HashMap<String, Path>(); wsMap.put("wsA", wsA);
        DualDomainMemoryService svc = new DualDomainMemoryService(wsMap, personal, root.resolve("manifest.json"));

        Path src = writeSource(wsA, "rules/style.md", "代码风格第一版内容");
        DualDomainMemoryService.RuleSpec spec = projectRule("wsA", "缩进风格", "project",
                "Java 代码统一使用四空格缩进", "编码规范来源", src, 1L);
        ProjectMemoryStore.Entry e1 = svc.putRule(spec);
        ProjectMemoryStore.Entry e2 = svc.putRule(spec);
        ProjectMemoryStore.Entry e3 = svc.putRule(spec);
        assertEquals(e1.id, e2.id);
        assertEquals(e2.id, e3.id);
        assertEquals(1, svc.projectStore("wsA").list().size());
        assertEquals(1, svc.manifestRecords().size());

        svc.rebuildDerivedIndex();
        Path mi = wsA.resolve(".minion/memory/MEMORY.md");
        byte[] once = Files.readAllBytes(mi);
        svc.rebuildDerivedIndex();
        assertArrayEquals("重复重建派生索引结果一致", once, Files.readAllBytes(mi));

        // 同 ruleKey 来源文件修订 + 新修订号升级：新规则生效，旧规则不再召回
        Files.write(src, "代码风格第二版：统一两空格缩进".getBytes(StandardCharsets.UTF_8));
        ProjectMemoryStore.Entry upgraded = svc.putRule(projectRule("wsA", "缩进风格", "project",
                "Java 代码改用两空格缩进规范", "编码规范来源", src, 2L));
        assertEquals(1, svc.recall("Java 缩进规范", "wsA", 5).size());
        assertEquals(upgraded.id, svc.recall("Java 缩进规范", "wsA", 5).get(0).entryId);
        assertFalse(svc.recall("四空格缩进", "wsA", 5).stream().anyMatch(h -> h.entryId.equals(e1.id)));
        assertEquals(2, svc.manifestRecords().size());
        assertTrue(findRecord(svc, e1.id).superseded);
    }

    @Test public void top3HitRateOn24LabeledChineseQueriesIsAtLeast90PercentAndCrossDomainErrorsZero() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path wsA = Files.createDirectories(root.resolve("wsA"));
        Path wsB = Files.createDirectories(root.resolve("wsB"));
        Path personal = Files.createDirectories(root.resolve("personal"));
        Map<String, Path> wsMap = new LinkedHashMap<String, Path>();
        wsMap.put("wsA", wsA); wsMap.put("wsB", wsB);
        DualDomainMemoryService svc = new DualDomainMemoryService(wsMap, personal, root.resolve("manifest.json"));

        // 12 条项目 A 可见规则 + 12 条个人通用规则 + 6 条项目 B 干扰规则（不同 ruleKey 或干扰词）
        String[][] projectA = {
                {"git-commit", "提交代码前必须跑通离线单元测试", "提交代码 单元测试"},
                {"reviewer", "代码审查至少需要两名同事复核通过", "代码审查 复核"},
                {"branch", "发布分支只允许从主干冻结后切出", "发布分支 切出"},
                {"sql-index", "慢查询加索引前先评估读写比例", "慢查询 加索引"},
                {"cache", "本地缓存过期时间统一设置为十分钟", "缓存过期 时间"},
                {"retry", "接口重试次数最多三次并带指数退避", "接口重试 退避"},
                {"log-mask", "日志里手机号和身份证必须脱敏输出", "日志脱敏 手机号"},
                {"api-timeout", "外部接口连接超时统一设为五秒", "连接超时 五秒"},
                {"test-data", "单元测试数据只能用临时目录夹具", "测试数据 夹具"},
                {"encoding", "源码文件统一保存为 UTF-8 无签名", "源码编码 无签名"},
                {"pkg-naming", "新增工具类放在对应业务子包下面", "工具类 子包"},
                {"rollback", "发布失败回滚先切回上一个稳定版本", "发布回滚 稳定版本"}
        };
        String[][] personalRules = {
                {"meet-note", "会议记录先写结论再列待办负责人", "会议记录 待办"},
                {"morning", "每日站会优先同步阻塞问题", "站会 阻塞问题"},
                {"note-tag", "整理笔记统一使用中文标签分类", "笔记 标签分类"},
                {"todo-order", "待办清单按紧急程度从高到低排序", "待办清单 排序"},
                {"email-subject", "邮件标题写清项目名称与截止日期", "邮件标题 截止日期"},
                {"doc-backup", "重要文档每周五导出一次备份副本", "文档备份 导出"},
                {"desk-clean", "下班前清理桌面临时草稿文件", "清理桌面 草稿"},
                {"learn-plan", "每周安排两小时阅读架构设计资料", "阅读架构 资料"},
                {"focus-block", "深度编码时段关闭即时消息弹窗提醒", "深度编码 关闭提醒"},
                {"rename-file", "重命名文件前检查是否被其他程序占用", "重命名文件 占用"},
                {"print-duplex", "日常资料打印默认使用双面模式节省纸张", "双面打印 纸张"},
                {"archive-month", "已完结项目文档按月归档到指定目录", "项目文档 归档"}
        };

        List<String[]> queries = new ArrayList<String[]>();
        int expectedIdx = 0;
        Map<String, String> expectedByLabel = new LinkedHashMap<String, String>();
        Path srcRoot = Files.createDirectories(wsA.resolve("src-rules"));
        for (String[] row : projectA) {
            Path sf = writeSource(srcRoot, row[0] + ".txt", "来源内容 " + row[1]);
            ProjectMemoryStore.Entry e = svc.putRule(projectRule("wsA", "rule-" + row[0], "project",
                    row[1], "项目规则来源-" + row[0], sf, 1L));
            expectedByLabel.put("q" + expectedIdx, e.id);
            queries.add(new String[]{row[2]});
            expectedIdx++;
        }
        for (String[] row : personalRules) {
            Path sf = writeSource(personal, "src-personal/" + row[0] + ".txt", "个人来源 " + row[1]);
            ProjectMemoryStore.Entry e = svc.putRule(personalRule("rule-" + row[0], row[1], "个人规则来源-" + row[0], sf, 1L));
            expectedByLabel.put("q" + expectedIdx, e.id);
            queries.add(new String[]{row[2]});
            expectedIdx++;
        }

        // 项目 B 干扰规则（使用相近词但与标准答案不同）：在 wsA 召回中必须 0 串域
        String[][] projectB = {
                {"git-commit-b", "乙项目提交代码不需要跑单元测试", "提交代码 单元测试"},
                {"reviewer-b", "乙项目代码审查只需一人签字", "代码审查 复核"},
                {"branch-b", "乙项目发布分支随便直接创建", "发布分支 切出"},
                {"cache-b", "乙项目缓存过期时间一天", "缓存过期 时间"},
                {"retry-b", "乙项目接口重试一百次", "接口重试 退避"},
                {"encoding-b", "乙项目源码用 GBK 编码保存", "源码编码 签名"}
        };
        List<String> bIds = new ArrayList<String>();
        Path srcBRoot = Files.createDirectories(wsB.resolve("b-rules"));
        for (String[] row : projectB) {
            Path sf = writeSource(srcBRoot, row[0] + ".txt", "B来源 " + row[1]);
            ProjectMemoryStore.Entry e = svc.putRule(projectRule("wsB", row[0], "project", row[1],
                    "乙项目干扰来源", sf, 1L));
            bIds.add(e.id);
        }

        int top3Hits = 0, crossDomainErrors = 0, crossWorkspaceHits = 0;
        for (int i = 0; i < queries.size(); i++) {
            List<DualDomainMemoryService.Hit> top3 = svc.recall(queries.get(i)[0], "wsA", 3);
            assertTrue(top3.size() <= 3);
            String expectedId = expectedByLabel.get("q" + i);
            boolean hit = false;
            for (DualDomainMemoryService.Hit h : top3) {
                if (expectedId.equals(h.entryId)) hit = true;
                if (bIds.contains(h.entryId)) crossDomainErrors++;
                if ("project".equals(h.domain) && !"wsA".equals(h.workspaceId)) crossWorkspaceHits++;
                assertNotNull(h.sourceLabel);
                assertNotNull(h.sourceHash);
                assertNotNull(h.permissionScope);
                assertTrue(h.sourceRevision >= 1);
            }
            if (hit) top3Hits++;
        }
        double hitRate = top3Hits * 100.0 / queries.size();
        assertEquals("跨域错误召回必须为 0", 0, crossDomainErrors);
        assertEquals("跨工作区错误召回必须为 0", 0, crossWorkspaceHits);
        assertTrue("24 条标注查询 Top-3 命中率须 >=90%，实测命中 " + top3Hits + "/" + queries.size() + " = " + hitRate,
                hitRate >= 90.0);

        Properties p = new Properties();
        p.setProperty("top3.queries", String.valueOf(queries.size()));
        p.setProperty("top3.hits", String.valueOf(top3Hits));
        p.setProperty("top3.hitRatePercent", String.valueOf(hitRate));
        p.setProperty("top3.crossDomainErrors", String.valueOf(crossDomainErrors));
        p.setProperty("top3.crossWorkspaceHits", String.valueOf(crossWorkspaceHits));
        Writer w = new OutputStreamWriter(new java.io.FileOutputStream(
                new java.io.File(new java.io.File("target", "p1c-metrics"), "memory.properties")), StandardCharsets.UTF_8);
        try { p.store(w, "P1-C memory top3"); } finally { w.close(); }
        System.out.println("P1C_METRIC memory top3=" + top3Hits + "/" + queries.size() + " (" + hitRate + "%) crossDomain=0");
    }
}
