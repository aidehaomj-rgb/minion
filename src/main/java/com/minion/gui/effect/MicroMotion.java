package com.minion.gui.effect;

import com.minion.gui.Motion;
import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.paint.Color;
import javafx.scene.paint.Paint;
import javafx.scene.shape.Shape;
import javafx.util.Duration;

/**
 * 06 置顶星标微弹 与 04 轻折叠淡入辅助（纯视觉层，不碰业务状态与布局容器）。
 *
 * <p>动画只作用于传入的单个节点，Timeline 引用挂在该节点 properties 中并在结束时移除；
 * 连续触发先停旧动画并复位。Motion.reduced() 下立即落位不播动画。</p>
 */
public final class MicroMotion {

    public static final long PIN_BOUNCE_DURATION_MS = 180;
    public static final long EXPAND_FADE_DURATION_MS = 140;
    public static final Color PIN_GOLD = Color.web("#E5B545");

    private static final String PIN_BOUNCE_KEY = "minion.microMotion.pinBounce.timeline";
    private static final String PIN_FADE_KEY = "minion.microMotion.expandFade.fade";
    private static final String ORIGINAL_FILL_KEY = "minion.microMotion.pinned.originalFill";

    private MicroMotion() { }

    /** 星标微弹：仅动图标自身，纵向缩至 0.88、上移 3px、回落过冲 1px 再归位，共 180ms。 */
    public static void playPinBounce(Node starNode) {
        if (starNode == null) return;
        runOnFx(new Runnable() {
            @Override public void run() {
                stopPinBounceInternal(starNode);
                if (Motion.reduced()) return;
                Timeline tl = new Timeline(
                        new KeyFrame(Duration.ZERO,
                                new KeyValue(starNode.translateYProperty(), 0, Interpolator.EASE_OUT),
                                new KeyValue(starNode.scaleXProperty(), 1.0, Interpolator.EASE_OUT),
                                new KeyValue(starNode.scaleYProperty(), 1.0, Interpolator.EASE_OUT)),
                        new KeyFrame(Duration.millis(40),
                                new KeyValue(starNode.scaleYProperty(), 0.88, Interpolator.EASE_OUT),
                                new KeyValue(starNode.scaleXProperty(), 0.94, Interpolator.EASE_OUT)),
                        new KeyFrame(Duration.millis(95),
                                new KeyValue(starNode.translateYProperty(), -3.0, Interpolator.EASE_OUT),
                                new KeyValue(starNode.scaleXProperty(), 1.0, Interpolator.EASE_OUT),
                                new KeyValue(starNode.scaleYProperty(), 1.0, Interpolator.EASE_OUT)),
                        new KeyFrame(Duration.millis(138),
                                new KeyValue(starNode.translateYProperty(), 1.0, Interpolator.EASE_OUT)),
                        new KeyFrame(Duration.millis(PIN_BOUNCE_DURATION_MS),
                                new KeyValue(starNode.translateYProperty(), 0, Interpolator.EASE_OUT),
                                new KeyValue(starNode.scaleXProperty(), 1.0),
                                new KeyValue(starNode.scaleYProperty(), 1.0)));
                tl.setOnFinished(e -> {
                    starNode.setTranslateY(0);
                    starNode.setScaleX(1.0);
                    starNode.setScaleY(1.0);
                    starNode.getProperties().remove(PIN_BOUNCE_KEY);
                });
                starNode.getProperties().put(PIN_BOUNCE_KEY, tl);
                tl.playFromStart();
            }
        });
    }

    /** 取消星标动画并复位（取消置顶、单元复用、移出可视区时由集成层调用）。 */
    public static void stopPinBounce(Node starNode) {
        if (starNode == null) return;
        runOnFx(new Runnable() {
            @Override public void run() { stopPinBounceInternal(starNode); }
        });
    }

    /** 可选辅助：置顶切金色填充，取消置顶恢复原填充色（集成层也可自行切图标 fill）。 */
    public static void applyPinnedGold(Shape shape, boolean pinned) {
        if (shape == null) return;
        if (pinned) {
            if (!shape.getProperties().containsKey(ORIGINAL_FILL_KEY)) {
                Paint current = shape.getFill();
                shape.getProperties().put(ORIGINAL_FILL_KEY, current != null ? current : Color.TRANSPARENT);
            }
            shape.setFill(PIN_GOLD);
        } else {
            Object prev = shape.getProperties().remove(ORIGINAL_FILL_KEY);
            if (prev instanceof Paint) shape.setFill((Paint) prev);
        }
    }

    /** 04 轻折叠：展开时正文短裁切区淡入（0.35 → 1.0，140ms），不硬算文字像素高。收起/减少动效直接落位 opacity=1。 */
    public static void playExpandFade(Node contentNode, boolean expanding) {
        if (contentNode == null) return;
        runOnFx(new Runnable() {
            @Override public void run() {
                stopExpandFadeInternal(contentNode);
                contentNode.setOpacity(1.0);
                if (!expanding || Motion.reduced()) return;
                FadeTransition fade = new FadeTransition(Duration.millis(EXPAND_FADE_DURATION_MS), contentNode);
                fade.setFromValue(0.35);
                fade.setToValue(1.0);
                fade.setInterpolator(Interpolator.EASE_OUT);
                fade.setOnFinished(e -> {
                    contentNode.setOpacity(1.0);
                    contentNode.getProperties().remove(PIN_FADE_KEY);
                });
                contentNode.getProperties().put(PIN_FADE_KEY, fade);
                contentNode.setOpacity(0.35);
                fade.play();
            }
        });
    }

    public static void stopExpandFade(Node contentNode) {
        if (contentNode == null) return;
        runOnFx(new Runnable() {
            @Override public void run() { stopExpandFadeInternal(contentNode); }
        });
    }

    /** 线性插值纯函数：progress=0 得 from，progress=1 得 to。 */
    public static double interpolate(double from, double to, double progress) {
        return from + (to - from) * progress;
    }

    private static void stopPinBounceInternal(Node node) {
        Object existing = node.getProperties().remove(PIN_BOUNCE_KEY);
        if (existing instanceof Timeline) {
            Timeline tl = (Timeline) existing;
            tl.stop();
            tl.setOnFinished(null);
        }
        node.setTranslateY(0);
        node.setScaleX(1.0);
        node.setScaleY(1.0);
    }

    private static void stopExpandFadeInternal(Node node) {
        Object existing = node.getProperties().remove(PIN_FADE_KEY);
        if (existing instanceof FadeTransition) {
            ((FadeTransition) existing).stop();
        }
    }

    private static void runOnFx(Runnable action) {
        if (Platform.isFxApplicationThread()) action.run();
        else Platform.runLater(action);
    }
}
