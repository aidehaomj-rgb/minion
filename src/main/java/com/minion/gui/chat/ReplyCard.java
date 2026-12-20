package com.minion.gui.chat;

import com.minion.core.checkpoint.TurnChanges;
import com.minion.core.tools.browser.BrowserReceiptThumbnails;
import com.minion.gui.BrowserReceiptStrip;
import com.minion.gui.chat.MarkdownRenderer.Block;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 回复卡（路线图 T05）：流式阶段是普通文本区（增量刷新、不重建节点）；定稿后正文带块级结构时切换为
 * 富视图（标题、斑马纹表格、带语言角标与复制按钮的代码卡、列表、引用），纯段落文本保持可选中。
 * 右上角两个小按钮：复制全文、在富视图与可选中的原文之间切换。
 */
final class ReplyCard extends VBox implements BlockView {

    private final TranscriptModel.ReplyBlock block;
    private final MessageTextPane plain;
    private final VBox rich = new VBox(8);
    private final Label stats = new Label();
    /** 本轮文件变更折叠条（路线图 T08）；没有变更时不占位 */
    private final TurnChangesBar changes = new TurnChangesBar();
    /** 浏览器写动作的局部回执缩略图（M4-A）：默认折叠，没有回执时不占位 */
    private final BrowserReceiptStrip browserReceipts = new BrowserReceiptStrip();
    private java.util.function.Supplier<List<BrowserReceiptThumbnails.Receipt>> browserReceiptsSupplier;
    private final Button copy = new Button("复制全文");
    private final Button selectCopy = new Button("选择复制");
    private final Button toggle = new Button("原文");
    /** 大纲入口（Win7 内网适配 T11）：定稿且标题 ≥ 3 个才出现；点开是标题清单，点一条滚到那个标题 */
    private final Button outline = new Button("大纲");
    private List<ReplyOutline.Entry> outlineEntries = java.util.Collections.<ReplyOutline.Entry>emptyList();
    /** 与 outlineEntries 一一对应的标题节点（排版视图里） */
    private final List<Node> headingNodes = new java.util.ArrayList<Node>();
    private Consumer<String> onLink;
    private Function<String, ContextMenu> linkMenu;
    /** 用户点了“原文”：即使正文可以富渲染也保持文本区 */
    private boolean userWantsPlain;
    private boolean richShown;
    /** 排版视图最近一次渲染用的正文：正文变了要重建（以前只在“排版/原文”切换时建，定稿回填后界面还是旧的坏排版） */
    private String renderedRichText;

    ReplyCard(TranscriptModel.ReplyBlock block) {
        this.block = block;
        getStyleClass().add("flow-reply");
        plain = new MessageTextPane("", true);
        plain.getStyleClass().add("flow-reply-body");
        // 2026-12-03（用户定）：回复卡正文与中间正文一致取 .log-body 的 19px——2.4.14 调大正文、12-02 调大侧栏顶栏时它都还是 16px
        plain.contentArea().getStyleClass().add("log-body");

        Label who = new Label("Minion");
        who.getStyleClass().add("flow-reply-who");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        copy.getStyleClass().add("flow-ghost-button");
        copy.setFocusTraversable(false);
        copy.setTooltip(new Tooltip("复制这条回复的全文"));
        copy.setOnAction(e -> copyAll());
        selectCopy.getStyleClass().add("flow-ghost-button");
        selectCopy.setFocusTraversable(false);
        selectCopy.setTooltip(new Tooltip("切换到可选中的文本并全选，可直接拖选或按 Ctrl+C"));
        selectCopy.setOnAction(e -> selectForCopy());
        toggle.getStyleClass().add("flow-ghost-button");
        toggle.setFocusTraversable(false);
        toggle.setTooltip(new Tooltip("在排版视图与可选中的原文之间切换"));
        toggle.setOnAction(e -> {
            userWantsPlain = richShown;
            update();
        });
        outline.getStyleClass().add("flow-ghost-button");
        outline.setId("reply-outline");
        outline.setFocusTraversable(false);
        outline.setTooltip(new Tooltip("这条回复的小节目录：点一条跳到对应位置"));
        outline.setOnAction(e -> showOutline());
        HBox header = new HBox(8, who, spacer, outline, selectCopy, copy, toggle);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("flow-reply-header");

        stats.getStyleClass().add("flow-reply-stats");
        rich.getStyleClass().add("flow-reply-rich");
        setSpacing(4);
        setPadding(new Insets(10, 14, 10, 14));
        getChildren().addAll(header, plain, rich, browserReceipts, stats, changes);
    }

    MessageTextPane textPane() { return plain; }

    /** 当前是否显示富视图（测试与样式诊断用） */
    boolean isRichShown() { return richShown; }

    Button toggle() { return toggle; }
    Button selectCopy() { return selectCopy; }
    Button outline() { return outline; }

    /** 当前回复的大纲条目（标题层级与文字）；没有排版视图或标题不足时为空 */
    List<ReplyOutline.Entry> outlineEntries() {
        return richShown ? outlineEntries : java.util.Collections.<ReplyOutline.Entry>emptyList();
    }

    /** 点大纲的第 index 条：把对话滚到对应的标题。测试直接调它，菜单项也是调它 */
    boolean jumpToHeading(int index) {
        if (index < 0 || index >= headingNodes.size()) return false;
        return ReplyOutline.scrollTo(headingNodes.get(index));
    }

