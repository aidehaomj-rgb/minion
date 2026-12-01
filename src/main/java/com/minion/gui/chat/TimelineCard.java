package com.minion.gui.chat;

import com.minion.gui.chat.TranscriptModel.NoteStep;
import com.minion.gui.chat.TranscriptModel.Step;
import com.minion.gui.chat.TranscriptModel.TextStep;
import com.minion.gui.chat.TranscriptModel.TimelineBlock;
import com.minion.gui.chat.TranscriptModel.ToolStep;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.artifact.UnifiedDiffView;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 执行时间轴（路线图 T01）：一轮里位于最终回复之前的全部过程——思考、工具调用、过程说明、提示——
 * 收在一张带左侧竖线的卡片里。运行中展开、最新一步实时可见；最终回复定稿后折叠成一行摘要，
 * 折叠后步骤不参与布局。用户手动展开/折叠优先于自动状态，直到自动状态下一次变化。
 */
final class TimelineCard extends HBox implements BlockView {


    /** 时间轴里一步的视图 */
    interface StepNode extends BlockView { Node node(); }

    private final TimelineBlock block;
    private final Label summary = new Label();
    private final SVGPath chevron = IconFactory.chevronRight();
    private final VBox steps = new VBox(2);
    private final List<StepNode> rendered = new ArrayList<StepNode>();
    /** 用户手动展开/折叠后的覆盖值；null=跟随自动状态 */
    private Boolean override;
    private boolean lastAuto;
    private Consumer<String> onLink;
    private Function<String, ContextMenu> linkMenu;

    TimelineCard(TimelineBlock block) {
        this.block = block;
        getStyleClass().add("flow-timeline");
        Region rail = new Region();
        rail.getStyleClass().add("flow-rail");
        rail.setMinWidth(2);
        rail.setPrefWidth(2);
        rail.setMaxWidth(2);
        IconFactory.size(chevron, 13);
        summary.getStyleClass().add("flow-timeline-summary");
        summary.setMinWidth(0);
        summary.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        HBox header = new HBox(8, chevron, summary);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("flow-timeline-header");
        VBox body = new VBox(6, header, steps);
        body.getStyleClass().add("flow-timeline-body");
        HBox.setHgrow(body, Priority.ALWAYS);
        HBox.setHgrow(header, Priority.ALWAYS);
        HBox.setHgrow(summary, Priority.ALWAYS);
        setSpacing(10);
        header.setOnMouseClicked(e -> {
            if (block.steps.isEmpty()) return;
            override = !isExpanded();
            update();
        });
        getChildren().addAll(rail, body);
    }

    boolean isExpanded() { return override == null ? block.expanded : override; }

    TranscriptModel.TimelineBlock block() { return block; }

    /** 当前已渲染的步骤节点（测试与诊断用） */
    List<Node> stepNodes() {
        List<Node> out = new ArrayList<Node>();
        for (StepNode node : rendered) out.add(node.node());
        return out;
    }

    void setLinkHandler(Consumer<String> onLink, Function<String, ContextMenu> linkMenu) {
        this.onLink = onLink;
        this.linkMenu = linkMenu;
        for (StepNode node : rendered) if (node instanceof ToolStepRow) ((ToolStepRow) node).setLinkHandler(onLink, linkMenu);
    }

    private Consumer<String> pruneAction;

    /** 路线图 T17：右键已返回的工具行可折叠其输出（callId 回传给宿主）。 */
    void setPruneAction(Consumer<String> action) {
        pruneAction = action;
        for (StepNode node : rendered) if (node instanceof ToolStepRow) ((ToolStepRow) node).setPruneAction(action);
    }

    @Override public void update() {
        if (block.expanded != lastAuto) {   // 自动状态变了：用户此前的手动选择作废
            override = null;
            lastAuto = block.expanded;
        }
        boolean expanded = isExpanded();
        summary.setText(summaryText(block, expanded));
        chevron.setContent(expanded ? IconFactory.CHEVRON_DOWN_PATH : IconFactory.CHEVRON_RIGHT_PATH);
        getStyleClass().removeAll("flow-timeline-expanded", "flow-timeline-running", "flow-timeline-failed");
        if (expanded) getStyleClass().add("flow-timeline-expanded");
        if (block.expanded) getStyleClass().add("flow-timeline-running");
        if (block.failedCount() > 0) getStyleClass().add("flow-timeline-failed");
        while (rendered.size() < block.steps.size()) {
            StepNode node = create(block.steps.get(rendered.size()));
            rendered.add(node);
            steps.getChildren().add(node.node());
        }
        for (int i = 0; i < rendered.size(); i++) {
            StepNode node = rendered.get(i);
            // 思考只有在时间轴仍在进行且它是最后一步时才算流式中；时间轴一收起，思考随之定稿
            if (node instanceof TextStepRow) ((TextStepRow) node).setLast(i == rendered.size() - 1 && block.expanded);
            node.update();
        }
        steps.setVisible(expanded);
        steps.setManaged(expanded);
    }

