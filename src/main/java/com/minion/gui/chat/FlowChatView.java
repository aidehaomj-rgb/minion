package com.minion.gui.chat;

import com.minion.core.agent.SteeringReceipt;
import com.minion.core.checkpoint.TurnChanges;
import com.minion.core.config.Config;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.EventList;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;

/**
 * 新对话界面（{@code ui.chat.mode=flow}）：按“输入 → 执行时间轴 → 最终回复 → 交付物”组织的居中阅读列。
 *
 * <p>与 {@link ChatView}（classic）共用事件缓冲、分页、会话视图缓存和滚动策略；块序由纯逻辑的
 * {@link TranscriptModel} 决定，这里只负责把模型的变动增量渲染成节点：
 * 用户块、系统行、时间轴卡片、回复卡（流式文本 → 定稿富文本）、子 Agent 矩阵卡、交付物卡。
 * 错误与命令结果始终独立可见，不进折叠区。
 */
public final class FlowChatView extends VBox implements TranscriptView {

    /** 一页最多这么多条可见事件（与 classic 一致；流式增量在分页时已合并） */
    static final int HISTORY_PAGE_SIZE = 150;
    /** 顶层块上限：超过即按最近一页事件重建。必须大于一页的事件数，否则贴着上限时每来一个事件都要重建 */
    static final int MAX_BLOCKS = 200;
    static final double ROW_PADDING = 16;
    static final int DEFAULT_READER_MAX_WIDTH = 880;

    private static final String EMPTY_HINT = "输入消息开始新的会话";

    private final EventList events;
    private final SessionHandle handle;
    private final TranscriptModel model = new TranscriptModel();
    private final Map<TranscriptModel.Block, Node> nodes = new IdentityHashMap<TranscriptModel.Block, Node>();
    /** 全部可选中正文：任一获得焦点即清掉其余的选区（Ctrl+C 只复制焦点块） */
    private final List<MessageTextPane> selectables = new ArrayList<MessageTextPane>();
    /** 阅读列当前宽度：各块与输入舱共用，绑定到每个块的 maxWidth */
    private final javafx.beans.property.ReadOnlyDoubleWrapper columnWidth =
            new javafx.beans.property.ReadOnlyDoubleWrapper(560);

    private final Button older = new Button("更早");
    private final Button newer = new Button("较新");
    private final Button latest = new Button("回到最新");
    private final Button archiveButton = new Button();
    private int archivedFiles;
    private Runnable openArtifactArchive = () -> {};
    private final Label pageInfo = new Label();
    private final HBox historyBar = new HBox(6, older, newer, latest, pageInfo, archiveButton);
    private final List<Integer> forwardPages = new ArrayList<Integer>();
    /** 本轮文件变更（路线图 T08）：取数方式、点开一行的回调、已请求过的回复（同一页内只取一次） */
    private TranscriptView.TurnChangesLoader turnChangesLoader;
    private Consumer<TurnChanges.FileChange> turnChangeOpener;
    private final Set<TranscriptModel.ReplyBlock> changesRequested =
            Collections.newSetFromMap(new IdentityHashMap<TranscriptModel.ReplyBlock, Boolean>());
    /** 页面代次：重建页面（翻页、截断、清空）后，旧页面发出的取数回调作废 */
    private int pageGeneration;
    private int pageStart, pageEnd;
    private boolean browsingHistory;

    private int replayed;
    private int bindEpoch;
    private boolean bound;
    private boolean replaying;
    /** 流式增量合并闸门 + 到点刷新定时器（只在 FX 线程上用） */
    private final StreamCoalescer coalescer = new StreamCoalescer(StreamCoalescer.viewIntervalNanos, System::nanoTime);
    private javafx.animation.PauseTransition streamFlush;
    /** 最近一次安排到点刷新时的绑定代次：定时器只创建一次，回调里比对的是它（见 armStreamFlush） */
    private int streamFlushEpoch;
    private boolean empty = true;
    private double savedVvalue = 1.0;
    private Runnable scrollBottomRequest;
    private DoubleConsumer trimListener;
    private Consumer<String> fileLinkHandler;
    private Function<String, ContextMenu> fileLinkMenu;
    /** 交付物卡的三个操作（参数是绝对路径）：右侧预览 / 外部打开 / 定位文件夹 */
    private Consumer<String> previewAction, openAction, revealAction;

