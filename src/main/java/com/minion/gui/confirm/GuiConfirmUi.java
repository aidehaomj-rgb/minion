package com.minion.gui.confirm;

import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.PermissionExplainer;
import com.minion.gui.dialog.ConfirmSheet;
import javafx.application.Platform;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/**
 * GUI 确认交互：工具线程 ask → Platform.runLater 投递 ConfirmSheet 底部卡片 →
 * 工具线程 take() 阻塞等待结果（不阻塞 FX 线程，消除旧版 showAndWait 嵌套事件循环）。
 * 无 GUI 环境（测试/FX toolkit 未启动）时 JDK8 的 Platform.runLater 直接抛
 * IllegalStateException，捕获后安全默认 REJECT 不挂死。
 * 点击即送达、无限等待：工具线程一直等到用户点击（或会话关闭中断），
 * 杜绝「用户已点同意但超时被抢先判拒绝」的竞态。
 * §10.3：askDetailed 渲染富卡片（来源/风险/diff/可编辑规则）；editedRule 回传编辑文本。
 * W13：后台子 Agent / 团队成员的权限冒泡——同一张卡片，多一行来源标记；等待方被取消时把卡片撤掉。
 */
public class GuiConfirmUi implements ConfirmUi {

    private volatile String lastEditedRule;

    @Override
    public Decision ask(String message) {
        if (Platform.isFxApplicationThread()) return Decision.REJECT;   // 见 askDetailed 的说明
        final LinkedBlockingQueue<Decision> q = new LinkedBlockingQueue<Decision>(1);
        final Consumer<Decision> callback = q::offer;
        try {
            Platform.runLater(new Runnable() {
                @Override public void run() { ConfirmSheet.show(message, callback); }
            });
        } catch (IllegalStateException e) {
            return Decision.REJECT; // FX toolkit 未启动（无 GUI 环境），防御性拒绝
        }
        return await(q, callback);
    }

    /** §10.3 结构化富卡片；「允许并写规则」先记录用户编辑的规则文本再回决策 */
    @Override
    public Decision askDetailed(final PermissionExplainer.Explanation ex, String message) {
        // 确认卡靠 Platform.runLater 投递到界面线程；在界面线程上调用时下面的 q.take() 会把界面线程堵住，
        // 卡片永远弹不出来，整个界面永久卡死（2026-12-01 审查：`!` 直执命令曾走到这里）。拒绝而不是卡死。
        if (Platform.isFxApplicationThread()) return Decision.REJECT;
        lastEditedRule = null;
        final LinkedBlockingQueue<Decision> q = new LinkedBlockingQueue<Decision>(1);
        final Consumer<Decision> callback = q::offer;
        try {
            Platform.runLater(new Runnable() {
                @Override public void run() {
                    ConfirmSheet.show(ex, message, callback, text -> lastEditedRule = text);
                }
            });
        } catch (IllegalStateException e) {
            return Decision.REJECT;
        }
        return await(q, callback);
    }

    /** W13：界面工具包已启动、且主窗口已注册确认卡宿主，才支持冒泡
     *  （JDK8 实测无 toolkit 时 Platform.runLater 抛 IllegalStateException） */
    @Override
    public boolean supportsBubble() {
        if (!ConfirmSheet.ready()) return false;
        try { Platform.runLater(NOOP); return true; }
        catch (IllegalStateException notStarted) { return false; }
    }

    private static final Runnable NOOP = new Runnable() { @Override public void run() { } };

    /**
     * W13：后台的确认请求带着来源标记投到主界面的确认卡队列；调用线程阻塞到用户决定。
     */
    @Override
    public Decision askBubbled(final String source, final PermissionExplainer.Explanation ex, String message) {
        if (Platform.isFxApplicationThread()) return Decision.REJECT;
        lastEditedRule = null;
        final LinkedBlockingQueue<Decision> q = new LinkedBlockingQueue<Decision>(1);
        final Consumer<Decision> callback = q::offer;
        try {
            Platform.runLater(new Runnable() {
                @Override public void run() {
                    if (ex == null) ConfirmSheet.show(source, message, callback);
                    else ConfirmSheet.show(source, ex, message, callback, text -> lastEditedRule = text);
                }
            });
        } catch (IllegalStateException e) {
            return Decision.REJECT;
        }
        return await(q, callback);
    }

    /**
     * 等用户点确认卡。等待期间线程被中断（回合被停止 / 子 Agent 被取消 / 会话关闭）时按拒绝返回，并且把卡片撤掉——
     * 不留下一张点了也没人接收的卡：确认卡是一次只显示一张的队列，它留着，后面的确认（主 Agent 下一轮的、
     * 后台子 Agent 冒泡的）就全排在它后面，用户不来点就一直不动（2026-12-10 审计 P1 #26：以前只有冒泡的卡撤，
     * 主 Agent 自己的卡不撤）。撤卡与投卡都排在界面线程上，先后有保证：卡还没显示就从队列里出队，已显示就按拒绝收尾。
     */
    private Decision await(final LinkedBlockingQueue<Decision> q, final Consumer<Decision> callback) {
        try {
            return q.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try { Platform.runLater(() -> ConfirmSheet.dismiss(callback)); }
            catch (IllegalStateException ignored) { }
            return Decision.REJECT;
        }
    }

    /** §10.3 用户编辑后的规则文本（仅 APPROVE_WHITELIST 后有意义；null=未编辑） */
    @Override
    public String editedRule() { return lastEditedRule; }
}
