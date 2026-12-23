package com.minion.gui.sidebar;

import com.minion.core.llm.Message;
import com.minion.gui.StatusDot;
import com.minion.gui.config.UiConfig;
import com.minion.gui.effect.MicroMotion;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.mark.SessionStatusDecision;
import com.minion.gui.mark.SessionStatusMarks;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import com.minion.gui.theme.UiStyle;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.Node;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.Dragboard;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import javafx.scene.shape.SVGPath;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 左侧会话列表：标题 + 最后消息摘要 + 运行状态点 + 悬停操作按钮（置顶/重命名/删除）/ 最近消息时间；单击切换 */
public class SessionListView extends ListView<SessionHandle> {

    private final SessionManager manager;
    /** 删除联动回调（MainWindow 用于移除页签）；创建/删除无 Listener 通知，UI 层自行刷新 */
    private final Consumer<SessionHandle> onDeleted;
    private SessionHandle dragSourceSession;
    private long ignoreClickUntil;
    private SessionHandle lastPinSession;
    private boolean lastPinValue;
    private long lastPinAt;

    public SessionListView(final SessionManager manager, final Consumer<SessionHandle> onDeleted) {
        this.manager = manager;
        this.onDeleted = onDeleted;
        getStyleClass().add("session-list-view");
        setCellFactory(v -> new SessionCell());
        // 相对时间周期刷新（60 秒）：5m/3h/2d 不停留初始值；Timeline 运行于 FX 线程，随应用退出自然停止
        javafx.animation.Timeline clock = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.minutes(1), e -> refresh()));
        clock.setCycleCount(javafx.animation.Animation.INDEFINITE);
        clock.play();
        setOnMouseClicked(e -> {
            // 悬停按钮的点击会冒泡到此 handler：跳过切换，避免误激活会话。
            if (isHoverButton(e.getTarget())||dragSourceSession!=null||System.nanoTime()<ignoreClickUntil) return;
            SessionHandle h = getSelectionModel().getSelectedItem();
            if (h != null && e.getClickCount() == 1) {
                manager.activateSession(h, true);
                refresh(); // 重复点击当前会话也要立即清掉绿色完成点
            }
        });
        Platform.runLater(() -> refresh()); // 初始恢复列表（restoreSessions 无 Listener 通知）
    }

    /** 事件目标（或其父链）是否为悬停操作按钮（btn-cell）：按钮内部命中 LabeledText 等子节点，故沿父链逐层判断 */
    private boolean isHoverButton(Object target) {
        Node n = target instanceof Node ? (Node) target : null;
        while (n != null) {
            if (n.getStyleClass().contains("btn-cell")) return true;
            n = n.getParent();
        }
        return false;
    }

    public void refresh() {
        Platform.runLater(() -> {
            getItems().setAll(manager.sessions());
            SessionHandle cur = manager.currentSession();
            if (cur != null) getSelectionModel().select(cur); // 选中=激活：微亮框即激活指示（删除会话等路径后重新同步）
        });
    }

    private class SessionCell extends ListCell<SessionHandle> {
        @Override protected void updateItem(SessionHandle h, boolean empty) {
            super.updateItem(h, empty);
            // 旧 graphic 若带呼吸动画先回收（Timeline 强引用节点，不回收会泄漏）
            StatusDot.stopPulseIn(getGraphic());
            setTooltip(null);
            setAccessibleText(null);
            if (empty || h == null) {
                setGraphic(null);
                setText(null);
                setOnDragDetected(null);
                setOnDragOver(null);
                setOnDragDropped(null);
                getStyleClass().remove("session-drop-target");
                return;
            }
            String label = (h.session.pinned ? "★ " : "") + (h.title == null ? "(新会话)" : h.title);
            SessionStatusDecision decision = UiStyle.isModern() ? SessionStatusMarks.decide(h) : null;
            Node mark = decision != null ? SessionStatusMarks.applyDecision(null, decision) : StatusDot.create(h.activityState());
            Label name = new Label(label);
            name.getStyleClass().add("cell-text"); // 显式上色：graphic 内 Label 不响应 .list-cell 的 -fx-text-fill
            name.setTextOverrun(OverrunStyle.ELLIPSIS);
            name.setMinWidth(0); // 允许收缩至省略号：长标题不再撑出横向滚动条
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);

            // 右区双态：非悬停显示最近消息时间（5m/3h/2d）；悬停切换为操作按钮
            Label timeLabel = new Label();
            timeLabel.getStyleClass().add("cell-time");
            String t = TimeFormatter.format(lastMessageTs(h), System.currentTimeMillis());
            if (t != null) timeLabel.setText(t);
            SVGPath renameIcon = IconFactory.edit();
            IconFactory.size(renameIcon, 13);
            Button renameBtn = new Button();
            renameBtn.setGraphic(renameIcon);
            renameBtn.getStyleClass().add("btn-cell");
            renameBtn.setTooltip(new Tooltip("重命名"));
            renameBtn.setOnAction(e -> doRename(h));
            SVGPath pinIcon = IconFactory.pin();
            IconFactory.size(pinIcon, 13);
            Button pinBtn = new Button();
            pinBtn.setGraphic(pinIcon);
            pinBtn.getStyleClass().add("btn-cell");
            pinBtn.setTooltip(new Tooltip(h.session.pinned ? "取消置顶" : "置顶"));
            if (UiStyle.isModern() && !h.session.pinned) MicroMotion.stopPinBounce(pinIcon);
            pinBtn.setOnAction(e -> {
                boolean targetPin = !h.session.pinned;
                manager.setPinned(h, targetPin);
                lastPinSession = h; lastPinValue = targetPin; lastPinAt = System.currentTimeMillis();
                refresh();
            });
            SVGPath delIcon = IconFactory.delete();
            IconFactory.size(delIcon, 13);
            Button delBtn = new Button();
            delBtn.setGraphic(delIcon);
            delBtn.getStyleClass().add("btn-cell");
            delBtn.setTooltip(new Tooltip("删除"));
            delBtn.setOnAction(e -> doDelete(h));
            renameBtn.setVisible(false);
            renameBtn.setManaged(false);
            pinBtn.setVisible(false);
            pinBtn.setManaged(false);
            delBtn.setVisible(false);
            delBtn.setManaged(false);
            setOnMouseEntered(e -> {
                timeLabel.setVisible(false);
                timeLabel.setManaged(false);
                renameBtn.setVisible(true);
                renameBtn.setManaged(true);
                pinBtn.setVisible(true);
                pinBtn.setManaged(true);
                delBtn.setVisible(true);
                delBtn.setManaged(true);
            });
            setOnMouseExited(e -> {
                timeLabel.setVisible(true);
                timeLabel.setManaged(true);
                renameBtn.setVisible(false);
                renameBtn.setManaged(false);
                pinBtn.setVisible(false);
                pinBtn.setManaged(false);
                delBtn.setVisible(false);
                delBtn.setManaged(false);
            });

            if (UiStyle.isModern() && h.session.pinned && lastPinSession == h && lastPinValue
                    && System.currentTimeMillis() - lastPinAt < 2000L) {
                lastPinAt = 0L;
                if (UiConfig.microMotionEnabled()) MicroMotion.playPinBounce(pinIcon);
            }
            HBox box = new HBox(6);
            box.getChildren().addAll(mark, name, spacer, timeLabel, pinBtn, renameBtn, delBtn);

            VBox cellBox = new VBox(2);
            cellBox.maxWidthProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(
                    () -> getWidth() - getInsets().getLeft() - getInsets().getRight() - 4,
                    widthProperty(), insetsProperty())); // 须依赖 insetsProperty 重算：CSS 异步应用，updateItem 绑定时刻 getInsets 恒为 0，快照（subtract 双精度）会永久漏抵消 padding、横向滚动条仍出现
            cellBox.getChildren().add(box);
            String summary = lastSummary(h);
            if (summary != null) {
                Label sum = new Label(summary);
                sum.getStyleClass().add("section-title");
                sum.setTextOverrun(OverrunStyle.ELLIPSIS);
                sum.setMinWidth(0);
                cellBox.getChildren().add(sum);
            }
            setGraphic(cellBox);
            if (decision != null) {
                if (!decision.getTooltipText().isEmpty()) setTooltip(new Tooltip(decision.getTooltipText()));
                setAccessibleText(SessionStatusMarks.accessibleText(h.title == null ? "(新会话)" : h.title, decision));
            }
            setOnDragDetected(e -> {
                if (isEmpty() || isHoverButton(e.getTarget())) return;
                Dragboard board = startDragAndDrop(TransferMode.MOVE);
                dragSourceSession=h;
                ClipboardContent payload = new ClipboardContent();
                payload.putString(h.id);
                board.setContent(payload);
                e.consume();
            });
            setOnDragOver(e -> {
                Dragboard board = e.getDragboard();
                if (!isEmpty() && e.getGestureSource() instanceof SessionCell
                        && board.hasString()&&dragSourceSession!=null&&dragSourceSession!=h
                        &&dragSourceSession.workspaceName.equals(h.workspaceName)
                        &&dragSourceSession.session.pinned==h.session.pinned) {
                    e.acceptTransferModes(TransferMode.MOVE);
                }
                e.consume();
            });
            setOnDragEntered(e -> {
                if (e.getGestureSource() instanceof SessionCell && e.getDragboard().hasString()
                        &&dragSourceSession!=null&&dragSourceSession!=h&&dragSourceSession.workspaceName.equals(h.workspaceName)
                        &&dragSourceSession.session.pinned==h.session.pinned
                        && !getStyleClass().contains("session-drop-target")) {
                    getStyleClass().add("session-drop-target");
                }
            });
            setOnDragExited(e -> getStyleClass().remove("session-drop-target"));
            setOnDragDropped(e -> {
                SessionHandle source = dragSourceSession;
                boolean moved = manager.reorderSession(source, h, e.getY() < getHeight() / 2);
                e.setDropCompleted(moved);
                if (moved) refresh();
                getStyleClass().remove("session-drop-target");
                e.consume();
            });
            setOnDragDone(e->{dragSourceSession=null;ignoreClickUntil=System.nanoTime()+250000000L;e.consume();});
        }
    }

    /** 重命名弹窗（复用原右键菜单逻辑） */
    private void doRename(SessionHandle h) {
        TextInputDialog d = new TextInputDialog(h.title);
        d.setTitle("重命名会话");
        d.setHeaderText("输入新标题");
        d.getDialogPane().setGraphic(null); // 去掉叹号圆圈图标（同需求 6 精简处理）
        Theme.style(d); // 弹窗深色
        d.showAndWait().ifPresent(t -> manager.renameSession(h, t));
    }

    /** 删除会话：点击 ✕ 直接删除，不再弹窗确认（需求变更） */
    private void doDelete(SessionHandle h) {
        manager.deleteSession(h);
        onDeleted.accept(h); // 页签联动清理（MainWindow.removeTabById）
        refresh();
    }

    /** 最后一条非 TOOL 消息的创建时间戳（毫秒；无消息/全 TOOL/旧数据 → 0） */
    private long lastMessageTs(SessionHandle h) {
        if (!h.isLoaded()) return h.listMessageTs;
        if (h.session == null || h.session.messages == null) return 0L;
        List<Message> msgs = new ArrayList<Message>(h.session.messages); // 防御性拷贝（同 lastSummary）
        for (int i = msgs.size() - 1; i >= 0; i--) {
            Message m = msgs.get(i);
            if (m.role == Message.Role.TOOL) continue;
            return m.ts;
        }
        return 0L;
    }

    /** 摘要：最后一条非 TOOL 角色且非空 content 的消息，前 40 字；无消息/全 TOOL/空 content → null（不显示行） */
    private String lastSummary(SessionHandle h) {
        if (!h.isLoaded()) return h.listSummary;
        if (h.session == null || h.session.messages == null) return null;
        // 防御性拷贝：FX 线程遍历时 agent 工作线程可能正在写 messages（普通 ArrayList 非线程安全）
        List<Message> msgs = new ArrayList<Message>(h.session.messages);
        for (int i = msgs.size() - 1; i >= 0; i--) {
            Message m = msgs.get(i);
            if (m.role == Message.Role.TOOL) continue;
            if (m.content == null || m.content.trim().isEmpty()) continue;
            String text = m.content.replace('\n', ' ').replace('\r', ' ').trim();
            return text.length() > 40 ? text.substring(0, 40) + "..." : text;
        }
        return null;
    }
}