    public FlowChatView(EventList events, SessionHandle handle) {
        this.events = events;
        this.handle = handle;
        getStyleClass().addAll("panel-dark", "flow-transcript");
        setSpacing(12);
        setPadding(new Insets(14, ROW_PADDING, 14, ROW_PADDING));
        widthProperty().addListener((obs, ov, nv) -> updateColumnWidth());
        historyBar.getStyleClass().add("history-navigation");
        older.setId("history-older");
        older.setAccessibleText("加载更早历史");
        older.setTooltip(new Tooltip("加载更早历史"));
        newer.setTooltip(new Tooltip("查看较新一页"));
        latest.setTooltip(new Tooltip("返回最新消息"));
        archiveButton.setId("artifact-archive-button");
        archiveButton.setMinWidth(Region.USE_PREF_SIZE);
        archiveButton.setOnAction(e -> openArtifactArchive.run());
        archiveButton.managedProperty().bind(archiveButton.visibleProperty());
        archiveButton.setTooltip(new Tooltip("打开右侧工作区的成果列表"));
        pageInfo.getStyleClass().add("history-info");
        pageInfo.setMinWidth(0);
        pageInfo.setTooltip(new Tooltip("每页最多 " + HISTORY_PAGE_SIZE + " 条。浏览历史时，新消息不会打断当前阅读。"));
        HBox.setHgrow(pageInfo, Priority.ALWAYS);
        newer.visibleProperty().bind(newer.disableProperty().not());
        newer.managedProperty().bind(newer.visibleProperty());
        latest.visibleProperty().bind(latest.disableProperty().not());
        latest.managedProperty().bind(latest.visibleProperty());
        clear();
        older.setOnAction(e -> {
            forwardPages.add(pageEnd);
            browsingHistory = true;
            // 攒着的流式增量丢掉：历史页期间不往模型里加事件，回到最新页时会整页重建，再补就重复了
            coalescer.reset();
            if (streamFlush != null) streamFlush.stop();
            showPage(pageStart);
        });
        newer.setOnAction(e -> {
            if (!forwardPages.isEmpty()) showPage(forwardPages.remove(forwardPages.size() - 1));
        });
        latest.setOnAction(e -> { browsingHistory = false; forwardPages.clear(); bind(true); });
    }

    public static FlowChatView forSession(SessionHandle h) {
        return new FlowChatView(h.controller.eventList(), h);
    }

    /** minHeight = prefHeight：防止 ScrollPane 压缩内容后长消息被压矮出现内部滚动条（与 classic 同因） */
    @Override
    protected double computeMinHeight(double width) {
        return computePrefHeight(width);
    }

    @Override public SessionHandle handle() { return handle; }

    @Override public javafx.scene.Node node() { return this; }

    @Override public void setOpenArtifactArchive(Runnable open) { openArtifactArchive = open; }

    @Override public void rememberVvalue(double v) { this.savedVvalue = v; }

    @Override public double savedVvalue() { return savedVvalue; }

    @Override public void setScrollBottomRequest(Runnable r) { this.scrollBottomRequest = r; }

    @Override public void setTrimListener(DoubleConsumer listener) { this.trimListener = listener; }

    @Override
    public void setFileLinkHandler(Consumer<String> handler, Function<String, ContextMenu> menu) {
        fileLinkHandler = handler;
        fileLinkMenu = menu;
        for (MessageTextPane pane : selectables) pane.setLinkHandler(handler, menu);
        for (Node node : nodes.values()) {
            if (node instanceof ReplyCard) ((ReplyCard) node).setLinkHandler(handler, menu);
            else if (node instanceof TimelineCard) ((TimelineCard) node).setLinkHandler(handler, menu);
        }
    }

    @Override
    public void setDeliverableActions(Consumer<String> preview, Consumer<String> open, Consumer<String> reveal) {
        previewAction = preview;
        openAction = open;
        revealAction = reveal;
    }

    private Consumer<String> pruneAction;

    @Override
    public void setPruneAction(Consumer<String> action) {
        pruneAction = action;
        for (Node node : nodes.values()) if (node instanceof TimelineCard) ((TimelineCard) node).setPruneAction(action);
    }

    @Override
    public void setTurnChanges(TurnChangesLoader loader, Consumer<TurnChanges.FileChange> opener) {
        turnChangesLoader = loader;
        turnChangeOpener = opener;
        for (Node node : nodes.values())
            if (node instanceof ReplyCard) ((ReplyCard) node).setChangeOpener(opener);
        if (loader == null) return;
        for (TranscriptModel.Block block : model.blocks())
            if (block instanceof TranscriptModel.ReplyBlock) requestTurnChanges((TranscriptModel.ReplyBlock) block);
    }

