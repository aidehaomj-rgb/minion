package com.minion.gui.input;

import com.minion.core.config.Config;
import com.minion.core.llm.ImagePart;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ViewImageTool;
import com.minion.core.ui.input.ComposerDraftStore;
import com.minion.core.ui.input.InputNavPolicy;
import com.minion.core.ui.input.PromptHistoryStore;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.DragEvent;
import javafx.scene.input.Dragboard;
import javafx.scene.input.InputMethodEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.image.Image;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;
import javafx.stage.FileChooser;
import javafx.stage.FileChooser.ExtensionFilter;
import javafx.util.Duration;
import javafx.embed.swing.SwingFXUtils;
import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** 底部输入区：4/9 宽居中大框（上=块行+输入框，下=底部操作行：上传按钮左 + 发送按钮右）+ /命令与 @文件补全弹层。
 *  @文件确认后内联进输入框（@路径 文本，所见即所得；扫描异步后台线程，不卡输入）；/命令、/技能、粘贴、图片为块。
 *  按钮语义：上箭头=发送/补充/回答、变淡箭头=空输入或等待回答、方块=终止（提问挂起时改 Esc 终止）；
 *  背景按状态取色（btn-send-empty #f48771 / btn-send-full #ff947c）。上传按钮（回形针）支持图片和常用文档。
 *  运行中 + 有内容 → 放入待引导区，点击“立即引导”后才补充；等待回答 + 有内容 → 回答；运行中 + 空 → 终止。 */
public class InputView extends VBox {
    /** Early Minion centered the composer at 61.8%; keep it usable in a split and capped on ultrawide. */
    private static final double COMPOSER_WIDTH_SHARE = .618;
    private static final double COMPOSER_COMFORT_WIDTH = 500;
    private static final double COMPOSER_MAX_WIDTH = 960;

    /** 按钮模式：图标/透明度/背景类/动作的判定依据（ANSWER_DIM=提问挂起且空输入，变淡箭头等待输入回答） */
    enum BtnMode { SEND, SEND_DIM, SUPPLEMENT, ANSWER, ANSWER_DIM, STOP }

