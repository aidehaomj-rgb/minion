package com.minion.core.cli;

import com.minion.core.agent.Session;
import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class HeadlessSessionsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void exactResumeRestoresMessagesAndOriginalIdAcrossStoreInstances() throws Exception {
        Path work = tmp.newFolder("project").toPath();
        SessionStore first = HeadlessSessions.store(work);
        Session original = Session.create(work.toString(), "intranet-model");
        original.modelDisplayName = "内网模型";
        original.messages.add(Message.realUser("保留这条上下文"));
        first.save(original);

        SessionStore afterRestart = HeadlessSessions.store(work);
        Session resumed = HeadlessSessions.resume(afterRestart, work, original.id);
        assertEquals(original.id, resumed.id);
        assertEquals("内网模型", resumed.modelDisplayName);
        assertEquals(1, resumed.messages.size());
        assertEquals("保留这条上下文", resumed.messages.get(0).content);
    }

    @Test public void continueSelectsLatestWorkspaceSession() throws Exception {
        Path work = tmp.newFolder("project").toPath();
        SessionStore store = HeadlessSessions.store(work);
        Session older = Session.create(work.toString(), "m");
        store.save(older);
        Thread.sleep(2);
        Session newer = Session.create(work.toString(), "m");
        store.save(newer);
        assertEquals(newer.id, HeadlessSessions.resume(store, work, null).id);
    }

    @Test public void noHistoryAndUnknownIdFailBeforeModelWork() throws Exception {
        Path work = tmp.newFolder("project").toPath();
        SessionStore store = HeadlessSessions.store(work);
        assertFailure(store, work, null, "没有可续跑");
        assertFailure(store, work, "does-not-exist", "不存在");
        assertFailure(store, work, "", "不能为空");
    }

    @Test public void copiedSessionFromAnotherWorkspaceIsRejected() throws Exception {
        Path firstWork = tmp.newFolder("first").toPath(), secondWork = tmp.newFolder("second").toPath();
        Session foreign = Session.create(firstWork.toString(), "m");
        HeadlessSessions.store(secondWork).save(foreign);
        assertFailure(HeadlessSessions.store(secondWork), secondWork, foreign.id, "跨项目");
    }

    private static void assertFailure(SessionStore store, Path work, String id, String expected) {
        try {
            HeadlessSessions.resume(store, work, id);
            fail("应当拒绝续跑");
        } catch (IOException failure) {
            assertTrue(failure.getMessage(), failure.getMessage().contains(expected));
        }
    }
}
