package com.minion.core.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/**
 * §6.1 InstructionLoader 验收：层级发现与去重、@import（深度/环路/代码块不展开/白名单）、
 * paths 条件激活、超限告警、开关关闭零发现。
 */
public class InstructionLoaderTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path dir(String name) throws Exception { return tmp.newFolder(name).toPath(); }

    private Path write(Path dir, String name, String content) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    /** 层级：企业不可用（无 ProgramData 控制）→ 用户 → 项目 cwd；同 realpath 去重 */
    @Test public void discoversProjectAndUserLayersWithDedup() throws Exception {
        Path cwd = dir("proj");
        Path fakeJar = dir("jar");
        java.nio.file.Files.createDirectories(fakeJar.resolve(".minion"));
        write(fakeJar.resolve(".minion"), "MINION.md", "用户层指令");
        write(cwd, "MINION.md", "项目层指令");
        InstructionLoader loader = new InstructionLoader(cwd, fakeJar, true);
        List<InstructionLoader.Layer> layers = loader.loadAll(null);
        assertTrue(layers.size() >= 2);
        assertEquals("用户层指令", layers.get(0).content.trim());
        assertEquals("项目层指令", layers.get(1).content.trim());
        // 开关关闭：零发现
        assertTrue(new InstructionLoader(cwd, fakeJar, false).loadAll(null).isEmpty());
    }

    /** @import：相对/子目录导入、被包含者在前、代码块内不展开、深度上限、环路防护 */
    @Test public void importsExpandedOutsideCodeBlocks() throws Exception {
        Path cwd = dir("imp");
        write(cwd, "sub.md", "子文件内容");
        write(cwd, "MINION.md",
                "# 主文件\n@sub.md\n```\n@sub.md\n```\n@missing.txt\n@deep1.md\n@loopa.md\n");
        // 深度链：deep1→deep2→deep3→deep4→deep5→deep6（超深度 5 不展开）
        write(cwd, "deep1.md", "@deep2.md"); write(cwd, "deep2.md", "@deep3.md"); write(cwd, "deep3.md", "@deep4.md");
        write(cwd, "deep4.md", "@deep5.md"); write(cwd, "deep5.md", "最深可达"); write(cwd, "deep6.md", "不应注入");
        // 环路：loopa ↔ loopb（processedPaths 防护不死循环）
        write(cwd, "loopa.md", "@loopb.md\nA尾"); write(cwd, "loopb.md", "@loopa.md\nB尾");
        InstructionLoader loader = new InstructionLoader(cwd, null, true);
        List<InstructionLoader.Layer> layers = loader.loadAll(null);
        String text = onlyAt(cwd,layers).content;   // 当前目录的 MINION.md 本体，祖先兼容文件不影响定位
        // 被包含者在包含者之前（deep 链先于主文件）；子文件内容展开
        assertTrue(text.contains("子文件内容"));
        // 代码块内 @sub.md 不展开
        assertTrue(text.contains("```\n@sub.md\n```"));
        // 缺失静默忽略
        assertTrue(text.contains("@missing.txt"));
        // 深度 ≤5：最深可达注入、deep6 不注入
        assertTrue(text.contains("最深可达"));
        assertFalse(text.contains("不应注入"));
        // 环路终止（含 A尾/B尾 且不死循环）
        assertTrue(text.contains("A尾") || text.contains("B尾"));
        // 非白名单扩展名不导入
        write(cwd, "run.bat", "del /q *");
        write(cwd, "MINION.md", "@run.bat");
        String batText = new InstructionLoader(cwd, null, true).loadAll(null)
                .get(0).content;
        assertTrue(batText.contains("@run.bat"));   // 未展开
    }

    /** rules/*.md frontmatter paths 条件激活（触碰目录匹配才注入） */
    @Test public void rulesActivateByPathsCondition() throws Exception {
        Path cwd = dir("rules-proj");
        Path rules = cwd.resolve(".minion").resolve("rules");
        Files.createDirectories(rules);
        write(rules, "db.md", "---\npaths: [db/**]\n---\n数据库规范");
        write(rules, "docs.md", "---\npaths: [docs/**]\n---\n文档规范");
        write(rules, "always.md", "通用规范");
        InstructionLoader loader = new InstructionLoader(cwd, null, true);
        // 无触碰目录：paths 条件规则不激活，无 frontmatter 规则激活
        List<InstructionLoader.Layer> none = loader.loadAll(null);
        assertTrue(containsContent(none, "通用规范"));
        assertFalse(containsContent(none, "数据库规范"));
        // 触碰 db 目录：db 规则激活
        List<InstructionLoader.Layer> db = loader.loadAll(cwd.resolve("db").resolve("migrations"));
        assertTrue(containsContent(db, "数据库规范"));
        assertFalse(containsContent(db, "文档规范"));
    }

    @Test public void dynamicLoadActivatesRootConditionalRulesWithoutDuplicatingStableRules() throws Exception {
        Path cwd=dir("dynamic-root-rules"),rules=cwd.resolve(".minion/rules");Files.createDirectories(rules);
        write(rules,"always.md","稳定通用规范");write(rules,"db.md","---\npaths: [db/**]\n---\n根数据库规则");
        InstructionLoader loader=new InstructionLoader(cwd,null,true);
        List<InstructionLoader.Layer> stable=loader.loadStable(),dynamic=loader.loadDynamic(cwd.resolve("db/migrations"));
        assertTrue(containsContent(stable,"稳定通用规范"));assertFalse(containsContent(stable,"根数据库规则"));
        assertTrue(containsContent(dynamic,"根数据库规则"));assertFalse(containsContent(dynamic,"稳定通用规范"));
        assertFalse(containsContent(loader.loadDynamic(cwd.resolve("docs")),"根数据库规则"));
    }

    /** 子目录 MINION.md：触碰目录链向上（cwd 以下）注入 */
    @Test public void subdirInstructionLoadedOnTouch() throws Exception {
        Path cwd = dir("multi");
        Path sub = cwd.resolve("feature");
        Files.createDirectories(sub);
        write(sub, "MINION.md", "功能子目录规范");
        write(cwd, "MINION.md", "根规范");
        InstructionLoader loader = new InstructionLoader(cwd, null, true);
        List<InstructionLoader.Layer> layers = loader.loadAll(sub.resolve("a.java"));
        assertTrue(containsContent(layers, "功能子目录规范"));
        assertTrue(containsContent(layers, "根规范"));
    }

    /** MINION.local.md：本地层最后注入（不入 git 的本地覆盖） */
    @Test public void localLayerLoadsLast() throws Exception {
        Path cwd = dir("local");
        write(cwd, "MINION.md", "共享规范");
        write(cwd, "MINION.local.md", "本地覆盖");
        List<InstructionLoader.Layer> layers = new InstructionLoader(cwd, null, true).loadAll(null);
        assertEquals("本地覆盖", layers.get(layers.size() - 1).content.trim());
    }

    /** 记事本 ANSI（GBK）保存的 MINION.md：以前严格按 UTF-8 解码成整篇替换字符，还随每轮请求发给模型 */
    @Test public void gbkSavedRuleFilesAreReadInsteadOfBecomingReplacementCharacters() throws Exception {
        Path cwd = dir("gbk");
        Path rule = cwd.resolve("MINION.md");
        Files.write(rule, "科室规则：周报每周五提交".getBytes(java.nio.charset.Charset.forName("GBK")));
        List<InstructionLoader.Layer> layers = new InstructionLoader(cwd, null, true).loadAll(null);
        StringBuilder all = new StringBuilder();
        for (InstructionLoader.Layer l : layers) all.append(l.content);
        assertTrue(all.toString(), all.toString().contains("周报每周五提交"));
        assertFalse(all.toString(), all.toString().contains("\uFFFD"));
    }

    @Test public void projectInstructionsFallBackToAgentsThenClaudeWithoutDuplicates() throws Exception {
        Path cwd=dir("fallback");
        write(cwd,"CLAUDE.md","Claude项目规范");
        List<InstructionLoader.Layer> layers=new InstructionLoader(cwd,null,true).loadAll(null);
        assertEquals("Claude项目规范",onlyAt(cwd,layers).content.trim());
        write(cwd,"AGENTS.md","Agents项目规范");
        layers=new InstructionLoader(cwd,null,true).loadAll(null);
        assertEquals("Agents项目规范",onlyAt(cwd,layers).content.trim());
        write(cwd,"MINION.md","Minion项目规范");
        layers=new InstructionLoader(cwd,null,true).loadAll(null);
        assertEquals("Minion项目规范",onlyAt(cwd,layers).content.trim());
        Path sub=Files.createDirectories(cwd.resolve("feature"));
        write(sub,"AGENTS.md","子目录Agents规范");
        layers=new InstructionLoader(cwd,null,true).loadAll(sub);
        assertEquals("子目录Agents规范",onlyAt(sub,layers).content.trim());
        assertEquals("Minion项目规范",onlyAt(cwd,layers).content.trim());
    }

    /** 2026-12-07 W1：没改过的指令文件走缓存、不再读盘；改过（大小或 mtime 变化）下一次加载就是新内容 */
    @Test public void stableRuleFilesAreCachedWhileUnchangedAndReloadedOnceEdited() throws Exception {
        Path cwd=dir("cached");
        Path rule=write(cwd,"MINION.md","缓存前");
        java.nio.file.attribute.FileTime oldTime=java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()-60_000);
        Files.setLastModifiedTime(rule,oldTime);
        com.minion.core.tools.CachedTextFile.clear();
        String first=onlyAt(cwd,new InstructionLoader(cwd,null,true).loadAll(null)).content;
        assertEquals("缓存前",first.trim());
        assertTrue("稳定文件应当进了缓存",com.minion.core.tools.CachedTextFile.cachedEntries()>=1);
        assertEquals(first,onlyAt(cwd,new InstructionLoader(cwd,null,true).loadAll(null)).content);
        Files.write(rule,"缓存后（改长了）".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(rule,java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()-30_000));
        assertEquals("缓存后（改长了）",onlyAt(cwd,new InstructionLoader(cwd,null,true).loadAll(null)).content.trim());
    }

    private static InstructionLoader.Layer onlyAt(Path dir,List<InstructionLoader.Layer> layers){
        Path canonicalDir=com.minion.core.tools.PathIdentity.canonicalOrNormalized(dir);
        InstructionLoader.Layer found=null;
        for(InstructionLoader.Layer layer:layers)if(canonicalDir.equals(layer.path.getParent())){
            assertNull("同一目录不能重复注入多份项目指令: "+layers,found);found=layer;
        }
        assertNotNull("当前目录的项目指令未加载: "+dir,found);return found;
    }

    private static boolean containsContent(List<InstructionLoader.Layer> layers, String needle) {
        for (InstructionLoader.Layer l : layers) if (l.content.contains(needle)) return true;
        return false;
    }
}
