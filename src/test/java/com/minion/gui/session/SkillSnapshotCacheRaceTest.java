package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillSet;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 2026-12-10 复核：技能快照缓存是「查 → 扫盘 → 放回去」，扫盘在会话加载线程上，作废（插件重载、改空间配置）在别的线程上。
 * 扫描到一半被作废：以前扫完照样把作废之前的结果放回去，后面新建的会话一直用旧技能，要等下一次作废才刷新。
 */
public class SkillSnapshotCacheRaceTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class Manager extends SessionManager {
        Manager(Path jar, WorkspaceManager workspaces) {
            super(new ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.APPROVE; }
            }, Config.load(jar), jar, workspaces, ModelManager.load(jar),
                    new ArrayList<Skill>(), null, null);
        }
    }

    private static SkillSet.Result snapshot(SessionManager manager, String skill) {
        return SkillSet.withExtra(manager.skillSet.resolve(null), Collections.singletonList(
                new Skill(skill, "规范", "正文", skill + ".md", Skill.SOURCE_PROJECT)));
    }

    private static List<String> names(SkillSet.Result result) {
        List<String> out = new ArrayList<String>();
        for (Skill s : result.skills) out.add(s.name);
        return out;
    }

    /**
     * 在别的线程上扫一遍；扫描进行到一半的时候让 invalidate 跑一次。
     * 正在扫的那一次拿的仍是作废之前的配置（它的调用方照常拿到结果），但这份结果不能放回缓存
     */
    private static void scanWhileInvalidated(ToolAssembler assembler, SessionManager manager, Runnable invalidate)
            throws Exception {
        final CountDownLatch scanning = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger scans = new AtomicInteger();
        assembler.skillScanner = name -> {
            boolean first = scans.incrementAndGet() == 1;
            if (first) {
                scanning.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException left) {
                    Thread.currentThread().interrupt();
                }
            }
            return snapshot(manager, first ? "stale-rules" : "fresh-rules");
        };
        FutureTask<SkillSet.Result> loading = new FutureTask<SkillSet.Result>(() -> assembler.skillsOf("ws"));
        Thread loader = new Thread(loading, "test-skill-scan");
        loader.start();
        try {
            assertTrue("扫描没有开始", scanning.await(10, TimeUnit.SECONDS));
            invalidate.run();                       // 插件重载 / 改空间配置，在别的线程上：缓存作废
        } finally {
            release.countDown();
        }
        SkillSet.Result scanned = loading.get(10, TimeUnit.SECONDS);
        assertEquals("正在扫的那一次拿的是作废之前的配置", Collections.singletonList("stale-rules"), names(scanned));
        assertNull("扫描期间作废过：这份结果不能放回缓存", manager.skillCache.get("ws"));

        SkillSet.Result next = assembler.skillsOf("ws");
        assertEquals("下一次解析重新扫，拿到的是作废之后的结果", Collections.singletonList("fresh-rules"), names(next));
        assertSame("之后没再作废：照常缓存", next, assembler.skillsOf("ws"));
        assertEquals("只扫了两次", 2, scans.get());
    }

    /** 插件重载：整个缓存作废 */
    @Test public void aScanThatOutlivesAPluginReloadIsNotPutBack() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", tmp.newFolder("work").toPath().toString(), null, null));
        assertTrue(workspaces.setCurrent("ws"));
        Manager manager = new Manager(jar, workspaces);
        try {
            scanWhileInvalidated(new ToolAssembler(manager), manager, manager::invalidateSkillCache);
        } finally {
            manager.shutdown();
        }
    }

    /** 改空间配置 / 改名 / 删除：那一个空间的快照作废 */
    @Test public void aScanThatOutlivesAWorkspaceChangeIsNotPutBack() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", tmp.newFolder("work").toPath().toString(), null, null));
        assertTrue(workspaces.setCurrent("ws"));
        Manager manager = new Manager(jar, workspaces);
        try {
            scanWhileInvalidated(new ToolAssembler(manager), manager, () -> manager.invalidateSkillCache("ws"));
        } finally {
            manager.shutdown();
        }
    }

    /** 没有作废的时候照常：同一个空间只扫一次 */
    @Test public void withoutInvalidationTheFirstScanIsCached() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", tmp.newFolder("work").toPath().toString(), null, null));
        assertTrue(workspaces.setCurrent("ws"));
        Manager manager = new Manager(jar, workspaces);
        try {
            ToolAssembler assembler = new ToolAssembler(manager);
            AtomicInteger scans = new AtomicInteger();
            assembler.skillScanner = name -> snapshot(manager, "rules-" + scans.incrementAndGet());
            SkillSet.Result first = assembler.skillsOf("ws");
            assertSame(first, assembler.skillsOf("ws"));
            assertSame(first, assembler.skillsOf("ws"));
            assertEquals(1, scans.get());
            manager.invalidateSkillCache();
            assertNotSame("作废之后重新扫", first, assembler.skillsOf("ws"));
            assertEquals(2, scans.get());
        } finally {
            manager.shutdown();
        }
    }
}