    private StepNode create(Step step) {
        if (step instanceof ToolStep) {
            ToolStepRow row = new ToolStepRow((ToolStep) step);
            row.setPruneAction(pruneAction);
            return row;
        }
        if (step instanceof TextStep) return new TextStepRow((TextStep) step);
        return new NoteStepRow((NoteStep) step);
    }

    /** 耗时不足这个值不显示：重放历史时事件时间戳是重放时刻，算出来的耗时没有意义 */
    static final long MIN_DURATION_MS = 1000L;
    /** 单步工具耗时不足这个值不显示（同理：重放时相邻事件的时间差只是重放本身的开销） */
    static final long STEP_MIN_DURATION_MS = 50L;

    /** 摘要行文案（纯函数，可单测）：展开时说明里面有什么；收起后是一句“已执行 N 步工具 · 8.4s” */
    static String summaryText(TimelineBlock block, boolean expanded) {
        int tools = block.toolCount();
        int others = block.steps.size() - tools;
        StringBuilder out = new StringBuilder();
        if (expanded) {
            out.append(block.expanded ? "执行中" : "执行过程");
            if (tools > 0) out.append(" · ").append(tools).append(" 步工具");
            if (others > 0) out.append(" · ").append(others).append(" 段过程记录");
        } else {
            if (tools > 0) out.append("已执行 ").append(tools).append(" 步工具");
            else if (others > 0) out.append("已记录 ").append(others).append(" 段过程");
            else out.append("执行过程");
            long millis = block.endedAt() - block.startedAt();
            if (millis >= MIN_DURATION_MS) out.append(" · 耗时 ").append(Format.duration(millis));
            out.append("（点击展开明细）");
        }
        if (block.failedCount() > 0) out.append(" · 失败 ").append(block.failedCount());
        return out.toString();
    }

    // ==================== 各类步骤 ====================

    /** 工具调用：发起与返回合并成一行，点击展开完整入参与出参 */
    static final class ToolStepRow extends VBox implements StepNode {
        private final ToolStep step;
        private final Label state = new Label();
        private final Label name = new Label();
        private final Label meta = new Label();
        private final Label tail = new Label();
        private final MessageTextPane body = new MessageTextPane("");
        private final Node diffNode;
        private boolean shownBody;

        ToolStepRow(ToolStep step) {
            this.step = step;
            getStyleClass().add("flow-step");
            HBox line = new HBox(8, state, name, meta);
            line.setAlignment(Pos.CENTER_LEFT);
            name.getStyleClass().add("flow-step-name");
            name.setMinWidth(0);
            HBox.setHgrow(name, Priority.ALWAYS);
            meta.setMinWidth(Region.USE_PREF_SIZE);
            meta.getStyleClass().add("flow-step-meta");
            state.getStyleClass().add("flow-step-state");
            body.getStyleClass().add("flow-step-body");
            body.contentArea().getStyleClass().add("log-body");
            body.setVisible(false);
            body.setManaged(false);
            diffNode=buildInlineDiff(step);
            if(diffNode!=null){diffNode.setVisible(false);diffNode.setManaged(false);}
            tail.getStyleClass().add("flow-tool-live");
            tail.setWrapText(true);
            tail.setMaxWidth(Double.MAX_VALUE);
            tail.setVisible(false);
            tail.setManaged(false);
            line.setOnMouseClicked(e -> {
                shownBody = !shownBody;
                if (shownBody) body.setText(detail(step), false);
                body.setVisible(shownBody);
                body.setManaged(shownBody);
                if(diffNode!=null){diffNode.setVisible(shownBody);diffNode.setManaged(shownBody);}
                getStyleClass().remove("flow-step-open");
                if (shownBody) getStyleClass().add("flow-step-open");
            });
            // 路线图 T17：右键工具行 → 折叠这条输出（只对已返回且带调用 id 的步骤显示）
            line.setOnContextMenuRequested(e -> {
                if (pruneAction == null || step.callId == null || !step.returned()) return;
                javafx.scene.control.MenuItem fold = new javafx.scene.control.MenuItem(pruned() ? "已折叠（原文路径见出参）" : "折叠这条输出（释放上下文）");
                fold.setId("step-prune");
                fold.setDisable(pruned());
                fold.setOnAction(ev -> pruneAction.accept(step.callId));
                ContextMenu menu = new ContextMenu(fold);
                menu.show(line, e.getScreenX(), e.getScreenY());
                e.consume();
            });
            if(diffNode!=null)getChildren().addAll(line,tail,body,diffNode);
            else getChildren().addAll(line,tail,body);
        }

