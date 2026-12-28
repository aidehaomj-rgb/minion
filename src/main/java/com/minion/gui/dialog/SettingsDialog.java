package com.minion.gui.dialog;

import com.minion.core.config.Config;
import com.minion.core.config.ContextSettings;
import com.minion.core.context.ContextManager;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.plugin.PluginManagerPane;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ContentDisplay;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.RadioButton;
import javafx.scene.control.Separator;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputControl;
import javafx.scene.control.Toggle;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;
import javafx.stage.DirectoryChooser;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** 设置窗（右上角 ⚙）：左列导航 基础设置 / 文档 / OCR / 模型 / MCP / 插件与工具 / 关于，右侧内容切换；模型操作后触发 applyModelChanged 实时生效 */
public class SettingsDialog {

    public static void show(Window owner, final ModelManager models,
                            final SessionManager manager, final Config config,
                            final McpManager mcp, final ToolPluginManager plugins) {
        Dialog<Void> d = new Dialog<Void>();
        d.initOwner(owner);
        d.setTitle("设置");
        final Consumer<String> themeChanged = id -> {
            Theme.apply(d.getDialogPane(), id);
            if (owner != null && owner.getScene() != null) {
                Theme.applyTree(owner.getScene().getRoot(), id);
            }
        };
        final BasicPane basic = new BasicPane(config, owner, themeChanged);
        // 按钮栏「关闭」「应用」相邻，调换为关闭在左、应用在右：
        // ButtonData 按 type 分区排列（LEFT 区 < OTHER 区 < RIGHT 区）。APPLY 属 BUTTON_LEFT
        // （应用落最左区，与关闭不相邻/相邻但在前）；改为 OK_DONE 进 OTHER 区，其字符 O 在
        // CLOSE 的字符 C 之后（Win 顺序串 L_E+U+FBIX_NCYOA_R_G_）→ [关闭][应用]。
        // 注：DialogPane.getButtonBar()/setButtonOrder（8u60+）在本 jfxrt 不可用，仅靠 ButtonData 归区
        ButtonType applyType = new ButtonType("应用", ButtonBar.ButtonData.OK_DONE);
        d.getDialogPane().getButtonTypes().addAll(applyType, ButtonType.CLOSE);
        // DialogPane 对任意按钮点击都触发关窗（impl_setResultAndClose）；应用=保存不关窗，须用捕获阶段 filter 先 consume
        ((Button) d.getDialogPane().lookupButton(applyType)).addEventFilter(ActionEvent.ACTION, e -> {
            basic.apply();
            e.consume();
        });
        Theme.style(d);
        d.getDialogPane().getStyleClass().add("settings-workbench");
        Theme.apply(d.getDialogPane(), config.uiTheme());

        // 左列导航：TabPane 侧放文字旋转 90°（历史"字倒了"根因）不可用；ListView 复用现有深色样式
        final ListView<String> nav = new ListView<String>();
        nav.getItems().addAll("基础设置", "文档/OCR", "模型", "MCP", "插件与工具", "配置状态", "关于");
        nav.setId("settings-nav");
        nav.setPrefWidth(136);
        nav.setMinWidth(136);
        final Node model = modelPane(models, manager, config);
        final Node mcpNode = mcpPane(mcp, owner);
        // 「插件与工具」（2026-12-07 W9）：内置工具插件与扩展插件包同屏；桥为 null（没有装配方）时只剩内置那一半
        final Node toolsNode = PluginManagerPane.build(plugins, manager == null ? null : manager.pluginBridge(), owner);
        final Node statusNode = configStatusPane(config);
        final Node about = aboutPane();
        final StackPane content = new StackPane();
        nav.getSelectionModel().selectedItemProperty().addListener((obs, ov, item) -> {
            if (item == null) return;
            content.getChildren().setAll("基础设置".equals(item) ? basic.root
                    : "文档/OCR".equals(item) ? basic.documentRoot
                    : "模型".equals(item) ? model
                    : "MCP".equals(item) ? mcpNode
                    : "插件与工具".equals(item) ? toolsNode
                    : "配置状态".equals(item) ? statusNode : about);
        });
        nav.getSelectionModel().select(0); // 默认选中基础设置（选中监听触发内容显示）

        HBox box = new HBox(0);
        box.getChildren().addAll(nav, content);
        HBox.setHgrow(content, Priority.ALWAYS);
        box.setPrefSize(870, 540);
        d.getDialogPane().setContent(box);
        d.showAndWait();
    }

    /** 「配置状态」页的只读说明（与每一行摘要里的那一句是同一份）。 */
    static final String STATUS_PAGE_NOTE = com.minion.core.config.FeatureWiringStatusCatalog.READ_ONLY_NOTE;

    /** 「配置状态」页标题：整页只读，如实说，不暗示已接线的项能在这一页改。 */
    static String configStatusTitle() {
        return "九项配置真实生效状态（" + STATUS_PAGE_NOTE + "）";
    }

    /** 「配置状态」页：展示九项真实生效状态、当前值与生效/迁移条件。整页只读：输入框只是展示，要改去 config.properties 或 /config，
     *  改之前先看该项的生效前提（避免把假开关当成改了即生效）；未接线的项置灰。 */
    private static javafx.scene.control.ScrollPane configStatusPane(final Config config) {
        VBox box = new VBox(8);
        box.setPadding(new Insets(12));
        Label title = new Label(configStatusTitle());
        title.setWrapText(true);
        box.getChildren().add(title);
        for (com.minion.core.config.FeatureWiringStatusCatalog.Row r
                : com.minion.core.config.FeatureWiringStatusCatalog.rows(config)) {
            TextField valueField = new TextField(r.key + " = " + r.value);
            valueField.setEditable(false);
            valueField.setDisable(!r.uiEditable);
            Label info = new Label("状态：" + r.statusLabel + " | 生效条件/范围：" + r.condition + " 迁移与回滚：" + r.migration);
            info.setWrapText(true);
            info.getStyleClass().add("msg-thinking");
            box.getChildren().addAll(valueField, info, new Separator());
        }
        Label foot = new Label(com.minion.core.config.ConfigMigration.rollbackInstructions());
        foot.setWrapText(true);
        box.getChildren().add(foot);
        javafx.scene.control.ScrollPane scroll = new javafx.scene.control.ScrollPane(box);
        scroll.setFitToWidth(true);
        return scroll;
    }

    // ===== 模型页（迁移自 ModelDialog + propagate） =====

