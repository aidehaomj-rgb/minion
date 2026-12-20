package com.minion.gui.artifact;

import com.minion.core.diff.LineDiff;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ContentDisplay;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.Tooltip;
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

    /** 块级操作（W14）：设了之后每个变更块的第一行末尾带一个小链接，点一下把这个块交给调用方 */
    private String hunkLabel;
    private java.util.function.Consumer<LineDiff.Hunk> hunkAction;
    /** 哪些对照行是一个变更块的开头、对应哪个块。对照行每次渲染都重新建，按对象身份认 */
    private final java.util.Map<LineDiff.Row, LineDiff.Hunk> hunkHeads = new java.util.IdentityHashMap<LineDiff.Row, LineDiff.Hunk>();
    /** 撑满可用高度（右侧栏那种整块区域用）；不设时按 visibleRows 定高 */
    private boolean fillHeight;
    /** M4-B：行内批注（右键任意变更行打开编辑；已有批注的行尾显示「批注」标记，点击可改） */
    private java.util.function.Function<LineDiff.Row, String> annotationLookup;
    private LineAnnotationHandler annotationHandler;

    /** 行内批注交互钩子：before/after 是相邻上下文（已清洗前的原始文本，由调用方清洗） */
    public interface LineAnnotationHandler {
        void annotate(LineDiff.Row row, List<String> before, List<String> after, String existing);
        default void remove(LineDiff.Row row) { }
    }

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

    /** 每个变更块上挂一个操作（W14）：label 显示在块的第一行末尾，点一下把这个块交给 action。
     *  只给完整列出来的块——被行数上限截断的那段看到的只是一部分，不给操作 */
    public void setHunkAction(String label, java.util.function.Consumer<LineDiff.Hunk> action) {
        this.hunkLabel = label;
        this.hunkAction = action;
        render();
    }

    /** 列表撑满可用高度（整块区域里用）；之后行数再多也不改自己的高度 */
    public void fillHeight() {
        fillHeight = true;
        VBox.setVgrow(list, Priority.ALWAYS);
        list.setMaxHeight(Double.MAX_VALUE);
        render();
    }

    /** 设置每行已有批注的查询函数（null = 没有批注标记）；刷新时重新查询 */
    public void setAnnotationLookup(java.util.function.Function<LineDiff.Row, String> lookup) {
        this.annotationLookup = lookup;
        if (list != null) list.refresh();
    }

    /** 设置行内批注交互（右键菜单 / 点击已有批注标记） */
    public void setLineAnnotationHandler(LineAnnotationHandler handler) {
        this.annotationHandler = handler;
    }

    /** 批注保存 / 删除后重绘行尾标记（不重算 diff） */
    public void refreshAnnotations() {
        if (list != null) list.refresh();
    }

    private String existingAnnotation(LineDiff.Row row) {
        if (annotationLookup == null || row == null) return null;
        try { return annotationLookup.apply(row); }
        catch (RuntimeException ignored) { return null; }
    }

    private List<String> contextBefore(int index, int max) {
        List<String> out = new java.util.ArrayList<String>();
        if (last == null) return out;
        for (int i = index - 1; i >= 0 && out.size() < max; i--) {
            LineDiff.Row row = last.rows.get(i);
            if (row.sign == '.') continue;
            out.add(0, row.text);
        }
        return out;
    }

    private List<String> contextAfter(int index, int max) {
        List<String> out = new java.util.ArrayList<String>();
        if (last == null) return out;
        for (int i = index + 1; i < last.rows.size() && out.size() < max; i++) {
            LineDiff.Row row = last.rows.get(i);
            if (row.sign == '.') continue;
            out.add(row.text);
        }
        return out;
    }

    /** 界面上挂着操作的变更块，按出现顺序；没设操作时是空的 */
    public java.util.List<LineDiff.Hunk> hunks() {
        java.util.List<LineDiff.Hunk> out = new java.util.ArrayList<LineDiff.Hunk>();
        if (hunkAction == null) return out;
        for (LineDiff.Row row : list.getItems()) if (hunkHeads.containsKey(row)) out.add(hunkHeads.get(row));
        return out;
    }

    /** 列出来的对照行的纯文本（复制用）：标记、旧 / 新行号、内容 */
    public String toPlainText() {
        StringBuilder out = new StringBuilder();
        for (LineDiff.Row row : list.getItems()) {
            if (row.sign == '.') { out.append("… 省略 ").append(row.skipped).append(" 行未改动 …\n"); continue; }
            out.append(row.sign).append(' ');
            if (row.oldNumber > 0) out.append(row.oldNumber);
            out.append('\t');
            if (row.newNumber > 0) out.append(row.newNumber);
            out.append('\t').append(row.text).append('\n');
        }
        return out.toString();
    }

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
        if (fillHeight) list.setPrefHeight(Region.USE_COMPUTED_SIZE);
        else list.setPrefHeight(Math.max(1, Math.min(visibleRows, last.rows.size())) * ROW_HEIGHT);
        indexHunkHeads();
        // 渲染后再回到顶部：重新填充后列表会保留原来的滚动位置
        if (Platform.isFxApplicationThread()) list.scrollTo(0);
    }

    /** 对照行里第 n 段连着的变更行对应第 n 个块；行数对得上的才算完整列出来 */
    private void indexHunkHeads() {
        hunkHeads.clear();
        int run = 0, length = 0;
        LineDiff.Row head = null;
        for (int i = 0; i <= last.rows.size(); i++) {
            LineDiff.Row row = i < last.rows.size() ? last.rows.get(i) : null;
            if (row != null && row.changed()) {
                if (length == 0) head = row;
                length++;
                continue;
            }
            if (length == 0) continue;
            if (run < last.hunks.size()) {
                LineDiff.Hunk hunk = last.hunks.get(run);
                if (hunk.oldCount + hunk.newCount == length) hunkHeads.put(head, hunk);
            }
            run++;
            length = 0;
        }
    }

    /** 块级操作的链接：点一下把这一行开头的那个块交出去。内部类：要用到外层的块索引与回调 */
    private final class RowCell extends ListCell<LineDiff.Row> {
        private final Label oldNo = new Label(), newNo = new Label(), mark = new Label();
        private final TextFlow text = new TextFlow();
        private final Hyperlink undo = new Hyperlink();
        private final Label annotationMark = new Label();
        private final ContextMenu rowMenu = new ContextMenu();
        private final MenuItem annotateItem = new MenuItem("添加批注…");
        private final MenuItem removeItem = new MenuItem("删除批注");
        private final HBox box = new HBox(oldNo, newNo, mark, text);
        private final Label skip = new Label();

        RowCell() {
            oldNo.getStyleClass().add("diff-no");
            newNo.getStyleClass().add("diff-no");
            mark.getStyleClass().add("diff-mark");
            text.getStyleClass().add("diff-text");
            HBox.setHgrow(text, Priority.ALWAYS);
            undo.getStyleClass().add("diff-hunk-action");
            undo.setPadding(Insets.EMPTY);
            undo.setFocusTraversable(false);
            undo.setOnAction(event -> {
                if (hunkAction != null) hunkAction.accept((LineDiff.Hunk) undo.getUserData());
            });
            annotationMark.getStyleClass().add("diff-annotation-mark");
            annotationMark.setTooltip(new Tooltip("查看或编辑这一行的批注"));
            annotationMark.setOnMouseClicked(event -> {
                invokeAnnotate();
                event.consume();
            });
            annotateItem.setOnAction(event -> invokeAnnotate());
            removeItem.setOnAction(event -> {
                LineDiff.Row row = getItem();
                if (row != null && annotationHandler != null) annotationHandler.remove(row);
            });
            rowMenu.getItems().addAll(annotateItem, removeItem);
            setOnContextMenuRequested(event -> {
                LineDiff.Row row = getItem();
                if (row == null || row.sign == '.' || annotationHandler == null) return;
                String existing = existingAnnotation(row);
                annotateItem.setText(existing == null || existing.isEmpty() ? "添加批注…" : "编辑批注…");
                removeItem.setVisible(existing != null && !existing.isEmpty());
                if (getScene() != null && getScene().getWindow() != null) rowMenu.show(this, event.getScreenX(), event.getScreenY());
                else invokeAnnotate();   // 无窗口的界面测试 / 离屏环境：直接走编辑回调
                event.consume();
            });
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
            LineDiff.Hunk hunk = hunkOf(row);
            if (hunk == null) box.getChildren().setAll(oldNo, newNo, mark, text);
            else {
                undo.setText(hunkLabel);
                undo.setUserData(hunk);
                box.getChildren().setAll(oldNo, newNo, mark, text, undo);
            }
            String existing = existingAnnotation(row);
            if (existing != null && !existing.trim().isEmpty()) {
                annotationMark.setText("批注");
                annotationMark.setTooltip(new Tooltip(existing.length() > 80 ? existing.substring(0, 79) + "…" : existing));
                box.getChildren().add(annotationMark);
            }
            setGraphic(box);
            if (row.sign == '-') getStyleClass().add("diff-row-del");
            else if (row.sign == '+') getStyleClass().add("diff-row-ins");
        }

        /** 这一行是不是一个挂着操作的变更块的开头；是就返回那个块 */
        private LineDiff.Hunk hunkOf(LineDiff.Row row) {
            return hunkAction == null ? null : hunkHeads.get(row);
        }

        private void invokeAnnotate() {
            LineDiff.Row row = getItem();
            if (row == null || row.sign == '.' || annotationHandler == null) return;
            int index = getIndex();
            annotationHandler.annotate(row, contextBefore(index, 2), contextAfter(index, 2), existingAnnotation(row));
        }

        /** 行内三段：公共前缀、变化部分、公共后缀；超长行截断 */
        private Text[] parts(LineDiff.Row row) {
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

        private Text plain(String value) {
            Text node = new Text(value);
            node.getStyleClass().add("diff-line");
            return node;
        }
    }
}
