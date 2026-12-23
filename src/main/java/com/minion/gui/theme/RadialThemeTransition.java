package com.minion.gui.theme;

import com.minion.gui.Motion;
import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.SnapshotParameters;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.util.Duration;

import java.util.HashMap;
import java.util.Map;

/**
 * 08 径向主题切换：旧主题快照作外圈遮片，新主题从内圆向外扩散显露。
 *
 * <p>安全回退：Motion.reduced()、root 为空/未挂载、快照失败、快照物理像素超过 16 MiB、
 * root 不在显示窗口中、父容器不是 Pane 时均立即应用新主题且不残留任何叠层。
 * 连续换肤时取消上一次未完成的动画并移除旧叠层，绝不叠加多个残影。</p>
 */
public final class RadialThemeTransition {

    public static final long DEFAULT_MAX_BYTES = 16L * 1024L * 1024L;
    public static final double DEFAULT_DURATION_MS = 320;

    private static final Object OVERLAY_TAG = new Object();
    private static final Map<Node, ActiveRun> ACTIVE = new HashMap<Node, ActiveRun>();

    private RadialThemeTransition() { }

    public static void run(Node root, double sceneX, double sceneY, Runnable applyTheme) {
        run(root, sceneX, sceneY, DEFAULT_DURATION_MS, applyTheme);
    }

