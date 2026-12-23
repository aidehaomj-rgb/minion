package com.minion.gui.session;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionCleanup;
import com.minion.core.storage.SessionLock;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 打开的对话对别的窗口 / 进程的会话清理是受保护的：活跃会话锁跟着句柄走，打开 / 新建时取得，关闭时释放。 */
public class SessionManagerLockTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class Manager extends SessionManager {
        Manager(Path jar, WorkspaceManager ws) {
            super(message -> ConfirmUi.Decision.REJECT, Config.load(jar), jar, ws,
                    ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private static Session saveSession(Path sdir, String title) throws Exception {
        Session s = Session.create("project", "deepseek-v4-flash");
        s.title = title;
        s.messages.add(com.minion.core.llm.Message.user("已保存的要求"));
        new SessionStore(sdir).save(s);
        return s;
    }

    /** 把这个会话的落盘文件时间拨到 10 天前，模拟它早就没写过；过期与否只看这些时间。 */
    private static void age(Path sdir, String id) throws Exception {
        FileTime old = FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(10));
        Path events = sdir.resolve(".events").resolve(id);
        if (Files.isDirectory(events))
            try (java.nio.file.DirectoryStream<Path> evs = Files.newDirectoryStream(events, "*.json")) {
                for (Path ev : evs) Files.setLastModifiedTime(ev, old);
            }
        Files.setLastModifiedTime(sdir.resolve(id + ".json"), old);
    }

    /** 另一个窗口的口径：保护名单是它自己的，里面没有这个会话。 */
    private static int cleanupAsAnotherWindow(Path sdir) {
        return SessionCleanup.cleanup(sdir, 7, Collections.<String>emptySet(), System.currentTimeMillis());
    }

    @Test public void anOpenedConversationSurvivesAnotherWindowsCleanup() throws Exception {
        Path jar = tmp.getRoot().toPath();
        WorkspaceManager ws = TempWorkspaces.load(jar);
        Path sdir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Session saved = saveSession(sdir, "存量");
        Manager m = new Manager(jar, ws);
        try {
            SessionHandle h = m.findSession(saved.id);
            m.activateSession(h);
            assertTrue(h.isLoaded());
            assertTrue("打开后由句柄持有跨进程会话锁", SessionLock.isHeld(sdir, saved.id));
            age(sdir, saved.id);
            assertEquals("另一个窗口的清理不该删掉本窗口正打开的会话", 0, cleanupAsAnotherWindow(sdir));
            assertTrue(Files.exists(sdir.resolve(saved.id + ".json")));
        } finally { m.shutdown(); }
        assertFalse("关闭窗口时释放", SessionLock.isHeld(sdir, saved.id));
    }

    /** 工作空间改名会把整个会话目录挪走：Windows 上目录里有句柄开着就挪不动，所以要先放锁、迁完再按新目录重新取得。 */
    @Test public void renamingTheWorkspaceMovesTheLockWithTheSessionDirectory() throws Exception {
        Path jar = tmp.getRoot().toPath();
        WorkspaceManager ws = TempWorkspaces.load(jar);
        String oldName = ws.currentName();
        Path oldDir = WorkspaceManager.sessionDirFor(jar, oldName);
        Session saved = saveSession(oldDir, "存量");
        Manager m = new Manager(jar, ws);
        try {
            SessionHandle h = m.findSession(saved.id);
            m.activateSession(h);
            assertTrue(SessionLock.isHeld(oldDir, saved.id));
            assertTrue(m.renameWorkspace(oldName, "主空间"));
            Path newDir = WorkspaceManager.sessionDirFor(jar, "主空间");
            assertFalse(Files.exists(oldDir));
            assertTrue("会话目录挪走以后，锁按新目录重新取得", SessionLock.isHeld(newDir, saved.id));
            age(newDir, saved.id);
            assertEquals("改名后打开的会话仍受保护", 0, SessionCleanup.cleanup(newDir, 7,
                    Collections.<String>emptySet(), System.currentTimeMillis()));
            assertTrue(Files.exists(newDir.resolve(saved.id + ".json")));
        } finally { m.shutdown(); }
    }

    @Test public void theLockFollowsTheHandleFromOpenToClose() throws Exception {
        Path jar = tmp.getRoot().toPath();
        WorkspaceManager ws = TempWorkspaces.load(jar);
        Path sdir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Session saved = saveSession(sdir, "存量");
        Manager m = new Manager(jar, ws);
        try {
            assertFalse("没打开的会话不持锁", SessionLock.isHeld(sdir, saved.id));
            SessionHandle opened = m.findSession(saved.id);
            assertFalse("列表里的占位句柄不持锁", SessionLock.isHeld(sdir, saved.id));
            m.activateSession(opened);
            assertTrue(SessionLock.isHeld(sdir, saved.id));
            m.activateSession(opened);
            assertTrue("重复打开不掉锁", SessionLock.isHeld(sdir, saved.id));

            SessionHandle created = m.createSession("新建");
            assertTrue("新建的对话同样持锁", SessionLock.isHeld(sdir, created.id));
            m.deleteSession(created);
            assertFalse("删除对话即释放", SessionLock.isHeld(sdir, created.id));
            assertTrue("删别的对话不影响这一个", SessionLock.isHeld(sdir, saved.id));
        } finally { m.shutdown(); }
        assertFalse("关闭窗口时释放", SessionLock.isHeld(sdir, saved.id));
        age(sdir, saved.id);
        assertEquals("关闭以后它才按过期规则被清理", 1, cleanupAsAnotherWindow(sdir));
        assertFalse(Files.exists(sdir.resolve(saved.id + ".json")));
    }
}
