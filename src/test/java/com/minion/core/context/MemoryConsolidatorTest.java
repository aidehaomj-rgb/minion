package com.minion.core.context;

import com.minion.core.llm.FakeLlmClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.*;

/** §6.2 MemoryConsolidator 验收：三重门各自拦截、锁抢占/回滚、整理合并+索引重建 */
public class MemoryConsolidatorTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path root() throws Exception { return tmp.newFolder().toPath(); }

    /** 整理与条目写操作互斥：写操作持锁期间整理要等它结束再取快照，过期快照不得覆盖最新常驻索引。 */
    @Test public void consolidateWaitsForAnInFlightMutation() throws Exception {
        Path project = root();
        ProjectMemoryStore store = new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry entry = store.remember("project", "项目约定：报告使用 A4", "用户明确要求");
        store.setVerified(entry.id, true);
        final Object lock = store.mutationLock();
        final java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        Thread writer = new Thread(() -> {
            synchronized (lock) {
                held.countDown();
                try { Thread.sleep(600); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                try { store.setDisabled(entry.id, true); }
                catch (java.io.IOException ignored) { }
            }
        }, "mutation-holder");
        writer.start();
        assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS));
        new MemoryConsolidator(project, null, 24).consolidate();
        writer.join(10000);
        Path index = project.resolve(".minion").resolve("memory").resolve("MEMORY.md");
        assertFalse("唯一条目禁用后应删除常驻索引，不得残留旧内容",Files.exists(index));
    }

    /** 时间门：上次整理 <24h 拦截 */
    @Test public void timeGateBlocksFreshConsolidation() throws Exception {
        Path project = root();
        MemoryConsolidator c = new MemoryConsolidator(project, null, 24);
        Path sessions = project.resolve("sessions");
        Files.createDirectories(sessions);
        for (int i = 0; i < 6; i++)
            Files.write(sessions.resolve("s" + i + ".json"), "{}".getBytes(StandardCharsets.UTF_8));
        // 首跑无锁：时间门过、会话门过、拿锁执行（空记忆目录无操作）
        String first = c.tryConsolidate(sessions, System.currentTimeMillis());
        assertNull(first);
        // 立即再跑：时间门拦截
        MemoryConsolidator again = new MemoryConsolidator(project, null, 24);
        String blocked = again.blockedBy(sessions, System.currentTimeMillis());
        assertNotNull(blocked);
        assertTrue(blocked.contains("时间门"));
    }

    /** 会话门：新会话 <3 拦截；排除当前会话 */
    @Test public void sessionGateRequiresThreeFreshSessions() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        Files.createDirectories(sessions);
        MemoryConsolidator c = new MemoryConsolidator(project, "current", 24);
        String blocked = c.blockedBy(sessions, System.currentTimeMillis());
        assertNotNull(blocked);
        assertTrue(blocked.contains("会话门"));
        // 5 个其他 + 1 个当前（不计入）
        for (int i = 0; i < 6; i++)
            Files.write(sessions.resolve((i == 0 ? "current" : "s" + i) + ".json"),
                    "{}".getBytes(StandardCharsets.UTF_8));
        String pass = c.sessionGate(sessions, System.currentTimeMillis());
        // 扫描节流：第二次 blockedBy 会命中节流——用新实例验证会话门通过
        assertNull(new MemoryConsolidator(project, "current", 24)
                .sessionGate(sessions, System.currentTimeMillis()));
    }

    /** 排队文件不是会话：以前 <id>.queue.json 也算一个“新会话”，几个排队文件就能把会话门凑开（2026-12-10 审计 P1 #31） */
    @Test public void queueFilesDoNotCountAsFreshSessions() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        Files.createDirectories(sessions);
        for (int i = 0; i < 2; i++)
            Files.write(sessions.resolve("s" + i + ".json"), "{}".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 6; i++)
            Files.write(sessions.resolve("s" + i + ".queue.json"), "[]".getBytes(StandardCharsets.UTF_8));
        String blocked = new MemoryConsolidator(project, "current", 24).sessionGate(sessions, System.currentTimeMillis());
        assertNotNull("只有 2 个会话：不够 3 个", blocked);
        assertTrue(blocked, blocked.contains("新会话 2 < 3"));
    }

    /** 2026-12-10 复核：会话快照要攒够 20 次状态保存才重写一份，聊了几轮的会话快照还是旧的、事件日志是新的。
     *  以前会话门只看快照文件的修改时间，这样的会话被当成没动过，门比设计的紧 */
    @Test public void sessionsWhoseSnapshotIsStaleButWhoseEventLogIsFreshCountAsFresh() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        Path lock = project.resolve(".minion").resolve(".consolidate-lock");
        Files.createDirectories(lock.getParent());
        long previous = System.currentTimeMillis() - 48 * 3600_000L;
        Files.write(lock, "999999999".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(lock, java.nio.file.attribute.FileTime.fromMillis(previous));
        Files.createDirectories(sessions);
        for (int i = 0; i < MemoryConsolidator.MIN_SESSIONS; i++) {
            Path snapshot = sessions.resolve("s" + i + ".json");
            Files.write(snapshot, "{}".getBytes(StandardCharsets.UTF_8));
            Files.setLastModifiedTime(snapshot, java.nio.file.attribute.FileTime.fromMillis(previous - 3600_000L));   // 快照还是整理之前的
            Path events = Files.createDirectories(sessions.resolve(".events").resolve("s" + i));
            Files.write(events.resolve("0001.json"), "{}".getBytes(StandardCharsets.UTF_8));                        // 事件日志是新的
        }
        assertNull("事件日志有新内容的会话要算数",
                new MemoryConsolidator(project, null, 24).sessionGate(sessions, System.currentTimeMillis()));

        // 事件日志也在整理之前：真的没有新会话
        for (int i = 0; i < MemoryConsolidator.MIN_SESSIONS; i++)
            Files.setLastModifiedTime(sessions.resolve(".events").resolve("s" + i).resolve("0001.json"),
                    java.nio.file.attribute.FileTime.fromMillis(previous - 3600_000L));
        String blocked = new MemoryConsolidator(project, null, 24).sessionGate(sessions, System.currentTimeMillis());
        assertNotNull(blocked);
        assertTrue(blocked, blocked.contains("新会话 0 < 3"));
    }

    /** 进程锁：死 PID（不存在的进程）可抢占；锁内容为本机 PID */
    @Test public void lockGateSeizesDeadHolderPid() throws Exception {
        Path project = root();
        Path lock = project.resolve(".minion").resolve(".consolidate-lock");
        Files.createDirectories(lock.getParent());
        Files.write(lock, "999999999".getBytes(StandardCharsets.UTF_8));   // 必死 PID
        Files.setLastModifiedTime(lock, java.nio.file.attribute.FileTime
                .fromMillis(System.currentTimeMillis() - 2 * 3600_000L));  // >1h 也允许抢占
        MemoryConsolidator c = new MemoryConsolidator(project, null, 24);
        String gate = c.lockGate(System.currentTimeMillis());
        assertNull(gate);
        String holder = new String(Files.readAllBytes(lock), StandardCharsets.UTF_8).trim();
        assertEquals(java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0],
                holder);
    }

    /** 整理只重建派生索引，不直接改写/删除来源条目。 */
    @Test public void consolidateOnlyRebuildsVerifiedIndex() throws Exception {
        Path project = root();
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry a=store.remember("project","数据库连接约定：主机 10.0.0.1","用户明确要求");
        ProjectMemoryStore.Entry b=store.remember("project","数据库连接约定：端口 3306","用户明确要求");
        ProjectMemoryStore.Entry c=store.remember("project","独立事实：内容 C","用户明确要求");
        store.setVerified(a.id,true);store.setVerified(b.id,false);store.setVerified(c.id,true);
        Path aFile=Paths.get(store.read(a.id).location);
        String aBefore=new String(Files.readAllBytes(aFile),StandardCharsets.UTF_8);
        Files.createDirectories(project.resolve(".minion/memory"));
        new MemoryConsolidator(project, null, 24).consolidate();
        assertEquals(aBefore,new String(Files.readAllBytes(aFile),StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(Paths.get(store.read(a.id).location)));
        assertTrue(Files.isRegularFile(Paths.get(store.read(b.id).location)));
        String index = new String(Files.readAllBytes(project.resolve(".minion/memory/MEMORY.md")), StandardCharsets.UTF_8);
        assertTrue(index.contains("数据库连接约定"));
        assertTrue(index.contains("独立事实"));
        assertFalse(index.contains("端口 3306"));
        assertFalse(index.contains("MINION-METADATA"));
    }

    @Test public void sourceMutationInvalidatesDerivedMemoryIndexImmediately() throws Exception {
        Path project = root();
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry entry=store.remember("project","项目约定：报告使用 A4","用户明确要求");
        store.setVerified(entry.id,true);
        new MemoryConsolidator(project,null,24).consolidate();
        Path index=project.resolve(".minion/memory/MEMORY.md");
        assertTrue(Files.isRegularFile(index));
        store.setDisabled(entry.id,true);
        assertFalse("禁用记忆后不得继续注入旧 MEMORY.md",Files.exists(index));
        new MemoryConsolidator(project,null,24).consolidate();
        assertFalse("整理也不得复活已禁用条目的索引",Files.exists(index));
    }

    // ==================== W16：读近期会话提炼候选记忆 ====================

    private static final String BUILD_ANSWER = "{\"memories\":[{\"type\":\"project\",\"text\":\"构建一律走离线 mvn -o，不联网下依赖\","
            + "\"confidence\":0.9,\"evidence\":\"不要联网下依赖\",\"relation\":\"new\",\"related\":\"\"}]}";

    /** 三重门过了才读会话、才请求模型；带了模型才提炼候选，默认只进待核验区并标着来源会话 */
    @Test public void theDreamDistillsCandidatesOnlyWhenAGatePassesAndAModelIsGiven() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        for (int i = 0; i < 5; i++)
            MemorySnapshots.write(sessions, "done-" + i, "已结束的对话 " + i,
                    MemorySnapshots.repeat("为什么构建要去联网下载依赖", 4),
                    i == 2 ? "构建一律用 mvn -o test，不要联网下依赖" : "这是第 " + i + " 个对话的回复");
        MemorySnapshots.write(sessions, "current", "正在用的对话", MemorySnapshots.repeat("当前会话的内容", 6), "还在进行");
        FakeLlmClient model = new FakeLlmClient();
        model.compressResult = BUILD_ANSWER;

        assertNull(new MemoryConsolidator(project, "current", 24, model, false)
                .tryConsolidate(sessions, System.currentTimeMillis()));

        assertEquals("只请求一次", 1, model.completeChatRequests.size());
        assertFalse("不读触发整理的那个会话", model.completeChatRequests.get(0).contains("当前会话的内容"));
        assertTrue(model.completeChatRequests.get(0).contains("会话 done-2"));
        List<ProjectMemoryStore.Entry> all = new ProjectMemoryStore(project).list();
        assertEquals(1, all.size());
        assertTrue(all.get(0).candidate);
        assertFalse("默认进待核验区", all.get(0).verified);
        assertEquals("dream", all.get(0).candidateTrigger);
        assertTrue(all.get(0).source, all.get(0).source.contains("会话 done-2"));
        int files = 0;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(sessions)) { for (Path p : ds) files++; }
        assertEquals("会话文件只读不写", 6, files);

        // 刚整理过：时间门拦下，不再请求模型，也不多写条目
        FakeLlmClient again = new FakeLlmClient();
        again.compressResult = BUILD_ANSWER;
        String blocked = new MemoryConsolidator(project, "current", 24, again, true)
                .tryConsolidate(sessions, System.currentTimeMillis());
        assertTrue(blocked, blocked.contains("时间门"));
        assertTrue(again.completeChatRequests.isEmpty());
        assertEquals(1, new ProjectMemoryStore(project).list().size());
    }

    /** 没给模型（或开关关着）：不读会话、不写候选，索引照常重建 */
    @Test public void withoutAModelNothingIsDistilledAndTheIndexIsStillRebuilt() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        for (int i = 0; i < 5; i++)
            MemorySnapshots.write(sessions, "done-" + i, "已结束的对话 " + i, MemorySnapshots.repeat("为什么构建要去联网下载依赖", 4), null);
        ProjectMemoryStore store = new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry verified = store.remember("project", "独立事实：内容 C", "用户明确要求");
        store.setVerified(verified.id, true);
        MemoryConsolidator c = new MemoryConsolidator(project, null, 24);
        assertNull(c.dream(sessions, 0));
        assertNull(c.tryConsolidate(sessions, System.currentTimeMillis()));
        assertEquals(1, store.list().size());
        assertTrue(Files.isRegularFile(project.resolve(".minion/memory/MEMORY.md")));
    }

    /** 只读上次整理之后有新内容的会话 */
    @Test public void onlySessionsNewerThanThePreviousRunAreRead() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        MemorySnapshots.write(sessions, "old", "很早的对话", MemorySnapshots.repeat("很早的问题", 5), "旧会话里的约定：每周备份一次");
        Path lock = project.resolve(".minion").resolve(".consolidate-lock");
        Files.createDirectories(lock.getParent());
        Files.write(lock, "999999999".getBytes(StandardCharsets.UTF_8));
        long previous = System.currentTimeMillis() - 48 * 3600_000L;
        Files.setLastModifiedTime(lock, java.nio.file.attribute.FileTime.fromMillis(previous));
        Files.setLastModifiedTime(sessions.resolve("old.json"), java.nio.file.attribute.FileTime.fromMillis(previous - 3600_000L));
        for (int i = 0; i < 5; i++)
            MemorySnapshots.write(sessions, "fresh-" + i, "新近的对话 " + i, MemorySnapshots.repeat("为什么构建要去联网下载依赖", 4), "不要联网下依赖");
        FakeLlmClient model = new FakeLlmClient();
        model.compressResult = BUILD_ANSWER;

        assertNull(new MemoryConsolidator(project, null, 24, model, false).tryConsolidate(sessions, System.currentTimeMillis()));

        assertEquals("读了会话就该请求一次模型", 1, model.completeChatRequests.size());
        String prompt = model.completeChatRequests.get(0);
        assertFalse("上次整理之前就结束的会话不读", prompt.contains("旧会话里的约定"));
        assertTrue(prompt, prompt.contains("会话 fresh-1"));
        List<ProjectMemoryStore.Entry> distilled = new ProjectMemoryStore(project).list();
        assertEquals(1, distilled.size());
        assertTrue(distilled.get(0).source.contains("会话 fresh-"));
    }

    /** 带模型的整理在单独的线程上跑，不占调用方的线程；同一个项目同时只跑一个 */
    @Test public void theDreamRunsOffTheCallersThreadAndOnlyOncePerProject() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        for (int i = 0; i < 5; i++)
            MemorySnapshots.write(sessions, "done-" + i, "已结束的对话 " + i, MemorySnapshots.repeat("为什么构建要去联网下载依赖", 4), "不要联网下依赖");
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<String> thread = new java.util.concurrent.atomic.AtomicReference<String>();
        FakeLlmClient slow = new FakeLlmClient() {
            @Override public String completeChat(List<com.minion.core.llm.Message> m, String s) throws com.minion.core.llm.LlmException {
                thread.set(Thread.currentThread().getName());
                entered.countDown();
                try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { }
                return super.completeChat(m, s);
            }
        };
        slow.compressResult = BUILD_ANSWER;

        assertTrue(MemoryConsolidator.dreamAsync(slow, false, project, null, sessions, 24));
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(MemoryConsolidator.dreaming(project));
        assertEquals("minion-memory-dream", thread.get());
        org.junit.Assert.assertNotEquals(Thread.currentThread().getName(), thread.get());
        assertFalse("同一个项目不并发整理", MemoryConsolidator.dreamAsync(new FakeLlmClient(), false, project, null, sessions, 24));
        Path elsewhere = tmp.newFolder("elsewhere").toPath();       // 另一个没在整理的项目：只看「没有模型」这一个条件
        assertFalse("没有模型不排", MemoryConsolidator.dreamAsync(null, false, elsewhere, null, sessions, 24));
        assertFalse(MemoryConsolidator.dreaming(elsewhere));

        release.countDown();
        long deadline = System.currentTimeMillis() + 15000;
        while (MemoryConsolidator.dreaming(project) && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertFalse(MemoryConsolidator.dreaming(project));
        List<ProjectMemoryStore.Entry> all = new ProjectMemoryStore(project).list();
        assertEquals(1, all.size());
        assertTrue(all.get(0).candidate);
        assertFalse(all.get(0).verified);
        assertTrue("整理完锁文件记录的是本次时间", Files.isRegularFile(project.resolve(".minion").resolve(".consolidate-lock")));
    }

    @Test public void immediateConsolidationUsesTheSameProjectMutex() throws Exception {
        Path project=root(),sessions=project.resolve("sessions");
        MemorySnapshots.write(sessions,"done","偏好",MemorySnapshots.repeat("以后先给结论",2),"好的");
        java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);
        FakeLlmClient slow=new FakeLlmClient(){
            @Override public String completeChat(java.util.List<com.minion.core.llm.Message> m,String s) throws com.minion.core.llm.LlmException {
                entered.countDown();try{release.await(10,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ignored){}
                return super.completeChat(m,s);
            }
        };
        slow.compressResult=BUILD_ANSWER;
        Thread first=new Thread(()->{try{new MemoryConsolidator(project,null,24,slow,false).consolidateNow(sessions);}catch(Exception ignored){}});
        first.start();assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS));
        try{new MemoryConsolidator(project,null,24).consolidateNow(sessions);fail("同项目立即整理必须互斥");}
        catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("正在整理"));}
        release.countDown();first.join(10000);assertFalse(first.isAlive());assertFalse(MemoryConsolidator.dreaming(project));
    }

    /** 能力补齐 WP5：整理这一步带回统计——留给人工的条数、原因分布、影子评估（开关关着时够得上自动核验资格的条数）；只有条数，没有内容 */
    @Test public void theDreamReportsWhatWasLeftForManualReviewAndTheShadowVerdicts() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        MemorySnapshots.write(sessions, "done-1", "偏好", java.util.Arrays.asList(
                "以后回答先用一句话给结论，再给依据", "上次那个排障过程太长了", "结论埋在最后不好找", "先结论后依据", "就这么办"),
                "好的，之后先给结论再给依据。");
        MemorySnapshots.write(sessions, "done-2", "排障", MemorySnapshots.repeat("为什么构建要去联网下载依赖", 4),
                "构建一律用 mvn -o test，不要联网下依赖");
        FakeLlmClient model = new FakeLlmClient();
        model.compressResult = "{\"memories\":["
                + "{\"type\":\"feedback\",\"text\":\"回答先给结论，再给依据\",\"confidence\":0.95,"
                + "\"evidence\":\"以后回答先用一句话给结论，再给依据\",\"relation\":\"new\",\"related\":\"\"},"
                + "{\"type\":\"project\",\"text\":\"构建一律走离线 mvn -o，不联网下依赖\",\"confidence\":0.95,"
                + "\"evidence\":\"构建一律用 mvn -o test，不要联网下依赖\",\"relation\":\"new\",\"related\":\"\"}]}";

        AutoDreamExtractor.Report report = new MemoryConsolidator(project, "current", 24, model, false).dream(sessions, 0);

        assertNotNull(report);
        assertEquals(2, report.proposed.size());
        assertEquals(0, report.verified);
        assertEquals(2, report.approvalSkipped);
        assertEquals("开关关着：其中 1 条开了就会被自动核验", 1, report.shadowEligible);
        String line = report.summary();
        assertTrue(line, line.startsWith("自动核验 0 条，留给人工 2 条（原因 {eligible=1, type=1}"));
        assertTrue(line, line.contains("证据来源 {assistant=1, real_user=1}"));
        for (ProjectMemoryStore.Entry e : report.proposed) {
            assertNotNull(e.shadowEligible);
            assertFalse("统计里不放内容", line.contains(e.text));
        }
    }
}
