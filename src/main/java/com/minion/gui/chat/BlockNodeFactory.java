package com.minion.gui.chat;

import com.minion.core.diff.LineDiff;
import com.minion.gui.chat.MarkdownRenderer.Block;
import com.minion.gui.chat.MarkdownRenderer.Span;
import com.minion.gui.chat.MarkdownRenderer.TableRowData;
import com.minion.gui.icon.IconFactory;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;
import javafx.scene.text.Font;
import javafx.scene.text.FontPosture;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Block 结构 → JavaFX 节点（样式类与 theme.css / workbench.css 四套主题变量联动）。
 * 去除硬编码深色文字，确保深色与明亮浅色主题均具备清晰对比度；代码块带语言角标与一键复制。
 */
public class BlockNodeFactory {

    public static javafx.scene.Node create(Block b) {
        return create(b, null, null);
    }

    /** 只透传 Markdown 原始目标；路径安全校验及打开策略由调用方负责。 */
    public static javafx.scene.Node create(Block b, Consumer<String> onLink,
                                           Function<String, ContextMenu> linkMenu) {
        return create(b, onLink, linkMenu, 16);
    }

    public static javafx.scene.Node create(Block b, Consumer<String> onLink,
                                           Function<String, ContextMenu> linkMenu, int bodySize) {
        return create(b, onLink, linkMenu, bodySize, null);
    }

    /** bodyFamily：正文的字体族（null = 系统默认）。Text 节点的字体是显式设的，不吃 CSS 的 -fx-font-family，
     *  所以富视图要用界面字体栈（Segoe UI + 微软雅黑）时得由调用方传进来；代码仍是 Consolas。 */
    public static javafx.scene.Node create(Block b, Consumer<String> onLink,
                                           Function<String, ContextMenu> linkMenu, int bodySize, String bodyFamily) {
        String family = bodyFamily == null || bodyFamily.trim().isEmpty() ? Font.getDefault().getFamily() : bodyFamily.trim();
        switch (b.type) {
            case HEADING: {
                int headingSize = bodySize + Math.max(1, 5 - b.level);
                if (hasLinks(b.spans)) {
                    TextFlow tf = flow(b.spans, b.text, onLink, linkMenu, "md-heading-text", headingSize, true, family);
                    tf.getStyleClass().add("md-heading-flow");
                    return tf;
                }
                Label l = new Label(b.text);
                l.setWrapText(true);
                l.setMaxWidth(Double.MAX_VALUE);
                l.getStyleClass().addAll("md-heading", "md-h" + Math.max(1, Math.min(6, b.level)));
                l.setStyle("-fx-font-size: " + headingSize + "px;");
                return l;
            }
            case CODE: {
                if ("mermaid".equalsIgnoreCase(b.lang == null ? "" : b.lang.trim())) {
                    return new MermaidCard(b.text);
                }
                return codeCard(b.lang, b.text);
            }
            case PARAGRAPH: {
                TextFlow flow = flow(b.spans, b.text, onLink, linkMenu, "md-text", bodySize, false, family);
                flow.getStyleClass().add("md-paragraph");
                flow.setPadding(new Insets(2, 0, 2, 0));
                return flow;
            }
            case LIST: {
                VBox box = new VBox(4);
                box.getStyleClass().add("md-list");
                for (Block item : b.items) {
                    HBox row = new HBox(8);
                    row.setAlignment(Pos.TOP_LEFT);
                    Label bullet = new Label("•");
                    bullet.getStyleClass().add("md-bullet");
                    bullet.setMinWidth(Region.USE_PREF_SIZE);
                    TextFlow flow = flow(item.spans, item.text, onLink, linkMenu, "md-text", bodySize, false, family);
                    flow.setMinWidth(0);
                    HBox.setHgrow(flow, Priority.ALWAYS);
                    row.getChildren().addAll(bullet, flow);
                    box.getChildren().add(row);
                }
                return box;
            }
            case QUOTE: {
                if (hasLinks(b.spans)) {
                    TextFlow flow = flow(b.spans, b.text, onLink, linkMenu, "md-quote-text", bodySize, false, family);
                    flow.getStyleClass().add("md-quote");
                    return flow;
                }
                Label l = new Label(b.text);
                l.setWrapText(true);
                l.setMaxWidth(Double.MAX_VALUE);
                l.getStyleClass().addAll("md-quote", "md-quote-label");
                return l;
            }
            case TABLE: {
                GridPane grid = new GridPane();
                grid.getStyleClass().add("md-table");
                int columns = 1;
                for (TableRowData r : b.rows) columns = Math.max(columns, r.cells.size());
                double minColumn = columns <= 3 ? 100 : (columns <= 5 ? 84 : 60);
                for (int c = 0; c < columns; c++) {
                    ColumnConstraints cc = new ColumnConstraints();
                    cc.setMinWidth(minColumn);
                    cc.setPercentWidth(100.0 / columns);
                    grid.getColumnConstraints().add(cc);
                }
                grid.setMinWidth(0);
                grid.setMaxWidth(Double.MAX_VALUE);
                int rowIdx = 0;
                for (TableRowData r : b.rows) {
                    String rowClass = r.header ? "md-table-head"
                            : (rowIdx % 2 == 0 ? "md-table-even" : "md-table-odd");
                    for (int c = 0; c < r.cells.size(); c++) {
                        TextFlow cellNode;
                        if (c < r.cellSpans.size() && hasLinks(r.cellSpans.get(c))) {
                            cellNode = flow(r.cellSpans.get(c), r.cells.get(c), onLink, linkMenu,
                                    "md-table-text", bodySize, r.header, family);
                        } else {
                            Text t = new Text(r.cells.get(c));
                            t.setFont(Font.font(family,
                                    r.header ? FontWeight.BOLD : FontWeight.NORMAL, bodySize));
                            t.getStyleClass().add(r.header ? "md-table-head-text" : "md-table-text");
                            cellNode = new TextFlow(t);
                        }
                        cellNode.getStyleClass().addAll("md-table-cell", rowClass);
                        cellNode.setMinWidth(0);
                        cellNode.setMaxWidth(Double.MAX_VALUE);
                        GridPane.setHgrow(cellNode, Priority.ALWAYS);
                        GridPane.setFillWidth(cellNode, true);
                        grid.add(cellNode, c, rowIdx);
                    }
                    rowIdx++;
                }
                return grid;
            }
            default: {
                Label l = new Label(b.text == null ? "" : b.text);
                l.getStyleClass().add("md-fallback");
                return l;
            }
        }
    }

