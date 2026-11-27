package com.minion.gui.chat;

import com.minion.gui.chat.TranscriptModel.AgentCell;
import com.minion.gui.chat.TranscriptModel.AgentsBlock;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.Label;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 子 Agent 矩阵卡（路线图 T02）：布局规则、用时与 Token、实时输出微窗、明细正文与卡片渲染 */
public class AgentsCardTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static long clock = 1_000_000L;

    private static Ev child(String id, Kind kind, String text, Object data) {
        clock += 1000;
        return new Ev(kind, text, data, id, null, clock, false);
    }

    private static AgentsBlock board() {
        TranscriptModel model = new TranscriptModel();
        model.accept(child("3f2a9c1b-0000-0000-0000-000000000001", Kind.SUB_AGENT_START, "任务: 汇总华东区销售额", null));
        model.accept(child("3f2a9c1b-0000-0000-0000-000000000001", Kind.TOOL_CALL, "Read", "{\"path\":\"east.xlsx\"}"));
        model.accept(child("3f2a9c1b-0000-0000-0000-000000000001", Kind.TOOL_RESULT, "Read", "ok\n内容"));
        model.accept(child("3f2a9c1b-0000-0000-0000-000000000001", Kind.CONTENT, "第一行\n第二行\n第三行\n第四行\n第五行", null));
        model.accept(child("9a07be22-0000-0000-0000-000000000002", Kind.SUB_AGENT_START, "任务: 汇总华北区销售额", null));
        model.accept(child("9a07be22-0000-0000-0000-000000000002", Kind.TOOL_CALL, "Bash", "{\"command\":\"python sum.py\"}"));
        return (AgentsBlock) model.blocks().get(0);
    }

    @Test public void aWideCardLaysCellsOutInTwoColumnsAndANarrowOneInASingleColumn() {
        assertEquals(2, AgentsCard.columns(700));
        assertEquals(2, AgentsCard.columns(AgentsCard.TWO_COLUMN_MIN_WIDTH));
        assertEquals(1, AgentsCard.columns(400));
        assertEquals(1, AgentsCard.columns(80));
    }

    @Test public void metersCombineElapsedTimeAndTokens() {
        assertEquals("8.4s", AgentsCard.meter(8400, false, 0));
        assertEquals("300ms", AgentsCard.meter(300, true, 0));
        assertEquals("已结束且不足 1 秒不显示用时", "", AgentsCard.meter(20, false, 0));
        assertEquals("2m05s · 12.3k tok", AgentsCard.meter(125_000, true, 12_345));
        assertEquals("500 tok", AgentsCard.meter(0, false, 500));
        assertEquals("只读", AgentsCard.modeLabel("explore"));
        assertEquals("读写", AgentsCard.modeLabel("worker"));
        assertEquals("", AgentsCard.modeLabel(null));
    }

    @Test public void theMiniWindowOnlyKeepsTheLastFewLines() {
        assertEquals("第三行\n第四行\n第五行", AgentsCard.tailOf("第一行\n第二行\n第三行\n第四行\n第五行", 3));
        assertEquals("唯一一行", AgentsCard.tailOf("唯一一行", 3));
    }

    @Test public void detailTextListsStatusWorkOutputAndToolLog() {
        AgentsBlock block = board();
        AgentCell running = block.cells.get("3f2a9c1b-0000-0000-0000-000000000001");
        String text = AgentsCard.detailText(running, "explore", 12345);
        assertTrue(text, text.startsWith("运行中 · 只读"));
        assertTrue(text, text.contains("分工：子任务: 汇总华东区销售额"));
        assertTrue(text, text.contains("—— 输出 ——\n第一行\n第二行\n第三行\n第四行\n第五行"));
        assertTrue(text, text.contains("—— 工具记录 ——\n· 读取 east.xlsx\n"));
        assertTrue(text, text.contains("12.3k tok"));
    }

    @Test public void detailTextListsDeliveredSteering() {
        AgentCell running = board().cells.get("3f2a9c1b-0000-0000-0000-000000000001");
        String text = AgentsCard.detailText(running, "explore", 12345,
                java.util.Arrays.asList("[主Agent] 只改 README", "[用户] 测试别动"));
        assertTrue(text, text.endsWith("—— 已送达的补充指令（2 条）——\n· [主Agent] 只改 README\n· [用户] 测试别动\n"));
        assertFalse("没有补充指令时不出现这一段", AgentsCard.detailText(running, "explore", 12345).contains("已送达的补充指令"));
    }

    @Test public void steerMessageDistinguishesDeliveredFromNotRunning() {
        assertEquals("请先输入要补充的指令", AgentsCard.steerMessage("3f2a9c1b", "   ", false));
        assertTrue(AgentsCard.steerMessage("3f2a9c1b", "只改 README", true).contains("已送达子 Agent 3f2a9c1b"));
        String missed = AgentsCard.steerMessage("3f2a9c1b", "只改 README", false);
        assertTrue(missed, missed.contains("不在运行") && missed.contains("未送达"));
    }

    @Test public void theSteerInputShowsForARunningChild() throws Exception {
        AgentsBlock block = board();
        AgentsCard card = new AgentsCard(block, null);
        java.lang.reflect.Method open = AgentsCard.class.getDeclaredMethod("openDetails", AgentCell.class);
        open.setAccessible(true);
        fx(() -> {
            try {
                open.invoke(card, block.cells.get("3f2a9c1b-0000-0000-0000-000000000001"));
            } catch (Exception e) { throw new AssertionError(e); }
            assertTrue("子 agent 运行中：可以补一句指令", card.steerInputShown());
        });
    }

    @Test public void theCardShowsOneTilePerChildWithItsLiveState() throws Exception {
        AgentsBlock block = board();
        AgentsCard card = new AgentsCard(block, null);
        fx(() -> {
            card.update();
            javafx.scene.layout.GridPane grid = (javafx.scene.layout.GridPane) card.getChildren().get(1);
            double wide = card.prefHeight(868);
            assertEquals("卡片够宽时排两列", 2, grid.getColumnConstraints().size());
            assertEquals(1, (int) javafx.scene.layout.GridPane.getColumnIndex(grid.getChildrenUnmodifiable().get(1)));
            double narrow = card.prefHeight(400);
            assertEquals("窄卡片排一列", 1, grid.getColumnConstraints().size());
            assertEquals(0, (int) javafx.scene.layout.GridPane.getColumnIndex(grid.getChildrenUnmodifiable().get(1)));
            assertEquals("窄卡片里第二格换到下一行", 1, (int) javafx.scene.layout.GridPane.getRowIndex(grid.getChildrenUnmodifiable().get(1)));
            assertTrue("两格上下叠时更高: " + narrow + " vs " + wide, narrow > wide);
            assertEquals("宽度回到宽卡片时高度与当初一致", wide, card.prefHeight(868), 0.001);
            card.resize(868, wide);
            card.layout();
            assertEquals("两个子 agent 两格", 2, grid.getChildrenUnmodifiable().size());
            assertEquals("子 Agent · 2 个运行中 / 共 2", ((Label) card.getChildren().get(0)).getText());
            AgentsCard.AgentRow first = (AgentsCard.AgentRow) grid.getChildrenUnmodifiable().get(0);
            assertTrue(first.getStyleClass().contains("flow-agent-running"));
            List<String> texts = new ArrayList<String>();
            for (Node node : first.getChildren()) if (node instanceof Label) texts.add(((Label) node).getText());
            assertEquals("第一行在 3 行微窗之外", "第三行\n第四行\n第五行", texts.get(texts.size() - 1));
            // 第二格里还有一个在途的工具：格子里显示“正在执行”
            AgentsCard.AgentRow second = (AgentsCard.AgentRow) grid.getChildrenUnmodifiable().get(1);
            assertTrue(labels(second).contains("正在执行 执行命令"));
        });
    }

    private static List<String> labels(Node node) {
        List<String> out = new ArrayList<String>();
        if (node instanceof Label) out.add(((Label) node).getText());
        if (node instanceof javafx.scene.Parent)
            for (Node child : ((javafx.scene.Parent) node).getChildrenUnmodifiable()) out.addAll(labels(child));
        return out;
    }
}