    /** 回复定稿后取一次本轮的文件变更；同一条回复只取一次，页面重建后旧回调作废 */
    private void requestTurnChanges(final TranscriptModel.ReplyBlock reply) {
        if (turnChangesLoader == null || handle == null || reply.changes != null || !reply.finalized) return;
        if (reply.turnStartedAt <= 0 || reply.turnEndedAt < reply.turnStartedAt) return;
        if (!changesRequested.add(reply)) return;
        final SessionHandle session = handle;
        final long since = reply.turnStartedAt, until = reply.turnEndedAt;
        final int page = pageGeneration;
        turnChangesLoader.load(session, since, until, found -> {
            if (page != pageGeneration) return;         // 回调约定在 FX 线程；页面已重建则丢弃
            reply.changes = found == null ? Collections.<TurnChanges.FileChange>emptyList() : found;
            updateNode(reply);
        });
    }

    /** 兼容旧调用：固定宽度规则。 */
    static double columnWidth(double available, double maxWidth) {
        return columnWidth(available, maxWidth, false);
    }

    /** 自适应时使用对话区几乎全部宽度；关闭后才使用固定上限。 */
    static double columnWidth(double available, double maxWidth, boolean adaptive) {
        return com.minion.gui.layout.ReadingWidth.resolve(available, maxWidth, adaptive);
    }

    private void updateColumnWidth() {
        double available = getWidth() - getPadding().getLeft() - getPadding().getRight();
        columnWidth.set(columnWidth(available, readerMaxWidth(), readerAdaptive()));
    }

    static int readerMaxWidth() {
        Config config = com.minion.gui.MinionApp.config();
        return config == null ? DEFAULT_READER_MAX_WIDTH : config.readerMaxWidth();
    }

    static boolean readerAdaptive() {
        Config config = com.minion.gui.MinionApp.config();
        return config == null || config.readerAdaptive();
    }

    // ==================== 事件绑定与分页（与 classic 同一套生命周期） ====================

    @Override
    public void bind(boolean active) {
        if (active) {
            final int epoch = ++bindEpoch;
            bound = true;
            EventList.Listener listener = e -> Platform.runLater(() -> {
                if (!bound || bindEpoch != epoch) return;
                replayed++;
                if (!browsingHistory) {
                    pageEnd = replayed;
                    // 流式增量经合并闸门：间隔内的几段攒成一次刷新（见 StreamCoalescer），其它事件照常逐个处理
                    for (Ev ready : coalescer.offer(e)) onEventFx(ready);
                    if (coalescer.timerNeeded()) armStreamFlush(epoch);
                } else if (e.kind == Kind.STEERING_UPDATE) {
                    onEventFx(e);
                }
                updateHistoryBar();
            });
            EventList.Replay tail = events.rebindRecent(listener, events.size(), 1, 1);
            replayed = tail.nextIndex;
            showPage(browsingHistory ? pageEnd : replayed);
        } else {
            bound = false;
            bindEpoch++;
            coalescer.reset();
            if (streamFlush != null) streamFlush.stop();
            events.setActive(false, null);
        }
    }

    /** 闸门说需要时安排一次到点刷新：同一个 80 毫秒窗口内只安排一次。
     *  定时器只创建一次，回调里比对的代次取自 {@link #streamFlushEpoch}（每次安排都更新）；不能把创建那一刻的代次写死在回调里：
     *  会话切换、重绑之后写死的旧代次永远对不上，到点就走 reset()，把攒着的增量丢掉，界面上只剩每个间隔直通的那一段 */
    private void armStreamFlush(final int epoch) {
        streamFlushEpoch = epoch;
        if (streamFlush == null) {
            streamFlush = new javafx.animation.PauseTransition(javafx.util.Duration.millis(
                    StreamCoalescer.viewIntervalNanos / 1_000_000.0));
            streamFlush.setOnFinished(event -> {
                if (!bound || bindEpoch != streamFlushEpoch || browsingHistory) { coalescer.reset(); return; }
                for (Ev ready : coalescer.flush()) onEventFx(ready);
                updateHistoryBar();
            });
        }
        streamFlush.playFromStart();
    }

    @Override public void clear() {
        resetNodes();
        coalescer.reset();
        if (streamFlush != null) streamFlush.stop();
        forwardPages.clear();
        browsingHistory = false;
        pageStart = pageEnd = 0;
        archivedFiles = 0;
        updateHistoryBar();
        empty = true;
        replayed = 0;
        nodes.clear();
        selectables.clear();
        model.reset();
        pageGeneration++;
        changesRequested.clear();
        getChildren().add(emptyHint(EMPTY_HINT));
    }

