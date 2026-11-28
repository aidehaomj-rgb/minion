package com.minion.gui.dialog;

import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 设置 → 模型 的表单（JFXPanel 里跑真实表单，不显示窗口）：2026-11-28 起只留一行「自动压缩点 (token)」。 */
public class SettingsDialogModelFormFxTest {
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(20, TimeUnit.SECONDS); }

    private static Dialog<ModelConfig> form(ModelConfig mc) throws Exception {
        return fx(() -> {
            java.lang.reflect.Method method = SettingsDialog.class.getDeclaredMethod("modelForm", ModelConfig.class);
            method.setAccessible(true);
            @SuppressWarnings("unchecked") Dialog<ModelConfig> dialog = (Dialog<ModelConfig>) method.invoke(null, mc);
            dialog.getDialogPane().applyCss();
            return dialog;
        });
    }

    private static TextField trigger(Dialog<?> dialog) { return (TextField) dialog.getDialogPane().lookup("#model-stable-context"); }
    private static TextField window(Dialog<?> dialog) { return (TextField) dialog.getDialogPane().lookup("#model-context-window"); }
    private static Label preview(Dialog<?> dialog) { return (Label) dialog.getDialogPane().lookup("#model-compression-preview"); }

    @Test public void thePercentFieldIsGoneAndABlankTriggerMeansTheDefault150k() throws Exception {
        Dialog<ModelConfig> dialog = form(ModelManager.createDeepseek());
        assertNull("百分比输入框已撤掉", dialog.getDialogPane().lookup("#model-compression-percent"));
        assertEquals("留空 = 默认 150000", "", trigger(dialog).getText());
        assertTrue(preview(dialog).getText(), preview(dialog).getText().contains("150,000") && preview(dialog).getText().contains("留空"));
        assertFalse(preview(dialog).getText(), preview(dialog).getText().contains("超过"));
        ModelConfig saved = dialog.getResultConverter().call(ButtonType.OK);
        assertEquals(0, saved.stableContextTokens);
        assertEquals("没动比例：仍是该模型存的值", 0.8, saved.compressThreshold, 0.0001);
    }

    @Test public void anExplicitTriggerIsPreviewedAndSavedAsIs() throws Exception {
        Dialog<ModelConfig> dialog = form(ModelManager.createQwen());   // 窗口 131072
        assertEquals("留空时受 80% 比例线限制", "104,857", onlyNumber(preview(dialog).getText()));
        fx(() -> { trigger(dialog).setText("120000"); return null; });
        assertTrue(preview(dialog).getText(), preview(dialog).getText().contains("120,000") && !preview(dialog).getText().contains("超过"));
        fx(() -> { trigger(dialog).setText("128000"); return null; });
        assertTrue("超过 窗口 − 输出余量 时说明按多少生效: " + preview(dialog).getText(),
                preview(dialog).getText().contains("122,880") && preview(dialog).getText().contains("你填的 128000"));
        fx(() -> { trigger(dialog).setText("120000"); return null; });
        ModelConfig saved = dialog.getResultConverter().call(ButtonType.OK);
        assertEquals(120000, saved.stableContextTokens);
        assertEquals(131072, saved.maxContextTokens);
    }

    @Test public void anExistingExplicitTriggerIsShownAgainWhenEditing() throws Exception {
        ModelConfig mc = ModelManager.createDeepseek();
        mc.stableContextTokens = 80000;
        Dialog<ModelConfig> dialog = form(mc);
        assertEquals("80000", trigger(dialog).getText());
        assertTrue(preview(dialog).getText(), preview(dialog).getText().contains("80,000"));
    }

    /** 模型里存的不是 80%：修改别的字段时这个比例要原样保留，预览里的百分比也不能带一串小数尾巴 */
    @Test public void aStoredRatioOtherThanEightyPercentIsPreservedExactly() throws Exception {
        ModelConfig mc = ModelManager.createQwen();
        mc.compressThreshold = 0.56;
        Dialog<ModelConfig> dialog = form(mc);
        assertTrue("0.56 × 100 直接拼字符串会得到 56.00000000000001: " + preview(dialog).getText(),
                preview(dialog).getText().contains("窗口 × 56%"));
        fx(() -> { trigger(dialog).setText("110000"); return null; });
        ModelConfig saved = dialog.getResultConverter().call(ButtonType.OK);
        assertEquals(0.56, saved.compressThreshold, 0.0);
        assertEquals(110000, saved.stableContextTokens);
        for (int percent : new int[]{7, 14, 28, 29, 55, 56, 57, 58, 89, 95})
            assertEquals(percent + "%", percent + "", SettingsDialog.percentText(percent / 100.0));
        assertEquals("89.5", SettingsDialog.percentText(0.895));
        assertEquals("100", SettingsDialog.percentText(1.0));
    }

    @Test public void anInvalidTriggerKeepsTheDialogFromSaving() throws Exception {
        Dialog<ModelConfig> dialog = form(null);
        fx(() -> { trigger(dialog).setText("abc"); return null; });
        assertTrue(preview(dialog).getText(), preview(dialog).getText().contains("整数"));
        fx(() -> { ((Button) dialog.getDialogPane().lookupButton(ButtonType.OK)).fire(); return null; });
        assertNull("非法输入不能保存", dialog.getResult());
        fx(() -> { trigger(dialog).setText("8191"); return null; });
        assertTrue(preview(dialog).getText(), preview(dialog).getText().contains("8192"));
        fx(() -> { trigger(dialog).setText(""); window(dialog).setText("131072"); return null; });
        assertFalse(preview(dialog).getText(), preview(dialog).getText().contains("整数"));
    }

    /** 预览里“将在约 N token”中的 N（带千分位逗号） */
    private static String onlyNumber(String text) {
        int at = text.indexOf("将在约 ");
        assertTrue(text, at >= 0);
        int end = text.indexOf(" token", at);
        return text.substring(at + "将在约 ".length(), end);
    }
}