    public static void run(final Node root, final double sceneX, final double sceneY,
                           final double durationMs, final Runnable applyTheme) {
        final Runnable action = applyTheme != null ? applyTheme : new Runnable() {
            @Override public void run() { }
        };
        if (Motion.reduced()) {
            action.run();
            return;
        }
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(new Runnable() {
                @Override public void run() {
                    runOnFx(root, sceneX, sceneY, durationMs, action);
                }
            });
            return;
        }
        runOnFx(root, sceneX, sceneY, durationMs, action);
    }

    private static void runOnFx(Node root, double sceneX, double sceneY, double durationMs, Runnable applyTheme) {
        if (root == null) {
            applyTheme.run();
            return;
        }
        Image snapshot = null;
        try {
            SnapshotParameters params = new SnapshotParameters();
            params.setFill(Color.TRANSPARENT);
            snapshot = root.snapshot(params, null);
        } catch (Throwable ignored) {
            snapshot = null;
        }
        if (snapshot == null || shouldSkip((long) snapshot.getWidth(), (long) snapshot.getHeight(), false, DEFAULT_MAX_BYTES)) {
            applyTheme.run();
            return;
        }

        applyTheme.run();

        Scene scene = root.getScene();
        if (scene == null || scene.getWindow() == null || !scene.getWindow().isShowing()) return;
        Bounds bounds = root.getBoundsInLocal();
        double w = bounds.getWidth();
        double h = bounds.getHeight();
        if (w <= 0 || h <= 0) return;

        final Parent parent = root.getParent();
        if (!(parent instanceof Pane)) return;

        Point2D localCenter;
        try {
            localCenter = root.sceneToLocal(sceneX, sceneY);
        } catch (Throwable t) {
            localCenter = null;
        }
        double cx = localCenter != null && !Double.isNaN(localCenter.getX()) ? localCenter.getX() : w / 2.0;
        double cy = localCenter != null && !Double.isNaN(localCenter.getY()) ? localCenter.getY() : h / 2.0;

        try {
            cancelActiveForRoot(root);
            removeStaleOverlays((Pane) parent);

            Point2D origin = root.localToParent(0, 0);
            final Circle clip = new Circle(cx, cy, 0);
            final ImageView view = new ImageView(snapshot);
            view.setManaged(false);
            view.setMouseTransparent(true);
            view.setFocusTraversable(false);
            view.setPickOnBounds(false);
            view.setPreserveRatio(false);
            view.setSmooth(true);
            view.setFitWidth(w);
            view.setFitHeight(h);
            view.setLayoutX(origin.getX());
            view.setLayoutY(origin.getY());
            view.setClip(clip);
            view.setUserData(OVERLAY_TAG);

            ((Pane) parent).getChildren().add(view);

            final ActiveRun run = new ActiveRun(root, view, clip);
            double radius = requiredRadius(w, h, cx, cy);
            double ms = durationMs > 0 && !Double.isNaN(durationMs) ? durationMs : DEFAULT_DURATION_MS;
            Timeline tl = new Timeline(new KeyFrame(Duration.millis(ms),
                    new KeyValue(clip.radiusProperty(), radius, Interpolator.EASE_OUT)));
            run.timeline = tl;
            run.sceneListener = new ChangeListener<Scene>() {
                @Override public void changed(ObservableValue<? extends Scene> obs, Scene ov, Scene nv) {
                    if (nv == null) run.cleanup();
                }
            };
            root.sceneProperty().addListener(run.sceneListener);
            tl.setOnFinished(e -> run.cleanup());
            synchronized (ACTIVE) {
                ACTIVE.put(root, run);
            }
            tl.play();
        } catch (Throwable ignored) {
            // 叠层构建异常：主题已切完，确保不留下叠层即可
        }
    }

    /** 计算 (x, y) 到矩形 (0,0)-(w,h) 四个角的最远距离，用于覆盖全图所需的扩散半径。 */
    public static double requiredRadius(double w, double h, double x, double y) {
        double r0 = Math.hypot(x, y);
        double r1 = Math.hypot(w - x, y);
        double r2 = Math.hypot(x, h - y);
        double r3 = Math.hypot(w - x, h - y);
        return Math.max(Math.max(r0, r1), Math.max(r2, r3));
    }

    /** 纯函数跳过判定：reducedMotion 或物理像素 w*h*4 字节数超过 maxBytes 时跳过。 */
    public static boolean shouldSkip(long imageWidth, long imageHeight, boolean reducedMotion, long maxBytes) {
        if (reducedMotion) return true;
        if (imageWidth <= 0 || imageHeight <= 0) return true;
        double bytes = (double) imageWidth * (double) imageHeight * 4.0;
        return bytes > (double) maxBytes;
    }

    /** 取消仍在运行的上一次径向动画并移除其旧画面叠层（不改变已应用的主题）。 */
    public static void cancelActive(Node root) {
        if (Platform.isFxApplicationThread()) cancelActiveForRoot(root);
        else Platform.runLater(new Runnable() {
            private final Node target = root;
            @Override public void run() { cancelActiveForRoot(target); }
        });
    }

    private static void cancelActiveForRoot(Node root) {
        ActiveRun run;
        synchronized (ACTIVE) {
            run = root == null ? null : ACTIVE.remove(root);
        }
        if (run != null) run.cleanup();
    }

    private static void removeStaleOverlays(Pane parent) {
        try {
            javafx.collections.ObservableList<Node> children = parent.getChildren();
            for (int i = children.size() - 1; i >= 0; i--) {
                if (OVERLAY_TAG.equals(children.get(i).getUserData())) children.remove(i);
            }
        } catch (RuntimeException ignored) { }
    }

    private static final class ActiveRun {
        final Node root;
        final ImageView view;
        final Circle clip;
        Timeline timeline;
        ChangeListener<Scene> sceneListener;
        boolean cleaned;

        ActiveRun(Node root, ImageView view, Circle clip) {
            this.root = root;
            this.view = view;
            this.clip = clip;
        }

        void cleanup() {
            if (cleaned) return;
            cleaned = true;
            if (timeline != null) {
                timeline.stop();
                timeline.setOnFinished(null);
            }
            if (sceneListener != null) root.sceneProperty().removeListener(sceneListener);
            Parent p = view.getParent();
            if (p instanceof Pane) ((Pane) p).getChildren().remove(view);
            view.setClip(null);
            view.setImage(null);
            synchronized (ACTIVE) {
                ACTIVE.remove(root, this);
            }
        }
    }
}