    private final SessionManager manager;
    private final Config config;
    // Route the native context menu through the same routing as keyboard paste.
    private final TextArea input = new TextArea() {
        @Override public void paste() { pasteFromSystemClipboard(); }
    };
    private final Button sendButton = new Button();
    private final Button uploadButton = new Button();
    private final HBox bottomRow = new HBox(6);
    private final HBox pendingGuideRow = new HBox(8);
    private final Label pendingGuideLabel = new Label();
    private final Button guideNowButton = new Button("立即引导");
    private final Button editGuideButton = new Button("编辑");
    private final Button cancelGuideButton = new Button("取消");
    /** 意图守卫的建议条（路线图 T16）：输入舱上方的一细行，只在守卫给出建议时出现；构造时创建（要用到 manager） */
    private PlanSuggestBar planSuggestBar;
    private final AtomicLong bindingGeneration = new AtomicLong();
    private final ContextRing contextRing = new ContextRing();
    private final SVGPath arrowIcon = IconFactory.send();
    private final SVGPath stopIcon = IconFactory.stop();
    private final SVGPath uploadIcon = IconFactory.attachFile();
    private final SuggestionPopup popup = new SuggestionPopup();
    private final FileSuggester fileSuggester = new FileSuggester();
    /** 块行与块列表：模型 List<InputChip> 与视图 FlowPane 同步维护（增删块后须 refreshChipRow + updateButton） */
    private final List<InputChip> chips = new ArrayList<InputChip>();
    private final FlowPane chipRow = new FlowPane();
    /** 粘贴块占位符序号：保证同框内占位符唯一（[粘贴块N]） */
    private int pasteSeq;
    /** 占位符 → 最近被移除的粘贴块：文本撤销（Ctrl+Z）使占位符重现时恢复块，避免占位文本原样发出 */
    private final Map<String, InputChip> droppedPastes = new LinkedHashMap<String, InputChip>();
    private final Map<SessionHandle,ComposerDraft> drafts=new WeakHashMap<SessionHandle,ComposerDraft>();
    /** M2-2：每个会话一个暂存槽（Ctrl+S 存 / 取），只留内存；键是会话句柄，句柄回收后随之释放 */
    private final Map<SessionHandle,ComposerDraft> stashes=new WeakHashMap<SessionHandle,ComposerDraft>();
    private boolean restoringComposer;
    private long appliedBinding;
    /** reconcile 重入锁：清理占位残片改文本会再触发文本监听 */
    private boolean reconciling;
    private VBox frame; // 大框（弹层锚点）
    /** 输入区三列布局；第 0 列用于运行状态提示，第 1 列保持输入框 61.8% 宽。 */
    private final VBox composerShell = new VBox(6);
    /** 点选问答卡（路线图 T04）：提问挂起期间显示在输入框上方，布局顺序 [状态行, 问答卡, 输入框] */
    private final AskQuestionCard askCard = new AskQuestionCard();
    private CompletionParser.Token lastToken; // 弹层可见时待替换的词
    /** 最近一次 @文件确认内联插入的完整文本（@路径）：该词保持原样时抑制弹层重开 */
    private String inlineJustInserted;
    /** @文件列表后台加载中（防抖：同时只跑一次 walk，完成后自动续载排队目录） */
    private volatile boolean fileLoading;
    /** 加载期间的排队目录（切工作空间连打 @ 时登记，完成后自动续载） */
    private String pendingLoadDir;
    /** @文件扫描线程（daemon 单线程）：同步遍历移出 FX 线程，大项目首次 @ 不卡输入框 */
    private final ExecutorService filePool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "file-suggester");
        t.setDaemon(true);
        return t;
    });
    /** 附件解析线程（daemon 单线程）：图片解码/文档提取/PNG 编码移出 FX 线程，选多个大附件不再冻结界面 */
    private final ExecutorService attachmentPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "minion-attachments");
        t.setDaemon(true);
        return t;
    });
    private volatile SessionHandle current;
    /** 上下文构成估算（主窗口注入）；请求序号用于丢弃过期的后台结果 */
    private java.util.function.Function<SessionHandle, String> contextBreakdown;
    private long breakdownRequests;
    // FX 线程缓存的状态（bindSession/onRunningChanged/onAskChanged 维护）
    private boolean running;
    private boolean askPending;
    private String askQuestion;
    private String askQuestionId;
    /** M1 导航策略（方向键首尾、Home/End 走逻辑行、空输入翻历史）：状态只在界面线程读写 */
    private final InputNavPolicy navPolicy = new InputNavPolicy();
    /** 放行给原生的普通上、下键：按下时记下键和光标，释放时交给策略看动没动 */
    private KeyCode navKeyDown;
    private int navKeyDownCaret;
    /** 输入法组合中（组合文本非空）：回车一律消费（不发送、不插换行，选字交给输入法），导航策略不介入；失焦清成假 */
    private boolean composing;
    private PromptHistoryStore promptHistory;
    /** 草稿跨重启落盘（2.4.44 M3）：由主窗口接线；没接线时只留内存草稿，不读写 .minion/drafts */
    private ComposerDraftStore draftStore;
    /** 草稿变化后的防抖落盘的定时来源（用到时才建，不另起线程） */
    private DraftDelay draftDelay;
    /** 草稿变化后隔这么久落盘一次（这期间再变就重新计时，合并成一次写） */
    static final long COMPOSER_DRAFT_DEBOUNCE_MILLIS = 800;
    /** 历史浏览中：当前显示的条目下标，以及进入历史前保存的草稿 */
    private int historyIndex = -1;
    private String historyDraft = "";
    /** 运行中用户先暂存、尚未点击“立即引导”的内容；不得提前进入模型或聊天事件流。 */

    public InputView(final SessionManager manager, final Config config) { this(manager, config, null); }

    /** @param promptHistory 历史输入存储；null = 用到时按配置取程序目录下的默认位置（测试指向临时目录） */
    InputView(SessionManager manager, Config config, PromptHistoryStore promptHistory) {
        this.manager = manager;
        this.config = config;
        this.promptHistory = promptHistory;
        getStyleClass().addAll("panel-dark", "workbench-composer");
        setAlignment(Pos.TOP_CENTER);

        input.getStyleClass().add("input-textarea");
        input.setTooltip(new Tooltip());
        input.setWrapText(true);
        input.setPrefRowCount(2); // 加一行
        input.setMaxHeight(6 * 24);
        input.setFocusTraversable(true);
        input.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
            if(!input.isFocused())input.requestFocus();
            resetNavigation();
        });
        // reconcile 先于补全解析：占位符增删同步粘贴块后再解析，弹层与发送按钮基于最终文本
        input.textProperty().addListener((obs, ov, nv) -> { if(!restoringComposer){ navPolicy.onTextChanged(nv); updateButton();reconcilePasteChips();onTextChanged();draftChanged(); } });
        input.caretPositionProperty().addListener((obs, ov, nv) -> {if(!restoringComposer)onTextChanged();});
        // 输入法组合态：组合文本非空即组合中；提交或取消后输入法会再来一个空组合的事件
        input.addEventHandler(InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
                e -> composing = e.getComposed() != null && !e.getComposed().isEmpty());
        // 弹层显示改为输入内容驱动：输入框失焦（点击聊天区/侧栏）时关闭，点击输入框本身不关；
        // 焦点进入时刷新文案——设置窗勾选发送键后点回输入框，提示与 tooltip 立即正确
        // 聚焦边框：聚焦时大框边框 #f48771，失焦还原 #232733（frame 构造晚于本监听注册，判空）
        input.focusedProperty().addListener((obs, ov, nv) -> {
            if (frame != null) {
                if (nv) frame.getStyleClass().add("input-frame-focused");
                else frame.getStyleClass().remove("input-frame-focused");
            }
            if (!nv) { popup.hide(); lastToken = null; composing = false; }
            else { updateButton(); updatePrompt(); }
        });

        // 上箭头（Claude Code 同款语义：可发送）；方块 = 终止（图形与样式类由 IconFactory 提供）
        uploadButton.setGraphic(uploadIcon);
        uploadButton.setMinSize(30, 30);
        uploadButton.setPrefSize(30, 30);
        uploadButton.getStyleClass().add("btn-upload");
        uploadButton.setTooltip(new Tooltip("添加附件（图片、PDF、Word、Excel、PPT、文本/代码）"));
        uploadButton.setOnAction(e -> chooseAttachments());

        pendingGuideRow.getStyleClass().add("pending-guide-row");
        pendingGuideRow.setAlignment(Pos.CENTER_LEFT);
        pendingGuideLabel.getStyleClass().add("pending-guide-label");
        pendingGuideLabel.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        pendingGuideLabel.setMinWidth(0);
        HBox.setHgrow(pendingGuideLabel, Priority.ALWAYS);
        guideNowButton.getStyleClass().add("btn-guide-now");
        guideNowButton.setOnAction(e -> sendPendingGuide());
        cancelGuideButton.getStyleClass().add("btn-guide-cancel");
        cancelGuideButton.setOnAction(e -> clearPendingGuide());
        editGuideButton.getStyleClass().add("btn-guide-cancel");
        editGuideButton.setOnAction(e -> {
            if(current!=null)com.minion.gui.dialog.QueueEditor.show(getScene()==null?null:getScene().getWindow(),manager,current,current.pendingGuide());
            refreshPendingGuideRow();
        });
        pendingGuideRow.getChildren().addAll(pendingGuideLabel, editGuideButton, guideNowButton, cancelGuideButton);
        pendingGuideRow.setVisible(false);
        pendingGuideRow.setManaged(false);

        sendButton.setMinSize(36, 36);
        sendButton.setPrefSize(36, 36);
        sendButton.setOnAction(e -> onAction());
        updateButton();

        // 鼠标点击弹层条目：直接插入（弹层侧回调文本，本类执行替换；根因修复：旧接线点击后无插入）
        popup.setOnConfirm(insert -> confirmInsert(insert));

        // 键盘用 capture 阶段过滤器而非 setOnKeyPressed：TextArea 默认按键行为（换行/光标移动）
        // 同为 target 内 handler，bubble 顺序不保证——行为先执行会移动光标触发 onTextChanged 重置弹层
        // 选中、Enter 插入换行关弹层，导致上下键/确认失效；过滤器先于一切 target 内 handler 执行
        input.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            boolean ctrl = e.isControlDown(), shift = e.isShiftDown(), alt = e.isAltDown(), meta = e.isMetaDown();
            boolean enterSends = config.enterSends();
            // M1：按了方向键、Home/End 和修饰键以外的键，上、下键的待机作废（历史浏览不受影响）
            if (!isNavigationKey(e.getCode()) && !isModifierKey(e.getCode())) navPolicy.onOtherKey();
            // §10.1 Vim 模式（/vim 开关）：NORMAL 下拦截可打印键与方向键走状态机；
            // INSERT 放行原生输入（中文输入法不受干扰）；Esc 回 NORMAL。发送键仍优先。
            if (vimActive()) {
                if (handleVimKey(e, ctrl, shift, alt, meta, enterSends)) return;
            }
            // 提问挂起且输入框为空：数字键直接点选问答卡上的选项（焦点在问答卡自己的输入框时不经过这里）
            if (askPending && askCard.isShowingCard() && input.getText().isEmpty() && !ctrl && !alt && !meta) {
                int digit = digitOf(e.getCode());
                if (digit > 0 && askCard.handleDigit(digit)) {
                    e.consume();
                    return;
                }
            }
            // 输入法组合中：回车一律交给输入法（选字）。消费掉——不发送，也不让原生插进一个换行（2026-12-28 协调方裁决）
            if (composing && e.getCode() == KeyCode.ENTER) {e.consume();return;}
            // 发送键：默认模式优先于弹层（同现状：弹层开着 Ctrl+Enter 也发送）；
            // Enter 发送模式弹层打开时不发送，Enter/Ctrl+Enter 均走弹层确认
            if (isSendKey(e.getCode(), ctrl, shift, alt, meta, enterSends) && !(enterSends && popup.isShowing())) {
                e.consume();
                onAction(false); // 发送键绝不能在清空输入后变成停止键。
                return;
            }
            // Enter 发送模式：弹层关闭时 Ctrl+Enter 显式插入换行（JavaFX TextArea 对 Ctrl+Enter 无默认换行绑定，须 replaceSelection）
            if (enterSends && !popup.isShowing() && e.getCode() == KeyCode.ENTER && ctrl && !shift && !alt && !meta) {
                e.consume();
                input.replaceSelection("\n");
                return;
            }
            if (!alt && !meta && ((ctrl && e.getCode() == KeyCode.V)
                    || (!ctrl && shift && e.getCode() == KeyCode.INSERT))) {
                e.consume();
                input.paste();
                return;
            }
            // 补全弹层优先：↑↓ 移动、Enter/Tab 确认、Esc 仅关弹层
            if (popup.isShowing()) {
                switch (e.getCode()) {
                    case UP:    popup.move(-1); e.consume(); break;
                    case DOWN:  popup.move(1);  e.consume(); break;
                    case TAB:
                    case ENTER: confirmPopup(); e.consume(); break;
                    case ESCAPE: popup.hide(); lastToken = null; e.consume(); break;
                }
                return;
            }
            // M2-2：Ctrl+S 暂存 / 恢复草稿。焦点在输入框里就归这里（主窗口看见焦点在输入框里时不拦）；
            // 补全弹层开着时上面已经 return，不抢
            if (e.getCode() == KeyCode.S && ctrl && !shift && !alt && !meta) {
                e.consume();
                toggleStashDraft();
                return;
            }
            // 空文本时 Backspace/Delete 删除最后一个块
            if ((e.getCode() == KeyCode.BACK_SPACE || e.getCode() == KeyCode.DELETE)
                    && !chips.isEmpty() && input.getText().isEmpty()) {
                removeLastChip();
                e.consume();
                return;
            }
            // M1 导航策略（排在 Vim、发送键、粘贴、弹层之后）：方向键首尾、Home/End 走逻辑行、空输入翻历史
            if (isNavigationKey(e.getCode())) {
                InputNavPolicy.Decision nav = navPolicy.decide(navKeyOf(e.getCode()), ctrl, shift, alt, meta,
                        input.getText(), input.getCaretPosition(), input.getAnchor(), !chips.isEmpty(), popup.isShowing(),
                        composing, historyCanPrevious(), historyCanNext());
                switch (nav.action) {
                    case MOVE_CARET:
                        e.consume();
                        if (nav.extendSelection) input.selectRange(nav.anchor, nav.targetCaret);
                        else input.positionCaret(nav.targetCaret);
                        return;
                    case HISTORY_PREVIOUS:
                        e.consume();
                        browseHistory(true);
                        return;
                    case HISTORY_NEXT:
                        e.consume();
                        browseHistory(false);
                        return;
                    case CONSUME_NOOP:
                        e.consume();
                        return;
                    default:
                        // 普通上、下键放行给原生：记下按下时的光标，释放时看动没动
                        if ((e.getCode() == KeyCode.UP || e.getCode() == KeyCode.DOWN) && !ctrl && !alt && !meta && !composing) {
                            navKeyDown = e.getCode();
                            navKeyDownCaret = input.getCaretPosition();
                        }
                }
            }
            // Esc：终止当前运行（提问挂起时亦可终止）。输入法组合中只取消输入法的组合，不终止（输入法没吞掉 Esc 时也一样）
            if (e.getCode() == KeyCode.ESCAPE && current != null && running && !composing) {
                e.consume();
                manager.stop(current);
            }
        });
        // M1 释放观察：放行给原生的普通上、下键，释放时光标和按下时一样 = 已经在视觉边界
        input.addEventFilter(KeyEvent.KEY_RELEASED, e -> {
            if (navKeyDown != e.getCode()) return;
            navKeyDown = null;
            navPolicy.onRelease(e.getCode() == KeyCode.UP, navKeyDownCaret, input.getCaretPosition());
        });

        // 大框：上=块行+输入框，下=底部操作行（上传按钮左 + 弹性空白 + 发送按钮右）
        frame = new VBox(6);
        frame.getStyleClass().add("input-frame");
        frame.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
            if(e.getTarget() instanceof Node && containsNode(input,(Node)e.getTarget()))return;
            if(!input.isFocused())input.requestFocus();
            if(input.getCaretPosition()<0)input.positionCaret(input.getLength());
        });
        frame.setOnDragOver(e -> {
            if (e.getGestureSource() != frame && e.getDragboard().hasFiles()) e.acceptTransferModes(TransferMode.COPY);
            e.consume();
        });
        frame.setOnDragDropped(e -> {
            Dragboard board = e.getDragboard();
            boolean ok = board.hasFiles();
            if (ok) addAttachments(board.getFiles());
            e.setDropCompleted(ok);
            e.consume();
        });
        // 块行（上方）+ 文本区（下方）：chipRow 无块时 unmanaged 不占位
        chipRow.getStyleClass().add("chip-row");
        VBox composer = new VBox(6);
        composer.getChildren().addAll(chipRow, input);
        VBox.setVgrow(composer, Priority.ALWAYS);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        bottomRow.setAlignment(Pos.CENTER_LEFT);
        bottomRow.getStyleClass().add("composer-actions");
        // 只读状态「规划中」：发送键左侧，规划没有武装时隐藏且不占位（权限级别由权限下拉一直显示）
        dockStatusLabel.getStyleClass().add("dock-status");
        dockStatusLabel.setTooltip(new javafx.scene.control.Tooltip("规划中：下一条任务用只读计划模式（/normal 取消）"));
        dockStatusLabel.setMinWidth(0);
        dockStatusLabel.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        dockStatusLabel.setVisible(false);
        dockStatusLabel.managedProperty().bind(dockStatusLabel.visibleProperty());
        bottomRow.getChildren().addAll(uploadButton, contextRing, dockStatusLabel, spacer, sendButton);
        planSuggestBar = new PlanSuggestBar(notice -> {
            if (current != null && manager != null) manager.restartInPlanMode(current, notice);
        });
        frame.getChildren().addAll(planSuggestBar, buildIdeSelectionRow(), pendingGuideRow, composer, bottomRow);

        // 启动/未选会话：环形圈初始隐藏（bindSession(null) 与 onContextStats 无数据时均不显示，避免空白 Tooltip 颜色块）
        contextRing.setVisible(false);
        contextRing.setManaged(false);

        // 点击环形圈 → 会话工作线程立即压缩（非运行中且超 30% 才可点；压缩事件回调驱动旋转动画与刷新）
        contextRing.setOnCompress(new Runnable() {
            @Override public void run() {
                SessionHandle h = current;
                if (h == null || h.running) return;
                contextRing.setCompressing(true); // 提交后立即防重；onCompressingChanged(false) 自然恢复
                h.pool.execute(new Runnable() {
                    @Override public void run() { h.loop.compactNow(); }
                });
            }
        });
        contextRing.hoverProperty().addListener((obs, ov, hovered) -> { if (hovered) requestContextBreakdown(); });

        // Center within the conversation column, not across the sidebar or report.
        // Use all available space instead of pinching the editor in a narrow split.
        // flow 对话界面下与阅读列同宽（规则见 DockModes.composerWidth），classic 保持原来的黄金比例
        final boolean flow = com.minion.gui.chat.TranscriptView.isFlow(config);
        if (flow) getStyleClass().add("workbench-composer-flow");   // 左右内边距与阅读列一致，边缘对齐
        composerShell.setMinWidth(0);
        composerShell.maxWidthProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(() -> {
            double available = Math.max(0, getWidth() - getInsets().getLeft() - getInsets().getRight());
            return DockModes.composerWidth(available, flow, config.readerMaxWidth(), config.readerAdaptive(),
                    COMPOSER_COMFORT_WIDTH, COMPOSER_MAX_WIDTH);
        }, widthProperty(), insetsProperty()));
        composerShell.getChildren().add(frame);
        // 点选问答卡：排在输入框上方（状态行稍后插到第 0 位，最终顺序是 状态行 → 问答卡 → 输入框）
        askCard.setSubmit(text -> {
            SessionHandle h = current;
            boolean accepted = h != null && manager.sendAnswer(h, text, Collections.<ImagePart>emptyList(),
                    h.loop == null ? null : h.loop.pendingAskUserId());
            // 没被接受时卡片保持显示：与打字回答一致，文字不丢，由下方提示说明原因
            if (!accepted) notifyChat("回答未发送：提问已结束、状态已改变。请检查后重试。");
            updateButton();
            updatePrompt();
            return accepted;
        });
        composerShell.getChildren().add(0, askCard);
        getChildren().add(composerShell);
        updatePrompt(); // askPending 默认 false，显示正常发送键提示
    }

    /** 状态独占一行，不挤占窄栏的输入框宽度。 */
    public void setStatusNode(Node node) {
        if (node == null) return;
        node.managedProperty().bind(node.visibleProperty());
        composerShell.getChildren().add(0, node);
    }

    /** 只读状态的文字来源（主窗口注入，FX 线程取值；null / 空 = 不显示） */
    private java.util.function.Supplier<String> dockStatus;
    /** 斜杠命令本地执行完之后的回调：/model、/auto 等改掉的状态要反映到主窗口的两个下拉上 */
    private Runnable afterCommand;
    private final Label dockStatusLabel = new Label();

    /** 输入框底部固定入口：放在发送箭头左侧，不受会话页签宽度影响。 */
    public void setModelSelector(Node selector) {
        if (selector == null) return;
        bottomRow.getChildren().add(bottomRow.getChildren().size() - 1, selector);
    }

    /** H2 对话级权限选择器：与模型选择器同排（发送键左侧），先装配者在左。 */
    public void setPermissionSelector(Node selector) {
        if (selector == null) return;
        bottomRow.getChildren().add(bottomRow.getChildren().size() - 1, selector);
    }

    /** Compact session action next to the model/permission selectors. */
    public void setSessionAction(Node action) {
        if (action == null) return;
        bottomRow.getChildren().add(bottomRow.getChildren().size() - 1, action);
    }

    public void setAfterCommand(Runnable hook) { this.afterCommand = hook; }

    public void setDockStatusSource(java.util.function.Supplier<String> source) {
        this.dockStatus = source;
        refreshDockStatus();
    }

    /** 按真实状态刷新只读状态：命令分发后、切换会话、任务开始/结束各调一次（文字规则见 {@link DockModes#statusText}） */
    public void refreshDockStatus() {
        String text = dockStatus == null ? null : dockStatus.get();
        boolean show = text != null && !text.trim().isEmpty();
        dockStatusLabel.setText(show ? text : "");
        dockStatusLabel.setVisible(show);
    }

    /** 上下文构成估算（主窗口注入）：在后台线程调用，返回进度环悬停明细；返回 null 表示这次不显示 */
    public void setContextBreakdown(java.util.function.Function<SessionHandle, String> loader) {
        this.contextBreakdown = loader;
    }

    /** 悬停进度环：后台估算一次上下文构成。不随每次统计推送计算，不悬停就没有任何开销 */
    private void requestContextBreakdown() {
        final SessionHandle h = current;   // 只在 FX 线程调用
        final java.util.function.Function<SessionHandle, String> loader = contextBreakdown;
        if (h == null || h.loop == null || loader == null) return;
        final long binding = bindingGeneration.get();
        final long request = ++breakdownRequests;
        manager.background(() -> {
            final String text;
            try {
                text = loader.apply(h);
            } catch (RuntimeException historyChanging) {
                return;   // 模型线程正在改历史：这次不显示，下次悬停再算
            }
            if (text == null) return;
            Platform.runLater(() -> {
                // 期间切了会话或又悬停了一次：丢弃过期结果
                if (binding != bindingGeneration.get() || request != breakdownRequests || current != h) return;
                contextRing.setBreakdown(text);
            });
        });
    }

    /** §10.4 两层状态栏：底部 footer Label（权限模式 | 上下文占用% | 压缩剩余% + 自定义 statusLine） */
    private final Label statusLineLabel = new Label();

    public Label statusLineLabel() { return statusLineLabel; }

    /** 初始化状态栏（MainWindow 装配时调用一次） */
    public void initStatusBar() {
        statusLineLabel.getStyleClass().add("status-line");
        statusLineLabel.setVisible(false);   // 有内容时显示
        statusLineLabel.setWrapText(false);
        statusLineLabel.setMaxWidth(360);    // 不挤压上传/发送按钮
        statusLineLabel.setMinWidth(0);
        statusLineLabel.setManaged(false);   // 隐藏时不占位
        statusLineLabel.managedProperty().bind(statusLineLabel.visibleProperty());
        bottomRow.getChildren().add(0, statusLineLabel);
    }

    /** 更新状态栏文本（定时刷新；null/空=隐藏） */
    public void updateStatusBar(String text) {
        if (text == null || text.trim().isEmpty()) {
            statusLineLabel.setVisible(false);
            return;
        }
        statusLineLabel.setText(text);
        statusLineLabel.setVisible(true);
    }

    /** 确认插入的最终文本：@ 文件补全补回 @ 前缀（FileSuggester 的 insertText 为纯路径）。
     *  纯静态可脱离 JavaFX 单测 */
    static String insertionText(CompletionParser.Mode mode, String insert) {
        return mode == CompletionParser.Mode.FILE && !insert.startsWith("@") ? "@" + insert : insert;
    }

    /** 内联确认后的安静态：光标处解析出的 FILE 词恰好等于刚插入的 @路径 全文时不重开弹层。
     *  词被改动（增删字符）、光标移到别的词、插入文本为空时自然恢复。纯静态可脱离 JavaFX 单测 */
    static boolean isInlineQuietState(String text, int caret, String inlineJustInserted) {
        if (inlineJustInserted == null || inlineJustInserted.isEmpty() || text == null) return false;
        CompletionParser.Token t = CompletionParser.parse(text, caret);
        if (t.mode != CompletionParser.Mode.FILE) return false;
        if (t.start < 0 || t.end > text.length() || t.end <= t.start) return false;
        return text.substring(t.start, t.end).equals(inlineJustInserted);
    }

    /** 块行占位开关：无块时 unmanaged（VBox 布局忽略，不产生多余间距） */
    private void refreshChipRow() {
        boolean has = !chips.isEmpty();
        chipRow.setManaged(has);
        chipRow.setVisible(has);
    }

    /** 追加块到尾部（模型 + 视图同步） */
    private void addChip(InputChip chip) {
        if (chip == null) return;
        chips.add(chip);
        chipRow.getChildren().add(chipView(chip));
        refreshChipRow();
        updateButton();
        if(!restoringComposer)draftChanged();
    }

    /** 删除第 i 个块（越界静默忽略） */
    private void removeChipAt(int i) {
        if (i < 0 || i >= chips.size()) return;
        chips.remove(i);
        chipRow.getChildren().remove(i);
        refreshChipRow();
        updateButton();
        if(!restoringComposer)draftChanged();
    }

    /** 删除最后一个块（Backspace 用）；无块返回 false */
    private boolean removeLastChip() {
        if (chips.isEmpty()) return false;
        removeChipAt(chips.size() - 1);
        return true;
    }

    /** 文本变化同步粘贴块（占位符是块在输入文本中的锚点）：
     *  占位符消失 → 删块并清理残留碎片（Backspace 逐字删占位符时整块移除）；
     *  占位符重现（Ctrl+Z 撤销删除）→ 从 droppedPastes 恢复块，避免占位文本原样发出。
     *  reconciling 防重入：清理碎片改文本会再次触发文本监听 */
    private void reconcilePasteChips() {
        if (reconciling) return;
        reconciling = true;
        try {
            String text = input.getText() == null ? "" : input.getText();
            for (int i = chips.size() - 1; i >= 0; i--) {
                InputChip c = chips.get(i);
                if (c.type != InputChip.Type.PASTE || c.placeholder == null || text.contains(c.placeholder)) continue;
                removeChipAt(i);
                droppedPastes.put(c.placeholder, c);
                removePlaceholderRemnants(c.placeholder);
            }
            String now = input.getText() == null ? "" : input.getText();
            Iterator<Map.Entry<String, InputChip>> it = droppedPastes.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, InputChip> en = it.next();
                if (now.contains(en.getKey())) {
                    addChip(en.getValue());
                    it.remove();
                }
            }
        } finally {
            reconciling = false;
        }
    }

    /** 占位符整体消失后清理残留碎片（用户逐字删除占位符的场景）：
     *  逐次查找文本中仍存在的最长前缀/后缀碎片（≥3 字符）并 deleteText 移除（光标留在删除点）。
     *  碎片若同时是其他在用占位符的子串（如「[粘贴块1」之于「[粘贴块12]」）则跳过，防止误伤整块 */
    private void removePlaceholderRemnants(String placeholder) {
        while (true) {
            String hit = null;
            for (int k = placeholder.length() - 1; k >= 3 && hit == null; k--) {
                String frag = placeholder.substring(0, k);
                if (input.getText().contains(frag) && !fragmentInOtherPlaceholder(frag)) hit = frag;
            }
            for (int k = 1; k <= placeholder.length() - 3 && hit == null; k++) {
                String frag = placeholder.substring(k);
                if (input.getText().contains(frag) && !fragmentInOtherPlaceholder(frag)) hit = frag;
            }
            if (hit == null) return;
            int idx = input.getText().indexOf(hit);
            input.deleteText(idx, idx + hit.length());
        }
    }

    /** 碎片是否仍属于其他在用块的占位符（防清理碎片误删其他块的占位符） */
    private boolean fragmentInOtherPlaceholder(String frag) {
        for (InputChip c : chips) {
            if (c != null && c.placeholder != null && c.placeholder.contains(frag)) return true;
        }
        return false;
    }

    /** 长粘贴块可以查看原文，其余块保持原有行为。 */
    private Node chipView(InputChip chip) {
        Label label = new Label(chip.display);
        label.getStyleClass().add("chip-label");
        SVGPath closeIcon = IconFactory.close();
        IconFactory.size(closeIcon, 11);
        Button close = new Button();
        close.setGraphic(closeIcon);
        close.getStyleClass().add("chip-close");
        close.setOnAction(e -> {
            removeChipAt(chips.indexOf(chip));
            // 粘贴块联动删除光标处占位符；记入 droppedPastes 使 Ctrl+Z 恢复占位文本时块一同恢复
            if (chip.type == InputChip.Type.PASTE && chip.placeholder != null) {
                droppedPastes.put(chip.placeholder, chip);
                int idx = input.getText().indexOf(chip.placeholder);
                if (idx >= 0) input.deleteText(idx, idx + chip.placeholder.length());
            }
            input.requestFocus();
        });
        HBox box = new HBox(6);
        box.getStyleClass().addAll("input-chip", chipTypeClass(chip.type));
        if(chip.type==InputChip.Type.PASTE){
            Button preview=new Button(chip.display+" · 查看全文");
            preview.getStyleClass().addAll("chip-label","chip-preview");
            preview.setOnAction(e->showPastedText(chip));
            box.getChildren().addAll(preview,close);
        }else box.getChildren().addAll(label, close);
        if (chip.type != InputChip.Type.PASTE && chip.content.length() > 40) {
            Tooltip.install(box, new Tooltip(chip.content));
        }
        return box;
    }

    private void showPastedText(InputChip chip){
        if(!chips.contains(chip))return;
        Dialog<ButtonType> dialog=new Dialog<ButtonType>();
        dialog.setTitle(chip.display);
        if(getScene()!=null&&getScene().getWindow()!=null)dialog.initOwner(getScene().getWindow());
        com.minion.gui.theme.Theme.style(dialog);
        TextArea body=new TextArea(chip.content);
        body.setEditable(false);body.setWrapText(false);body.setPrefSize(620,330);
        dialog.getDialogPane().setContent(body);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.showAndWait();
    }

    /** 块类型 → 语义样式类 */
    private static String chipTypeClass(InputChip.Type type) {
        switch (type) {
            case COMMAND: return "input-chip-command";
            case SKILL:   return "input-chip-skill";
            case FILE:    return "input-chip-file";
            case IMAGE:   return "input-chip-image";
            case SELECTION: return "input-chip-file";
            default:      return "input-chip-paste";
        }
    }

    // ---------------- 路线图 T22：IDE 当前选区 → 上下文胶囊（ide.bridge.enabled 默认关：整行不显示） ----------------
    private HBox ideSelectionRow;
    private Label ideSelectionLabel;
    private com.minion.core.bridge.IdeBridge.Selection ideSelection;

    private HBox buildIdeSelectionRow() {
        ideSelectionLabel = new Label();
        ideSelectionLabel.getStyleClass().add("pending-guide-label");
        ideSelectionLabel.setMinWidth(0);
        HBox.setHgrow(ideSelectionLabel, Priority.ALWAYS);
        Button insert = new Button("插入");
        insert.getStyleClass().add("btn-guide-now");
        insert.setTooltip(new Tooltip("把 VS Code 里的这段选区作为上下文胶囊附到本次输入（选区随时在变，所以只提示、不自动附上）"));
        insert.setOnAction(e -> insertIdeSelection());
        Button pull = new Button("插入 IDE 选区");
        pull.getStyleClass().add("btn-guide-cancel");
        pull.setTooltip(new Tooltip("读取 VS Code 当前选区并作为上下文胶囊（需要 IDE 桥接已连接）"));
        pull.setOnAction(e -> {
            final SessionHandle h = current;
            if (h == null || manager == null) return;
            manager.ideSelection(h, selection -> Platform.runLater(() -> { showIdeSelection(h, selection); insertIdeSelection(); }));
        });
        ideSelectionRow = new HBox(8, ideSelectionLabel, insert, pull);
        ideSelectionRow.getStyleClass().add("pending-guide-row");
        ideSelectionRow.setAlignment(Pos.CENTER_LEFT);
        ideSelectionRow.setVisible(false);
        ideSelectionRow.setManaged(false);
        return ideSelectionRow;
    }

    /** 悬停文字（纯函数，可单测） */
    static String ideSelectionText(com.minion.core.bridge.IdeBridge.Selection s) {
        if (s == null || s.file.isEmpty()) return "IDE 当前没有选区";
        String name = s.file.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        return s.startLine == s.endLine ? "IDE 当前选区：" + name + " 第 " + s.startLine + " 行" + (s.text.isEmpty() ? "" : " · " + s.text.length() + " 字符")
                : "IDE 当前选区：" + name + " 第 " + s.startLine + "–" + s.endLine + " 行 · " + s.text.length() + " 字符";
    }

    private void showIdeSelection(SessionHandle h, com.minion.core.bridge.IdeBridge.Selection selection) {
        if (h != current || selection == null || selection.isEmpty()) return;
        ideSelection = selection;
        ideSelectionLabel.setText(ideSelectionText(selection));
        ideSelectionRow.setVisible(true);
        ideSelectionRow.setManaged(true);
    }

    private void insertIdeSelection() {
        com.minion.core.bridge.IdeBridge.Selection s = ideSelection;
        if (s == null || s.file.isEmpty()) return;
        addChip(InputChip.selectionChip(s.file, s.startLine, s.endLine, s.text));
        ideSelection = null;
        ideSelectionRow.setVisible(false);
        ideSelectionRow.setManaged(false);
        focusInput();
    }

    /** IDE 推送来的当前选区（MainWindow 转发，已在 FX 线程）；桥接关着就不打扰 */
    public void onIdeSelection(SessionHandle h, com.minion.core.bridge.IdeBridge.Selection selection) {
        if (manager == null || !manager.ideBridgeEnabled()) return;
        showIdeSelection(h, selection);
    }

    /** IDE 桥接连上 / 断开（MainWindow 转发，已在 FX 线程）：连上就露出一行（可主动取选区），断开就收起 */
    public void onIdeConnection(SessionHandle h, boolean connected) {
        boolean show = connected && manager != null && manager.ideBridgeEnabled();
        ideSelectionRow.setVisible(show);
        ideSelectionRow.setManaged(show);
        if (show && ideSelection == null) ideSelectionLabel.setText("IDE 已联动：在 VS Code 里选中代码后可以插入为上下文");
        if (!show) ideSelection = null;
    }

    /** 纯静态判定（可脱离 JavaFX 单测）：运行/提问挂起/有内容 → 按钮模式。
     *  提问挂起时模型在等待回答而非忙碌，空输入显示变淡箭头而非终止方块 */
    static BtnMode buttonMode(boolean running, boolean askPending, boolean hasContent) {
        if (!running) return hasContent ? BtnMode.SEND : BtnMode.SEND_DIM;
        if (askPending) return hasContent ? BtnMode.ANSWER : BtnMode.ANSWER_DIM;
        return hasContent ? BtnMode.SUPPLEMENT : BtnMode.STOP;
    }

    /** 键盘发送没有“停止”语义，空输入/按键自动重复只消费事件。 */
    static BtnMode keyboardMode(boolean running, boolean askPending, boolean hasContent) {
        BtnMode mode = buttonMode(running, askPending, hasContent);
        return mode == BtnMode.STOP ? BtnMode.SEND_DIM : mode;
    }

    /** 文本/光标变化 → 重新解析补全模式并刷新弹层（弹层异常不得打断输入，兜底隐藏） */
    private void onTextChanged() {
        if(restoringComposer||appliedBinding!=bindingGeneration.get())return;
        try {
            String text = input.getText();
            int caret = input.getCaretPosition();
            // 内联确认安静态：刚插入的 @路径 词未改动时不再弹层（词被改动/光标移走自然恢复）
            if (isInlineQuietState(text, caret, inlineJustInserted)) return;
            CompletionParser.Token t = CompletionParser.parse(text, caret);
            switch (t.mode) {
                case SLASH:
                    // 技能 + 插件命令（/<插件>:<命令>，标 [插件:<名>]）一起进补全
                    popup.show(frame, SlashSuggester.all(manager.currentSkills(), manager.pluginCommandsSnapshot()), t.query);
                    lastToken = t;
                    break;
                case SLASH_SKILL:
                    popup.show(frame, SlashSuggester.skillEntries(manager.currentSkills()), t.query);
                    lastToken = t;
                    break;
                case FILE: {
                    lastToken = t;
                    String dir = manager.currentWorkspaceDir();
                    if (dir == null) { popup.hide(); lastToken = null; break; }
                    showFilePopup(dir, t); // 缓存命中同步显示；未命中后台扫描后刷新
                    break;
                }
                default:
                    popup.hide();
                    lastToken = null;
            }
        } catch (Exception ex) {
            popup.hide(); // 弹层为增强体验，任何异常不打断输入
            lastToken = null;
        }
    }

    /** @文件弹层数据源：任何缓存（含过期）先即时显示，输入零等待；过期/无缓存时
     *  派 requestFileLoad 后台刷新，完成后列表有变化才替换弹层（showsSame 免闪烁） */
    private void showFilePopup(final String dir, final CompletionParser.Token t) {
        List<Suggestion> any = fileSuggester.listStaleOk(dir);
        if (any != null) {
            popup.show(frame, any, t.query); // 即时显示：过期也先用旧缓存
            if (fileSuggester.isFresh(dir)) return; // 新鲜缓存，无需后台刷新
        }
        requestFileLoad(dir);
    }

    /** 请求后台扫描某工作空间文件列表（新鲜缓存视为完成，直接返回）。
     *  同一时刻至多一次 walk（fileLoading 防抖）；加载中再收到新目录则排队（pendingLoadDir），
     *  完成后自动续载——切项目连打 @ 不丢首词弹层。加载完成回调用最新词统一刷新 */
    private void requestFileLoad(final String dir) {
        if (dir == null || fileSuggester.isFresh(dir)) return;
        if (fileLoading) {
            pendingLoadDir = dir;
            return;
        }
        fileLoading = true;
        filePool.execute(new Runnable() {
            @Override public void run() {
                final List<Suggestion> files = fileSuggester.load(dir); // IO 在后台线程
                Platform.runLater(new Runnable() {
                    @Override public void run() {
                        fileLoading = false;
                        String next = pendingLoadDir;
                        pendingLoadDir = null;
                        maybeShowFilePopup(dir, files);
                        if (next != null && !next.equals(dir)) requestFileLoad(next); // 续载排队目录
                    }
                });
            }
        });
    }

    /** 扫描完成回调：上下文仍有效（词仍是 @文件、非内联安静态、工作空间未切换）才以最新词刷新弹层；
     *  刷新结果与当前展示一致（showsSame）则跳过重建；过期结果一律丢弃 */
    private void maybeShowFilePopup(String dir, List<Suggestion> files) {
        CompletionParser.Token cur = lastToken;
        if (cur == null || cur.mode != CompletionParser.Mode.FILE) return; // 词已改/弹层已关
        if (isInlineQuietState(input.getText(), input.getCaretPosition(), inlineJustInserted)) return;
        String dirNow = manager.currentWorkspaceDir();
        if (dirNow == null || !dirNow.equals(dir)) return; // 工作空间已切换
        if (!popup.showsSame(files, cur.query)) popup.show(frame, files, cur.query);
    }

    /** 鼠标点击弹层条目回调：统一 hide + runLater 确认（与键盘同序，插入由 confirmApply 执行） */
    private void confirmInsert(String insert) {
        if (insert == null || lastToken == null) return;
        final CompletionParser.Token t = lastToken;
        lastToken = null;
        popup.hide();
        confirmApply(t, insert);
    }

    /** 键盘确认弹层选中：取插入文本 → 关弹层 → runLater 统一确认。
     *  runLater 保持原时序（KEY_PRESSED 派发期间改输入区与 behavior 竞争的老规避惯例，统一路径） */
    private void confirmPopup() {
        if (lastToken == null) return;
        final CompletionParser.Token t = lastToken;
        final String insert = popup.confirmSelected();
        popup.hide();
        lastToken = null;
        if (insert == null) return;
        confirmApply(t, insert);
    }

    /** 统一确认执行：@文件内联进输入框（不建块，所见即所得）；其余模式（/命令、/技能）建块。
     *  runLater 执行避免事件派发期间改输入区 */
    private void confirmApply(final CompletionParser.Token t, final String insert) {
        if (t == null || insert == null || insert.isEmpty()) return;
        final SessionHandle owner=current;
        final long binding=bindingGeneration.get();
        final String original=input.getText();
        Platform.runLater(new Runnable() {
            @Override public void run() {
                if(current!=owner||binding!=bindingGeneration.get()||!original.equals(input.getText()))return;
                if (t.mode == CompletionParser.Mode.FILE) {
                    // 内联：token 区间整体替换为 @路径，光标置于插入文本末尾；不再建块
                    final String inline = insertionText(t.mode, insert);
                    inlineJustInserted = inline; // 先于 replaceText：其触发的解析命中安静态不重开弹层
                    try {
                        input.replaceText(t.start, t.end, inline);
                        input.positionCaret(t.start + inline.length());
                    } catch (RuntimeException ex) {
                        inlineJustInserted = null; // 坐标越界：用户已改文本，静默放弃
                    }
                    input.requestFocus();
                } else {
                    addChipFor(t, insert); // 命令/技能块：删 token 并建块
                }
            }
        });
    }

    /** 按 token 建块并追加（/命令、/技能 等非 @文件模式）：@ 模式补回 @ 前缀；
     *  先删除 token 区间已输入的部分词（坐标过期=用户已改文本，整体放弃不建块）；空插入忽略 */
    private void addChipFor(CompletionParser.Token t, String insert) {
        if (insert == null || insert.isEmpty()) return;
        String text = insertionText(t.mode, insert);
        try {
            input.deleteText(t.start, t.end);
        } catch (RuntimeException ex) {
            return; // 坐标越界：用户已改文本，静默放弃
        }
        addChip(InputChip.textChip(InputChip.modeToType(t.mode), text));
    }

    /** 仅 FX 线程调用（MainWindow 的 runLater 内）；不加 synchronized——对 Node 加锁反而扩大外部死锁面 */
    public void bindSession(SessionHandle h) {
        final long binding = bindingGeneration.incrementAndGet();
        Runnable apply=() -> {
            if(bindingGeneration.get()!=binding)return;
            final SessionHandle previous=current;
            if(previous!=h||h==null){
                saveDraft(previous);
                current=h;
                restoreDraft(h);
                contextRing.setBreakdown(null);   // 构成明细属于上一个会话
                refreshDockStatus();              // 规划是否已武装是跟着会话走的
                refreshContextItems(h);
                if (ideSelectionRow.isVisible()) onIdeConnection(h, manager != null && manager.ideConnected());   // T22：桥接状态跟着当前会话
            }
            appliedBinding=binding;
            running = h != null && h.running;
            if (!running) planSuggestBar.hide();   // 上一个会话、或已结束回合的“建议先规划”不带到当前
            askPending = h != null && h.askPending;
            askQuestion = h == null ? null : h.askQuestion;
            askQuestionId = h == null || h.loop == null ? null : h.loop.pendingAskUserId();
            syncAskCard(h);
            updateButton();
            updatePrompt();
            refreshPendingGuideRow();
            Platform.runLater(() -> {
                if(!isDisabled()&&getScene()!=null)focusInput();
            });
            // @文件列表预热：绑定会话即后台扫描所属工作空间（每项目独立缓存 5 分钟；
            // 缓存命中零开销——同项目内切会话/切回均不再扫描）
            final String dir = manager.currentWorkspaceDir();
            if (dir != null) {
                requestFileLoad(dir);
                // 路线图 T18：打开工作区即后台预热文档结构大纲（守护线程、30 秒预算、同一根目录 10 分钟内不重复）
                java.nio.file.Path root = java.nio.file.Paths.get(dir);
                com.minion.core.tools.data.DocSchemaIndex.prewarm(root, com.minion.core.tools.data.DocSchemaIndex.cacheDir(root));
            }
            // 环形圈：切会话先隐藏，初始估算放会话线程（全量估算较重，防卡 UI），完成后 runLater 填充
            contextRing.setCompressing(false);
            contextRing.setVisible(false);
            contextRing.setManaged(false);
            if (h != null && h.loop != null && h.loop.contextManager() != null) {
                final SessionHandle target = h;
                h.pool.execute(new Runnable() {
                    @Override public void run() {
                        // 读快照：模型线程可能正在往消息表里追加，直接遍历活表会抛 ConcurrentModificationException
                        final int used = target.loop.contextManager().estimate(target.session.messagesSnapshot());
                        final int max = target.loop.contextManager().maxTokens();
                        Platform.runLater(new Runnable() {
                            @Override public void run() { onContextStats(target, used, max); }
                        });
                    }
                });
            }
        };
        // FX navigation switches text and owner together, not on a later pulse with a new owner and old text.
        if(Platform.isFxApplicationThread())apply.run();else Platform.runLater(apply);
    }

    /** Focus the native text editor without changing the existing caret position. */
    public void focusInput(){
        if(!Platform.isFxApplicationThread()){Platform.runLater(this::focusInput);return;}
        if(isDisabled()||!isVisible())return;
        input.requestFocus();
        if(input.getCaretPosition()<0)input.positionCaret(input.getLength());
    }

    /** M4-B：把变更 Diff 的批注整理文本送入当前会话输入框（保留已有草稿并追加；不自动发送，由用户确认） */
    public boolean prefillPrompt(String text) {
        if(text==null||text.trim().isEmpty())return false;
        if(!Platform.isFxApplicationThread()){Platform.runLater(()->prefillPrompt(text));return true;}
        SessionHandle h=current;
        if(h==null||h.deleted)return false;
        String existing=input.getText()==null?"":input.getText();
        String separator=existing.trim().isEmpty()?"":"\n\n";
        input.setText(existing+separator+text);
        input.positionCaret(input.getText().length());
        focusInput();
        return true;
    }

    /**
     * 「指选」引用插入口径（M4-A）：已有输入非空时用一个空格隔开再追加结构化引用；不改写 / 转义引用本身
     * （BrowserPick 已做好引号转义与截断）。纯函数，方便单测。
     */
    public static String withBrowserReference(String existing, String reference) {
        if (reference == null || reference.trim().isEmpty()) return existing == null ? "" : existing;
        String ref = reference.trim();
        String current = existing == null ? "" : existing;
        if (current.trim().isEmpty()) return ref;
        char tail = current.charAt(current.length() - 1);
        return (tail == ' ' || tail == '\n' || tail == '\t') ? current + ref : current + " " + ref;
    }

    /** 浏览器面板「引用到对话」：把结构化引用追加进输入框并聚焦（跨线程自动转界面线程） */
    public boolean appendBrowserReference(String reference) {
        if (reference == null || reference.trim().isEmpty()) return false;
        if (!Platform.isFxApplicationThread()) { Platform.runLater(() -> appendBrowserReference(reference)); return true; }
        SessionHandle h = current;
        if (h == null || h.deleted) return false;
        String next = withBrowserReference(input.getText(), reference);
        input.setText(next);
        input.positionCaret(next.length());
        focusInput();
        return true;
    }

    private static boolean containsNode(Node parent,Node possibleChild){
        for(Node node=possibleChild;node!=null;node=node.getParent())if(node==parent)return true;
        return false;
    }

    private void saveDraft(SessionHandle owner){
        if(owner==null)return;
        if(owner.deleted||input.getText().isEmpty()&&chips.isEmpty()){drafts.remove(owner);forgetDiskDraft(owner);return;}
        ComposerDraft draft=snapshot();
        drafts.put(owner,draft);
        ComposerDraftStore store=draftStore();
        if(store!=null){cancelDraftDelay();store.save(owner.id,toSaved(draft));}   // 切会话：上一个会话的草稿立刻落盘
    }
    private void restoreDraft(SessionHandle owner){
        ComposerDraft draft=null;
        if(owner!=null&&!owner.deleted){
            draft=drafts.remove(owner);                                      // 内存里的热缓存优先
            ComposerDraftStore store=draftStore();
            if(draft==null&&store!=null){
                ComposerDraftStore.Saved saved=store.load(owner.id);         // 上次运行留下的草稿
                if(saved!=null)draft=fromSaved(saved);
            }
        }
        applyDraft(draft);
    }

    /** 把一份草稿（null = 空输入框）整个换进输入区：块、占位符计数、正文、选区和滚动位置一起换。
     *  setText 会重置撤销历史，Ctrl+Z 不会把别的会话（或已暂存）的正文带回来。切换会话与暂存恢复共用 */
    private void applyDraft(ComposerDraft draft){
        restoringComposer=true;
        try{
            chips.clear();chipRow.getChildren().clear();droppedPastes.clear();pasteSeq=0;inlineJustInserted=null;
            popup.hide();lastToken=null;pendingLoadDir=null;
            // setText resets TextInputControl's undo history; clear()/deleteText() would allow cross-chat Ctrl+Z.
            input.setText("");
            if(draft!=null){
                pasteSeq=draft.pasteSeq;inlineJustInserted=draft.inline;droppedPastes.putAll(draft.dropped);
                chips.addAll(draft.chips);for(InputChip chip:chips)chipRow.getChildren().add(chipView(chip));
                input.setText(draft.text);input.selectRange(draft.anchor,draft.caret);
                input.setScrollTop(draft.scrollTop);input.setScrollLeft(draft.scrollLeft);
            }
            refreshChipRow();
        }finally{restoringComposer=false;resetNavigation();}
    }

    // ==================== M2-2：Ctrl+S 暂存与恢复草稿 ====================

    /** Ctrl+S 暂存 / 恢复草稿（单槽切换）：只动输入框里的草稿，不碰系统剪贴板，不弹任何对话框。
     *  输入框有内容（正文或块）→ 存进本会话的暂存槽并清空输入框，槽里原有的被覆盖；
     *  输入框为空、槽里有 → 恢复到输入框（选区也恢复）并清空槽；两边都空 → 什么也不做。
     *  没有打开的会话时没有暂存槽，同样什么也不做。返回是否做了动作。
     *  焦点在输入框里时由按键过滤器调；不在时由主窗口调（恢复后把焦点放回输入框） */
    public boolean toggleStashDraft() {
        if(!Platform.isFxApplicationThread()){Platform.runLater(this::toggleStashDraft);return true;}
        SessionHandle owner=current;
        if(owner==null||owner.deleted||appliedBinding!=bindingGeneration.get())return false;
        if(!composerEmpty()){
            stashes.put(owner,snapshot());
            drafts.remove(owner);
            applyDraft(null);
            updateButton();
            forgetDiskDraft(owner);
            owner.controller.onSystem("已暂存草稿（Ctrl+S 恢复）");
            return true;
        }
        ComposerDraft held=stashes.remove(owner);
        if(held==null)return false;
        applyDraft(held);
        updateButton();
        draftChanged();
        owner.controller.onSystem("已恢复暂存草稿");
        if(!ownsFocus())focusInput();
        return true;
    }

    /** 输入框里既没有正文也没有块（与内存草稿同一口径：空白字符也算有内容） */
    private boolean composerEmpty(){return input.getText().isEmpty()&&chips.isEmpty();}

    private ComposerDraft snapshot(){
        return new ComposerDraft(input.getText(),input.getAnchor(),input.getCaretPosition(),input.getScrollTop(),input.getScrollLeft(),pasteSeq,inlineJustInserted,chips,droppedPastes);
    }

    /** 焦点在不在输入框里（输入框自己或它内部的节点）。主窗口据此决定 Ctrl+Home/End、Ctrl+S 留给输入框还是自己处理 */
    public boolean ownsFocus(){
        Scene scene=input.getScene();
        return input.isFocused()||focusWithin(scene==null?null:scene.getFocusOwner(),input);
    }

    static boolean focusWithin(Node focusOwner,Node input){return focusOwner!=null&&containsNode(input,focusOwner);}

    // ==================== M3：草稿跨重启落盘 ====================

    /** 草稿防抖落盘的延时来源。生产实现是 FX 的 PauseTransition（跟着界面线程，不另起线程，关掉即停，不阻塞退出）；
     *  测试换成可手动触发的替身，不靠计时 */
    interface DraftDelay {
        /** 重新计时：上一次还没到点的作废 */
        void schedule(long delayMillis,Runnable fire);
        /** 作废还没到点的那一次 */
        void cancel();
        /** 关掉定时器 */
        void close();
    }

    private static final class FxDraftDelay implements DraftDelay {
        private final PauseTransition timer=new PauseTransition(Duration.millis(COMPOSER_DRAFT_DEBOUNCE_MILLIS));
        private Runnable pending;
        FxDraftDelay(){timer.setOnFinished(e->{Runnable fire=pending;pending=null;if(fire!=null)fire.run();});}
        @Override public void schedule(long delayMillis,Runnable fire){pending=fire;timer.setDuration(Duration.millis(delayMillis));timer.playFromStart();}
        @Override public void cancel(){pending=null;timer.stop();}
        @Override public void close(){cancel();}
    }

    private DraftDelay draftDelay(){if(draftDelay==null)draftDelay=new FxDraftDelay();return draftDelay;}
    private void cancelDraftDelay(){if(draftDelay!=null)draftDelay.cancel();}

    /** 接上草稿存储（主窗口：程序目录 .minion/drafts）。不接就只留内存草稿 */
    public void setDraftStore(ComposerDraftStore store){this.draftStore=store;}

    /** 测试用：换掉防抖的定时来源 */
    void setDraftDelay(DraftDelay delay){this.draftDelay=delay;}

    /** 草稿存储：宿主没接线 → null（只留内存草稿）；接了线每次用到时现读配置。
     *  开关（composer.draft.persist.enabled）关着时存储自己不读不写，只把这个会话已经落盘的删掉 */
    private ComposerDraftStore draftStore(){
        if(draftStore==null)return null;
        draftStore.enabled(config.composerDraftPersistEnabled());
        return draftStore;
    }

    /** 草稿变了（正文或块）：输入框空了就删掉落盘的那份，否则防抖落盘 */
    private void draftChanged(){
        SessionHandle owner=current;
        if(owner==null||owner.deleted)return;
        ComposerDraftStore store=draftStore();
        if(store==null)return;
        if(composerEmpty()){forgetDiskDraft(owner);return;}
        draftDelay().schedule(COMPOSER_DRAFT_DEBOUNCE_MILLIS,this::flushDrafts);
    }

    /** 删掉这个会话落盘的草稿，并作废还没到点的那次写入 */
    private void forgetDiskDraft(SessionHandle owner){
        cancelDraftDelay();
        ComposerDraftStore store=draftStore();
        if(owner!=null&&store!=null)store.delete(owner.id);
    }

    /** 把当前会话的草稿立刻落盘（到点、退出时调用）：作废防抖；输入框空了就删掉落盘的那份 */
    public void flushDrafts(){
        if(!Platform.isFxApplicationThread()){Platform.runLater(this::flushDrafts);return;}
        SessionHandle owner=current;
        ComposerDraftStore store=draftStore();
        if(owner==null||store==null)return;
        cancelDraftDelay();
        if(owner.deleted||composerEmpty())store.delete(owner.id);
        else store.save(owner.id,toSaved(snapshot()));
    }

    /** 窗口关闭：先把还没到点的草稿落盘，再关掉防抖定时器 */
    public void closeDrafts(){
        if(!Platform.isFxApplicationThread()){Platform.runLater(this::closeDrafts);return;}
        flushDrafts();
        if(draftDelay!=null)draftDelay.close();
    }

    /** 会话被删除：它的内存草稿、暂存槽和落盘的那份一并清掉 */
    public void forgetDraft(SessionHandle h){
        if(h==null)return;
        if(!Platform.isFxApplicationThread()){Platform.runLater(()->forgetDraft(h));return;}
        drafts.remove(h);
        stashes.remove(h);
        if(h==current)cancelDraftDelay();
        ComposerDraftStore store=draftStore();
        if(store!=null)store.delete(h.id);
    }

    /** 草稿 → 可落盘的纯数据。文本型的块（命令、技能、粘贴）连内容一起落盘；
     *  图片、上传文档、IDE 选区是外部内容的副本，不写内容，只留显示文案里的名字 */
    private static ComposerDraftStore.Saved toSaved(ComposerDraft d){
        List<ComposerDraftStore.Chip> kept=new ArrayList<ComposerDraftStore.Chip>();
        List<String> missing=new ArrayList<String>();
        for(InputChip c:d.chips){
            if(c==null)continue;
            if(ComposerDraftStore.persistable(c.type.name()))kept.add(new ComposerDraftStore.Chip(c.type.name(),c.content,c.placeholder));
            else missing.add(attachmentName(c.display));
        }
        return new ComposerDraftStore.Saved(d.text,d.anchor,d.caret,d.pasteSeq,kept,missing);
    }

    /** 落盘的纯数据 → 草稿：恢复不出来的附件在正文末尾留占位说明，不恢复成指向空路径的块 */
    private static ComposerDraft fromSaved(ComposerDraftStore.Saved saved){
        List<InputChip> restored=new ArrayList<InputChip>();
        for(ComposerDraftStore.Chip c:saved.chips){
            if("PASTE".equals(c.type))restored.add(c.placeholder==null?InputChip.pasteChip(c.content):InputChip.pasteChip(c.content,c.placeholder));
            else restored.add(InputChip.textChip(InputChip.Type.valueOf(c.type),c.content));
        }
        return new ComposerDraft(ComposerDraftStore.restoredText(saved),ComposerDraftStore.clampPosition(saved,saved.anchor),
                ComposerDraftStore.clampPosition(saved,saved.caret),0,0,saved.pasteSeq,null,restored,
                Collections.<String,InputChip>emptyMap());
    }

    /** 附件块显示文案里的名字：「图片：a.png」「文件：a.pdf」→ 全角冒号之后；没有冒号就原样 */
    static String attachmentName(String display){
        if(display==null)return "";
        int at=display.indexOf('：');
        return at<0||at==display.length()-1?display:display.substring(at+1);
    }

    public void onRunningChanged(SessionHandle h, boolean running) {
        final long binding=bindingGeneration.get();
        Platform.runLater(() -> {
            if (current != h||binding!=bindingGeneration.get()) return;
            this.running = h.running; // 延迟的旧回调不能覆盖当前真实运行状态。
            refreshDockStatus();      // 规划只管下一条任务：任务一开始就该收起「规划中」
            updateButton();
            updatePrompt();
            refreshPendingGuideRow();
            contextRing.setRunning(this.running);
            if (!this.running) planSuggestBar.hide();   // 建议属于刚结束的这一回合；任务停了就收起
        });
    }

    /** 意图守卫给出了“建议先规划”（MainWindow 转发自 SessionManager 监听）；只对当前会话显示 */
    public void onPlanSuggested(SessionHandle h, com.minion.core.agent.IntentGuardNotice notice) {
        final long binding=bindingGeneration.get();
        Platform.runLater(() -> {
            if (current != h||binding!=bindingGeneration.get()||notice==null) return;
            if (running) planSuggestBar.show(notice);   // 回合已结束的建议没有可停止的东西，不再打扰
        });
    }

    /** AskUserQuestion 挂起状态变化（MainWindow 转发自 SessionManager 监听） */
    public void onAskChanged(SessionHandle h, boolean asking, String question) {
        final long binding=bindingGeneration.get();
        Platform.runLater(() -> {
            if (current != h||binding!=bindingGeneration.get()) return;
            this.askPending = h.askPending;
            this.askQuestion = h.askQuestion;
            this.askQuestionId = h.loop == null ? null : h.loop.pendingAskUserId();
            syncAskCard(h);
            updateButton();
            updatePrompt();
        });
    }

    /** 提问挂起时把结构化的问题交给问答卡；没有可渲染的结构或提问已结束就收起，用户照旧打字回答 */
    private void syncAskCard(SessionHandle h) {
        if (h != null && h.askPending && h.controller != null)
            askCard.show(h.controller.pendingAsk(), h.controller.askFollowsPlan(), h.controller.lastPlanText());
        else
            askCard.hide();
    }

    /** 主键盘与小键盘的数字键 → 1..9；不是数字键返回 0 */
    static int digitOf(KeyCode code) {
        if (code == null) return 0;
        if (code == KeyCode.DIGIT0 || code == KeyCode.NUMPAD0) return 0;
        for (int digit = 1; digit <= 9; digit++)
            if (code == KeyCode.valueOf("DIGIT" + digit) || code == KeyCode.valueOf("NUMPAD" + digit)) return digit;
        return 0;
    }

    /** 上下文统计更新（MainWindow 转发 SessionManager.Listener）：仅当前会话生效；
     *  无数据（max<=0）时隐藏不占位 */
    public void onContextStats(SessionHandle h, int used, int max) {
        final long binding=bindingGeneration.get();
        Platform.runLater(new Runnable() {
            @Override public void run() {
                if(current!=h||binding!=bindingGeneration.get())return;
                double threshold = 0.8; // 兜底；正常从 ContextManager 实时读取
                if (h!=null&&h.loop!=null&&h.loop.contextManager() != null && max > 0)
                    threshold = (double) h.loop.contextManager().autoCompressAtTokens() / max;
                boolean active = used > 0 && max > 0;
                contextRing.update(used, max, threshold, running);
                contextRing.setVisible(active);
                contextRing.setManaged(active);
                refreshContextItems(h);
            }
        });
    }

    /** 路线图 T17：上下文浮层里的“固定到上下文的文件”与“最大的工具输出”两行 */
    private void refreshContextItems(SessionHandle h) {
        contextRing.setPinnedFiles(h == null || h.loop == null ? null : h.loop.pinnedFiles());
        contextRing.setLargestOutputs(manager == null || h == null ? null : manager.largestToolOutputs(h, 3));
    }

    /** 固定 / 取消固定 / 折叠之后（MainWindow 转发）：刷新浮层里的两行 */
    public void onContextItems(final SessionHandle h) {
        final long binding=bindingGeneration.get();
        Platform.runLater(new Runnable() {
            @Override public void run() {if(current==h&&binding==bindingGeneration.get())refreshContextItems(h);}
        });
    }

    /** 压缩状态变化（MainWindow 转发）：仅当前会话生效，环形旋转动画 */
    public void setCompressing(SessionHandle h, boolean compressing) {
        final long binding=bindingGeneration.get();
        Platform.runLater(new Runnable() {
            @Override public void run() {if(current==h&&binding==bindingGeneration.get())contextRing.setCompressing(compressing);}
        });
    }

    /** 块 + 文本组装发送文本 */
    private String composedText() {
        return InputChip.compose(chips, input.getText());
    }

    /** 发送后清空：块 + 文本区 + 弹层（块行 unmanaged 自动归位）；占位符状态一并重置 */
    private void clearComposer() {
        drafts.remove(current);
        forgetDiskDraft(current);   // 发出去的不再是草稿：落盘的那份一并删掉
        chips.clear();
        chipRow.getChildren().clear();
        droppedPastes.clear();
        pasteSeq = 0;
        refreshChipRow();
        popup.hide();
        lastToken = null;
        inlineJustInserted = null;
        input.clear();
        updateButton();
        resetNavigation();
    }

    private boolean hasContent() {
        return !chips.isEmpty() || (input.getText() != null && !input.getText().trim().isEmpty());
    }

    // ==================== M1：方向键首尾、逻辑行 Home/End、空输入翻历史输入 ====================

    private static boolean isNavigationKey(KeyCode code) {
        return code == KeyCode.UP || code == KeyCode.DOWN || code == KeyCode.HOME || code == KeyCode.END;
    }

    /** 单按修饰键不算「按了别的键」：先按上再按 Shift 扩选时不至于把待机清掉 */
    private static boolean isModifierKey(KeyCode code) {
        return code == KeyCode.SHIFT || code == KeyCode.CONTROL || code == KeyCode.ALT || code == KeyCode.META;
    }

    private static InputNavPolicy.Key navKeyOf(KeyCode code) {
        if (code == KeyCode.UP) return InputNavPolicy.Key.UP;
        if (code == KeyCode.DOWN) return InputNavPolicy.Key.DOWN;
        if (code == KeyCode.HOME) return InputNavPolicy.Key.HOME;
        return InputNavPolicy.Key.END;
    }

    /** 导航状态全部归零：待机、释放观察、历史浏览（切会话、恢复草稿、发送清空、鼠标点击时调用） */
    private void resetNavigation() {
        navPolicy.reset();
        navKeyDown = null;
        historyIndex = -1;
        historyDraft = "";
    }

    /** 历史输入存储：开关关着时为 null（不读不写磁盘、不翻历史），每次用到时现读配置 */
    private PromptHistoryStore promptHistory() {
        if (!config.promptHistoryEnabled()) return null;
        if (promptHistory == null)
            promptHistory = PromptHistoryStore.open(Config.jarDir().resolve(".minion").resolve("prompt-history.json"));
        return promptHistory;
    }

    private boolean historyBrowsing() { return navPolicy.isHistoryBrowsing(); }

    private boolean historyCanPrevious() {
        List<String> entries = historyEntries();
        return historyBrowsing() ? historyIndex > 0 && historyIndex < entries.size() : !entries.isEmpty();
    }

    /** 没在浏览时向下没有更新的历史；浏览中向下总能走一步（越过最新一条就回到草稿） */
    private boolean historyCanNext() { return historyBrowsing(); }

    private List<String> historyEntries() {
        PromptHistoryStore store = promptHistory();
        return store == null ? Collections.<String>emptyList() : store.entries();
    }

    /** 上、下键翻历史输入：older=true 往前翻；越过最新一条时恢复进入历史前保存的草稿 */
    private void browseHistory(boolean older) {
        List<String> entries = historyEntries();
        if (!historyBrowsing()) {
            historyIndex = entries.size();
            historyDraft = input.getText();
        }
        historyIndex += older ? -1 : 1;
        if (historyIndex >= entries.size()) {
            showHistory(historyDraft);
            navPolicy.exitHistory();
            return;
        }
        if (historyIndex < 0) return;
        String entry = entries.get(historyIndex);
        navPolicy.enterHistory(entry); // 先登记再换文本：这次替换不算手动改动
        showHistory(entry);
    }

    private void showHistory(String text) {
        input.setText(text); // setText 会重置撤销历史：翻出来的条目 Ctrl+Z 不会退回上一条
        input.positionCaret(text.length());
    }

    /** 发送成功后记一条历史：只记输入框原文（块不展开）；记不下也不能影响发送 */
    private void recordPrompt(String raw) {
        try {
            if (isControlCommand(raw)) return;
            PromptHistoryStore store = promptHistory();
            if (store != null) store.add(raw);
        } catch (RuntimeException failure) {
            // 历史输入只是便利功能
        }
    }

    /** 以 / 开头的都是斜杠命令（本地执行的控制命令，或展开后才发给模型）：不进历史输入 */
    static boolean isControlCommand(String text) {
        return text != null && text.trim().startsWith("/");
    }

    private void updatePrompt() {
        boolean enterSends = config.enterSends();
        input.getTooltip().setText(sendKeyLabel(enterSends) + " 发送 · "
                + (enterSends ? "Shift+Enter" : "Enter") + " 换行\n@ 引用文件 · / 命令");
        if (askPending) {
            String q = askQuestion == null ? "" : askQuestion;
            input.setPromptText("回答: " + (q.length() > 40 ? q.substring(0, 40) + "…" : q));
        } else if (running) {
            input.setPromptText("补充指令…");
        } else {
            input.setPromptText("输入消息…");
        }
    }

    /** 按钮模式 → 背景样式类：内容空与运行中 #f48771（btn-send-empty），有内容非运行 #ff947c（btn-send-full）；纯静态可单测 */
    static String buttonStyleClass(BtnMode mode) {
        switch (mode) {
            case SEND:
            case ANSWER:
                return "btn-send-full";
            default:
                return "btn-send-empty";
        }
    }

    /** 当前发送键模式下该按键事件是否为「发送」：默认=Ctrl+Enter（精确修饰键语义，同 KeyCodeCombination）；
     *  Enter 发送模式=纯 Enter。弹层打开时由事件过滤器分流，不算发送 */
    static boolean isSendKey(KeyCode code, boolean ctrl, boolean shift, boolean alt, boolean meta, boolean enterSends) {
        if (code != KeyCode.ENTER) return false;
        if (enterSends) return !ctrl && !shift && !alt && !meta;
        return ctrl && !shift && !alt && !meta;
    }

    /** 发送键显示名（按钮 tooltip / 输入框占位提示用） */
    static String sendKeyLabel(boolean enterSends) {
        return enterSends ? "Enter" : "Ctrl+Enter";
    }

    private void updateButton() {
        BtnMode mode = buttonMode(running, askPending, hasContent());
        String sendKey = sendKeyLabel(config.enterSends());
        switch (mode) {
            case SEND:       applyStyle(arrowIcon, buttonStyleClass(mode), 1.0, "发送 (" + sendKey + ")"); break;
            case SEND_DIM:   applyStyle(arrowIcon, buttonStyleClass(mode), 0.35, "输入消息后发送 (" + sendKey + ")"); break;
            case SUPPLEMENT: applyStyle(arrowIcon, buttonStyleClass(mode), 1.0,
                    config.steerImmediateDelivery() ? "立即打断当前执行并优先处理这条引导 (" + sendKey + ")"
                            : "排队为下一项任务 (" + sendKey + ")"); break;
            case ANSWER:     applyStyle(arrowIcon, buttonStyleClass(mode), 1.0, "回答模型的提问 (" + sendKey + ")"); break;
            case ANSWER_DIM: applyStyle(arrowIcon, buttonStyleClass(mode), 0.35, "输入回答后发送 (" + sendKey + ")"); break;
            case STOP:       applyStyle(stopIcon, buttonStyleClass(mode), 1.0, "终止当前运行 (Esc)"); break;
        }
    }

    /** 多次暂存按输入顺序追加；纯逻辑供单测。 */
    static String mergePendingGuide(String existing, String added) {
        String next = added == null ? "" : added.trim();
        if (existing == null || existing.trim().isEmpty()) return next;
        if (next.isEmpty()) return existing.trim();
        return existing.trim() + "\n" + next;
    }

    static String pendingGuidePreview(String text) {
        if (text == null) return "";
        String oneLine = text.replace('\r', ' ').replace('\n', ' ').trim();
        return oneLine.length() > 80 ? oneLine.substring(0, 80) + "…" : oneLine;
    }

    private void stagePendingGuide(String text, List<ImagePart> images) {
        if (current == null || text == null || text.trim().isEmpty()) return;
        manager.stageGuidance(current, text, images);
        refreshPendingGuideRow();
    }

    private void refreshPendingGuideRow() {
        SessionHandle.QueuedMessage task=current==null?null:current.pendingGuide();
        boolean show = task != null;
        pendingGuideRow.setVisible(show);
        pendingGuideRow.setManaged(show);
        if (!show) return;
        String suffix = task.images.isEmpty() ? "" : "（附件 " + task.images.size() + " 个）";
        int count = current.queuedSnapshot().size();
        pendingGuideLabel.setText("完成后自动执行（队列 " + count + " 项）：" + pendingGuidePreview(task.text) + suffix);
        guideNowButton.setText(running ? "立即引导" : "作为新消息发送");
    }

    private void sendPendingGuide() {
        manager.promoteGuidance(current);
        refreshPendingGuideRow();
    }

    private void clearPendingGuide() {
        manager.discardGuidance(current);
        refreshPendingGuideRow();
    }

    public void onQueueChanged(SessionHandle h) {
        Platform.runLater(() -> { if(current==h) refreshPendingGuideRow(); });
    }

    private void applyStyle(SVGPath graphic, String styleClass, double opacity, String tip) {
        sendButton.setGraphic(graphic);
        sendButton.getStyleClass().removeAll("btn-primary", "btn-danger", "btn-send-full", "btn-send-empty");
        sendButton.getStyleClass().add(styleClass);
        sendButton.setOpacity(opacity);
        sendButton.setTooltip(new Tooltip(tip));
    }

    /** Ctrl+Enter / 按钮点击统一入口：按当前模式分发 */
    private void onAction() {
        onAction(true);
    }

    private void onAction(boolean allowStop) {
        if(appliedBinding!=bindingGeneration.get()||current!=null&&current.deleted)return;
        // 输入区缓存由异步回调更新；实际发消息时使用会话即时状态，防重复发送串轮。
        boolean displayedAnswerMode = askPending;
        if (current != null) {
            running = current.running;
            askPending = current.askPending;
        }
        // 界面仍显示“回答”但提问已经结束：这次点击不能偷偷变成发新任务/补充/停止。
        // 刷新按钮语义并保留草稿，用户看到新状态后可自行决定是否再次发送。
        if (displayedAnswerMode && !askPending) {
            updateButton(); updatePrompt();
            if (hasContent()) notifyChat("提问状态已改变，回答未发送。文字和附件已保留，请检查后重试。");
            return;
        }
        switch (allowStop ? buttonMode(running, askPending, hasContent())
                : keyboardMode(running, askPending, hasContent())) {
            case SEND:
                onSend();
                break;
            case SUPPLEMENT: {
                String text = composedText();
                if (text == null || text.trim().isEmpty()) return;
                List<ImagePart> images = composedImages();
                clearComposer();
                // 任务运行中输入的是 /help 清单里的命令（/auto、/model、/plan …）：立即执行。排给下一个任务的话，
                // 模型收到的就是“/auto”这几个字。命令面板本来就能在运行中执行这些命令，这里只是补上输入框这一入口
                String trimmedInput = text.trim();
                boolean directShellPrefix = trimmedInput.length() > 1
                        && (trimmedInput.startsWith("!") || trimmedInput.startsWith("&"));
                if (images.isEmpty() && current != null
                        && (directShellPrefix || com.minion.gui.command.CommandDispatcher.isDocumented(text))) {
                    manager.dispatchCommand(current, text);
                    refreshDockStatus();
                    if (afterCommand != null) afterCommand.run();
                    refreshPendingGuideRow();
                    break;
                }
                // 运行中手动回车/点击发送的普通补充：立即 steer（开关关时由 sendUserInput 回落原 send 排队）
                manager.sendUserInput(current, text, images);
                refreshPendingGuideRow();
                break;
            }
            case ANSWER: {
                String text = composedText();
                List<ImagePart> images = composedImages();
                if ((text == null || text.trim().isEmpty()) && images.isEmpty()) return;
                if (manager.sendAnswer(current, text, images, askQuestionId)) {recordPrompt(input.getText());clearComposer();}
                else notifyChat("回答未发送：提问已结束、状态已改变或附件无效。文字和附件已保留，请检查后重试。");
                break;
            }
            case STOP:
                if (current != null) manager.stop(current);
                break;
            case SEND_DIM:
            case ANSWER_DIM:
                break;
        }
    }

    private void onSend() {
        String text = composedText();
        List<ImagePart> images = composedImages();
        if ((text == null || text.trim().isEmpty()) && images.isEmpty()) return;
        String rawInput = input.getText(); // 历史输入记的是输入框原文，要在清空之前取
        clearComposer();
        SessionHandle target = current;
        if (target == null) {
            // 没有打开的对话时输入 /new：由会话管理层直接在目标项目里新建。不能先建一个“载体”对话再执行命令，
            // 否则会多出一个空对话（跨项目时它还留在原来的项目里）
            if (images.isEmpty() && manager.newConversationWithoutSession(text)) {
                refreshDockStatus();
                if (afterCommand != null) afterCommand.run();
                return;
            }
            target = manager.createSession(null);
            if (target == null) return;
            manager.activateSession(target);
        }
        recordPrompt(rawInput);
        // 做到底已是默认行为（普通任务模式 = 原 GOAL），不再有“护航”开关；/plan 武装的模式照常生效
        // 带图消息不走斜杠命令分发（图片无法本地处理，照发普通消息）
        if (images.isEmpty()) {
            manager.dispatchCommand(target, text); // 斜杠命令本地分发；普通消息走 send
            refreshDockStatus();                   // /plan 改的是「设了就一直生效」的状态，立刻反映
            // 斜杠命令（/model、/auto 等）会改掉两个下拉显示的状态：通知主窗口刷新。普通消息不必重建菜单
            if (afterCommand != null && text.trim().startsWith("/")) afterCommand.run();
            refreshPendingGuideRow();
        } else {
            manager.sendUserInput(target, text, images);
        }
    }

    /** 图片块 → ImagePart 列表：解析 data URI 头拆 mime/base64；name 取 display 的「图片：」前缀之后 */
    private List<ImagePart> composedImages() {
        List<ImagePart> out = new ArrayList<ImagePart>();
        for (InputChip c : chips) {
            if (c == null || c.type != InputChip.Type.IMAGE) continue;
            int comma = c.content.indexOf(',');
            if (comma < 0 || !c.content.startsWith("data:")) continue;
            String header = c.content.substring(0, comma); // data:<mime>;base64
            int semi = header.indexOf(';');
            String mime = semi > 5 ? header.substring(5, semi) : header.substring(5);
            ImagePart p = new ImagePart();
            p.mime = mime;
            p.base64 = c.content.substring(comma + 1);
            p.name = c.display.startsWith("图片：") ? c.display.substring(3) : c.display;
            out.add(p);
        }
        return out;
    }

    /** 添加附件：图片走视觉通道，其他受支持文件在本地提取文本后加入当前消息。 */
    private void chooseAttachments() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("添加附件");
        chooser.getExtensionFilters().add(new ExtensionFilter("支持的文件",
                "*.png", "*.jpg", "*.jpeg", "*.gif", "*.bmp", "*.webp",
                "*.pdf", "*.ofd", "*.gd", "*.docx", "*.xlsx", "*.pptx", "*.txt", "*.md", "*.csv", "*.tsv",
                "*.json", "*.xml", "*.yaml", "*.yml", "*.log", "*.java", "*.py", "*.js", "*.ts",
                "*.html", "*.css", "*.sql", "*.sh", "*.ps1", "*.bat", "*.properties", "*.ini", "*.conf"));
        chooser.getExtensionFilters().add(new ExtensionFilter("图片文件",
                "*.png", "*.jpg", "*.jpeg", "*.gif", "*.bmp", "*.webp"));
        chooser.getExtensionFilters().add(new ExtensionFilter("文档和文本",
                "*.pdf", "*.ofd", "*.gd", "*.docx", "*.xlsx", "*.pptx", "*.txt", "*.md", "*.csv", "*.tsv",
                "*.json", "*.xml", "*.yaml", "*.yml", "*.log", "*.java", "*.py", "*.js", "*.ts",
                "*.html", "*.css", "*.sql", "*.sh", "*.ps1", "*.bat", "*.properties", "*.ini", "*.conf"));
        List<File> selected = chooser.showOpenMultipleDialog(getScene().getWindow());
        if (selected == null || selected.isEmpty()) return;
        addAttachments(selected);
    }

    /** 文件选择、拖放和剪贴板文件共用同一校验/解析路径。
     *  重解析（图片解码/文档提取）在附件后台线程执行；上限校验与 addChip 回到 FX 线程按最新块计数判定，
     *  选多个大文件不再逐个冻结界面。 */
    private void addAttachments(List<File> selected) {
        if (selected == null || selected.isEmpty()) return;
        final List<File> files = new ArrayList<File>(selected);
        attachmentPool.execute(() -> {
            for (final File f : files) {
                try {
                    if (isImage(f.getName())) {
                        if (f.length() > ImagePart.MAX_FILE_BYTES) {
                            notifyChat("图片超过 " + (ImagePart.MAX_FILE_BYTES / 1024 / 1024) + "MB，已跳过: " + f.getName());
                            continue;
                        }
                        final ToolResult overview = ViewImageTool.loadOverview(f.toPath());
                        if (!overview.ok || overview.images == null || overview.images.isEmpty()) {
                            notifyChat("图片无法进入视觉通道（" + f.getName() + "）: " + overview.output);
                            continue;
                        }
                        final ImagePart image = overview.images.get(0);
                        runOnFx(() -> {
                            int have = 0;
                            for (InputChip c : chips) if (c.type == InputChip.Type.IMAGE) have++;
                            if (have >= ImagePart.MAX_IMAGES) {
                                notifyChat("最多上传 " + ImagePart.MAX_IMAGES + " 张图片，已跳过: " + f.getName());
                                return;
                            }
                            addChip(InputChip.imageChip(image.mime, image.base64, f.getName()));
                        });
                    } else {
                        AttachmentReader.Result result;
                        try { result=AttachmentReader.read(f.toPath()); }
                        catch(com.minion.core.tools.data.GdSupport.ReaderRequired nativeGd){
                            result=chooseGdExportOnFx(f);
                            if(result==null)continue;
                        }
                        final AttachmentReader.Result parsed = result;
                        runOnFx(() -> {
                            int documents = 0;
                            for (InputChip c : chips) if (c.type == InputChip.Type.FILE && c.display.startsWith("文件：")) documents++;
                            if (documents >= AttachmentReader.MAX_ATTACHMENTS) {
                                notifyChat("最多添加 " + AttachmentReader.MAX_ATTACHMENTS + " 个文档，已跳过: " + f.getName());
                                return;
                            }
                            addChip(InputChip.attachmentChip(parsed.promptText, parsed.displayName));
                        });
                        if (result.truncated) notifyChat("附件内容较长，已截取前 " + AttachmentReader.MAX_EXTRACTED_CHARS + " 个字符: " + f.getName());
                    }
                } catch (Exception ex) {
                    notifyChat("读取附件失败（" + f.getName() + "）: " + ex.getMessage());
                }
            }
        });
    }

    /** 后台线程跳回 FX 线程执行（已在 FX 线程则直接执行） */
    private static void runOnFx(Runnable r) {
        if (Platform.isFxApplicationThread()) r.run();
        else Platform.runLater(r);
    }

    /** GD 原件需要弹窗交互（书生阅读器导出）：后台线程经 FX 线程执行对话框并等待结果 */
    private AttachmentReader.Result chooseGdExportOnFx(final File original) throws Exception {
        if (Platform.isFxApplicationThread()) return chooseGdExport(original);
        final AtomicReference<Object> outcome = new AtomicReference<Object>();
        final CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try { outcome.set(chooseGdExport(original)); }
            catch (Exception e) { outcome.set(e); }
            finally { done.countDown(); }
        });
        done.await();
        Object r = outcome.get();
        if (r instanceof Exception) throw (Exception) r;
        return (AttachmentReader.Result) r;
    }

    private AttachmentReader.Result chooseGdExport(File original)throws Exception {
        javafx.scene.control.Alert prompt=new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.INFORMATION);
        if(getScene()!=null&&getScene().getWindow()!=null)prompt.initOwner(getScene().getWindow());
        prompt.setTitle("读取书生 GD 公文");
        prompt.setHeaderText(original.getName());
        String extra=config!=null&&!config.get("gd.converter.path","").trim().isEmpty()
                ?"\n也可以在对话里引用原文件，让 Document gd_read 调用已配置的本地转换程序。":"";
        prompt.setContentText("原生 GD 由书生阅读器解码。请按阅读器支持的格式导出 TXT、PDF 或 OFD，再在这里选择副本。"+extra);
        ButtonType open=new ButtonType("打开原件"), select=new ButtonType("选择导出副本");
        prompt.getButtonTypes().setAll(open,select,ButtonType.CANCEL);
        ButtonType choice=prompt.showAndWait().orElse(ButtonType.CANCEL);
        if(choice==open){
            if(!java.awt.Desktop.isDesktopSupported()||!java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.OPEN))
                throw new java.io.IOException("系统未配置GD打开方式；请手动用书生阅读器打开");
            java.awt.Desktop.getDesktop().open(original);
            notifyChat("已用系统关联打开GD原件。导出后请重新选择该GD，点击“选择导出副本”。");
            return null;
        }
        if(choice!=select)return null;
        FileChooser picker=new FileChooser();picker.setTitle("选择书生阅读器导出的副本");
        if(original.getAbsoluteFile().getParentFile().isDirectory())picker.setInitialDirectory(original.getAbsoluteFile().getParentFile());
        picker.getExtensionFilters().add(new ExtensionFilter("GD导出副本","*.txt","*.pdf","*.ofd"));
        File exported=picker.showOpenDialog(getScene()==null?null:getScene().getWindow());
        return exported==null?null:AttachmentReader.readGdExport(original.toPath(),exported.toPath());
    }

    void pasteFromSystemClipboard(){
        if(!input.isEditable()||input.isDisabled()||appliedBinding!=bindingGeneration.get())return;
        try{
            Clipboard clipboard=Clipboard.getSystemClipboard();
            pasteFrom(clipboard.getString(),clipboard::getFiles,clipboard::getImage);
        }catch(RuntimeException e){notifyChat("读取剪贴板失败: "+e.getMessage());}
    }

    /** Ask for alternate representations lazily: Office may advertise text and a rendered image together. */
    void pasteFrom(String text,Supplier<List<File>> files,Supplier<Image> image){
        if(text!=null&&!text.isEmpty()){
            if(InputChip.shouldChipPaste(text)){
                String placeholder;
                do{placeholder="[粘贴块"+(++pasteSeq)+"]";}while(input.getText().contains(placeholder));
                InputChip chip=InputChip.pasteChip(text,placeholder);
                addChip(chip);
                input.replaceSelection(placeholder);
                // A TextFormatter or rejected edit must not leave an unattached block.
                if(!input.getText().contains(placeholder))removeChipAt(chips.indexOf(chip));
            }else input.replaceSelection(text);
            return;
        }
        List<File> attachments=files.get();
        if(attachments!=null&&!attachments.isEmpty()){addAttachments(attachments);return;}
        Image bitmap=image.get();
        if(bitmap!=null)addClipboardImage(bitmap);
    }

    /** 剪贴板位图转 PNG 后直接进入视觉通道，不在磁盘创建临时文件。
     *  像素快照在 FX 线程完成，PNG 编码与上限判定放附件后台线程，大图不再冻结界面。 */
    private void addClipboardImage(Image bitmap) {
        int have = 0;
        for (InputChip c : chips) if (c.type == InputChip.Type.IMAGE) have++;
        if (have >= ImagePart.MAX_IMAGES) { notifyChat("最多上传 " + ImagePart.MAX_IMAGES + " 张图片"); return; }
        final java.awt.image.BufferedImage snapshot;
        try {
            snapshot = SwingFXUtils.fromFXImage(bitmap, null);
        } catch (Exception e) { notifyChat("读取剪贴板图片失败: " + e.getMessage()); return; }
        attachmentPool.execute(() -> {
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ImageIO.write(snapshot, "png", out);
                byte[] bytes = out.toByteArray();
                if (bytes.length > ImagePart.MAX_FILE_BYTES) { notifyChat("剪贴板图片超过大小限制"); return; }
                final String base64 = Base64.getEncoder().encodeToString(bytes);
                runOnFx(() -> {
                    int n = 0;
                    for (InputChip c : chips) if (c.type == InputChip.Type.IMAGE) n++;
                    if (n >= ImagePart.MAX_IMAGES) { notifyChat("最多上传 " + ImagePart.MAX_IMAGES + " 张图片"); return; }
                    addChip(InputChip.imageChip("image/png", base64, "剪贴板图片.png"));
                });
            } catch (Exception e) { notifyChat("读取剪贴板图片失败: " + e.getMessage()); }
        });
    }

    private static boolean isImage(String name) {
        String n = name == null ? "" : name.toLowerCase();
        return n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".gif") || n.endsWith(".bmp") || n.endsWith(".webp");
    }

    /** 文件名后缀 → mime；未知后缀兜底 png */
    private static String mimeFor(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".webp")) return "image/webp";
        return "image/png";
    }

    // ==================== §10.1 Vim 模式接线（/vim 开关 → 状态机驱动 TextArea） ====================

    /** Vim 激活（/vim 已开且状态机就绪） */
    private boolean vimActive() {
        return manager != null && manager.vimEnabled() && manager.vim() != null;
    }

    /** Vim 键处理：返回 true=已消费（e 已 consume）；INSERT 放行原生输入（false 继续常规管线） */
    private boolean handleVimKey(KeyEvent e, boolean ctrl, boolean shift, boolean alt, boolean meta,
            boolean enterSends) {
        com.minion.core.ui.vim.VimMachine vim = manager.vim();
        // 发送键在 Vim 下仍最高优先（Ctrl+Enter 或 Enter 照发送）
        if (isSendKey(e.getCode(), ctrl, shift, alt, meta, enterSends)) return false;
        if (vim.mode() == com.minion.core.ui.vim.VimMachine.Mode.INSERT) {
            // INSERT 模式：Esc 回 NORMAL；其余放行原生输入（中文输入法不受干扰）
            if (e.getCode() == KeyCode.ESCAPE) {
                e.consume();
                vim.feed("esc");
                syncVimToInput(vim);
                return true;
            }
            return false;   // 原生输入
        }
        // NORMAL 模式：Esc 无操作；可打印字符与方向键走状态机
        if (e.getCode() == KeyCode.ESCAPE) { e.consume(); return true; }
        String key = vimKeyOf(e, ctrl, shift, alt, meta);
        if (key == null) return false;   // 不可映射键放行（F 功能键等）
        e.consume();
        // 同步当前文本与光标进状态机（用户可能经剪贴板/鼠标编辑过）
        String currentText = input.getText();
        int caretPos = input.getCaretPosition();
        if (!java.util.Objects.equals(currentText, vim.text())) vim.setText(currentText);
        // feed
        boolean handled = vim.feed(key);
        if (handled) syncVimToInput(vim);
        return true;
    }

    /** FX KeyEvent → Vim 键名（单字符可打印；方向键映射 hjkl；null=不可映射放行） */
    private static String vimKeyOf(KeyEvent e, boolean ctrl, boolean shift, boolean alt, boolean meta) {
        if (ctrl || alt || meta) return null;   // 修饰键组合不进 Vim（留给快捷键系统）
        KeyCode c = e.getCode();
        if (c == KeyCode.LEFT) return "h";
        if (c == KeyCode.RIGHT) return "l";
        if (c == KeyCode.HOME) return "0";
        if (c == KeyCode.END) return "$";
        String ch = e.getText();
        if (ch != null && ch.length() == 1) {
            char k = ch.charAt(0);
            if (k >= 32 && k < 127) return shift ? ch : ch.toLowerCase();   // 可打印 ASCII
        }
        return null;
    }

    /** VimMachine 状态同步回 TextArea（文本+光标+模式提示） */
    private void syncVimToInput(com.minion.core.ui.vim.VimMachine vim) {
        String text = vim.text();
        if (!java.util.Objects.equals(text, input.getText())) input.setText(text);
        int cursor = Math.min(vim.cursor(), text.length());
        if (input.getCaretPosition() != cursor) input.positionCaret(cursor);
        // 模式提示（追加 pendingCount 信息到 Tooltip——不动布局）
        String mode = vim.mode() == com.minion.core.ui.vim.VimMachine.Mode.INSERT ? "-- INSERT --" : "";
        String pending = vim.state().pendingCount;
        input.setPromptText(mode + (pending.isEmpty() ? "" : " count:" + pending));
    }

    /** 聊天区提示（无会话时静默忽略；发送前必先有会话或上传仅装饰） */
    private void notifyChat(String msg) {
        if (current != null) current.controller.onWarning(msg);
    }
}
