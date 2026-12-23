package com.minion.gui.theme;

import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Dialog;

/** 主题工具：统一样式表、可切换工作台主题和弹窗挂载。 */
public final class Theme {

    public static final String STYLESHEET = "/theme/theme.css";
    public static final String WORKBENCH = "/theme/workbench.css";
    public static final String MODERN = "/theme/modern.css";
    public static final String MODERN_STYLE_CLASS = "ui-modern";

    /** 可选主题；配置保存 id，界面显示 label。 */
    public enum Variant {
        OBSIDIAN("obsidian", "深夜黑"),
        GRAPHITE("graphite", "石墨灰"),
        MIST("mist", "雾蓝灰"),
        AURORA("aurora", "极光青"),
        TWILIGHT("twilight", "暮光紫"),
        LIGHT("light", "明亮浅色"),
        PAPER("paper", "暖纸浅色"),
        /** 路线图 T12：只新增、不是默认（首位仍是深夜黑） */
        CYBER("cyber", "深空电光青");

        public final String id;
        public final String label;

        Variant(String id, String label) {
            this.id = id;
            this.label = label;
        }

        @Override public String toString() { return label; }
    }

    private static Variant active = Variant.OBSIDIAN;

    private Theme() { }

    /** 未识别或缺失的主题值统一回落深夜黑。 */
    public static Variant variant(String id) {
        if (id != null) {
            for (Variant value : Variant.values()) {
                if (value.id.equalsIgnoreCase(id.trim())) return value;
            }
        }
        return Variant.OBSIDIAN;
    }

    public static String activeId() { return active.id; }

    /** 应用主题到节点及其内部所有工作台根节点。 */
    public static void applyTree(Node root, String id) {
        Variant variant = variant(id);
        active = variant;
        applyNode(root, variant);
    }

    /** 仅应用到一个工作台节点，用于已经明确节点范围的弹窗。 */
    public static void apply(Node node, String id) {
        Variant variant = variant(id);
        active = variant;
        applyNode(node, variant);
    }

    private static void applyNode(Node node, Variant variant) {
        if (node == null) return;
        if (node.getStyleClass().contains("minion-workbench")) {
            for (Variant v : Variant.values()) {
                node.getStyleClass().remove("theme-" + v.id);
            }
            node.getStyleClass().add("theme-" + variant.id);
            syncModernStyle(node);
            if (node instanceof Parent && node.getScene() != null) ((Parent) node).applyCss();
        }
        if (!(node instanceof Parent)) return;
        for (Node child : ((Parent) node).getChildrenUnmodifiable()) applyNode(child, variant);
    }

    /** 按 UiStyle 开关维护根节点的 ui-modern 类与 modern.css（挂在节点样式表末尾，位于场景 theme/workbench 之后）。 */
    private static void syncModernStyle(Node node) {
        boolean modern = UiStyle.isModern();
        if (modern) {
            if (!node.getStyleClass().contains(MODERN_STYLE_CLASS)) node.getStyleClass().add(MODERN_STYLE_CLASS);
        } else {
            node.getStyleClass().remove(MODERN_STYLE_CLASS);
        }
        if (!(node instanceof Parent)) return;
        Parent parent = (Parent) node;
        syncModernStylesheetList(parent.getStylesheets());
        if (node.getScene() != null) {
            syncModernStylesheetList(node.getScene().getStylesheets());
        }
    }

    private static void syncModernStylesheetList(javafx.collections.ObservableList<String> sheets) {
        if (sheets == null) return;
        final String url = modernStylesheetUrl();
        if (UiStyle.isModern()) {
            for (int i = 0; i < sheets.size(); i++) {
                if (isModernStylesheetEntry(sheets.get(i))) {
                    sheets.remove(i);
                    break;
                }
            }
            int workbenchIndex = -1;
            for (int i = 0; i < sheets.size(); i++) {
                String s = sheets.get(i);
                if (WORKBENCH.equals(s) || (s != null && s.endsWith("/theme/workbench.css"))) workbenchIndex = i;
            }
            if (workbenchIndex >= 0) sheets.add(workbenchIndex + 1, url);
            else sheets.add(url);
        } else {
            for (int i = sheets.size() - 1; i >= 0; i--) {
                if (isModernStylesheetEntry(sheets.get(i))) sheets.remove(i);
            }
        }
    }

