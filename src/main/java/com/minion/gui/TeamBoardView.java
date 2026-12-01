package com.minion.gui;

import com.minion.core.team.TeamMailbox;
import com.minion.core.team.TeamPresets;
import com.minion.core.team.TeammateRunner;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.util.Duration;

import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.*;

/** P2 Team board: local mailbox members, status, latest messages and manual lead instructions. */
public final class TeamBoardView extends VBox {
    private final SessionManager manager;
    private final SessionHandle handle;
    private final TextField team = new TextField("team1");
    private final ComboBox<String> preset = new ComboBox<String>(FXCollections.observableArrayList(TeamPresets.names()));
    private final ComboBox<String> target = new ComboBox<String>();
    private final ListView<String> members = new ListView<String>();
    private final ListView<String> messages = new ListView<String>();
    private final TextField input = new TextField();
    private final Label feedback = new Label();
    private final Timeline timer;
    private final java.util.concurrent.atomic.AtomicBoolean refreshing =
            new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean disposed;

    public TeamBoardView(SessionManager manager, SessionHandle handle) {
        this.manager = manager;
        this.handle = handle;
        getStyleClass().add("team-board");
        setSpacing(8);
        setPadding(new Insets(12));

        preset.setValue(TeamPresets.names().get(0));
        preset.setOnAction(e -> refreshTargets());
        Button start = new Button("启动团队");
        start.setOnAction(e -> {
            String result = manager.startTeamPreset(team.getText().trim(), preset.getValue());
            feedback.setText(result);
            refreshTargets();
            refresh();
        });
        Button stop = new Button("停止团队");
        stop.setOnAction(e -> {
            final String name=team.getText().trim();
            feedback.setText("正在停止团队…");
            Thread worker=new Thread(() -> {
                String result=manager.stopTeam(name);
                Platform.runLater(() -> { feedback.setText(result); refresh(); });
            },"minion-team-stop");
            worker.setDaemon(true);worker.start();
        });
        HBox controls = new HBox(8, new Label("团队"), team, new Label("预设"), preset, start, stop);
        controls.setAlignment(Pos.CENTER_LEFT);

        members.setPrefHeight(130);
        messages.setPrefHeight(300);
        target.setPrefWidth(150);
        HBox.setHgrow(input, Priority.ALWAYS);
        Button send = new Button("发送给成员");
        send.setOnAction(e -> send());
        input.setOnAction(e -> send());
        HBox sendRow = new HBox(8, new Label("发给"), target, input, send);
        sendRow.setAlignment(Pos.CENTER_LEFT);

        SplitPane split = new SplitPane(members, messages);
        split.setOrientation(javafx.geometry.Orientation.VERTICAL);
        VBox.setVgrow(split, Priority.ALWAYS);
        getChildren().addAll(controls, feedback, new Label("成员状态 / 实时邮箱"), split, sendRow);
        timer = new Timeline(new KeyFrame(Duration.seconds(1), e -> refresh()));
        timer.setCycleCount(Timeline.INDEFINITE);
        timer.play();
        refreshTargets();
        refresh();
    }

    private void refreshTargets() {
        List<String> choices=TeamPresets.workerRoles(preset.getValue());
        choices.add("*");
        target.setItems(FXCollections.observableArrayList(choices));
        if(target.getValue()==null||!choices.contains(target.getValue()))target.setValue(choices.get(0));
    }

    private void send() {
        String text = input.getText() == null ? "" : input.getText().trim();
        String to = target.getValue();
        if (text.isEmpty() || to == null) return;
        try {
            Path root = manager.teamsRoot();
            if (root == null) throw new IllegalStateException("没有活动工作区");
            new TeamMailbox(root, team.getText().trim()).send("lead", to, "text", text);
            TeammateRunner runner = manager.teamRunner();
            if (runner != null) runner.wake();
            input.clear();
            feedback.setText("已发送给 " + to);
            refresh();
        } catch (Exception e) {
            feedback.setText("发送失败: " + e.getMessage());
        }
    }

    private void refresh() {
        final String teamName = team.getText() == null ? "" : team.getText().trim();
        final TeammateRunner runner = manager.teamRunner();
        final Path root = manager.teamsRoot();
        if (root == null || teamName.isEmpty()) return;
        if (disposed || !refreshing.compareAndSet(false, true)) return;
        boolean submitted = manager.background(() -> {
            TeamSnapshot snapshot;
            try {
                List<String> rows = new ArrayList<String>();
                TeamMailbox mailbox = new TeamMailbox(root, teamName);
                Map<String, TeammateRunner.Teammate> active = runner == null
                        ? Collections.<String, TeammateRunner.Teammate>emptyMap() : runner.active(teamName);
                List<String> memberNames = mailbox.members();
                for (String member : memberNames) {
                    TeammateRunner.Teammate state = active.get(member);
                    rows.add(member + "  ·  " + (state == null ? "未启动" : state.status()));
                }
                List<TeamMailbox.Message> all = new ArrayList<TeamMailbox.Message>();
                for (String member : memberNames) all.addAll(mailbox.inboxSnapshot(member));
                Collections.sort(all, (a, b) -> Long.compare(a.time, b.time));
                int from = Math.max(0, all.size() - 80);
                List<String> lines = new ArrayList<String>();
                SimpleDateFormat format = new SimpleDateFormat("HH:mm:ss");
                for (int i = from; i < all.size(); i++) {
                    TeamMailbox.Message message = all.get(i);
                    lines.add(format.format(new Date(message.time)) + "  " + message.from + " → "
                            + message.to + "  " + message.type + ": " + message.text);
                }
                snapshot = new TeamSnapshot(rows, lines, null);
            } catch (Exception failed) {
                snapshot = new TeamSnapshot(Collections.<String>emptyList(),
                        Collections.<String>emptyList(), failed.getMessage());
            }
            final TeamSnapshot ready = snapshot;
            Platform.runLater(() -> {
                refreshing.set(false);
                if (disposed) return;
                // 内容没变就不换列表：每秒换一个新的 ObservableList 会让 ListView 重建单元格、丢掉选中与焦点
                if (!ready.members.equals(members.getItems()))
                    members.setItems(FXCollections.observableArrayList(ready.members));
                if (!ready.messages.equals(messages.getItems()))
                    messages.setItems(FXCollections.observableArrayList(ready.messages));
                if (ready.error != null) feedback.setText("团队读取失败: " + ready.error);
            });
        });
        if (!submitted) {
            refreshing.set(false);
            if (!disposed) feedback.setText("团队面板已关闭，刷新已停止");
        }
    }

    public void dispose() {
        disposed = true;
        timer.stop();
    }

    private static final class TeamSnapshot {
        final List<String> members, messages;
        final String error;
        TeamSnapshot(List<String> members, List<String> messages, String error) {
            this.members = members;
            this.messages = messages;
            this.error = error;
        }
    }
}
