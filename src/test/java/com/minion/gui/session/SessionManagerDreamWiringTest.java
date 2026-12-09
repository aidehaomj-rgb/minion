package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.context.MemoryConsolidator;
import com.minion.core.context.MemorySnapshots;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** W16：对话空闲后拿它的审查角色模型整理记忆。无界面，只验接线（空闲点 → 排期 → 发起 → 落库）。 */
public class SessionManagerDreamWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi NOBODY = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final String BUILD_ANSWER = "{\"memories\":[{\"type\":\"project\",\"text\":\"构建一律走离线 mvn -o，不联网下依赖\","
            + "\"confidence\":0.95,\"evidence\":\"不要联网下依赖\",\"relation\":\"new\",\"related\":\"\"}]}";

    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(NOBODY, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    /** 在 jar 旁登记一个临时项目空间 projA（每个测试用各自的目录名） */
    private Path prepare(WorkspaceManager ws, String folder) throws Exception {
        Path project = tmp.newFolder(folder).toPath();
        ws.add("projA", project.toString(), "", null);
        return project;
    }

    private static void finishedConversations(Path jar) throws Exception {
        Path sessions = WorkspaceManager.sessionDirFor(jar, "projA");
        for (int i = 0; i < 5; i++)
            MemorySnapshots.write(sessions, "done-" + i, "已结束的对话 " + i,
                    MemorySnapshots.repeat("为什么构建要去联网下载依赖", 4), "不要联网下依赖");
    }

    /** 等后台整理结束（最多 15 秒） */
    private static void awaitDream(Path project) throws Exception {
        long deadline = System.currentTimeMillis() + 15000;
        while (MemoryConsolidator.dreaming(project) && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertFalse("整理没有按时结束", MemoryConsolidator.dreaming(project));
    }

    @Test public void anIdleConversationIsDreamedWithItsOwnModelAndCandidatesStayPending() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = prepare(ws, "project");
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");
            SessionHandle h = m.createSession("记忆整理");
            finishedConversations(jar);
            assertTrue("这个对话自己用的就是假模型", h.llm instanceof FakeLlmClient);
            ((FakeLlmClient) h.llm).compressResult = BUILD_ANSWER;

            m.dreamNow(h);

            awaitDream(project);
            List<ProjectMemoryStore.Entry> all = new ProjectMemoryStore(project).list();
            assertEquals(1, all.size());
            ProjectMemoryStore.Entry e = all.get(0);
            assertTrue(e.candidate);
            assertFalse("默认进待核验区", e.verified);
            assertEquals("dream", e.candidateTrigger);
            assertTrue(e.source, e.source.contains("会话 done-"));
        } finally { m.shutdown(); }
    }

    /** memory.autoApproveVerified=true：置信度 ≥0.9 且不矛盾的自动核验，并进索引 */
    @Test public void autoApproveVerifiesHighConfidenceCandidatesWhenTurnedOn() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config first = Config.load(jar);
        Files.write(first.externalFile(), "memory.autoApproveVerified=true\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = prepare(ws, "project");
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");
            SessionHandle h = m.createSession("自动核验");
            finishedConversations(jar);
            ((FakeLlmClient) h.llm).compressResult = BUILD_ANSWER;
            m.dreamNow(h);
            awaitDream(project);
            List<ProjectMemoryStore.Entry> all = new ProjectMemoryStore(project).list();
            assertEquals(1, all.size());
            assertTrue(all.get(0).verified);
            assertEquals(1, new ProjectMemoryStore(project).verifiedIndex(10).size());
            assertTrue("核验过的进索引", new String(Files.readAllBytes(project.resolve(".minion/memory/MEMORY.md")), StandardCharsets.UTF_8)
                    .contains("构建一律走离线"));
        } finally { m.shutdown(); }
    }

    /** 有对话正在跑的时候不发起带模型的整理（侧路请求会抢它正用的带宽）；跑完了再排就照常（2026-12-10 审计 P1 #33） */
    @Test public void aRunningConversationPostponesTheModelDream() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = prepare(ws, "project");
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");
            SessionHandle h = m.createSession("还在跑");
            finishedConversations(jar);
            ((FakeLlmClient) h.llm).compressResult = BUILD_ANSWER;
            h.running = true;
            m.dreamNow(h);
            assertFalse("有对话在跑：没起后台整理", MemoryConsolidator.dreaming(project));
            assertTrue("什么都没写", new ProjectMemoryStore(project).list().isEmpty());
            assertFalse("连锁文件都没动", Files.exists(project.resolve(".minion/.consolidate-lock")));

            h.running = false;
            m.dreamNow(h);
            awaitDream(project);
            assertEquals("空闲下来再排：照常提炼", 1, new ProjectMemoryStore(project).list().size());
        } finally { m.shutdown(); }
    }

    /** 没有可用模型（或开关关着）时的行为 */
    @Test public void withoutAModelOnlyTheIndexIsRebuiltAndTheSwitchTurnsItOff() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path project = prepare(ws, "project");
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");
            SessionHandle h = m.createSession("没有模型");
            finishedConversations(jar);
            h.llm = null;
            m.dreamNow(h);
            assertFalse("没有模型不起后台线程", MemoryConsolidator.dreaming(project));
            assertTrue("索引照常整理：锁文件记下了这一次", Files.isRegularFile(project.resolve(".minion/.consolidate-lock")));
            assertTrue(new ProjectMemoryStore(project).list().isEmpty());
        } finally { m.shutdown(); }

        // memory.dream.enabled=false：什么都不做
        Path offJar = tmp.newFolder("off-jar").toPath();
        Config first = Config.load(offJar);
        Files.write(first.externalFile(), "memory.dream.enabled=false\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        WorkspaceManager offWs = WorkspaceManager.load(offJar);
        Path offProject = prepare(offWs, "off-project");
        Manager off = new Manager(Config.load(offJar), offJar, offWs, ModelManager.load(offJar));
        try {
            off.switchWorkspace("projA");
            SessionHandle h = off.createSession("关着的");
            for (int i = 0; i < 5; i++)
                MemorySnapshots.write(WorkspaceManager.sessionDirFor(offJar, "projA"), "done-" + i, "已结束的对话 " + i,
                        MemorySnapshots.repeat("为什么构建要去联网下载依赖", 4), "不要联网下依赖");
            ((FakeLlmClient) h.llm).compressResult = BUILD_ANSWER;
            off.dreamNow(h);
            assertFalse(MemoryConsolidator.dreaming(offProject));
            assertFalse("开关关着不整理", Files.exists(offProject.resolve(".minion/.consolidate-lock")));
            assertTrue(new ProjectMemoryStore(offProject).list().isEmpty());
        } finally { off.shutdown(); }
    }

    /** 对话停下来那个点会排一次整理；同一个空间 5 分钟内不重复排；删掉的对话不排 */
    @Test public void goingIdleSchedulesOneDreamPerWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        prepare(ws, "project");
        Manager m = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        try {
            m.switchWorkspace("projA");
            SessionHandle a = m.createSession("对话甲"), b = m.createSession("对话乙");
            // 通知器换成记录用的：这里只关心「停下来」那个点有没有排整理
            java.lang.reflect.Constructor<com.minion.core.notify.Notifier> ctor = com.minion.core.notify.Notifier.class
                    .getDeclaredConstructor(String.class, com.minion.core.notify.Notifier.Sender.class);
            ctor.setAccessible(true);
            com.minion.core.notify.Notifier.Sender sender = new com.minion.core.notify.Notifier.Sender() {
                @Override public boolean send(String title, String message) { return true; }
                @Override public boolean send(String title, String message, Runnable onClick) { return true; }
            };
            java.lang.reflect.Field notifier = SessionManager.class.getDeclaredField("notifier");
            notifier.setAccessible(true);
            notifier.set(m, ctor.newInstance("tray", sender));
            java.lang.reflect.Method finished = SessionManager.class.getDeclaredMethod("notifyRunningChanged", SessionHandle.class, boolean.class);
            finished.setAccessible(true);
            finished.invoke(m, a, false);                          // 甲跑完了，空闲下来
            assertEquals(java.util.Collections.singletonList("projA"), new ArrayList<String>(dreamRequests(m).keySet()));
            assertFalse("乙也跑完了：同一个空间刚排过，不重复排", m.scheduleDream(b));
            b.deleted = true;
            dreamRequests(m).clear();                              // 把「刚排过」撇开，只看「删掉的对话」这一个条件
            assertFalse("删掉的对话不排", m.scheduleDream(b));
            assertTrue(dreamRequests(m).isEmpty());
            m.dreamNow(b);
            assertTrue(dreamRequests(m).isEmpty());
        } finally { m.shutdown(); }
    }

    /** memory.llmRecall.enabled 从配置接到每个对话的 AgentLoop（默认关） */
    @Test public void theRerankSwitchIsReadFromTheConfigForEveryConversation() throws Exception {
        Path onJar = tmp.newFolder("on-jar").toPath();
        Files.write(Config.load(onJar).externalFile(), "memory.llmRecall.enabled=true\n"
                .getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        WorkspaceManager onWs = WorkspaceManager.load(onJar);
        prepare(onWs, "on-project");
        Manager on = new Manager(Config.load(onJar), onJar, onWs, ModelManager.load(onJar));
        try {
            on.switchWorkspace("projA");
            assertTrue(on.createSession("精排开着").loop.llmRecallEnabled());
        } finally { on.shutdown(); }

        Path offJar = tmp.newFolder("off-jar").toPath();
        WorkspaceManager offWs = WorkspaceManager.load(offJar);
        prepare(offWs, "off-project");
        Manager off = new Manager(Config.load(offJar), offJar, offWs, ModelManager.load(offJar));
        try {
            off.switchWorkspace("projA");
            assertFalse("默认关", off.createSession("默认").loop.llmRecallEnabled());
        } finally { off.shutdown(); }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> dreamRequests(SessionManager m) throws Exception {
        java.lang.reflect.Field field = SessionManager.class.getDeclaredField("dreamRequested");
        field.setAccessible(true);
        return (Map<String, Long>) field.get(m);
    }
}
