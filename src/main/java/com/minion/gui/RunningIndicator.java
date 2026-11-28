package com.minion.gui;

import com.minion.core.agent.RetryProgress;
import com.minion.gui.icon.IconFactory;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.scene.control.Label;

import javafx.scene.layout.HBox;

import javafx.scene.Group;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.SVGPath;
import javafx.util.Duration;

import java.util.Random;

/**
 * 运行状态指示器：输入框上方显示（齿轮旋转 + 文案轮换）。
 * 齿轮 2s/圈旋转；文案每 10s 随机轮换（正在加载中.../可随时补充信息...）；
 * 上下文压缩中固定显示「上下文压缩中...」（不参与轮换，压缩结束恢复）。
 * 动画规约同 StatusDot：隐藏前必须停全部 Timeline，防动画引用节点泄漏。
 * 挂载方式：由 InputView.setStatusNode 放入独立状态行（本组件不管理布局）。
 */
public class RunningIndicator extends HBox {
    private boolean externalWait;
    static final String EXTERNAL_WAIT_TEXT="等待外部作业完成...";
    public void setExternalWait(boolean waiting) {
        externalWait=waiting;
        if(!running)return;
        if(waiting){text.setText(EXTERNAL_WAIT_TEXT);if(rotateText!=null)rotateText.stop();}
        else{refreshText();startRotateText();}
    }

    /** 轮换文案池（随机选择，允许连续相同） */
    static final String[] ROTATING_TEXTS = {"正在加载中...", "可随时补充信息..."};
    /** 压缩固定文案（只在压缩时显示，不参与轮换） */
    static final String COMPRESSING_TEXT = "上下文压缩中...";
    /** 错误体在指示器内的最大显示长度（500/502 展示服务返回的报错，防单行爆宽） */
    static final int BODY_MAX_CHARS = 200;
    /** 齿轮旋转周期（2s/圈） */
    static final double SPIN_MS = 2000;
    /** 文案轮换间隔（10s） */
    static final double ROTATE_INTERVAL_MS = 10000;

    private final SVGPath gear = IconFactory.gear(); // Material 齿轮（IconFactory 集中管理，缩放 0.7 显示）
    private final Label text = new Label();
    private final Random rnd = new Random();
    private Timeline spin;       // 齿轮旋转动画
    private Timeline rotateText; // 10s 文案轮换动画
    private boolean running;
    private boolean compressing;
    private String retryBase;          // 进入重试态时冻结的基础文案；null = 非重试态
    private RetryProgress retryProgress; // 最近一次进度（挂起/恢复时重绘重试文案用）

    // ===== 遥测（路线图 T03）：真实相位、秒表、吐字速率、顶部进度线 =====
    /** 当前轮换文案（没有任何真实相位信号时才显示） */
    private String rotatingText = ROTATING_TEXTS[0];
    /** 内核相位：verifying / children / null */
    private volatile String phase;
    /** 回合活动：thinking / output / tool:<工具名> / children:<n> / idle / null */
    private volatile String activity;
    private final Label clock = new Label();
    private final Label rate = new Label();
    private long startedAt;
    /** 速率采样 {时间毫秒, token}；onOutputDelta 在模型回调线程上调用，tick 在 FX 线程 */
    private final Object rateLock = new Object();
    private final java.util.ArrayDeque<long[]> samples = new java.util.ArrayDeque<long[]>();
    private Timeline hud;   // 每秒：秒表、速率
    private Timeline glow;  // 每 40 毫秒：流光位置（软件渲染管线下不起，见 Motion）
    /** 顶部 2px 进度线：不参与布局，盖在本组件顶上；组件的上内边距给线让出位置，不压文字
     *  （流光在软件渲染管线下按 Motion 规约降级为静态线） */
    private final Group line = new Group();
    private final Rectangle lineBase = new Rectangle();
    private final Rectangle lineGlow = new Rectangle(GLOW_WIDTH, LINE_HEIGHT);
    private static final double LINE_HEIGHT = 2;
    private static final double GLOW_WIDTH = 48;
    private static final double GLOW_PERIOD_MS = 1800;
    /** 流光的刷新间隔：只改一个平移量，开销可以忽略 */
    private static final double GLOW_FRAME_MS = 40;