    /** 代码卡的行号栏（W14）：默认不带。用户在哪张卡上点了「行号」，之后新建的卡也照这个选择（只记在内存里，不写配置） */
    static final boolean LINE_NUMBERS_BY_DEFAULT = false;
    private static volatile boolean lineNumbersWanted = LINE_NUMBERS_BY_DEFAULT;
    /** 行数不超过这个数才排行号栏：太多行的卡保持整块正文（一行一个容器太慢） */
    static final int MAX_NUMBERED_LINES = 2000;

    public static boolean lineNumbersWanted() { return lineNumbersWanted; }
    public static void wantLineNumbers(boolean wanted) { lineNumbersWanted = wanted; }

    /** 现代代码块卡片：顶部语言角标 + 行号开关 + 一键复制按钮，下方等宽代码正文 */
    private static VBox codeCard(String lang, String rawCode) {
        final String code = rawCode == null ? "" : rawCode;
        VBox card = new VBox();
        card.getStyleClass().add("md-code-card");

        String langText = (lang == null || lang.trim().isEmpty()) ? "TEXT" : lang.trim().toUpperCase();
        Label langLabel = new Label(langText);
        langLabel.getStyleClass().add("md-code-lang");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        SVGPath copyIcon = IconFactory.copy();
        IconFactory.size(copyIcon, 13);
        Button copyBtn = new Button("复制", copyIcon);
        copyBtn.getStyleClass().add("md-code-copy");
        copyBtn.setFocusTraversable(false);
        copyBtn.setTooltip(new Tooltip("复制代码"));
        copyBtn.setOnAction(e -> {
            try {
                ClipboardContent cc = new ClipboardContent();
                cc.putString(code);
                Clipboard.getSystemClipboard().setContent(cc);
                copyBtn.setText("已复制");
                if (!copyBtn.getStyleClass().contains("copied")) copyBtn.getStyleClass().add("copied");
                PauseTransition reset = new PauseTransition(Duration.seconds(1.5));
                reset.setOnFinished(ev -> {
                    copyBtn.setText("复制");
                    copyBtn.getStyleClass().remove("copied");
                });
                reset.play();
            } catch (Exception ignored) { }
        });

        // 行号栏：这张卡带不带，跟着用户最近一次的选择；行数太多的卡排不了（开关变灰并说明原因）
        final boolean canNumber = LineDiff.lines(code).size() <= MAX_NUMBERED_LINES;
        final boolean[] numbered = { canNumber && lineNumbersWanted };
        Button numberBtn = new Button("行号");
        numberBtn.getStyleClass().add("md-code-copy");
        numberBtn.setFocusTraversable(false);
        numberBtn.setDisable(!canNumber);
        numberBtn.setTooltip(new Tooltip(canNumber ? "显示 / 隐藏行号（之后的代码卡也照这个来）"
                : "行数超过 " + MAX_NUMBERED_LINES + " 行，不排行号"));
        Runnable paint = () -> {
            numberBtn.setText(numbered[0] ? "隐藏行号" : "行号");
            card.getChildren().set(1, codeBody(lang, code, numbered[0]));
        };
        numberBtn.setOnAction(e -> {
            numbered[0] = !numbered[0];
            lineNumbersWanted = numbered[0];
            paint.run();
        });

        HBox header = new HBox(8, langLabel, spacer, numberBtn, copyBtn);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("md-code-header");

        card.getChildren().addAll(header, codeBody(lang, code, numbered[0]));
        return card;
    }

