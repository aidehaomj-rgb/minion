package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 返工回归（2.4.47 审查 P1-1）：从会话视图派生出来的浏览器委托门，必须和别的对话一样锚到根项目门。
 * 生产里的父门本来就是会话视图，所以这里的派生门一律从「根门的会话视图」上派生，不从根门直接派生。
 * 锚错了的后果有三样：确认卡的询问锁和别的对话不是同一把（并发进界面、串改规则文本）；「允许并写规则」找不到设置文件，
 * 退化成写全局整工具白名单；工作区根取不到。纯内存，不弹真窗口。
 */
public class BrowserChildGateRootOwnerRegressionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Config config;
    private Path root;

    @Before public void setup() throws Exception {
        root = tmp.getRoot().toPath();
        config = Config.load(root);
    }

    /** 高危的假浏览器工具：isHighRisk 恒为 true，走完整管线落到默认询问 */
    private static Tool action() {
        return new Tool() {
            @Override public String name() { return "BrowserAction"; }
            @Override public String description() { return "浏览器动作（测试用）"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
        };
    }

    private static JsonObject args() { return JsonParser.parseString("{\"action\":\"click\",\"selector\":\"#ok\"}").getAsJsonObject(); }

    private static Object call(Object target, String method) throws Exception {
        Method m = ConfirmGate.class.getDeclaredMethod(method);
        m.setAccessible(true);
        try { return m.invoke(target); }
        catch (java.lang.reflect.InvocationTargetException e) { throw (Exception) e.getCause(); }
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = ConfirmGate.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    /** 这扇门用来串行确认卡的那把锁（根门上的 askLock）此刻是否在当前线程手里 */
    private static boolean holdsCardQueue(ConfirmGate anyGateOfThisProject) throws Exception {
        return ((ReentrantLock) field(call(anyGateOfThisProject, "owner"), "askLock")).isHeldByCurrentThread();
    }

    // ==================== 锚到根 ====================

    @Test public void aGateDerivedFromASessionViewStillAnchorsToTheProjectGate() throws Exception {
        ConfirmGate projectGate = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.REJECT));
        ConfirmGate parentView = projectGate.forSession("sP");
        ConfirmGate derived = ConfirmGate.forBrowserChild(parentView, "sP-agent-c1");

        assertSame("根门自己是根", projectGate, call(projectGate, "owner"));
        assertSame("普通会话视图的根是根门", projectGate, call(parentView, "owner"));
        assertSame("套在会话视图上的派生门也要落到根门", projectGate, call(derived, "owner"));

        Object queue = field(projectGate, "askLock");
        assertNotSame("每个实例自己那把锁确实各是各的", queue, field(parentView, "askLock"));
        assertNotSame(queue, field(derived, "askLock"));
        assertSame("父会话视图排队用的就是根门那把", queue, field(call(parentView, "owner"), "askLock"));
        assertSame("派生门排队用的也是根门那把", queue, field(call(derived, "owner"), "askLock"));
        assertEquals("派生门还是挂在父会话视图上（规则链不变）", parentView, field(derived, "project"));
    }

    @Test public void settingsFilesAndWorkspaceRootAreTheOnesOnTheProjectGate() throws Exception {
        ConfirmGate projectGate = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.REJECT));
        Path project = tmp.getRoot().toPath().resolve("p").resolve(".minion").resolve("settings.json");
        Path local = tmp.getRoot().toPath().resolve("p").resolve(".minion").resolve("settings.local.json");
        projectGate.setProjectSettings(project, local);
        projectGate.setWorkspaceRoot(tmp.getRoot().toPath());
        ConfirmGate parentView = projectGate.forSession("sP");
        ConfirmGate derived = ConfirmGate.forBrowserChild(parentView, "sP-agent-c1");

        assertEquals(project, call(derived, "projectSettingsFile"));
        assertEquals(local, call(derived, "localSettingsFile"));
        assertEquals(project, call(parentView, "projectSettingsFile"));
        Path expected = ((Path) call(parentView, "workspaceRoot")).toRealPath();
        assertEquals("派生门看到的工作区根和父会话视图是同一个", expected, ((Path) call(derived, "workspaceRoot")).toRealPath());
    }

    // ==================== 确认卡排队：同一把锁 ====================

    /** 一次只许一个人在里面的假界面：进来先登记，等到放行再回答 */
    private static final class OneAtATimeUi implements ConfirmUi {
        final AtomicInteger inside = new AtomicInteger(), peak = new AtomicInteger(), served = new AtomicInteger();
        final AtomicBoolean enteredWithoutTheQueueLock = new AtomicBoolean();
        final CountDownLatch firstEntered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile ConfirmGate anyGateOfThisProject;
        volatile Decision answer = ConfirmUi.Decision.REJECT;

        @Override public Decision ask(String message) {
            int now = inside.incrementAndGet();
            for (int seen = peak.get(); now > seen && !peak.compareAndSet(seen, now); seen = peak.get()) { }
            served.incrementAndGet();
            try { if (!holdsCardQueue(anyGateOfThisProject)) enteredWithoutTheQueueLock.set(true); }
            catch (Exception broken) { throw new AssertionError(broken); }
            firstEntered.countDown();
            try { release.await(30, TimeUnit.SECONDS); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            finally { inside.decrementAndGet(); }
            return answer;
        }
    }

    /** 第二张卡由谁来问 */
    private interface SecondAsker { ConfirmGate pick(ConfirmGate projectGate); }

    /** 派生门的卡还开着时，另一扇门来问用户：只能排在后面 */
    private void cardsSerialize(SecondAsker second) throws Exception {
        OneAtATimeUi ui = new OneAtATimeUi();
        ui.answer = ConfirmUi.Decision.APPROVE;
        ConfirmGate projectGate = new ConfirmGate(config, ui);
        ui.anyGateOfThisProject = projectGate;
        ConfirmGate derived = ConfirmGate.forBrowserChild(projectGate.forSession("sP"), "sP-agent-c1");
        ConfirmGate other = second.pick(projectGate);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> childCard = pool.submit(() -> derived.check(action(), args()));
            assertTrue("派生门的确认卡进了界面", ui.firstEntered.await(10, TimeUnit.SECONDS));
            assertFalse("进界面时拿着根门的询问锁", ui.enteredWithoutTheQueueLock.get());

            Future<Boolean> otherCard = pool.submit(() -> other.check(action(), args()));
            Thread.sleep(400);
            assertEquals("派生门的卡还没答完：另一扇门进不了界面", 1, ui.served.get());
            assertFalse("它在询问锁外面排着", otherCard.isDone());

            ui.release.countDown();
            assertTrue(childCard.get(10, TimeUnit.SECONDS));
            assertTrue(otherCard.get(10, TimeUnit.SECONDS));
            assertEquals("放行之后第二张卡才进来", 2, ui.served.get());
            assertEquals("同一时刻界面里只有一张卡", 1, ui.peak.get());
            assertFalse("两张卡都是在询问锁里进的界面", ui.enteredWithoutTheQueueLock.get());
        } finally {
            ui.release.countDown();
            pool.shutdownNow();
        }
    }

    @Test public void anotherConversationsCardWaitsWhileTheChildsCardIsOpen() throws Exception {
        cardsSerialize(projectGate -> projectGate.forSession("sQ"));
    }

    @Test public void theParentsOwnCardWaitsWhileTheChildsCardIsOpen() throws Exception {
        cardsSerialize(projectGate -> projectGate.forSession("sP"));
    }

    @Test public void theProjectGateItselfWaitsWhileTheChildsCardIsOpen() throws Exception {
        cardsSerialize(projectGate -> projectGate);
    }

    // ==================== 「允许并写规则」落在哪里 ====================

    private boolean whitelistedGlobally(String tool) {
        for (String each : config.whitelistTools()) if (tool.equalsIgnoreCase(each.trim())) return true;
        return false;
    }

    @Test public void allowAndWriteRuleOnAChildCardWritesTheProjectRuleNotTheGlobalWhitelist() throws Exception {
        Path project = tmp.getRoot().toPath().resolve("p").resolve(".minion").resolve("settings.json");
        Path local = tmp.getRoot().toPath().resolve("p").resolve(".minion").resolve("settings.local.json");
        final List<String> askedOn = new ArrayList<String>();
        ConfirmUi ui = new ConfirmUi() {
            @Override public Decision ask(String message) {
                askedOn.add(Thread.currentThread().getName());
                return Decision.APPROVE_WHITELIST;   // 「允许并写规则」
            }
            @Override public String editedRule() { return "BrowserAction"; }
        };
        ConfirmGate projectGate = new ConfirmGate(config, ui);
        projectGate.setProjectSettings(project, local);
        projectGate.setWorkspaceRoot(tmp.getRoot().toPath());
        ConfirmGate derived = ConfirmGate.forBrowserChild(projectGate.forSession("sP"), "sP-agent-c1");

        assertTrue(derived.check(action(), args()));
        assertEquals(1, askedOn.size());

        assertTrue("规则写进了这个项目的 settings.json", Files.isRegularFile(project));
        String written = new String(Files.readAllBytes(project), StandardCharsets.UTF_8);
        assertTrue(written, written.contains("BrowserAction"));
        assertTrue(written, written.contains("\"allow\""));
        assertFalse("没有退化成全局整工具白名单", whitelistedGlobally("BrowserAction"));
        Path external = config.externalFile();
        if (external != null && Files.isRegularFile(external)) {
            String text = new String(Files.readAllBytes(external), StandardCharsets.UTF_8);
            assertFalse("外部 config.properties 没被写入：" + text, text.contains("confirm.whitelist.tools=browseraction"));
        }

        // 规则落盘之后根门的规则库被重建：别的对话也按这条项目规则放行，不再问
        assertTrue(projectGate.forSession("sQ").check(action(), args()));
        assertEquals("按项目规则放行，不再问", 1, askedOn.size());
    }
}