    private void showPage(int before) {
        EventList.Page page = events.pageBefore(before, HISTORY_PAGE_SIZE);
        pageStart = page.start;
        pageEnd = page.end;
        archivedFiles = 0;
        resetNodes();
        nodes.clear();
        selectables.clear();
        model.reset();
        pageGeneration++;
        changesRequested.clear();
        replaying = true;
        try {
            for (Ev e : page.events) {
                if (e.kind == Kind.ARTIFACT_ARCHIVE) archivedFiles = parseCount(e.text);
                else model.accept(e);
            }
            model.finishReplay(handle != null && handle.running);
            for (TranscriptModel.Block block : model.blocks()) appendNode(block);
        } finally {
            replaying = false;
        }
        if (model.blocks().isEmpty())
            getChildren().add(emptyHint(page.end == 0 ? EMPTY_HINT : "此页暂无可显示内容；可加载更早历史或返回最新消息"));
        updateHistoryBar();
    }

    private static int parseCount(String text) {
        try { return Integer.parseInt(text.trim()); }
        catch (RuntimeException invalid) { return 0; }
    }

    private void onEventFx(Ev e) {
        if (e.kind == Kind.ARTIFACT_ARCHIVE) {
            archivedFiles = parseCount(e.text);
            return;
        }
        // 完成时间行到达时消息已落盘：用会话里的最终正文回填一次，修掉流式增量拼坏导致的错位表格
        if (!replaying && e.kind == Kind.SYSTEM && e.text != null && e.text.startsWith("完成时间："))
            model.reconcileLatestReply(ReplyTexts.lastAssistantBody(handle));
        model.accept(e);
        applyChanges(model.drain());
        if (!replaying && e.kind == Kind.USER_MESSAGE && scrollBottomRequest != null) scrollBottomRequest.run();
    }

    @Override public void appendSystemLine(String text) {
        onEventFx(new Ev(Kind.SYSTEM, text, null));
    }

    @Override public boolean focusText(String text) {
        int index = events.indexOfVisibleText(text);
        if (index < 0) return false;
        if (index < pageStart || index >= pageEnd) showPage(index + 1);
        return true;
    }

    private void applyChanges(List<TranscriptModel.Change> changes) {
        Node anchor = collapsingAnchor(changes);
        for (TranscriptModel.Change change : changes) {
            switch (change.type) {
                case ADD: appendNode(change.block); break;
                case UPDATE: updateNode(change.block); break;
                case REMOVE: removeNode(change.block); break;
                default: break;
            }
        }
        if (anchor != null) keepInPlace(anchor);
        trim();
    }

    /** 有时间轴即将自动折叠时，返回它后面那一行：折叠会让上方内容变矮，需要保住用户正在看的位置 */
    private Node collapsingAnchor(List<TranscriptModel.Change> changes) {
        for (TranscriptModel.Change change : changes) {
            if (change.type != TranscriptModel.ChangeType.UPDATE) continue;
            if (!(change.block instanceof TranscriptModel.TimelineBlock)) continue;
            Node node = nodes.get(change.block);
            if (!(node instanceof TimelineCard)) continue;
            if (((TimelineCard) node).isExpanded() && !((TranscriptModel.TimelineBlock) change.block).expanded) {
                List<Node> children = getChildren();
                int index = children.indexOf(node.getParent());
                return index >= 0 && index + 1 < children.size() ? children.get(index + 1) : null;
            }
        }
        return null;
    }

    /** 视口顶部的绝对位置守恒：折叠后内容变矮，按锚点行的位移修正 vvalue（贴底时交给自动跟随） */
    private void keepInPlace(Node anchor) {
        ScrollPane scroll = scrollPaneOf(this);
        if (scroll == null) return;
        double viewport = scroll.getViewportBounds().getHeight();
        double height = getLayoutBounds().getHeight();
        final double v = scroll.getVvalue();
        if (height - viewport <= 0 || v >= 0.999) return;
        final double before = topOf(anchor);
        final double top = v * (height - viewport);
        Platform.runLater(() -> Platform.runLater(() -> {
            double scrollable = getLayoutBounds().getHeight() - viewport;
            if (scrollable <= 0) return;
            double target = top + (topOf(anchor) - before);
            scroll.setVvalue(Math.max(0.0, Math.min(1.0, target / scrollable)));
        }));
    }

    /** 节点左上角到本视图顶部的距离 */
    private double topOf(Node node) {
        double top = 0;
        for (Node n = node; n != this && n != null; n = n.getParent()) top += n.getLayoutY();
        return top;
    }