    private static javafx.scene.Node codeBody(String lang, String code, boolean numbered) {
        javafx.scene.Node body = numbered ? numberedCode(lang, code) : highlightedCode(lang, code);
        body.getStyleClass().addAll("code-block", "md-code-body");
        return body;
    }

    private static javafx.scene.Node highlightedCode(String lang, String code) {
        CodeHighlighter.Result result = CodeHighlighter.highlight(lang, code);
        if (result.simplified) {
            Label plain = new Label(code);
            plain.setWrapText(true);
            plain.setMaxWidth(Double.MAX_VALUE);
            plain.setFont(Font.font("Consolas", 14));
            return plain;
        }
        TextFlow flow = new TextFlow();
        flow.setMaxWidth(Double.MAX_VALUE);
        for (CodeHighlighter.Token token : result.tokens) flow.getChildren().add(styled(token.text, token));
        return flow;
    }

    /** 带行号栏的正文：一行一个容器（行号 | 这一行的代码），行号与代码天然对齐 */
    private static javafx.scene.Node numberedCode(String lang, String code) {
        List<List<Text>> lines = lineTokens(lang, code);
        VBox rows = new VBox();
        rows.getStyleClass().add("md-code-lines");
        Font mono = Font.font("Consolas", 14);
        String pattern = "%" + String.valueOf(lines.size()).length() + "d";
        for (int i = 0; i < lines.size(); i++) {
            Label number = new Label(String.format(java.util.Locale.ROOT, pattern, i + 1));
            number.getStyleClass().add("md-code-line-no");
            number.setFont(mono);
            number.setMinWidth(Region.USE_PREF_SIZE);
            number.setPadding(Insets.EMPTY);
            List<Text> tokens = lines.get(i);
            TextFlow line = new TextFlow();
            line.getStyleClass().add("md-code-line");
            if (tokens.isEmpty()) line.getChildren().add(plain(" ", mono));   // 空行也要占一行高，行号才对得上
            else line.getChildren().setAll(tokens);
            HBox row = new HBox(number, line);
            row.getStyleClass().add("md-code-row");
            rows.getChildren().add(row);
        }
        return rows;
    }

