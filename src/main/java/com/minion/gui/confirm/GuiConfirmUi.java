package com.minion.gui.confirm;

import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.PermissionExplainer;
import com.minion.gui.dialog.ConfirmSheet;
import javafx.application.Platform;

import java.util.concurrent.LinkedBlockingQueue;

/**
 * GUI 确认交互：工具线程 ask → Platform.runLater 投递 ConfirmSheet 底部卡片 →
 * 工具线程 take() 阻塞等待结果（不阻塞 FX 线程，消除旧版 showAndWait 嵌套事件循环）。
 * 无 GUI 环境（测试/FX toolkit 未启动）时 JDK8 的 Platform.runLater 直接抛
 * IllegalStateException，捕获后安全默认 REJECT 不挂死。
 * 点击即送达、无限等待：工具线程一直等到用户点击（或会话关闭中断），
 * 杜绝「用户已点同意但超时被抢先判拒绝」的竞态。
 * §10.3：askDetailed 渲染富卡片（来源/风险/diff/可编辑规则）；editedRule 回传编辑文本。
 */
public class GuiConfirmUi implements ConfirmUi {

    private volatile String lastEditedRule;

    @Override
    public Decision ask(String message) {
        if (Platform.isFxApplicationThread()) return Decision.REJECT;   // 见 askDetailed 的说明
        final LinkedBlockingQueue<Decision> q = new LinkedBlockingQueue<Decision>(1);
        try {
            Platform.runLater(new Runnable() {
                @Override public void run() { ConfirmSheet.show(message, q::offer); }
            });
        } catch (IllegalStateException e) {
            return Decision.REJECT; // FX toolkit 未启动（无 GUI 环境），防御性拒绝
        }
        try {
            return q.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Decision.REJECT;
        }
    }

    /** §10.3 结构化富卡片；「允许并写规则」先记录用户编辑的规则文本再回决策 */
    @Override
    public Decision askDetailed(final PermissionExplainer.Explanation ex, String message) {
        // 确认卡靠 Platform.runLater 投递到界面线程；在界面线程上调用时下面的 q.take() 会把界面线程堵住，
        // 卡片永远弹不出来，整个界面永久卡死（2026-12-01 审查：`!` 直执命令曾走到这里）。拒绝而不是卡死。
        if (Platform.isFxApplicationThread()) return Decision.REJECT;
        lastEditedRule = null;
        final LinkedBlockingQueue<Decision> q = new LinkedBlockingQueue<Decision>(1);
        try {
            Platform.runLater(new Runnable() {
                @Override public void run() {
                    ConfirmSheet.show(ex, message, q::offer, text -> lastEditedRule = text);
                }
            });
        } catch (IllegalStateException e) {
            return Decision.REJECT;
        }
        try {
            return q.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Decision.REJECT;
        }
    }

    /** §10.3 用户编辑后的规则文本（仅 APPROVE_WHITELIST 后有意义；null=未编辑） */
    @Override
    public String editedRule() { return lastEditedRule; }
}