    private static ScrollPane scrollPaneOf(Node node) {
        for (Parent parent = node.getParent(); parent != null; parent = parent.getParent())
            if (parent instanceof ScrollPane) return (ScrollPane) parent;
        return null;
    }

    private void trim() {
        if (replaying || model.blocks().size() <= MAX_BLOCKS) return;
        Map<TranscriptModel.Block, Node> old = new IdentityHashMap<TranscriptModel.Block, Node>(nodes);
        double before = totalHeight();
        showPage(replayed);
        double retained = 0;
        for (Map.Entry<TranscriptModel.Block, Node> entry : old.entrySet()) {
            if (nodes.get(entry.getKey()) == null) continue;
            retained += entry.getValue().getParent().getLayoutBounds().getHeight() + getSpacing();
        }
        if (trimListener != null) trimListener.accept(Math.max(0, before - retained));
    }

    private double totalHeight() {
        double total = 0;
        for (Node child : getChildren()) total += child.getLayoutBounds().getHeight() + getSpacing();
        return total;
    }

    // ==================== 块 → 节点 ====================

    private void resetNodes() {
        getChildren().clear();
        getChildren().add(historyBar);
    }

    private void updateHistoryBar() {
        older.setDisable(pageStart == 0);
        older.setVisible(pageStart > 0 || browsingHistory);
        older.setManaged(older.isVisible());
        newer.setDisable(forwardPages.isEmpty());
        latest.setDisable(!browsingHistory);
        historyBar.setVisible(pageStart > 0 || browsingHistory || archivedFiles > 0);
        historyBar.setManaged(historyBar.isVisible());
        pageInfo.setText(browsingHistory ? "历史浏览" : pageStart > 0 ? "对话历史" : "");
        archiveButton.setVisible(archivedFiles > 0);
        if (archivedFiles > 0) archiveButton.setText("历史成果 · " + archivedFiles);
    }

    private Node emptyHint(String content) {
        Label label = new Label(content);
        label.setWrapText(true);
        label.getStyleClass().add("transcript-hint");
        label.maxWidthProperty().bind(columnWidth);
        HBox row = new HBox(label);
        row.setAlignment(Pos.TOP_CENTER);
        return row;
    }

    private Node wrap(Region content) {
        boolean compactGuidance = content instanceof UserRow && ((UserRow) content).isCompactGuidance();
        content.maxWidthProperty().bind(compactGuidance ? columnWidth.multiply(0.82) : columnWidth);
        HBox.setHgrow(content, compactGuidance ? Priority.NEVER : Priority.ALWAYS);   // 普通块铺列宽；引导胶囊按内容宽度左对齐
        HBox row = new HBox(content);
        row.setAlignment(compactGuidance ? Pos.CENTER_LEFT : Pos.TOP_CENTER);
        row.getStyleClass().add("flow-row");
        if (compactGuidance) row.getStyleClass().add("flow-row-supplement");
        return row;
    }

    /** 相邻引导胶囊条收紧行距（VBox 12px 间距叠加上边距 -8px = 4px），不合并模型块、不影响增量索引 */
    private void updateSupplementRowMargins() {
        boolean previousSupplement = false;
        for (Node child : getChildren()) {
            boolean supplement = child.getStyleClass().contains("flow-row-supplement");
            if (supplement) VBox.setMargin(child, previousSupplement ? new Insets(-8, 0, 0, 0) : Insets.EMPTY);
            previousSupplement = supplement;
        }
    }

    private Region render(TranscriptModel.Block block) {
        switch (block.kind) {
            case USER: return new UserRow((TranscriptModel.UserBlock) block);
            case SYSTEM: return new SystemRow((TranscriptModel.SystemBlock) block);
            case TIMELINE:
                TimelineCard timeline = new TimelineCard((TranscriptModel.TimelineBlock) block);
                timeline.setPruneAction(pruneAction);
                return timeline;
            case REPLY:
                ReplyCard reply = new ReplyCard((TranscriptModel.ReplyBlock) block);
                reply.setChangeOpener(turnChangeOpener);
                reply.setBrowserReceipts(() -> browserReceiptsForReply());
                return reply;
            case DELIVERABLE: return new DeliverableRow((TranscriptModel.DeliverableBlock) block);
            case AGENTS: return new AgentsCard((TranscriptModel.AgentsBlock) block, handle);
            case ASK: return new AskRow((TranscriptModel.AskBlock) block);
            default: throw new IllegalStateException("未知块类型 " + block.kind);
        }
    }