    private static VBox modelPane(final ModelManager models, final SessionManager manager, final Config config) {
        final ComboBox<String> defaultModel = new ComboBox<String>();
        defaultModel.setId("new-session-default-model");
        defaultModel.setMaxWidth(Double.MAX_VALUE);
        refreshDefaultModel(defaultModel, models);
        defaultModel.valueProperty().addListener((obs, old, selected) -> {
            if (selected != null && !selected.equals(models.defaultName()) && !models.setDefault(selected)) {
                error("保存失败", "默认模型未修改；请检查安装目录 model.json 是否可写");
                defaultModel.setValue(models.defaultName());
            }
        });
        Label defaultHelp = new Label("选择后立即保存；仅影响新会话，旧会话保留原模型。");
        defaultHelp.setWrapText(true);
        final ModelRoleSettings roleSettings = new ModelRoleSettings(models, config);
        final ListView<String> list = new ListView<String>();
        list.setCellFactory(lv -> modelListCell(models));
        refresh(list, models);
        list.setPrefSize(360, 240);

        HBox actions = new HBox(8);
        Button activate = new Button("设为新会话默认");
        Button add = new Button("新建");
        Button edit = new Button("修改");
        Button del = new Button("删除");
        activate.getStyleClass().add("btn-ghost");
        add.getStyleClass().add("btn-ghost");
        edit.getStyleClass().add("btn-ghost");
        del.getStyleClass().add("btn-ghost");
        activate.setDisable(true); // 初始置灰：首次 refresh 已选中当前模型（监听注册在后，首次选中不触发）
        activate.setOnAction(e -> {
            int idx = list.getSelectionModel().getSelectedIndex();
            if (idx < 0) return;
            String name = list.getItems().get(idx);
            if (!canActivate(name, models.defaultName())) return;
            if (!models.setDefault(name))
                error("保存失败", "默认模型未修改；请检查安装目录 model.json 是否可写");
            refreshDefaultModel(defaultModel, models);
            refresh(list, models);
        });
        // 选中项变化（鼠标点击/键盘导航/refresh 重选）联动按钮状态
        list.getSelectionModel().selectedItemProperty().addListener(
                (obs, o, n) -> activate.setDisable(!canActivate(n, models.defaultName())));
        defaultModel.valueProperty().addListener((obs, o, n) -> {
            list.refresh();
            activate.setDisable(!canActivate(list.getSelectionModel().getSelectedItem(), models.defaultName()));
        });
        add.setOnAction(e -> {
            ModelConfig mc = form(null);
            if (mc != null) {
                if (!models.add(mc)) {
                    error("新建失败", "标识名非法、已存在，或 model.json 无法写入；配置未修改");
                } else if (models.currentName().equals(mc.displayName)) {
                    manager.applyModelChanged();
                }
            }
            refresh(list, models);
            refreshDefaultModel(defaultModel, models);
            roleSettings.refresh();
        });
        edit.setOnAction(e -> {
            int idx = list.getSelectionModel().getSelectedIndex();
            if (idx < 0) return;
            ModelConfig mc = form(models.get(list.getItems().get(idx)));
            if (mc != null) {
                if (models.update(mc)) {
                    manager.applyModelChanged(); // 参数修改实时生效（含运行中会话，下一轮生效）
                } else {
                    error("保存失败", "模型配置未修改；请检查安装目录 model.json 是否可写");
                }
            }
            refresh(list, models);
            refreshDefaultModel(defaultModel, models);
            roleSettings.refresh();
        });
        del.setOnAction(e -> {
            int idx = list.getSelectionModel().getSelectedIndex();
            if (idx < 0) return;
            String name = list.getItems().get(idx);
            Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                    "删除模型「" + name + "」？", ButtonType.OK, ButtonType.CANCEL);
            Theme.style(a);
            a.setTitle("删除模型");
            Optional<ButtonType> r = a.showAndWait();
            if (r.isPresent() && r.get() == ButtonType.OK) {
                if (models.remove(name)) {
                    manager.applyModelChanged(); // 删除后 current 可能回落，统一 propagate
                } else {
                    error("删除失败", "至少保留一个模型，且 model.json 必须可写；配置未修改");
                }
            }
            refresh(list, models);
            refreshDefaultModel(defaultModel, models);
            roleSettings.refresh();
        });
        actions.getChildren().addAll(activate, add, edit, del);

        // 三批 B4：备用模型链（model.fallbackChain CSV）；机制已有（AgentLoop setModelFallback），此处仅补 GUI 入口。
        // 失焦/回车即保存；新会话生效（SessionManager 接线不动），留空=不降级（现状不变）。
        Label fallbackLabel = new Label("备用模型链（过载自动降级）");
        final TextField fallbackChain = new TextField(config.get("model.fallbackChain", ""));
        fallbackChain.setId("model-fallback-chain");
        fallbackChain.setPromptText("留空=不降级；多个模型标识名用逗号分隔，按顺序降级");
        Tooltip fallbackTip = new Tooltip("连续过载（529/overloaded）3 次触发，按顺序切换备用模型；新会话生效。留空=不降级。");
        fallbackChain.setTooltip(fallbackTip);
        fallbackLabel.setTooltip(fallbackTip);
        Runnable saveChain = () -> {
            String normalized = normalizeFallbackChain(fallbackChain.getText());
            fallbackChain.setText(normalized);
            config.set("model.fallbackChain", normalized);
        };
        fallbackChain.focusedProperty().addListener((obs, was, focused) -> { if (!focused) saveChain.run(); });
        fallbackChain.setOnAction(e -> saveChain.run());
        Label fallbackHelp = new Label("填写模型标识名（上方列表中的名称），逗号分隔；失焦或回车保存，仅影响新会话。");
        fallbackHelp.setWrapText(true);

