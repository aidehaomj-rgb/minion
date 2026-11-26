package com.minion.gui;

import com.minion.gui.icon.IconFactory;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.SVGPath;
import javafx.stage.Screen;
import javafx.stage.Stage;

/**
 * 自绘标题栏（无边框窗口）：应用名 | 留白 | 最小化 | 最大化 | 关闭。
 * 拖动标题栏移动窗口；双击空白区切换最大化。关闭走 confirmClose（与系统关闭共用退出确认）。
 * 最大化不用 stage.setMaximized（无边框窗口在 Windows 上会覆盖任务栏），改手动定位到
 * Screen.getPrimary().getVisualBounds()（系统已排除任务栏区域），还原时恢复记录的原 bounds。
 */
public class TitleBar extends HBox {

    private final Stage stage;
    private double dragX;
    private double dragY;
    /** 一体顶栏：按下点在窗口装饰上时为 true（中间的控件上按下后拖动不移动窗口） */
    private boolean dragging;
    private boolean maxed;          // 手动最大化状态（自管理，不依赖系统窗口状态）
    private Rectangle2D restore;    // 最大化前的窗口 bounds（null=未最大化）
    private final Button max;

    public TitleBar(Stage stage, Runnable confirmClose) {
        this.stage = stage;
        getStyleClass().add("topbar");
        setSpacing(10);

        ImageView emblem = new ImageView(new Image(
                TitleBar.class.getResourceAsStream("/app/minion-24.png")));
        emblem.setFitWidth(20);
        emblem.setFitHeight(20);
        Label app = new Label("Minion", emblem);
        app.getStyleClass().add("topbar-title");
        app.setGraphicTextGap(8);
        Label mode = new Label("本地工作台");
        mode.getStyleClass().add("topbar-mode");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button min = new Button();
        describe(min, "最小化");
        min.setGraphic(sized(IconFactory.remove()));
        min.getStyleClass().add("btn-ghost");
        min.setOnAction(e -> stage.setIconified(true));

        max = new Button();
        describe(max, "最大化 / 还原");
        max.setGraphic(maximizeIcon(maxed));
        max.getStyleClass().add("btn-ghost");
        max.setOnAction(e -> toggleMaximize()); // 手动最大化（不挡任务栏）

        Button close = new Button();
        describe(close, "关闭");
        close.setGraphic(sized(IconFactory.close()));
        close.getStyleClass().add("btn-close");
        close.setOnAction(e -> confirmClose.run());

        getChildren().addAll(app, mode, spacer, min, max, close);

        // 拖动移动窗口（记录按下偏移，拖拽按屏幕坐标差值移动）
        setOnMousePressed(e -> {
            dragX = e.getScreenX() - stage.getX();
            dragY = e.getScreenY() - stage.getY();
        });
        setOnMouseDragged(e -> {
            stage.setX(e.getScreenX() - dragX);
            stage.setY(e.getScreenY() - dragY);
        });
        // 双击标题栏空白处切换最大化；操作按钮不参与。
        setOnMouseClicked(e -> {
            if (e.getClickCount() == 2
                    && (e.getTarget() == this || e.getTarget() == spacer || e.getTarget() == app
                        || e.getTarget() == emblem || e.getTarget() == mode)) {
                toggleMaximize();
            }
        });
    }

    private static void describe(Button button, String name) {
        button.getStyleClass().add("window-action");
        button.setAccessibleText(name);
        button.setTooltip(new Tooltip(name));
    }

    /** 手动最大化目标 bounds：直接使用可视区（Windows 已排除任务栏；本方法独立成静态以便单测） */
    static Rectangle2D maxBounds(Rectangle2D visual) {
        return visual;
    }

    /** 标题栏图标：24 viewport 缩放到 14px 显示 */
    private static Node sized(SVGPath icon) {
        IconFactory.size(icon, 14);
        return icon;
    }

    /** 最大化/还原图标（maxed=true 显示还原双框，否则最大化方框） */
    private static Node maximizeIcon(boolean maxed) {
        return sized(maxed ? IconFactory.filterNone() : IconFactory.cropSquare());
    }