        private static Node buildInlineDiff(ToolStep step){
            if(step==null||step.args==null)return null;
            try{
                com.google.gson.JsonObject args=com.google.gson.JsonParser.parseString(step.args).getAsJsonObject();
                String before="",after="";
                if("Edit".equals(step.name)||"MultiEdit".equals(step.name)){
                    if(args.has("oldString"))before=args.get("oldString").getAsString();
                    if(args.has("newString"))after=args.get("newString").getAsString();
                    if(args.has("edits")&&args.get("edits").isJsonArray()){
                        StringBuilder b=new StringBuilder(),a=new StringBuilder();
                        for(com.google.gson.JsonElement item:args.getAsJsonArray("edits")){
                            if(!item.isJsonObject())continue;
                            com.google.gson.JsonObject edit=item.getAsJsonObject();
                            if(edit.has("oldString"))b.append(edit.get("oldString").getAsString()).append('\n');
                            if(edit.has("newString"))a.append(edit.get("newString").getAsString()).append('\n');
                        }
                        before=b.toString();after=a.toString();
                    }
                }else if("Write".equals(step.name)){
                    if(args.has("content"))after=args.get("content").getAsString();
                }else if("ApplyPatch".equals(step.name)){
                    if(args.has("patch")){
                        String[] pair=patchParts(args.get("patch").getAsString());
                        before=pair[0];after=pair[1];
                    }
                }else return null;
                if(before.isEmpty()&&after.isEmpty())return null;
                UnifiedDiffView view=new UnifiedDiffView(before,after,4);
                view.setMaxHeight(150);
                return view;
            }catch(RuntimeException malformed){return null;}
        }

        private static String[] patchParts(String patch){
            StringBuilder before=new StringBuilder(),after=new StringBuilder();
            for(String line:(patch==null?"":patch).split("\\r?\\n",-1)){
                if(line.startsWith("@@")||line.startsWith("diff --git ")||line.startsWith("index ")
                        ||line.startsWith("--- ")||line.startsWith("+++ "))continue;
                if(line.startsWith("-"))before.append(line.substring(1)).append('\n');
                else if(line.startsWith("+"))after.append(line.substring(1)).append('\n');
                else if(line.startsWith(" ")){before.append(line.substring(1)).append('\n');after.append(line.substring(1)).append('\n');}
            }
            return new String[]{before.toString(),after.toString()};
        }

        private Consumer<String> pruneAction;

        void setPruneAction(Consumer<String> action) { pruneAction = action; }

        /** 出参已被换成存根（路线图 T17 折叠之后） */
        boolean pruned() { return step.output != null && step.output.startsWith("[已折叠："); }

        @Override public Node node() { return this; }

        void setLinkHandler(Consumer<String> onLink, Function<String, ContextMenu> linkMenu) {
            body.setLinkHandler(onLink, linkMenu);
        }

        @Override public void update() {
            boolean returned = step.returned();
            boolean ok = returned && step.ok;
            name.setText(ToolLabels.summary(step.name, step.args, returned, ok));
            long millis = step.endedAt - step.startedAt;
            String duration = returned && millis >= STEP_MIN_DURATION_MS ? Format.duration(millis) : "";
            meta.setText(pruned() ? (duration.isEmpty() ? "" : duration + " · ") + "已折叠" : duration);
            getStyleClass().removeAll("flow-step-running", "flow-step-ok", "flow-step-failed");
            getStyleClass().add(returned ? (ok ? "flow-step-ok" : "flow-step-failed") : "flow-step-running");
            String live = !returned ? tailText(step.liveOutput.toString(), 6) : "";
            tail.setText(live);
            tail.setVisible(!live.isEmpty());
            tail.setManaged(!live.isEmpty());
            Node icon = state.getGraphic();
            String wanted = returned ? (ok ? "ok" : "failed") : "running";
            if (icon == null || !wanted.equals(icon.getUserData())) {
                SVGPath next = returned ? (ok ? IconFactory.check() : IconFactory.error()) : IconFactory.dot();
                IconFactory.size(next, 12);
                next.setUserData(wanted);
                next.getStyleClass().add("flow-step-icon");
                state.setGraphic(next);
            }
            if (shownBody) body.setText(detail(step), false);
        }