    public RunningIndicator() {
        getStyleClass().add("running-indicator");
        gear.setScaleX(0.7);
        gear.setScaleY(0.7);
        text.getStyleClass().add("running-indicator-text");
        clock.getStyleClass().add("running-indicator-meter");
        rate.getStyleClass().add("running-indicator-meter");
        clock.setText(HudState.stopwatch(0));
        getChildren().addAll(gear, text, clock, rate);
        buildLine();
        setVisible(false); // 初始隐藏（空闲）；位置由挂载方 StackPane 对齐决定
        // 可见性自洽：手动隐藏（弹窗遮挡等）时停动画防泄漏；恢复可见且运行中时重启动画
        visibleProperty().addListener((obs, ov, nv) -> {
            if (!nv) {
                stopAnimations();
            } else if (running) {
                refreshText();
                startAnimations();
            }
        });
    }

    private void buildLine() {
        // 用图形而不是布局容器：这条线不参与布局，宽度变化时直接改矩形宽度，不依赖布局过程
        lineBase.setWidth(getWidth());
        lineBase.setHeight(LINE_HEIGHT);
        lineBase.getStyleClass().add("running-indicator-line-base");
        lineGlow.getStyleClass().add("running-indicator-line-glow");
        lineGlow.setTranslateX(-GLOW_WIDTH);
        Rectangle clip = new Rectangle(0, LINE_HEIGHT);
        clip.widthProperty().bind(lineBase.widthProperty());
        line.setClip(clip);
        line.getChildren().addAll(lineBase, lineGlow);
        // 不参与布局：手动盖在本组件顶上、横贯整个宽度。
        // 不能用 relocate(0,0)：它按“布局边界的最小点落在 (0,0)”换算，而流光停在 -48 时这个 Group 的
        // 布局边界从 -48 开始，relocate 反而把整条线推到 +48（盖到秒表上方并伸出右缘）。直接写 layoutX/Y。
        line.setManaged(false);
        line.setLayoutX(0);
        line.setLayoutY(0);
        widthProperty().addListener((obs, ov, nv) -> lineBase.setWidth(nv.doubleValue()));
        getChildren().add(line);
    }

    /** 当前该显示的相位：重试态 → 重试文案；否则优先真实信号，没有信号才回到轮换文案 */
    private void refreshText() {
        if (!running) return;
        if (retryBase != null) {
            text.setText(retryText(retryProgress, retryBase));
        } else {
            String real = HudState.text(externalWait, compressing, phase, activity);
            text.setText(real != null ? real : displayText(compressing, rotatingText));
        }
    }

    /** 回合活动变化（来自会话控制器，FX 线程）：thinking / output / tool:<工具名> / children:<n> / idle */
    public void setActivity(String activity) {
        this.activity = activity;
        refreshText();
    }

    /** 内核相位（FX 线程）：verifying=完成度门禁核验，children=等待后台子Agent返回；null=结束 */
    public void setPhase(String phase) {
        this.phase = phase;
        refreshText();
    }

    /** 模型输出了一段正文（模型回调线程上调用，可能很密）：只累加采样，不碰界面 */
    public void onOutputDelta(String delta) {
        if (delta == null || delta.isEmpty()) return;
        int tokens = com.minion.core.context.TokenCounter.estimate(delta);
        if (tokens <= 0) return;
        long now = System.currentTimeMillis();
        synchronized (rateLock) {
            samples.addLast(new long[] {now, tokens});
            while (!samples.isEmpty() && now - samples.peekFirst()[0] > HudState.RATE_WINDOW_MS) samples.pollFirst();
        }
    }

    /** 每秒一次；包内可见供测试直接调用 */
    void tick() {
        clock.setText(HudState.stopwatch(System.currentTimeMillis() - startedAt));
        long now = System.currentTimeMillis(), tokens = 0;
        synchronized (rateLock) {
            while (!samples.isEmpty() && now - samples.peekFirst()[0] > HudState.RATE_WINDOW_MS) samples.pollFirst();
            for (long[] sample : samples) tokens += sample[1];
        }
        rate.setText(HudState.rate(tokens, HudState.RATE_WINDOW_MS));
        rate.setVisible(!rate.getText().isEmpty());
    }

