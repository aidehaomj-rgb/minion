package com.minion.gui.input;

import com.minion.core.agent.IntentGuardNotice;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 路线图 T16 / 第三批 D5：意图守卫的建议条——文案、按钮、只在有建议时占位；以及它在输入舱里的位置。 */
public class PlanSuggestBarTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static IntentGuardNotice notice(boolean ambiguous, boolean complex, String... missing) {
        return new IntentGuardNotice("s1", "t1", "帮我优化一下登录流程", ambiguous, complex,
                Arrays.asList(missing), Collections.<String>emptyList(), "对象不明");
    }

    @Test public void messageDistinguishesAmbiguityFromBreadth() {
        assertTrue(PlanSuggestBar.message(notice(true, false, "目标模块", "验收标准")).contains("有会导致返工的歧义"));
        assertTrue(PlanSuggestBar.message(notice(true, false, "目标模块", "验收标准")).contains("可能缺失：目标模块、验收标准。"));
        assertTrue(PlanSuggestBar.message(notice(false, true)).contains("跨多个文件或多个阶段"));
        assertFalse(PlanSuggestBar.message(notice(false, true)).contains("可能缺失"));
        assertTrue(PlanSuggestBar.message(notice(true, true)).contains("有歧义，且可能跨多个文件或多个阶段"));
    }

    @Test public void staysOutOfTheLayoutUntilASuggestionArrives() throws Exception {
        PlanSuggestBar bar = new PlanSuggestBar(notice -> { });
        fx(() -> {
            assertFalse(bar.isVisible()); assertFalse(bar.isManaged());
            bar.show(notice(true, false, "目标模块"));
            assertTrue(bar.isVisible()); assertTrue(bar.isManaged());
            assertEquals(3, bar.getChildren().size());
            assertTrue(((Label) bar.getChildren().get(0)).getText().startsWith("建议先规划："));
            assertEquals("停止并进入计划模式", ((Button) bar.getChildren().get(1)).getText());
            assertEquals("继续执行", ((Button) bar.getChildren().get(2)).getText());
            bar.hide();
            assertFalse(bar.isVisible()); assertFalse(bar.isManaged());
            assertNull(bar.notice());
        });
    }

    @Test public void buttonsHandTheDecisionToTheHostAndThenCollapse() throws Exception {
        final AtomicReference<IntentGuardNotice> restarted = new AtomicReference<IntentGuardNotice>();
        PlanSuggestBar bar = new PlanSuggestBar(restarted::set);
        fx(() -> {
            bar.show(notice(false, true));
            ((Button) bar.getChildren().get(1)).fire();
            assertTrue(restarted.get() != null && restarted.get().complex);
            assertFalse(bar.isVisible());
            bar.show(notice(true, false));
            ((Button) bar.getChildren().get(2)).fire();           // “继续执行”只是收起
            assertFalse(bar.isVisible());
            assertTrue(restarted.get().complex);
            ((Button) bar.getChildren().get(1)).fire();           // 条已收起：再点不应带着空建议去重启
            assertTrue(restarted.get().complex);
        });
    }

    @Test public void theBarSitsAtTheTopOfTheComposerFrame() throws Exception {
        // 与真实输入舱同构：InputView 在构造里把建议条放在 frame 的第 0 行（待引导行之上、输入框之上）；
        // 后面可以再插别的行（如 T22 的 IDE 选区提示），但建议条必须排在最前
        String source = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/main/java/com/minion/gui/input/InputView.java")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(source, source.contains("frame.getChildren().addAll(planSuggestBar, ")
                && source.contains("pendingGuideRow, composer, bottomRow);"));
    }
}
