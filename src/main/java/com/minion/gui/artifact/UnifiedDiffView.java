package com.minion.gui.artifact;

import com.minion.core.diff.LineDiff;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ContentDisplay;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

import java.util.Collections;
import java.util.List;

/**
 * 统一差异视图（路线图 T08）：逐行「旧行号 | 新行号 | 标记 | 文本」，删除行红底、新增行绿底、行内变化用更亮的字色。
 * 只读；长的未改动段落默认折叠，可一键展开；行很多时列表自己滚动。对照逻辑全在 {@link LineDiff}。
 */
public final class UnifiedDiffView extends VBox {

    private static final double ROW_HEIGHT = 21;
    /** 默认最多露出这么多行，再长列表内部滚动 */
    static final int VISIBLE_ROWS = 12;
    /** 一行最多画这么多字符（更长的截断并加省略号），避免超长行拖慢绘制 */
    static final int MAX_LINE_CHARS = 2000;

    private final List<String> before, after;
    private final int visibleRows;
    private final ListView<LineDiff.Row> list = new ListView<LineDiff.Row>();
    private final Label summary = new Label();
    private final Label note = new Label();
    private final Button expand = new Button("展开未改动行");
    private boolean expanded;

    public UnifiedDiffView(String oldText, String newText) {
        this(oldText, newText, VISIBLE_ROWS);
    }

    public UnifiedDiffView(List<String> beforeLines, List<String> afterLines) {
        this(beforeLines, afterLines, VISIBLE_ROWS);
    }

    /** visibleRows：最多露出多少行（空间紧张的地方可以调小），再长列表内部滚动 */
    public UnifiedDiffView(String oldText, String newText, int visibleRows) {
        this(LineDiff.lines(oldText), LineDiff.lines(newText), visibleRows);
    }

    public UnifiedDiffView(List<String> beforeLines, List<String> afterLines, int visibleRows) {
        this.before = Collections.unmodifiableList(beforeLines);
        this.after = Collections.unmodifiableList(afterLines);
        this.visibleRows = Math.max(1, visibleRows);
        getStyleClass().add("diff-view");
        setSpacing(6);
        list.getStyleClass().add("diff-list");
        list.setEditable(false);
        list.setFixedCellSize(ROW_HEIGHT);   // 行高固定，列表高度才能与行数严格对应
        list.setFocusTraversable(false);
        list.setCellFactory(view -> new RowCell());
        summary.getStyleClass().add("diff-summary");
        note.getStyleClass().add("diff-note");
        expand.getStyleClass().add("btn-ghost");
        expand.setOnAction(e -> {
            expanded = !expanded;
            expand.setText(expanded ? "折叠未改动行" : "展开未改动行");
            render();
        });
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox bar = new HBox(10, summary, spacer, note, expand);
        bar.setAlignment(Pos.CENTER_LEFT);
        getChildren().addAll(bar, list);
        render();
    }

    /** 当前对照的增删统计 */
    public int added() { return last.added; }
    public int removed() { return last.removed; }

    /** 当前列出的对照行与“展开/折叠”按钮（测试用） */
    javafx.collections.ObservableList<LineDiff.Row> rows() { return list.getItems(); }
    Button expandButton() { return expand; }
    ListView<LineDiff.Row> list() { return list; }

    private LineDiff.Result last;
    /** 上一次折叠渲染里有没有折叠行（有的话才需要“展开”按钮） */
    private boolean collapsible;