    private void showOutline() {
        if (!richShown || outlineEntries.size() < ReplyOutline.MIN_HEADINGS) return;
        ContextMenu menu = new ContextMenu();
        for (int i = 0; i < outlineEntries.size(); i++) {
            final int index = i;
            javafx.scene.control.MenuItem item = new javafx.scene.control.MenuItem(
                    ReplyOutline.menuText(outlineEntries.get(i)));
            item.setOnAction(e -> jumpToHeading(index));
            menu.getItems().add(item);
        }
        menu.show(outline, javafx.geometry.Side.BOTTOM, 0, 4);
    }

    /** 点“本轮变更”里的一行时交给宿主打开对照 */
    void setChangeOpener(Consumer<TurnChanges.FileChange> opener) { changes.setOpener(opener); }

    TurnChangesBar changesBar() { return changes; }
    /** 回执缩略图来源（FlowChatView 从当前会话的 BrowserSession 里取）；null = 不显示 */
    void setBrowserReceipts(java.util.function.Supplier<List<BrowserReceiptThumbnails.Receipt>> supplier) {
        this.browserReceiptsSupplier = supplier;
        refreshBrowserReceipts();
    }
    BrowserReceiptStrip browserReceiptStrip() { return browserReceipts; }
    private void refreshBrowserReceipts() {
        List<BrowserReceiptThumbnails.Receipt> list = java.util.Collections.emptyList();
        try { if (browserReceiptsSupplier != null) list = browserReceiptsSupplier.get(); }
        catch (RuntimeException ignored) { }
        if (list == null) list = java.util.Collections.emptyList();
        browserReceipts.setReceipts(list);
    }

    void setLinkHandler(Consumer<String> onLink, Function<String, ContextMenu> linkMenu) {
        this.onLink = onLink;
        this.linkMenu = linkMenu;
        plain.setLinkHandler(onLink, linkMenu);
        if (richShown) rebuildRich();
    }

    @Override public void update() { update(!block.finalized); }

    void update(boolean streaming) {
        String shown = ChatView.stripTaskMarker(block.text);
        boolean canRich = !streaming && block.finalized && ReplyRichness.rich(shown);
        boolean richNow = canRich && !userWantsPlain;
        if (richNow != richShown) {
            richShown = richNow;
            if (richShown) rebuildRich(); else { rich.getChildren().clear(); renderedRichText = null; }
            rich.setVisible(richShown);
            rich.setManaged(richShown);
            plain.setVisible(!richShown);
            plain.setManaged(!richShown);
        }
        // 正文在定稿后仍可能被回填（流式增量拼坏 → 用会话里的最终消息纠正）：已显示排版视图时也要重建
        if (richShown && !shown.equals(renderedRichText)) rebuildRich();
        if (!richShown) plain.setText(shown, streaming);
        toggle.setText(richShown ? "原文" : "排版");
        toggle.setVisible(canRich);
        toggle.setManaged(canRich);
        // 大纲只在排版视图建好之后出现：流式过程中不重建，不会闪
        boolean showOutline = richShown && outlineEntries.size() >= ReplyOutline.MIN_HEADINGS;
        outline.setVisible(showOutline);
        outline.setManaged(showOutline);

        String line = block.stats == null ? "" : block.stats;
        if (line.startsWith("⏱ ")) line = line.substring(2);
        stats.setText(line);
        stats.setVisible(!line.trim().isEmpty());
        stats.setManaged(!line.trim().isEmpty());
        changes.setChanges(block.changes);
        refreshBrowserReceipts();
    }

    /** 富视图正文字号：与阅读列（ArtifactDocumentNodes.READING_SIZE）和 .log-body 一致；标题按级别在上浮 */
    static final int READING_SIZE = 19;

    /** 富视图正文的字体族：跟随界面字体栈（theme.css：Segoe UI + 微软雅黑，可由 ui.font.family 覆盖）。
     *  Text 的字体是显式设的、不吃 CSS 继承，不传的话富视图会退回系统默认字体，字母数字与中文不协调（2026-12-03 用户反馈） */
    private static String bodyFamily() { return com.minion.gui.theme.Theme.bodyFamily(); }

    private void rebuildRich() {
        rich.getChildren().clear();
        headingNodes.clear();
        String family = bodyFamily();
        List<Block> blocks = MarkdownRenderer.parse(ChatView.stripTaskMarker(block.text));
        renderedRichText = ChatView.stripTaskMarker(block.text);
        outlineEntries = ReplyOutline.of(blocks);
        for (Block markdown : blocks) {
            Node node = BlockNodeFactory.create(markdown, onLink, linkMenu, READING_SIZE, family);
            // 与 ReplyOutline.of 同一个口径：有文字的标题才进大纲，条数封顶
            if (markdown.type == MarkdownRenderer.Block.Type.HEADING && headingNodes.size() < outlineEntries.size()
                    && markdown.text != null && !markdown.text.trim().isEmpty()) headingNodes.add(node);
            rich.getChildren().add(node);
        }
    }

    private void copyAll() {
        try {
            ClipboardContent value = new ClipboardContent();
            value.putString(MarkdownRenderer.toPlainText(ChatView.stripTaskMarker(block.text)));
            Clipboard.getSystemClipboard().setContent(value);
            copy.setText("已复制");
        } catch (Exception ignored) {
            copy.setText("复制失败");
        }
        javafx.animation.PauseTransition reset = new javafx.animation.PauseTransition(javafx.util.Duration.seconds(1.5));
        reset.setOnFinished(e -> copy.setText("复制全文"));
        reset.play();
    }

    private void selectForCopy() {
        userWantsPlain = true;
        update();
        javafx.application.Platform.runLater(() -> {
            plain.contentArea().requestFocus();
            plain.contentArea().selectAll();
        });
    }
}
