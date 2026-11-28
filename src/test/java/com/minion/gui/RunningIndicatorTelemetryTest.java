package com.minion.gui;

import com.minion.core.agent.RetryProgress;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.geometry.Bounds;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 运行状态条的遥测升级（路线图 T03）：相位来自真实信号；秒表接着这一轮已有的时间走；
 * 吐字速率由正文增量估算；既有的外部作业、压缩与重试态优先级不变。
 */
public class RunningIndicatorTelemetryTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static String text(RunningIndicator indicator) { return indicator.textLabel().getText(); }

    @Test public void realSignalsDriveTheTextInPriorityOrder() throws Exception {
        RunningIndicator indicator = new RunningIndicator();
        fx(() -> {
            indicator.setRunning(true);
            assertTrue("没有任何信号时是原来的轮换文案", text(indicator).endsWith("..."));

            indicator.setActivity("tool:Bash");
            assertEquals("执行命令中…", text(indicator));
            indicator.setActivity("children:3");
            assertEquals("并行调度 3 个子Agent…", text(indicator));
            indicator.setPhase("verifying");
            assertEquals("内核相位优先于回合活动", HudState.VERIFYING, text(indicator));
            indicator.setPhase(null);
            assertEquals("并行调度 3 个子Agent…", text(indicator));

            indicator.setCompressing(true);
            assertEquals(HudState.COMPRESSING, text(indicator));
            indicator.setCompressing(false);
            assertEquals("并行调度 3 个子Agent…", text(indicator));

            indicator.setExternalWait(true);
            assertEquals(RunningIndicator.EXTERNAL_WAIT_TEXT, text(indicator));
            indicator.setExternalWait(false);
            assertEquals("并行调度 3 个子Agent…", text(indicator));

            indicator.setRetryProgress(RetryProgress.of(2, 429, ""));
            assertTrue("重试态最高优先，沿用既有文案", text(indicator).contains("重试第2次"));
            indicator.setRetryProgress(RetryProgress.of(0, 0, ""));
            assertEquals("并行调度 3 个子Agent…", text(indicator));

            indicator.setRunning(false);
            indicator.setActivity("thinking");
            assertEquals("停止后不再改文案", "并行调度 3 个子Agent…", text(indicator));
        });
    }

    @Test public void theStopwatchContinuesATurnThatWasAlreadyRunningAndResetsWhenIdle() throws Exception {
        RunningIndicator indicator = new RunningIndicator();
        fx(() -> {
            long since = System.currentTimeMillis() - 95_000;
            indicator.setRunning(true, since);
            assertEquals("切到一个已经跑了 1 分 35 秒的会话", "01:35", indicator.clockLabel().getText());
            indicator.tick();
            assertEquals("01:35", indicator.clockLabel().getText());
            indicator.setRunning(false);
            assertEquals("00:00", indicator.clockLabel().getText());
            assertEquals("", indicator.rateLabel().getText());
        });
    }

    @Test public void outputSpeedIsEstimatedFromContentDeltasAndFadesWhenOutputStops() throws Exception {
        RunningIndicator indicator = new RunningIndicator();
        fx(() -> {
            indicator.setRunning(true);
            StringBuilder chunk = new StringBuilder();
            for (int i = 0; i < 40; i++) chunk.append("这是一段模型输出的正文。");
            for (int i = 0; i < 5; i++) indicator.onOutputDelta(chunk.toString());   // 模型回调线程之外直接调用同样安全
            indicator.tick();
            assertTrue("有输出就该有速率: " + indicator.rateLabel().getText(),
                    indicator.rateLabel().getText().startsWith("≈ ") && indicator.rateLabel().getText().endsWith(" tok/s"));
            assertTrue(indicator.rateLabel().isVisible());
        });
        Thread.sleep(HudState.RATE_WINDOW_MS + 400);   // 窗口滑过，输出早已停止
        fx(() -> {
            indicator.tick();
            assertEquals("停止输出后速率读数消失", "", indicator.rateLabel().getText());
            assertFalse(indicator.rateLabel().isVisible());
            indicator.setRunning(false);
        });
    }

    @Test public void hiddenIndicatorStopsItsTimers() throws Exception {
        RunningIndicator indicator = new RunningIndicator();
        fx(() -> {
            indicator.setRunning(true);
            assertTrue("运行中至少秒表在走", indicator.animating());
            indicator.suspend();   // 确认卡弹出期间
            assertFalse("隐藏后不能留着动画（动画强引用节点，不停会泄漏）", indicator.animating());
            indicator.setActivity("thinking");
            indicator.resume();
            assertEquals("恢复显示后文案仍是最新活动", "思考中…", text(indicator));
            assertTrue(indicator.animating());
            indicator.setRunning(false);
            assertFalse(indicator.isVisible());
            assertFalse(indicator.animating());
        });
    }

    /** 用户实测（2026-11-28）：进度线整体右移 48px，盖到秒表上方并伸出右缘，而且紧贴文字顶边 */
    @Test public void theProgressLineSpansTheRowFromItsLeftEdgeWithoutCoveringTheText() throws Exception {
        RunningIndicator indicator = new RunningIndicator();
        fx(() -> {
            StackPane host = new StackPane(indicator);
            Scene scene = new Scene(host, 600, 80);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            indicator.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);   // 与主窗口的挂载方式一致
            indicator.setRunning(true);
            indicator.setActivity("tool:Bash");
            host.applyCss();
            host.layout();
            Node line = indicator.getChildren().get(4);
            Bounds bar = line.getBoundsInParent();
            assertEquals("线从组件左缘开始（relocate(0,0) 会按布局边界换算：流光停在 -48 时线被推到 +48）",
                    0, bar.getMinX(), 0.01);
            assertEquals("线横贯整个宽度，不伸出右缘", indicator.getWidth(), bar.getMaxX(), 0.01);
            for (Node label : new Node[]{indicator.textLabel(), indicator.clockLabel()}) {
                assertTrue("线在文字上方且留有间隙: 线底 " + bar.getMaxY() + "，文字顶 " + label.getBoundsInParent().getMinY(),
                        bar.getMaxY() < label.getBoundsInParent().getMinY());
            }
            indicator.moveGlow();
            indicator.tick();
            assertEquals("流光移动、秒表走字之后线仍在原处", 0, line.getBoundsInParent().getMinX(), 0.01);
            indicator.setRunning(false);
        });
    }
}
