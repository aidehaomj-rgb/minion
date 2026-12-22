package com.minion.gui.plugin;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.event.ActionEvent;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 浏览器工具配置弹窗：path / port / userDataDir / headless / timeoutMs / attach / dialogPolicy，以及站点策略（allowedOrigins / deniedOrigins）、
 * 危险动作（dangerousPatterns）和审计开关（内网浏览器方案 BR8，2026-12-15），以及站点并发锁（siteLockTimeoutMs，BR10）、下载目录（downloadDir，BR11），全部读写 tools.json。
 * BR11 起后面这几项收在可折叠的「高级配置」里（有一项不是默认值时默认展开）；弹窗顶上多一行「端口上有没有 Chrome 在监听」。
 * 保存即生效——BrowserPlugin.onConfigChanged() 会关掉 minion 自启的 Chrome 并按新配置重建
 * （已打开的页面会丢失，弹窗顶部有明确标注）；附着模式只断开自己的调试连接，不动用户自己的 Chrome。
 *
 * <p>「附着到已有 Chrome」：用户点弹窗里的「启动浏览器」（内网浏览器方案 BR9；或者按弹窗给的命令自己启动）得到一个带调试端口的 Chrome，
 * 在里面手工完成一次 UKey/SSO 登录，之后 minion 直接连这个端口（登录态留在那个用户数据目录里），不再启动新进程。</p>
 */
public class BrowserConfigDialog {

