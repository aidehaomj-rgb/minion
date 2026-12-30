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
import com.minion.core.tools.browser.TabSummaryCache;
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

 * <p>线程：帧解码一条线程（不等任何锁，模型跑长动作时画面照样走）；面板发起的会话调用一条线程（按钮、状态轮询，串行）；
 * 「接管 / 继续」的内核调用另有一条线程（不排在会等会话锁的轮询后面）；Chrome 的页签清单在 {@link TabSummaryCache} 自己的线程上刷新，
 * 镜像线程和界面线程只读它的快照。跨线程只碰 volatile 字段和并发表；界面的读写一律在界面线程上。
 *
 * <p>看哪一页（浏览器对标 P0-5，2026-12-25）：默认「跟随模型」——画面跟着模型（这个会话和它派出的浏览器子 Agent）正在操作的页签走，
 * 模型 open / switch_tab / 新开页签，这里自动跟。用户在下拉里手动选一个页签只是想看一眼：只改画面看哪一页，进入「手动查看」，
 * <b>绝不改模型工具的页签句柄</b>；状态行写明「正在手动查看：…（模型仍在原标签操作）」，点「恢复跟随」回到跟随。
 * 手动查看别的页签时，面板自己的地址栏 / 后退 / 前进 / 刷新 / 截图落在正在看的那一页上（一次性的临时句柄），模型的光标不画在这张画面上。
 * 跟着 / 看着的那个页签被关掉了：不拿列表里第一个页签顶上，状态行说明目标页签已关闭。
 * tools.json 的 {@code browser.mirrorFollowModel=false} 恢复 2.4.40 的旧下拉逻辑（有句柄时手动选页签会改绑模型的句柄），
 * {@code browser.mirrorFallbackFirstTab=true} 恢复找不到就跳第一个页签。</p>
 *
 * <p>接管 / 继续（浏览器对标 P0-6，2026-12-25）：都经 {@link PanelTakeoverGateway} 问内核真实的状态——点「继续」时没在接管 / 暂停就直说，
 * 登录暂停可以由用户确认、结果不确定的动作让用户选「已执行 / 未执行」，状态行说的和模型实际被不被拦一致；点「接管」只置位一次。
 * tools.json 的 {@code browser.takeoverPanelUnifiedResume=false} 恢复 2.4.40 的按钮逻辑。</p>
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
        /** 2.4.46 这张页签的租约属于谁：当前对话 / 子任务 / 其它对话（空串 = 没有租约，不标） */
        final String ownerTag;
        TabItem(String targetId, String title, String url) { this(targetId, title, url, ""); }
        TabItem(String targetId, String title, String url, String ownerTag) {
            this.targetId = targetId; this.title = title; this.url = url; this.ownerTag = ownerTag == null ? "" : ownerTag;
        }
        @Override public String toString() { return ownerTag + (title.isEmpty() ? "(无标题)" : title) + " — " + url; }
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

    // ==================== 看哪一页：跟随模型 / 手动查看（浏览器对标 P0-5） ====================
    enum DisplayMode {
        /** 画面跟着模型正在操作的页签走（默认） */
        FOLLOW_MODEL,
        /** 用户在下拉里手动选了一个页签，只看那一页；模型操作哪个页签不受影响 */
        MANUAL_LOCKED
    }

    /** 清单多久没刷新成功就不拿它判断「页签还在不在」 */
    static final long FRESH_LIST_MS = 10000L;
    static final String MANUAL_VIEW_PREFIX = "正在手动查看：";
    static final String MANUAL_VIEW_SUFFIX = "（模型仍在原标签操作）";
    static final String MODEL_MOVED_TEXT = "；模型已切换到其它页（点恢复跟随同步）";
    static final String GONE_FOLLOWING_TEXT = "正在跟随的目标页签已关闭或不存在（点恢复跟随可重新对齐）";
    static final String GONE_LOCKED_TEXT = "正在手动查看的页签已关闭或不存在（点恢复跟随可重新对齐）";
    static final String FOLLOW_RESUMED_TEXT = "已恢复跟随模型：画面跟着模型正在操作的页签走";
    // ==================== 接管 / 继续（浏览器对标 P0-6） ====================
    static final String TAKEOVER_LABEL = "用户点击人工接管";
    static final String TAKEOVER_PENDING_TEXT = "正在请求接管…";
    static final String RESUME_PENDING_TEXT = "正在处理「继续」…";
    static final String RESUMED_TEXT = "已继续：模型可以接着操作浏览器";
    static final String IDLE_RESUME_TEXT = "当前未处于接管/暂停状态，模型可直接操作";
    static final String UNCERTAIN_ASK_TEXT = "需要你核对上一个动作的结果：在下面选「已执行」或「未执行」（不选之前模型一直被拦着，不会重放）";
    static final String LOGIN_ASK_TEXT = "登录 / 验证码暂停：处理完了点「已登录，继续」";
    static final String CANCELLED_TEXT = "已取消：浏览器保持原样（模型仍被拦着），核对之后再点「继续」";
    private static final String IDLE = PanelTakeoverGateway.IDLE, USER_TAKEOVER = PanelTakeoverGateway.USER_TAKEOVER,
            PAUSED_LOGIN = PanelTakeoverGateway.PAUSED_LOGIN, UNCERTAIN_WRITE = PanelTakeoverGateway.UNCERTAIN_WRITE,
            PAUSED_OTHER = PanelTakeoverGateway.PAUSED_OTHER, RESUME = PanelTakeoverGateway.RESUME,
            APPLIED = PanelTakeoverGateway.APPLIED, NOT_APPLIED = PanelTakeoverGateway.NOT_APPLIED,
            CONFIRM_LOGIN = PanelTakeoverGateway.CONFIRM_LOGIN;
    private static final java.util.Set<String> TAKEOVER_STATES = new java.util.HashSet<String>(java.util.Arrays.asList(
            IDLE, USER_TAKEOVER, PAUSED_LOGIN, UNCERTAIN_WRITE, PAUSED_OTHER));

    /** 「继续」点下去之后怎么走：由内核当时的状态决定（纯函数，界面和测试共用） */
    static final class ResumePlan {
        /** 出发时的状态 */
        final String state;
        /** 这一次调内核用的口径 */
        final String resolution;
        final String message;
        /** 调内核之前先让用户选一下（结果不确定的动作：已执行 / 未执行） */
        final boolean askFirst;
        /** 内核不肯直接恢复时再问用户一次（登录暂停：确认已经登录） */
        final boolean confirmAfterRefusal;
        /** false = 不调内核，只把 message 说出来 */
        final boolean callKernel;

        ResumePlan(String state, String resolution, String message, boolean askFirst, boolean confirmAfterRefusal, boolean callKernel) {
            this.state = state;
            this.resolution = resolution;
            this.message = message;
            this.askFirst = askFirst;
            this.confirmAfterRefusal = confirmAfterRefusal;
            this.callKernel = callKernel;
        }
    }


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
    /** 画面此刻看（要看）的那个页签：跟随时是模型正在操作的页签，手动查看时是用户选的那一页；只给画面用，绝不改模型工具的 tabHandle 绑定 */
    private volatile String displayTargetId;
    private volatile DisplayMode displayMode = DisplayMode.FOLLOW_MODEL;
    /** 手动查看的那个页签的标题（状态行用） */
    private volatile String lockedTitle = "";
    /** 开始手动查看那一刻模型在操作的页签：之后模型换到别的页签了，状态行才提示（一上来就看别的页不算「模型切换了」） */
    private volatile String modelTargetAtLock = "";
    /** 跟随的线索：主窗口自动展开时给的页签 / 光标桥刚看到模型动过的页签，以及记线索那一下这个会话自己的句柄绑的页签
     *  （句柄后来换过页，线索就过期）。镜像线程和界面线程都会写，各自整串替换；读取只看 volatile */
    private volatile String followHint = "", hintOwnTarget = "";
    private volatile String lastObservedTarget = "";
    /** 2.4.46 面板所在的窗口是个 Stage 且被最小化：观看挂起（只在 browser.mirrorViewerSuspendedEnabled 开着时才会是 true） */
    private volatile boolean stageIconifiedViewerSuspended;
    private javafx.stage.Window watchedWindow;
    private final javafx.beans.value.ChangeListener<Boolean> viewerIconified = (observable, was, is) -> refreshViewerSuspended(is);
    private final javafx.beans.value.ChangeListener<javafx.stage.Window> viewerWindow = (observable, was, is) -> watchViewerStage(is);
    /** 占位文字的默认值（没有画面 / 没启动浏览器时） */
    private static final String DEFAULT_PLACEHOLDER = "还没有画面。\n浏览器插件启用后，模型第一次用浏览器工具时 Chrome 会自动启动；\n也可以在 设置 → 插件与工具 → 浏览器操作 里点「启动浏览器」。";
    /** 模型（这个会话家族）此刻在操作的页签：镜像线程每次解析时更新；手动查看时状态行和光标规则据此提示 */
    private volatile String modelTargetId = "";
    /** 跟着 / 看着的那个页签在 Chrome 里已经找不到了 */
    private volatile boolean targetGone;
    /** 下面两个只在 displayLock 里读写：解析时这个目标是什么时候成为要看的目标的——清单比它还旧时不能据此说「已经不在了」 */
    private String lastWant = "";
    private long wantSinceEpoch = 0L;
    private final Object displayLock = new Object();
    /** 旧下拉逻辑给句柄绑页签的口子（测试换成计数的）：只在 mirrorFollowModel=false 的回退分支里用 */
    interface TabBinder { void bind(BrowserTabHandle handle, String targetId); }
    TabBinder tabBinder = BrowserTabHandle::bind;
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

    // ==================== 页签清单快照 / 接管网关（浏览器对标 P0-5、P0-6） ====================
    /** Chrome 页签摘要的只读快照：镜像线程和界面线程只读它，不等会话的锁、不等 I/O */
    private final TabSummaryCache tabCache;
    /** 面板「接管 / 继续」怎么跟内核说话（测试换成假的） */
    PanelTakeoverGateway takeoverGateway = new ReflectivePanelTakeoverGateway();
    /** 「接管 / 继续」的内核调用：单独一条线程，不排在会等会话锁的状态轮询后面（模型跑长动作时点接管才来得及生效） */
    private final ExecutorService takeoverCalls;
    /** 等用户在面板上选一下（已执行 / 未执行 / 已登录）时挂着的那一份方案；只在界面线程上读写 */
    private volatile ResumePlan pendingChoice;
    /** 手动查看（或者跟着的页签没了）时才出来：点了回到跟随模型。平时不占位置 */
    private final Button followButton = new Button("恢复跟随");
    /** 内核要用户明确选一下时才出现的一行（只在用户点了「继续」之后）：不弹窗口、不抢焦点 */
    private final FlowPane choiceBar = new FlowPane(6, 4);
    private final Label choiceLabel = new Label();
    private final Button choicePrimary = new Button();
    private final Button choiceSecondary = new Button();
    private final Button choiceCancel = new Button("取消");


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
                // 换页签时留不留这条调试连接：tools.json 的 browser.mirrorReuseConnection，每次换页签现看
                m.setReuseConnectionSupplier(() -> { BrowserManager manager = managers.get(); return manager == null || manager.config().mirrorReuseConnection; });
                // 实时画面的单帧字节预算：tools.json 的 browser.mirrorByteBudgetEnabled / mirrorFrameByteBudget / mirrorByteBudgetIntervalMs，每帧现看；
                // 浏览器管理器还没有（没配置浏览器）时按关
                m.setByteBudgetSuppliers(() -> { BrowserManager manager = managers.get(); return manager != null && manager.config().mirrorByteBudgetEnabled; },
                        () -> { BrowserManager manager = managers.get(); return manager == null ? 0 : manager.config().mirrorFrameByteBudget; },
                        () -> { BrowserManager manager = managers.get(); return manager == null ? 0L : manager.config().mirrorByteBudgetIntervalMs; });
                // 2.4.46 后台页兜底截图恢复与观看挂起：config.properties 的 browser.mirrorHiddenShotRecoverEnabled / mirrorHiddenRetryMs /
                // mirrorViewerSuspendedEnabled，每次用到时现读
                m.setHiddenShotRecoverSuppliers(
                        () -> { com.minion.core.config.Config c = MinionApp.config(); return c == null || c.browserMirrorHiddenShotRecoverEnabled(); },
                        () -> { com.minion.core.config.Config c = MinionApp.config(); return c == null ? 4000 : c.browserMirrorHiddenRetryMs(); });
                return m; });
    }

    BrowserDockPane(Supplier<BrowserManager> managers, Supplier<Workspace> workspaces, Supplier<Integer> maxFps, Mirrors mirrors) {
        this.managers = managers == null ? () -> null : managers;
        this.workspaces = workspaces == null ? () -> null : workspaces;
        this.maxFps = maxFps == null ? () -> 0 : maxFps;
        this.mirrors = mirrors;
        this.decoder = Executors.newSingleThreadExecutor(runnable -> daemon(runnable, "minion-browser-decode"));
        this.calls = Executors.newSingleThreadScheduledExecutor(runnable -> daemon(runnable, "minion-browser-panel"));
        this.takeoverCalls = Executors.newSingleThreadExecutor(runnable -> daemon(runnable, "minion-browser-takeover"));
        // 页签清单在它自己的线程上刷新；读的人只拿快照。清单变了就催镜像重查目标（模型新开 / 关掉了页签，画面跟得上）
        tabCache = new TabSummaryCache(TabSummaryCache.panelLoader(managers));
        tabCache.setListener((cache, changed, problem) -> {
            final TabSummaryCache.Snapshot fresh = cache.snapshot();
            final String why = problem;
            runOnFx(() -> {
                if (closed) return;
                if (shown) applyTabRows(fresh);
                if (why != null) say("页签清单取不到：" + why);
            });
            if (changed) { BrowserMirror current = mirror; if (current != null) current.poke(); }
        });
        getStyleClass().add("workspace-browser");
        status.getStyleClass().add("artifact-meta");
        status.setMaxWidth(Double.MAX_VALUE);
        placeholder.setText(DEFAULT_PLACEHOLDER);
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
        installViewerStageListener();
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
        followButton.setTooltip(new Tooltip("画面回到跟着模型正在操作的页签走（手动查看不改模型操作哪个页签）"));
        followButton.setVisible(false);
        followButton.setManaged(false);
        followButton.setOnAction(e -> resumeFollow());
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
        FlowPane buttons = new FlowPane(6, 4, back, forward, reload, takeOver, resume, shot, followButton, showWindow, pickToggle);
        choiceLabel.setWrapText(true);
        choiceLabel.setMaxWidth(440);
        choicePrimary.setOnAction(e -> answerChoice(true));
        choiceSecondary.setOnAction(e -> answerChoice(false));
        choiceCancel.setOnAction(e -> cancelChoice());
        choiceBar.getChildren().addAll(choiceLabel, choicePrimary, choiceSecondary, choiceCancel);
        choiceBar.setPadding(new Insets(2, 0, 2, 2));
        choiceBar.setVisible(false);
        choiceBar.setManaged(false);
        VBox bar = new VBox(6, head, where, buttons, pickBar, choiceBar);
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

    /** 当前会话换了（null = 没有活动会话）：镜像跟着换目标，状态和页签清单重读；会话真的换了时，手动查看、跟随线索、「目标已关闭」一并清掉 */
    void setSession(String sessionId) {
        String nextId = sessionId == null || sessionId.trim().isEmpty() ? null : sessionId;
        boolean changed = !java.util.Objects.equals(this.sessionId, nextId);
        this.sessionId = nextId;
        if (changed) clearDisplayChoice();
        if (changed && leaseFollowConfigOn()) {   // 2.4.46 换了对话：上一个对话的残帧不留在这块画面上
            pendingFrame = null;
            view.setImage(null);
            frameCssWidth = 0;
            frameCssHeight = 0;
            placeholder.setText("正在接入当前对话的浏览器页签…");
        }
        if (pickToggle.isSelected()) exitPickMode();
        BrowserMirror current = mirror;
        if (current != null) current.poke();
        if (shown) {
            if (changed) tabCache.reset();   // 换会话：页签清单从没加载过的状态重新来
            reloadTabs();
            pollNow();
        }
        if (cursorBridge != null) {
            if (changed) cursorBridge.onSessionIdChanged();
            else cursorBridge.triggerRefresh();
        }
        if (this.sessionId == null) say("没有活动会话");
        runOnFx(this::render);
    }

    /**
     * 自动展开到某个正在驱动浏览器的页签（主窗口在模型打开页面 / 光标桥第一次看到动作时调）：sessionId 仍用于工具/状态，
     * preferredTargetId 是「模型此刻在那一页上动」的线索，只给画面用，不动模型句柄。
     * 跟随模式下画面先看它；线索所在的页签被关掉、或者这个会话自己的页签句柄换了页，线索自动作废。
     * 用户正手动看着别的页签时不拽走画面，只把线索记下（恢复跟随时用）。
     */
    void setSessionForDisplay(String sessionId, String preferredTargetId) {
        String nextId = sessionId == null || sessionId.trim().isEmpty() ? null : sessionId;
        boolean changed = !java.util.Objects.equals(this.sessionId, nextId);
        setSession(sessionId);
        String preferred = preferredTargetId == null ? "" : preferredTargetId.trim();
        if (preferred.isEmpty()) return;
        synchronized (displayLock) {
            followHint = preferred;
            hintOwnTarget = ownTarget();
            if (displayMode == DisplayMode.MANUAL_LOCKED && !changed) return;   // 用户正手动看着别的页签：不拽走
            displayMode = DisplayMode.FOLLOW_MODEL;
            displayTargetId = preferred;
            lockedTitle = "";
            modelTargetAtLock = "";
        }
        targetGone = false;
        BrowserMirror current = mirror;
        if (current != null) current.poke();
        runOnFx(this::render);
    }

    String displayTargetId() { return displayTargetId; }

    /** 画面现在是跟随模型还是手动查看 */
    DisplayMode displayMode() { return displayMode; }

    /** 这个会话自己的页签句柄现在绑的页签（没句柄 / 没绑是空串）：只读一张并发表和一个 volatile 字段，不拿锁 */
    private String ownTarget() {
        BrowserManager manager = managers.get();
        BrowserTabHandle handle = manager == null || sessionId == null ? null : manager.tabHandle(sessionId);
        return handle != null && handle.bound() && handle.targetId() != null ? handle.targetId() : "";
    }

    /** 会话真的换了：手动查看、跟随线索、「目标已关闭」的提示、挂着的选择一并清掉，回到跟随 */
    private void clearDisplayChoice() {
        synchronized (displayLock) {
            displayMode = DisplayMode.FOLLOW_MODEL;
            displayTargetId = null;
            lockedTitle = "";
            modelTargetAtLock = "";
            followHint = "";
            hintOwnTarget = "";
            lastWant = "";
            wantSinceEpoch = 0L;
        }
        lastObservedTarget = "";
        modelTargetId = "";
        targetGone = false;
        hideChoice();
    }

    private boolean followModelOn(BrowserManager manager) {
        return manager == null || manager.config().mirrorFollowModel;
    }

    private boolean fallbackFirstTabOn(BrowserManager manager) {
        return manager != null && manager.config().mirrorFallbackFirstTab;
    }

    /**
     * 用户在下拉框里挑了一个页签（界面线程）：只改画面看哪一页，进入「手动查看」，<b>不碰模型工具的页签句柄</b>——
     * 模型下一条动作照旧落在它原来的页签上（状态行写明「模型仍在原标签操作」，想跟回模型点「恢复跟随」）。
     */
    void chooseTabForDisplay(TabItem picked) {
        if (picked == null || picked.targetId == null || picked.targetId.trim().isEmpty()) {
            if (picked != null) say("这个页签没有有效的 targetId，切不了画面");
            return;
        }
        BrowserManager manager = managers.get();
        String title = picked.title == null || picked.title.trim().isEmpty() ? picked.url : picked.title;
        if (!followModelOn(manager)) { chooseTabLegacy(picked, manager, title); return; }
        lockDisplayOn(picked.targetId, title);
    }

    /** 只改画面看哪一页、进入手动查看：不动模型句柄，镜像立刻按新的目标换过去 */
    void lockDisplayOn(String targetId, String title) {
        synchronized (displayLock) {
            displayMode = DisplayMode.MANUAL_LOCKED;
            displayTargetId = targetId;
            lockedTitle = title == null ? "" : title;
        }
        modelTargetAtLock = modelTargetId;
        targetGone = false;
        ensureMirrorOnTarget();
        refreshCursorRule();
        runOnFx(this::render);
    }

    /** 用户点了「恢复跟随」（界面线程）：回到跟随模型，画面立刻对齐模型正在操作的页签 */
    void resumeFollow() {
        String model = modelTargetId;
        synchronized (displayLock) {
            displayMode = DisplayMode.FOLLOW_MODEL;
            lockedTitle = "";
            modelTargetAtLock = "";
            followHint = "";
            hintOwnTarget = "";
            lastWant = "";
            wantSinceEpoch = 0L;
            displayTargetId = model.isEmpty() ? null : model;   // 先对齐到上一次解析到的模型目标，镜像线程紧接着重查
        }
        targetGone = false;
        tabCache.refresh();
        ensureMirrorOnTarget();
        BrowserMirror current = mirror;
        if (current != null) current.poke();
        refreshCursorRule();
        say(FOLLOW_RESUMED_TEXT);
        runOnFx(this::render);
    }

    /**
     * 2.4.40 的旧下拉逻辑（tools.json 的 browser.mirrorFollowModel=false 时才走），原样保留作回退：会话有页签句柄时，
     * 手动选页签会把模型的工具句柄改绑到选中的页签上——用户只是想在面板上看一眼别的页签，模型的下一条动作却落到那一页上
     * （旧行为已知的风险）。没有句柄（或绑定抛异常）时才是只改显示。
     */
    private void chooseTabLegacy(TabItem picked, BrowserManager manager, String title) {
        BrowserTabHandle handle = manager == null || sessionId == null ? null : manager.tabHandle(sessionId);
        // 严格隔离（browser.tabLeaseEnforced=true）：下拉只改画面。把模型的句柄改绑到选中的页签，等于让模型去操作一张不在它租约表里的页签——
        // 下一条动作会被隔离挡回去；用户想让它换页签，让模型自己 switch_tab（切换后登记成它的专属页签）
        if (handle != null && (manager == null || !manager.config().tabLeaseEnforced)) {
            try {
                tabBinder.bind(handle, picked.targetId);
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

    /**
     * 界面线程：地址栏「打开」。有模型句柄、而且画面看的就是它绑的那一页时照旧走句柄；无模型句柄、或者手动查看看的是别的页签时，
     * 用一次性临时句柄只在那一个页签上导航（不动模型句柄、不改会话默认当前页）——用户看着 B 页输入地址，开的就该是 B 页。
     */
    private void openAddress() {
        final String url = address.getText();
        BrowserManager manager = managers.get();
        BrowserTabHandle handle = manager == null || sessionId == null ? null : manager.tabHandle(sessionId);
        if (handle != null && !viewingAnotherTab(handle)) { runInSession("打开", false, s -> s.open(url)); return; }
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
        tabCache.start();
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
        tabCache.stop();          // 看不见了就不刷新页签清单（快照留着）
        pendingChoice = null;     // 挂着的「已执行 / 未执行 / 已登录」不再等：要看的时候重新点「继续」
        hideChoice();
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
        tabCache.stop();
        stopPolling();
        if (cursorBridge != null) cursorBridge.close();
        BrowserMirror current = mirror;
        if (current != null) current.close();
        if (pickScene != null) { pickScene.removeEventFilter(KeyEvent.KEY_PRESSED, pickEsc); pickScene = null; }
        decoder.shutdownNow();
        calls.shutdownNow();
        takeoverCalls.shutdownNow();
    }

    // ==================== 工作区可视化光标挂接（只读纯内存会话，不动窗口层级 / 焦点） ====================

    private BrowserSession existingBrowserSession() {
        BrowserManager m = managers.get();
        return m == null ? null : m.existingSession();   // 纯内存：绝不调会启动 Chrome 的 session()
    }

    /** 可视化光标的开关：配置里的开关，加上「画面看的就是模型正在操作的那一页」——手动查看别的页签时，
     *  模型动作的坐标是另一页的，不画在这张画面上（和 HUD 只画当前画面那个页签的事件一个规矩） */
    private boolean cursorSwitchOn() {
        BrowserManager m = managers.get();
        if (m == null || !m.config().agentCursorEnabled) return false;
        if (displayMode != DisplayMode.MANUAL_LOCKED || modelTargetId.isEmpty()) return true;
        String showing = currentTargetId.isEmpty() ? (displayTargetId == null ? "" : displayTargetId) : currentTargetId;
        return modelTargetId.equals(showing);
    }

    /** 画面看哪一页 / 模型在哪一页变了：让光标桥重新看一眼开关（它自己转后台线程读，这里不等） */
    private void refreshCursorRule() {
        BrowserCursorBridge bridge = cursorBridge;
        if (bridge == null) return;
        try { bridge.triggerRefresh(); }
        catch (RuntimeException bridgeClosed) { /* 面板已经关了 */ }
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
        // 2.4.46 观看挂起：面板所在的窗口最小化了就挂起（browser.mirrorViewerSuspendedEnabled 关着时不挂起），每次用到时现读
        fresh.setViewerSuspendedSupplier(() -> stageIconifiedViewerSuspended && viewerSuspendedSwitchOn());
        fresh.start();
    }

    private BrowserMirror.Source source() {
        return new BrowserMirror.Source() {
            @Override public String browserEndpoint() { BrowserManager m = managers.get(); return m == null ? null : m.browserEndpointIfRunning(); }
            @Override public String targetId() { String t = resolveMirrorTarget(); return t == null ? "" : t; }
            @Override public boolean screencastEnabled() { BrowserManager m = managers.get(); return m == null || m.config().screencast; }
        };
    }

    /**
     * 镜像线程（或者想知道「现在该看哪一页」的人）：手动查看看用户选的那一页，否则跟模型正在操作的页签。
     * 页签清单读的是缓存快照（不等会话的锁、不等 I/O）。跟着 / 看着的那个页签在 Chrome 里已经找不到了就返回 null，
     * 状态行说明原因——<b>不拿列表里第一个页签顶上</b>（那一页多半和模型正在看的无关）；只有压根没有目标时才取第一个有效页。
     */
    String resolveMirrorTarget() {
        BrowserManager m = managers.get();
        if (m == null) return null;
        tabCache.refresh();                       // 不等：清单在缓存线程上刷，刷到了缓存会催镜像重查
        String sid = sessionId;
        if (!followModelOn(m)) return resolveLegacyTarget(m, sid);
        String model = sid == null ? "" : followTarget(m, sid);
        boolean modelMoved = !model.equals(modelTargetId);
        modelTargetId = model;
        boolean locked = displayMode == DisplayMode.MANUAL_LOCKED;
        String preferred = locked ? (displayTargetId == null ? "" : displayTargetId) : model;
        boolean specified = !preferred.isEmpty();
        String resolved;
        boolean gone, wasGone = targetGone;
        synchronized (displayLock) {
            long now = System.currentTimeMillis();
            if (!preferred.equals(lastWant)) { lastWant = preferred; wantSinceEpoch = tabCache.currentLoadEpoch(); }
            TabSummaryCache.Snapshot list = tabCache.snapshot();
            // 快照新鲜度看原子加载序号（不靠墙钟毫秒粒度）：要么清单里已经含目标，要么是本次想要目标之后才开始的那一轮加载（loadSeq 严格大于切换时 epoch）。
            // 目标切换前开始、切换后才结束的慢加载（序号不大于 wantSinceEpoch）拿不到 known，不能拿旧清单把刚切的目标误判成「已关闭」。
            boolean known = list.known(now, FRESH_LIST_MS)
                    && (!specified || containsRowTarget(list.rows(), preferred) || list.loadSeq() > wantSinceEpoch);
            resolved = pickMirrorTarget(preferred, specified, known ? list.rows() : null, fallbackFirstTabOn(m));
            gone = specified && resolved == null;
            // 跟随时 displayTargetId 就是画面此刻看的那一页：要跟的页签，或者没指定目标时取到的列表第一个有效页
            if (!locked) displayTargetId = resolved != null ? resolved : specified ? preferred : null;
        }
        targetGone = gone;
        if (gone != wasGone || (locked && modelMoved)) {
            runOnFx(this::render);
            if (locked && modelMoved) refreshCursorRule();
        }
        return resolved;
    }

    /**
     * 2.4.40 的解析（tools.json 的 browser.mirrorFollowModel=false 时才走）：显示覆盖（下拉选的 / 自动展开给的）优先，
     * 其次句柄绑的页签、会话当前的页签；显示覆盖不由这里改写（一直压着模型的目标，直到换会话）。清单同样读缓存快照。
     */
    private String resolveLegacyTarget(BrowserManager m, String sid) {
        String override = displayTargetId;
        String fallback = sid == null ? "" : m.mirrorTargetId(sid);
        String preferred = override != null && !override.trim().isEmpty() ? override.trim() : fallback == null ? "" : fallback.trim();
        boolean specified = !preferred.isEmpty();
        String resolved;
        boolean gone, wasGone = targetGone;
        synchronized (displayLock) {
            long now = System.currentTimeMillis();
            if (!preferred.equals(lastWant)) { lastWant = preferred; wantSinceEpoch = tabCache.currentLoadEpoch(); }
            TabSummaryCache.Snapshot list = tabCache.snapshot();
            boolean known = list.known(now, FRESH_LIST_MS)
                    && (!specified || containsRowTarget(list.rows(), preferred) || list.loadSeq() > wantSinceEpoch);
            resolved = pickMirrorTarget(preferred, specified, known ? list.rows() : null, fallbackFirstTabOn(m));
            gone = specified && resolved == null;
        }
        targetGone = gone;
        if (gone != wasGone) runOnFx(this::render);
        return resolved;
    }

    /**
     * 模型此刻在操作的页签（镜像线程上调；不拿会话的锁去读清单）：先是线索——主窗口自动展开时给的页签、光标桥刚看到模型动过的页签
     * （线索还得是这个会话家族的页签句柄正指着 / 正在操作的那一页才算数，别的对话在动的页签不跟）。这个会话自己的页签句柄后来
     * 换过页（它自己 switch_tab / 新开了页签），线索过期，跟句柄走。没有线索按这个会话家族绑定的页签，再没有退回会话当前的默认页签
     * （和以前一样的解析）。空串 = 不知道。
     */
    private String followTarget(BrowserManager m, String sid) {
        String ownNow = ownTarget();
        String hint = followHint == null ? "" : followHint;
        if (!hint.isEmpty() && !hintOwnTarget.equals(ownNow)) hint = "";   // 会话自己的句柄换过页：线索过期
        String observed = cursorBridge == null ? "" : cursorBridge.lastObservedTargetId();
        if (observed == null) observed = "";
        if (!observed.isEmpty() && !observed.equals(lastObservedTarget)) {   // 模型刚在某个页签上动过
            lastObservedTarget = observed;
            followHint = observed;
            hintOwnTarget = ownNow;
            hint = observed;
        }
        if (!hint.isEmpty()) {
            String corroborated = m.familyActiveTargetId(null, sid);
            if (corroborated != null && hint.equals(corroborated.trim())) return hint;
        }
        String family = m.familyActiveTargetId(sid, sid);
        if (leaseFollowConfigOn()) {   // 2.4.46 租约优先：本会话正在用的页签，其次家族里最近在用的；都没有才走原来的回退链
            String ownLease = m.leasedMirrorTargetId(sid);
            if (ownLease != null && !ownLease.trim().isEmpty()) return ownLease.trim();
            String familyLease = m.familyRecentLeasedTargetId(sid);
            if (familyLease != null && !familyLease.trim().isEmpty()) return familyLease.trim();
        }
        if (family != null && !family.trim().isEmpty()) return family.trim();
        String legacy = m.mirrorTargetId(sid);
        return legacy == null ? "" : legacy.trim();
    }

    /**
     * 该看哪一页（纯函数）。{@code targetSpecified} = 确实指定了要看的目标（手动选的、模型句柄指着的）；
     * {@code summaries} 是 Chrome 现在的页签清单，null = 还不知道。
     * <ul>
     *   <li>指定了、清单还不知道：按指定的来（下一轮再核对）；</li>
     *   <li>指定了、清单里有：就是它；</li>
     *   <li>指定了、清单里没有（那一页被关掉了）：null——不拿别的页冒充；{@code fallbackFirstTab=true} 才退回 2.4.40 的「列表第一个」；</li>
     *   <li>没指定：清单里第一个有效页；清单还不知道是 null。</li>
     * </ul>
     */
    static String pickMirrorTarget(String preferredTargetId, boolean targetSpecified, List<String[]> summaries, boolean fallbackFirstTab) {
        String want = preferredTargetId == null ? "" : preferredTargetId.trim();
        if (targetSpecified && !want.isEmpty()) {
            if (summaries == null) return want;
            for (String[] row : summaries)
                if (row != null && row.length > 0 && want.equals(row[0] == null ? null : row[0].trim())) return want;
            return fallbackFirstTab ? firstTab(summaries) : null;
        }
        return summaries == null ? null : firstTab(summaries);
    }

    private static boolean containsRowTarget(List<String[]> rows, String preferred) {
        if (preferred == null || preferred.isEmpty() || rows == null) return false;
        for (String[] row : rows) if (row != null && row.length > 0 && preferred.equals(row[0] == null ? null : row[0].trim())) return true;
        return false;
    }

    private static String firstTab(List<String[]> summaries) {
        for (String[] row : summaries)
            if (row != null && row.length > 0 && row[0] != null && !row[0].trim().isEmpty()) return row[0].trim();
        return null;
    }

    /** 状态行里跟着模式走的那一句（手动查看的提示 / 目标页签已关闭的说明）；没有就 null。只在界面线程上调 */
    private String modeText() {
        if (displayMode == DisplayMode.MANUAL_LOCKED) {
            if (targetGone) return GONE_LOCKED_TEXT;
            String title = lockedTitle == null || lockedTitle.trim().isEmpty() ? "所选页签" : lockedTitle.trim();
            String text = MANUAL_VIEW_PREFIX + title + MANUAL_VIEW_SUFFIX;
            String model = modelTargetId;
            if (!model.isEmpty() && !model.equals(displayTargetId) && !model.equals(modelTargetAtLock)) text += MODEL_MOVED_TEXT;
            return text;
        }
        return targetGone ? GONE_FOLLOWING_TEXT : null;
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
                        if (displayMode == DisplayMode.MANUAL_LOCKED) refreshCursorRule();
                    }
                    selectTab(targetId);
                    syncAddressFromViewedTab();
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
                        if (shownFrame.cssWidth > 0 && shownFrame.cssHeight > 0) {
                            frameCssWidth = shownFrame.cssWidth;   // 推流帧带着页面的 CSS 视口尺寸：以它为准
                            frameCssHeight = shownFrame.cssHeight;
                        } else if (!hiddenShotRecoverConfigOn() || frameCssWidth <= 0 || frameCssHeight <= 0) {
                            // 兜底截图没有 CSS 尺寸：以前一律按截图的像素算。2.4.46 开着时，已经知道页面视口多大就不被截图冲掉，光标坐标映射不抖
                            frameCssWidth = image.getWidth();
                            frameCssHeight = image.getHeight();
                        }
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

    /**
     * 状态行该显示哪一句：按钮的结果（8 秒内）或轮询到的「等待用户」，加上跟模式走的那一句（手动查看 / 目标页签已关闭），
     * 和镜像连接状态同时可见；都没有时只显镜像状态。只在界面线程上调。
     */
    private void render() {
        if (closed) return;
        // 2.4.46 换对话时占位写的是「正在接入…」：画面来了，或者确定浏览器还没启动，就换回默认的那段（只动占位文字，不碰状态行）
        if (leaseFollowConfigOn()) {
            boolean noBrowserYet = mirrorStatus != null && (mirrorStatus.contains("未启动") || mirrorStatus.contains("没有可以显示的页签"));
            if (view.getImage() != null || noBrowserYet) placeholder.setText(DEFAULT_PLACEHOLDER);
        }
        boolean offerFollow = displayMode == DisplayMode.MANUAL_LOCKED || targetGone;
        followButton.setVisible(offerFollow);
        followButton.setManaged(offerFollow);
        long now = System.currentTimeMillis();
        if (cursorWaitingFrame && cursorSwitchOn() && currentCursorMapping().isValid()) {
            cursorWaitingFrame = false;
        }
        if (cursorWaitingFrame && cursorSwitchOn()) { status.setText(CURSOR_WAITING_FRAME_TEXT); return; }
        String base = feedback != null && now < feedbackUntil ? feedback : waitingText != null ? waitingText : null;
        String mode = modeText();
        String head = base != null ? base : "";
        if (mode != null) head = head.isEmpty() ? mode : head + " ｜ " + mode;
        status.setText(head.isEmpty() ? mirrorStatus : head + " ｜ 画面：" + mirrorStatus);
    }

    /** 现在就在界面线程上做；别的线程调就排到界面线程（不在调用线程上等） */
    private static void runOnFx(Runnable action) {
        if (Platform.isFxApplicationThread()) action.run();
        else Platform.runLater(action);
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
            BrowserAudit audit = manager.boundAudit();
            tail = audit == null ? null : audit.tail(LOG_LINES);
            BrowserSession existing = manager.existingSession();   // 纯内存；没有会话或没连浏览器就不碰
            waiting = waitingLineFrom(state, existing);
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
                BrowserTabHandle handle = actingHandle(manager);
                String out = session.asUser(() -> handle == null ? action.run(session)
                        : session.withHandle(handle, () -> action.run(session)));
                say(what + "：" + firstLine(out));
            } catch (IOException | RuntimeException problem) { say(what + "没有做成：" + problem.getMessage()); }
        });
    }

    /**
     * 用户点了「接管」/「继续」（界面线程）。默认走新逻辑：经 {@link PanelTakeoverGateway} 按内核真实的状态分流
     * （tools.json 的 browser.takeoverPanelUnifiedResume=false 时走下面 2.4.40 的旧逻辑）。界面线程只发请求：
     * 点击瞬间先把光标桥闩上、清屏（纯界面内存），内核调用在接管那条线程上。
     */
    /**
     * 后退 / 前进 / 刷新 / 截图 / 地址栏落在哪个页签上：跟随时是模型句柄（没句柄 = 会话当前页，和以前一样）；
     * 手动查看看的是别的页签时落在正在看的那一页上——用一次性的临时句柄，不动模型的句柄（和下拉选页签一个规矩）。
     */
    private BrowserTabHandle actingHandle(BrowserManager manager) {
        BrowserTabHandle handle = manager == null || sessionId == null ? null : manager.tabHandle(sessionId);
        if (!viewingAnotherTab(handle)) return handle;
        BrowserTabHandle temporary = new BrowserTabHandle();
        temporary.bind(displayTargetId);
        return temporary;
    }

    /** 手动查看模式下，画面看的是不是模型句柄绑的那一页以外的页签 */
    private boolean viewingAnotherTab(BrowserTabHandle handle) {
        String viewing = displayTargetId == null ? "" : displayTargetId;
        return displayMode == DisplayMode.MANUAL_LOCKED && !viewing.isEmpty()
                && (handle == null || !handle.bound() || !viewing.equals(handle.targetId()));
    }

    private void takeover(final boolean takeOverNow) {
        if (!unifiedResumeOn()) { takeoverLegacy(takeOverNow); return; }
        say(takeOverNow ? TAKEOVER_PENDING_TEXT : RESUME_PENDING_TEXT);
        if (takeOverNow && cursorBridge != null) cursorBridge.latchTakeover();
        takeoverCalls.execute(() -> {
            try {
                takeOverOrResume(takeOverNow);
            } catch (IOException | RuntimeException problem) {
                if (takeOverNow && cursorBridge != null) cursorBridge.releaseTakeoverLatch();
                say((takeOverNow ? "接管" : "继续") + "没有做成：" + problem.getMessage());
            }
        });
    }

    private boolean unifiedResumeOn() {
        BrowserManager manager = managers.get();
        return manager == null || manager.config().takeoverPanelUnifiedResume;
    }

    /**
     * 2.4.40 的面板按钮逻辑（tools.json 的 browser.takeoverPanelUnifiedResume=false 时才走），原样保留作回退：
     * 点「接管」时光标桥和管理器各置位一次（同一次点击两次 pause）；点「继续」只认「用户接管」，登录暂停 / 结果不确定时
     * 内核报「当前没有用户接管」，而结束了接管、页签上还留着暂停时面板照样说「可以接着操作」。
     */
    private void takeoverLegacy(final boolean takeOverNow) {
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

    /** 后台线程（接管那一条）：「接管」只置位一次；「继续」先问状态再分流 */
    private void takeOverOrResume(final boolean takeOverNow) throws IOException {
        BrowserManager manager = managers.get();
        if (manager == null) { say("浏览器插件没有配置"); return; }
        if (!takeOverNow) { continueFromPanel(manager); return; }
        BrowserSession existing = manager.existingSession();   // 纯内存
        if (existing != null) {
            try { existing.agentActions().clear(TAKEOVER_LABEL); }   // 光标换到新的代次：正在跑的那个动作剩下的事件不再画出来
            catch (RuntimeException cursorQuiet) { /* 光标清不掉也要照常接管 */ }
        }
        JsonObject latch = takeoverGateway.requestTakeover(manager, sessionId);   // 整个按钮只在这里置位一次
        JsonObject view = takeoverGateway.status(manager.existingSession(), manager.tabHandle(sessionId));
        boolean takeover = isTakeover(view);
        if (!takeover && cursorBridge != null) cursorBridge.releaseTakeoverLatch();   // 没接管成：光标不再拦着
        String told = waitingLine(view);
        final String line = takeover && told != null ? told
                : "接管没有做成：内核没有进入「用户接管」状态" + detailOf(view, latch);
        final boolean taken = takeover;
        runOnFx(() -> { if (!closed) { waitingText = taken ? line : null; render(); } });
        say(line);
        pollNow();
    }

    private static boolean isTakeover(JsonObject view) {
        return view != null && (USER_TAKEOVER.equals(text(view, "state")) || bool(view, "userTakeover"));
    }

    private static String detailOf(JsonObject view, JsonObject latch) {
        String reason = text(view, "reason");
        if (reason.isEmpty() && latch != null) reason = text(latch, "reason");
        if (reason.isEmpty() && latch != null) reason = text(latch, "status");
        return reason.isEmpty() ? "" : "（" + firstLine(reason) + "）";
    }

    /** 后台线程：「继续」先问内核现在是什么状态，再决定直接恢复、先让用户选一下、还是只说明 */
    private void continueFromPanel(BrowserManager manager) throws IOException {
        BrowserSession session = manager.existingSession();   // 纯内存
        BrowserTabHandle tab = manager.tabHandle(sessionId);
        ResumePlan plan = planResume(takeoverGateway.status(session, tab));
        if (!plan.callKernel) { say(plan.message); return; }
        if (plan.askFirst) { final ResumePlan waiting = plan; runOnFx(() -> offerChoice(waiting)); return; }
        JsonObject result = takeoverGateway.resume(session, tab, plan.resolution);
        JsonObject after = takeoverGateway.status(session, tab);
        // 登录暂停：内核没直接放行（挡回来了，或者说处理了、页签却还停在登录暂停上）——让用户明确确认一次「已登录」
        if (plan.confirmAfterRefusal && (needsConfirm(result) || PAUSED_LOGIN.equals(stateOf(after)))) {
            final ResumePlan waiting = plan;
            runOnFx(() -> offerChoice(waiting));
            return;
        }
        finishResume(plan, result, after);
    }

    /** 用户在面板上选了（已执行 / 未执行 / 已登录）之后：按选的口径再调一次内核 */
    private void resumeWith(ResumePlan plan, String resolution) throws IOException {
        BrowserManager manager = managers.get();
        BrowserSession session = manager == null ? null : manager.existingSession();
        BrowserTabHandle tab = manager == null || sessionId == null ? null : manager.tabHandle(sessionId);
        JsonObject result = takeoverGateway.resume(session, tab, resolution);
        finishResume(plan, result, takeoverGateway.status(session, tab));
    }

    /** 内核的恢复调用回来了：按它最终的真实状态说，光标闩锁、状态行一并对齐（面板说能继续的时候模型一定不被「用户接管」拦着） */
    private void finishResume(ResumePlan plan, JsonObject result, JsonObject after) {
        final boolean released = after == null ? bool(result, "ok") : !isTakeover(after);
        final String message = resumeMessage(plan, result, after == null ? "" : text(after, "state"));
        final String line = after == null ? null : waitingLine(after);
        runOnFx(() -> {
            if (closed) return;
            pendingChoice = null;
            hideChoice();
            waitingText = line;
            render();
            if (cursorBridge != null) cursorBridge.releaseTakeoverLatchIfResumed(released);
        });
        say(message);
        pollNow();
    }

    /** 界面线程：内核要用户明确选一下时，在工具条下面出一行选项（不弹窗口）。只在用户点了「继续」之后才出 */
    private void offerChoice(ResumePlan plan) {
        if (closed || plan == null) return;
        pendingChoice = plan;
        boolean uncertain = UNCERTAIN_WRITE.equals(plan.state);
        choiceLabel.setText(uncertain ? "上一个动作结果不确定：核对页面 / 服务端之后选一个——" : "这个页签停在登录 / 验证码暂停上：确认你已经处理完了？");
        choicePrimary.setText(uncertain ? "已执行（applied）" : "已登录，继续");
        choiceSecondary.setText(uncertain ? "未执行（not_applied）" : "");
        choiceSecondary.setVisible(uncertain);
        choiceSecondary.setManaged(uncertain);
        choiceBar.setVisible(true);
        choiceBar.setManaged(true);
        say(uncertain ? UNCERTAIN_ASK_TEXT : LOGIN_ASK_TEXT);
    }

    private void hideChoice() {
        if (!Platform.isFxApplicationThread()) { Platform.runLater(this::hideChoice); return; }
        choiceBar.setVisible(false);
        choiceBar.setManaged(false);
    }

    /** 用户在那一行选项里点了「已执行」/「未执行」（结果不确定）或者「已登录，继续」（登录暂停） */
    private void answerChoice(boolean primary) {
        ResumePlan plan = pendingChoice;
        pendingChoice = null;
        hideChoice();
        if (plan == null) return;
        String resolution = UNCERTAIN_WRITE.equals(plan.state) ? (primary ? APPLIED : NOT_APPLIED) : CONFIRM_LOGIN;
        final ResumePlan chosen = new ResumePlan(plan.state, resolution, plan.message, false, false, true);   // 带着所选的口径
        say("正在按你的选择继续…");
        takeoverCalls.execute(() -> {
            try {
                resumeWith(chosen, resolution);
            } catch (IOException | RuntimeException problem) {
                say("继续没有做成：" + problem.getMessage());
            }
        });
    }

    /** 用户没选：什么都不动，浏览器保持原样 */
    private void cancelChoice() {
        pendingChoice = null;
        hideChoice();
        say(CANCELLED_TEXT);
    }

    // ---------- 「继续」怎么走、结果怎么说（纯函数，界面和测试共用） ----------

    /** 内核说的状态：没说按空闲；认不出的按「别的暂停」（不说空闲乱放行） */
    static String stateOf(JsonObject view) {
        String state = view == null ? "" : text(view, "state");
        if (state.isEmpty()) return IDLE;
        return TAKEOVER_STATES.contains(state) ? state : PAUSED_OTHER;
    }

    static String describeState(String state) {
        if (USER_TAKEOVER.equals(state)) return "用户接管";
        if (PAUSED_LOGIN.equals(state)) return "登录 / 验证码暂停";
        if (UNCERTAIN_WRITE.equals(state)) return "结果不确定的动作";
        if (PAUSED_OTHER.equals(state)) return "需要人工处理的暂停";
        return "空闲";
    }

    /**
     * 「继续」点下去之后怎么走：
     * <ul>
     *   <li>没在等谁：不是错误——内核有面板入口就调一下让它自己收尾，没有就直接说明「当前未处于接管 / 暂停状态」；</li>
     *   <li>用户接管：直接恢复；</li>
     *   <li>结果不确定的动作：先让用户核对选「已执行 / 未执行」，选了再按口径恢复（不点一下就当没风险地清掉）；</li>
     *   <li>登录 / 验证码暂停：先直接恢复，内核要明确确认再问用户「已登录？」；</li>
     *   <li>别的暂停：直接恢复；</li>
     *   <li>内核还没有面板恢复入口（基线）时，只有「用户接管」面板解除得了：其余如实说明要在对话里由模型按规矩 resume。</li>
     * </ul>
     */
    static ResumePlan planResume(JsonObject view) {
        String state = stateOf(view), reason = firstLine(text(view, "reason"));
        boolean advanced = bool(view, "panelApi");
        if (USER_TAKEOVER.equals(state)) return new ResumePlan(state, RESUME, null, false, false, true);
        if (IDLE.equals(state)) return advanced ? new ResumePlan(state, RESUME, null, false, false, true)
                : new ResumePlan(state, RESUME, IDLE_RESUME_TEXT, false, false, false);
        if (!advanced) return new ResumePlan(state, RESUME, "还没能继续：" + describeState(state)
                + "只能在对话里由模型按规矩 resume（当前浏览器内核没有给面板留解除它的入口）" + (reason.isEmpty() ? "" : "：" + reason), false, false, false);
        if (UNCERTAIN_WRITE.equals(state)) return new ResumePlan(state, RESUME, null, true, false, true);
        if (PAUSED_LOGIN.equals(state)) return new ResumePlan(state, RESUME, null, false, true, true);
        return new ResumePlan(state, RESUME, null, false, false, true);
    }

    /** 登录暂停下直接恢复被内核挡回来了，是不是要用户明确确认「已登录」才算：内核标了要确认，或者没说去哪了 / 还停在登录暂停上 */
    static boolean needsConfirm(JsonObject result) {
        if (result == null || bool(result, "ok")) return false;
        for (String flag : new String[]{"needsConfirm", "confirmRequired", "needConfirm", "confirm"})
            if (bool(result, flag)) return true;
        String state = text(result, "state");
        return state.isEmpty() || PAUSED_LOGIN.equals(state);
    }

    /** 恢复调用回来之后状态行说的话：按内核最终的真实状态说，不按「调用没抛异常」说 */
    static String resumeMessage(ResumePlan plan, JsonObject result, String afterState) {
        if (plan == null) return "继续没有做成：内核没有应答";
        if (result == null) return IDLE.equals(plan.state) ? IDLE_RESUME_TEXT : "继续没有做成：内核没有应答";
        boolean ok = bool(result, "ok");
        String message = result == null ? "" : firstLine(text(result, "message"));
        String after = afterState == null || afterState.isEmpty() ? (result == null ? "" : text(result, "state")) : afterState;
        boolean idle = after.isEmpty() ? ok : IDLE.equals(after);
        if (IDLE.equals(plan.state) && !ok) return IDLE_RESUME_TEXT;   // 本来就没在等谁：内核的「没有接管」不是错误
        if (ok && idle) {
            if (IDLE.equals(plan.state)) return IDLE_RESUME_TEXT;
            if (APPLIED.equals(plan.resolution) || NOT_APPLIED.equals(plan.resolution))
                return "已记录你的核对（上一个动作" + (APPLIED.equals(plan.resolution) ? "已执行" : "未执行") + "），模型可以接着操作浏览器";
            if (CONFIRM_LOGIN.equals(plan.resolution)) return "已确认登录：模型可以接着操作浏览器";
            return RESUMED_TEXT;
        }
        if (ok) return "已处理「继续」，但页面还在等待人工处理（" + describeState(after) + "）" + (message.isEmpty() ? "" : "：" + message);
        return "继续没有做成：" + (message.isEmpty() ? describeState(after) : message);
    }

    /** 轮询到的「等待用户」在状态行上怎么说：先按老的口径；新逻辑下内核有面板入口、说得出更具体的一句（带作用域的接管 / 登录 / 结果不确定）就用它 */
    private String waitingLineFrom(JsonObject state, BrowserSession existing) {
        if (state == null || !"waiting_user".equals(text(state, "status"))) return null;
        String legacy = state.has("userTakeover") ? TAKING_OVER : "等待用户：" + firstLine(text(state, "reason"));
        if (!unifiedResumeOn()) return legacy;
        try {
            BrowserManager manager = managers.get();
            JsonObject view = takeoverGateway.status(existing, manager == null || sessionId == null ? null : manager.tabHandle(sessionId));
            String finer = bool(view, "panelApi") ? waitingLine(view) : null;
            return finer == null ? legacy : finer;
        } catch (RuntimeException gatewayFailed) { return legacy; }
    }

    /** 某个状态下状态行该说的那句；空闲是 null。内核没有面板入口时只说在等什么，不让人白点「继续」 */
    static String waitingLine(JsonObject view) {
        if (view == null) return null;
        String state = stateOf(view), kernel = firstLine(text(view, "latchState")), reason = firstLine(text(view, "reason"));
        if (IDLE.equals(state)) return null;
        if (USER_TAKEOVER.equals(state)) return kernel.isEmpty() ? TAKING_OVER : "你正在接管：" + kernel + "，做完点「继续」";
        String detail = firstNonEmpty(kernel, reason, describeState(state));
        if (!bool(view, "panelApi")) return "等待用户：" + detail;
        if (UNCERTAIN_WRITE.equals(state)) return "等待用户：" + detail + "——核对后点「继续」选择已执行 / 未执行";
        if (PAUSED_LOGIN.equals(state)) return "等待用户：" + detail + "——处理完点「继续」";
        return "等待用户：" + detail + "（处理后点「继续」）";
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
                BrowserTabHandle handle = actingHandle(manager);
                String out = session.asUser(() -> handle == null ? session.screenshot(file.toString(), false)
                        : session.withHandle(handle, () -> session.screenshot(file.toString(), false)));
                say("截图：" + firstLine(out));
            } catch (IOException | RuntimeException problem) { say("截图没有做成：" + problem.getMessage()); }
        });
    }

    // ==================== 页签下拉 ====================

    /** 页签清单：下拉框立刻按缓存的快照填（不等），再催缓存刷一遍——刷到了由监听更新，取不到的原因也由监听说 */
    private void reloadTabs() {
        tabCache.refresh();
        runOnFx(() -> applyTabRows(tabCache.snapshot()));
    }

    /** 界面线程：下拉框按快照更新。清单不可用/尚未加载成功（reset 后首次加载未完成、IO 瞬时失败）时保留现有清单不闪空；
     *  有效清单没变就不动它（免得把选中的那一项改掉）；变了就选中画面正在看的页签，不在列表里选第一个 */
    private void applyTabRows(TabSummaryCache.Snapshot snapshot) {
        if (snapshot == null || !snapshot.available()) return;
        List<TabItem> items = new ArrayList<TabItem>();
        for (String[] row : snapshot.rows()) items.add(new TabItem(row[0], row[1], row[2], ownerTagOf(row[0])));
        if (sameItems(tabs.getItems(), items)) { syncAddressFromViewedTab(); return; }
        tabs.setItems(FXCollections.observableArrayList(items));
        if (items.isEmpty()) { syncAddressFromViewedTab(); return; }
        selectTab(!currentTargetId.isEmpty() ? currentTargetId : displayTargetId == null ? "" : displayTargetId);
        syncAddressFromViewedTab();
    }

    /** 2.4.46 这张页签的租约属于谁：当前对话 / 子任务 / 其它对话。只读租约表，不连 Chrome；没有租约或开关关着就是空串 */
    private String ownerTagOf(String targetId) {
        if (!leaseFollowConfigOn()) return "";
        BrowserManager m = managers.get();
        String owner = m == null ? null : m.leaseOwnerOfTarget(targetId);
        if (owner == null || owner.trim().isEmpty()) return "";
        owner = owner.trim();
        String sid = sessionId == null ? "" : sessionId;
        if (!sid.isEmpty() && owner.equals(sid)) return "[当前对话] ";
        if (!sid.isEmpty() && owner.startsWith(sid + "-agent-")) return "[子任务] ";
        return "[其它对话] ";
    }

    /** 2.4.46 地址栏跟着当前观看的页签走（browser.mirrorLeaseFollowEnabled）。用户正在地址框里打字时不覆盖；只读内存里已知的页签地址，不连 Chrome */
    private void syncAddressFromViewedTab() {
        if (!leaseFollowConfigOn() || address.isFocused()) return;
        String tid = currentTargetId != null && !currentTargetId.isEmpty() ? currentTargetId : (displayTargetId == null ? "" : displayTargetId);
        if (tid.isEmpty()) return;
        String url = null;
        for (TabItem item : tabs.getItems()) {
            if (item != null && tid.equals(item.targetId)) { url = item.url; break; }
        }
        if (url == null || url.isEmpty()) {
            BrowserManager m = managers.get();
            url = m == null ? null : m.knownTabUrl(tid);   // 只读内存，不连 Chrome
        }
        if (url != null && !url.isEmpty() && !url.equals(address.getText())) address.setText(url);
    }

    /** 2.4.46 观看是否跟着租约走（browser.mirrorLeaseFollowEnabled，默认开；没有配置时按开） */
    private static boolean leaseFollowConfigOn() {
        com.minion.core.config.Config c = MinionApp.config();
        return c == null || c.browserMirrorLeaseFollowEnabled();
    }

    /** 2.4.46 后台页兜底截图恢复的开关（browser.mirrorHiddenShotRecoverEnabled，默认开；没有配置时按开） */
    private static boolean hiddenShotRecoverConfigOn() {
        com.minion.core.config.Config c = MinionApp.config();
        return c == null || c.browserMirrorHiddenShotRecoverEnabled();
    }

    /** 2.4.46 主窗口最小化时挂起观看的开关（browser.mirrorViewerSuspendedEnabled，默认开；没有配置时按开） */
    private static boolean viewerSuspendedSwitchOn() {
        com.minion.core.config.Config c = MinionApp.config();
        return c == null || c.browserMirrorViewerSuspendedEnabled();
    }

    /** 2.4.46 盯着面板所在的窗口：它是个 Stage 且被最小化时挂起观看。只认 Stage 的 iconified，不看窗口是否正在显示
     *  （测试用的 JFXPanel 没有可见窗口，不会被误挂起）。场景换了窗口就把监听挪到新窗口上，旧的解掉 */
    private void installViewerStageListener() {
        sceneProperty().addListener((observable, oldScene, newScene) -> {
            if (oldScene != null) oldScene.windowProperty().removeListener(viewerWindow);
            if (newScene != null) newScene.windowProperty().addListener(viewerWindow);
            watchViewerStage(newScene == null ? null : newScene.getWindow());
        });
    }

    private void watchViewerStage(javafx.stage.Window window) {
        javafx.stage.Window previous = watchedWindow;
        if (previous == window) return;
        watchedWindow = window;
        if (previous instanceof javafx.stage.Stage) ((javafx.stage.Stage) previous).iconifiedProperty().removeListener(viewerIconified);
        boolean iconified = false;
        if (window instanceof javafx.stage.Stage) {
            javafx.stage.Stage stage = (javafx.stage.Stage) window;
            stage.iconifiedProperty().addListener(viewerIconified);
            iconified = stage.isIconified();
        }
        refreshViewerSuspended(iconified);
    }

    private void refreshViewerSuspended(boolean iconified) {
        boolean before = stageIconifiedViewerSuspended;
        stageIconifiedViewerSuspended = iconified && viewerSuspendedSwitchOn();
        if (before != stageIconifiedViewerSuspended) { BrowserMirror current = mirror; if (current != null) current.poke(); }
    }

    private static boolean sameItems(List<TabItem> a, List<TabItem> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            TabItem x = a.get(i), y = b.get(i);
            if (!java.util.Objects.equals(x.targetId, y.targetId) || !java.util.Objects.equals(x.title, y.title)
                    || !java.util.Objects.equals(x.url, y.url) || !java.util.Objects.equals(x.ownerTag, y.ownerTag)) return false;
        }
        return true;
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

    private static boolean bool(JsonObject o, String key) {
        try {
            return o != null && o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
        } catch (RuntimeException notBoolean) { return false; }
    }

    private static String firstNonEmpty(String... options) {
        for (String option : options) if (option != null && !option.isEmpty()) return option;
        return "";
    }

    /** 测试看得到的状态行、画面、页签下拉、操作记录和「显示窗口」 */
    Label statusLabel() { return status; }
    ImageView view() { return view; }
    ComboBox<TabItem> tabBox() { return tabs; }
    TextArea logBox() { return log; }
    Button showWindowButton() { return showWindow; }
    /** 测试看得到：「恢复跟随」、内核要用户选一下时那一行、页签清单缓存 */
    Button followButton() { return followButton; }
    FlowPane choiceBarBox() { return choiceBar; }
    Label choiceLabelBox() { return choiceLabel; }
    Button choicePrimaryButton() { return choicePrimary; }
    Button choiceSecondaryButton() { return choiceSecondary; }
    Button choiceCancelButton() { return choiceCancel; }
    TabSummaryCache tabCache() { return tabCache; }
    /** 镜像线程最近一次解析到的「模型此刻在操作的页签」 */
    String modelTargetForTest() { return modelTargetId; }
}
