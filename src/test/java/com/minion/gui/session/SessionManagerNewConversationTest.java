package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/** /new [项目名]：在指定项目新建对话并打开（真接线，无界面）。项目清单本身的交互见 ProjectSidebarViewNewConversationFxTest。 */
public class SessionManagerNewConversationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private Manager m;

    private SessionHandle open(String folder) throws Exception {
        Path jar = tmp.newFolder(folder).toPath();
        m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        SessionHandle h = m.createSession("当前");
        m.activateSession(h);
        return h;
    }

    private void addProject(String name) throws Exception {
        assertTrue(m.addWorkspace(name, tmp.newFolder(name).toString(), null, null));
    }

    @Test public void aNamedProjectGetsTheConversationAndOpensIt() throws Exception {
        try {
            SessionHandle first = open("named");
            addProject("科室材料");
            String feedback = m.newConversationIn("科室");
            assertEquals("default", first.workspaceName);
            assertEquals("科室材料", m.workspaces().currentName());
            SessionHandle created = m.currentSession();
            assertNotNull(created);
            assertNotSame(first, created);
            assertEquals("科室材料", created.workspaceName);
            assertTrue(feedback, feedback.startsWith("已在「科室材料」新建对话"));
            assertFalse(feedback, feedback.contains("其他项目"));
        } finally { m.shutdown(); }
    }

    @Test public void withoutANameTheCurrentProjectIsUsedAndTheOthersAreMentioned() throws Exception {
        try {
            open("noname");
            addProject("科室材料");
            String feedback = m.newConversationIn(null);
            assertEquals("default", m.currentSession().workspaceName);
            assertTrue("默认工作空间在反馈里显示为项目名", feedback.startsWith("已在「默认项目」新建对话"));
            assertTrue(feedback, feedback.contains("其他项目：科室材料") && feedback.contains("/new <项目名>"));
        } finally { m.shutdown(); }
    }

    @Test public void withASingleProjectThereIsNothingToMention() throws Exception {
        try {
            open("single");
            assertEquals("已在「默认项目」新建对话", m.newConversationIn("  "));
            assertEquals(1, m.workspaces().list().size());
        } finally { m.shutdown(); }
    }

    @Test public void unknownOrAmbiguousNamesChangeNothing() throws Exception {
        try {
            SessionHandle before = open("ambiguous");
            addProject("财务报表");
            addProject("财务分析");
            assertTrue(m.newConversationIn("不存在的").startsWith("没有叫「不存在的」的项目。可用："));
            assertTrue(m.newConversationIn("财务").startsWith("有 2 个项目都匹配「财务」：财务报表、财务分析；请写全名"));
            assertSame("没有建成任何对话", before, m.currentSession());
            assertEquals("default", m.workspaces().currentName());
        } finally { m.shutdown(); }
    }

    @Test public void aProjectWhoseDirectoryIsGoneIsRefusedBeforeSwitching() throws Exception {
        try {
            SessionHandle before = open("missing-dir");
            Path dir = tmp.newFolder("gone").toPath();
            assertTrue(m.addWorkspace("目录丢了", dir.toString(), null, null));
            Files.delete(dir);
            assertTrue(m.newConversationIn("目录丢了").startsWith("项目「目录丢了」的目录不可用"));
            assertSame(before, m.currentSession());
            assertEquals("default", m.workspaces().currentName());
        } finally { m.shutdown(); }
    }

    @Test public void theSlashCommandReachesTheSamePath() throws Exception {
        try {
            open("slash");
            addProject("科室材料");
            SessionHandle first = m.currentSession();
            m.dispatchCommand(first, "/new 科室材料");
            assertEquals("科室材料", m.currentSession().workspaceName);
            // 回显与结果要写进用户此刻看着的那个对话：写进旧对话的话，它的事件列表已停用，根本看不到
            assertNotSame(first, m.currentSession());
            assertEquals("/new 科室材料", lastEvent(m.currentSession(), com.minion.gui.session.EventList.Kind.USER_MESSAGE).text);
            assertEquals("已在「科室材料」新建对话", lastEvent(m.currentSession(), com.minion.gui.session.EventList.Kind.SYSTEM).text);
            assertNull("旧对话里不留一条看不见的回显", lastEvent(first, com.minion.gui.session.EventList.Kind.USER_MESSAGE));
            m.dispatchCommand(m.currentSession(), "/新对话 default");
            assertEquals("default", m.currentSession().workspaceName);
            assertEquals("default", m.workspaces().currentName());
        } finally { m.shutdown(); }
    }

    /** 侧栏里显示的是「默认项目」：/new 也得认这个名字；提示“可用项目”时也用显示名 */
    @Test public void theDefaultProjectCanBeNamedTheWayTheSidebarShowsIt() throws Exception {
        try {
            open("display-name");
            addProject("科室材料");
            assertTrue(m.newConversationIn("科室材料").startsWith("已在「科室材料」新建对话"));
            assertTrue(m.newConversationIn("默认项目").startsWith("已在「默认项目」新建对话"));
            assertEquals("default", m.currentSession().workspaceName);
            assertTrue(m.newConversationIn("不存在的"), m.newConversationIn("不存在的").startsWith("没有叫「不存在的」的项目。可用：默认项目、科室材料"));
        } finally { m.shutdown(); }
    }

    /** 欢迎页（没有打开的对话）输入 /new：直接建一个，不能先造一个“载体”对话再多出一个空对话 */
    @Test public void typedWithNoConversationOpenItCreatesExactlyOneAndEchoesIntoIt() throws Exception {
        Path jar = tmp.newFolder("welcome").toPath();
        m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        try {
            assertNull(m.currentSession());
            assertTrue(m.sessions().isEmpty());
            assertFalse("不是 /new 的文本：交给普通流程", m.newConversationWithoutSession("/auto"));
            assertFalse(m.newConversationWithoutSession(null));
            assertTrue(m.newConversationWithoutSession("/new 默认项目"));
            assertEquals("只建了一个对话", 1, m.sessions().size());
            assertSame(m.sessions().get(0), m.currentSession());
            assertEquals("/new 默认项目", lastEvent(m.currentSession(), com.minion.gui.session.EventList.Kind.USER_MESSAGE).text);
            assertTrue(lastEvent(m.currentSession(), com.minion.gui.session.EventList.Kind.SYSTEM).text.startsWith("已在「默认项目」新建对话"));
        } finally { m.shutdown(); }
    }

    private static com.minion.gui.session.EventList.Ev lastEvent(SessionHandle h, com.minion.gui.session.EventList.Kind kind) {
        com.minion.gui.session.EventList.Ev found = null;
        for (com.minion.gui.session.EventList.Ev e : h.controller.eventList().snapshot()) if (e.kind == kind) found = e;
        return found;
    }
}
