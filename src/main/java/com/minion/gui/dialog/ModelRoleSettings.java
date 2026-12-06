package com.minion.gui.dialog;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import javafx.geometry.Insets;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TitledPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;

import java.util.ArrayList;
import java.util.List;

/** Optional model-role routing controls. Blank configuration always means inherit. */
final class ModelRoleSettings {
    static final String INHERIT = "跟随当前会话 / 父 Agent";

    private static final class Binding {
        final String key;
        final ComboBox<String> combo;
        Binding(String key, ComboBox<String> combo) { this.key = key; this.combo = combo; }
    }

    private final ModelManager models;
    private final Config config;
    private final List<Binding> bindings = new ArrayList<Binding>();
    private final TitledPane root;
    private boolean refreshing;

    ModelRoleSettings(ModelManager models, Config config) {
        this.models = models;
        this.config = config;
        GridPane grid = new GridPane();
        grid.setHgap(12);
        grid.setVgap(9);
        grid.setPadding(new Insets(6, 4, 4, 4));
        ColumnConstraints labels = new ColumnConstraints();
        labels.setPercentWidth(39);
        ColumnConstraints values = new ColumnConstraints();
        values.setPercentWidth(61);
        values.setHgrow(Priority.ALWAYS);
        grid.getColumnConstraints().addAll(labels, values);
        int row = 0;
        Label help = new Label("主 Agent 使用当前会话模型；以下选项默认继承，对新装配的会话生效。");
        help.setWrapText(true);
        grid.add(help, 0, row++, 2, 1);
        row = addRow(grid, row, "子 Agent · 快速任务", "model.tier.fast", "model-tier-fast");
        row = addRow(grid, row, "子 Agent · 强力任务", "model.tier.strong", "model-tier-strong");
        row = addRow(grid, row, "子 Agent · 视觉任务", "model.tier.vision", "model-tier-vision");
        row = addRow(grid, row, "标题生成", "model.role.title", "model-role-title");
        row = addRow(grid, row, "上下文压缩", "model.role.compaction", "model-role-compaction");
        addRow(grid, row, "结束核验 / 独立审查", "model.role.review", "model-role-review");
        root = new TitledPane("分角色模型（可选，默认继承）", grid);
        root.setExpanded(false);
        root.setAnimated(false);
        refresh();
    }

    private int addRow(GridPane grid, int row, String text, final String key, String id) {
        Label label = new Label(text);
        final ComboBox<String> combo = new ComboBox<String>();
        combo.setId(id);
        combo.setMaxWidth(Double.MAX_VALUE);
        combo.setTooltip(new javafx.scene.control.Tooltip("选择上方模型列表中的标识名；选择继承会清空该角色的独立配置。"));
        bindings.add(new Binding(key, combo));
        combo.valueProperty().addListener((obs, old, selected) -> {
            if (!refreshing && selected != null) config.set(key, storedValue(selected));
        });
        grid.add(label, 0, row);
        grid.add(combo, 1, row);
        return row + 1;
    }

    TitledPane root() { return root; }

    final void refresh() {
        refreshing = true;
        try {
            List<String> available = new ArrayList<String>();
            available.add(INHERIT);
            for (ModelConfig model : models.list()) available.add(model.displayName);
            for (Binding binding : bindings) {
                String configured = config.get(binding.key, "");
                binding.combo.getItems().setAll(available);
                if (configured != null && !configured.trim().isEmpty()
                        && !binding.combo.getItems().contains(configured.trim()))
                    binding.combo.getItems().add(configured.trim());
                binding.combo.setValue(selectionFor(configured));
            }
        } finally { refreshing = false; }
    }

    static String storedValue(String selected) {
        return selected == null || INHERIT.equals(selected) ? "" : selected.trim();
    }

    static String selectionFor(String stored) {
        return stored == null || stored.trim().isEmpty() ? INHERIT : stored.trim();
    }
}