    private void render() {
        last = LineDiff.of(before, after, expanded ? Integer.MAX_VALUE / 4 : LineDiff.CONTEXT, LineDiff.MAX_ROWS);
        if (!expanded) {
            collapsible = false;
            for (LineDiff.Row row : last.rows) if (row.sign == '.') { collapsible = true; break; }
        }
        list.getItems().setAll(last.rows);
        summary.setText("新增 " + last.added + " 行 · 删除 " + last.removed + " 行");
        note.setText(last.truncated ? "只列出前 " + LineDiff.MAX_ROWS + " 行对照（统计是完整的）" : "");
        note.setVisible(last.truncated);
        note.setManaged(last.truncated);
        expand.setVisible(collapsible);
        expand.setManaged(collapsible);
        int rows = Math.max(1, Math.min(visibleRows, last.rows.size()));
        list.setPrefHeight(rows * ROW_HEIGHT);
        // 渲染后再回到顶部：重新填充后列表会保留原来的滚动位置
        if (Platform.isFxApplicationThread()) list.scrollTo(0);
    }

    private static final class RowCell extends ListCell<LineDiff.Row> {
        private final Label oldNo = new Label(), newNo = new Label(), mark = new Label();
        private final TextFlow text = new TextFlow();
        private final HBox box = new HBox(oldNo, newNo, mark, text);
        private final Label skip = new Label();

        RowCell() {
            oldNo.getStyleClass().add("diff-no");
            newNo.getStyleClass().add("diff-no");
            mark.getStyleClass().add("diff-mark");
            text.getStyleClass().add("diff-text");
            oldNo.setMinWidth(36);
            oldNo.setAlignment(Pos.CENTER_RIGHT);
            newNo.setMinWidth(36);
            newNo.setAlignment(Pos.CENTER_RIGHT);
            mark.setMinWidth(14);
            mark.setAlignment(Pos.CENTER);
            box.setSpacing(6);
            box.setPadding(new Insets(0, 8, 0, 4));
            box.setAlignment(Pos.CENTER_LEFT);
            box.setMinHeight(ROW_HEIGHT);
            box.setPrefHeight(ROW_HEIGHT);
            box.setMaxHeight(ROW_HEIGHT);
            skip.getStyleClass().add("diff-skip");
            skip.setMaxWidth(Double.MAX_VALUE);
            skip.setAlignment(Pos.CENTER);
            setPadding(Insets.EMPTY);
            setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        }

        @Override protected void updateItem(LineDiff.Row row, boolean empty) {
            super.updateItem(row, empty);
            getStyleClass().removeAll("diff-row-del", "diff-row-ins", "diff-row-skip");
            if (row == null) { setGraphic(null); setText(null); return; }
            if (row.sign == '.') {
                skip.setText("… 省略 " + row.skipped + " 行未改动 …");
                setGraphic(skip);
                getStyleClass().add("diff-row-skip");
                return;
            }
            oldNo.setText(row.oldNumber > 0 ? String.valueOf(row.oldNumber) : "");
            newNo.setText(row.newNumber > 0 ? String.valueOf(row.newNumber) : "");
            mark.setText(row.sign == '-' ? "-" : row.sign == '+' ? "+" : " ");
            text.getChildren().setAll(parts(row));
            setGraphic(box);
            if (row.sign == '-') getStyleClass().add("diff-row-del");
            else if (row.sign == '+') getStyleClass().add("diff-row-ins");
        }

        /** 行内三段：公共前缀、变化部分、公共后缀；超长行截断 */
        private static Text[] parts(LineDiff.Row row) {
            String line = row.text;
            boolean clipped = line.length() > MAX_LINE_CHARS;
            String shown = clipped ? line.substring(0, MAX_LINE_CHARS) : line;
            if (row.changeStart < 0 || row.changeStart >= shown.length()) return new Text[] {plain(shown + (clipped ? "…" : ""))};
            int end = Math.min(row.changeEnd, shown.length());
            Text head = plain(shown.substring(0, row.changeStart));
            Text changed = plain(shown.substring(row.changeStart, end));
            changed.getStyleClass().add(row.sign == '-' ? "diff-change-del" : "diff-change-ins");
            Text tail = plain(shown.substring(end) + (clipped ? "…" : ""));
            return new Text[] {head, changed, tail};
        }

        private static Text plain(String value) {
            Text node = new Text(value);
            node.getStyleClass().add("diff-line");
            return node;
        }
    }
}