    /** 把高亮结果按行拆开：每个 token 的文字在换行处切开，换行本身不进任何一行 */
    private static List<List<Text>> lineTokens(String lang, String code) {
        List<List<Text>> out = new ArrayList<List<Text>>();
        List<Text> current = new ArrayList<Text>();
        out.add(current);
        Font mono = Font.font("Consolas", 14);
        CodeHighlighter.Result result = CodeHighlighter.highlight(lang, code);
        if (result.simplified) {
            boolean first = true;
            for (String line : LineDiff.lines(code)) {
                if (!first) { current = new ArrayList<Text>(); out.add(current); }
                first = false;
                if (!line.isEmpty()) current.add(plain(line, mono));
            }
            return out;
        }
        for (CodeHighlighter.Token token : result.tokens) {
            String text = token.text;
            int start = 0;
            while (true) {
                int end = text.indexOf('\n', start);
                String piece = text.substring(start, end < 0 ? text.length() : end);
                if (piece.endsWith("\r")) piece = piece.substring(0, piece.length() - 1);
                if (!piece.isEmpty()) current.add(styled(piece, token));
                if (end < 0) break;
                current = new ArrayList<Text>();
                out.add(current);
                start = end + 1;
            }
        }
        return out;
    }

    private static Text styled(String text, CodeHighlighter.Token token) {
        Text node = new Text(text);
        node.setFont(Font.font("Consolas", 14));
        node.getStyleClass().addAll("md-code-token",
                "md-token-" + token.kind.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'));
        return node;
    }

    private static Text plain(String text, Font font) {
        Text node = new Text(text);
        node.setFont(font);
        node.getStyleClass().add("md-code-token");
        return node;
    }

    private static boolean hasLinks(List<Span> spans) {
        for (Span span : spans) if (span.href != null) return true;
        return false;
    }

    private static TextFlow flow(List<Span> spans, String fallback, Consumer<String> onLink,
                                 Function<String, ContextMenu> linkMenu, String textStyleClass,
                                 double size, boolean bold, String family) {
        TextFlow flow = new TextFlow();
        if (spans.isEmpty()) {
            Text text = new Text(fallback == null ? "" : fallback);
            text.setFont(Font.font(family,
                    bold ? FontWeight.BOLD : FontWeight.NORMAL, size > 0 ? size : 16));
            text.getStyleClass().add(textStyleClass);
            flow.getChildren().add(text);
        }
        for (Span s : spans) {
            String style = s.style == null ? "" : s.style;
            boolean isCode = style.contains("code");
            Font font = Font.font(isCode ? "Consolas" : family,
                    bold || style.contains("bold") ? FontWeight.BOLD : FontWeight.NORMAL,
                    style.contains("italic") ? FontPosture.ITALIC : FontPosture.REGULAR,
                    size > 0 ? size : 16);
            if (s.href != null) {
                Hyperlink link = link(s.text, s.href, onLink, linkMenu);
                link.setFont(font);
                flow.getChildren().add(link);
            } else {
                Text text = new Text(s.text);
                text.setFont(font);
                text.setStrikethrough(style.contains("strike"));
                text.getStyleClass().add(isCode ? "md-inline-code" : textStyleClass);
                flow.getChildren().add(text);
            }
        }
        return flow;
    }

    /** 与分页链接条共享交互规则；右键时才向调用方索取菜单，不自行创建打开动作。 */
    static Hyperlink link(String label, String href, Consumer<String> onLink,
                          Function<String, ContextMenu> linkMenu) {
        Hyperlink link = new Hyperlink(label);
        link.setWrapText(true);
        link.setUserData(href);
        link.setTooltip(new Tooltip(href));
        link.setPadding(Insets.EMPTY);
        link.getStyleClass().add("md-link");
        link.setOnAction(event -> {
            if (onLink != null) onLink.accept(href);
        });
        link.setOnContextMenuRequested(event -> {
            ContextMenu menu = linkMenu == null ? null : linkMenu.apply(href);
            link.setContextMenu(menu);
            if (menu != null && link.getScene() != null && link.getScene().getWindow() != null
                    && link.getScene().getWindow().isShowing()) {
                menu.show(link, event.getScreenX(), event.getScreenY());
            }
            event.consume();
        });
        return link;
    }
}
