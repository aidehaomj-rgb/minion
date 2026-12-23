package com.minion.gui;

import com.minion.core.agent.RetryProgress;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.WorkspaceConfig;
import com.minion.gui.chat.TranscriptView;
import com.minion.gui.dialog.ConfirmSheet;
import com.minion.gui.dialog.NewProjectDialog;
import com.minion.gui.dialog.SettingsDialog;
import com.minion.gui.dialog.WorkspaceFormDialog;
import com.minion.gui.config.UiConfig;
import com.minion.gui.input.FlowBeamBorder;
import com.minion.gui.input.InputView;
import com.minion.gui.mark.SessionStatusDecision;
import com.minion.gui.mark.SessionStatusMarks;
import com.minion.gui.mark.StatusMarkView;
import com.minion.gui.motion.BrowserActionSignals;
import com.minion.gui.motion.MotionArbiter;
import com.minion.gui.task.TaskCapsule;
import com.minion.gui.theme.RadialThemeTransition;
import com.minion.gui.theme.UiStyle;
import com.minion.gui.session.AutoScrollPolicy;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.sidebar.SessionListView;
import com.minion.gui.sidebar.ProjectSidebarView;
import com.minion.gui.sidebar.WorkspaceListView;
import com.minion.gui.theme.Theme;
import com.minion.core.tools.dev.ProjectTool;
import javafx.application.Platform;
import javafx.animation.PauseTransition;
import javafx.collections.ListChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.CacheHint;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import com.minion.gui.input.Suggestion;
import javafx.scene.layout.AnchorPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 主窗口：自绘标题栏、可拖动侧栏与独立报告工作区。 */
public class MainWindow {