        /** 展开后的完整入参与出参 */
        static String detail(ToolStep step) {
            StringBuilder out = new StringBuilder("入参\n");
            out.append(ChatView.toolCallBody(step.name, step.args));
            if (step.returned()) {
                out.append("\n\n").append(step.ok ? "出参" : "失败原因").append('\n');
                out.append(step.output == null || step.output.isEmpty() ? "(无输出)" : step.output);
            } else if (step.liveOutput.length() > 0) {
                out.append("\n\n实时输出\n").append(tailText(step.liveOutput.toString(), 24));
            }
            return out.toString();
        }

        static String tailText(String text, int maxLines) {
            if (text == null || text.trim().isEmpty()) return "";
            String[] lines = text.replace("\r\n", "\n").split("\n", -1);
            int end = lines.length;
            while (end > 0 && lines[end - 1].isEmpty()) end--;
            int start = Math.max(0, end - Math.max(1, maxLines));
            StringBuilder out = new StringBuilder();
            for (int i = start; i < end; i++) {
                if (out.length() > 0) out.append('\n');
                out.append(lines[i].length() > 800 ? lines[i].substring(0, 800) + "…" : lines[i]);
            }
            return out.toString();
        }
    }

    /** 思考或过程说明 */
    static final class TextStepRow implements StepNode {
        private final TextStep step;
        private final CollapsibleText collapsible;
        private boolean last = true;
        private boolean collapsedOnce;
        private int shownLength = -1;

        TextStepRow(TextStep step) {
            this.step = step;
            collapsible = new CollapsibleText(new Label(step.thinking ? "思考过程" : "过程说明"),
                    step.text.toString(), !step.thinking);
            collapsible.getStyleClass().add(step.thinking ? "flow-think" : "flow-narration");
        }

        @Override public Node node() { return collapsible; }

        /** 是时间轴的最后一步：思考仍在流式输出，必须保持展开 */
        void setLast(boolean last) { this.last = last; }

        @Override public void update() {
            String text = ChatView.stripTaskMarker(step.text.toString());
            if (step.thinking) {
                if (last) {
                    collapsible.setStreamText(text);   // 流式中：展开实时显示
                    collapsedOnce = false;
                } else if (!collapsedOnce) {
                    collapsible.setFinalText(text);
                    collapsible.finalizeThinking();     // 思考结束即收起，仍可手动展开
                    collapsedOnce = true;
                }
            } else if (shownLength != step.text.length()) {
                collapsible.setFinalText(text);
                shownLength = step.text.length();
            }
        }
    }

    /** 提示/警告 */
    static final class NoteStepRow extends HBox implements StepNode {
        NoteStepRow(NoteStep step) {
            getStyleClass().add(step.warning ? "flow-note flow-note-warning" : "flow-note");
            Label icon = new Label(step.warning ? "!" : "·");
            icon.setMinWidth(Region.USE_PREF_SIZE);
            Label text = new Label(step.text);
            text.setWrapText(true);
            text.setMinWidth(0);
            HBox.setHgrow(text, Priority.ALWAYS);
            setAlignment(Pos.TOP_LEFT);
            setSpacing(8);
            getChildren().addAll(icon, text);
        }

        @Override public Node node() { return this; }

        @Override public void update() { }
    }

    /** 耗时等人读的格式 */
    static final class Format {
        private Format() { }

        static String duration(long millis) {
            if (millis < 0) return "";
            if (millis < 1000) return millis + "ms";
            if (millis < 60_000) return String.format(java.util.Locale.ROOT, "%.1fs", millis / 1000.0);
            return String.format(java.util.Locale.ROOT, "%dm%02ds", millis / 60_000, (millis % 60_000) / 1000);
        }
    }
}