    /** 流光位置按真实时间算，约每 40 毫秒一帧（放在每秒一次的 tick 里会一格一格地跳） */
    void moveGlow() {
        if (Motion.reduced()) return;
        double width = Math.max(GLOW_WIDTH, getWidth());
        double progress = (System.currentTimeMillis() % (long) GLOW_PERIOD_MS) / GLOW_PERIOD_MS;
        lineGlow.setTranslateX(-GLOW_WIDTH + progress * (width + GLOW_WIDTH));
    }

    /** 供测试：是否还有动画在跑（隐藏后必须为 false——动画强引用节点，不停会泄漏） */
    boolean animating() {
        return running(spin) || running(rotateText) || running(hud) || running(glow);
    }

    private static boolean running(Timeline timeline) {
        return timeline != null && timeline.getStatus() == Animation.Status.RUNNING;
    }

    Label textLabel() { return text; }

    Label clockLabel() { return clock; }

    Label rateLabel() { return rate; }

    /** 从轮换池随机取一个文案（纯静态可单测；允许连续相同，符合"随机"语义） */
    static String pickText(Random rnd) {
        return ROTATING_TEXTS[rnd.nextInt(ROTATING_TEXTS.length)];
    }

    /** 文案优先级：压缩中固定压缩文案，否则当前轮换文案（纯静态可单测） */
    static String displayText(boolean compressing, String current) {
        return compressing ? COMPRESSING_TEXT : current;
    }

    /** 重试文案：冻结基础文案 + 错误标签/次数/错误详情后缀
     *  （如"正在加载中...(429限流，重试第3次)"、"...(网络超时，重试第3次：60 秒内未收到模型输出)"） */
    static String retryText(RetryProgress p, String base) {
        return base + "(" + labelOf(p) + "，重试第" + p.attempt + "次" + bodyPart(p) + ")";
    }

    /** 错误标签：网络类直接用 RetryProgress.label（无 HTTP 码）；HTTP 类按状态码查表 */
    static String labelOf(RetryProgress p) {
        return p.label != null ? p.label : codeLabel(p.httpCode);
    }

    /** 错误码标签：429 限流 / 500 服务报错 / 502 网关报错；未知码防御性显示 HTTP xxx */
    static String codeLabel(int httpCode) {
        if (httpCode == 429) return "429限流";
        if (httpCode == 500) return "500服务报错";
        if (httpCode == 502) return "502网关报错";
        return "HTTP " + httpCode;
    }

    /** 错误详情后缀：HTTP 类直拼服务响应体（json，可诊断）；网络类剥掉与标签重复的
     *  自带前缀后用"："分隔。均截断 BODY_MAX_CHARS */
    static String bodyPart(RetryProgress p) {
        if (p.body == null || p.body.isEmpty()) return "";
        if (p.label == null) {
            return p.body.length() > BODY_MAX_CHARS ? p.body.substring(0, BODY_MAX_CHARS) : p.body;
        }
        String detail = stripNetworkPrefix(p.body);
        detail = detail.length() > BODY_MAX_CHARS ? detail.substring(0, BODY_MAX_CHARS) : detail;
        return "：" + detail;
    }

    /** 网络类异常消息自带"网络错误: "/"请求超时: "前缀，与标签重复，展示时剥除 */
    static String stripNetworkPrefix(String s) {
        if (s.startsWith("网络错误: ")) return s.substring("网络错误: ".length());
        if (s.startsWith("请求超时: ")) return s.substring("请求超时: ".length());
        if (s.startsWith("请求超时：")) return s.substring("请求超时：".length());
        return s;
    }

    /** 运行状态：false → 整体隐藏 + 停止全部动画（防泄漏）+ 复位压缩态；true → 显示 + 启动动画（收敛到可见性监听） */
    public void setRunning(boolean running) {
        setRunning(running, running ? System.currentTimeMillis() : 0);
    }

    /** 同上，并指定本轮从何时开始：切换到一个已经在跑的会话时，秒表不能从 00:00 重新走 */
    public void setRunning(boolean running, long sinceMillis) {
        boolean wasRunning = this.running;
        this.running = running;
        if (!running) {
            externalWait = false;
            compressing = false;
            retryBase = null;
            retryProgress = null;
            phase = null;
            activity = null;
            stopAnimations();
            synchronized (rateLock) { samples.clear(); }
            rate.setText("");
            clock.setText(HudState.stopwatch(0));
            setVisible(false);
            return;
        }
        startedAt = sinceMillis > 0 ? sinceMillis : System.currentTimeMillis();
        phase = null;   // 相位只在变化时通知：换了一个会话就不能沿用上一个会话的相位
        setVisible(true); // 触发 visibleProperty 监听：显示文案 + 启动动画
        if (wasRunning && isVisible()) {   // 本来就在显示（切换会话）：监听不会触发，手动刷新
            refreshText();
            startAnimations();
        }
    }

