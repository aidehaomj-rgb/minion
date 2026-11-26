package com.minion.gui.chat;

import com.minion.core.agent.TaskState;
import com.minion.gui.chat.TranscriptModel.AgentCell;
import com.minion.gui.chat.TranscriptModel.AgentsBlock;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.SessionHandle;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * 子 Agent 矩阵卡（路线图 T02）：子 agent 的启动、工具与实时输出聚到一张卡里，不再平铺进主对话流。
 * 本版是单列列表；网格、耗时与 Token、明细弹窗与单独终止见后续提交。
 */
final class AgentsCard extends VBox implements BlockView {

    private final AgentsBlock block;
    private final SessionHandle handle;
    private final Label header = new Label();
    private final VBox cells = new VBox(6);
    private final Map<AgentCell, AgentRow> rows = new IdentityHashMap<AgentCell, AgentRow>();

    AgentsCard(AgentsBlock block, SessionHandle handle) {
        this.block = block;
        this.handle = handle;
        getStyleClass().add("flow-agents");
        header.getStyleClass().add("flow-agents-header");
        getChildren().addAll(header, cells);
        setSpacing(6);
    }

    @Override public void update() {
        int running = block.runningCount();
        header.setText(block.live && running > 0
                ? "子 Agent · " + running + " 个运行中 / 共 " + block.cells.size()
                : "子 Agent · 共 " + block.cells.size() + "，已全部返回");
        getStyleClass().remove("flow-agents-live");
        if (block.live && running > 0) getStyleClass().add("flow-agents-live");
        List<AgentCell> order = new ArrayList<AgentCell>(block.cells.values());
        for (int i = 0; i < order.size(); i++) {
            AgentCell cell = order.get(i);
            AgentRow row = rows.get(cell);
            if (row == null) {
                row = new AgentRow(cell, modeOf(cell.id));
                rows.put(cell, row);
                cells.getChildren().add(i, row);
            }
            row.refresh();
        }
    }

    private String modeOf(String id) {
        if (handle == null || handle.session == null || handle.session.taskState == null) return null;
        List<TaskState.Child> children = handle.session.taskState.children;
        synchronized (handle.session.taskState) {
            for (TaskState.Child child : children) if (child.id.equals(id)) return child.mode;
        }
        return null;
    }

    static String modeLabel(String mode) {
        return "explore".equals(mode) || "plan".equals(mode) ? "只读" : "worker".equals(mode) ? "读写" : mode;
    }

    /** 单个子 agent 的格 */
    static final class AgentRow extends HBox {
        private final AgentCell cell;
        private final Label state = new Label();
        private final Label title = new Label();
        private final Label tail = new Label();
        private String lastSignature = "";

        AgentRow(AgentCell cell, String mode) {
            this.cell = cell;
            getStyleClass().add("flow-agent");
            state.setMinWidth(Region.USE_PREF_SIZE);
            state.getStyleClass().add("flow-agent-state");
            String badge = mode == null ? "" : " · " + modeLabel(mode);
            title.setText(shortId(cell.id) + badge + "  " + cell.label);
            title.getStyleClass().add("flow-agent-title");
            title.setMinWidth(0);
            HBox.setHgrow(title, Priority.ALWAYS);
            tail.getStyleClass().add("flow-agent-tail");
            tail.setMinWidth(0);
            tail.setWrapText(true);
            VBox text = new VBox(2, title, tail);
            setAlignment(Pos.TOP_LEFT);
            setSpacing(8);
            getChildren().addAll(state, text);
        }

        void refresh() {
            state.setGraphic(cell.running ? IconFactory.play() : IconFactory.check());
            String tool = cell.currentTool == null ? "" : "正在执行 " + cell.currentTool;
            String out = cell.text.toString();
            String signature = cell.running + "|" + tool + "|" + out.length();
            if (signature.equals(lastSignature)) return;
            lastSignature = signature;
            getStyleClass().removeAll("flow-agent-running", "flow-agent-done");
            getStyleClass().add(cell.running ? "flow-agent-running" : "flow-agent-done");
            String body = cell.text.length() == 0 ? tool : tool + "\n" + tailOf(out, 3);
            tail.setText(body);
        }

        private static String shortId(String id) {
            return id.length() <= 8 ? id : id.substring(0, 8);
        }

        /** 只保留最后几行，作为实时输出的微窗 */
        static String tailOf(String text, int lines) {
            String[] all = text.split("\n", -1);
            StringBuilder out = new StringBuilder();
            for (int i = Math.max(0, all.length - lines); i < all.length; i++) {
                if (out.length() > 0) out.append('\n');
                String line = all[i];
                out.append(line.length() > 160 ? line.substring(0, 160) + "…" : line);
            }
            return out.toString();
        }
    }
}