    /** 只读内存里的回执缩略图：不连浏览器、不触发 Chrome 探测；按当前会话绑定的页签过滤 */
    private java.util.List<com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt> browserReceiptsForReply() {
        SessionHandle h = handle;
        if (h == null || h.loop == null || h.loop.registry() == null) return java.util.Collections.emptyList();
        com.minion.core.tools.Tool tool = h.loop.registry().get("BrowserAction");
        if (!(tool instanceof com.minion.core.tools.browser.BrowserActionTool)) return java.util.Collections.emptyList();
        com.minion.core.tools.browser.BrowserActionTool browser = (com.minion.core.tools.browser.BrowserActionTool) tool;
        com.minion.core.tools.browser.BrowserSession session = browser.existingSessionForUi();
        if (session == null) return java.util.Collections.emptyList();
        String target = browser.boundTargetId();
        java.util.List<com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt> out =
                new java.util.ArrayList<com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt>();
        for (com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt receipt : session.receiptThumbnails().recent())
            if (target.isEmpty() || receipt.targetId.isEmpty() || target.equals(receipt.targetId)) out.add(receipt);
        return out;
    }

    private void appendNode(TranscriptModel.Block block) {
        if (empty) {
            resetNodes();
            empty = false;
        }
        Region node = render(block);
        nodes.put(block, node);
        getChildren().add(wrap(node));
        if (node instanceof BlockView) ((BlockView) node).update();
        updateSupplementRowMargins();
        if (block instanceof TranscriptModel.ReplyBlock) requestTurnChanges((TranscriptModel.ReplyBlock) block);
    }

    private void updateNode(TranscriptModel.Block block) {
        Node node = nodes.get(block);
        if (node instanceof BlockView) ((BlockView) node).update();
        updateSupplementRowMargins();
        if (block instanceof TranscriptModel.ReplyBlock) requestTurnChanges((TranscriptModel.ReplyBlock) block);
    }

    private void removeNode(TranscriptModel.Block block) {
        Node node = nodes.remove(block);
        if (node != null && node.getParent() != null) getChildren().remove(node.getParent());
        updateSupplementRowMargins();
    }

    private MessageTextPane pane(String text, boolean markdown, boolean artifact) {
        MessageTextPane pane = new MessageTextPane(text, markdown, artifact);
        pane.contentArea().getStyleClass().add("log-body");
        selectables.add(pane);
        if (fileLinkHandler != null) pane.setLinkHandler(fileLinkHandler, fileLinkMenu);
        pane.contentArea().focusedProperty().addListener((obs, ov, nv) -> {
            if (!Boolean.TRUE.equals(nv)) return;
            for (MessageTextPane other : selectables) if (other != pane) other.contentArea().deselect();
        });
        return pane;
    }

    // ==================== 简单行 ====================

    /** 用户输入 / 运行中引导胶囊 / 对提问的回答。非回答类 supplement 在运行中与重放统一画成轻量「引导」胶囊条。 */
    final class UserRow extends VBox implements BlockView {
        private final TranscriptModel.UserBlock block;
        private final Label tag = new Label();
        private final Label preview = new Label();
        private final HBox header = new HBox(8);
        private final MessageTextPane body;
        private boolean compactExpanded;

        UserRow(TranscriptModel.UserBlock block) {
            this.block = block;
            getStyleClass().add("flow-user");
            tag.getStyleClass().add("flow-user-tag");
            preview.getStyleClass().add("flow-user-supplement-preview");
            preview.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            preview.setWrapText(false);
            preview.setMinWidth(0);
            HBox.setHgrow(preview, Priority.ALWAYS);
            header.getStyleClass().add("flow-user-supplement-header");
            header.setAlignment(Pos.CENTER_LEFT);
            header.getChildren().addAll(tag, preview);
            header.setOnMouseClicked(e -> {
                if (!isCompactGuidance()) return;
                compactExpanded = !compactExpanded;
                update();
            });
            body = pane(block.text == null ? "" : block.text, false, false);
            body.getStyleClass().add("flow-user-body");
            setSpacing(4);
            getChildren().addAll(header, body);
            update();
        }

        boolean isCompactGuidance() {
            return block.supplement && !block.answer && !block.control;
        }

        boolean isCompactExpanded() { return compactExpanded; }
        Label tagLabel() { return tag; }
        Label previewLabel() { return preview; }
        MessageTextPane bodyPane() { return body; }
        Node headerNode() { return header; }

