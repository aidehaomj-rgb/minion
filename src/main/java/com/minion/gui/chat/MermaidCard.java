package com.minion.gui.chat;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.animation.PauseTransition;
import javafx.util.Duration;

import java.util.LinkedHashSet;
import java.util.Set;

/** Offline JavaFX rendering for the first Mermaid subset. */
final class MermaidCard extends VBox {

    private final String source;
    private final VBox diagram = new VBox(8);
    private final TextFlow sourceView = new TextFlow();
    private final Button toggle = new Button("源码");
    private final Button copy = new Button("复制");
    private boolean showSource;

    MermaidCard(String source) {
        this.source = source == null ? "" : source;
        getStyleClass().add("mermaid-card");
        Label kind = new Label("MERMAID");
        kind.getStyleClass().add("mermaid-kind");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        toggle.getStyleClass().add("mermaid-toggle");
        toggle.setFocusTraversable(false);
        toggle.setOnAction(e -> {
            showSource = !showSource;
            updateView();
        });
        copy.getStyleClass().add("mermaid-toggle");
        copy.setFocusTraversable(false);
        copy.setOnAction(e -> {
            ClipboardContent value = new ClipboardContent();
            value.putString(this.source);
            Clipboard.getSystemClipboard().setContent(value);
            copy.setText("已复制");
            PauseTransition reset=new PauseTransition(Duration.seconds(1.5));
            reset.setOnFinished(ev->copy.setText("复制"));
            reset.play();
        });
        HBox header = new HBox(8, kind, spacer, copy, toggle);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("mermaid-header");
        Text code = new Text(this.source);
        code.setFont(Font.font("Consolas", 12));
        sourceView.getChildren().add(code);
        sourceView.getStyleClass().addAll("code-block", "mermaid-source");
        diagram.getStyleClass().add("mermaid-diagram");
        getChildren().addAll(header, diagram, sourceView);
        sourceView.setVisible(false);
        sourceView.setManaged(false);
        render();
    }

    private void render() {
        diagram.getChildren().clear();
        MermaidModel model = MermaidModel.parse(source);
        if (model.error != null) {
            Label error = new Label(model.error);
            error.setWrapText(true);
            error.getStyleClass().add("mermaid-error");
            diagram.getChildren().add(error);
            showSource = true;
            updateView();
            return;
        }
        if (model.type == MermaidModel.Type.SEQUENCE) renderSequence(model);
        else if (model.type == MermaidModel.Type.GANTT) renderGantt(model);
        else if (model.type == MermaidModel.Type.MINDMAP) renderMindmap(model);
        else renderFlowchart(model);
    }

    private void renderFlowchart(MermaidModel model) {
        FlowPane nodeRow = new FlowPane(8, 8);
        nodeRow.getStyleClass().add("mermaid-nodes");
        for (MermaidModel.Node modelNode : model.nodes) nodeRow.getChildren().add(node(modelNode.label));
        if (!nodeRow.getChildren().isEmpty()) diagram.getChildren().add(nodeRow);
        for (MermaidModel.Edge edge : model.edges) {
            Label arrow = new Label(edge.label.isEmpty() ? "→" : "— " + edge.label + " →");
            arrow.getStyleClass().add("mermaid-edge");
            Label relation = new Label(edge.from.label + "  " + arrow.getText() + "  " + edge.to.label);
            relation.setWrapText(true);
            relation.getStyleClass().add("mermaid-relation");
            diagram.getChildren().add(relation);
        }
    }

    private void renderSequence(MermaidModel model) {
        Set<String> ids = new LinkedHashSet<String>();
        for (MermaidModel.Node node : model.nodes) ids.add(node.id);
        for (MermaidModel.Message message : model.messages) {
            ids.add(message.from.id);
            ids.add(message.to.id);
        }
        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(8);
        grid.getStyleClass().add("mermaid-sequence");
        int col = 0;
        for (String id : ids) {
            Label participant = new Label(labelFor(model, id));
            participant.getStyleClass().add("mermaid-node");
            grid.add(participant, col++, 0);
        }
        int colIndex = 0;
        for (String ignored : ids) {
            Region lifeline = new Region();
            lifeline.setMinWidth(1);
            lifeline.setPrefWidth(1);
            lifeline.setMaxWidth(1);
            lifeline.setMaxHeight(Double.MAX_VALUE);
            lifeline.getStyleClass().add("mermaid-lifeline");
            grid.add(lifeline, colIndex++, 1, 1, Math.max(1, model.messages.size()));
        }
        int row = 1;
        for (MermaidModel.Message message : model.messages) {
            Label text = new Label(message.from.label + (message.dashed ? " ⇠ " : " → ")
                    + message.to.label + ": " + message.text);
            text.setWrapText(true);
            text.getStyleClass().add("mermaid-message");
            grid.add(text, 0, row++, Math.max(1, ids.size()), 1);
        }
        diagram.getChildren().add(grid);
    }

    private void renderGantt(MermaidModel model) {
        if (!model.title.isEmpty()) {
            Label title = new Label(model.title);
            title.getStyleClass().add("mermaid-kind");
            diagram.getChildren().add(title);
        }
        String section = null;
        for (MermaidModel.GanttTask task : model.ganttTasks) {
            if (!task.section.equals(section)) {
                section = task.section;
                Label heading = new Label(section);
                heading.getStyleClass().add("mermaid-kind");
                diagram.getChildren().add(heading);
            }
            String status = task.done ? "已完成" : task.active ? "进行中" : "未开始";
            Label row = new Label(status + "  ·  " + task.name + "    " + task.start + " → " + task.end);
            row.setWrapText(true);
            row.getStyleClass().addAll("mermaid-relation", task.done ? "mermaid-edge" : "mermaid-message");
            diagram.getChildren().add(row);
        }
    }

    private void renderMindmap(MermaidModel model) {
        for (MermaidModel.MindNode root : model.mindmapRoots) renderMindNode(root, 0);
    }

    private void renderMindNode(MermaidModel.MindNode modelNode, int depth) {
        Label label = node(modelNode.label);
        label.setPadding(new Insets(4, 8, 4, 8 + depth * 20));
        diagram.getChildren().add(label);
        for (MermaidModel.MindNode child : modelNode.children) renderMindNode(child, depth + 1);
    }

    private static String labelFor(MermaidModel model, String id) {
        for (MermaidModel.Node node : model.nodes) if (node.id.equals(id)) return node.label;
        return id;
    }

    private static Label node(String text) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.getStyleClass().add("mermaid-node");
        return label;
    }

    private void updateView() {
        toggle.setText(showSource ? "图表" : "源码");
        diagram.setVisible(!showSource);
        diagram.setManaged(!showSource);
        sourceView.setVisible(showSource);
        sourceView.setManaged(showSource);
    }
}
