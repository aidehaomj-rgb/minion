package com.minion.gui;

import com.minion.core.agent.RetryProgress;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Label;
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
            indicator.suspend();   // 确认卡弹出期间
            indicator.setActivity("thinking");
            indicator.resume();
            assertEquals("恢复显示后文案仍是最新活动", "思考中…", text(indicator));
            indicator.setRunning(false);
            assertFalse(indicator.isVisible());
        });
    }
}