    public static void show(Window owner, final ToolPluginManager plugins) {
        final BrowserPlugin plugin = plugins.browserPlugin();
        final BrowserConfig cfg = plugin.config();

        Dialog<Void> d = new Dialog<Void>();
        if (owner != null) d.initOwner(owner);
        d.setTitle("浏览器操作 配置");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Theme.style(d);

        final Label note = new Label(noteText(cfg.attach));
        note.setWrapText(true);
        note.getStyleClass().add("msg-thinking");
        final Label error = PluginUi.errorLabel();

        // 探测本机的 Chrome 与版本（内网浏览器方案 BR1，2026-12-15）：要问注册表（reg.exe），放后台线程，结果回 JavaFX 线程显示；
        // 路径栏还空着就直接填上探测到的（内网机器上不用手填）
        final Label detected = new Label("正在探测本机的 Chrome…");
        detected.setWrapText(true);
        detected.getStyleClass().add("msg-thinking");

        final TextField path = new TextField(cfg.path);
        Button browse = new Button("浏览…");
        browse.getStyleClass().add("btn-ghost");
        browse.setOnAction(e -> {
            FileChooser fc = new FileChooser();
            fc.setTitle("选择浏览器程序");
            fc.getExtensionFilters().addAll(
                    new FileChooser.ExtensionFilter("可执行文件", "*.exe"),
                    new FileChooser.ExtensionFilter("所有文件", "*.*"));
            // 当前值若是存在的文件，初始定位到其父目录
            File f = new File(path.getText().trim());
            if (f.isFile() && f.getParentFile() != null && f.getParentFile().isDirectory()) {
                fc.setInitialDirectory(f.getParentFile());
            }
            File picked = fc.showOpenDialog(owner);
            if (picked != null) path.setText(picked.getAbsolutePath());
        });
        HBox pathBox = new HBox(6, path, browse);
        HBox.setHgrow(path, Priority.ALWAYS);
        Thread prober = new Thread(() -> {
            final ChromeLauncher.Detection detection = ChromeLauncher.detect();
            final String shown = detectionText(detection);
            final String found = detection.path;
            Platform.runLater(() -> {
                detected.setText(shown);
                if (found != null && path.getText().trim().isEmpty()) path.setText(found);
            });
        }, "minion-browser-detect");
        prober.setDaemon(true);
        prober.start();

        final TextField port = new TextField(String.valueOf(cfg.port));
        final TextField userDataDir = new TextField(cfg.userDataDir);
        final CheckBox attach = new CheckBox("附着到已运行的 Chrome（不启动新进程，直接复用它里面的登录态）");
        attach.setSelected(cfg.attach);
        final CheckBox headless = new CheckBox("无头模式");
        headless.setSelected(cfg.headless);
        headless.setDisable(cfg.attach);
        final TextField timeoutMs = new TextField(String.valueOf(cfg.timeoutMs));
        // 页面弹窗怎么办（tools.json 的 browser.dialogPolicy）：默认停下来问；自动点「确定」等于授权 minion 自动确认页面上的每一次询问
        final ChoiceBox<String> dialogPolicy = new ChoiceBox<String>(FXCollections.observableArrayList(DIALOG_CHOICES));
        dialogPolicy.setValue(dialogChoiceOf(cfg.dialogPolicy));
        // 站点策略 / 危险动作 / 审计（tools.json 的 browser.allowedOrigins / deniedOrigins / dangerousPatterns / auditEnabled；内网浏览器方案 BR8）
        final TextField allowedOrigins = new TextField(cfg.allowedOrigins == null ? "" : cfg.allowedOrigins);
        allowedOrigins.setPromptText("留空 = 不限制；只操作这些站点，如 http://oa.corp, http://sso.corp:8080");
        final TextField deniedOrigins = new TextField(cfg.deniedOrigins == null ? "" : cfg.deniedOrigins);
        deniedOrigins.setPromptText("留空 = 不拒绝；这些站点一律不操作");
        final TextField dangerousPatterns = new TextField(cfg.dangerousPatterns == null ? "" : cfg.dangerousPatterns);
        dangerousPatterns.setPromptText("留空 = 不额外确认；点了会出事的文字，如 删除, 作废, 审批通过（css= 开头是选择器）");
        final CheckBox auditEnabled = new CheckBox("把浏览器动作记进审计（程序目录 .minion/browser/audit.jsonl，只记摘要：输入的文字只记长度）");
        auditEnabled.setSelected(cfg.auditEnabled);
        // 站点并发锁（tools.json 的 browser.siteLockTimeoutMs；内网浏览器方案 BR10）：0 = 不加锁；开了之后同一个站点上别的会话在操作时，写动作最多等这么久
        final TextField siteLock = new TextField(String.valueOf(cfg.siteLockTimeoutMs));
        siteLock.setPromptText("0 = 不加锁；30000 = 同一个站点上别的会话在操作时，写动作最多排队等 30 秒");
        // 下载目录（tools.json 的 browser.downloadDir；内网浏览器方案 BR11）：下载动作不带 path 时用的目录，只能在工作区内
        final TextField downloadDir = new TextField(cfg.downloadDir == null ? "" : cfg.downloadDir);
        downloadDir.setPromptText("留空 = 工作区下的 browser-downloads；可填工作区里的目录，如 downloads/oa");
        // 实时画面（tools.json 的 browser.screencast；内网浏览器方案 BR13）：右侧「浏览器」面板开着时推不推画面
        final CheckBox screencast = new CheckBox("右侧「浏览器」面板显示实时画面（关掉只看状态，省 CPU）");
        screencast.setSelected(cfg.screencast);
        // 弹窗顶上那行「端口上有没有 Chrome 在监听」（内网浏览器方案 BR11）：开窗时探一次，不卡界面
        final Label listening = new Label("正在看端口 " + cfg.port + " 上有没有 Chrome…");
        listening.setWrapText(true);
        listening.getStyleClass().add("msg-thinking");
        probeListening(String.valueOf(cfg.port), listening);
        port.textProperty().addListener((obs, o, n) -> listening.setText("端口改了：点「测试连接」看新端口上有没有 Chrome"));

        // 自己启动一个「可附着」的 Chrome 的命令：路径/端口/用户数据目录改了就跟着变
        final Label command = new Label();
        command.setWrapText(true);
        command.getStyleClass().add("msg-code");
        final Label probe = new Label();
        probe.setWrapText(true);
        probe.getStyleClass().add("msg-thinking");
        Button copy = new Button("复制启动命令");
        copy.getStyleClass().add("btn-ghost");
        copy.setOnAction(e -> {
            String text = attachCommandFor(path.getText(), port.getText(), userDataDir.getText());
            ClipboardContent content = new ClipboardContent();
            content.putString(text);
            Clipboard.getSystemClipboard().setContent(content);
        });
        Button launch = new Button("启动浏览器");
        launch.getStyleClass().add("btn-ghost");
        // 只在用户亲手点的时候才启动（内网浏览器方案 BR9）：起一个有界面、可附着的 Chrome 给用户登录用；minion 自己永不替用户启动
        launch.setOnAction(e -> launchBrowser(path.getText(), port.getText(), userDataDir.getText(), probe));
        Button test = new Button("测试连接");
        test.getStyleClass().add("btn-ghost");
        test.setOnAction(e -> testConnection(port.getText(), probe));
        HBox actions = new HBox(6, copy, launch, test);
        VBox attachHelp = new VBox(6, new Label("点「启动浏览器」（或者在命令行里运行下面这行），在那个 Chrome 里登录一次内网 SSO/UKey，再点「测试连接」"), command, actions, probe);
        attachHelp.setVisible(attach.isSelected());
        attachHelp.setManaged(attach.isSelected());
        attach.selectedProperty().addListener((obs, was, on) -> {
            attachHelp.setVisible(on);
            attachHelp.setManaged(on);
            headless.setDisable(on);
            note.setText(noteText(on));
            refreshCommand(command, path.getText(), port.getText(), userDataDir.getText());
        });
        refreshCommand(command, path.getText(), port.getText(), userDataDir.getText());
        path.textProperty().addListener((obs, o, n) -> refreshCommand(command, n, port.getText(), userDataDir.getText()));
        port.textProperty().addListener((obs, o, n) -> { refreshCommand(command, path.getText(), n, userDataDir.getText()); probe.setText(""); });
        userDataDir.textProperty().addListener((obs, o, n) -> refreshCommand(command, path.getText(), port.getText(), n));

        // 高级配置（内网浏览器方案 BR11）：弹窗策略、站点清单、危险动作、审计、站点并发锁、下载目录收进可折叠的一块，
        // 免得弹窗一打开就是十几行；有一项不是默认值时就默认展开，免得用户以为自己没配过
        final VBox advanced = new VBox(10,
                PluginUi.row("页面弹窗:", dialogPolicy),
                PluginUi.row("允许站点:", allowedOrigins),
                PluginUi.row("拒绝站点:", deniedOrigins),
                PluginUi.row("危险动作:", dangerousPatterns),
                PluginUi.row("审计:", auditEnabled),
                PluginUi.row("站点并发锁(ms):", siteLock),
                PluginUi.row("下载目录:", downloadDir),
                PluginUi.row("实时画面:", screencast));
        final CheckBox advancedToggle = new CheckBox("高级配置（页面弹窗、站点清单、危险动作、审计、站点并发锁、下载目录、实时画面）");
        advancedToggle.setSelected(!advancedIsDefault(cfg));
        advanced.setVisible(advancedToggle.isSelected());
        advanced.setManaged(advancedToggle.isSelected());
        advancedToggle.selectedProperty().addListener((obs, was, on) -> {
            advanced.setVisible(on);
            advanced.setManaged(on);
        });

        VBox rows = new VBox(10);
        rows.setPadding(PluginUi.padding());
        Label defaultsNote = new Label(defaultsSummaryText(cfg));
        defaultsNote.setWrapText(true);
        defaultsNote.getStyleClass().add("msg-thinking");
        rows.getChildren().addAll(note, defaultsNote, error, detected, listening,
                PluginUi.row("运行方式:", attach),
                PluginUi.row("浏览器路径:", pathBox),
                PluginUi.row("调试端口:", port),
                PluginUi.row("用户数据目录:", userDataDir),
                PluginUi.row("无头模式:", headless),
                PluginUi.row("超时(ms):", timeoutMs),
                advancedToggle, advanced,
                attachHelp);
        d.getDialogPane().setContent(rows);
        d.getDialogPane().setPrefWidth(620);

        // DialogPane 对任意按钮点击都会关窗，校验失败必须用捕获阶段 filter 先 consume（同「应用」按钮技巧）
        Button ok = (Button) d.getDialogPane().lookupButton(ButtonType.OK);
        ok.addEventFilter(ActionEvent.ACTION, ev -> {
            String problem = validate(path.getText(), attach.isSelected(), port.getText(), timeoutMs.getText());
            if (problem.isEmpty()) {
                problem = policyProblem(allowedOrigins.getText(), deniedOrigins.getText(), dangerousPatterns.getText());
                if (problem.isEmpty()) problem = siteLockProblem(siteLock.getText());
                if (problem.isEmpty()) problem = downloadDirProblem(downloadDir.getText());
                if (!problem.isEmpty()) advancedToggle.setSelected(true);   // 错在高级配置里：先展开，用户才看得到是哪一框
            }
            if (!problem.isEmpty()) {
                showError(error, problem);
                ev.consume();
                return;
            }
            cfg.path = path.getText().trim();
            cfg.port = PluginUi.parsePositiveInt(port.getText());
            cfg.userDataDir = userDataDir.getText().trim();
            cfg.attach = attach.isSelected();
            cfg.headless = headless.isSelected();
            cfg.timeoutMs = PluginUi.parsePositiveInt(timeoutMs.getText());
            cfg.dialogPolicy = dialogPolicyOf(dialogPolicy.getValue());
            cfg.allowedOrigins = allowedOrigins.getText().trim();
            cfg.deniedOrigins = deniedOrigins.getText().trim();
            cfg.dangerousPatterns = dangerousPatterns.getText().trim();
            cfg.auditEnabled = auditEnabled.isSelected();
            cfg.siteLockTimeoutMs = Integer.parseInt(siteLock.getText().trim());
            cfg.downloadDir = downloadDir.getText().trim();
            cfg.screencast = screencast.isSelected();
            plugins.save();
            plugin.onConfigChanged();   // 关旧 Chrome + 按新配置懒建
        });
        // 输入变化即清掉上一次的错误提示
        port.textProperty().addListener((obs, o, n) -> hideError(error));
        timeoutMs.textProperty().addListener((obs, o, n) -> hideError(error));
        allowedOrigins.textProperty().addListener((obs, o, n) -> hideError(error));
        deniedOrigins.textProperty().addListener((obs, o, n) -> hideError(error));
        dangerousPatterns.textProperty().addListener((obs, o, n) -> hideError(error));
        siteLock.textProperty().addListener((obs, o, n) -> hideError(error));
        downloadDir.textProperty().addListener((obs, o, n) -> hideError(error));

        d.showAndWait();
    }