    private static boolean isModernStylesheetEntry(String entry) {
        return entry != null && (entry.equals(MODERN) || entry.endsWith("/theme/modern.css"));
    }

    public static String modernStylesheetUrl() {
        java.net.URL url = Theme.class.getResource(MODERN);
        return url != null ? url.toExternalForm() : MODERN;
    }

    /** 测试与集成自检：节点的样式表或所属 Scene 样式表是否已挂载 modern.css。 */
    public static boolean hasModernStylesheet(Node node) {
        if (node == null) return false;
        if (node instanceof Parent) {
            for (String s : ((Parent) node).getStylesheets()) if (isModernStylesheetEntry(s)) return true;
        }
        if (node.getScene() != null) {
            for (String s : node.getScene().getStylesheets()) if (isModernStylesheetEntry(s)) return true;
        }
        return false;
    }

    /** 测试与集成自检：节点是否已按 modern 模式挂上 ui-modern 与 modern.css。 */
    public static boolean isModernApplied(Node node) {
        return node != null && node.getStyleClass().contains(MODERN_STYLE_CLASS) && hasModernStylesheet(node);
    }

    /** 给弹窗挂统一样式；Alert/TextInputDialog/Dialog 因此与主窗口使用同一主题。 */
    public static void style(Dialog<?> dialog) {
        if (dialog == null || dialog.getDialogPane() == null) return;
        com.minion.gui.icon.AppIcons.watch(dialog.getDialogPane());
        if (!dialog.getDialogPane().getStyleClass().contains("minion-workbench")) {
            dialog.getDialogPane().getStyleClass().add("minion-workbench");
        }
        if (!dialog.getDialogPane().getStylesheets().contains(STYLESHEET)) {
            dialog.getDialogPane().getStylesheets().add(STYLESHEET);
        }
        if (!dialog.getDialogPane().getStylesheets().contains(WORKBENCH)) {
            dialog.getDialogPane().getStylesheets().add(WORKBENCH);
        }
        syncModernStylesheetList(dialog.getDialogPane().getStylesheets());
        applyNode(dialog.getDialogPane(), active);
        applyUiFont(dialog.getDialogPane());
    }

    /** 用户配置的界面字体栈（ui.font.family）折成一行内联样式；留空 = 用样式表默认，返回空串。
     *  挂在根节点上靠继承生效：代码块、diff 行号这些在 CSS 里写死 Consolas 的不受影响。 */
    public static String uiFontStyle() {
        com.minion.core.config.Config config = com.minion.gui.MinionApp.config();
        String family = config == null ? "" : config.uiFontFamily();
        if (family.isEmpty()) return "";
        StringBuilder css = new StringBuilder("-fx-font-family:");
        boolean any = false;
        for (String part : family.split(",")) {
            String name = part.trim().replace("\"", "");
            if (name.isEmpty()) continue;
            if (any) css.append(',');
            css.append(" \"").append(name).append('"');
            any = true;
        }
        return any ? css.append(';').toString() : "";
    }

    /** 样式表默认字体栈的第一项（字母与数字用的字体） */
    static final String DEFAULT_BODY_FAMILY = "Segoe UI";

    /** 正文 Text 节点用的字体族：JavaFX 8 的 Parent 没有 getFont()，CSS 的继承到不了显式设字体的 Text，
     *  所以富文本正文按配置（ui.font.family 第一项）或样式表默认（Segoe UI）显式指定；中文由系统按字形回落到微软雅黑 */
    public static String bodyFamily() {
        com.minion.core.config.Config config = com.minion.gui.MinionApp.config();
        String family = config == null ? "" : config.uiFontFamily();
        if (!family.isEmpty()) {
            String first = family.split(",")[0].trim().replace("\"", "");
            if (!first.isEmpty()) return first;
        }
        return DEFAULT_BODY_FAMILY;
    }

    /** 把用户配置的字体栈加到节点已有的内联样式后面（根节点） */
    public static void applyUiFont(javafx.scene.Node root) {
        if (root == null) return;
        String style = uiFontStyle();
        if (style.isEmpty()) return;
        String existing = root.getStyle();
        root.setStyle((existing == null || existing.trim().isEmpty() ? "" : existing.trim() + " ") + style);
    }
}