    private final Stage stage;
    private final SessionManager manager;
    private final com.minion.core.tools.computeruse.PhysicalEscHook physicalEsc;
    /** 插件配置一变就看「计算机使用」开没开，决定 Esc 钩子是装还是卸 */
    private final Runnable physicalEscSync;
    /** §9.3 双击 Esc 检测：上次 Esc 时间戳（400ms 内两次=打开 Rewind 选择器） */
    private long lastEscAt;
    private final TabPane tabs = new TabPane();
    private BorderPane root;
    private boolean synchronizingTabs;
    private SessionListView sessionList;
    private ProjectSidebarView projectSidebar;
    private AutomationCenter automationCenter;
    private TranscriptView chatView;
    private ScrollPane chatScroll;
    private final AutoScrollPolicy policy = new AutoScrollPolicy();
    /** 按项目内会话句柄缓存，避免不同项目复制得到的同 ID 会话误绑。
     *  LRU 上限 8 个：每视图常驻最多 200 段 TextArea 节点，无上限时长开多会话内存只增不减；
     *  逐出最久未访问的视图（当前展示的视图不逐出），逐出前解绑直通监听，重开时从事件缓冲全量重建。 */
    private final Map<SessionHandle, TranscriptView> viewCache =
            new LinkedHashMap<SessionHandle, TranscriptView>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<SessionHandle, TranscriptView> eldest) {
                    if (size() <= 8 || eldest.getValue() == chatView) return false;
                    eldest.getValue().bind(false);
                    return true;
                }
            };
    /** 无活动会话时的工作台起始页；会话视图仍独立缓存。 */
    private final StackPane placeholder = new StackPane();
    private InputView inputView;
    /** 运行状态指示器（输入框上方；仅当前会话运行或压缩时显示） */
    private RunningIndicator runningIndicator;
    /** 用户浏览历史消息时显示，点击立即回到最新对话并恢复流式跟随。 */
    private Button jumpLatestButton;
    /** 对话与生成报告共用的右侧工作区。 */
    private SplitPane workspaceSplit;
    private VBox conversationColumn;
    /** Part E 对话框上方常驻任务条（ui.taskStrip.enabled=false 时为 null，布局与现状一致） */
    private TaskStrip taskStrip;
    /** 03 任务摘要胶囊（modern 且 ui.taskCapsule.enabled 时挂载展示，原 taskStrip 隐藏作数据引擎） */
    private TaskCapsule taskCapsule;
    /** 当前胶囊展示数据对应的会话句柄（syncTaskCapsuleFromStrip 同一 FX 拍捕获），停止按钮只停该会话且须在运行中 */
    private SessionHandle capsuleOwner;
    private final String motionOwnerKey = "main-window-" + Integer.toHexString(System.identityHashCode(this));
    private boolean windowFullyClosed;
    private java.util.function.Consumer<Boolean> confirmSheetVisibilityConsumer;
    private MotionArbiter.ArbiterListener motionArbiterListener;
    private java.util.function.Consumer<Boolean> browserMotionListener;
    private PauseTransition browserActionIdleTimer;
    private PauseTransition beamFailedResetTimer;
    private boolean motionDecorationsClosed;
    private boolean confirmSheetShowing;
    private boolean beamWasRunning;
    private SessionHandle beamSessionOwner;
    private SessionHandle beamFailedSnoozedSession;
    private final HBox chatFindBar=new HBox(6);
    private final TextField chatFindInput=new TextField();
    private final Label chatFindStatus=new Label();
    private Node lastChatFindHit;
    private final List<Node> chatFindHits=new ArrayList<Node>();
    private int chatFindIndex=-1;
    private String chatFindQuery="";
    private ArtifactPreviewPane artifactPreview;
    private WorkspaceDock workspaceDock;
    private com.minion.gui.artifact.LocalFileLinks fileLinks;
    private SessionHandle previewOwner;
    private double workspaceDivider=Double.NaN;
    private boolean workspaceFocused;
    private boolean flowUi;
    private Button reportButton;
    private MenuButton modelButton;
    /** H2 对话级权限选择器（默认/自动审批/完全授权；会话内存态，不落盘） */
    private MenuButton permissionButton;
    /** 欢迎页副标题：写明当前项目（无会话时直接输入 = 在这个项目里新建对话） */
    private Label welcomeDescription;
    /** Ctrl+K 命令面板（路线图 T10）：主窗口内的浮层，两种对话界面都可用 */
    private com.minion.gui.command.CommandPalette palette;
    /** Ctrl+Shift+F 跨项目会话全文搜索。 */
    private com.minion.gui.search.GlobalSearchOverlay globalSearch;
    private final com.minion.gui.input.FileSuggester quickFiles =
            new com.minion.gui.input.FileSuggester();
    /** 主窗口根容器（命令面板浮层与缩放区域都挂在上面）；切换主题时整棵树换肤 */
    private AnchorPane frameRoot;
    /** flow 的一体顶栏（路线图 T10）：工作区面包屑、任务徽章，以及侧栏折叠要用的分隔器与侧栏 */
    private Label workspaceCrumb;
    private Button taskBadge;
    private SplitPane sidebarSplit;
    private Region sidebarPane;
    /** 侧栏收起前记下的分隔位置（-1 = 没有记录，展开时用默认宽度） */
    private double sidebarDivider = -1;
    /** 任务徽章的刷新节拍：当前会话有主任务或子 Agent 在跑时每秒一次，否则停表 */
    private javafx.animation.Timeline badgeTimer;
    private int badgeRunning = -1;
    /** M4-B Needs You：跨会话等待确认 / 接管聚合角标与后台采集 */
    private NeedsYouBadge needsYouBadge;
    private final NeedsYouModel needsYouModel = new NeedsYouModel();
    private final java.util.concurrent.atomic.AtomicBoolean needsYouRefreshing = new java.util.concurrent.atomic.AtomicBoolean();
    private java.util.concurrent.ScheduledExecutorService needsYouExecutor;
    private volatile boolean needsYouClosed;
    private SessionManager.Listener needsYouSessionListener;
    private final com.minion.core.tools.confirm.ConfirmWaitRegistry.Listener confirmWaitListener =
            new com.minion.core.tools.confirm.ConfirmWaitRegistry.Listener() {
                @Override public void changed() {
                    if (!needsYouClosed && needsYouBadge != null) requestNeedsYouRefresh();
                    Platform.runLater(() -> {
                        if (motionDecorationsClosed) return;
                        refreshSessionMarksOnly();
                        syncMotionArbiterBlocking();
                        updateBeamForCurrentSession();
                    });
                }
            };
    private HBox tabsBar; // 右侧顶部页签栏（无会话时整行隐藏）
    /** 已打开会话 id 集合：页签存在性的唯一权威（页签 ⇔ openedIds 含句柄）；切工作空间保留 */
    private final Set<SessionHandle> openedIds = new HashSet<SessionHandle>();

    public MainWindow(Stage stage, SessionManager manager) {
        this.stage = stage;
        this.manager = manager;
        this.physicalEsc = new com.minion.core.tools.computeruse.PhysicalEscHook(
                () -> Platform.runLater(() -> manager.emergencyStopAll()));
        this.physicalEscSync = this::syncPhysicalEsc;
    }

    public void show() {
        stage.setTitle("minion");
        com.minion.gui.icon.AppIcons.install(stage);
        stage.initStyle(StageStyle.UNDECORATED); // 需求 1：隐藏系统标题栏
        stage.setMinWidth(960);
        stage.setMinHeight(640);

        // 初始尺寸钳制到屏幕可视范围：无边框窗口没有系统窗口管理器的「缩到屏内」钳制，
        // 而窗口按场景首选尺寸打开（侧栏两个 ListView 各 ~400px，总高常超 900px），
        // 小屏上会把顶部标题栏和底部输入框顶出屏幕；故首次显示前显式设尺寸
        Rectangle2D vb = Screen.getPrimary().getVisualBounds();
        stage.setWidth(Math.min(1280, vb.getWidth() - 40));
        stage.setHeight(Math.min(760, vb.getHeight() - 40));
        stage.setMinWidth(Math.min(960, vb.getWidth() - 40));
        stage.setMinHeight(Math.min(640, vb.getHeight() - 40));

        // 根容器：AnchorPane 承载内容 + 8 个缩放区域（ResizeHelper 覆盖在边缘）
        AnchorPane frame = new AnchorPane();
        root = new BorderPane();
        root.getStyleClass().addAll("root", "minion-workbench");
        Theme.apply(root, MinionApp.config().uiTheme());
        AnchorPane.setTopAnchor(root, 0.0);
        AnchorPane.setBottomAnchor(root, 0.0);
        AnchorPane.setLeftAnchor(root, 0.0);
        AnchorPane.setRightAnchor(root, 0.0);
        frame.getChildren().add(root);
        // Ctrl+K 命令面板浮层盖在内容之上（缩放区域在其后挂载，仍在最上层）
        frameRoot = frame;
        palette = new com.minion.gui.command.CommandPalette();
        palette.setOnHidden(() -> { if (inputView != null) inputView.focusInput(); });
        Node paletteLayer = palette.node();
        AnchorPane.setTopAnchor(paletteLayer, 0.0);
        AnchorPane.setBottomAnchor(paletteLayer, 0.0);
        AnchorPane.setLeftAnchor(paletteLayer, 0.0);
        AnchorPane.setRightAnchor(paletteLayer, 0.0);
        frame.getChildren().add(paletteLayer);
        globalSearch = new com.minion.gui.search.GlobalSearchOverlay(
                (query, allProjects, cancelled, done, failed) -> manager.background(() -> {
                    try {
                        done.accept(manager.searchSessions(query, allProjects, 80, cancelled));
                    } catch (Exception error) {
                        failed.accept(error.getMessage() == null
                                ? error.getClass().getSimpleName() : error.getMessage());
                    }
                }));
        globalSearch.setOnOpen(this::openGlobalSearchResult);
        globalSearch.setOnHidden(() -> { if (inputView != null) inputView.focusInput(); });
        Node globalSearchLayer = globalSearch.node();
        AnchorPane.setTopAnchor(globalSearchLayer, 0.0);
        AnchorPane.setBottomAnchor(globalSearchLayer, 0.0);
        AnchorPane.setLeftAnchor(globalSearchLayer, 0.0);
        AnchorPane.setRightAnchor(globalSearchLayer, 0.0);
        frame.getChildren().add(globalSearchLayer);

        // 自绘标题栏：应用名 | 模型标签 | 留白 | ⚙ | 窗口按钮
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.SELECTED_TAB);
        tabs.getStyleClass().add("conversation-tabs");
        boolean flow = TranscriptView.isFlow(MinionApp.config());
        this.flowUi=flow;
        double tabsHeight = UiStyle.isModern() ? 36 : (flow ? 28 : 42);   // classic 保持原高度；modern 页签行 32 放在 36px 头区
        tabs.setMinHeight(tabsHeight);tabs.setPrefHeight(tabsHeight);tabs.setMaxHeight(tabsHeight);tabs.setMinWidth(0);
        // 需求：标题栏页签点击激活对应会话（userData 存会话句柄，避免不同项目重复ID误绑）；跨工作空间的页签点击先自动切回该空间
        tabs.getSelectionModel().selectedItemProperty().addListener((obs, ov, nv) -> {
            if (nv == null || synchronizingTabs) return;
            if (!(nv.getUserData() instanceof SessionHandle) || !tabs.getTabs().contains(nv)) return;
            SessionHandle h=(SessionHandle)nv.getUserData();
            manager.openSessionAcrossProjects(h,null);
            Platform.runLater(() -> { refreshSessionMarksOnly(); syncMotionArbiterBlocking(); updateBeamForCurrentSession(); });
        });
        if (!flow) root.setTop(new TitleBar(stage, this::confirmClose));
        // flow 的一体顶栏要放任务徽章与工作区开关，等它们建好后在页签栏处装配（路线图 T10）

        // 侧栏可以拖动；初始宽度见下方 SidebarSplit。
        VBox sidebar = new VBox(8);
        sidebar.getStyleClass().add("panel");
        sidebar.setMinWidth(200);
        sessionList = new SessionListView(manager,
                h -> {
                    removeTab(h);
                    openedIds.remove(h); // 删除会话：打开标记一并清除
                    viewCache.remove(h); // 删除会话：缓存视图一并释放
                    if (chatView != null && chatView.handle() == h) clearChatPane();
                    refreshSidebar();
                });
        VBox.setVgrow(sessionList, Priority.ALWAYS);
        Button newSession = new Button("＋ 新建会话");
        newSession.getStyleClass().add("btn-ghost");
        newSession.setMaxWidth(Double.MAX_VALUE);
        newSession.setOnAction(e -> projectSidebar.newConversationMenu(newSession)); // 与顶部按钮同一套：多项目时弹清单
        VBox sessionBox = new VBox(6);
        sessionBox.getChildren().addAll(newSession, sessionList);
        VBox.setVgrow(sessionBox, Priority.ALWAYS);
        final WorkspaceListView wsList = new WorkspaceListView(manager);
        VBox.setVgrow(wsList, Priority.ALWAYS);
        Button newProject = new Button("＋ 新建项目");
        newProject.getStyleClass().add("btn-ghost");
        newProject.setMaxWidth(Double.MAX_VALUE);
        newProject.setOnAction(e -> onNewProject(wsList));
        Button newWs = new Button("打开已有项目");
        newWs.getStyleClass().add("btn-ghost");
        newWs.setMaxWidth(Double.MAX_VALUE);
        newWs.setOnAction(e -> onNewWorkspace(wsList));
        VBox wsBox = new VBox(6);
        wsBox.getChildren().addAll(newProject, newWs, wsList);
        VBox.setVgrow(wsBox, Priority.ALWAYS);
        // VBox(8) 间距自然分隔上下两区，不加分隔线
        VBox legacySidebar=new VBox(8,sessionBox,wsBox);
        projectSidebar=new ProjectSidebarView(manager,legacySidebar,h->{
            removeTab(h);openedIds.remove(h);viewCache.remove(h);
            if(chatView!=null&&chatView.handle()==h)clearChatPane();refreshSidebar();
        },wsList::editWorkspace,name->{
            if(!name.equals(manager.workspaces().currentName()))manager.switchWorkspace(name);
            onNewSession();
        },()->onNewProject(wsList),()->onNewWorkspace(wsList),()->{sessionList.refresh();wsList.refresh();},()->{
            if(automationCenter==null)automationCenter=new AutomationCenter(manager,stage);
            automationCenter.show();
        },this::openSettings);
        VBox.setVgrow(projectSidebar,Priority.ALWAYS);sidebar.getChildren().setAll(projectSidebar);
        // 需求：会话/工作空间高度固定黄金比例 0.618:0.382（VBox 无权重 API，监听高度动态设 prefHeight 实现）
        sidebar.heightProperty().addListener((obs, ov, nv) -> {
            double h = Math.max(0, nv.doubleValue() - sidebar.getSpacing()); // 扣除两区间距
            double sessionH = h * 0.618;
            sessionBox.setPrefHeight(sessionH);
            wsBox.setPrefHeight(h - sessionH);
        });

        VBox right = new VBox();
        right.getStyleClass().add("panel-dark");
        chatScroll = new ScrollPane();
        chatScroll.getStyleClass().add("chat-scroll");
        // JavaFX 8 Modena 会在 ScrollPane 获得焦点后沿整个聊天视口绘制浅色 focus ring。
        // 外层 workspaceSplit 的样式无法覆盖它，因此聊天滚动区本身也必须退出焦点遍历。
        chatScroll.setFocusTraversable(false);
        chatScroll.setFitToWidth(true);
        chatScroll.setFitToHeight(true);
        chatScroll.setPrefHeight(200); // 固定 pref：否则 prefHeight 随消息内容增长，挤压右侧 VBox 把页签行压扁（探针验证）
        configureWelcome();
        chatScroll.setContent(placeholder); // 激活会话后换 ChatView
        setupAutoScroll();
        WheelScrollAccelerator.attach(chatScroll); // 滚轮加速：每格固定像素滚动（替换 JavaFX 8 默认慢速比例滚动）
        inputView = new InputView(manager, MinionApp.config());
        // 运行状态指示器：独占输入框上方的一行，不覆盖流式输出。
        runningIndicator = new RunningIndicator();
        inputView.setStatusNode(runningIndicator);
        // §10.4 两层状态栏：footer 初始化 + 2s 定时刷新（权限模式|上下文|压缩剩余 + 自定义 statusLine）
        inputView.initStatusBar();
        javafx.animation.Timeline statusTimer = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.seconds(2), e -> refreshStatusBar()));
        statusTimer.setCycleCount(javafx.animation.Timeline.INDEFINITE);
        statusTimer.play();
        jumpLatestButton = new Button("↓ 最新对话");
        jumpLatestButton.getStyleClass().add("btn-jump-latest");
        jumpLatestButton.setTooltip(new Tooltip("直达对话底部并继续跟随新消息"));
        jumpLatestButton.setVisible(false);
        jumpLatestButton.setManaged(false);
        jumpLatestButton.setOnAction(e -> jumpToLatest());
        StackPane chatHost = new StackPane(chatScroll, jumpLatestButton);
        chatFindInput.setPromptText("查找当前对话");
        chatFindInput.setOnAction(e->performChatFind(true));
        Button chatFindNext=new Button("下一个");
        chatFindNext.setOnAction(e->performChatFind(true));
        Button chatFindClose=new Button("×");
        chatFindClose.getStyleClass().add("artifact-icon-button");
        chatFindClose.setOnAction(e->hideChatFind());
        chatFindStatus.getStyleClass().add("artifact-meta");
        chatFindBar.getChildren().addAll(chatFindInput,chatFindNext,chatFindStatus,chatFindClose);
        chatFindBar.setAlignment(Pos.CENTER_LEFT);
        chatFindBar.getStyleClass().add("chat-find-bar");
        chatFindBar.setVisible(false);chatFindBar.setManaged(false);
        // JavaFX 8 无 StackPane.setFillWidth/Height（12+ 才有）：用 max 钳制防默认 fill 拉伸铺满
        runningIndicator.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        StackPane.setAlignment(jumpLatestButton, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(jumpLatestButton, new Insets(0, 18, 14, 0));
        jumpLatestButton.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        workspaceSplit = new SplitPane();
        workspaceSplit.getStyleClass().add("workspace-split");
        workspaceSplit.setFocusTraversable(false); // 禁止 JavaFX 8 默认焦点环给整个对话区描亮边
        // Part E：对话框上方常驻任务条（纯展示层；默认开，ui.taskStrip.enabled=false 时不创建，布局与现状逐像素一致）
        if (Boolean.parseBoolean(MinionApp.config().get("ui.taskStrip.enabled", "true"))) {
            final Runnable openTaskDashboard = () -> {
                SessionHandle h = manager.currentSession();
                if (h != null) new TaskDashboard(stage, manager, h).show();
            };
            taskStrip = new TaskStrip(manager, MinionApp.config(), openTaskDashboard);
            if (UiStyle.isModern() && UiConfig.taskCapsuleEnabled()) {
                taskCapsule = new TaskCapsule();
                taskCapsule.setOnOpenDetail(openTaskDashboard);
                taskCapsule.setOnStop(this::stopCurrentSessionTask);
                boolean expandedInit = Boolean.parseBoolean(MinionApp.config().get("ui.taskStrip.expanded", "false"));
                taskCapsule.setAnimated(false);
                taskCapsule.setExpanded(expandedInit);
                taskCapsule.setAnimated(true);
                StackPane capsuleSlot = new StackPane(taskCapsule);
                capsuleSlot.setAlignment(Pos.CENTER);
                capsuleSlot.setMinHeight(0);
                capsuleSlot.visibleProperty().bind(taskCapsule.visibleProperty());
                capsuleSlot.managedProperty().bind(taskCapsule.managedProperty());
                taskStrip.setAfterRefresh(this::syncTaskCapsuleFromStrip);
                conversationColumn = new VBox(chatFindBar, chatHost, capsuleSlot, inputView);
                VBox.setMargin(capsuleSlot, new javafx.geometry.Insets(0, 10, 6, 10));
                syncTaskCapsuleFromStrip();
            } else {
                conversationColumn = new VBox(chatFindBar, chatHost, taskStrip, inputView);
                VBox.setMargin(taskStrip, new javafx.geometry.Insets(0, 10, 6, 10));
            }
        } else {
            conversationColumn = new VBox(chatFindBar, chatHost, inputView);
        }
        conversationColumn.getStyleClass().add("conversation-column");
        conversationColumn.setMinWidth(250);
        VBox.setVgrow(chatHost, Priority.ALWAYS);
        workspaceSplit.getItems().add(conversationColumn);
        fileLinks=new com.minion.gui.artifact.LocalFileLinks(this::fileLinkBase,()->stage,
                path->openArtifactPreview(path.toString()),this::fileLinkError);
        artifactPreview = new ArtifactPreviewPane(()->{
            SessionHandle h=manager.currentSession();if(h!=null){h.suppressArtifactAutoOpen=true;h.suppressBrowserAutoShow=true;}
            closeArtifactPreview();
        },fileLinks);
        artifactPreview.setSelectionListener(path->{SessionHandle h=previewOwner;if(h!=null&&manager.currentSession()==h&&!h.deleted)h.selectedArtifactPath=path.toString();});
        artifactPreview.setFocusAction(this::focusArtifactWorkspace);
        workspaceDock=new WorkspaceDock(stage,manager,artifactPreview,flow);
        workspaceDock.setPromptSink(text -> inputView != null && inputView.prefillPrompt(text));
        workspaceDock.setBrowserQuoteSink(reference -> { if (inputView != null) inputView.appendBrowserReference(reference); });
        workspaceDock.suspend();   // 工作区默认收起：文件树不跟着磁盘变化刷新（以前看门线程在面板收起后照样每变必刷）
        // minion 一打开浏览器，工作区右侧就直接显示页面（2026-12-18 用户要求）：模型打开了页面 → 工作区展开、切到「浏览器」页；
        // minion 自己启动的 Chrome 窗口放到主窗口后面（句柄在放的时候现取）。classic 界面的右侧栏没有「浏览器」页，不接
        if (flow) {
            com.minion.core.tools.plugin.BrowserManager browsers=manager.plugins()==null?null:manager.plugins().browserManager();
            if (browsers!=null) {
                browsers.setMainWindow(()->com.minion.gui.icon.AppIcons.nativeHandle(stage));
                browsers.setListener(sessionId->Platform.runLater(()->showBrowserPane(sessionId)));
            }
        }
        if (Boolean.parseBoolean(MinionApp.config().get("ui.workspaceScan.enabled", "true"))) {
            artifactPreview.setWorkspaceScanner(new ArtifactPreviewPane.WorkspaceScanner() {
                @Override public java.util.List<java.nio.file.Path> scan() throws Exception {
                    SessionHandle h = manager.currentSession();
                    if (h == null || h.loop == null) return java.util.Collections.emptyList();
                    java.util.List<String> roots = new java.util.ArrayList<String>();
                    roots.add(h.loop.workspace().workDir());
                    roots.addAll(h.loop.workspace().extraAllowedDirs());
                    java.util.List<java.nio.file.Path> out = new java.util.ArrayList<java.nio.file.Path>();
                    java.util.Set<java.nio.file.Path> seen = new java.util.HashSet<java.nio.file.Path>();
                    for (String root : roots) {
                        if (root == null || root.trim().isEmpty()) continue;
                        try {
                            for (java.nio.file.Path p : com.minion.core.agent.DeliverableScanner.scan(java.nio.file.Paths.get(root)))
                                if (seen.add(p.toAbsolutePath().normalize())) out.add(p);
                        } catch (java.io.IOException unreadable) { /* 单个根目录不可读不影响其余 */ }
                    }
                    return out;
                }
                @Override public void adopt(java.nio.file.Path path) {
                    SessionHandle h = manager.currentSession();
                    if (h != null && h.loop != null) h.loop.adoptScannedArtifact(path);
                }
            });
        }
        stage.addEventHandler(javafx.stage.WindowEvent.WINDOW_HIDDEN,e->{com.minion.core.tools.plugin.ToolPluginManager escPlugins=manager.plugins();if(escPlugins!=null)escPlugins.removeListener(physicalEscSync);physicalEsc.close();workspaceDock.close();fileLinks.close();if(taskStrip!=null)taskStrip.stop();if(badgeTimer!=null)badgeTimer.stop();cleanupMotionDecorations(false);stopNeedsYouMonitoring();});
        stage.addEventHandler(javafx.stage.WindowEvent.WINDOW_SHOWN, e -> {
            if (windowFullyClosed || !UiStyle.isModern()) return;
            if (confirmSheetVisibilityConsumer != null) ConfirmSheet.setVisibilityListener(confirmSheetVisibilityConsumer);
            setupMotionIntegration();
            if (taskStrip != null) taskStrip.resume();
            if (taskCapsule != null) taskCapsule.resumeClock();
            syncTaskCapsuleFromStrip();
            updateBeamForCurrentSession();
        });
        VBox.setVgrow(workspaceSplit, Priority.ALWAYS);
        // 页签栏（右侧顶部，下带 1px 分隔线；页签为空时整行隐藏）
        reportButton = new Button("工作区");
        reportButton.getStyleClass().add("workspace-top-action");
        reportButton.setGraphic(outlineIcon("M3 4h14v12H3z M11 4v12"));
        reportButton.setTooltip(new Tooltip("在右侧预览本会话的交付文件与引用文件"));
        reportButton.setOnAction(e -> {
            SessionHandle h = manager.currentSession();
            if (!workspaceSplit.getItems().contains(workspaceDock))
                openArtifactPreview(h,h==null?null:h.selectedArtifactPath==null?com.minion.gui.artifact.ArtifactSelection.preferred(h.session):h.selectedArtifactPath);
            else {if(h!=null){h.suppressArtifactAutoOpen=true;h.suppressBrowserAutoShow=true;}closeArtifactPreview();}
        });
        // 对话级权限下拉（默认 / 自动审批 / 完全授权；会话内存态，不落盘）。同样的开关也能用 /auto、/full、/default 命令切换。
        // 2026-11-28 用户更正：输入舱只去掉三段式模式胶囊，权限与模型两个下拉保留
        permissionButton = new MenuButton();
        permissionButton.getStyleClass().add("btn-ghost");
        permissionButton.getStyleClass().add("model-picker");
        permissionButton.setMaxWidth(150);
        permissionButton.setMinWidth(0);
        permissionButton.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        permissionButton.setTooltip(new Tooltip("项目级权限：对本项目的全部对话生效（含子Agent），会记住并在重启后恢复。\n自动审批/完全授权后不再弹确认；deny 规则仍拒绝，可随时改回默认。"));
        refreshPermissionMenu();
        // 只读状态「规划中」：模式胶囊已移除（/plan、/normal 即可），规划是否已武装靠它提示
        inputView.setDockStatusSource(this::dockStatus);
        // 进度环悬停明细：悬停时才在后台估算一次，不随每次统计推送计算
        inputView.setContextBreakdown(h -> {
            com.minion.core.agent.AgentLoop loop = h.loop;
            if (loop == null || loop.contextManager() == null) return null;
            // 读快照：模型线程可能正在往消息表里追加，直接遍历活表会抛 ConcurrentModificationException
            return com.minion.gui.input.ContextBreakdown.describe(
                    com.minion.core.context.ContextBudget.estimate(loop.session().messagesSnapshot(), loop.registry().schemas()));
        });
        inputView.setPermissionSelector(permissionButton);
        // 模型下拉：只切换当前会话的模型（等同 /model <模型名>）
        modelButton = new MenuButton();
        modelButton.getStyleClass().add("btn-ghost");
        modelButton.getStyleClass().add("model-picker");
        modelButton.setMaxWidth(225);
        modelButton.setMinWidth(0);
        modelButton.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        modelButton.setTooltip(new Tooltip("仅切换当前会话的模型（等同 /model <模型名>）；任务或子 Agent 运行中不切换"));
        refreshModelMenu();
        inputView.setModelSelector(modelButton);
        // 「回退」不再占输入框（2026-12-11 用户要求）：改为 /rewind 命令，无参打开回退选择器；双击 Esc 仍可用
        manager.setRewindOpener(h -> {
            if (javafx.application.Platform.isFxApplicationThread()) {
                com.minion.gui.dialog.RewindSelector.show(stage, manager, h);
            } else {
                javafx.application.Platform.runLater(() ->
                        com.minion.gui.dialog.RewindSelector.show(stage, manager, h));
            }
        });
        inputView.setAfterCommand(afterCommand);
        needsYouBadge = new NeedsYouBadge(this::openNeedsYouItem);
        Button taskButton=new Button("任务");
        taskButton.getStyleClass().add("workspace-top-action");
        taskButton.setGraphic(outlineIcon("M6 3h9v14H5V6z M7 8h6 M7 12h6"));
        taskButton.setTooltip(new Tooltip("主任务断点、子Agent、队列、上下文预算和旁支提问"));
        taskButton.setOnAction(e -> { SessionHandle h=manager.currentSession(); if(h!=null) new TaskDashboard(stage,manager,h).show(); });
        manager.autoStartIdeBridge();   // 路线图 T22：ide.bridge.enabled=true 时启动即监听（默认关，直接返回；新 / 旧界面一样）
        if (flow) {
            // 一体顶栏（路线图 T10）：徽标与侧栏折叠键 | 面包屑 + 紧凑页签 + Ctrl+K 入口 | 任务徽章、工作区开关、窗口三键
            root.setTop(buildUnifiedTopBar(tabs, taskButton, reportButton));
            right.getChildren().setAll(workspaceSplit);
        } else {
            tabsBar = new HBox(5, tabs, needsYouBadge, taskButton, reportButton);
            tabsBar.setAlignment(Pos.CENTER_LEFT);
            HBox.setHgrow(tabs, Priority.ALWAYS);
            tabsBar.getStyleClass().add("tabs-bar");
            tabs.getTabs().addListener((ListChangeListener<Tab>) c -> {
                boolean empty = tabs.getTabs().isEmpty();
                tabsBar.setVisible(!empty);
                tabsBar.setManaged(!empty);
            });
            // 启动时无页签（懒加载）；注册监听后立即同步一次初始可见性
            tabsBar.setVisible(!tabs.getTabs().isEmpty());
            tabsBar.setManaged(!tabs.getTabs().isEmpty());
            right.getChildren().setAll(tabsBar, workspaceSplit);
        }
        startNeedsYouMonitoring();
        setupMotionIntegration();

        // 右侧面板外包 StackPane：ConfirmSheet 遮罩与卡片挂其顶层（遮罩范围即右侧，不越分隔线）
        StackPane rightStack = new StackPane(right);
        ConfirmSheet.setHost(rightStack);
        // 工具提问弹窗显示期间隐藏运行状态指示器（防"等待用户操作"被误判为卡死），关闭后恢复
        confirmSheetVisibilityConsumer = showing -> Platform.runLater(() -> {
            if (motionDecorationsClosed) return;
            if (showing) runningIndicator.suspend(); else runningIndicator.resume();
            confirmSheetShowing = showing;
            syncMotionArbiterBlocking();
            updateBeamForCurrentSession();
        });
        ConfirmSheet.setVisibilityListener(confirmSheetVisibilityConsumer);

        // 外层侧栏分隔条与右侧报告分隔条互不影响。
        SplitPane center = SidebarSplit.create(sidebar, rightStack);
        sidebarSplit = center;
        sidebarPane = sidebar;
        if (flow) {
            // 侧栏折叠（一体顶栏的折叠键）：分隔条被用户拖离左边缘就算展开，并把最小宽度还回去
            center.getDividers().get(0).positionProperty().addListener((obs, ov, nv) -> {
                boolean collapsed = SidebarSplit.collapsed(nv.doubleValue());
                if (!collapsed && SidebarSplit.collapsed(ov.doubleValue())) sidebarDivider = -1;
                sidebar.setMinWidth(collapsed ? 0 : 180);
            });
        }
        sidebar.maxWidthProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(
                () -> Math.max(180, Math.min(420, center.getWidth() - 606)), center.widthProperty()));
        root.setCenter(center);

        // 注册 manager 监听（Tab 维护；内容与 Task 5 一致，含 clearChatPane）
        manager.addListener(new SessionManager.Listener() {
            @Override public void onSessionQueueChanged(SessionHandle h) {
                inputView.onQueueChanged(h);
            }
            @Override public void onIntentGuardSuggested(SessionHandle h, com.minion.core.agent.IntentGuardNotice notice) {
                if (inputView != null) inputView.onPlanSuggested(h, notice);   // 路线图 T16：输入舱上方的非阻塞建议条
            }
            @Override public void onSessionTitleChanged(SessionHandle h) {
                Platform.runLater(() -> {
                    updateTab(h);
                    refreshSidebar(); // 重命名后侧栏列表同步新标题（refresh 仅重建 cell，不触发回调，无通知循环）
                });
            }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                if(running){h.suppressArtifactAutoOpen=false;h.suppressBrowserAutoShow=false;}
                Platform.runLater(() -> {
                    updateTab(h);
                    refreshSidebar();
                });
                if (inputView != null) inputView.onRunningChanged(h, running); // 含只读状态的刷新：规划只管下一条任务
                // 仅当前激活会话反映到指示器（chatView 字段 FX 线程读写，统一 runLater 访问）
                Platform.runLater(() -> {
                    if (chatView != null && chatView.handle() == h) {
                        runningIndicator.setRunning(running);
                        runningIndicator.setCompressing(false); // 运行结束复位压缩态
                    }
                    syncTaskBadge();
                    syncMotionArbiterBlocking();
                    updateBeamForCurrentSession();
                });
            }
            @Override public void onSessionViewed(SessionHandle h) {
                Platform.runLater(() -> {
                    updateTab(h);
                    refreshSidebar();
                    updateBeamForCurrentSession();
                });
            }
            @Override public void onExternalWaitChanged(SessionHandle h, String jobId) {
                Platform.runLater(()->{if(chatView!=null&&chatView.handle()==h)runningIndicator.setExternalWait(jobId!=null);updateBeamForCurrentSession();});
            }
            @Override public void onCompressingChanged(SessionHandle h, boolean compressing) {
                if (inputView != null) inputView.setCompressing(h, compressing);
                Platform.runLater(() -> {
                    if (chatView != null && chatView.handle() == h) { // 仅当前激活会话
                        runningIndicator.setCompressing(compressing);
                    }
                });
            }
            @Override public void onRetryProgress(SessionHandle h, RetryProgress p) {
                Platform.runLater(() -> {
                    if (chatView != null && chatView.handle() == h) { // 仅当前激活会话
                        runningIndicator.setRetryProgress(p);
                    }
                });
            }
            // 遥测条（路线图 T03）：相位与活动来自真实信号；正文增量在模型回调线程上只累加采样，每秒读一次
            @Override public void onSessionActivity(SessionHandle h, String activity) {
                Platform.runLater(() -> { if (chatView != null && chatView.handle() == h) runningIndicator.setActivity(activity); });
            }
            @Override public void onSessionPhase(SessionHandle h, String phase) {
                Platform.runLater(() -> { if (chatView != null && chatView.handle() == h) runningIndicator.setPhase(phase); });
            }
            @Override public void onSessionOutputDelta(SessionHandle h, String delta) {
                if (chatView != null && chatView.handle() == h) runningIndicator.onOutputDelta(delta);
            }
            @Override public void onContextStatsChanged(SessionHandle h, int used, int max) {
                if (inputView != null) inputView.onContextStats(h, used, max);
            }
            @Override public void onContextItemsChanged(SessionHandle h) {
                // 路线图 T17：固定 / 取消固定 / 折叠之后刷新上下文浮层里的两行
                if (inputView != null) Platform.runLater(() -> inputView.onContextItems(h));
            }
            @Override public void onIdeConnectionChanged(boolean connected, String ideName) {
                // 路线图 T22：桥接线程上的回调，切回 FX 线程再碰界面
                Platform.runLater(() -> { updateIdeLight(); if (inputView != null) inputView.onIdeConnection(manager.currentSession(), connected); });
            }
            @Override public void onIdeSelectionChanged(com.minion.core.bridge.IdeBridge.Selection selection) {
                // 路线图 T22：IDE 推送来的当前选区 → 输入舱上方的被动提示（点“插入”才进输入舱）
                if (inputView != null) Platform.runLater(() -> inputView.onIdeSelection(manager.currentSession(), selection));
            }
            @Override public void onArtifactCreated(SessionHandle h, String path) {
                Platform.runLater(() -> {
                    if (chatView != null && com.minion.gui.artifact.ArtifactSelection.sameOwner(chatView.handle(),manager.currentSession(),h)&&!h.deleted) {
                        updateReportButton(h);
                        workspaceDock.setSession(h);
                        artifactPreview.setArtifacts(com.minion.gui.artifact.ArtifactSelection.ordered(h.session));
                        com.minion.core.agent.GeneratedArtifact item=com.minion.gui.artifact.ArtifactSelection.find(h.session,path);
                        String preferred=com.minion.gui.artifact.ArtifactSelection.preferred(h.session);
                        if(!h.suppressArtifactAutoOpen
                                &&com.minion.gui.artifact.ArtifactSelection.autoOpenable(item)
                                &&preferred!=null&&preferred.equals(path)
                                &&artifactPreview.followsNewArtifacts())
                            openArtifactPreview(h,path,true);
                    }
                });
            }
            @Override public void onSessionAskChanged(SessionHandle h, boolean asking, String question) {
                if (inputView != null) inputView.onAskChanged(h, asking, question);
                // AskUserQuestion 挂起等待回答期间会话 running 仍为 true（AgentLoop 阻塞等待），
                // 齿轮指示器会误显示"正在加载"；挂起时隐藏（保留运行态），回答完成/中断后恢复（同 ConfirmSheet 先例）
                Platform.runLater(() -> {
                    if (chatView != null && chatView.handle() == h) { // 仅当前激活会话
                        if (asking) runningIndicator.suspend();
                        else runningIndicator.resume();
                    }
                    if (UiStyle.isModern()) {
                        updateTab(h);
                        refreshSidebar();
                    }
                    syncMotionArbiterBlocking();
                    updateBeamForCurrentSession();
                });
            }
            @Override public void onSessionActivated(SessionHandle h) {
                Platform.runLater(() -> {
                    refreshSessionMarksOnly();
                    syncMotionArbiterBlocking();
                    updateBeamForCurrentSession();
                    if (taskCapsule != null) syncTaskCapsuleFromStrip();
                    hideChatFind();
                    if(h.deleted || manager.currentSession()!=h)return;
                    if(projectSidebar!=null)projectSidebar.reveal(h);
                    synchronizingTabs=true;
                    try {
                        if (!openedIds.contains(h)) {
                            openedIds.add(h);
                            addTab(h);
                        } else {
                            updateTab(h);
                        }
                        selectTab(h);
                    } finally {
                        synchronizingTabs=false;
                    }
                    inputView.refreshDockStatus();
                    refreshModelMenu();
                    closeArtifactPreview(); // 预览属于原会话；新会话可通过“成果”再次打开
                    workspaceDock.clear();
                    updateReportButton(h);
                    if (chatView != null) chatView.rememberVvalue(chatScroll.getVvalue()); // 切走前记滚动位置
                    TranscriptView cached = viewCache.get(h);
                    if (cached != null) {
                        // 缓存命中：不重建消息区，只增量重放上次绑定后的新事件（毫秒级），恢复滚动位置
                        chatView = cached;
                        chatView.bind(true);
                        chatScroll.setContent(chatView.node());
                        chatScroll.setVvalue(chatView.savedVvalue());
                        if (inputView != null) inputView.bindSession(h);
                        refreshSidebar(); // 激活即刷新该会话相对时间（不停留切换前旧值）
                        syncRunningIndicator(h);
                    runningIndicator.setExternalWait(h.externalJob!=null); // 切会话：按新会话运行态刷新指示器
                        runningIndicator.setCompressing(false); // 切会话复位压缩态（压缩事件按会话隔离）
                        return;
                    }
                    chatView = TranscriptView.forSession(h, MinionApp.config());
                    // 路线图 T22：对话里“路径:行号”的链接，IDE 已连接时直接在 VS Code 里跳到那一行；否则照旧用系统默认程序打开
                    chatView.setFileLinkHandler(href->{if(manager.currentSession()==h)openFileLink(h,href);},
                            href->fileLinks.menu(sessionFileLink(h,href),path->openArtifactPreview(h,path.toString())));
                    chatView.setOpenArtifactArchive(() -> {
                        if(manager.currentSession()!=h || h.deleted) return;
                        openArtifactPreview(h, null);
                        artifactPreview.showArtifactIndex();
                    });
                    // 交付物卡的三个操作：预览走右侧工作区（沿用会话归属校验），打开与定位走本地文件链接通道
                    chatView.setDeliverableActions(path->openArtifactPreview(h,path),
                            path->fileLinks.open(path),path->fileLinks.reveal(path));
                    // 回复下方的“本轮变更”折叠条（路线图 T08）：后台按会话检查点取数；点开一行看对照，对照弹窗里可还原
                    chatView.setTurnChanges((owner, since, until, done) -> loadTurnChanges(owner, since, until, done),
                            change -> showTurnChange(h, change));
                    // 路线图 T17：时间轴里右键工具行折叠该条输出（只改这一条历史消息，原文落盘可再读）
                    chatView.setPruneAction(callId -> { if (manager.currentSession()==h && !h.deleted) manager.pruneToolOutput(h, callId); });
                    viewCache.put(h, chatView);
                    chatView.setScrollBottomRequest(() -> {
                        policy.forceFollow();
                        Platform.runLater(() -> chatScroll.setVvalue(1.0)); // 布局完成后置底
                    });
                    // 截断保活补偿：头部段被删 → 内容变矮，vvalue（归一化）不变时视口绝对位置下移。
                    // 双 runLater 等布局跑完再读高度（layoutBounds 是布局缓存，删除后未布局仍返回旧值）；
                    // 贴底（v=1）时公式自然收敛 1.0，无需分支。
                    chatView.setTrimListener(removedH -> Platform.runLater(() -> Platform.runLater(() -> {
                        Node content = chatScroll.getContent();
                        double viewport = chatScroll.getViewportBounds().getHeight();
                        double hNow = content != null ? content.getLayoutBounds().getHeight() : 0;
                        double hOld = hNow + removedH;              // 截断前内容高度
                        double scrollableOld = hOld - viewport;     // 截断前可滚动行程
                        double scrollableNew = hNow - viewport;     // 截断后可滚动行程
                        if (scrollableOld <= 0 || scrollableNew <= 0) return;
                        double v = chatScroll.getVvalue();
                        double v2 = v * scrollableOld / scrollableNew; // 视口顶部绝对位置守恒
                        chatScroll.setVvalue(Math.max(0.0, Math.min(1.0, v2)));
                    })));
                    chatView.bind(true);
                    chatScroll.setContent(chatView.node());
                    if (inputView != null) inputView.bindSession(h);
                    refreshSidebar(); // 激活即刷新该会话相对时间（不停留切换前旧值）
                    syncRunningIndicator(h);
                    runningIndicator.setExternalWait(h.externalJob!=null); // 切会话：按新会话运行态刷新指示器
                    runningIndicator.setCompressing(false); // 切会话复位压缩态（压缩事件按会话隔离）
                });
            }
            @Override public void onWorkspaceChanged() {
                Platform.runLater(() -> {
                    clearChatPane();
                    viewCache.clear(); // 工作空间切换：不跨空间残留缓存视图；openedIds 保留（页签与空间无关）
                    wsList.refresh();
                    refreshSidebar();
                    refreshModelMenu();        // 模型与对话权限都跟着工作空间的会话走
                    inputView.refreshDockStatus();
                    refreshCrumb();
                    refreshWelcome();
                });
            }
            @Override public void onSessionDeleted(SessionHandle h) {
                Platform.runLater(() -> {
                    removeTab(h);
                    openedIds.remove(h);
                    viewCache.remove(h); // 死页签清理（幂等：与 SessionListView.onDeleted 回调共存）
                    if (chatView != null && chatView.handle() == h) clearChatPane();
                });
            }
            /** W14：用户点了气泡通知——对话已由 SessionManager 打开，这里把主窗口提到前面（最小化了就还原） */
            @Override public void onNotificationClicked(SessionHandle h) {
                Platform.runLater(() -> {
                    if (stage.isIconified()) stage.setIconified(false);
                    stage.toFront();
                });
            }
            @Override public void onError(String message) {
                Platform.runLater(() -> {
                    if (chatView != null) chatView.appendSystemLine(message);
                    System.err.println("[minion] " + message);
                });
            }
        });

        Scene scene = new Scene(frame);
        scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
        Theme.applyUiFont(frame);   // ui.font.family 配了就覆盖样式表默认字体栈（2026-12-03）
        stage.setScene(scene);

        // §10.1 快捷键注册表驱动（keybindings.json 可覆盖；切片 34）：
        // Ctrl+T/B 任务与后台面板、Ctrl+O 转录、Alt+T 思考开关、Shift+Tab 权限模式循环、
        // Alt+P 模型选择（提示经 /model）、Ctrl+R 历史搜索（提示经 /resume）；Esc 序列独立处理；
        // Ctrl+K 命令面板（路线图 T10）、Ctrl+N 新建对话（选项目）不需要活动会话
        scene.addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED, e -> {
            if(chatFindBar.isVisible()&&e.getCode()==javafx.scene.input.KeyCode.ESCAPE
                    &&(globalSearch==null||!globalSearch.isShowing())
                    &&(palette==null||!palette.isShowing())){
                e.consume();hideChatFind();return;
            }
            String action = manager.keyBindings().match(e.isControlDown(), e.isAltDown(),
                    e.isShiftDown(), e.getCode().getName().toLowerCase());
            if ("global_search".equals(action)) {
                e.consume();
                if (globalSearch != null && globalSearch.isShowing()) globalSearch.hide();
                else showGlobalSearch();
                return;
            }
            if (globalSearch != null && globalSearch.isShowing()) {
                if (globalSearch.handle(e)) e.consume();
                return;
            }
            if ("command_palette".equals(action)) {
                // 两种对话界面都可用：classic 顶栏没有面板入口，加 flowUi 判断会让 classic 用户彻底失去面板
                e.consume();
                if (palette.isShowing()) palette.hide(); else showPalette();
                return;
            }
            if ("quick_open".equals(action)) {
                if(!flowUi)return;
                e.consume();
                if (palette.isShowing()) palette.hide(); else showPalette();
                return;
            }
            if (palette.isShowing()) {
                // 面板打开期间：上下键/回车/Esc 归面板，其余按键不触发主窗口快捷键（含双击 Esc 回退）
                if (palette.handle(e)) e.consume();
                return;
            }
            if ("chat_find".equals(action)) {
                // 排在全局搜索与命令面板之后：它们显示着的时候 Ctrl+F 不抢走焦点
                if(!flowUi)return;
                e.consume();
                showChatFind();
                return;
            }
            if ("new_session".equals(action)) {
                e.consume();
                if (projectSidebar != null) projectSidebar.showNewConversationMenu();
                return;
            }
            // 只吞主窗口真的处理的动作。以前凡是注册表认得的组合键一律 consume：Ctrl+Z 撤销、Ctrl+Shift+C 复制、
            // Ctrl+Home/End 滚动被吞掉却什么也不做（输入框无法撤销）；Esc（注册为 interrupt）也在这一步被吞，
            // 输入框里“Esc 终止当前运行”和下面的双击 Esc 回退都收不到（2026-12-02 审查）
            if (handlesRegisteredAction(action)) {
                SessionHandle h = manager.currentSession();
                if (h == null) return;
                // 查找框里 Shift+Tab 是普通的焦点移动，不能顺手改写全局权限（那还会落盘）
                if ("permission_mode_cycle".equals(action) && chatFindBar.isVisible()) return;
                e.consume();
                if ("task_panel".equals(action) || "background_panel".equals(action)) {
                    new TaskDashboard(stage, manager, h).show();
                } else if ("transcript_toggle".equals(action)) {
                    manager.dispatchCommand(h, "/verbose");
                } else if ("thinking_toggle".equals(action)) {
                    manager.toggleThinking();
                } else if ("permission_mode_cycle".equals(action)) {
                    h.controller.onSystem("权限模式循环: " + manager.cyclePermissionMode());
                    afterCommand.run(); // 自动审批开着时下拉显示的级别由全局模式反推，Shift+Tab 换了模式要跟着刷新
                } else if ("model_select".equals(action)) {
                    manager.dispatchCommand(h, "/model");
                } else if ("history_search".equals(action)) {
                    manager.dispatchCommand(h, "/resume");
                }
                return;
            }
            // §9.3 双击 Esc（400ms 内两次）= Rewind 选择器
            if (e.getCode() == javafx.scene.input.KeyCode.ESCAPE) {
                long now = System.currentTimeMillis();
                if (now - lastEscAt < 400) {
                    e.consume();
                    SessionHandle h = manager.currentSession();
                    if (h != null) com.minion.gui.dialog.RewindSelector.show(stage, manager, h);
                    lastEscAt = 0;
                } else {
                    lastEscAt = now;
                }
            }
        });

        // 系统关闭事件（Alt+F4/任务栏关闭）与自绘 ✕ 共用 confirmClose
        stage.setOnCloseRequest(e -> {
            e.consume(); // 统一走 confirmClose（stage.close() 不触发 onCloseRequest，须自行 close）
            confirmClose();
        });

        ResizeHelper.attach(stage, frame); // 无边框窗口边缘/四角缩放

        stage.show();
        // 物理 Esc 急停的钩子只在「计算机使用」插件启用时才装（见 syncPhysicalEsc）；设置里一开一关跟着装卸，不用重启
        com.minion.core.tools.plugin.ToolPluginManager escPlugins = manager.plugins();
        if (escPlugins != null) escPlugins.addListener(physicalEscSync);
        syncPhysicalEsc();
        // FX8 lays out an undecorated window at its actual scene width after show().
        // Set the initial pixel width once; resizing and user drags remain independent.
        Platform.runLater(() -> {
            double width = center.getWidth();
            if (width > 0) center.setDividerPositions(SidebarSplit.defaultSidebarWidth(width) / width);
        });
        WindowsTaskbar.install(stage);
    }

    private void configureWelcome() {
        placeholder.getStyleClass().add("workbench-welcome");
        StackPane mark = new StackPane(outlineIcon("M10 1l2.5 6.5L19 10l-6.5 2.5L10 19l-2.5-6.5L1 10l6.5-2.5z"));
        mark.getStyleClass().add("welcome-mark");
        mark.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        Label eyebrow = new Label("MINION 工作台");
        eyebrow.getStyleClass().add("welcome-eyebrow");
        Label title = new Label("今天想处理什么？");
        title.getStyleClass().add("welcome-title");
        Label subtitle = new Label();
        subtitle.getStyleClass().add("welcome-description");
        welcomeDescription = subtitle;
        refreshWelcome(); // 写明当前项目：无会话时直接输入 = 在这个项目里新建对话
        subtitle.setWrapText(true);
        subtitle.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        Button start = new Button("＋ 新建对话");
        start.getStyleClass().add("welcome-start");
        start.setOnAction(e -> projectSidebar.newConversationMenu(start)); // 与侧栏顶部按钮同一套：多项目时弹清单
        VBox copy = new VBox(10, mark, eyebrow, title, subtitle, start);
        copy.setAlignment(Pos.CENTER);
        copy.setMaxWidth(410);
        placeholder.getChildren().setAll(copy);
        // 垂直居中：ScrollPane fitToHeight 对作为内容的 StackPane 不稳定生效（内容按 pref 高度
        // 顶对齐，欢迎块偏上）；直接绑定视口高度，StackPane 拉满后在几何中心摆放内容
        placeholder.minHeightProperty().bind(chatScroll.heightProperty());
    }

    /** 欢迎页副标题随当前项目变化（切换工作空间后欢迎页重新出现时文案要对） */
    private void refreshWelcome() {
        if (welcomeDescription == null) return;
        welcomeDescription.setText("当前项目「" + com.minion.gui.session.ProjectPicker.displayName(manager.workspaces().currentName())
                + "」。在下方输入任务会在这个项目里新建对话，也可以从左侧继续已有对话。");
    }

    private static javafx.scene.shape.SVGPath outlineIcon(String data) {
        javafx.scene.shape.SVGPath icon = new javafx.scene.shape.SVGPath();
        icon.setContent(data);
        icon.getStyleClass().add("workbench-outline-icon");
        return icon;
    }

    /** Ctrl+K 命令面板打开时直接列出的最近会话数；更早的会话只在检索时出现 */
    private static final int PALETTE_RECENT_SESSIONS = 6;
    /** 命令面板列出的近期产物数 */
    private static final int PALETTE_RECENT_ARTIFACTS = 8;

    /** Ctrl+K 命令面板（路线图 T10）：打开时现组装条目——会话、命令、主题、模型、近期产物。
     *  没有活动会话时会话相关的命令、模型、产物不出现，主题与会话切换照常可用。 */
    private void showPalette() {
        if (globalSearch != null && globalSearch.isShowing()) globalSearch.hide();
        List<com.minion.gui.command.PaletteModel.Item> items = new ArrayList<com.minion.gui.command.PaletteModel.Item>();
        SessionHandle current = manager.currentSession();
        boolean live = current != null && !current.deleted;
        int recent = 0;
        for (SessionHandle h : manager.sessions()) {
            if (h == current) continue;   // 当前对话不需要“切换到”
            final SessionHandle target = h;
            String state = h.running ? "运行中" : h.workspaceName;
            items.add(new com.minion.gui.command.PaletteModel.Item("会话",
                    h.title == null ? "(新会话)" : h.title, state,
                    () -> manager.openSessionAcrossProjects(target, null), recent++ < PALETTE_RECENT_SESSIONS));
        }
        if (live) {
            for (String[] command : com.minion.gui.command.CommandDispatcher.helpCatalog())
                items.add(new com.minion.gui.command.PaletteModel.Item("命令", command[0], command[1],
                        () -> {
                            if (current.deleted) return;
                            manager.dispatchCommand(current, command[0]);
                            afterCommand.run(); // 面板执行 /plan、/auto、/model 等不经过输入框，这里补一次刷新
                        }));
        }
        for (Theme.Variant variant : Theme.Variant.values())
            items.add(new com.minion.gui.command.PaletteModel.Item("主题", variant.label,
                    variant.id + (Theme.activeId().equals(variant.id) ? "（当前）" : ""), () -> applyTheme(variant.id)));
        items.add(new com.minion.gui.command.PaletteModel.Item("搜索", "跨会话全文搜索",
                manager.keyBindings().shortcutOf("global_search"), this::showGlobalSearch));
        if(live)items.add(new com.minion.gui.command.PaletteModel.Item("搜索","搜索项目源码",
                "ripgrep · 双击结果打开行",()->com.minion.gui.dialog.ProjectSearchDialog.show(
                        stage,manager::currentSession,path->openArtifactPreview(manager.currentSession(),path)),false));
        if (!live) {
            palette.show(items);
            return;
        }
        ModelConfig selected = manager.modelForSession(current);
        for (ModelConfig model : manager.models().list()) {
            final String name = model.displayName;
            boolean currentModel = selected != null && name.equals(selected.displayName);
            // 走 /model 命令：与手输同一条路，成功或被拒（任务运行中）都在对话里回一句
            items.add(new com.minion.gui.command.PaletteModel.Item("模型", name + (currentModel ? "（当前）" : ""),
                    "切换当前会话的模型", () -> {
                        if (current.deleted) return;
                        manager.dispatchCommand(current, "/model " + name);
                        afterCommand.run();
                    }));
        }
        int artifacts = 0;
        for (com.minion.core.agent.GeneratedArtifact artifact : com.minion.gui.artifact.ArtifactSelection.ordered(current.session)) {
            if (artifacts++ >= PALETTE_RECENT_ARTIFACTS) break;
            java.io.File file = new java.io.File(artifact.path);
            items.add(new com.minion.gui.command.PaletteModel.Item("产物", file.getName(), file.getParent(),
                    () -> openArtifactPreview(current, artifact.path)));
        }
        palette.show(items);
        if(live&&current.loop!=null){
            final SessionHandle owner=current;
            final String root=current.loop.workspace().workDir();
            java.util.List<Suggestion> immediate=quickFiles.listStaleOk(root);
            if(immediate!=null)appendQuickFiles(owner,root,immediate);
            final boolean hadImmediate=immediate!=null;
            if(immediate==null||!quickFiles.isFresh(root))manager.background(()->{
                java.util.List<Suggestion> found=quickFiles.load(root);
                if(hadImmediate)return;
                Platform.runLater(()->{
                    if(!palette.isShowing()||manager.currentSession()!=owner)return;
                    appendQuickFiles(owner,root,found);
                });
            });
        }
    }

    private void appendQuickFiles(SessionHandle owner,String root,List<Suggestion> found){
        java.util.List<com.minion.gui.command.PaletteModel.Item> extra=
                new ArrayList<com.minion.gui.command.PaletteModel.Item>();
        int count=0;
        java.util.Set<String> seen=new java.util.HashSet<String>();
        for(Suggestion file:found){
            if(!seen.add(file.label))continue;
            if(count++>=5000)break;
            extra.add(new com.minion.gui.command.PaletteModel.Item(
                    "文件",file.label,"项目文件",
                    ()->openArtifactPreview(owner,java.nio.file.Paths.get(root,file.label).toString()),false));
        }
        palette.appendItems(extra);
    }

    private void showGlobalSearch() {
        if (palette != null && palette.isShowing()) palette.hide();
        if (globalSearch != null) globalSearch.show();
    }

    private void showChatFind(){
        String current=chatFindInput.getText()==null?"":chatFindInput.getText().trim();
        if(chatFindBar.isVisible()&&!current.isEmpty()&&current.equals(chatFindQuery)){
            performChatFind(true);
            return;
        }
        chatFindBar.setVisible(true);chatFindBar.setManaged(true);
        chatFindInput.requestFocus();chatFindInput.selectAll();
        performChatFind(false);
    }
    private void hideChatFind(){
        boolean findHadFocus=chatFindInput.isFocused();
        chatFindBar.setVisible(false);chatFindBar.setManaged(false);
        if(lastChatFindHit!=null)lastChatFindHit.getStyleClass().remove("search-hit");
        lastChatFindHit=null;chatFindHits.clear();chatFindIndex=-1;chatFindQuery="";chatFindStatus.setText("");
        // 焦点不能留在已经隐藏的输入框上（留在那里时按键没人响应）
        if(findHadFocus&&inputView!=null)inputView.focusInput();
    }
    private void performChatFind(boolean next){
        String query=chatFindInput.getText()==null?"":chatFindInput.getText().trim();
        if(query.isEmpty()){chatFindStatus.setText("输入关键词");return;}
        if(lastChatFindHit!=null)lastChatFindHit.getStyleClass().remove("search-hit");
        if(!query.equals(chatFindQuery)){
            chatFindQuery=query;chatFindHits.clear();chatFindIndex=-1;
            if(chatScroll.getContent()!=null)findTextNodes(chatScroll.getContent(),query,chatFindHits);
        }
        if(chatFindHits.isEmpty()){chatFindStatus.setText("未找到");return;}
        chatFindIndex=next?(chatFindIndex+1)%chatFindHits.size():Math.max(0,chatFindIndex);
        Node hit=chatFindHits.get(chatFindIndex);
        lastChatFindHit=hit;
        double y=0;for(Node node=hit;node!=null&&node!=chatScroll.getContent();node=node.getParent())y+=node.getLayoutY();
        double scrollable=Math.max(1,chatScroll.getContent().getLayoutBounds().getHeight()-chatScroll.getViewportBounds().getHeight());
        chatScroll.setVvalue(Math.max(0,Math.min(1,(y-24)/scrollable)));
        hit.getStyleClass().add("search-hit");
        chatFindStatus.setText("第 "+(chatFindIndex+1)+" / "+chatFindHits.size()+" 条");
        javafx.animation.PauseTransition clear=new javafx.animation.PauseTransition(Duration.seconds(1.6));
        clear.setOnFinished(e->{if(hit==lastChatFindHit)hit.getStyleClass().remove("search-hit");});
        clear.play();
    }

    private void openGlobalSearchResult(com.minion.core.storage.GlobalSessionSearch.Result result) {
        if (result == null) return;
        SessionHandle target = manager.findSession(result.workspaceName, result.sessionId);
        if (target == null) {
            Alert alert = new Alert(Alert.AlertType.INFORMATION,
                    "会话已删除或项目不可用，无法打开这条搜索结果。", ButtonType.OK);
            alert.initOwner(stage);
            alert.setHeaderText(null);
            Theme.style(alert);
            alert.show();
            return;
        }
        manager.openSessionAcrossProjects(target, feedback -> {
            if (feedback != null && !feedback.isEmpty() && !feedback.startsWith("正在打开")) {
                Platform.runLater(() -> {
                    if (chatView != null && chatView.handle() == target)
                        chatView.appendSystemLine("打开搜索结果失败：" + feedback);
                });
                return;
            }
            if (feedback != null && feedback.startsWith("正在打开")) return;
            Platform.runLater(() -> {
                if (manager.currentSession() != target || chatView == null) return;
                if (result.artifact && result.anchorText != null
                        && !result.anchorText.trim().isEmpty()) {
                    openArtifactPreview(target, result.anchorText);
                    return;
                }
                String anchor = result.anchorText == null || result.anchorText.trim().isEmpty()
                        ? result.snippet : result.anchorText;
                boolean found = chatView.focusText(anchor);
                String query = anchor;
                if (!found && result.snippet != null && !result.snippet.trim().isEmpty()) {
                    query = result.snippet;
                    found = chatView.focusText(query);
                }
                final boolean located = found;
                final String finalQuery = query;
                Platform.runLater(() -> Platform.runLater(() ->
                        scrollTranscriptToText(finalQuery, located, result)));
            });
        });
    }

    private void scrollTranscriptToText(String query, boolean found,
                                        com.minion.core.storage.GlobalSessionSearch.Result result) {
        Node content = chatScroll == null ? null : chatScroll.getContent();
        Node hit = found && content != null ? findTextNode(content, query) : null;
        if (hit == null) {
            if (chatView != null) chatView.appendSystemLine("已在「"
                    + (result.title == null ? result.sessionId : result.title)
                    + "」打开；目标消息不在当前加载分页，可用会话内查找继续定位。");
            return;
        }
        Node row = hit;
        while (row.getParent() != null && row.getParent() != content) row = row.getParent();
        double viewport = chatScroll.getViewportBounds().getHeight();
        double height = content.getLayoutBounds().getHeight();
        double scrollable = height - viewport;
        if (scrollable > 0) {
            double y = 0;
            for (Node node = row; node != content && node != null; node = node.getParent())
                y += node.getLayoutY();
            chatScroll.setVvalue(Math.max(0, Math.min(1, (y - 24) / scrollable)));
        }
        hit.getStyleClass().add("search-hit");
        PauseTransition clear = new PauseTransition(Duration.seconds(1.6));
        clear.setOnFinished(event -> hit.getStyleClass().remove("search-hit"));
        clear.play();
    }

    static Node findTextNode(Node root, String query) {
        if (root == null || query == null || query.trim().isEmpty()) return null;
        String needle = java.text.Normalizer.normalize(query, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (needle.isEmpty()) return null;
        String text = null;
        if (root instanceof javafx.scene.control.Labeled)
            text = ((javafx.scene.control.Labeled) root).getText();
        else if (root instanceof javafx.scene.control.TextInputControl)
            text = ((javafx.scene.control.TextInputControl) root).getText();
        else if (root instanceof javafx.scene.text.Text)
            text = ((javafx.scene.text.Text) root).getText();
        else if (root instanceof javafx.scene.text.TextFlow) {
            StringBuilder joined = new StringBuilder();
            collectDisplayedText(root, joined);
            text = joined.toString();
        }
        if (text != null) {
            String normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                    .toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
            if (normalized.contains(needle)) return root;
        }
        if (root instanceof javafx.scene.Parent)
            for (Node child : ((javafx.scene.Parent) root).getChildrenUnmodifiable()) {
                Node found = findTextNode(child, query);
                if (found != null) return found;
            }
        return null;
    }

    static void findTextNodes(Node root,String query,List<Node> out){
        if(root==null||query==null||query.trim().isEmpty())return;
        String needle=java.text.Normalizer.normalize(query,java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+"," ").trim();
        if(needle.isEmpty())return;
        String text=null;
        if(root instanceof javafx.scene.control.Labeled)
            text=((javafx.scene.control.Labeled)root).getText();
        else if(root instanceof javafx.scene.control.TextInputControl)
            text=((javafx.scene.control.TextInputControl)root).getText();
        else if(root instanceof javafx.scene.text.Text)
            text=((javafx.scene.text.Text)root).getText();
        else if(root instanceof javafx.scene.text.TextFlow){
            StringBuilder joined=new StringBuilder();collectDisplayedText(root,joined);text=joined.toString();
        }
        if(text!=null){
            String normalized=java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC)
                    .toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+"," ");
            if(normalized.contains(needle)){out.add(root);return;}
        }
        if(root instanceof javafx.scene.Parent)
            for(Node child:((javafx.scene.Parent)root).getChildrenUnmodifiable())findTextNodes(child,query,out);
    }

    private static void collectDisplayedText(Node node, StringBuilder out) {
        if (node == null) return;
        if (node instanceof javafx.scene.text.Text) {
            String text = ((javafx.scene.text.Text) node).getText();
            if (text != null) out.append(text);
        } else if (node instanceof javafx.scene.control.Labeled) {
            String text = ((javafx.scene.control.Labeled) node).getText();
            if (text != null) out.append(text);
        } else if (node instanceof javafx.scene.control.TextInputControl) {
            String text = ((javafx.scene.control.TextInputControl) node).getText();
            if (text != null) out.append(text);
        }
        if (node instanceof javafx.scene.Parent)
            for (Node child : ((javafx.scene.Parent) node).getChildrenUnmodifiable())
                collectDisplayedText(child, out);
    }

    /** 切换主题并落盘（ui.theme）：modern 开启径向试点时走 08 扩散过渡，其余立即换肤；之后新开的窗口随之 */
    private void applyTheme(String id) {
        if (id != null && id.equals(Theme.activeId())) return;
        final Runnable apply = new Runnable() {
            @Override public void run() {
                MinionApp.config().set("ui.theme", id);
                Theme.applyTree(frameRoot, id);
            }
        };
        if (UiStyle.isModern() && UiConfig.radialThemeEnabled() && !Motion.reduced()
                && !MotionArbiter.getInstance().isApprovalBlocking()
                && !MotionArbiter.getInstance().isBrowserActionActive()) {
            double[] point = currentMouseScenePoint();
            Node target = root != null ? root : frameRoot;
            RadialThemeTransition.run(target, point[0], point[1], 320, apply);
        } else {
            apply.run();
        }
    }

    /** 当前鼠标位置转为 scene 坐标（失败回 NaN，由 RadialThemeTransition 回退节点中心）。 */
    private double[] currentMouseScenePoint() {
        try {
            java.awt.Point pointer = java.awt.MouseInfo.getPointerInfo() != null
                    ? java.awt.MouseInfo.getPointerInfo().getLocation() : null;
            if (pointer != null && root != null && root.getScene() != null) {
                javafx.geometry.Point2D local = root.screenToLocal(pointer.getX(), pointer.getY());
                if (local != null) {
                    javafx.geometry.Point2D inScene = root.localToScene(local);
                    return new double[]{inScene.getX(), inScene.getY()};
                }
            }
        } catch (Throwable ignored) { }
        return new double[]{Double.NaN, Double.NaN};
    }

    /** 本轮文件变更（路线图 T08）：后台按会话检查点目录取数，回到 FX 线程交给折叠条；取不到就不显示 */
    private void loadTurnChanges(final SessionHandle h, final long since, final long until,
                                 final java.util.function.Consumer<List<com.minion.core.checkpoint.TurnChanges.FileChange>> done) {
        if (h.deleted || h.loop == null || h.session == null) return;
        final java.nio.file.Path workDir = java.nio.file.Paths.get(h.loop.workspace().workDir());
        final String sessionId = h.session.id;
        manager.background(() -> {
            final List<com.minion.core.checkpoint.TurnChanges.FileChange> found;
            try {
                found = com.minion.core.checkpoint.TurnChanges.load(workDir, sessionId, since, until);
            } catch (Exception unavailable) {
                return;
            }
            Platform.runLater(() -> done.accept(found));
        });
    }

    /** 点“本轮变更”里的一行：本轮开始前 → 当前文件的对照；当前文件就是这一轮的结果时，弹窗里带还原按钮 */
    private void showTurnChange(final SessionHandle h, final com.minion.core.checkpoint.TurnChanges.FileChange change) {
        if (h.deleted || h.loop == null) return;
        final com.minion.core.checkpoint.CheckpointStore store =
                com.minion.core.checkpoint.TurnChanges.store(java.nio.file.Paths.get(h.loop.workspace().workDir()), h.session.id);
        final java.nio.file.Path target = java.nio.file.Paths.get(change.target);
        String note = !change.existed ? "本轮新建的文件；还原 = 删除它。"
                : change.binary ? "不是文本文件，或超过 2 MB，不做文本对照。"
                : change.isCurrent() ? "对照的是磁盘上的当前文件。"
                : "这一轮之后文件又被写过：这里对照的是当时的结果，不能从这里还原。";
        javafx.stage.Window[] window = new javafx.stage.Window[1];
        if (change.isCurrent()) {
            Button restore = new Button(change.existed ? "还原到本轮之前" : "删除这个本轮新建的文件");
            restore.getStyleClass().add("btn-ghost");
            restore.setOnAction(e -> {
                if (window[0] != null) window[0].hide();   // 确认卡出现在主窗口：先让出视线
                stage.toFront();
                confirmRestore(h, store, change);
            });
            window[0] = DiffDialog.show(stage, "本轮变更 · " + change.path,
                    change.existed ? "本轮开始前（检查点 " + change.checkpointId + "）" : "（文件不存在）", "当前文件",
                    () -> beforeImage(store, change.checkpointId),
                    () -> java.nio.file.Files.isRegularFile(target)
                            ? java.nio.file.Files.readAllBytes(target) : new byte[0],
                    note, restore);
        } else {
            DiffDialog.show(stage, "本轮变更 · " + change.path,
                    "本轮开始前（检查点 " + change.checkpointId + "）", "这一轮结束时的样子",
                    () -> beforeImage(store, change.checkpointId), () -> beforeImage(store, change.afterCheckpointId),
                    note, null);
        }
    }

    /** 某个检查点的旧镜像（文件当时不存在则是空内容） */
    private static byte[] beforeImage(com.minion.core.checkpoint.CheckpointStore store, String checkpointId) throws Exception {
        com.minion.core.checkpoint.CheckpointStore.Entry entry = store.get(checkpointId);
        if (!entry.existed || entry.dataFile == null || entry.dataFile.isEmpty()) return new byte[0];
        java.nio.file.Path image = store.root().resolve(entry.dataFile);
        return java.nio.file.Files.isRegularFile(image) ? java.nio.file.Files.readAllBytes(image) : null;
    }

    /** 单文件回滚（路线图 T08）：先预检（当前版本必须是检查点登记的版本），再弹确认卡，同意后才还原；还原前自动备份 */
    private void confirmRestore(final SessionHandle h, final com.minion.core.checkpoint.CheckpointStore store,
                                final com.minion.core.checkpoint.TurnChanges.FileChange change) {
        manager.background(() -> {
            final String reason;
            try {
                reason = store.preflightSingle(change.checkpointId);
            } catch (final Exception failed) {
                Platform.runLater(() -> { if (!h.deleted) h.controller.onSystem("无法还原 " + change.path + "：" + failed.getMessage()); });
                return;
            }
            Platform.runLater(() -> {
                if (h.deleted) return;
                if (reason != null) {
                    h.controller.onSystem("不能还原 " + change.path + "：" + reason);
                    return;
                }
                String question = change.existed
                        ? "把「" + change.path + "」还原到本轮开始前的版本？\n还原前的当前版本会先存成检查点，需要时可以再还原回来。"
                        : "删除本轮新建的文件「" + change.path + "」？\n删除前的内容会先存成检查点。";
                ConfirmSheet.show(question, decision -> {
                    if (decision != com.minion.core.tools.confirm.ConfirmUi.Decision.APPROVE) return;
                    manager.background(() -> {
                        try {
                            final String result = store.restoreSingle(change.checkpointId);
                            Platform.runLater(() -> { if (!h.deleted) h.controller.onSystem(result); });
                        } catch (final Exception failed) {
                            Platform.runLater(() -> { if (!h.deleted) h.controller.onSystem("还原失败：" + failed.getMessage()); });
                        }
                    });
                });
            });
        });
    }

    /** flow 的一体顶栏（路线图 T10）：徽标与侧栏折叠键 | 面包屑 + 紧凑页签 + Ctrl+K 入口 | 任务徽章、工作区开关 */
    private TitleBar buildUnifiedTopBar(TabPane sessionTabs, Button taskButton, Button workspaceButton) {
        Button sidebarToggle = new Button();
        sidebarToggle.setGraphic(outlineIcon("M3 4h14v12H3z M8 4v12"));
        sidebarToggle.getStyleClass().addAll("btn-ghost", "topbar-icon-button");
        sidebarToggle.setTooltip(new Tooltip("收起 / 展开左侧栏"));
        sidebarToggle.setOnAction(e -> toggleSidebar());
        workspaceCrumb = new Label(crumbText(manager.workspaces().currentName()));
        workspaceCrumb.getStyleClass().add("topbar-crumb");
        // 2026-12-03：当前对话切入了 worktree 时在项目名后面亮一枚标识（以前界面上没有任何提示，只有模型自己知道）
        worktreeChip = new Label();
        worktreeChip.getStyleClass().add("topbar-worktree");
        worktreeChip.setVisible(false); worktreeChip.setManaged(false);
        compactTabs(sessionTabs);
        taskBadge = taskButton;
        badgeTimer = new javafx.animation.Timeline(new javafx.animation.KeyFrame(Duration.seconds(1), e -> {
            SessionHandle h = manager.currentSession();
            showBadge(h == null ? 0 : runningChildren(h));
            refreshWorktreeChip();   // 运行中 Enter / ExitWorktree 后一秒内跟上
        }));
        badgeTimer.setCycleCount(javafx.animation.Timeline.INDEFINITE);
        return TitleBar.unified(stage, this::confirmClose, sidebarToggle, workspaceCrumb, worktreeChip, sessionTabs,
                paletteTrigger(), ideLight(), needsYouBadge, taskButton, workspaceButton);
    }
    private Label worktreeChip;
    /** 顶栏 worktree 标识：当前会话（已装载、未删除）的共用工作区切在 worktree 里才显示；别的会话切入的不算 */
    void refreshWorktreeChip() {
        if (worktreeChip == null) return;
        SessionHandle h = manager.currentSession();
        java.nio.file.Path root = null;
        if (h != null && !h.deleted && h.isLoaded() && h.loop.workspace() != null) root = h.loop.workspace().worktreeRoot();
        boolean show = root != null;
        worktreeChip.setVisible(show); worktreeChip.setManaged(show);
        if (show) {
            worktreeChip.setText("worktree · " + root.getFileName());
            worktreeChip.setTooltip(new Tooltip("当前对话已切入 worktree：" + root + "\n相对路径与命令的当前目录都在这里；ExitWorktree 退出"));
        }
    }

    private javafx.scene.shape.Circle ideDot;
    private final Tooltip ideTip = new Tooltip();

    /** 路线图 T22：顶栏的 IDE 联动状态灯——已连接绿、监听中未连接灰；点击：未启动就 /ide start，否则 /ide status。
     *  ide.bridge.enabled 关着且没在监听时整个不显示（默认关，零变化）。 */
    private javafx.scene.shape.Circle ideLight() {
        ideDot = new javafx.scene.shape.Circle(4);
        ideDot.getStyleClass().add("ide-light");
        Tooltip.install(ideDot, ideTip);
        ideDot.setOnMouseClicked(e -> {
            SessionHandle h = manager.currentSession();
            if (h == null || h.deleted) return;
            h.controller.onUserMessage(manager.ideConnected() ? "/ide status" : "/ide start");
            h.controller.onSystem(manager.ideCommand(h, new String[] {"/ide", manager.ideConnected() ? "status" : "start"}));
        });
        updateIdeLight();
        return ideDot;
    }

    private void updateIdeLight() {
        if (ideDot == null) return;
        boolean enabled = manager.ideBridgeEnabled(), connected = manager.ideConnected();
        ideDot.setVisible(enabled || connected);
        ideDot.setManaged(enabled || connected);
        ideDot.setFill(javafx.scene.paint.Color.web(connected ? "#22A06B" : "#7A8B99"));
        ideTip.setText(connected ? "IDE 已联动：" + manager.ideClientName() + "（点击查看状态）"
                : "IDE 桥接监听中，VS Code 尚未连接（点击查看状态；在 VS Code 里执行 Minion IDE Bridge: Connect）");
    }

    /** 一体顶栏里的页签区：紧凑样式、占满中间区（搜索框与开关才靠右）、没有页签时整块让位（经典界面是整行页签栏隐藏） */
    static void compactTabs(TabPane sessionTabs) {
        sessionTabs.getStyleClass().add("conversation-tabs-compact");
        HBox.setHgrow(sessionTabs, Priority.ALWAYS);
        sessionTabs.visibleProperty().bind(javafx.beans.binding.Bindings.isNotEmpty(sessionTabs.getTabs()));
        sessionTabs.managedProperty().bind(javafx.beans.binding.Bindings.isNotEmpty(sessionTabs.getTabs()));
    }

    /** 顶栏里的 Ctrl+K 入口：做成搜索框的样子，右侧显示当前生效的快捷键（keybindings.json 覆盖后跟着变） */
    private Button paletteTrigger() {
        String shortcut = shortcutLabel(manager.keyBindings().shortcutOf("command_palette"));
        Label hint = new Label("搜索或执行…");
        hint.getStyleClass().add("palette-trigger-hint");
        HBox content = new HBox(8, outlineIcon("M9.5 3a6.5 6.5 0 1 0 0 13a6.5 6.5 0 0 0 0-13z M14.6 14.6L20 20"), hint);
        if (!shortcut.isEmpty()) {
            Label key = new Label(shortcut);
            key.getStyleClass().add("palette-trigger-key");
            content.getChildren().add(key);
        }
        content.getStyleClass().add("palette-trigger-content");
        content.setAlignment(Pos.CENTER_LEFT);
        Button trigger = new Button();
        trigger.setGraphic(content);
        trigger.getStyleClass().add("palette-trigger");
        trigger.setTooltip(new Tooltip("搜索会话、模型、主题、命令或近期产物" + (shortcut.isEmpty() ? "" : "（" + shortcut + "）")));
        trigger.setOnAction(e -> showPalette());
        return trigger;
    }

    /** "ctrl+k" → "Ctrl+K"；没有绑定返回空串 */
    static String shortcutLabel(String combo) {
        if (combo == null || combo.trim().isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String part : combo.trim().toLowerCase(java.util.Locale.ROOT).split("\\+")) {
            if (part.isEmpty()) continue;
            if (out.length() > 0) out.append('+');
            out.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return out.toString();
    }

    /** 收起 / 展开左侧栏：收起时记下分隔位置，展开时还原（没有记录就用默认侧栏宽度） */
    private void toggleSidebar() {
        SplitPane split = sidebarSplit;
        if (split == null || sidebarPane == null) return;
        boolean collapsed = SidebarSplit.collapsed(split.getDividerPositions()[0]);
        sidebarPane.setMinWidth(collapsed ? 180 : 0);
        if (collapsed) {
            split.setDividerPositions(SidebarSplit.expandPosition(sidebarDivider, split.getWidth()));
            sidebarDivider = -1;
        } else {
            sidebarDivider = split.getDividerPositions()[0];
            split.setDividerPositions(0);
        }
    }

    /** 顶栏项目名：与侧栏、/new 提示用同一个显示名（默认工作空间显示为「默认项目」） */
    static String crumbText(String workspaceName) {
        return com.minion.gui.session.ProjectPicker.displayName(workspaceName);
    }

    void refreshCrumb() {
        if (workspaceCrumb != null) workspaceCrumb.setText(crumbText(manager.workspaces().currentName()));
        refreshWorktreeChip();
    }

    /** 任务徽章：当前会话运行中的子 Agent 数；主任务或子 Agent 运行期间每秒刷新，否则停表 */
    private void syncTaskBadge() {
        refreshWorktreeChip();   // 切换会话 / 回合结束：顶栏 worktree 标识跟着当前会话走
        if (badgeTimer == null) return;
        SessionHandle h = manager.currentSession();
        int running = h == null ? 0 : runningChildren(h);
        showBadge(running);
        if (running > 0 || (h != null && !h.deleted && h.running)) badgeTimer.play();
        else badgeTimer.stop();
    }

    // ==================== M4-B：统一「等你处理（Needs You）」角标 ====================

    /** 启动后台采集（每秒一次 + 会话/确认等待事件即时触发）；不阻塞 FX 线程、不启动 Chrome */
    private void startNeedsYouMonitoring() {
        if (needsYouExecutor != null && !needsYouExecutor.isShutdown()) return;
        needsYouClosed = false;
        needsYouExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "minion-needs-you");
            thread.setDaemon(true);
            return thread;
        });
        com.minion.core.tools.confirm.ConfirmWaitRegistry.addListener(confirmWaitListener);
        if (needsYouSessionListener == null) {
            needsYouSessionListener = new SessionManager.Listener() {
                @Override public void onSessionTitleChanged(SessionHandle h) { requestNeedsYouRefresh(); }
                @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { requestNeedsYouRefresh(); }
                @Override public void onSessionActivated(SessionHandle h) { requestNeedsYouRefresh(); }
                @Override public void onWorkspaceChanged() { requestNeedsYouRefresh(); }
                @Override public void onError(String message) { }
                @Override public void onSessionAskChanged(SessionHandle h, boolean asking, String question) { requestNeedsYouRefresh(); }
                @Override public void onSessionDeleted(SessionHandle h) { requestNeedsYouRefresh(); }
            };
            manager.addListener(needsYouSessionListener);
        }
        needsYouExecutor.scheduleWithFixedDelay(this::collectNeedsYou, 0, 1, java.util.concurrent.TimeUnit.SECONDS);
        requestNeedsYouRefresh();
    }

    private void stopNeedsYouMonitoring() {
        needsYouClosed = true;
        com.minion.core.tools.confirm.ConfirmWaitRegistry.removeListener(confirmWaitListener);
        if (needsYouSessionListener != null) {
            manager.removeListener(needsYouSessionListener);
            needsYouSessionListener = null;
        }
        java.util.concurrent.ScheduledExecutorService executor = needsYouExecutor;
        needsYouExecutor = null;
        if (executor != null) executor.shutdownNow();
    }

    private void requestNeedsYouRefresh() {
        if (needsYouClosed || needsYouBadge == null) return;
        java.util.concurrent.ScheduledExecutorService executor = needsYouExecutor;
        if (executor == null || executor.isShutdown()) return;
        try { executor.execute(this::collectNeedsYou); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private void collectNeedsYou() {
        if (needsYouClosed || !needsYouRefreshing.compareAndSet(false, true)) return;
        try {
            final java.util.List<NeedsYouModel.Signal> signals = NeedsYouCollector.collect(manager);
            Platform.runLater(() -> {
                if (needsYouClosed) return;
                needsYouModel.update(signals);
                if (needsYouBadge != null) needsYouBadge.apply(needsYouModel.snapshot());
            });
        } catch (Throwable ignored) { }
        finally { needsYouRefreshing.set(false); }
    }

    /** 点击 Needs You 项：切到对应会话；浏览器打开「浏览器」页，桌面输出 /computer status 接管入口 */
    private void openNeedsYouItem(NeedsYouModel.Item item) {
        if (item == null) return;
        SessionHandle target = null;
        for (SessionHandle h : manager.allSessions())
            if (h != null && item.sessionId.equals(h.id)) { target = h; break; }
        if (target == null || target.deleted) { requestNeedsYouRefresh(); return; }
        final SessionHandle chosen = target;
        manager.openSessionAcrossProjects(chosen, null);
        Platform.runLater(() -> focusNeedsYouTarget(chosen, item));
    }

    private void focusNeedsYouTarget(SessionHandle target, NeedsYouModel.Item item) {
        if (target == null || target.deleted || manager.currentSession() != target) return;
        if (item.kind == NeedsYouModel.Kind.BROWSER) {
            revealWorkspaceDock(target, 5);
        } else if (item.kind == NeedsYouModel.Kind.DESKTOP) {
            String status = manager.computerCommand(target, new String[]{"/computer", "status"});
            if (status != null && !status.trim().isEmpty() && target.controller != null)
                target.controller.onSystem("桌面等待人工处理：\n" + status);
            else if (inputView != null) inputView.focusInput();
        } else if (item.kind == NeedsYouModel.Kind.QUESTION) {
            if (inputView != null) inputView.focusInput();
        }
        requestNeedsYouRefresh();
    }

    private boolean fullDockAvailable() { return flowUi && workspaceDock != null && workspaceSplit != null; }

    private void revealWorkspaceDock(SessionHandle target, int tab) {
        if (!fullDockAvailable()) return;
        workspaceDock.setSession(target);
        if (!workspaceSplit.getItems().contains(workspaceDock)) {
            workspaceSplit.getItems().add(workspaceDock);
            workspaceDock.resume();
            restoreWorkspaceDivider();
            if (reportButton != null) reportButton.getStyleClass().add("workspace-top-active");
        }
        if (tab == 5) workspaceDock.showBrowser();
        else if (tab == 3) workspaceDock.showRuntime();
        else if (tab == 2) workspaceDock.showChanges();
    }

    private void showBadge(int running) {
        if (taskBadge == null || running == badgeRunning) return;
        badgeRunning = running;
        taskBadge.setText(running > 0 ? "任务 · " + running : "任务");
        taskBadge.getStyleClass().remove("topbar-live");
        if (running > 0) taskBadge.getStyleClass().add("topbar-live");
        if (taskBadge.getTooltip() != null)
            taskBadge.getTooltip().setText("主任务断点、子Agent、队列、上下文预算和旁支提问"
                    + (running > 0 ? "（" + running + " 个子Agent 运行中）" : ""));
    }

    private int runningChildren(SessionHandle h) {
        if (h.deleted || !h.isLoaded()) return 0;
        return TaskStrip.runningTasks(com.minion.core.agent.TaskBoardModel.currentSnapshot(
                h.session, manager.backgroundRegistryOf(h.id)));
    }

    /** 斜杠命令本地执行完之后：/model、/auto、/full、/default、/plan、/normal 改掉的状态要反映到两个下拉与只读状态上 */
    private final Runnable afterCommand = () -> {
        refreshModelMenu();   // 同时刷新权限下拉
        if (inputView != null) inputView.refreshDockStatus();
    };

    /** 输入舱只读状态的文字（null = 不显示）：已给下一条任务武装规划。权限级别由旁边的权限下拉一直显示，这里不重复 */
    private String dockStatus() {
        SessionHandle current = manager.currentSession();
        if (current == null || current.deleted || current.loop == null) return null;
        return com.minion.gui.input.DockModes.statusText(current.running, current.loop.armedExecutionMode());
    }

    private void refreshModelMenu() {
        if (modelButton == null) return;
        SessionHandle current = manager.currentSession();
        ModelConfig selected = manager.modelForSession(current);
        String selectedName = selected == null ? "" : selected.displayName;
        modelButton.setDisable(current == null || current.deleted);
        modelButton.setText(selectedName);
        modelButton.setAccessibleText("当前模型：" + selectedName);
        modelButton.getItems().clear();
        for (ModelConfig model : manager.models().list()) {
            final String name = model.displayName;
            MenuItem item = new MenuItem((name.equals(selectedName) ? "✓  " : "    ") + name);
            item.setOnAction(e -> {
                manager.selectModelForSession(manager.currentSession(), name);
                refreshModelMenu();
            });
            modelButton.getItems().add(item);
        }
        refreshPermissionMenu();   // 会话切换/模型刷新同点同步权限选择器显示
    }

    /** H2 对话级权限选择器：默认（逐次确认）/自动审批/完全授权；选择即写入会话态 ConfirmGate，
     *  主/子agent共用同一门，本对话两者都不再弹确认（deny 规则仍拒绝）。 */
    private void refreshPermissionMenu() {
        if (permissionButton == null) return;
        SessionHandle current = manager.currentSession();
        String choice = manager.conversationPermission();
        permissionButton.setDisable(current == null || current.deleted);
        permissionButton.setText("权限: " + permissionLabel(choice));
        permissionButton.setAccessibleText("对话权限：" + permissionLabel(choice));
        // 盾牌按级别取色：默认=强调色，自动审批=警告色，完全授权=危险色
        javafx.scene.shape.SVGPath shield = com.minion.gui.icon.IconFactory.shield();
        com.minion.gui.icon.IconFactory.size(shield, 13);
        shield.getStyleClass().add("dock-shield-" + choice);
        permissionButton.setGraphic(shield);
        permissionButton.setGraphicTextGap(5);
        permissionButton.getItems().clear();
        String[][] options = {
                {"default", "默认（逐次确认）"},
                {"auto", "自动审批"},
                {"full", "完全授权"},
        };
        for (String[] option : options) {
            final String value = option[0];
            MenuItem item = new MenuItem((value.equals(choice) ? "✓  " : "    ") + option[1]);
            item.setOnAction(e -> {
                SessionHandle h = manager.currentSession();
                String feedback = manager.setConversationPermission(value);
                if (h != null && h.controller != null) h.controller.onSystem(feedback);
                refreshPermissionMenu();
            });
            permissionButton.getItems().add(item);
        }
    }

    private static String permissionLabel(String choice) {
        if ("auto".equals(choice)) return "自动审批";
        if ("full".equals(choice)) return "完全授权";
        return "默认";
    }

    /** 左侧栏底部设置入口；关闭后刷新输入区模型菜单（新增/修改/激活模型后名字与清单要跟着变）。 */
    private void openSettings() {
        SettingsDialog.show(stage, manager.models(), manager, MinionApp.config(),
                manager.mcpManager(), manager.plugins());
        refreshModelMenu();
    }

    /**
     * 关闭确认（自绘 ✕ 按钮与 stage.setOnCloseRequest 共用）：
     * 无运行中会话直接退出；有则弹确认再退。stage.close() 不触发 onCloseRequest，须自行调用。
     * stage.close() 后补 Platform.exit()：即使有残留非模态窗口（如 JDK 版本警告），
     * 也强制 JavaFX 平台退出——否则 FX 线程不退，StatusDot 等 Timeline 动画持续刷新占 CPU。
     */
    /**
     * §10.4 两层状态栏刷新（2s Timeline）：权限模式 | 上下文占用 | 压缩剩余 |
     * 任务计数 | 自定义 statusLine（settings statusLine:{type:command,command}，
     * §10.9 信任复核+5s 超时+首行渲染）。
     */
    private void refreshStatusBar() {
        // §10.4 状态栏默认隐藏（statusbar.enabled=true 开启，或配置了自定义 statusLine 命令）
        boolean enabled = Boolean.parseBoolean(MinionApp.config().get("statusbar.enabled", "false"));
        String statusCommand = MinionApp.config().get("statusLine", "");
        boolean hasCustom = statusCommand != null && statusCommand.contains("\"command\"");
        if (!enabled && !hasCustom) {
            inputView.updateStatusBar(null);
            return;
        }
        try {
            SessionHandle h = manager.currentSession();
            StringBuilder sb = new StringBuilder();
            if (enabled && h != null && h.isLoaded()) {
                String mode = MinionApp.config().permissionMode();
                sb.append("[").append(mode).append("]");
                com.minion.core.context.ContextManager cm = h.loop.contextManager();
                if (cm != null) {
                    int used = com.minion.core.context.TokenCounter.estimateMessages(h.session.messagesSnapshot());
                    int max = cm.maxTokens();
                    int pct = max > 0 ? used * 100 / max : 0;
                    sb.append(" ctx ").append(pct).append("%");
                    int compactAt = cm.autoCompressAtTokens();
                    if (compactAt > 0 && used < compactAt) {
                        sb.append(" compact余").append((compactAt - used) * 100 / compactAt).append("%");
                    }
                }
                // WP20：按 status 数当前清单里没完成的项（进行中 + 待办）；被新修订取代的旧项不算欠账
                int[] todoProgress = h.session.todos.progress();
                int pendingTodos = todoProgress[1] - todoProgress[0];
                if (pendingTodos > 0) sb.append(" 待办").append(pendingTodos);
            }
            // 自定义 statusLine（异步：不阻塞 FX 线程——后台线程执行命令，结果 runLater 更新）
            final String base = sb.toString();
            if (hasCustom) {
                com.google.gson.JsonObject spec = com.google.gson.JsonParser.parseString(statusCommand)
                        .getAsJsonObject();
                String command = spec.has("command") ? spec.get("command").getAsString() : null;
                if (command != null && !command.trim().isEmpty()) {
                    final String cmd = command.trim();
                    final SessionHandle handle = h;
                    manager.background(() -> {
                        try {
                            com.google.gson.JsonObject payload = com.minion.core.ui.statusline.StatusLineRunner
                                    .payload(handle == null ? "" : handle.session.id,
                                            MinionApp.config().get("model.name", ""),
                                            handle == null ? "" : manager.currentWorkspaceDir(),
                                            "", 0, MinionApp.config().get("output.style", "default"), "");
                            String custom = com.minion.core.ui.statusline.StatusLineRunner.run(
                                    cmd, payload,
                                    new com.minion.core.security.TrustGate(
                                            com.minion.core.security.ProjectTrustStore.load(
                                                    com.minion.core.config.Config.jarDir()),
                                            MinionApp.config().trustStoreEnabled(),
                                            com.minion.core.security.TrustGate.DENY),
                                    manager.currentWorkspaceDir());
                            final String result = custom == null ? "" : custom;
                            javafx.application.Platform.runLater(() ->
                                    inputView.updateStatusBar(
                                            (base + " " + result).trim()));
                        } catch (Exception ignored) {
                            javafx.application.Platform.runLater(() ->
                                    inputView.updateStatusBar(base));
                        }
                    });
                    return;   // 异步路径，等 runLater 更新
                }
            }
            inputView.updateStatusBar(base.isEmpty() ? null : base.toString());
        } catch (Exception ignored) {   // 状态栏失败不影响主功能
        }
    }

    private void confirmClose() {
        if (!manager.hasRunning()) {
            cleanupMotionDecorations(true);
            manager.shutdown();
            stage.close();
            Platform.exit();
            return;
        }
        Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                "仍有会话正在运行，确认退出？", ButtonType.OK, ButtonType.CANCEL);
        a.setHeaderText(null);                 // 去掉左边的"确认"文字（header 行移除 → 弹窗高度减一行）
        a.getDialogPane().setGraphic(null);    // 去掉叹号圆圈图标
        a.getDialogPane().getStyleClass().add("dialog-exit"); // 正文居中
        Theme.style(a);
        a.setTitle("退出确认");
        a.showAndWait();
        if (a.getResult() == ButtonType.OK) {
            cleanupMotionDecorations(true);
            manager.shutdown();
            stage.close();
            Platform.exit();
        }
    }

    /** 清空右侧面板：解绑事件流、回空白占位、解绑输入区（删除会话/切换工作空间后调用）。
     *  视图内容保留在缓存中（下次激活增量重放），不 clear 销毁——销毁由 viewCache 清理（删除/切空间）连带 GC。 */
    /** 切到某个会话时让遥测条显示它的运行态：秒表接着这一轮已有的时间走，活动取控制器最近一次通知的值 */
    private void syncRunningIndicator(SessionHandle h) {
        long turn = h.session.taskState.turnStartedAt > 0 ? h.session.taskState.turnStartedAt : h.session.taskState.startedAt;
        runningIndicator.setRunning(h.running, turn);
        runningIndicator.setActivity(h.running ? h.controller.lastActivity() : null);
        syncTaskBadge();
    }

    private void clearChatPane() {
        if (chatView != null) chatView.bind(false); // 分离监听器（EventList 缓冲保留，视图缓存保留）
        chatView = null;
        chatScroll.setContent(placeholder);
        if (inputView != null) inputView.bindSession(null); // current=null → 下次发送自动建会话
        runningIndicator.setRunning(false); // 无活动会话：指示器隐藏并停动画
        runningIndicator.setCompressing(false);
        updateReportButton(null);
        closeArtifactPreview();
        if(workspaceDock!=null)workspaceDock.clear();
        refreshModelMenu();
        if (inputView != null) inputView.refreshDockStatus();
        syncTaskBadge();
        if (taskCapsule != null) syncTaskCapsuleFromStrip();
        updateBeamForCurrentSession();
    }

    private void updateReportButton(SessionHandle h) {
        if (reportButton == null) return;
        int count=h==null?0:com.minion.gui.artifact.ArtifactSelection.ordered(h.session).size();
        reportButton.setText(count==0?"工作区":"工作区 · "+count);
    }

    private void openArtifactPreview(String path) {
        openArtifactPreview(manager.currentSession(),path);
    }
    private void openArtifactPreview(SessionHandle owner,String path) {
        openArtifactPreview(owner,path,false);
    }
    private void openArtifactPreview(SessionHandle owner,String path,boolean updated) {
        if(owner!=null&&(owner.deleted||chatView==null||!com.minion.gui.artifact.ArtifactSelection.sameOwner(chatView.handle(),manager.currentSession(),owner)))return;
        if(owner==null&&path!=null)return;
        previewOwner=owner;
        artifactPreview.setLinkMenus(href->fileLinks.menu(href,p->openArtifactPreview(owner,p.toString())));
        // 路线图 T17：成果列表里右键文件固定到上下文；归属取当前会话（预览面板本来就是跟着当前会话的）
        artifactPreview.setPinAction((file,pin)->{
            SessionHandle current=manager.currentSession();
            if(current!=null&&!current.deleted)manager.pinFile(current,file.toString(),pin);
        },file->{SessionHandle current=manager.currentSession();return current!=null&&current.loop!=null&&current.loop.isPinned(file.toString());});
        workspaceDock.setSession(owner==null?manager.currentSession():owner);
        workspaceDock.showPreview();
        if (!workspaceSplit.getItems().contains(workspaceDock)) {
            workspaceSplit.getItems().add(workspaceDock);
            workspaceDock.resume();
            restoreWorkspaceDivider();
            reportButton.getStyleClass().add("workspace-top-active");
        }
        SessionHandle h=owner==null?manager.currentSession():owner;
        artifactPreview.setArtifacts(h==null?java.util.Collections.emptyList():com.minion.gui.artifact.ArtifactSelection.ordered(h.session));
        if(path!=null&&!path.trim().isEmpty()){
            if(updated)artifactPreview.openUpdated(path);else artifactPreview.open(path);
        }
    }

    /** 物理 Esc 急停（停掉全部对话里正在跑的任务）的钩子只在「计算机使用」插件启用时才装：这是全机器范围的键盘钩子，
     *  别的程序里按一下 Esc 就会触发，不该 minion 一启动就带上；桌面控制关着的机器上不装（2026-12-19，打 2.4.30 包前的检查） */
    private void syncPhysicalEsc() {
        com.minion.core.tools.plugin.ToolPluginManager plugins = manager.plugins();
        if (plugins != null && plugins.computerUsePlugin().enabled()) physicalEsc.start();
        else physicalEsc.close();
    }

    /** 模型在当前这个对话里打开了页面：工作区展开、切到「浏览器」页（2026-12-18 用户要求：minion 一打开浏览器就直接在工作区里看到页面）。
     *  和交付物自动预览一个规矩：用户这一轮手动收起过工作区就不再弹，下一轮开始时恢复 */
    private void showBrowserPane(String sessionId) {
        SessionHandle h=manager.currentSession();
        if(h==null||h.deleted||sessionId==null||!sessionId.equals(h.id))return;   // 不是当前对话里打开的（后台任务 / 别的对话）
        if(h.suppressBrowserAutoShow||workspaceDock==null||workspaceSplit==null)return;
        workspaceDock.setSession(h);
        if (!workspaceSplit.getItems().contains(workspaceDock)) {
            workspaceSplit.getItems().add(workspaceDock);
            workspaceDock.resume();
            restoreWorkspaceDivider();
            if(reportButton!=null)reportButton.getStyleClass().add("workspace-top-active");
        }
        workspaceDock.showBrowser();
    }

    /** 主窗口的快捷键分发真正处理的动作；其它注册过的组合键（撤销 / 复制 / 滚动 / Esc 中断）留给获得焦点的控件 */
    static boolean handlesRegisteredAction(String action) {
        return action != null && java.util.Arrays.asList("task_panel", "background_panel", "transcript_toggle",
                "thinking_toggle", "permission_mode_cycle", "model_select", "history_search").contains(action);
    }

    private void closeArtifactPreview() {
        if (workspaceSplit != null && workspaceDock != null) {
            if(workspaceFocused)focusArtifactWorkspace(false);
            rememberWorkspaceDivider();
            artifactPreview.suspend();
            workspaceDock.suspend();
            previewOwner=null;
            workspaceSplit.getItems().remove(workspaceDock);
            if(reportButton!=null)reportButton.getStyleClass().remove("workspace-top-active");
        }
    }

    private void rememberWorkspaceDivider(){
        if(workspaceSplit.getItems().size()!=2)return;
        double pos=workspaceSplit.getDividerPositions()[0];
        if(pos>=0.22&&pos<=0.80)workspaceDivider=pos;
    }

    private void restoreWorkspaceDivider() {
        workspaceSplit.setDividerPositions(Double.isNaN(workspaceDivider)
                ? SidebarSplit.defaultConversationShare(workspaceSplit.getWidth()) : workspaceDivider);
    }

    private void focusArtifactWorkspace(boolean expand){
        if(expand==workspaceFocused||!workspaceSplit.getItems().contains(workspaceDock))return;
        if(expand){rememberWorkspaceDivider();workspaceSplit.getItems().remove(conversationColumn);}
        else if(!workspaceSplit.getItems().contains(conversationColumn)){
            workspaceSplit.getItems().add(0,conversationColumn);restoreWorkspaceDivider();
        }
        workspaceFocused=expand;artifactPreview.setFocusedMode(expand);
    }

    private java.nio.file.Path fileLinkBase() {
        SessionHandle h=manager.currentSession();
        return fileLinkBase(h);
    }
    private java.nio.file.Path fileLinkBase(SessionHandle h) {
        if(h!=null&&h.session!=null) {
            String path=h.session.cwd==null||h.session.cwd.trim().isEmpty()?h.session.workDir:h.session.cwd;
            if(path!=null)return java.nio.file.Paths.get(path).toAbsolutePath().normalize();
        }
        return java.nio.file.Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
    }
    private String sessionFileLink(SessionHandle h,String href) {
        try{return com.minion.gui.artifact.LocalFileLinks.resolve(href,fileLinkBase(h)).toUri().toASCIIString();}
        catch(Exception invalidOrWeb){return href;}
    }
    private static final java.util.regex.Pattern LINE_ANCHOR = java.util.regex.Pattern.compile("#L(\\d+)(?::\\d+)?$");
    /** 点文件链接：带“#L行号”且 IDE 已连接 → 在 VS Code 里定位到那一行；其余照旧 */
    private void openFileLink(SessionHandle h, String href) {
        java.util.regex.Matcher at = LINE_ANCHOR.matcher(href == null ? "" : href.trim());
        if (at.find() && manager.ideConnected()) {
            try {
                manager.ideOpenFile(h, com.minion.gui.artifact.LocalFileLinks.resolve(href.substring(0, at.start()), fileLinkBase(h)), Integer.parseInt(at.group(1)));
                return;
            } catch (Exception notALocalFile) { /* 退回普通打开 */ }
        }
        fileLinks.open(sessionFileLink(h, href));
    }
    private void fileLinkError(String message) {
        Alert alert=new Alert(Alert.AlertType.INFORMATION,message,ButtonType.OK);
        alert.setTitle("文件操作");alert.setHeaderText(null);alert.initOwner(stage);Theme.style(alert);alert.show();
    }

    /** 自动滚动节流：流式增长触发的 setVvalue(1.0) 合并为每 150ms 至多一次。
     *  背景：JavaFX 8 ScrollPaneSkin 硬编码视口缓存，每次滚动都全量重绘离屏纹理上传 GPU，
     *  聊天内容大（长会话）且 es2 管线在 4K/老驱动下时，高频滚动会堵死渲染队列导致界面假死。
     *  节流显著降低重绘频率；最后一次请求以 ≤150ms 延迟保证执行（pending 标志防丢尾）。 */
    private final PauseTransition scrollThrottle = new PauseTransition(Duration.millis(150));
    private boolean scrollPending = false;

    private void requestAutoScroll() {
        if (scrollPending) return;
        scrollPending = true;
        scrollThrottle.setOnFinished(e -> {
            scrollPending = false;
            if (policy.shouldFollow()) chatScroll.setVvalue(1.0); // 完成后再确认仍贴底
        });
        scrollThrottle.playFromStart();
    }

    private void jumpToLatest() {
        policy.forceFollow();
        chatScroll.setVvalue(1.0);
        updateJumpLatestVisibility();
        Platform.runLater(() -> chatScroll.setVvalue(1.0));
    }

    private void updateJumpLatestVisibility() {
        if (jumpLatestButton == null) return;
        boolean show = chatView != null && policy.shouldShowJumpButton();
        jumpLatestButton.setVisible(show);
        jumpLatestButton.setManaged(show);
    }

    /** 需求：消息区自动滚动——贴底时随新内容滚到底，离开底部即暂停，拖回底部恢复。
     *  vmax 恒 1.0 不可用（vvalue 为归一化比例），内容增长改监听内容节点高度变化；
     *  会话切换时内容节点被替换，须随 contentProperty 重挂监听 */
    private void setupAutoScroll() {
        // 按实际管线分流：软件渲染缓存视口，硬件管线关闭离屏纹理缓存。
        chatScroll.skinProperty().addListener((obs, ov, nv) -> {
            if (nv != null) Platform.runLater(this::applyViewportCache);
        });
        javafx.beans.value.ChangeListener<javafx.geometry.Bounds> contentGrew = (obs, o, n) -> {
            if (policy.shouldFollow()) requestAutoScroll();
            updateJumpLatestVisibility();
        };
        chatScroll.vvalueProperty().addListener((obs, ov, nv) -> {
            policy.sync(nv.doubleValue(), eps());
            updateJumpLatestVisibility();
        });
        chatScroll.contentProperty().addListener((obs, ov, nv) -> {
            if (ov != null) ov.layoutBoundsProperty().removeListener(contentGrew);
            if (nv != null) nv.layoutBoundsProperty().addListener(contentGrew);
        });
    }

    /** 软件管线启用视口缓存，避免流式更新反复全量绘制。 */
    private void applyViewportCache() {
        Node viewport = chatScroll.lookup(".viewport");
        if (viewport == null) return;
        boolean software = RenderPipeline.isSoftware();
        viewport.setCache(software);
        if (software) viewport.setCacheHint(CacheHint.SPEED);
    }

    private double eps() {
        double viewport = chatScroll.getViewportBounds().getHeight();
        double content = chatScroll.getContent() != null
                ? chatScroll.getContent().getLayoutBounds().getHeight() : 0;
        double scrollable = content - viewport;
        return scrollable <= 0 ? 1.0 : 0.5 * viewport / scrollable;
    }

    private void refreshSidebar(){
        if(projectSidebar!=null){projectSidebar.refresh();if(projectSidebar.legacyMode())sessionList.refresh();}
        else if(sessionList!=null)sessionList.refresh();
    }
    private void onNewSession() {
        SessionHandle h = manager.createSession(null); // titlePending，无页签
        if (h == null) return; // 终审修复：当前空间删除中（后台 awaitTermination ≤5s）被点击，createSession 返回 null，忽略即可
        refreshSidebar(); // createSession 无 Listener 通知，UI 层自行刷新
        manager.activateSession(h);
        // 会话激活后，onSessionActivated 回调在 show() 注册的监听器中绑定消息区与输入区
    }

    /** 从零创建项目脚手架，注册为空间并立即进入首个会话。 */
    private void onNewProject(WorkspaceListView wsList) {
        java.util.List<String> existing = new java.util.ArrayList<String>();
        for (WorkspaceConfig w : manager.workspaces().list()) existing.add(w.workSpaceName);
        NewProjectDialog d = new NewProjectDialog(existing);
        Optional<NewProjectDialog.Value> result = d.showAndWait();
        if (!result.isPresent()) return;
        NewProjectDialog.Value v = result.get();
        try {
            ProjectTool.createAt(v.projectDir, v.template);
            java.nio.file.Path skills = v.projectDir.resolve("skills");
            java.nio.file.Files.createDirectories(skills);
            java.nio.file.Path projectMd = v.projectDir.resolve("project.md");
            String md = "# " + v.name + "\n\n"
                    + "## 项目目标\n\n请在首次对话中补充本项目要解决的问题、输入数据和期望产物。\n\n"
                    + "## 技术基线\n\n- Windows 7\n- Python 3.7.6 / Java 8\n- 模板：" + v.template + "\n";
            java.nio.file.Files.write(projectMd, md.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!manager.addWorkspace(v.name, v.projectDir.toString(), projectMd.toString(), skills.toString())) {
                throw new IllegalStateException("工作空间名称非法、已存在，或 workspace.json 无法写入");
            }
            if (!manager.switchWorkspace(v.name))
                throw new IllegalStateException("项目已登记，但 workspace.json 无法写入，未切换项目");
            wsList.refresh();
            onNewSession();
        } catch (Exception ex) {
            Alert a = new Alert(Alert.AlertType.ERROR, "创建项目失败：" + ex.getMessage(), ButtonType.OK);
            Theme.style(a); a.setTitle("新建项目失败"); a.setHeaderText(null); a.showAndWait();
        }
    }

    /** 打开已有项目弹窗（登记为工作空间，不创建或修改项目文件）。 */
    private void onNewWorkspace(WorkspaceListView wsList) {
        java.util.List<String> existing = new java.util.ArrayList<String>();
        for (WorkspaceConfig w : manager.workspaces().list()) existing.add(w.workSpaceName);
        WorkspaceFormDialog d = new WorkspaceFormDialog("打开已有项目",
                "将已有项目文件夹加入 Agent", null, existing);
        Optional<WorkspaceConfig> r = d.showAndWait();
        if (!r.isPresent()) return;
        WorkspaceConfig v = r.get();
        if (!manager.addWorkspace(v.workSpaceName, v.workDir, v.projectMd, v.projectSkillsDir)) {
            Alert a = new Alert(Alert.AlertType.ERROR,
                    "名称非法或已存在；或路径不合法：项目路径须为已存在文件夹、"
                            + "主说明文件须为已存在文件、技能路径须为已存在文件夹"
                            + "（后两项留空视为合法）", ButtonType.OK);
            Theme.style(a);
            a.setTitle("新建失败");
            a.showAndWait();
        }
        wsList.refresh();refreshSidebar();
    }

    private static final int TAB_TITLE_MAX = 16; // 页签标题截取长度（过长撑宽页签栏致标题栏错乱）

    /** 页签标题：超 16 字符截断加省略号（完整标题挂 Tooltip，信息不丢失） */
    static String tabTitle(String title) {
        if (title != null && title.length() > TAB_TITLE_MAX) {
            return title.substring(0, TAB_TITLE_MAX) + "…";
        }
        return title;
    }

    private void updateTab(SessionHandle h) {
        for (Tab t : tabs.getTabs()) {
            if (h == t.getUserData()) {
                String title = h.title == null ? "(新会话)" : h.title;
                t.setText(tabTitle(title));
                applyTabMarkAndTooltip(t, h, title);
                return;
            }
        }
        if (openedIds.contains(h)) addTab(h); // 补建页签（无标题会话标题生成后；已关闭页签的不复活——openedIds 已移除）
    }

    private void addTab(SessionHandle h) {
        String title = h.title == null ? "(新会话)" : h.title;
        Tab t = new Tab(tabTitle(title));
        t.setUserData(h);
        applyTabMarkAndTooltip(t, h, title);
        t.setClosable(true);
        t.setOnCloseRequest(e -> {
            e.consume(); // 不触发 TabPane 默认移除，由本流程显式移除
            if (h.running) {
                // 运行中：确认才关（关闭 = 中断运行，会话不删除）
                Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                        "会话「" + (h.title == null ? "(新会话)" : h.title) + "」正在运行，关闭将中断运行，确认关闭？",
                        ButtonType.OK, ButtonType.CANCEL);
                a.setHeaderText(null);                 // 去掉左边的"确认"文字
                a.getDialogPane().setGraphic(null);    // 去掉叹号圆圈图标
                a.getDialogPane().getStyleClass().add("dialog-exit"); // 正文居中
                Theme.style(a);
                a.setTitle("关闭会话");
                a.showAndWait();
                if (a.getResult() != ButtonType.OK) return; // 取消：页签保留、运行继续
                manager.stop(h); // 中断运行（会话不删除，保留在列表）
            }
            // 关闭流程：卸载视图缓存（再次从左侧打开时重新加载）+ 移除页签
            openedIds.remove(h);
            viewCache.remove(h);
            StatusDot.stopPulseIn(t.getGraphic());
            tabs.getTabs().remove(t);
            if (chatView != null && chatView.handle() == h) {
                manager.deactivateSession(h); // 幂等守卫不再拦截再次激活
                clearChatPane();
            }
        });
        tabs.getTabs().add(t);
        tabs.getSelectionModel().select(t);
    }

    /** 按句柄移除页签，删除一项目的会话不影响其他项目的同 ID 页签。 */
    private void removeTab(SessionHandle h) {
        for (Tab t : tabs.getTabs()) {
            if (h == t.getUserData()) {
                StatusDot.stopPulseIn(t.getGraphic());
                tabs.getTabs().remove(t);
                return;
            }
        }
    }

    private void selectTab(SessionHandle h) {
        for (Tab t : tabs.getTabs()) {
            if (h == t.getUserData()) {
                tabs.getSelectionModel().select(t);
                return;
            }
        }
    }

    static void updateTabStatus(Tab tab, SessionHandle.ActivityState state) {
        // 与左侧列表共用状态：运行黄灯、回合结束绿灯，查看后隐藏。
        // 替换旧节点前停止呼吸动画，避免 Timeline 持有已卸载的页签节点。
        StatusDot.stopPulseIn(tab.getGraphic());
        tab.setGraphic(StatusDot.create(state));
    }

    private static void applyTabMarkAndTooltip(Tab tab, SessionHandle h, String rawTitle) {
        if (UiStyle.isModern()) {
            SessionStatusDecision d = SessionStatusMarks.decide(h);
            tab.setTooltip(new Tooltip(SessionStatusMarks.appendTooltip(h.workspaceName + " / " + rawTitle, d)));
            updateTabModernMark(tab, d);
            tab.getGraphic().setAccessibleText(SessionStatusMarks.accessibleText(rawTitle, d));
        } else {
            tab.setTooltip(new Tooltip(h.workspaceName + " / " + rawTitle));
            updateTabStatus(tab, h.activityState());
        }
    }

    static void updateTabModernMark(Tab tab, SessionHandle h) {
        updateTabModernMark(tab, SessionStatusMarks.decide(h));
    }

    static void updateTabModernMark(Tab tab, SessionStatusDecision decision) {
        StatusDot.stopPulseIn(tab.getGraphic());
        StatusMarkView view = tab.getGraphic() instanceof StatusMarkView
                ? (StatusMarkView) tab.getGraphic() : new StatusMarkView();
        tab.setGraphic(SessionStatusMarks.applyDecision(view, decision));
    }

    // ==================== Wave 2：03 胶囊、05 流光与动效仲裁接线 ====================

    public static boolean isCapsuleStopTargetValid(SessionHandle capsuleOwner, SessionHandle current) {
        return capsuleOwner != null && current != null && capsuleOwner == current
                && !capsuleOwner.deleted && capsuleOwner.running;
    }

    private void stopCurrentSessionTask() {
        SessionHandle current = manager.currentSession();
        if (!isCapsuleStopTargetValid(capsuleOwner, current)) {
            syncTaskCapsuleFromStrip();
            return;
        }
        manager.stop(capsuleOwner);
    }

    private void setupMotionIntegration() {
        if (!UiStyle.isModern() || windowFullyClosed) return;
        if (motionArbiterListener != null) {
            MotionArbiter.getInstance().removeListener(motionArbiterListener);
            motionArbiterListener = null;
        }
        if (browserMotionListener != null) {
            BrowserActionSignals.remove(browserMotionListener);
            browserMotionListener = null;
        }
        motionDecorationsClosed = false;
        if (browserActionIdleTimer != null) { browserActionIdleTimer.stop(); browserActionIdleTimer.setOnFinished(null); }
        browserActionIdleTimer = new PauseTransition(Duration.millis(400));
        browserActionIdleTimer.setOnFinished(e -> {
            if (motionDecorationsClosed) return;
            MotionArbiter.getInstance().setBrowserActionActive(motionOwnerKey, false);
            updateBeamForCurrentSession();
        });
        motionArbiterListener = (winner, beamAllowed, capsuleDecorativeMotionAllowed) -> Platform.runLater(() -> {
            if (motionDecorationsClosed) return;
            if (inputView != null && inputView.getFlowBeam() != null) {
                inputView.getFlowBeam().setBeamAllowed(beamAllowed && UiConfig.beamEnabled());
            }
            if (taskCapsule != null) taskCapsule.setDecorativeMotionAllowed(capsuleDecorativeMotionAllowed);
        });
        MotionArbiter.getInstance().addListener(motionArbiterListener);
        browserMotionListener = active -> Platform.runLater(() -> {
            if (!motionDecorationsClosed) onBrowserMotionSignal(Boolean.TRUE.equals(active));
        });
        BrowserActionSignals.add(browserMotionListener);
        syncMotionArbiterBlocking();
    }

    private void cleanupMotionDecorations(boolean disposeNodes) {
        if (motionDecorationsClosed && !disposeNodes) return;
        if (windowFullyClosed && !disposeNodes) return;
        motionDecorationsClosed = true;
        if (motionArbiterListener != null) {
            MotionArbiter.getInstance().removeListener(motionArbiterListener);
            motionArbiterListener = null;
        }
        if (browserMotionListener != null) {
            BrowserActionSignals.remove(browserMotionListener);
            browserMotionListener = null;
        }
        if (browserActionIdleTimer != null) { browserActionIdleTimer.stop(); browserActionIdleTimer.setOnFinished(null); }
        if (beamFailedResetTimer != null) { beamFailedResetTimer.stop(); beamFailedResetTimer.setOnFinished(null); }
        ConfirmSheet.clearVisibilityListener(confirmSheetVisibilityConsumer);
        // 只移除本窗口贡献的 ownerKey 阻断，不清共享单例上其他窗口的真实审批/浏览器阻断
        MotionArbiter.getInstance().clearBlockers(motionOwnerKey);
        if (disposeNodes) {
            windowFullyClosed = true;
            browserActionIdleTimer = null;
            beamFailedResetTimer = null;
            if (taskCapsule != null) { taskCapsule.dispose(); taskCapsule = null; }
            capsuleOwner = null;
            if (inputView != null) inputView.disposeBeam();
            if (taskStrip != null) taskStrip.stop();
        } else {
            // 窗口隐藏（未真正关闭）：只暂停胶囊时钟与装饰动画、流光归静止，不 dispose 节点
            if (taskCapsule != null) {
                taskCapsule.pauseClock();
                taskCapsule.setDecorativeMotionAllowed(false);
            }
            if (inputView != null && inputView.getFlowBeam() != null) {
                inputView.getFlowBeam().setBeamAllowed(false);
                inputView.getFlowBeam().setState(FlowBeamBorder.BeamState.IDLE);
            }
        }
    }

    private void onBrowserMotionSignal(boolean active) {
        if (!UiStyle.isModern() || motionDecorationsClosed) return;
        MotionArbiter arbiter = MotionArbiter.getInstance();
        if (!active) {
            if (browserActionIdleTimer != null) browserActionIdleTimer.stop();
            arbiter.setBrowserActionActive(motionOwnerKey, false);
            updateBeamForCurrentSession();
            return;
        }
        arbiter.setBrowserActionActive(motionOwnerKey, true);
        if (browserActionIdleTimer != null) browserActionIdleTimer.playFromStart();
        updateBeamForCurrentSession();
    }

    private void syncMotionArbiterBlocking() {
        if (!UiStyle.isModern()) return;
        Runnable work = () -> {
            if (motionDecorationsClosed || windowFullyClosed) return;
            SessionHandle cur = manager.currentSession();
            boolean approval = confirmSheetShowing || (cur != null && com.minion.core.tools.confirm.ConfirmWaitRegistry.pendingFor(cur.id) > 0);
            MotionArbiter.getInstance().setApprovalBlocking(motionOwnerKey, approval);
            MotionArbiter.getInstance().setQuestionBlocking(motionOwnerKey, cur != null && cur.askPending);
        };
        if (Platform.isFxApplicationThread()) work.run(); else Platform.runLater(work);
    }

    private void refreshSessionMarksOnly() {
        if (!UiStyle.isModern()) return;
        Runnable work = () -> {
            if (!UiStyle.isModern()) return;
            for (Tab t : tabs.getTabs()) {
                if (t.getUserData() instanceof SessionHandle) {
                    SessionHandle h = (SessionHandle) t.getUserData();
                    String rawTitle = h.title == null ? "(新会话)" : h.title;
                    applyTabMarkAndTooltip(t, h, rawTitle);
                }
            }
            if (projectSidebar != null) projectSidebar.refreshVisibleMarks();
            if (sessionList != null) sessionList.refresh();
        };
        if (Platform.isFxApplicationThread()) work.run(); else Platform.runLater(work);
    }

    private void updateBeamForCurrentSession() {
        Runnable work = () -> {
            if (motionDecorationsClosed || windowFullyClosed) return;
            FlowBeamBorder beam = inputView != null ? inputView.getFlowBeam() : null;
            if (beam == null) return;
            if (!UiConfig.beamEnabled()) {
                beam.setBeamAllowed(false);
                if (beam.getState() != FlowBeamBorder.BeamState.IDLE) beam.setState(FlowBeamBorder.BeamState.IDLE);
                beamWasRunning = false;
                return;
            }
            SessionHandle h = manager.currentSession();
            if (beamSessionOwner != h) {
                beamSessionOwner = h;
                beamWasRunning = false;
                beamFailedSnoozedSession = null;
            }
            FlowBeamBorder.BeamState target;
            if (h != null && h.running) {
                SessionStatusDecision d = SessionStatusMarks.decide(h);
                boolean browserActive = MotionArbiter.getInstance().isBrowserActionActive() || safeBrowserInFlight(h);
                if (SessionStatusDecision.WAIT_CONFIRM.equals(d.getKind())) target = FlowBeamBorder.BeamState.WAITING;
                else if (browserActive) target = FlowBeamBorder.BeamState.BROWSER;
                else if (h.externalJob != null) target = FlowBeamBorder.BeamState.IDLE;
                else target = FlowBeamBorder.BeamState.THINKING;
            } else if (h != null) {
                SessionStatusDecision d = SessionStatusMarks.decide(h);
                boolean failed = SessionStatusDecision.FAILED.equals(d.getKind());
                boolean completed = SessionStatusDecision.COMPLETED_UNREAD.equals(d.getKind())
                        || SessionStatusDecision.COMPLETED_READ.equals(d.getKind());
                if (failed && beamFailedSnoozedSession != h) target = FlowBeamBorder.BeamState.FAILED;
                else if (completed && (beamWasRunning || beam.getState() == FlowBeamBorder.BeamState.DONE))
                    target = FlowBeamBorder.BeamState.DONE;
                else target = FlowBeamBorder.BeamState.IDLE;
            } else {
                target = FlowBeamBorder.BeamState.IDLE;
            }
            beamWasRunning = h != null && h.running;
            if (target != FlowBeamBorder.BeamState.FAILED && beamFailedResetTimer != null) beamFailedResetTimer.stop();
            if (beam.getState() != target) beam.setState(target);
            if (target == FlowBeamBorder.BeamState.FAILED) scheduleBeamFailedReset(h);
        };
        if (Platform.isFxApplicationThread()) work.run(); else Platform.runLater(work);
    }

    private boolean safeBrowserInFlight(SessionHandle h) {
        try { return h != null && manager.browserInFlight(h) != null; }
        catch (RuntimeException ignored) { return false; }
    }

    private void scheduleBeamFailedReset(SessionHandle session) {
        if (beamFailedResetTimer == null) {
            beamFailedResetTimer = new PauseTransition(Duration.seconds(3));
        }
        if (beamFailedResetTimer.getOnFinished() == null) {
            beamFailedResetTimer.setOnFinished(e -> {
                SessionHandle cur = manager.currentSession();
                if (cur != null && !cur.running) beamFailedSnoozedSession = cur;
                FlowBeamBorder beam = inputView != null ? inputView.getFlowBeam() : null;
                if (beam != null && beam.getState() == FlowBeamBorder.BeamState.FAILED) beam.setState(FlowBeamBorder.BeamState.IDLE);
            });
        }
        beamFailedResetTimer.stop();
        beamFailedResetTimer.playFromStart();
    }

    private void syncTaskCapsuleFromStrip() {
        Runnable work = () -> {
            if (taskCapsule == null) return;
            SessionHandle h = manager.currentSession();
            List<com.minion.core.agent.TaskBoardModel.BoardRow> rows = (h == null || h.deleted || !h.isLoaded())
                    ? java.util.Collections.<com.minion.core.agent.TaskBoardModel.BoardRow>emptyList()
                    : com.minion.core.agent.TaskBoardModel.currentSnapshot(h.session, manager.backgroundRegistryOf(h.id));
            String summary = "";
            if (!rows.isEmpty()) {
                String state = com.minion.core.agent.TaskBoardModel.reconciliation(h.session);
                String browser = "";
                if (safeBrowserInFlight(h)) {
                    com.minion.core.tools.browser.BrowserTabHandle.Step step = manager.browserInFlight(h);
                    if (step != null && step.label() != null) browser = step.label();
                }
                summary = TaskStrip.summaryText(rows, state, browser);
            }
            long turnStart = (h != null && h.session != null && h.session.taskState != null)
                    ? h.session.taskState.turnStartedAt : 0L;
            long elapsed = turnStart > 0 ? Math.max(0L, (System.currentTimeMillis() - turnStart) / 1000L) : 0L;
            capsuleOwner = h;
            if (!UiConfig.taskCapsuleEnabled()) {
                capsuleOwner = null;
                taskCapsule.setDecorativeMotionAllowed(false);
                taskCapsule.setHasActiveTask(false);
                return;
            }
            applyRowsToCapsule(taskCapsule, rows, summary, elapsed, h != null && !h.deleted && h.running);
        };
        if (Platform.isFxApplicationThread()) work.run(); else Platform.runLater(work);
    }

    /** 03 胶囊投影（默认按活动运行态投影）：把与原 TaskStrip 同源的 BoardRow 列表映射进 TaskCapsule。 */
    public static void applyRowsToCapsule(TaskCapsule capsule,
                                          List<com.minion.core.agent.TaskBoardModel.BoardRow> rows,
                                          String summary, long elapsedSeconds) {
        applyRowsToCapsule(capsule, rows, summary, elapsedSeconds, true);
    }

    /** 03 胶囊投影：有活动任务（会话运行中或明确有待办步骤未完成）才显示；纯已结束残留行隐藏且停止按钮只在 sessionRunning 时可用。 */
    public static void applyRowsToCapsule(TaskCapsule capsule,
                                          List<com.minion.core.agent.TaskBoardModel.BoardRow> rows,
                                          String summary, long elapsedSeconds, boolean sessionRunning) {
        if (capsule == null) return;
        List<com.minion.core.agent.TaskBoardModel.BoardRow> safeRows = rows != null
                ? rows : java.util.Collections.<com.minion.core.agent.TaskBoardModel.BoardRow>emptyList();
        if (safeRows.isEmpty() || (!sessionRunning && !hasUnfinishedCapsuleSteps(safeRows))) {
            capsule.setTaskData("", 0, 0, 0, java.util.Collections.<TaskCapsule.Step>emptyList(), false);
            capsule.setHasActiveTask(false);
            return;
        }
        int[] counts = TaskStrip.counts(safeRows);
        List<TaskCapsule.Step> steps = new ArrayList<TaskCapsule.Step>();
        for (com.minion.core.agent.TaskBoardModel.BoardRow r : safeRows) {
            String status = TaskStrip.isDone(r) ? "done" : TaskStrip.isFailed(r) ? "failed"
                    : TaskStrip.isActive(r) ? "running" : "pending";
            steps.add(new TaskCapsule.Step(TaskStrip.clip(r.title, 60), status));
        }
        capsule.setTaskData(summary, counts[0], counts[1], Math.max(0L, elapsedSeconds), steps, sessionRunning);
        capsule.setHasActiveTask(true);
    }

    /** 是否存在明确未完成的待办步骤（pending / in_progress / waiting / needs_review）；已完成、失败、取消、过期不算。 */
    public static boolean hasUnfinishedCapsuleSteps(List<com.minion.core.agent.TaskBoardModel.BoardRow> rows) {
        if (rows == null) return false;
        for (com.minion.core.agent.TaskBoardModel.BoardRow r : rows) {
            if (r == null) continue;
            String outcome = TaskStrip.outcome(r);
            if (com.minion.core.agent.TaskBoardModel.OUTCOME_PENDING.equals(outcome)
                    || com.minion.core.agent.TaskBoardModel.OUTCOME_IN_PROGRESS.equals(outcome)
                    || com.minion.core.agent.TaskBoardModel.OUTCOME_WAITING.equals(outcome)
                    || com.minion.core.agent.TaskBoardModel.OUTCOME_NEEDS_REVIEW.equals(outcome)) return true;
        }
        return false;
    }
}
