package com.minion.gui.dialog;

import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 设置 → 模型 的 provider 下拉（2.4.44 M4）：通用提供方 openai-compatible 可选；
 *  编辑旧配置时下拉里没有的提供方原值保留，保存不把它悄悄换成 deepseek。JFXPanel 里跑真实表单，不显示窗口。 */
public class SettingsDialogProviderFxTest {
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(20, TimeUnit.SECONDS); }

    private static ModelConfig stored(String provider) {
        ModelConfig mc = ModelManager.createDeepseek();
        mc.provider = provider;
        return mc;
    }

    /** 单独构建表单，不显示窗口（与 SettingsDialogModelFormFxTest 同一个入口） */
    private static Dialog<ModelConfig> form(ModelConfig mc) throws Exception {
        return fx(() -> {
            java.lang.reflect.Method method = SettingsDialog.class.getDeclaredMethod("modelForm", ModelConfig.class);
            method.setAccessible(true);
            @SuppressWarnings("unchecked") Dialog<ModelConfig> dialog = (Dialog<ModelConfig>) method.invoke(null, mc);
            dialog.getDialogPane().applyCss();
            return dialog;
        });
    }

    private static GridPane grid(Dialog<?> dialog) { return (GridPane) dialog.getDialogPane().getContent(); }

    private static Node cell(Dialog<?> dialog, int row, Class<?> type) {
        for (Node n : grid(dialog).getChildren())
            if (type.isInstance(n) && Integer.valueOf(row).equals(GridPane.getRowIndex(n))) return n;
        throw new AssertionError("表单第 " + row + " 行找不到 " + type.getSimpleName());
    }

    @SuppressWarnings("unchecked")
    private static ComboBox<String> providerBox(Dialog<?> dialog) { return (ComboBox<String>) cell(dialog, 4, ComboBox.class); }

    private static TextField urlField(Dialog<?> dialog) { return (TextField) ((VBox) cell(dialog, 1, VBox.class)).getChildren().get(0); }

    private static Label urlHint(Dialog<?> dialog) { return (Label) ((VBox) cell(dialog, 1, VBox.class)).getChildren().get(1); }

    private static ModelConfig save(Dialog<ModelConfig> dialog) { return dialog.getResultConverter().call(ButtonType.OK); }

    @Test public void theDropdownOffersTheGenericProviderAndNewModelsDefaultToDeepseek() throws Exception {
        Dialog<ModelConfig> dialog = form(null);
        assertEquals(Arrays.asList("qwen", "deepseek", "sfm-agent", "openai-compatible"),
                providerBox(dialog).getItems());
        assertEquals("deepseek", providerBox(dialog).getValue());
        assertEquals("deepseek", save(dialog).provider);
    }

    @Test public void anUnknownProviderIsKeptInTheDropdownAndSavedAsIs() throws Exception {
        Dialog<ModelConfig> dialog = form(stored("volcengine-ark"));
        assertEquals("下拉里没有的提供方：选中并保留原值", "volcengine-ark", providerBox(dialog).getValue());
        assertTrue(providerBox(dialog).getItems().contains("volcengine-ark"));
        ModelConfig saved = save(dialog);
        assertEquals("volcengine-ark", saved.provider);
        assertEquals("别的字段照旧原样带过去", ModelManager.createDeepseek().url, saved.url);
    }

    @Test public void editingAnotherFieldDoesNotLoseTheProvider() throws Exception {
        final Dialog<ModelConfig> dialog = form(stored("volcengine-ark"));
        fx(() -> { urlField(dialog).setText("https://ark.cn-beijing.volces.com/api/v3"); return null; });
        ModelConfig saved = save(dialog);
        assertEquals("只改了 URL，提供方不能被换成 deepseek", "volcengine-ark", saved.provider);
        assertEquals("https://ark.cn-beijing.volces.com/api/v3", saved.url);
    }

    @Test public void theGenericProviderIsSelectedAndSavedWhenEditing() throws Exception {
        Dialog<ModelConfig> dialog = form(stored("openai-compatible"));
        assertEquals("openai-compatible", providerBox(dialog).getValue());
        assertEquals("openai-compatible", save(dialog).provider);
    }

    /** 大小写不同的写法回填成下拉里的那一项 */
    @Test public void caseVariantsResolveToTheListedOption() throws Exception {
        String[][] pairs = {{"Qwen", "qwen"}, {"SFM-AGENT", "sfm-agent"}, {"OpenAI-Compatible", "openai-compatible"}};
        for (String[] pair : pairs) {
            Dialog<ModelConfig> dialog = form(stored(pair[0]));
            assertEquals(pair[0], pair[1], providerBox(dialog).getValue());
            assertEquals(pair[0], pair[1], save(dialog).provider);
        }
    }

    /** 只有提供方是空的才取默认值 deepseek */
    @Test public void aBlankProviderFallsBackToDeepseek() throws Exception {
        for (String blank : new String[]{null, "", "   "}) {
            Dialog<ModelConfig> dialog = form(stored(blank));
            assertEquals("提供方「" + blank + "」", "deepseek", providerBox(dialog).getValue());
            assertEquals("deepseek", save(dialog).provider);
        }
    }

    @Test public void theUrlHintExplainsTheGenericProviderAndEndpointIds() throws Exception {
        Label hint = urlHint(form(null));
        assertTrue(hint.getText(), hint.getText().contains("会自动补全"));
        assertTrue(hint.getText(), hint.getText().contains("openai-compatible"));
        assertTrue(hint.getText(), hint.getText().contains("火山方舟"));
        assertTrue("模型名可以填接入点 ID: " + hint.getText(), hint.getText().contains("ep-"));
        assertTrue("提示变长了要能换行，不能把设置窗口撑宽", hint.isWrapText());
        assertTrue("换行宽度有上限: " + hint.getMaxWidth(), hint.getMaxWidth() > 0 && hint.getMaxWidth() <= 430);
        assertEquals("同一段提示在编辑已有模型时也在", hint.getText(), urlHint(form(stored("openai-compatible"))).getText());
    }

    @Test public void choosingTheGenericProviderLeavesModelNameAndThinkingAvailable() throws Exception {
        final Dialog<ModelConfig> dialog = form(null);
        final ComboBox<String> box = providerBox(dialog);
        fx(() -> { box.setValue("openai-compatible"); return null; });
        assertFalse("通用提供方要填模型名或接入点 ID", cell(dialog, 3, TextField.class).isDisabled());
        assertFalse("通用提供方可以用深度思考", cell(dialog, 6, CheckBox.class).isDisabled());
        fx(() -> { box.setValue("sfm-agent"); return null; });
        assertTrue("对照：SFM 远程 Agent 仍然由网关管模型和思考", cell(dialog, 3, TextField.class).isDisabled());
        assertTrue(cell(dialog, 6, CheckBox.class).isDisabled());
    }

    /** 下拉里没有的提供方同样按普通对话模型对待：模型名和思考都能改 */
    @Test public void choosingAnUnknownProviderKeepsTheModelFieldsEditable() throws Exception {
        final Dialog<ModelConfig> dialog = form(stored("volcengine-ark"));
        assertFalse(cell(dialog, 3, TextField.class).isDisabled());
        assertFalse(cell(dialog, 6, CheckBox.class).isDisabled());
    }
}
