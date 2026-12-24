package com.minion.gui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActivity;
import com.minion.core.tools.browser.BrowserActivityFeed;
import com.minion.core.tools.browser.BrowserAudit;
import com.minion.core.tools.browser.BrowserHudModel;
import com.minion.core.tools.browser.BrowserInput;
import com.minion.core.tools.browser.BrowserMirror;
import com.minion.core.tools.browser.BrowserPick;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.gui.cursor.AgentCursorOverlay;
import com.minion.gui.cursor.BrowserCursorBridge;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.Text;
import javafx.scene.text.TextAlignment;
import javafx.util.Duration;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 右侧工作区的「浏览器」页（内网浏览器方案 BR13 / P2-1）：当前会话绑定的那个页签的实时画面，加一排按钮，底部是最近的操作记录。
 *
 * <p>只在面板看得见的时候才连 Chrome（{@link #panelShown()} / {@link #panelHidden()}），看不见就断；面板自己不启动 Chrome。
 * 按钮都走会话原来的方法——站点策略、这个页签原来的暂停 / 不确定照旧把关，面板不替用户绕过任何一道闸；这些方法要拿会话的锁，
 * 所以一律在后台线程上调（界面上不能等一个正在跑的浏览器工具），结果经 {@code Platform.runLater} 回来。
 * 「接管」/「继续」是用户亲手点的：接管 = 暂停模型的自动操作（整个浏览器范围，直到用户点继续），继续 = 用户确认（不要模型猜 token）。
 *
 * <p>线程：帧解码一条线程（不等任何锁，模型跑长动作时画面照样走）；面板发起的会话调用一条线程（按钮、页签清单、状态轮询，串行）。
 * 跨线程只碰 volatile 字段和并发表；界面的读写一律在界面线程上。
 */
final class BrowserDockPane extends BorderPane implements AutoCloseable {

    /** 怎么建镜像（测试替换）；maxFps = 每秒最多交几帧给界面（browser.screencast.fps） */
    interface Mirrors { BrowserMirror create(BrowserMirror.Source source, BrowserMirror.Listener listener, int maxFps); }

    /** 用户的一次输入怎么交给镜像（测试换成记录型的：镜像是 final 的，替换不了） */
    interface InputSink { boolean send(BrowserMirror mirror, JsonObject input); }
    /** 只在界面线程上读写 */
    InputSink inputSink = BrowserMirror::input;
    /** 「指选」怎么向镜像发只读查询（测试替换；默认走镜像的 DOM 只读接口） */
    interface PickSink { boolean pick(BrowserMirror mirror, double cssX, double cssY); }
    PickSink pickSink = BrowserMirror::pick;

    /** 页签下拉里的一项 */
    static final class TabItem {
        final String targetId, title, url;
        TabItem(String targetId, String title, String url) { this.targetId = targetId; this.title = title; this.url = url; }
        @Override public String toString() { return (title.isEmpty() ? "(无标题)" : title) + " — " + url; }
    }

    /** 按钮的结果在状态行上至少停这么久（不被轮询到的「等待用户」顶掉：报错要来得及看） */
    static final long FEEDBACK_MS = 8000;
    /** 多久看一眼这个会话是不是在等人（登录 / 接管），顺带刷一遍操作记录 */
    static final long POLL_SECONDS = 3;
    /** 底部操作记录显示最后几条（审计里记的本来就是脱敏摘要） */
    static final int LOG_LINES = 20;
    static final String NO_LOG = "（还没有操作记录：模型用过浏览器工具之后，这里显示最近的动作摘要）";
    static final String TAKING_OVER = "你正在接管：模型的浏览器动作已暂停，做完点「继续」";
    /** 光标桥已收到动作、但镜像帧/有效映射迟迟没就绪时的低干扰状态行提示（拿到有效帧后立即恢复普通状态文字） */
    static final String CURSOR_WAITING_FRAME_TEXT = "虚拟指针等待浏览器画面帧（Chrome 可能被遮挡/最小化或未开启调试截图）";
    static final long CURSOR_FRAME_DIAG_DELAY_MS = 2000L;

    private final Supplier<BrowserManager> managers;
    private final Supplier<Workspace> workspaces;
    private final Supplier<Integer> maxFps;
    private final Mirrors mirrors;
    /** 只做帧解码：不等任何锁 */
    private final ExecutorService decoder;
    /** 面板发起的会话调用（按钮、页签清单、状态轮询）：都要拿会话的锁，串行排在这一条上 */
    private final ScheduledExecutorService calls;
    private volatile ScheduledFuture<?> poller;
    private final Label status = new Label("未连接");
    private final Label placeholder = new Label();
    private final ImageView view = new ImageView();
    private final ComboBox<TabItem> tabs = new ComboBox<TabItem>();
    private final TextField address = new TextField();
    private final TextArea log = new TextArea();
    /** 只在画面收不到、而且要用户处理时才出现（浏览器窗口最小化了 / 被挡住了）：点了把浏览器窗口还原 / 提到前面。平时不占位置 */
    private final Button showWindow = new Button("显示窗口");
    private volatile String sessionId;
    /** 仅用于画面显示的页签覆盖（用户下拉选择 / 子 Agent 正在驱动的页签）；绝不改模型工具的 tabHandle 绑定 */
    private volatile String displayTargetId;
    private volatile boolean shown, closed;
    /** 画面里按下过、还没松开（只在界面线程上用）：拖到画面外面才松开时，「松开」照样要送到页面 */
    private boolean pressSent;
    /** 下拉框的选中项是程序改的（跟着镜像走），不是用户挑的——界面上不要再当成「切页签」 */
    private boolean programming;
    private volatile BrowserMirror mirror;
    /** 最新的一帧（只留最新一张：解码跟不上就丢旧的，不排队） */
    private volatile Frame pendingFrame;
    private double frameCssWidth, frameCssHeight;
    private final java.util.Set<String> injectedKeys = new java.util.HashSet<String>();
    private static final class Frame {
        final byte[] jpeg;
        final int cssWidth, cssHeight;
        final BrowserMirror mirror;
        Frame(byte[] jpeg, int cssWidth, int cssHeight, BrowserMirror mirror) { this.jpeg = jpeg; this.cssWidth = cssWidth; this.cssHeight = cssHeight; this.mirror = mirror; }
    }
    private final AtomicBoolean decoding = new AtomicBoolean();
    /** 状态行的三个来源：镜像的连接状态（镜像线程写）、轮询到的「等待用户」（后台线程写）、按钮的结果（只在界面线程上读写） */
    private volatile String mirrorStatus = "未连接";
    private volatile String waitingText;
    private String feedback;
    private long feedbackUntil;

    // ==================== M4-A：实时 HUD / 抽屉 / 指选（只在界面线程上读写） ====================
    private final Canvas hud = new Canvas();
    private final BrowserHudModel hudModel = new BrowserHudModel();
    private Timeline hudTicker;
    private BrowserSession activitySession;
    private volatile String currentTargetId = "";
    private final BrowserSession.ActivityListener activityListener = new BrowserSession.ActivityListener() {
        @Override public void activity(final BrowserActivity event) {
            if (!shown || closed || event == null) return;
            BrowserMirror activeMirror = mirror;
            if (activeMirror != null) activeMirror.onAgentActivity(System.currentTimeMillis());
            Platform.runLater(new Runnable() {
                @Override public void run() {
                    if (!shown || closed) return;
                    String active = currentTargetId;
                    if (!active.isEmpty() && !event.targetId.isEmpty() && !active.equals(event.targetId)) return;
                    hudModel.show(event, System.nanoTime());
                    startHudTicker();
                    drawHud();
                }
            });
        }
    };
    private final ToggleButton pickToggle = new ToggleButton("指选");
    private final HBox pickBar = new HBox(8);
    private final Label pickLabel = new Label();
    private final Button quoteButton = new Button("引用到对话");
    private BrowserPick picked;
    private Consumer<String> quoteSink;
    private javafx.scene.Scene pickScene;
    private final javafx.event.EventHandler<KeyEvent> pickEsc = new javafx.event.EventHandler<KeyEvent>() {
        @Override public void handle(KeyEvent event) {
            if (pickToggle.isSelected() && event.getCode() == KeyCode.ESCAPE) {
                exitPickMode();
                event.consume();
            }
        }
    };
    private final ListView<BrowserActivityFeed.Entry> drawerList = new ListView<BrowserActivityFeed.Entry>();
    private final javafx.collections.ObservableList<BrowserActivityFeed.Entry> drawerItems =
            FXCollections.observableArrayList();
    private final TabPane bottomTabs = new TabPane();
    BrowserFolderOpener.Launcher folderLauncher = BrowserFolderOpener.SYSTEM;
    /** 可视化光标：overlay 叠在 stage 子节点列表最后，转发与代次 / 映射逻辑都在 bridge 里 */
    private AgentCursorOverlay agentCursor;
    private BrowserCursorBridge cursorBridge;
    private Runnable autoShowBrowserAction;
    private PauseTransition cursorFrameDiagPause;
    private long cursorFirstUnframedActionAtMs;
    private boolean cursorWaitingFrame;

    BrowserDockPane(Supplier<BrowserManager> managers, Supplier<Workspace> workspaces, Supplier<Integer> maxFps) {
        this(managers, workspaces, maxFps, (s, l, f) -> { BrowserMirror m = new BrowserMirror(s, l, f);
                m.setAdaptiveSuppliers(() -> { com.minion.core.config.Config c = MinionApp.config(); return c == null || c.browserMirrorAdaptiveFps(); },
                        () -> { com.minion.core.config.Config c = MinionApp.config(); return c == null ? 15 : c.browserMirrorAdaptiveTargetFps(); },
                        () -> { com.minion.core.config.Config c = MinionApp.config(); return c == null ? 3000L : c.browserMirrorAdaptiveHoldMs(); });
                m.setChromeVersionSupplier(() -> { BrowserManager manager = managers.get(); return manager == null ? null : manager.mirrorVersion(); });
                return m; });
    }

    BrowserDockPane(Supplier<BrowserManager> managers, Supplier<Workspace> workspaces, Supplier<Integer> maxFps, Mirrors mirrors) {
        this.managers = managers == null ? () -> null : managers;
        this.workspaces = workspaces == null ? () -> null : workspaces;
        this.maxFps = maxFps == null ? () -> 0 : maxFps;
        this.mirrors = mirrors;
        this.decoder = Executors.newSingleThreadExecutor(runnable -> daemon(runnable, "minion-browser-decode"));
        this.calls = Executors.newSingleThreadScheduledExecutor(runnable -> daemon(runnable, "minion-browser-panel"));
        getStyleClass().add("workspace-browser");
        status.getStyleClass().add("artifact-meta");
        status.setMaxWidth(Double.MAX_VALUE);
        placeholder.setText("还没有画面。\n浏览器插件启用后，模型第一次用浏览器工具时 Chrome 会自动启动；\n也可以在 设置 → 插件与工具 → 浏览器操作 里点「启动浏览器」。");
        placeholder.setWrapText(true);
        placeholder.setTextAlignment(TextAlignment.CENTER);
        view.setPreserveRatio(true);
        view.setSmooth(true);
        view.setFocusTraversable(true);
        installInput();
        StackPane stage = new StackPane(placeholder, view);
        stage.setPadding(new Insets(8));
        view.fitWidthProperty().bind(stage.widthProperty().subtract(16));
        view.fitHeightProperty().bind(stage.heightProperty().subtract(16));
        // 实时 HUD：透明、完全穿透鼠标的 Canvas 叠在画面最上层（M4-A）；尺寸跟 stage 一致，不参与布局
        hud.setMouseTransparent(true);
        hud.setManaged(false);
        hud.setLayoutX(0);
        hud.setLayoutY(0);
        stage.getChildren().add(hud);
        stage.widthProperty().addListener((observable, old, now) -> {
            hud.setWidth(Math.max(0, now.doubleValue()));
            drawHud();
        });
        stage.heightProperty().addListener((observable, old, now) -> {
            hud.setHeight(Math.max(0, now.doubleValue()));
            drawHud();
        });
        view.imageProperty().addListener((observable, old, now) -> drawHud());
        sceneProperty().addListener((observable, oldScene, newScene) -> {
            if (pickScene != null && pickScene != newScene) {
                pickScene.removeEventFilter(KeyEvent.KEY_PRESSED, pickEsc);
                pickScene = null;
            }
            if (newScene != null && pickToggle.isSelected()) installPickEscFilter();
        });
        agentCursor = new AgentCursorOverlay();
        stage.getChildren().add(agentCursor.view());   // 子列表最后 = 面板内部最顶层；mouseTransparent 不挡用户鼠标
        agentCursor.view().setVisible(false);
        cursorBridge = new BrowserCursorBridge(agentCursor, this::existingBrowserSession, this::cursorSwitchOn,
                this::runAutoShowBrowser, this::currentCursorMapping, Platform::runLater);
        cursorFrameDiagPause = new PauseTransition(Duration.millis(CURSOR_FRAME_DIAG_DELAY_MS));
        cursorFrameDiagPause.setOnFinished(e -> checkCursorFrameDiag());
        cursorBridge.setActionObservedHook(this::onCursorActionObserved);
        view.fitWidthProperty().addListener((o, a, b) -> cursorBridge.triggerSyncMapping());
        view.fitHeightProperty().addListener((o, a, b) -> cursorBridge.triggerSyncMapping());
        view.boundsInLocalProperty().addListener((o, a, b) -> cursorBridge.triggerSyncMapping());
        view.imageProperty().addListener((o, a, b) -> cursorBridge.triggerSyncMapping());
        view.imageProperty().addListener((o, a, b) -> checkCursorFrameDiag());
        setCenter(stage);

        tabs.setPrefWidth(260);
        tabs.setPromptText("页签");
        tabs.setOnAction(e -> {
            if (!shown || programming) return;
            chooseTabForDisplay(tabs.getValue());
        });
        // 工具条分三行：连接状态 + 页签下拉；地址 + 打开；其余按钮（窄的时候自动换行）
        HBox.setHgrow(status, Priority.ALWAYS);
        Button listTabs = new Button("页签");
        listTabs.setOnAction(e -> reloadTabs());
        HBox head = new HBox(8, status, listTabs, tabs);
        address.setPromptText("地址（在工作区里打开）");
        HBox.setHgrow(address, Priority.ALWAYS);
        Button open = new Button("打开");
        open.setOnAction(e -> openAddress());
        HBox where = new HBox(8, address, open);
        Button back = new Button("后退");
        back.setOnAction(e -> runInSession("后退", true, BrowserSession::back));
        Button forward = new Button("前进");
        forward.setOnAction(e -> runInSession("前进", true, BrowserSession::forward));
        Button reload = new Button("刷新");
        reload.setOnAction(e -> runInSession("刷新", true, BrowserSession::refresh));
        Button takeOver = new Button("接管");
        takeOver.setTooltip(new Tooltip("暂停智能体并接管浏览器（停止虚拟指针显示）"));
        takeOver.setOnAction(e -> takeover(true));
        Button resume = new Button("继续");
        resume.setOnAction(e -> takeover(false));
        Button shot = new Button("截图");
        shot.setOnAction(e -> screenshot());
        pickToggle.setTooltip(new Tooltip("开启后点击画面里的网页元素，只读地取角色 / 文本 / 选择器并框选；不触发页面动作，Esc 退出"));
        pickToggle.selectedProperty().addListener((observable, old, selected) -> {
            if (selected) {
                picked = null;
                pickBar.setVisible(false);
                pickBar.setManaged(false);
                installPickEscFilter();
                say("指选：点画面里的元素（只读，不触发页面动作；Esc 退出）");
            } else {
                picked = null;
                pickBar.setVisible(false);
                pickBar.setManaged(false);
                removePickEscFilter();
                drawHud();
            }
        });
        pickLabel.setWrapText(true);
        pickLabel.setMaxWidth(460);
        quoteButton.setDisable(true);
        quoteButton.setOnAction(e -> {
            if (picked == null) return;
            String reference = picked.reference();
            Consumer<String> sink = quoteSink;
            if (sink != null) {
                sink.accept(reference);
                say("已把元素引用插入输入框：" + reference);
            } else {
                say("没有接上对话输入框；元素引用：" + reference);
            }
        });
        HBox.setHgrow(pickLabel, Priority.ALWAYS);
        pickBar.getChildren().addAll(pickLabel, quoteButton);
        pickBar.setPadding(new Insets(0, 0, 0, 2));
        pickBar.setVisible(false);
        pickBar.setManaged(false);
        showWindow.setVisible(false);
        showWindow.setManaged(false);
        showWindow.setOnAction(e -> {
            // 这个窗口如果是 minion 放到自己后面的，先让看守收手（不然看守期里它马上又把窗口压回去），再让镜像去显示——
            // 两步按先后放在同一条后台线程上：那是要等 Chrome 回话的系统调用，不能放在界面线程上
            final BrowserMirror current = mirror;
            Thread reveal = new Thread(() -> {
                revealPlacedWindow();
                if (current != null) current.showWindow();   // 结果由镜像报回状态行
            }, "minion-browser-reveal");
            reveal.setDaemon(true);
            reveal.start();
        });
        FlowPane buttons = new FlowPane(6, 4, back, forward, reload, takeOver, resume, shot, showWindow, pickToggle);
        VBox bar = new VBox(6, head, where, buttons, pickBar);
        bar.setPadding(new Insets(6));
        setTop(bar);

        // 底部：双 Tab——操作流水（既有审计尾日志）+ 弹窗与文件（内存摘要，最多 50 条，来源 / 内容 / 应答结果脱敏）
        log.setEditable(false);
        log.setWrapText(false);
        log.setPrefHeight(96);
        log.setPromptText(NO_LOG);
        log.setStyle("-fx-font-family: monospace; -fx-font-size: 11;");
        Tab logTab = new Tab("操作流水", log);
        logTab.setClosable(false);
        drawerList.setItems(drawerItems);
        drawerList.setPrefHeight(108);
        drawerList.setPlaceholder(new Label("（还没有弹窗或文件活动：下载完成或页面弹窗后这里显示最多 50 条）"));
        drawerList.setCellFactory(list -> new ListCell<BrowserActivityFeed.Entry>() {
            private final Label text = new Label();
            private final Button openFolder = new Button("打开所在目录");
            private final VBox box = new VBox(4, text, openFolder);
            {
                text.setWrapText(true);
                text.setMaxWidth(520);
                openFolder.setStyle("-fx-font-size: 11;");
                box.setPadding(new Insets(4, 2, 4, 2));
                openFolder.setOnAction(e -> {
                    BrowserActivityFeed.Entry item = getItem();
                    if (item != null && item.canOpenFolder()) openDownloadFolder(item.path);
                });
            }
            @Override protected void updateItem(BrowserActivityFeed.Entry item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) { setGraphic(null); setText(null); return; }
                text.setText(item.displayText());
                openFolder.setVisible(item.canOpenFolder());
                openFolder.setManaged(item.canOpenFolder());
                setGraphic(box);
            }
        });
        Tab filesTab = new Tab("弹窗与文件（最多 50 条）", drawerList);
        filesTab.setClosable(false);
        bottomTabs.getTabs().addAll(logTab, filesTab);
        bottomTabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        bottomTabs.setPrefHeight(150);
        setBottom(bottomTabs);
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    /** 当前会话换了（null = 没有活动会话）：镜像跟着换目标，状态和页签清单重读 */
    void setSession(String sessionId) {
        String nextId = sessionId == null || sessionId.trim().isEmpty() ? null : sessionId;
        boolean changed = !java.util.Objects.equals(this.sessionId, nextId);
        this.sessionId = nextId;
        if (changed) displayTargetId = null;
        if (pickToggle.isSelected()) exitPickMode();
        BrowserMirror current = mirror;
        if (current != null) current.poke();
        if (shown) { reloadTabs(); pollNow(); }
        if (cursorBridge != null) {
            if (changed) cursorBridge.onSessionIdChanged();
            else cursorBridge.triggerRefresh();
        }
        if (this.sessionId == null) say("没有活动会话");
    }

    /** 自动展开到某个正在驱动浏览器的页签：sessionId 仍用于工具/状态，画面直接附着 preferredTargetId（不动模型句柄） */
    void setSessionForDisplay(String sessionId, String preferredTargetId) {
        setSession(sessionId);
        displayTargetId = preferredTargetId == null || preferredTargetId.trim().isEmpty() ? null : preferredTargetId.trim();
        BrowserMirror current = mirror;
        if (current != null) current.poke();
    }

    String displayTargetId() { return displayTargetId; }

    /**
     * 用户在下拉框里挑了一个页签（界面线程）：有句柄时照旧绑句柄；没有句柄（或绑定抛异常）时直接设显示用覆盖，
     * 不碰模型工具句柄，并确保镜像在跑且立刻按新 targetId 重连。
     */
    void chooseTabForDisplay(TabItem picked) {
        if (picked == null || picked.targetId == null || picked.targetId.trim().isEmpty()) {
            if (picked != null) say("这个页签没有有效的 targetId，切不了画面");
            return;
        }
        BrowserManager manager = managers.get();
        BrowserTabHandle handle = manager == null || sessionId == null ? null : manager.tabHandle(sessionId);
        String title = picked.title == null || picked.title.trim().isEmpty() ? picked.url : picked.title;
        if (handle != null) {
            try {
                handle.bind(picked.targetId);
                displayTargetId = picked.targetId;
                ensureMirrorOnTarget();
                say("已切到页签：" + title);
                return;
            } catch (RuntimeException bindFailed) {
                // 句柄绑定失败也退到纯显示切换，不把用户卡在空画面
            }
        }
        displayTargetId = picked.targetId;
        ensureMirrorOnTarget();
        say("已切到页签：" + title + "（仅查看画面；模型工具绑定不变）");
    }

    private void ensureMirrorOnTarget() {
        if (closed || !shown) return;
        startMirror();   // startMirror 对已在跑的镜像只 poke；停了或没建则启动。targetId 变了 BrowserMirror 会换连接重附着
    }

    /** 界面线程：地址栏「打开」。无模型句柄但有显示目标时，用一次性临时句柄只在那一个页签上导航（不动模型句柄、不改会话默认当前页） */
    private void openAddress() {
        final String url = address.getText();
        BrowserManager manager = managers.get();
        BrowserTabHandle handle = manager == null || sessionId == null ? null : manager.tabHandle(sessionId);
        if (handle != null) { runInSession("打开", false, s -> s.open(url)); return; }
        final String target = displayTargetId;
        calls.execute(() -> {
            try {
                BrowserManager m = managers.get();
                BrowserSession session = m == null ? null : m.session();
                if (session == null) { say("打开：浏览器插件没有配置"); return; }
                String out;
                if (target != null && !target.trim().isEmpty()) {
                    final BrowserTabHandle displayOnly = new BrowserTabHandle();
                    displayOnly.bind(target);
                    out = session.asUser(() -> session.withHandle(displayOnly, () -> session.open(url)));
                    displayTargetId = displayOnly.targetId().isEmpty() ? target : displayOnly.targetId();
                } else {
                    out = session.asUser(() -> session.open(url));
                    String cur = session.currentTabId();
                    if (cur != null && !cur.isEmpty()) displayTargetId = cur;
                }
                Platform.runLater(this::ensureMirrorOnTarget);
                say("打开：" + firstLine(out));
            } catch (IOException | RuntimeException problem) { say("打开没有做成：" + problem.getMessage()); }
        });
    }

    /** 面板这一页被选中、而且右侧工作区是展开的：开始镜像、开始轮询 */
    void panelShown() {
        if (closed) return;
        shown = true;
        startMirror();
        reloadTabs();
        startPolling();
        attachActivity();
        if (cursorBridge != null) { cursorBridge.triggerRefresh(); cursorBridge.triggerSyncMapping(); }
    }

    /** 面板看不见了（切到别的页 / 右侧工作区收起 / 窗口最小化）：断开，不占着 Chrome */
    void panelHidden() {
        shown = false;
        cursorWaitingFrame = false;
        cursorFirstUnframedActionAtMs = 0L;
        if (cursorFrameDiagPause != null) cursorFrameDiagPause.stop();
        exitPickMode();
        detachActivity();
        stopHud();
        BrowserMirror current = mirror;
        if (current != null) current.stop();
        view.setImage(null);
        drawHud();
        stopPolling();
        if (cursorBridge != null) cursorBridge.onPanelHidden();
    }

    boolean shown() { return shown; }

    /** 面板此刻有没有一条镜像在跑（测试 / 诊断） */
    boolean mirroring() {
        BrowserMirror current = mirror;
        return current != null && current.running();
    }

    @Override public void close() {
        closed = true;
        shown = false;
        exitPickMode();
        detachActivity();
        stopHud();
        stopPolling();
        if (cursorBridge != null) cursorBridge.close();
        BrowserMirror current = mirror;
        if (current != null) current.close();
        if (pickScene != null) { pickScene.removeEventFilter(KeyEvent.KEY_PRESSED, pickEsc); pickScene = null; }
        decoder.shutdownNow();
        calls.shutdownNow();
    }

    // ==================== 工作区可视化光标挂接（只读纯内存会话，不动窗口层级 / 焦点） ====================

    private BrowserSession existingBrowserSession() {
        BrowserManager m = managers.get();
        return m == null ? null : m.existingSession();   // 纯内存：绝不调会启动 Chrome 的 session()
    }

    private boolean cursorSwitchOn() {
        BrowserManager m = managers.get();
        return m != null && m.config().agentCursorEnabled;
    }

    void setAutoShowBrowserAction(Runnable action) { this.autoShowBrowserAction = action; }

    private void runAutoShowBrowser() {
        Runnable action = autoShowBrowserAction;
        if (action != null) action.run();
    }

    /** 取与 point()/BrowserInput.map 同一套 ImageView 尺寸、留白与 CSS 视口宽高，算成 overlay 本地映射参数 */
    private BrowserCursorBridge.ViewportMapping currentCursorMapping() {
        javafx.scene.image.Image image = view.getImage();
        double viewW = view.getBoundsInLocal().getWidth(), viewH = view.getBoundsInLocal().getHeight();
        if (viewW <= 0) viewW = view.getFitWidth();
        if (viewH <= 0) viewH = view.getFitHeight();
        double originX = view.getLayoutX(), originY = view.getLayoutY();
        if (agentCursor != null && agentCursor.view().getScene() != null
                && view.getScene() == agentCursor.view().getScene()) {
            javafx.geometry.Bounds inOverlay = agentCursor.view().sceneToLocal(view.localToScene(view.getBoundsInLocal()));
            originX = inOverlay.getMinX();
            originY = inOverlay.getMinY();
        }
        return BrowserCursorBridge.ViewportMapping.of(viewW, viewH, originX, originY,
                image == null ? 0 : image.getWidth(), image == null ? 0 : image.getHeight(),
                frameCssWidth, frameCssHeight);
    }

    void browserShownManually() { if (cursorBridge != null) cursorBridge.onManualOpen(); }
    AgentCursorOverlay agentCursorOverlay() { return agentCursor; }
    BrowserCursorBridge cursorBridge() { return cursorBridge; }
    BrowserCursorBridge.ViewportMapping currentMappingForTest() { return currentCursorMapping(); }

    // ==================== 镜像 ====================

    private void startMirror() {
        BrowserMirror current = mirror;
        if (current != null && current.running()) { current.poke(); return; }
        BrowserMirror fresh = mirrors.create(source(), listener(), maxFps.get());
        mirror = fresh;
        fresh.start();
    }

    private BrowserMirror.Source source() {
        return new BrowserMirror.Source() {
            @Override public String browserEndpoint() { BrowserManager m = managers.get(); return m == null ? null : m.browserEndpointIfRunning(); }
            @Override public String targetId() { String t = resolveMirrorTarget(); return t == null ? "" : t; }
            @Override public boolean screencastEnabled() { BrowserManager m = managers.get(); return m == null || m.config().screencast; }
        };
    }

    /** 镜像线程：先显示覆盖，再原句柄/会话解析；解析不出或目标已不在 Chrome 页签列表里时兜底第一个有效页签（列表为空返回 null） */
    String resolveMirrorTarget() {
        BrowserManager m = managers.get();
        if (m == null) return null;
        String override = displayTargetId;
        String preferred = override != null && !override.trim().isEmpty() ? override.trim() : m.mirrorTargetId(sessionId);
        List<String[]> summaries = null;
        try {
            BrowserSession s = m.existingSession();
            if (s != null) summaries = s.tabSummaries();
        } catch (IOException | RuntimeException listingFailed) { summaries = null; }
        return pickMirrorTarget(preferred, summaries);
    }

    static String pickMirrorTarget(String preferred, List<String[]> summaries) {
        String want = preferred == null ? "" : preferred.trim();
        if (!want.isEmpty()) {
            if (summaries == null) return want;
            for (String[] row : summaries)
                if (row != null && row.length > 0 && want.equals(row[0] == null ? null : row[0].trim())) return want;
        }
        if (summaries != null) {
            for (String[] row : summaries)
                if (row != null && row.length > 0 && row[0] != null && !row[0].trim().isEmpty()) return row[0].trim();
        }
        return null;
    }

    private BrowserMirror.Listener listener() {
        return new BrowserMirror.Listener() {
            @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) {
                pendingFrame = new Frame(jpeg, viewportWidth, viewportHeight, mirror);
                if (decoding.compareAndSet(false, true)) decoder.execute(BrowserDockPane.this::decode);
            }
            @Override public void status(String text, boolean connected) {
                // 连上时带上 Chrome 自己报的版本（「Chrome 109 · 已连接」）。版本号在这里（镜像线程上）取：不在界面线程上碰管理器
                BrowserManager m = managers.get();
                String version = m != null ? m.mirrorVersion() : null;
                mirrorStatus = connected && version != null && !version.trim().isEmpty() ? "Chrome " + version.trim() + " · " + text : text;
                Platform.runLater(BrowserDockPane.this::render);
            }
            @Override public void target(String targetId) {
                Platform.runLater(() -> {
                    if (closed) return;
                    String next = targetId == null ? "" : targetId;
                    if (!next.equals(currentTargetId)) {
                        currentTargetId = next;
                        picked = null;
                        pickBar.setVisible(false);
                        pickBar.setManaged(false);
                        drawHud();
                    }
                    selectTab(targetId);
                });
            }
            @Override public void picked(final BrowserPick pick, final String error) {
                Platform.runLater(() -> {
                    if (closed || !pickToggle.isSelected()) return;
                    applyPick(pick, error);
                });
            }
            @Override public void stalled(BrowserMirror.Stall stall) {
                // 画面收不到、要用户处理（窗口最小化 / 被挡住）时才出「显示窗口」；画面回来了就收起来。
                // 被挡住就不出画面、而这个 Chrome 是 minion 放到自己后面的（旧版 Chrome 上防遮挡参数不起作用）：先把它放回前面——
                // 只放得了一次，放完按钮照样留着，画面回来了它自己收起；放不动就只剩按钮
                final boolean covered = stall == BrowserMirror.Stall.HIDDEN && revealPlacedWindow();
                Platform.runLater(() -> {
                    if (closed) return;
                    if (covered) say("这台 Chrome 被挡住就不出画面，已把浏览器窗口放回前面");
                    boolean needed = stall != BrowserMirror.Stall.NONE;
                    showWindow.setVisible(needed);
                    showWindow.setManaged(needed);
                });
            }
        };
    }

    /** 把 minion 放到自己后面的那个 Chrome 窗口放回前面（管理器只做得到一次）。有没有动到窗口 */
    private boolean revealPlacedWindow() {
        BrowserManager m = managers.get();
        return m != null && m.revealPlacedWindow();
    }

    /** 后台线程：把最新的一帧解成图片交给界面线程。解不开的那一帧丢掉，不影响后面的 */
    private void decode() {
        try {
            Frame frame;
            while ((frame = pendingFrame) != null) {
                pendingFrame = null;
                try {
                    final Frame shownFrame = frame;
                    final BufferedImage image = ImageIO.read(new ByteArrayInputStream(frame.jpeg));
                    if (image != null) Platform.runLater(() -> {
                        if (!shown || closed) return;
                        frameCssWidth = shownFrame.cssWidth > 0 ? shownFrame.cssWidth : image.getWidth();
                        frameCssHeight = shownFrame.cssHeight > 0 ? shownFrame.cssHeight : image.getHeight();
                        view.setImage(javafx.embed.swing.SwingFXUtils.toFXImage(image, null));
                        if (shownFrame.mirror != null) shownFrame.mirror.diagnostics().recordUiDisplayed(System.currentTimeMillis());
                    });
                } catch (IOException | RuntimeException brokenFrame) { /* 丢掉这一帧 */ }
            }
        } finally {
            decoding.set(false);
            if (pendingFrame != null && decoding.compareAndSet(false, true)) decoder.execute(this::decode);
        }
    }

    // ==================== 画面内直接输入（用户动作，不是模型动作） ====================

    private void installInput() {
        javafx.beans.value.ChangeListener<Number> resized = (observable, old, current) -> {
            BrowserMirror active = mirror; if (active != null) active.discardPendingInputs();
        };
        view.fitWidthProperty().addListener(resized); view.fitHeightProperty().addListener(resized);
        view.addEventHandler(javafx.scene.input.MouseEvent.ANY, event -> {
            if (!shown || closed) return;
            if (pickToggle.isSelected()) {
                if (event.getEventType() == MouseEvent.MOUSE_PRESSED) {
                    view.requestFocus();
                    pressSent = false;
                } else if (event.getEventType() == MouseEvent.MOUSE_RELEASED) {
                    pickAt(event.getX(), event.getY());
                }
                event.consume();
                return;
            }
            boolean released = event.getEventType() == javafx.scene.input.MouseEvent.MOUSE_RELEASED;
            JsonObject input = mouse(event);
            // 在画面里按下、拖到画面外（或留白里）才松开：JavaFX 把「松开」还是交给这块画面，但位置已经在画面外——
            // 这一下不能丢（丢了页面就一直当它按着），按画面边缘送出去。画面外直接按下又松开的没按下过，不送
            if (input == null && released && pressSent) input = mouseAtEdge(event);
            if (input != null) {
                if (event.getEventType() == javafx.scene.input.MouseEvent.MOUSE_PRESSED) { view.requestFocus(); pressSent = true; }
                if (released) pressSent = false;
                sendInput(input); event.consume();
            }
        });
        view.addEventHandler(javafx.scene.input.ScrollEvent.SCROLL, event -> {
            if (pickToggle.isSelected()) { event.consume(); return; }
            double[] point = point(event.getX(), event.getY());
            if (point == null) return;
            JsonObject input = base("mouseWheel", event.isAltDown(), event.isControlDown(), event.isMetaDown(), event.isShiftDown());
            input.addProperty("x", point[0]); input.addProperty("y", point[1]);
            input.addProperty("deltaX", -event.getDeltaX()); input.addProperty("deltaY", -event.getDeltaY());
            sendInput(input); event.consume();
        });
        view.addEventHandler(javafx.scene.input.KeyEvent.KEY_PRESSED, event -> {
            if (pickToggle.isSelected()) {
                if (event.getCode() == KeyCode.ESCAPE) exitPickMode();
                event.consume();
                return;
            }
            String code = event.getCode().name();
            if ("V".equals(code) && (event.isControlDown() || event.isMetaDown()) && !event.isAltDown()) {
                String pasted = javafx.scene.input.Clipboard.getSystemClipboard().getString();
                if (pasted != null && !pasted.isEmpty()) {
                    JsonObject input = new JsonObject(); input.addProperty("action", "insertText"); input.addProperty("text", pasted);
                    sendInput(input);
                }
                event.consume(); return;
            }
            boolean shortcut = event.isControlDown() || event.isAltDown() || event.isMetaDown();
            if (!BrowserInput.specialKey(code) && !shortcut) return;
            injectedKeys.add(code);
            sendInput(key("keyDown", code, event)); event.consume();
        });
        view.addEventHandler(javafx.scene.input.KeyEvent.KEY_RELEASED, event -> {
            if (pickToggle.isSelected()) { event.consume(); return; }
            String code = event.getCode().name();
            if (!injectedKeys.remove(code)) return;
            sendInput(key("keyUp", code, event)); event.consume();
        });
        view.addEventHandler(javafx.scene.input.KeyEvent.KEY_TYPED, event -> {
            if (pickToggle.isSelected()) { event.consume(); return; }
            String value = event.getCharacter();
            if (value == null || value.isEmpty() || "\u0000".equals(value) || event.isControlDown() || event.isAltDown() || event.isMetaDown()) return;
            if (value.length() == 1 && Character.isISOControl(value.charAt(0))) return;
            JsonObject input = new JsonObject(); input.addProperty("action", "insertText"); input.addProperty("text", value);
            sendInput(input); event.consume();
        });
        view.focusedProperty().addListener((observable, old, focused) -> {
            if (focused) return;
            for (String code : new java.util.ArrayList<String>(injectedKeys)) {
                JsonObject input = new JsonObject(); input.addProperty("action", "keyUp"); input.addProperty("code", code);
                sendInput(input);
            }
            injectedKeys.clear();
        });
    }

    private JsonObject mouse(javafx.scene.input.MouseEvent event) {
        javafx.event.EventType<?> type = event.getEventType();
        String action = type == javafx.scene.input.MouseEvent.MOUSE_MOVED || type == javafx.scene.input.MouseEvent.MOUSE_DRAGGED ? "mouseMoved"
                : type == javafx.scene.input.MouseEvent.MOUSE_PRESSED ? "mousePressed"
                : type == javafx.scene.input.MouseEvent.MOUSE_RELEASED ? "mouseReleased" : "";
        if (action.isEmpty()) return null;
        double[] point = point(event.getX(), event.getY());
        return point == null ? null : mouseInput(action, point, event);
    }

    /** 松开的那一下落在画面外面：位置按画面边缘算（{@link BrowserInput#mapClamped}） */
    private JsonObject mouseAtEdge(javafx.scene.input.MouseEvent event) {
        javafx.scene.image.Image image = view.getImage();
        if (image == null) return null;
        double[] point = BrowserInput.mapClamped(view.getBoundsInLocal().getWidth(), view.getBoundsInLocal().getHeight(), image.getWidth(), image.getHeight(),
                frameCssWidth, frameCssHeight, event.getX(), event.getY());
        return point == null ? null : mouseInput("mouseReleased", point, event);
    }

    private JsonObject mouseInput(String action, double[] point, javafx.scene.input.MouseEvent event) {
        JsonObject input = base(action, event.isAltDown(), event.isControlDown(), event.isMetaDown(), event.isShiftDown());
        input.addProperty("x", point[0]); input.addProperty("y", point[1]);
        String button = event.getButton() == javafx.scene.input.MouseButton.SECONDARY ? "right"
                : event.getButton() == javafx.scene.input.MouseButton.MIDDLE ? "middle" : "left";
        if ("mouseMoved".equals(action) && !event.isPrimaryButtonDown() && !event.isSecondaryButtonDown() && !event.isMiddleButtonDown()) button = "none";
        input.addProperty("button", button); input.addProperty("clickCount", Math.max(1, event.getClickCount()));
        input.addProperty("buttons", (event.isPrimaryButtonDown() ? 1 : 0) | (event.isSecondaryButtonDown() ? 2 : 0)
                | (event.isMiddleButtonDown() ? 4 : 0));
        return input;
    }

    private double[] point(double x, double y) {
        javafx.scene.image.Image image = view.getImage();
        return image == null ? null : BrowserInput.map(view.getBoundsInLocal().getWidth(), view.getBoundsInLocal().getHeight(), image.getWidth(), image.getHeight(),
                frameCssWidth, frameCssHeight, x, y);
    }

    private static JsonObject key(String action, String code, javafx.scene.input.KeyEvent event) {
        JsonObject input = base(action, event.isAltDown(), event.isControlDown(), event.isMetaDown(), event.isShiftDown());
        input.addProperty("code", code); return input;
    }

    private static JsonObject base(String action, boolean alt, boolean control, boolean meta, boolean shift) {
        JsonObject input = new JsonObject(); input.addProperty("action", action);
        input.addProperty("modifiers", BrowserInput.modifiers(alt, control, meta, shift)); return input;
    }

    private void sendInput(JsonObject input) {
        BrowserMirror current = mirror;
        if (current == null || !inputSink.send(current, input)) say("画面还没有连接，这次输入未发送");
    }

    // ==================== M4-A：HUD / 指选 / 弹窗与文件抽屉 ====================

    /** 只在界面线程上调：当前会话的 BrowserSession 变了就换监听（面板隐藏 / 关闭时摘掉） */
    private void attachActivity() {
        BrowserManager manager = managers.get();
        BrowserSession next = manager == null ? null : manager.existingSession();
        if (next == activitySession) return;
        if (activitySession != null) activitySession.removeActivityListener(activityListener);
        activitySession = next;
        if (activitySession != null) activitySession.addActivityListener(activityListener);
    }

    private void detachActivity() {
        if (activitySession != null) {
            activitySession.removeActivityListener(activityListener);
            activitySession = null;
        }
    }

    /** 测试 / 诊断：当前是否挂着活动监听、有没有收到 HUD 事件 */
    boolean activityAttached() { return activitySession != null; }
    BrowserHudModel hudModel() { return hudModel; }
    Canvas hudCanvas() { return hud; }
    ToggleButton pickButton() { return pickToggle; }
    HBox pickBarBox() { return pickBar; }
    Label pickLabelBox() { return pickLabel; }
    Button quoteButtonBox() { return quoteButton; }
    ListView<BrowserActivityFeed.Entry> drawerListBox() { return drawerList; }
    TabPane bottomTabBox() { return bottomTabs; }
    void setQuoteSink(Consumer<String> sink) { this.quoteSink = sink; }

    private void startHudTicker() {
        if (hudTicker == null) {
            hudTicker = new Timeline(new KeyFrame(Duration.millis(50), e -> tickHud()));
            hudTicker.setCycleCount(Timeline.INDEFINITE);
        }
        if (hudTicker.getStatus() != Animation.Status.RUNNING) hudTicker.play();
    }

    private void stopHud() {
        if (hudTicker != null) hudTicker.stop();
        hudModel.clear();
        clearCanvas();
    }

    private void tickHud() {
        long now = System.nanoTime();
        if (hudModel.expired(now)) {
            hudModel.clear();
            if (hudTicker != null) hudTicker.stop();
            drawHud();
            return;
        }
        drawHud();
    }

    private void clearCanvas() {
        GraphicsContext gc = hud.getGraphicsContext2D();
        gc.clearRect(0, 0, Math.max(0, hud.getWidth()), Math.max(0, hud.getHeight()));
    }

    /** 界面线程：在穿透 Canvas 上画目标框、脉冲虚拟光标、左上角状态胶囊；指选时再叠一层蓝色框选 */
    private void drawHud() {
        clearCanvas();
        if (closed || !shown) return;
        javafx.scene.image.Image image = view.getImage();
        double canvasW = hud.getWidth(), canvasH = hud.getHeight();
        if (image == null || canvasW <= 0 || canvasH <= 0) return;
        double viewW = view.getBoundsInLocal().getWidth(), viewH = view.getBoundsInLocal().getHeight();
        if (viewW <= 0) viewW = view.getFitWidth();
        if (viewH <= 0) viewH = view.getFitHeight();
        BrowserHudModel.Layout layout = new BrowserHudModel.Layout(canvasW, canvasH,
                view.getLayoutX() - hud.getLayoutX(), view.getLayoutY() - hud.getLayoutY(),
                viewW, viewH, image.getWidth(), image.getHeight(), frameCssWidth, frameCssHeight);
        GraphicsContext gc = hud.getGraphicsContext2D();
        long now = System.nanoTime();
        BrowserActivity event = hudModel.activity();
        double opacity = hudModel.opacity(now);
        if (event != null && opacity > 0) {
            BrowserHudModel.Rect rect = BrowserHudModel.mapRect(layout, event);
            if (rect.valid) {
                gc.setFill(Color.rgb(255, 179, 0, 0.16 * opacity));
                gc.fillRoundRect(rect.x, rect.y, rect.width, rect.height, 8, 8);
                gc.setStroke(Color.rgb(255, 179, 0, 0.92 * opacity));
                gc.setLineWidth(2);
                gc.strokeRoundRect(rect.x, rect.y, rect.width, rect.height, 8, 8);
            }
            double[] point = BrowserHudModel.mapPoint(layout, event);
            if (point != null) {
                double pulse = hudModel.pulse(now);
                double radius = 8 + 5 * pulse;
                gc.setFill(Color.rgb(255, 179, 0, 0.22 * opacity));
                gc.fillOval(point[0] - radius, point[1] - radius, radius * 2, radius * 2);
                gc.setFill(Color.rgb(255, 179, 0, 0.95 * opacity));
                gc.fillOval(point[0] - 4, point[1] - 4, 8, 8);
                gc.setStroke(Color.rgb(255, 255, 255, 0.9 * opacity));
                gc.setLineWidth(1.5);
                gc.strokeOval(point[0] - 4, point[1] - 4, 8, 8);
            }
            String capsule = event.statusCapsuleText();
            if (!capsule.isEmpty()) {
                Font font = Font.font("Microsoft YaHei", 12);
                Text measure = new Text(capsule);
                measure.setFont(font);
                double width = Math.min(canvasW - 24, measure.getLayoutBounds().getWidth() + 22);
                double height = 26;
                double left = 12, top = 12;
                gc.setFill(Color.rgb(20, 20, 20, 0.78 * opacity));
                gc.fillRoundRect(left, top, width, height, 9, 9);
                gc.setStroke(Color.rgb(255, 179, 0, 0.55 * opacity));
                gc.setLineWidth(1);
                gc.strokeRoundRect(left, top, width, height, 9, 9);
                gc.setFill(Color.rgb(255, 255, 255, 0.96 * opacity));
                gc.setFont(font);
                gc.fillText(capsule, left + 11, top + 18, Math.max(10, width - 22));
            }
        }
        if (pickToggle.isSelected() && picked != null && picked.hasRect) {
            BrowserHudModel.Rect rect = BrowserHudModel.mapRect(layout, picked.x, picked.y, picked.width, picked.height);
            if (rect.valid) {
                gc.setFill(Color.rgb(64, 169, 255, 0.18));
                gc.fillRoundRect(rect.x, rect.y, rect.width, rect.height, 8, 8);
                gc.setStroke(Color.rgb(64, 169, 255, 0.95));
                gc.setLineWidth(2);
                gc.strokeRoundRect(rect.x, rect.y, rect.width, rect.height, 8, 8);
                Font font = Font.font("Microsoft YaHei", 11);
                String label = picked.displayLabel();
                Text measure = new Text(label);
                measure.setFont(font);
                double width = Math.min(canvasW - 20, measure.getLayoutBounds().getWidth() + 16);
                double left = Math.max(6, Math.min(canvasW - width - 6, rect.x));
                double top = rect.y > 30 ? rect.y - 26 : Math.min(canvasH - 24, rect.y + rect.height + 4);
                gc.setFill(Color.rgb(20, 32, 46, 0.85));
                gc.fillRoundRect(left, top, width, 22, 7, 7);
                gc.setFill(Color.rgb(235, 246, 255, 0.98));
                gc.setFont(font);
                gc.fillText(label, left + 8, top + 15, Math.max(10, width - 16));
            }
        }
    }

    private void installPickEscFilter() {
        javafx.scene.Scene scene = getScene();
        if (scene == null || pickScene == scene) return;
        if (pickScene != null) pickScene.removeEventFilter(KeyEvent.KEY_PRESSED, pickEsc);
        pickScene = scene;
        pickScene.addEventFilter(KeyEvent.KEY_PRESSED, pickEsc);
    }

    private void removePickEscFilter() {
        if (pickScene != null) {
            pickScene.removeEventFilter(KeyEvent.KEY_PRESSED, pickEsc);
            pickScene = null;
        }
    }

    /** 退出指选：按钮复位、取消框选、撤掉场景 Esc 过滤器 */
    void exitPickMode() {
        if (pickToggle.isSelected()) pickToggle.setSelected(false);
        picked = null;
        pickBar.setVisible(false);
        pickBar.setManaged(false);
        removePickEscFilter();
        drawHud();
    }

    /** 画面里点了一下（指选模式）：只把 CSS 坐标交给镜像做只读查询，绝不发页面输入 / 动作 */
    private void pickAt(double viewX, double viewY) {
        javafx.scene.image.Image image = view.getImage();
        if (image == null) { say("指选：画面还没出来，等有画面再点"); return; }
        double[] point = point(viewX, viewY);
        if (point == null) { say("指选：点在画面外面了"); return; }
        BrowserMirror current = mirror;
        if (current == null || !pickSink.pick(current, point[0], point[1])) {
            say("指选：镜像没有连上，读不了元素（等画面出来 / 连接恢复再试）");
            return;
        }
        say("指选：正在读取元素…");
    }

    /** 镜像读回结果（界面线程）：成功显示框选 + 「引用到对话」，失败明确提示、不崩 */
    void applyPick(BrowserPick pick, String error) {
        if (!pickToggle.isSelected()) return;
        if (pick == null || error != null) {
            picked = null;
            pickBar.setVisible(false);
            pickBar.setManaged(false);
            drawHud();
            say("指选：" + (error == null || error.trim().isEmpty() ? "这个元素读不出信息" : error));
            return;
        }
        picked = pick;
        pickLabel.setText("已选：" + pick.displayLabel());
        quoteButton.setDisable(false);
        pickBar.setVisible(true);
        pickBar.setManaged(true);
        drawHud();
        say("指选：已选中 " + pick.displayLabel() + "；点「引用到对话」插入引用，Esc 退出");
    }

    /** 下载条目「打开所在目录」：只有用户点按钮才走到这里；失败只提示，不崩 */
    void openDownloadFolder(String path) {
        String problem = BrowserFolderOpener.open(path, folderLauncher);
        if (problem != null) say("打开所在目录没有做成：" + problem);
        else say("已在资源管理器中选中：" + path);
    }

    // ==================== 状态行 ====================

    /** 状态行该显示哪一句：按钮的结果（8 秒内）或轮询到的「等待用户」与镜像连接状态同时可见；无提示时只显镜像状态。只在界面线程上调 */
    private void render() {
        if (closed) return;
        long now = System.currentTimeMillis();
        if (cursorWaitingFrame && cursorSwitchOn() && currentCursorMapping().isValid()) {
            cursorWaitingFrame = false;
        }
        if (cursorWaitingFrame && cursorSwitchOn()) { status.setText(CURSOR_WAITING_FRAME_TEXT); return; }
        String base = feedback != null && now < feedbackUntil ? feedback : waitingText != null ? waitingText : null;
        status.setText(base != null ? base + " ｜ 画面：" + mirrorStatus : mirrorStatus);
    }

    /** 光标桥每应用一条动作（FX 线程）：开关开且镜像映射还没就绪时启动「等画面帧」计时；拿到帧则不打扰 */
    private void onCursorActionObserved() {
        if (closed) return;
        if (!cursorSwitchOn() || currentCursorMapping().isValid()) {
            if (cursorWaitingFrame || cursorFirstUnframedActionAtMs != 0L) {
                cursorWaitingFrame = false;
                cursorFirstUnframedActionAtMs = 0L;
                render();
            }
            return;
        }
        if (cursorFirstUnframedActionAtMs == 0L) {
            cursorFirstUnframedActionAtMs = System.currentTimeMillis();
            if (cursorFrameDiagPause != null) cursorFrameDiagPause.playFromStart();
        }
    }

    /** 映射由无效变有效（第一帧镜像到达 / 布局尺寸就绪）时清掉等待提示并恢复普通状态文字；光标本身由 overlay 缓存的 aim 位置直接重画 */
    private void checkCursorFrameDiag() {
        if (closed) return;
        if (!cursorSwitchOn() || currentCursorMapping().isValid()) {
            boolean changed = cursorWaitingFrame || cursorFirstUnframedActionAtMs != 0L;
            cursorWaitingFrame = false;
            cursorFirstUnframedActionAtMs = 0L;
            if (changed) render();
            return;
        }
        if (cursorFirstUnframedActionAtMs > 0L
                && System.currentTimeMillis() - cursorFirstUnframedActionAtMs >= CURSOR_FRAME_DIAG_DELAY_MS - 50L
                && !cursorWaitingFrame) {
            cursorWaitingFrame = true;
            render();
        }
    }

    private void say(String text) {
        if (text == null || text.trim().isEmpty()) return;
        final String line = firstLine(text);
        Platform.runLater(() -> { feedback = line; feedbackUntil = System.currentTimeMillis() + FEEDBACK_MS; render(); });
    }

    // ==================== 轮询（会话是不是在等人；顺带刷操作记录） ====================

    private void startPolling() {
        if (poller != null) return;
        poller = calls.scheduleWithFixedDelay(this::poll, 0, POLL_SECONDS, TimeUnit.SECONDS);
    }

    private void stopPolling() {
        ScheduledFuture<?> running = poller;
        poller = null;
        if (running != null) running.cancel(false);
    }

    /** 只停轮询、镜像和它的监听都留着：测试用它证明状态行的刷新来自镜像的报告，而不是 3 秒一轮的轮询顺手刷的 */
    void pausePolling() { stopPolling(); }

    private void pollNow() { if (shown && !closed) calls.execute(this::poll); }

    /** 后台线程：拿会话的锁读一下内存里的闩锁状态和审计文件；会话忙 / 没配置时这一轮什么都不改 */
    private void poll() {
        final String waiting;
        final List<String> tail;
        final List<BrowserActivityFeed.Entry> files;
        try {
            BrowserManager manager = managers.get();
            if (manager == null) return;
            JsonObject state = manager.latchState(sessionId);
            waiting = state != null && "waiting_user".equals(text(state, "status"))
                    ? (state.has("userTakeover") ? TAKING_OVER : "等待用户：" + firstLine(text(state, "reason"))) : null;
            BrowserAudit audit = manager.boundAudit();
            tail = audit == null ? null : audit.tail(LOG_LINES);
            BrowserSession existing = manager.existingSession();   // 纯内存；没有会话或没连浏览器就不碰
            files = existing == null ? Collections.<BrowserActivityFeed.Entry>emptyList() : existing.activityFeed().entries();
        } catch (IOException | RuntimeException busy) { return; }
        Platform.runLater(() -> {
            if (!shown || closed) return;
            attachActivity();
            waitingText = waiting;
            render();
            if (tail != null) log.setText(tail.isEmpty() ? NO_LOG : joinLog(tail));
            if (files.size() > BrowserActivityFeed.MAX_ENTRIES)
                drawerItems.setAll(files.subList(0, BrowserActivityFeed.MAX_ENTRIES));
            else drawerItems.setAll(files);
        });
    }

    /** 审计里的一条（JSON 行）压成一行：时间  工具  动作  结果  参数（参数本来就是脱敏摘要） */
    static String logLine(String line) {
        try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            String time = text(o, "time");
            if (time.length() >= 19) time = time.substring(11, 19);
            StringBuilder out = new StringBuilder(time).append("  ").append(text(o, "tool")).append(' ').append(text(o, "action"));
            if (o.has("ok") && !o.get("ok").getAsBoolean()) out.append("  失败");
            JsonObject args = o.has("args") && o.get("args").isJsonObject() ? o.getAsJsonObject("args") : new JsonObject();
            for (Map.Entry<String, JsonElement> arg : args.entrySet()) {
                JsonElement value = arg.getValue();
                String shown = value != null && value.isJsonPrimitive() ? value.getAsString() : String.valueOf(value);   // 字符串不带引号
                out.append("  ").append(arg.getKey()).append('=').append(cut(shown, 60));
            }
            return cut(out.toString(), 240);
        } catch (RuntimeException notJson) { return cut(line, 240); }
    }

    private static String joinLog(List<String> lines) {
        StringBuilder out = new StringBuilder();
        for (String line : lines) { if (out.length() > 0) out.append('\n'); out.append(logLine(line)); }
        return out.toString();
    }

    // ==================== 按钮（都在后台线程上调会话） ====================

    /** 在这个会话绑定的页签上做一件事；没有登记句柄的会话就用会话当前的页签 */
    private interface SessionCall { String run(BrowserSession session) throws IOException; }

    /** 用户亲手点的按钮：{@code needsOpenPage} = 后退 / 前进 / 刷新 / 截图 要先有打开着的页面（没有就说一声，不去启动 Chrome） */
    private void runInSession(final String what, final boolean needsOpenPage, final SessionCall action) {
        calls.execute(() -> {
            try {
                BrowserManager manager = managers.get();
                BrowserSession session = manager == null ? null : manager.session();
                if (session == null) { say(what + "：浏览器插件没有配置"); return; }
                if (needsOpenPage && session.currentTabId().isEmpty()) { say(what + "：还没有打开任何页面（先在地址栏里打开一个）"); return; }
                BrowserTabHandle handle = sessionId == null ? null : manager.tabHandle(sessionId);
                String out = session.asUser(() -> handle == null ? action.run(session)
                        : session.withHandle(handle, () -> action.run(session)));
                say(what + "：" + firstLine(out));
            } catch (IOException | RuntimeException problem) { say(what + "没有做成：" + problem.getMessage()); }
        });
    }

    private void takeover(final boolean takeOverNow) {
        if (takeOverNow && cursorBridge != null) cursorBridge.requestTakeoverAsync("用户点击人工接管");
        calls.execute(() -> {
            try {
                BrowserManager manager = managers.get();
                if (manager == null) { say("浏览器插件没有配置"); return; }
                if (takeOverNow) {
                    manager.pauseForUserTakeover(sessionId);
                    say(TAKING_OVER);
                } else {
                    manager.resumeFromUserTakeover(sessionId);
                    if (cursorBridge != null) cursorBridge.releaseTakeoverLatchIfResumed(true);
                    say("已继续：模型可以接着操作浏览器");
                }
            } catch (IOException | RuntimeException problem) {
                say((takeOverNow ? "接管" : "继续") + "没有做成：" + problem.getMessage());
            }
        });
    }

    /** 截图存到工作区的 browser-downloads 下（和模型截图落的是同一类位置） */
    private void screenshot() {
        calls.execute(() -> {
            try {
                BrowserManager manager = managers.get();
                BrowserSession session = manager == null ? null : manager.session();
                if (session == null) { say("截图：浏览器插件没有配置"); return; }
                if (session.currentTabId().isEmpty()) { say("截图：还没有打开任何页面"); return; }
                Workspace workspace = workspaces.get();
                if (workspace == null) { say("截图：没有活动会话的工作区，不知道存到哪"); return; }
                Path dir = Paths.get(workspace.workDir()).resolve("browser-downloads").toAbsolutePath().normalize();
                Files.createDirectories(dir);
                Path file = dir.resolve("面板截图-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".png");
                BrowserTabHandle handle = sessionId == null ? null : manager.tabHandle(sessionId);
                String out = session.asUser(() -> handle == null ? session.screenshot(file.toString(), false)
                        : session.withHandle(handle, () -> session.screenshot(file.toString(), false)));
                say("截图：" + firstLine(out));
            } catch (IOException | RuntimeException problem) { say("截图没有做成：" + problem.getMessage()); }
        });
    }

    // ==================== 页签下拉 ====================

    private void reloadTabs() {
        final String session = sessionId;
        calls.execute(() -> {
            List<TabItem> listed = new ArrayList<TabItem>();
            String problem = null;
            try {
                BrowserManager manager = managers.get();
                BrowserSession s = manager == null ? null : manager.session();
                if (s != null) for (String[] row : s.tabSummaries()) listed.add(new TabItem(row[0], row[1], row[2]));
            } catch (IOException | RuntimeException listing) { problem = listing.getMessage(); }
            final List<TabItem> items = listed;
            final String why = problem;
            Platform.runLater(() -> {
                if (!shown || closed) return;
                tabs.setItems(FXCollections.observableArrayList(items));
                if (!items.isEmpty()) selectTab(items.get(0).targetId);
                if (why != null) say("页签清单取不到：" + why);
            });
        });
    }

    /** 下拉框里选中镜像正看着的那个页签；镜像没在看就选列表第一个。只在界面线程上调 */
    private void selectTab(String targetId) {
        if (!shown || closed) return;
        TabItem pick = null;
        for (TabItem item : tabs.getItems()) {
            if (pick == null) pick = item;
            if (item.targetId.equals(targetId)) { pick = item; break; }
        }
        programming = true;
        try { tabs.setValue(pick); }
        finally { programming = false; }
    }

    // ==================== 小工具 ====================

    private static String firstLine(String text) {
        if (text == null) return "";
        String trimmed = text.trim();
        int cut = trimmed.indexOf('\n');
        String line = cut < 0 ? trimmed : trimmed.substring(0, cut);
        return cut(line, 160);
    }

    private static String cut(String text, int max) { return text.length() <= max ? text : text.substring(0, max) + "…"; }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    /** 测试看得到的状态行、画面、页签下拉、操作记录和「显示窗口」 */
    Label statusLabel() { return status; }
    ImageView view() { return view; }
    ComboBox<TabItem> tabBox() { return tabs; }
    TextArea logBox() { return log; }
    Button showWindowButton() { return showWindow; }
}