    /** 弹窗遮挡期间挂起：仅隐藏（visible 监听自动停动画），保留 running/compressing 状态 */
    public void suspend() {
        setVisible(false);
    }

    /** 弹窗关闭后恢复：会话仍运行则重新显示（visible 监听重启动画）；否则保持隐藏（防弹窗期间会话已结束） */
    public void resume() {
        setVisible(running);
    }

    /** 压缩状态：true → 固定压缩文案并暂停轮换；false → 恢复轮换（仅运行态生效） */
    public void setCompressing(boolean compressing) {
        if (retryBase != null) return; // 重试态：忽略压缩切换（压缩发生在请求前，理论不可达）
        this.compressing = compressing;
        if (!running) return;
        refreshText();
        if (compressing) {
            if (rotateText != null) rotateText.stop();
        } else {
            startRotateText();
        }
    }

    /** 瞬时错误重试进度：attempt ≥ 1 → 首次进入随机取一条基础文案并冻结（停轮换），
     *  之后每次更新后缀（错误标签/详情随最近一次失败更新）；attempt == 0 → 恢复压缩/轮换文案（仅运行态生效） */
    public void setRetryProgress(RetryProgress p) {
        if (!running) return;
        retryProgress = p;
        if (p.attempt >= 1) {
            if (retryBase == null) {
                retryBase = pickText(rnd); // 首次进入：随机取一条基础文案并冻结
                if (rotateText != null) rotateText.stop();
            }
            refreshText();
        } else {
            retryBase = null;
            refreshText();
            startRotateText();
        }
    }

    private void startAnimations() {
        if (spin == null || spin.getStatus() != Animation.Status.RUNNING) {
            // 软件渲染下不转齿轮：60fps 旋转 SVG 每帧都要重新光栅化（2x 渲染倍率实测掉到约 45fps），
            // 运行态由文案 + 绿色状态点表达（见 Motion）
            if (!Motion.reduced()) {
                spin = new Timeline(
                        new KeyFrame(Duration.ZERO, new KeyValue(gear.rotateProperty(), 0)),
                        new KeyFrame(Duration.millis(SPIN_MS), new KeyValue(gear.rotateProperty(), 360)));
                spin.setCycleCount(Animation.INDEFINITE);
                spin.play();
            }
        }
        startRotateText();
        // 遥测：每秒走一次秒表与速率（只改属性，软件渲染下开销很小）；流光另起一条 40 毫秒的时间线
        if (hud == null) {
            hud = new Timeline(new KeyFrame(Duration.seconds(1), e -> tick()));
            hud.setCycleCount(Animation.INDEFINITE);
            hud.play();
            tick();
        }
        if (!Motion.reduced() && glow == null) {
            glow = new Timeline(new KeyFrame(Duration.millis(GLOW_FRAME_MS), e -> moveGlow()));
            glow.setCycleCount(Animation.INDEFINITE);
            glow.play();
        }
    }

    private void startRotateText() {
        if(externalWait)return;
        if (compressing || rotateText != null && rotateText.getStatus() == Animation.Status.RUNNING) return;
        rotateText = new Timeline(new KeyFrame(Duration.millis(ROTATE_INTERVAL_MS),
                e -> { rotatingText = pickText(rnd); refreshText(); }));
        rotateText.setCycleCount(Animation.INDEFINITE);
        rotateText.play();
    }

    /** 停止全部动画并置空引用（组件隐藏前必须调用；动画强引用节点防泄漏） */
    private void stopAnimations() {
        if (spin != null) { spin.stop(); spin = null; }
        if (rotateText != null) { rotateText.stop(); rotateText = null; }
        if (hud != null) { hud.stop(); hud = null; }
        if (glow != null) { glow.stop(); glow = null; }
        lineGlow.setTranslateX(-GLOW_WIDTH);
    }
}