    /** 切换最大化：未最大化 → 记录当前 bounds 并移动到可视区；已最大化 → 还原记录 */
    private void toggleMaximize() {
        if (maxed) {
            stage.setX(restore.getMinX());
            stage.setY(restore.getMinY());
            stage.setWidth(restore.getWidth());
            stage.setHeight(restore.getHeight());
        } else {
            restore = new Rectangle2D(stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight());
            Rectangle2D vb = maxBounds(Screen.getPrimary().getVisualBounds());
            stage.setX(vb.getMinX());
            stage.setY(vb.getMinY());
            stage.setWidth(vb.getWidth());
            stage.setHeight(vb.getHeight());
        }
        maxed = !maxed;
        max.setGraphic(maximizeIcon(maxed));
    }

    /**
     * 一体顶栏（路线图 T10，仅新对话界面）：徽标 + 侧栏折叠键 | 宿主的中间区（面包屑、页签、搜索、开关）| 窗口三键。
     * 窗口按钮、双击最大化与手动最大化同经典标题栏；中间区里的控件与折叠键不参与拖动，照常响应点击。
     */
    static TitleBar unified(Stage stage, Runnable confirmClose, Node sidebarToggle, Node... center) {
        return new TitleBar(stage, confirmClose, sidebarToggle, center);
    }

    private TitleBar(Stage stage, Runnable confirmClose, Node sidebarToggle, Node[] center) {
        this.stage = stage;
        getStyleClass().addAll("topbar", "unified-topbar");
        setSpacing(8);

        ImageView emblem = new ImageView(new Image(
                TitleBar.class.getResourceAsStream("/app/minion-24.png")));
        emblem.setFitWidth(18);
        emblem.setFitHeight(18);
        StackPane brand = new StackPane(emblem);
        brand.getStyleClass().add("topbar-brand");

        HBox middle = new HBox(8, center);
        middle.getStyleClass().add("topbar-center");
        HBox.setHgrow(middle, Priority.ALWAYS);

        Button min = new Button();
        describe(min, "最小化");
        min.setGraphic(sized(IconFactory.remove()));
        min.getStyleClass().add("btn-ghost");
        min.setOnAction(e -> stage.setIconified(true));

        max = new Button();
        describe(max, "最大化 / 还原");
        max.setGraphic(maximizeIcon(maxed));
        max.getStyleClass().add("btn-ghost");
        max.setOnAction(e -> toggleMaximize()); // 手动最大化（不挡任务栏）

        Button close = new Button();
        describe(close, "关闭");
        close.setGraphic(sized(IconFactory.close()));
        close.getStyleClass().add("btn-close");
        close.setOnAction(e -> confirmClose.run());

        getChildren().addAll(brand, middle, min, max, close);
        if (sidebarToggle != null) getChildren().add(1, sidebarToggle);

        // 拖动窗口：按下点必须是窗口装饰（顶栏留白、中间区的留白或徽标）；中间区里的控件自己处理鼠标
        setOnMousePressed(e -> {
            if (!chrome(e.getTarget(), middle, brand)) return;
            dragX = e.getScreenX() - stage.getX();
            dragY = e.getScreenY() - stage.getY();
            dragging = true;
        });
        setOnMouseDragged(e -> {
            if (!dragging) return;
            stage.setX(e.getScreenX() - dragX);
            stage.setY(e.getScreenY() - dragY);
        });
        setOnMouseReleased(e -> dragging = false);
        // 双击留白或徽标切换最大化；操作按钮与中间区的控件不参与
        setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && chrome(e.getTarget(), middle, brand)) toggleMaximize();
        });
    }

    /** 按下点是不是窗口装饰：顶栏自身、中间区留白（命中的是中间区容器本身）、徽标容器或徽标；控件都不算 */
    private boolean chrome(Object target, HBox middle, StackPane brand) {
        return target == this || target == middle || target == brand || target == brand.getChildren().get(0);
    }
}
