package com.minion.gui.chat;

import com.minion.core.agent.ChildArtifactManifest;
import com.minion.core.agent.ChildResultPresenter;
import com.minion.gui.chat.TranscriptModel.AgentCell;
import com.minion.gui.chat.TranscriptModel.AgentsBlock;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.*;

/** 2.4.45 B1：子任务成果出处摘要显示在现有子任务卡片的明细里；不新增按钮或面板。 */
public class ChildArtifactCardTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    @Test public void artifactLineShowsInTheExistingCardDetailAfterTheChildReturns() {
        ChildArtifactManifest manifest = new ChildArtifactManifest();
        manifest.schemaVersion = 1; manifest.siteId = "portal-east"; manifest.kind = "table";
        manifest.status = "complete"; manifest.childId = "child-7"; manifest.attempt = 1; manifest.rowCount = 2;
        String line = ChildResultPresenter.line(manifest, null);

        TranscriptModel model = new TranscriptModel();
        String id = "child-7";
        model.accept(new Ev(Kind.SUB_AGENT_START, "任务: 采集 east", null, id));
        model.accept(new Ev(Kind.SUB_AGENT_DONE, "已导出 east", null, id));
        AgentCell cell = ((AgentsBlock) model.blocks().get(0)).cells.get(id);
        assertFalse(AgentsCard.detailText(cell, "worker", 1000000, null, null).contains("成果出处"));

        String detail = AgentsCard.detailText(cell, "worker", 1000000, null, line);
        assertTrue(detail, detail.contains("—— 输出 ——"));
        assertTrue(detail, detail.contains("—— 成果出处 ——\nportal-east · table · 2 行 · complete · child-7/1"));
        // 卡片明细每秒按 TaskState.Child 刷新：摘要随子任务记录保存，子任务返回后打开明细仍能看到
        com.minion.core.agent.TaskState state = new com.minion.core.agent.TaskState();
        String childId = state.startChild("采集 east").id;
        state.setChildArtifactSummary(childId, line);
        assertEquals(line, state.child(childId).artifactSummary);
    }

    @Test public void aRejectedManifestIsShownAsNotAdopted() {
        assertEquals("成果清单未采纳：sha256 与成果文件实际内容不一致",
                ChildResultPresenter.line(null, "sha256 与成果文件实际内容不一致"));
        assertNull(ChildResultPresenter.line(null, null));
    }
}