        @Override public void update() {
            getStyleClass().removeAll("flow-user-control", "flow-user-answer", "flow-user-supplement");
            setStyle("");
            setPadding(Insets.EMPTY);
            body.setPadding(Insets.EMPTY);
            tag.setStyle("");
            preview.setStyle("");
            header.setCursor(javafx.scene.Cursor.DEFAULT);
            tag.setTooltip(null);
            preview.setTooltip(null);
            body.setVisible(true);
            body.setManaged(true);
            if (block.control) {
                preview.setVisible(false);
                preview.setManaged(false);
                tag.setText("系统提示");
                getStyleClass().add("flow-user-control");
            } else if (block.answer) {
                // AskUserQuestion 的回答保持与提问成对可读，不画成引导胶囊
                preview.setVisible(false);
                preview.setManaged(false);
                tag.setText("你的回答");
                getStyleClass().add("flow-user-answer");
            } else if (isCompactGuidance()) {
                getStyleClass().add("flow-user-supplement");
                setStyle("-fx-background-color: rgba(120, 140, 170, 0.10); -fx-background-radius: 6;"
                        + " -fx-border-color: rgba(120, 140, 170, 0.30); -fx-border-radius: 6;"
                        + " -fx-border-width: 1; -fx-padding: 2 8 2 8;");
                tag.setText("引导");
                tag.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-padding: 0 2 0 0;");
                preview.setText(oneLine(block.text));
                preview.setStyle("-fx-font-size: 12px;");
                preview.setVisible(true);
                preview.setManaged(true);
                body.setVisible(compactExpanded);
                body.setManaged(compactExpanded);
                if (compactExpanded) body.setPadding(new Insets(4, 0, 2, 0));
                header.setCursor(javafx.scene.Cursor.HAND);
                String tip = "运行中引导（点击展开/收起原文）";
                if (ChatView.steeringBadgeVisible(handle)) {
                    SteeringReceipt receipt = block.steeringId == null ? null : events.steeringReceipt(block.steeringId);
                    if (receipt != null) tip = "引导状态：" + receipt.displayState() + "（点击展开/收起原文）";
                } else {
                    tip = "运行中引导（已并入对话历史），点击展开/收起原文";
                }
                tag.setTooltip(new Tooltip(tip));
                preview.setTooltip(new Tooltip(tip));
            } else {
                preview.setVisible(false);
                preview.setManaged(false);
                tag.setText("你");
            }
        }

        private String oneLine(String text) {
            return text == null ? "" : text.replaceAll("\\s+", " ").trim();
        }
    }

    /** 独立的系统行：错误、警告、命令结果。不折叠 */
    final class SystemRow extends HBox implements BlockView {
        private final TranscriptModel.SystemBlock block;

        SystemRow(TranscriptModel.SystemBlock block) {
            this.block = block;
            getStyleClass().add("flow-system");
            setSpacing(8);
            setAlignment(Pos.TOP_LEFT);
            MessageTextPane body = pane(block.text, false, false);
            body.getStyleClass().add("flow-system-body");
            getChildren().addAll(new Region(), body);
        }

        @Override public void update() {
            getStyleClass().removeAll("flow-system-error", "flow-system-warning");
            if (block.error) getStyleClass().add("flow-system-error");
            else if (block.warning) getStyleClass().add("flow-system-warning");
            SVGPath icon = block.error ? IconFactory.error() : IconFactory.help();
            IconFactory.size(icon, 13);
            icon.getStyleClass().add("flow-system-icon");
            HBox.setMargin(icon, new Insets(3, 0, 0, 0));
            getChildren().set(0, icon);
        }
    }

    /** 模型的提问：始终可见，不进折叠区；回答以“你的回答”用户块紧随其后 */
    final class AskRow extends VBox implements BlockView {
        private final TranscriptModel.AskBlock block;
        private final Label header = new Label();
        private final Label state = new Label();

        AskRow(TranscriptModel.AskBlock block) {
            this.block = block;
            getStyleClass().add("flow-ask");
            header.getStyleClass().add("flow-ask-header");
            state.getStyleClass().add("flow-ask-state");
            MessageTextPane body = pane(ChatView.askQuestionOf(block.arguments), false, false);
            body.getStyleClass().add("flow-ask-body");
            setSpacing(4);
            getChildren().addAll(header, body, state);
        }

        @Override public void update() {
            header.setText(ChatView.askSummaryText(block.arguments));
            boolean answered = block.answered;
            state.setText(answered ? "已回答" : "等待你的回答");
            state.setVisible(answered);
            state.setManaged(answered);
            getStyleClass().remove("flow-ask-pending");
            if (!answered) getStyleClass().add("flow-ask-pending");
        }
    }

    /** 交付物行：连续的交付物合并成一块，每个一张卡片（路线图 T06） */
    final class DeliverableRow extends VBox implements BlockView {
        private final TranscriptModel.DeliverableBlock block;
        private int rendered;