        VBox box = new VBox(10);
        box.setPadding(new Insets(10));
        box.getChildren().addAll(new Label("新会话默认模型"), defaultModel, defaultHelp, list, actions,
                fallbackLabel, fallbackChain, fallbackHelp, roleSettings.root());
        return box;
    }

    /** 模型里存的压缩比例 → 设置页用的百分比文本："80"、"89.5"。按最短十进制表示算，
     *  不直接拿 ratio * 100 拼字符串（0.56 × 100 会得到 56.00000000000001 这种尾巴） */
    static String percentText(double ratio) {
        return new java.math.BigDecimal(Double.toString(ratio)).multiply(java.math.BigDecimal.valueOf(100))
                .stripTrailingZeros().toPlainString();
    }

    /** 模型列表的一行：文字仍是模型名（按名称查找的地方不受影响）；名称右侧是它的自动压缩线（如「压缩 150K」），
     *  新会话默认模型再带一个主色圆点（SVG，替代原 "  ●" 文本）。包内可见供测试在每个主题下核对可读性。 */
    static ListCell<String> modelListCell(ModelManager models) {
        return new ListCell<String>() {
            @Override protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                setText(item);
                HBox right = new HBox(6);
                right.setAlignment(Pos.CENTER_LEFT);
                Label line = new Label("压缩 " + ContextSettings.shortTokens(ContextSettings.lineOf(models.get(item))));
                line.getStyleClass().add("model-context-line");
                right.getChildren().add(line);
                if (item.equals(models.defaultName())) {
                    SVGPath dot = IconFactory.dot();
                    IconFactory.size(dot, 8);
                    right.getChildren().add(dot);
                }
                setGraphic(right);
                setContentDisplay(ContentDisplay.RIGHT);
                setGraphicTextGap(4);
            }
        };
    }

    /** 千分位：150000 → "150,000"（固定用逗号，不随系统区域变） */
    private static String thousands(int n) { return String.format(java.util.Locale.ROOT, "%,d", n); }

    /** 备用模型链规范化：与 AgentLoop.setModelFallback 同口径分隔（中英文逗号/空白），去空项后以逗号连接 */
    static String normalizeFallbackChain(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String part : raw.trim().split("[,，\\s]+")) {
            if (part.isEmpty()) continue;
            if (out.length() > 0) out.append(',');
            out.append(part);
        }
        return out.toString();
    }

    private static void refreshDefaultModel(ComboBox<String> choice, ModelManager models) {
        List<String> names = new ArrayList<String>();
        for (ModelConfig model : models.list()) names.add(model.displayName);
        choice.getItems().setAll(names);
        choice.setValue(models.defaultName());
    }

    private static void refresh(ListView<String> list, ModelManager models) {
        list.getItems().clear();
        for (ModelConfig m : models.list()) {
            list.getItems().add(m.displayName);
        }
        int idx = list.getItems().indexOf(models.defaultName());
        // 重选当前模型：「激活」按钮的置灰联动依赖此次选中变化触发监听，勿改为不重选/增量刷新
        list.getSelectionModel().select(idx < 0 ? 0 : idx);
    }

    /** 选中项可激活：非空且不同于当前模型（模型页「激活」按钮启用/置灰判定） */
    static boolean canActivate(String selectedName, String currentName) {
        return selectedName != null && !selectedName.equals(currentName);
    }

    static final String URL_HINT = "只填到域名或 /v1 也可以，会自动补全成 …/chat/completions；"
            + "火山方舟这类 OpenAI 兼容的服务，提供方选 openai-compatible，模型名填模型名或接入点 ID（例如 ep-…）";

    /** 编辑旧配置时的提供方回填：忽略大小写匹配到下拉项就用那一项；非空但下拉里没有的（旧配置、命令行写进来的别的提供方）
     *  把原值加进下拉并选中，保存时才不会把它悄悄换成 deepseek。只有提供方是空的才取默认值 deepseek。 */
    static String prefillProvider(ComboBox<String> provider, String stored) {
        String p = stored == null ? "" : stored.trim();
        if (p.isEmpty()) return "deepseek";
        for (String opt : provider.getItems()) {
            if (opt.equalsIgnoreCase(p)) return opt;
        }
        provider.getItems().add(stored);
        return stored;
    }

    /** 新建（mc==null 带默认值）/ 修改（mc!=null 预填）表单；OK 返回配置，取消返回 null（迁移自 ModelDialog） */
    private static ModelConfig form(ModelConfig mc) {
        Dialog<ModelConfig> d = modelForm(mc);
        Optional<ModelConfig> r = d.showAndWait();
        return r.isPresent() ? r.get() : null;
    }

    /** 单独构建可验证的设置表单，不启动请求、不显示窗口。 */
    private static Dialog<ModelConfig> modelForm(ModelConfig mc) {
        Dialog<ModelConfig> d = new Dialog<ModelConfig>();
        d.setTitle(mc == null ? "新建模型" : "修改模型");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Theme.style(d);

        GridPane grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);
        grid.setPadding(new Insets(10));

        TextField displayName = new TextField(mc == null ? "" : mc.displayName);
        displayName.setPromptText("页签显示标识");
        if (mc != null) displayName.setDisable(true); // ModelManager.update 不复制 displayName
        TextField url = new TextField(mc == null ? "https://api.deepseek.com/v1/chat/completions" : mc.url);
        url.setPromptText("完整的 chat/completions 地址；只填到域名或 /v1 也可以，会自动补全");
        TextField apiKey = new TextField(mc == null || mc.apiKey == null ? "" : mc.apiKey);
        apiKey.setPromptText("sk-...");
        TextField modelName = new TextField(mc == null || mc.modelName == null ? "" : mc.modelName);
        TextField sessionId = new TextField(mc == null || mc.sessionId == null ? "" : mc.sessionId);
        sessionId.setPromptText("SFM Agent 必填；其他模型留空");
        ComboBox<String> provider = new ComboBox<String>();
        provider.getItems().addAll("qwen", "deepseek", "sfm-agent", "openai-compatible");
        if (mc == null) {
            provider.setValue("deepseek");
        } else {
            provider.setValue(prefillProvider(provider, mc.provider));
        }
        CheckBox thinking = new CheckBox("深度思考");
        thinking.setSelected(mc != null && mc.thinking);
        ComboBox<String> effort = new ComboBox<String>();
        effort.getItems().addAll("low", "medium", "high", "xhigh", "max");
        effort.setValue(mc == null ? "max" : mc.reasoningEffort);
        TextField maxCtx = new TextField(mc == null ? "900000" : String.valueOf(mc.maxContextTokens));
        TextField maxOut = new TextField(mc == null ? "8192" : String.valueOf(mc.maxOutputTokens <= 0 ? 8192 : mc.maxOutputTokens));
        // 压缩比例不再是界面项：沿用该模型已存的值（新模型 80%），只在「自动压缩点」留空时参与兜底
        final String storedPercent = percentText(mc == null ? 0.8 : ContextManager.normalizedThreshold(mc.compressThreshold));
        // 自动压缩点（按模型）：留空 = 默认 150K；填了 = 估算输入达到这个数就压缩。持久化字段仍是 stableContextTokens
        TextField trigger = new TextField(mc == null || mc.stableContextTokens <= 0 ? "" : String.valueOf(mc.stableContextTokens));
        trigger.setPromptText("留空 = 默认 150000");
        TextField keep = new TextField(mc == null ? "50" : String.valueOf(mc.keepRecentMessages));
        maxCtx.setId("model-context-window");
        maxOut.setId("model-output-budget"); keep.setId("model-keep-recent");
        trigger.setId("model-stable-context");

        grid.addRow(0, new Label("标识名:"), displayName);
        // 输入框预填了完整地址，提示文字（promptText）永远显示不出来：补一行常驻的小字说明
        Label urlHint = new Label(URL_HINT);
        urlHint.getStyleClass().add("settings-field-hint");
        // 提示变长了：换行显示，宽度卡在原来单行提示的宽度附近，不把窗口撑宽
        urlHint.setWrapText(true);
        urlHint.setMaxWidth(380);
        grid.addRow(1, new Label("URL:"), new VBox(3, url, urlHint));
        grid.addRow(2, new Label("API Key:"), apiKey);
        grid.addRow(3, new Label("模型名:"), modelName);
        grid.addRow(4, new Label("provider:"), provider);
        grid.addRow(5, new Label("sessionId:"), sessionId);
        grid.addRow(6, new Label("思考:"), thinking);
        grid.addRow(7, new Label("effort:"), effort);
        grid.addRow(8, new Label("maxOutputTokens:"), maxOut);
        grid.addRow(9, new Label("上下文窗口 (token):"), maxCtx);
        grid.addRow(10, new Label("自动压缩点 (token):"), trigger);
        grid.addRow(11, new Label("keepRecentMessages:"), keep);
        Label preview = new Label(); preview.setWrapText(true); preview.setMaxWidth(430);
        preview.setId("model-compression-preview");
        Runnable refreshPreview = () -> {
            try {
                ContextSettings s = ContextSettings.parse(maxCtx.getText(), storedPercent, maxOut.getText(), keep.getText(), trigger.getText());
                String why;
                if (!s.explicit()) why = "（留空：默认 150K 与 窗口 × " + storedPercent + "% 取小）";
                else if (s.capped()) why = "（你填的 " + s.stable + " 超过 窗口 − 输出余量 = " + thousands(s.triggerTokens()) + "，按它生效）";
                else why = "";
                preview.setText("将在约 " + thousands(s.triggerTokens()) + " token 时自动压缩" + why + "。"
                        + (s.triggerTokens() > 200000 ? "\n高于200K：请先用内网长任务实测首字延迟、工具调用和停止准确性。" : "")
                        + "\n按模型保存；服务端超限/空响应恢复及本会话安全窗口仍可能提前压缩。");
            } catch(IllegalArgumentException e) { preview.setText(e.getMessage()); }
        };
        for(TextField field:new TextField[]{maxCtx,maxOut,keep,trigger})
            field.textProperty().addListener((obs,old,value) -> refreshPreview.run());
        refreshPreview.run();
        grid.add(preview,0,12,2,1);
        provider.valueProperty().addListener((obs, old, value) -> {
            boolean sfm = "sfm-agent".equalsIgnoreCase(value);
            modelName.setDisable(sfm);
            thinking.setDisable(sfm);
            if (sfm) thinking.setSelected(false);
        });
        boolean sfm = mc != null && "sfm-agent".equalsIgnoreCase(mc.provider);
        modelName.setDisable(sfm);
        thinking.setDisable(sfm);
        d.getDialogPane().setContent(grid);
        d.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(ActionEvent.ACTION, event -> {
            try { ContextSettings.parse(maxCtx.getText(),storedPercent,maxOut.getText(),keep.getText(),trigger.getText()); }
            catch(IllegalArgumentException ex) { event.consume(); preview.setText(ex.getMessage()); }
        });

        d.setResultConverter(bt -> {
            if (bt != ButtonType.OK) return null;
            ModelConfig out = new ModelConfig();
            out.displayName = displayName.getText().trim();
            out.url = url.getText().trim();
            out.apiKey = apiKey.getText().trim();
            out.modelName = modelName.getText().trim();
            out.provider = provider.getValue() == null ? "deepseek" : provider.getValue();
            out.sessionId = sessionId.getText().trim();
            out.thinking = thinking.isSelected();
            out.reasoningEffort = effort.getValue() == null ? "max" : effort.getValue();
            ContextSettings settings=ContextSettings.parse(maxCtx.getText(),storedPercent,maxOut.getText(),keep.getText(),trigger.getText());
            out.maxOutputTokens = settings.output;
            out.maxContextTokens = settings.window;
            out.compressThreshold = settings.ratio;
            out.stableContextTokens = settings.stable;
            out.keepRecentMessages = settings.keep;
            return out;
        });
        return d;
    }

    // ===== MCP 页（列表 + 状态点 + 启用开关 + 新建/编辑/删除/重连） =====

    /** MCP 页：服务器列表（状态点/传输/工具数/失败原因/启用开关）+ 操作按钮；连接线程回调经 FX 刷新 */
    private static VBox mcpPane(final McpManager mcp, final Window owner) {
        if (mcp == null) { // 未装配（异常路径）：空列表提示
            VBox empty = new VBox(10);
            empty.setPadding(new Insets(10));
            Label tip = new Label("MCP 管理器未装配");
            tip.getStyleClass().add("msg-thinking");
            empty.getChildren().add(tip);
            return empty;
        }
        final ListView<McpServer> list = new ListView<McpServer>();
        list.setCellFactory(lv -> new ListCell<McpServer>() {
            @Override protected void updateItem(McpServer item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    return;
                }
                // 状态点：灰=未启用 绿=已连接 橙=连接中 红=失败（SVG 圆点，4 态色内联）
                String color = !item.enabled ? "gray"
                        : item.state == McpServer.State.CONNECTED ? "green"
                        : item.state == McpServer.State.CONNECTING ? "orange" : "red";
                SVGPath dot = IconFactory.dot();
                IconFactory.size(dot, 8);
                dot.setStyle("-fx-fill: " + color + ";");
                Label name = new Label(item.name);
                String metaText = McpFormPolicy.labelOf(item.transport)
                        + (item.state == McpServer.State.CONNECTED
                            ? "  " + (item.tools.size() - item.skippedTools) + " 工具"
                              + (item.renamedTools > 0 ? "（" + item.renamedTools + " 个因重名加了 mcp__ 前缀）" : "")
                            : item.state == McpServer.State.FAILED || item.failReason != null
                                && !item.failReason.isEmpty() ? "  " + shorten(item.failReason)
                            : item.state == McpServer.State.CONNECTING ? "  连接中…" : "");
                Label meta = new Label(metaText);
                meta.getStyleClass().add("msg-thinking");
                CheckBox on = new CheckBox("启用");
                on.setSelected(item.enabled);
                on.selectedProperty().addListener((obs, ov, nv) -> {
                    item.enabled = nv;
                    if (nv) mcp.ensureConnectedAsync(item.name);
                    else mcp.disconnect(item.name);
                    mcp.save(); // 启用/停用立即落盘：否则重启按 mcp.json 旧值自动启用（取消勾选不生效的根因）
                });
                HBox box = new HBox(8, dot, name, meta, on);
                HBox.setHgrow(meta, Priority.ALWAYS);
                setGraphic(box);
            }
        });
        refresh(list, mcp);
        // 连接线程回调（onStateChanged 在后台连接线程）：切回 FX 线程刷新列表。
        // 设置窗关闭后 list 脱离场景 → 自注销，防每次打开设置窗累积一个监听（与 ToolsPane 同构）
        final McpManager.Listener[] mcpListener = new McpManager.Listener[1];
        mcpListener[0] = s -> javafx.application.Platform.runLater(() -> {
            if (list.getScene() == null) {
                mcp.removeListener(mcpListener[0]);
                return;
            }
            refresh(list, mcp);
        });
        mcp.addListener(mcpListener[0]);

        HBox actions = new HBox(8);
        Button add = new Button("新建");
        Button edit = new Button("编辑");
        Button del = new Button("删除");
        Button reconnect = new Button("重连");
        add.getStyleClass().add("btn-ghost");
        edit.getStyleClass().add("btn-ghost");
        del.getStyleClass().add("btn-ghost");
        reconnect.getStyleClass().add("btn-ghost");
        add.setOnAction(e -> {
            McpServer s = form(null, owner);
            if (s != null) {
                mcp.servers().add(s);
                mcp.save();
            }
            refresh(list, mcp);
        });
        edit.setOnAction(e -> {
            McpServer s = list.getSelectionModel().getSelectedItem();
            if (s == null) return;
            McpServer out = form(s, owner);
            if (out != null) {
                mcp.save();
                // 命令/传输可能已改：原连接态 → 断开重连（新配置生效）
                if (out.state != McpServer.State.DISCONNECTED) {
                    mcp.disconnect(out.name);
                    mcp.ensureConnectedAsync(out.name);
                }
            }
            refresh(list, mcp);
        });
        del.setOnAction(e -> {
            McpServer s = list.getSelectionModel().getSelectedItem();
            if (s == null) return;
            Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                    "删除 MCP 服务器「" + s.name + "」？", ButtonType.OK, ButtonType.CANCEL);
            Theme.style(a);
            a.setTitle("删除 MCP 服务器");
            Optional<ButtonType> r = a.showAndWait();
            if (r.isPresent() && r.get() == ButtonType.OK) {
                mcp.servers().remove(s);
                mcp.disconnect(s.name);
                mcp.save();
            }
            refresh(list, mcp);
        });
        reconnect.setOnAction(e -> {
            final McpServer s = list.getSelectionModel().getSelectedItem();
            if (s == null) return;
            // reconnect 同步等待 ≤10s：放后台线程执行，避免期间冻结整个设置窗界面
            reconnect.setDisable(true);
            Thread worker = new Thread(() -> {
                try {
                    mcp.reconnect(s.name);
                } finally {
                    javafx.application.Platform.runLater(() -> {
                        refresh(list, mcp);
                        reconnect.setDisable(false);
                    });
                }
            }, "minion-mcp-reconnect");
            worker.setDaemon(true);
            worker.start();
        });
        actions.getChildren().addAll(add, edit, del, reconnect);

        VBox box = new VBox(10);
        box.setPadding(new Insets(10));
        box.getChildren().addAll(list, actions);
        return box;
    }

    private static void refresh(ListView<McpServer> list, McpManager mcp) {
        list.getItems().clear();
        list.getItems().addAll(mcp.servers());
    }

    /** 表单标签统一 150px 宽：输入控件列起点对齐；150 可容纳最长标签（环境变量(KEY=VALUE): 约 140px）不截断 */
    private static Label formLabel(String text) {
        Label l = new Label(text);
        l.setPrefWidth(150);
        return l;
    }

    /** 新建（null 带默认值）/ 编辑（预填）MCP 服务器表单；OK 返回服务器对象（编辑回写原对象），取消 null */
    private static McpServer form(McpServer s, final Window owner) {
        Dialog<McpServer> d = new Dialog<McpServer>();
        d.initOwner(owner);
        d.setTitle(s == null ? "新建 MCP 服务器" : "编辑 MCP 服务器");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        Theme.style(d);

        GridPane grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);
        grid.setPadding(new Insets(10));
        TextField name = new TextField(s == null ? "" : s.name);
        ToggleGroup transportGroup = new ToggleGroup();
        // 单选项去掉括号解释（仅留传输名，口径同列表 meta 的 labelOf）
        RadioButton rbStdio = transportRadio("stdio", McpServer.STDIO, transportGroup);
        RadioButton rbSse = transportRadio("SSE", McpServer.SSE, transportGroup);
        RadioButton rbStream = transportRadio("Streamable HTTP", McpServer.STREAMABLE, transportGroup);
        HBox transportBox = new HBox(10, rbStdio, rbSse, rbStream);
        String t0 = McpServer.normalizedTransport(s == null ? McpServer.STDIO : s.transport);
        selectTransport(transportGroup, t0);
        TextField command = new TextField(s == null ? "" : s.command);
        TextArea argsArea = new TextArea(s == null ? "" : joinLines(s.args));
        TextArea envArea = new TextArea(s == null ? "" : pairLines(s.env));
        Label urlLabel = formLabel("URL:");
        TextField url = new TextField(s == null ? "" : s.url);
        TextArea headerArea = new TextArea(s == null ? "" : pairLines(s.headers));
        // 宽度：标签列 150 + hgap 8 + 输入 430 + 内边距 20 ≈ 600（原自适应 ~350 偏窄，看不全）；
        // 高度：TextArea 压 2 行（3 个各默认 ~231px 会把表单撑到 ~900px 超屏，表单高 ~400px 放得下）
        argsArea.setPrefRowCount(2);
        envArea.setPrefRowCount(2);
        headerArea.setPrefRowCount(2);
        name.setPrefWidth(430);
        command.setPrefWidth(430);
        url.setPrefWidth(430);
        argsArea.setPrefWidth(430);
        envArea.setPrefWidth(430);
        headerArea.setPrefWidth(430);

        grid.addRow(0, formLabel("名称:"), name);
        grid.addRow(1, formLabel("传输:"), transportBox);
        grid.addRow(2, formLabel("命令:"), command);
        grid.addRow(3, formLabel("参数(每行一个):"), argsArea);
        grid.addRow(4, formLabel("环境变量(KEY=VALUE):"), envArea);
        grid.addRow(5, urlLabel, url);
        Label headerLabel = formLabel("请求头(K:V):");
        headerLabel.setTooltip(new Tooltip("K:V 或\nKEY=VALUE\n每行一条\n空行忽略"));
        grid.addRow(6, headerLabel, headerArea);
        d.getDialogPane().setContent(grid);

        Runnable applyTransport = () -> {
            String t = selectedTransport(transportGroup);
            Set<McpFormPolicy.Field> keep = McpFormPolicy.fieldsOf(t);
            showRows(grid, t, keep, urlLabel);
        };
        // 用户切换传输：先清空「不再属于本传输」的行，再按新口径显隐
        transportGroup.selectedToggleProperty().addListener((obs, ov, nv) -> {
            String t = selectedTransport(transportGroup);
            Set<McpFormPolicy.Field> keep = McpFormPolicy.fieldsOf(t);
            clearHiddenRows(grid, keep);
            applyTransport.run();
        });
        applyTransport.run();

        d.setResultConverter(bt -> {
            if (bt != ButtonType.OK) return null;
            String nm = name.getText().trim();
            if (nm.isEmpty()) return null; // 名称空视为取消
            McpServer out = s == null ? new McpServer() : s;
            out.name = nm;
            out.command = command.getText().trim();
            out.args = splitLines(argsArea.getText());
            out.env = parsePairs(envArea.getText());
            out.url = url.getText().trim();
            out.headers = parsePairs(headerArea.getText());
            out.transport = selectedTransport(transportGroup); // 单选结果必须落盘（trim 只归一化不取值）
            out.enabled = s != null && s.enabled; // 新建默认禁用（用户勾选启用时再连接）
            McpFormPolicy.trim(out);   // 只保留本传输相关字段，其余清空
            return out;
        });
        Optional<McpServer> r = d.showAndWait();
        return r.isPresent() ? r.get() : null;
    }

    // ===== MCP 表单文本辅助（纯逻辑，测试覆盖） =====

    /** 参数列表 → 每行一个 */
    static String joinLines(List<String> args) {
        if (args == null || args.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String a : args) sb.append(a).append('\n');
        return sb.toString();
    }

    /** 键值表 → KEY=VALUE 每行一个 */
    static String pairLines(Map<String, String> pairs) {
        if (pairs == null || pairs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : pairs.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return sb.toString();
    }

    /** 每行一个：trim 后去空行 */
    static List<String> splitLines(String text) {
        List<String> out = new ArrayList<String>();
        for (String line : text.split("\\r?\\n")) {
            if (!line.trim().isEmpty()) out.add(line.trim());
        }
        return out;
    }

    /** KEY=VALUE（或 K:V）逐行解析；非法行忽略 */
    static Map<String, String> parsePairs(String text) {
        Map<String, String> out = new java.util.LinkedHashMap<String, String>();
        for (String line : text.split("\\r?\\n")) {
            if (line.trim().isEmpty()) continue;
            int i = line.indexOf('=');
            if (i < 0) i = line.indexOf(':');
            if (i <= 0) continue;
            out.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
        }
        return out;
    }

    /** 传输单选按钮工厂 */
    private static RadioButton transportRadio(String text, String value, ToggleGroup group) {
        RadioButton rb = new RadioButton(text);
        rb.setToggleGroup(group);
        rb.setUserData(value);
        return rb;
    }

    /** 按值选中（旧配置打开时回显） */
    private static void selectTransport(ToggleGroup group, String value) {
        for (Toggle t : group.getToggles()) {
            if (value.equals(t.getUserData())) { t.setSelected(true); return; }
        }
    }

    /** 当前选中传输（未选回退 stdio） */
    private static String selectedTransport(ToggleGroup group) {
        Toggle t = group.getSelectedToggle();
        return t == null ? McpServer.STDIO : String.valueOf(t.getUserData());
    }

    /** 按联动口径显隐行：命令组(2-4) / URL(5) / 请求头(6)；隐藏行清空；URL 标签固定文案（括号示例已去掉） */
    private static void showRows(GridPane grid, String transport, Set<McpFormPolicy.Field> keep, Label urlLabel) {
        boolean stdio = keep.contains(McpFormPolicy.Field.COMMAND);
        boolean url = keep.contains(McpFormPolicy.Field.URL);
        boolean headers = keep.contains(McpFormPolicy.Field.HEADERS);
        setRowVisible(grid, 2, stdio);
        setRowVisible(grid, 3, stdio);
        setRowVisible(grid, 4, stdio);
        setRowVisible(grid, 5, url);
        setRowVisible(grid, 6, headers);
        urlLabel.setText("URL:");
    }

    /** 隐藏某 GridPane 行（行内所有控件 setVisible+setManaged=false）；不清空文本——初始回显时隐藏行里的旧值必须保留，清空只发生在用户切换传输（clearHiddenRows） */
    private static void setRowVisible(GridPane grid, int row, boolean on) {
        for (javafx.scene.Node n : new ArrayList<javafx.scene.Node>(grid.getChildren())) {
            Integer r = GridPane.getRowIndex(n);
            if (r == null || r != row) continue;
            n.setVisible(on);
            n.setManaged(on);
        }
    }

    /** 切换传输时：把「当前不再保留」的行清空（showRows 会再隐藏） */
    private static void clearHiddenRows(GridPane grid, Set<McpFormPolicy.Field> keep) {
        boolean stdio = keep.contains(McpFormPolicy.Field.COMMAND);
        boolean url = keep.contains(McpFormPolicy.Field.URL);
        boolean headers = keep.contains(McpFormPolicy.Field.HEADERS);
        if (!stdio) { clearRowText(grid, 2); clearRowText(grid, 3); clearRowText(grid, 4); }
        if (!url) clearRowText(grid, 5);
        if (!headers) clearRowText(grid, 6);
    }

    private static void clearRowText(GridPane grid, int row) {
        for (javafx.scene.Node n : grid.getChildren()) {
            Integer r = GridPane.getRowIndex(n);
            if (r != null && r == row && n instanceof TextInputControl) ((TextInputControl) n).clear();
        }
    }

    /** 失败原因截断（列表显示）：null→空、取首行并去首尾空白、超 40 字符截断加省略号 */
    static String shorten(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        String first = i < 0 ? s : s.substring(0, i);
        first = first.trim();   // 首行去空白（stdio stderr / 多行异常常带换行缩进）
        return first.length() > 40 ? first.substring(0, 40) + "…" : first;
    }

    // ===== 基础设置页 =====

    /** 基础设置页：控件 + 保存逻辑（按钮栏「应用」接线用） */
    private static class BasicPane {
        final Node root;
        final Node documentRoot;
        private final Config config;
        private final TextField skillsDir;
        private final TextField sharedKnowledgeDir;
        private final TextField pythonPath;
        private final TextField ocrPath;
        private final TextField ocrLanguage;
        private final TextField officePath;
        private final TextField gdConverterPath;
        private final TextField gdConverterArgs;
        private final ComboBox<String> gdConverterFormat;
        private final TextArea toolWhitelist;
        private final TextArea cmdWhitelist;
        private final CheckBox allowOutside;
        private final CheckBox writeOutside;
        private final CheckBox skipConfirm;
        private final CheckBox enterSends;
        private final CheckBox proactiveClarify;

        BasicPane(final Config config, final Window owner, final Consumer<String> themeChanged) {
            this.config = config;
            ComboBox<Theme.Variant> theme = new ComboBox<Theme.Variant>();
            theme.setId("ui-theme-picker");
            theme.getItems().setAll(Theme.Variant.values());
            theme.setValue(Theme.variant(config.uiTheme()));
            theme.setMaxWidth(Double.MAX_VALUE);
            theme.valueProperty().addListener((obs, old, selected) -> {
                if (selected == null) return;
                config.set("ui.theme", selected.id);
                themeChanged.accept(selected.id);
            });
            HBox skillsBox = new HBox(6);
            skillsDir = new TextField(config.skillsDir());
            HBox.setHgrow(skillsDir, Priority.ALWAYS);
            Button browse = new Button("浏览…");
            browse.getStyleClass().add("btn-ghost");
            browse.setOnAction(e -> {
                DirectoryChooser dc = new DirectoryChooser();
                String cur = skillsDir.getText().trim();
                if (!cur.isEmpty()) {
                    java.io.File f = new java.io.File(cur);
                    if (f.isDirectory()) dc.setInitialDirectory(f);
                }
                java.io.File dir = dc.showDialog(owner);
                if (dir != null) skillsDir.setText(dir.getAbsolutePath());
            });
            skillsBox.getChildren().addAll(skillsDir, browse);
            sharedKnowledgeDir = new TextField(config.sharedKnowledgeDir());
            HBox knowledgeBox = new HBox(6);
            HBox.setHgrow(sharedKnowledgeDir, Priority.ALWAYS);
            Button browseKnowledge = new Button("浏览…");
            browseKnowledge.getStyleClass().add("btn-ghost");
            browseKnowledge.setOnAction(e -> {
                DirectoryChooser dc = new DirectoryChooser();
                dc.setTitle("选择跨项目共享知识库目录");
                java.io.File current = new java.io.File(sharedKnowledgeDir.getText().trim());
                if (current.isDirectory()) dc.setInitialDirectory(current);
                java.io.File dir = dc.showDialog(owner);
                if (dir != null) sharedKnowledgeDir.setText(dir.getAbsolutePath());
            });
            knowledgeBox.getChildren().addAll(sharedKnowledgeDir, browseKnowledge);
            pythonPath = new TextField(config.pythonPath());
            HBox pythonBox = new HBox(6);
            HBox.setHgrow(pythonPath, Priority.ALWAYS);
            Button browsePython = new Button("浏览…");
            browsePython.getStyleClass().add("btn-ghost");
            browsePython.setOnAction(e -> {
                javafx.stage.FileChooser fc = new javafx.stage.FileChooser();
                fc.setTitle("选择 Python/Anaconda 解释器");
                fc.getExtensionFilters().add(new javafx.stage.FileChooser.ExtensionFilter("python.exe", "*.exe"));
                java.io.File current = new java.io.File(pythonPath.getText().trim());
                if (current.isFile() && current.getParentFile() != null) fc.setInitialDirectory(current.getParentFile());
                java.io.File file = fc.showOpenDialog(owner);
                if (file != null) pythonPath.setText(file.getAbsolutePath());
            });
            pythonBox.getChildren().addAll(pythonPath, browsePython);
            ocrPath = new TextField(config.ocrPath());
            ocrLanguage = new TextField(config.ocrLanguage());
            officePath = new TextField(config.officePath());
            HBox officeBox = new HBox(6);
            HBox.setHgrow(officePath, Priority.ALWAYS);
            Button browseOffice = new Button("浏览…");
            browseOffice.getStyleClass().add("btn-ghost");
            browseOffice.setOnAction(e -> {
                javafx.stage.FileChooser fc = new javafx.stage.FileChooser();
                fc.setTitle("选择 LibreOffice 程序");
                fc.getExtensionFilters().add(new javafx.stage.FileChooser.ExtensionFilter(
                        "LibreOffice", "soffice.exe", "soffice"));
                java.io.File current = new java.io.File(officePath.getText().trim());
                if (current.isFile() && current.getParentFile() != null)
                    fc.setInitialDirectory(current.getParentFile());
                java.io.File file = fc.showOpenDialog(owner);
                if (file != null) officePath.setText(file.getAbsolutePath());
            });
            officeBox.getChildren().addAll(officePath, browseOffice);
            gdConverterPath = new TextField(config.get("gd.converter.path",""));
            gdConverterPath.setPromptText("留空：不执行自动转换");
            gdConverterArgs = new TextField(config.get("gd.converter.args","[\"{input}\",\"{output}\"]"));
            gdConverterFormat = new ComboBox<>();
            gdConverterFormat.getItems().addAll("pdf","ofd","txt");
            gdConverterFormat.setValue(config.get("gd.converter.format","pdf"));
            Label gdNote=new Label("原生书生 GD：用阅读器导出副本，或配置单位已有、可信的离线命令行转换 EXE（不是阅读器窗口）。参数按工具文档填写 JSON 数组，{input}、{output} 各占一项。");
            gdNote.setWrapText(true);
            VBox documentBox = new VBox(12,
                    row("Tesseract程序路径:", ocrPath),
                    row("OCR语言（chi_sim+eng）:", ocrLanguage),
                    row("LibreOffice程序路径:", officeBox),
                    new Label("优先使用本机 Microsoft Office/WPS；未命中时可指定 LibreOffice。本地运行，不自动安装；OCR需语言包。"),
                    row("GD 转换 EXE:", gdConverterPath),
                    row("GD 转换参数:", gdConverterArgs),
                    row("GD 输出格式:", gdConverterFormat),gdNote);
            documentBox.setPadding(new Insets(12));
            documentRoot=documentBox;
            toolWhitelist = new TextArea(config.get("confirm.whitelist.tools", ""));
            toolWhitelist.setPrefRowCount(2);
            toolWhitelist.setPrefColumnCount(20); // 默认 40 列偏好宽 ≈624px 把基础页撑到 794，触发 HBox 压缩导航列；20 列后偏好宽 ~500 与内容区匹配
            cmdWhitelist = new TextArea(config.get("confirm.whitelist.commands", ""));
            cmdWhitelist.setPrefRowCount(2);
            cmdWhitelist.setPrefColumnCount(20);
            allowOutside = new CheckBox("允许读取工作区外文件（Read/Grep/Glob）");
            allowOutside.setSelected(config.readAllowOutside());
            writeOutside = new CheckBox("允许写入工作区外文件（Write/Edit）");
            writeOutside.setSelected(config.writeAllowOutside());
            skipConfirm = new CheckBox("跳过高危操作确认");
            skipConfirm.setSelected(config.confirmSkip());
            enterSends = new CheckBox("Enter 发送消息（Ctrl+Enter 换行）");
            enterSends.setSelected(config.enterSends());
            // 勾选立即生效：直接写回 Config（内存+落盘），InputView 按键时读取 → 下次按键即新键位；无需点「应用」
            enterSends.selectedProperty().addListener((obs, ov, nv) ->
                    config.set("input.enterSends", String.valueOf(nv)));
            // 三批 D1：主动澄清 opt-in（默认 conservative 零行为变化）；勾选即写配置，新会话生效
            proactiveClarify = new CheckBox("主动澄清（首个副作用前问清歧义，新会话生效）");
            proactiveClarify.setSelected("proactive".equals(config.intentClarifyPolicy()));
            Tooltip clarifyTip = new Tooltip("开启后助手在范围歧义、多候选目标、不可逆操作缺对象、缺凭证/授权、指令冲突时先提问再动手；"
                    + "已授权琐碎默认值直接采用。关闭（默认）保持原有保守提问策略。破坏性操作确认不受影响。");
            proactiveClarify.setTooltip(clarifyTip);
            proactiveClarify.selectedProperty().addListener((obs, ov, nv) ->
                    config.set("intent.clarify.policy", nv ? "proactive" : "conservative"));
            VBox rows = new VBox(10);
            rows.getChildren().addAll(
                    row("界面主题:", theme),
                    row("技能目录 skills.dir:", skillsBox),
                    row("共享知识库（只读）:", knowledgeBox),
                    row("Python/Anaconda:", pythonBox),
                    row("确认白名单\n(工具, 逗号分隔):", toolWhitelist),
                    row("确认白名单\n(命令, 逗号分隔):", cmdWhitelist),
                    row("空间外读:", allowOutside),
                    row("空间外写:", writeOutside),
                    row("确认开关:", skipConfirm),
                    row("发送键:", enterSends),
                    row("澄清策略:", proactiveClarify));

            VBox contentBox = new VBox(10);
            contentBox.getChildren().addAll(rows);
            contentBox.setPadding(new Insets(12));
            // 去 ScrollPane：JavaFX 8 裁剪内文字回退灰阶 AA 是整页发虚根因；
            // 内容高约 453px，620x500 固定窗放得下，无需滚动
            this.root = contentBox;
        }

        /** 「应用」按钮：全部配置项写入，窗口不关闭；port/timeoutMs 非法弹错且该项不写 */
        void apply() {
            config.set("skills.dir", skillsDir.getText().trim());
            config.set("knowledge.shared.dir", sharedKnowledgeDir.getText().trim());
            config.set("python.path", pythonPath.getText().trim());
            config.set("ocr.path", ocrPath.getText().trim());
            config.set("ocr.language", ocrLanguage.getText().trim());
            config.set("office.path", officePath.getText().trim());
            config.set("gd.converter.path", gdConverterPath.getText().trim());
            config.set("gd.converter.args", gdConverterArgs.getText().trim());
            config.set("gd.converter.format", gdConverterFormat.getValue()==null?"pdf":gdConverterFormat.getValue());
            // 白名单是逗号分隔的单行配置：多行粘贴的换行替换为空格，否则落盘后重载会静默丢内容
            config.set("confirm.whitelist.tools",
                    toolWhitelist.getText().trim().replace('\n', ' ').replace('\r', ' '));
            config.set("confirm.whitelist.commands",
                    cmdWhitelist.getText().trim().replace('\n', ' ').replace('\r', ' '));
            config.set("paths.read.allowOutside", String.valueOf(allowOutside.isSelected()));
            config.set("paths.write.allowOutside", String.valueOf(writeOutside.isSelected()));
            config.set("confirm.skip", String.valueOf(skipConfirm.isSelected()));
        }
    }

    /** 表单行：标签固定宽 160 不收缩（GridPane+ColumnConstraints 在 JavaFX 8 下仍挤压截断，弃用），输入控件铺满剩余宽度 */
    private static HBox row(String labelText, Region control) {
        Label l = new Label(labelText);
        l.setMinWidth(160);
        l.setPrefWidth(160);
        l.setWrapText(true);
        control.setMaxWidth(Double.MAX_VALUE);
        HBox box = new HBox(8);
        HBox.setHgrow(control, Priority.ALWAYS);
        box.getChildren().addAll(l, control);
        return box;
    }

    // ===== 关于页 =====

    static java.util.List<String> aboutText() {
        String version = com.minion.core.BuildInfo.VERSION;
        return java.util.Arrays.asList("Minion · 离线桌面工作台",
                "应用版本：" + version + " · Java 8 + JavaFX",
                com.minion.core.BuildInfo.DEVELOPER_CREDIT);
    }

    private static VBox aboutPane() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(16));
        java.util.List<String> lines = aboutText();
        box.getChildren().addAll(new Label(lines.get(0)), new Separator());
        for (int i = 1; i < lines.size(); i++) box.getChildren().add(new Label(lines.get(i)));
        return box;
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static double parseDouble(String s, double def) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return def; }
    }

    private static void error(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR, msg, ButtonType.OK);
        a.setTitle(title);
        Theme.style(a);
        a.showAndWait();
    }
}