    /** 高级配置里是不是全都还是默认值（内网浏览器方案 BR11）：是的话弹窗打开时那一块收着。实时画面（BR13）出厂是开着的，也算默认值 */
    static boolean advancedIsDefault(BrowserConfig cfg) {
        if (cfg == null) return true;
        String policy = cfg.dialogPolicy == null ? "" : cfg.dialogPolicy.trim();
        return (policy.isEmpty() || "ask".equals(policy))
                && empty(cfg.allowedOrigins) && empty(cfg.deniedOrigins) && empty(cfg.dangerousPatterns)
                && cfg.auditEnabled && cfg.siteLockTimeoutMs == 0 && empty(cfg.downloadDir) && cfg.screencast;
    }

    private static boolean empty(String s) { return s == null || s.trim().isEmpty(); }

    /** 下载目录那一框（内网浏览器方案 BR11）：留空 = 工作区下的 browser-downloads；不能含 ..（只能在工作区内，越界在用的时候还会被拒）；没问题返回空串 */
    static String downloadDirProblem(String text) {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) return "";
        for (String piece : value.split("[/\\\\]"))
            if ("..".equals(piece)) return "下载目录不能含 ..（只能在工作区内），未保存";
        if (value.indexOf('\0') >= 0) return "下载目录里有非法字符，未保存";
        return "";
    }

    /** 弹窗顶上那行：端口上有 Chrome 在监听 / 没有（内网浏览器方案 BR11） */
    static String listeningText(int port, String version) {
        return "端口 " + port + "：" + (version == null || version.isEmpty() ? "有 Chrome 在监听" : "有 Chrome 在监听（版本 " + version + "）")
                + "；minion 连的就是它";
    }

    static String notListeningText(int port) {
        return "端口 " + port + "：现在没有 Chrome 在监听（保存后第一次用时按运行方式启动 / 附着；也可以点「启动浏览器」）";
    }

    /** 开窗时看一眼端口上有没有 Chrome：探测放后台线程（HTTP，不卡界面），结果回 JavaFX 线程显示。只探测，绝不会启动 Chrome */
    static void probeListening(String port, Label result) {
        final int p = PluginUi.parsePositiveInt(port);
        if (p < 0) {
            result.setText("端口不是正整数");
            return;
        }
        Thread worker = new Thread(() -> {
            String text;
            try {
                ChromeLauncher probe = new ChromeLauncher("", p, Paths.get("."), true, 3000, true);
                probe.browserEndpoint();
                text = listeningText(p, probe.reportedVersion());
            } catch (Exception e) {
                text = notListeningText(p);
            }
            final String shown = text;
            Platform.runLater(() -> result.setText(shown));
        }, "minion-browser-listening");
        worker.setDaemon(true);
        worker.start();
    }

    /** 站点并发锁那一框（内网浏览器方案 BR10）：必须是 0 或正整数（0 = 不加锁）；没问题返回空串 */
    static String siteLockProblem(String text) {
        String value = text == null ? "" : text.trim();
        if (!value.matches("[0-9]{1,9}")) return "站点并发锁(ms) 必须是 0 或正整数（0 = 不加锁），未保存";
        return "";
    }

    /** 站点策略 / 危险动作三个框写错了的那句话（没写错是空串）：清单写错了按「全部拒绝」生效，所以保存前就拦下来 */
    static String policyProblem(String allowedOrigins, String deniedOrigins, String dangerousPatterns) {
        com.minion.core.tools.browser.BrowserPolicy policy =
                com.minion.core.tools.browser.BrowserPolicy.parse(allowedOrigins, deniedOrigins, dangerousPatterns);
        String sites = policy.problem(), danger = policy.dangerProblem();
        if (!sites.isEmpty()) return "站点清单有误，未保存：" + sites;
        if (!danger.isEmpty()) return "危险动作清单有误，未保存：" + danger;
        return "";
    }

    /** 弹窗策略下拉框里的三个选项：存进 tools.json 的值是括号前面那一段（ask / accept / dismiss） */
    static final String[] DIALOG_CHOICES = {
            "ask（停下来问我：动作带回弹窗内容，由模型 / 用户决定）",
            "accept（自动点「确定」）",
            "dismiss（自动点「取消」）"};

    /** 下拉框里选的那一项 → tools.json 里的值；不认识的按 ask */
    static String dialogPolicyOf(String choice) {
        for (String c : DIALOG_CHOICES) if (c.equals(choice)) return c.substring(0, c.indexOf('（'));
        return "ask";
    }

    /** tools.json 里的值 → 下拉框里对应的那一项；不认识的按 ask */
    static String dialogChoiceOf(String policy) {
        String normalized = BrowserSession.normalizeDialogPolicy(policy);
        for (String c : DIALOG_CHOICES) if (c.startsWith(normalized + "（")) return c;
        return DIALOG_CHOICES[0];
    }

    static String noteText(boolean attach) {
        return attach
                ? "保存立即生效。附着模式只连接你自己启动的 Chrome（见下方启动指引），不启动也不关闭它；minion 第一次使用时会自己开一个页签，不动你已打开的页签"
                : "保存立即生效；已打开的浏览器页面会被关闭";
    }

    /** 出厂默认与当前生效值说明（纯静态文案，不依赖 JavaFX 初始化；供弹窗与单测核对） */
    public static String defaultsSummaryText(BrowserConfig config) {
        BrowserConfig d = new BrowserConfig();
        BrowserConfig c = config == null ? d : config;
        return "当前出厂默认：浏览器启用（enabled=" + d.enabled + "）、网页脚本关（evalEnabled=" + d.evalEnabled
                + "）、实时画面推流 " + d.screencast + "、动作后读回 " + d.postActionReadback + "、闭环诊断 " + d.closedLoopDiagnostics
                + "；桌面默认关闭。当前生效：浏览器" + (c.enabled ? "启用" : "关闭") + "、网页脚本" + (c.evalEnabled ? "开" : "关")
                + "、动作后读回" + (c.postActionReadback ? "开" : "关") + "、闭环诊断" + (c.closedLoopDiagnostics ? "开" : "关")
                + "。显式保存的设置优先，路径为空首次调用在后台自动探测 Chrome。";
    }

    /** 弹窗顶上那行探测结果：版本、路径、比内网基线（109）老时给警告；没找到就说没找到并指路（本机有 Edge 时只提一句它在哪，不替用户选） */
    static String detectionText(ChromeLauncher.Detection detection) {
        if (detection == null || !detection.found()) {
            String edge = detection == null || detection.alternative == null ? ""
                    : "；本机有 Edge（也是 Chromium 内核，可以点「浏览…」选它）：" + detection.alternative;
            return "没有探测到 Chrome：点「浏览…」选择 chrome.exe（一般装在 C:\\Program Files\\Google\\Chrome\\Application\\ 下）" + edge;
        }
        String origin = detection.versionSource == null || detection.versionSource.isEmpty() ? "" : "，版本读自" + detection.versionSource;
        return "探测到：" + detection.summary() + origin + "。不会自动下载或升级浏览器";
    }

    /** 保存前的校验；没问题返回空串（非附着模式下路径留空等于「未配置」，与以前一致） */
    static String validate(String path, boolean attach, String port, String timeoutMs) {
        if (PluginUi.parsePositiveInt(port) < 0) return "调试端口必须是正整数，未保存";
        if (PluginUi.parsePositiveInt(timeoutMs) < 0) return "超时(ms) 必须是正整数，未保存";
        return "";
    }

    /** 给用户看的「自己启动一个可附着的 Chrome」命令；路径没填就用自动探测到的 Chrome，端口不合法时返回空串 */
    static String attachCommandFor(String path, String port, String userDataDir) {
        int p = PluginUi.parsePositiveInt(port);
        if (p < 0) return "";
        String chrome = path == null ? "" : path.trim();
        if (chrome.isEmpty()) chrome = ChromeLauncher.findChrome();
        if (chrome == null) chrome = "<chrome.exe 的完整路径>";
        return ChromeLauncher.attachCommand(chrome, p, Paths.get(userDataDir == null || userDataDir.trim().isEmpty()
                ? "./.minion/browser-profile" : userDataDir.trim()).toAbsolutePath().toString());
    }

    private static void refreshCommand(Label command, String path, String port, String userDataDir) {
        String text = attachCommandFor(path, port, userDataDir);
        command.setText(text.isEmpty() ? "（端口填成正整数后显示启动命令）" : text);
    }

    /** 探测端口上有没有可附着的 Chrome：HTTP 探测放后台线程，结果回 JavaFX 线程显示，不卡住弹窗 */
    static void testConnection(String port, Label result) {
        final int p = PluginUi.parsePositiveInt(port);
        if (p < 0) {
            result.setText("端口不是正整数");
            return;
        }
        result.setText("正在连接 127.0.0.1:" + p + " …");
        Thread worker = new Thread(() -> {
            String text;
            try {
                // 附着模式的 launcher 只探测，绝不会替用户启动 Chrome
                new ChromeLauncher("", p, Paths.get("."), true, 3000, true).browserEndpoint();
                text = "已连上：127.0.0.1:" + p + " 上有可附着的 Chrome";
            } catch (Exception e) {
                text = e.getMessage() == null ? "连接失败" : e.getMessage();
            }
            final String shown = text;
            Platform.runLater(() -> result.setText(shown));
        }, "minion-browser-probe");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 「启动浏览器」（内网浏览器方案 BR9）：按弹窗里现在填的路径 / 端口 / 用户数据目录起一个有界面、可附着的 Chrome。
     * 起进程放后台线程，结果回 JavaFX 线程显示。这个实例是用户自己的浏览器，启动之后不记在任何地方、minion 退出时也不关它。
     */
    static void launchBrowser(String path, String port, String userDataDir, Label result) {
        final int p = PluginUi.parsePositiveInt(port);
        if (p < 0) {
            result.setText("端口不是正整数");
            return;
        }
        String starting = launchStartText(p);
        if (starting == null) {   // 上一次还在跑：连点两下不起第二个实例
            result.setText(launchBusyText(p));
            return;
        }
        result.setText(starting);
        final ChromeLauncher launcher = launcherFor(path, p, userDataDir);
        Thread worker = new Thread(() -> {
            String text;
            try {
                text = launchResultText(launcher.launchAttach(), p, launcher.reportedVersion());
            } catch (Exception e) {
                text = e.getMessage() == null ? "启动失败" : e.getMessage();
            } finally {
                launchFinished();
            }
            final String shown = text;
            Platform.runLater(() -> result.setText(shown));
        }, "minion-browser-launch");
        worker.setDaemon(true);
        worker.start();
    }

    /** 「启动浏览器」进行中的标记：启动线程没回来之前，再点也不起（第二个实例会因为用户数据目录被占着马上退出，报出来还像是启动失败） */
    private static final AtomicBoolean LAUNCHING = new AtomicBoolean(false);

    /** 点「启动浏览器」时先问这一句：返回「正在启动…」那一行 = 这次起；null = 上一次还在跑，这次不起 */
    static String launchStartText(int port) {
        return LAUNCHING.compareAndSet(false, true) ? "正在启动 Chrome（端口 " + port + "）…" : null;
    }

    /** 启动线程结束（成没成都算）之后放开 */
    static void launchFinished() { LAUNCHING.set(false); }

    /** 上一次还在跑、这次没起时显示的那一句 */
    static String launchBusyText(int port) { return "Chrome 正在启动（端口 " + port + "），请稍等；启动完这里会换成结果"; }

    /** 「启动浏览器」用的那个启动器：有界面、按弹窗里填的端口和用户数据目录（目录空着用默认的），最多等 30 秒 */
    static ChromeLauncher launcherFor(String path, int port, String userDataDir) {
        return new ChromeLauncher(path == null ? "" : path.trim(), port,
                Paths.get(userDataDir == null || userDataDir.trim().isEmpty() ? "./.minion/browser-profile" : userDataDir.trim()), false, 30000);
    }

    /** 点了「启动浏览器」之后显示的那一句：启动了 / 端口上本来就有 */
    static String launchResultText(boolean started, int port, String version) {
        if (!started) return "端口 " + port + " 上已经有 Chrome 在运行，没有再启动；要登录就在那个窗口里登录";
        return "已启动带调试端口的 Chrome（端口 " + port + (version == null ? "" : "，版本 " + version) + "）。请在那个 Chrome 里登录一次内网 SSO/UKey，"
                + "登录态会留在上面的用户数据目录里，之后点「测试连接」或直接保存；minion 不会替你登录";
    }

    private static void showError(Label error, String message) {
        error.setText(message);
        error.setVisible(true);   // 占位常驻，不切 managed——避免推挤下方行与确认按钮
    }

    private static void hideError(Label error) {
        error.setText("");
        error.setVisible(false);
    }
}