        DeliverableRow(TranscriptModel.DeliverableBlock block) {
            this.block = block;
            getStyleClass().add("flow-deliverables");
            setSpacing(8);
        }

        @Override public void update() {
            while (rendered < block.paths.size()) {
                String path = block.paths.get(rendered++);
                Node card = deliverableCard(path);
                if (card != null) getChildren().add(card);
            }
        }
    }

    /** 交付物卡片：格式徽标、文件名、体积与结构摘要、核验盾牌、三个操作；读不到的文件退回一行文件链接 */
    private Node deliverableCard(String path) {
        final java.nio.file.Path file;
        try {
            file = java.nio.file.Paths.get(path).toAbsolutePath().normalize();
        } catch (RuntimeException invalid) {
            return pane(path, false, false);
        }
        List<com.minion.core.agent.TaskState.Evidence> evidence = new ArrayList<com.minion.core.agent.TaskState.Evidence>();
        long updatedAt = 0;
        if (handle != null && handle.session != null && handle.session.taskState != null) {
            synchronized (handle.session.taskState) { evidence.addAll(handle.session.taskState.evidence); }
            com.minion.core.agent.GeneratedArtifact artifact =
                    com.minion.gui.artifact.ArtifactSelection.find(handle.session, path);
            if (artifact != null) updatedAt = artifact.updatedAt;
        }
        final DeliverableMeta.Info info = DeliverableMeta.quick(file, evidence, updatedAt);
        if (info == null) {
            // 文件已经不在了（或读不到）：保留一行可点击的链接，别让交付凭空消失
            String label = String.valueOf(file.getFileName()).replace("[", "\\[").replace("]", "\\]");
            MessageTextPane link = pane("[" + label + "](" + file.toUri().toASCIIString() + ")", true, true);
            link.getStyleClass().add("flow-deliverable-link");
            return link;
        }
        return new DeliverableCard(info);
    }

    final class DeliverableCard extends HBox {
        private final DeliverableMeta.Info info;
        private final Label meta;

        DeliverableCard(DeliverableMeta.Info info) {
            this.info = info;
            getStyleClass().add("flow-deliverable");
            Label badge = new Label(info.label);
            badge.getStyleClass().addAll("flow-badge", "flow-badge-" + info.styleClass);
            badge.setMinWidth(Region.USE_PREF_SIZE);
            Label name = new Label(info.name);
            name.getStyleClass().add("flow-deliverable-name");
            name.setMinWidth(0);
            name.setTooltip(new Tooltip(info.path));
            meta = new Label(info.detail());
            meta.getStyleClass().add("flow-deliverable-meta");
            meta.setMinWidth(0);
            VBox text = new VBox(3, name, meta);
            HBox.setHgrow(text, Priority.ALWAYS);
            setSpacing(10);
            setAlignment(Pos.CENTER_LEFT);
            getChildren().addAll(badge, text);
            if (info.verified) {
                SVGPath shield = IconFactory.success();
                IconFactory.size(shield, 14);
                shield.getStyleClass().add("flow-deliverable-shield");
                Tooltip.install(shield, new Tooltip("当前版本已通过 ArtifactVerification：文件稳定、结构与断言核验通过。\n"
                        + "这只说明分层验证通过，不等于业务内容正确。"));
                getChildren().add(shield);
            }
            getChildren().addAll(action("右侧预览", "在右侧工作区预览", previewAction),
                    action("外部打开", "用系统默认程序打开", openAction),
                    action("定位文件夹", "在资源管理器里定位到文件", revealAction));
            // 结构摘要要读文件内容：放到后台算，算完回填
            DeliverableMeta.describeAsync(new java.io.File(info.path).toPath(), structure ->
                    Platform.runLater(() -> meta.setText(new DeliverableMeta.Info(info.path, info.name, info.label,
                            info.styleClass, info.size, structure, info.verified).detail())));
        }

        private Button action(String text, String tip, Consumer<String> handler) {
            Button button = new Button(text);
            button.getStyleClass().add("flow-ghost-button");
            button.setTooltip(new Tooltip(tip));
            button.setFocusTraversable(false);
            button.setOnAction(e -> {
                if (handler != null) handler.accept(info.path);
            });
            return button;
        }
    }

    static List<Node> rows(FlowChatView view) {
        List<Node> out = new ArrayList<Node>();
        for (Node child : view.getChildren()) {
            if (child.getStyleClass().contains("flow-row")) out.add(child);
        }
        return out;
    }
}
