package com.minion.gui;

import com.minion.core.tools.browser.BrowserReceiptThumbnails;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 浏览器写动作回执缩略图的折叠条（M4-A，2026-12-20）：默认收起成「浏览器回执（N）」，点开后展示 ≤320px 宽的内存缩略图。
 * 供 WorkspaceRuntimePane 使用（回复卡按产品要求不展示回执）；只在 JavaFX 线程上更新；没有回执时整体隐藏、不占位置。
 */
public final class BrowserReceiptStrip extends VBox {
    private static final int MAX_SHOWN = 6;
    private final Button toggle = new Button("浏览器回执");
    private final FlowPane images = new FlowPane(6, 6);
    private List<BrowserReceiptThumbnails.Receipt> receipts = Collections.emptyList();
    private boolean expanded;

    public BrowserReceiptStrip() {
        setSpacing(4);
        setPadding(new Insets(4, 0, 0, 0));
        toggle.setStyle("-fx-font-size: 11;");
        toggle.setFocusTraversable(false);
        toggle.setOnAction(e -> setExpanded(!expanded));
        images.setVisible(false);
        images.setManaged(false);
        getChildren().addAll(toggle, images);
        setVisible(false);
        setManaged(false);
    }

    /** 更新当前可展示的回执（最新在前）；空列表隐藏整个条 */
    public void setReceipts(List<BrowserReceiptThumbnails.Receipt> next) {
        List<BrowserReceiptThumbnails.Receipt> clean = new ArrayList<BrowserReceiptThumbnails.Receipt>();
        if (next != null) for (BrowserReceiptThumbnails.Receipt receipt : next)
            if (receipt != null && receipt.png != null && receipt.png.length > 0 && clean.size() < MAX_SHOWN) clean.add(receipt);
        receipts = clean;
        boolean any = !receipts.isEmpty();
        setVisible(any);
        setManaged(any);
        if (!any) { expanded = false; rebuild(); return; }
        toggle.setText("浏览器回执（" + receipts.size() + "）");
        rebuild();
    }

    public void setExpanded(boolean open) {
        expanded = open && !receipts.isEmpty();
        images.setVisible(expanded);
        images.setManaged(expanded);
        if (expanded) rebuild();
    }

    public boolean isExpanded() { return expanded; }
    public Button toggleButton() { return toggle; }
    public FlowPane imagesPane() { return images; }
    public int receiptCount() { return receipts.size(); }

    private void rebuild() {
        images.getChildren().clear();
        if (!expanded) return;
        for (BrowserReceiptThumbnails.Receipt receipt : receipts) {
            try {
                Image image = new Image(new ByteArrayInputStream(receipt.png));
                if (image.isError() || image.getWidth() <= 0) continue;
                ImageView view = new ImageView(image);
                view.setPreserveRatio(true);
                view.setSmooth(true);
                view.setFitWidth(Math.min(240, image.getWidth()));
                Tooltip.install(view, new Tooltip(receipt.displayText()));
                images.getChildren().add(view);
            } catch (RuntimeException badImage) { /* 坏图安静跳过 */ }
        }
    }
}
