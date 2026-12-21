package com.minion.gui;

import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.agent.TaskState;
import com.minion.core.config.ModelConfig;
import com.minion.core.context.ContextBudget;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.geometry.HPos;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import java.util.*;

/** An explicitly scoped, non-modal view; polling never traverses live LLM messages. */
public final class TaskDashboard {
    private final SessionManager manager;
    private final SessionHandle handle;
    private final Stage stage=new Stage();
    private final TextArea task=area(), budget=area(), board=area();
    private final TextField stopId=new TextField();
    private final Label feedback=new Label();
    private final TableView<TaskState.Child> agents=new TableView<TaskState.Child>();
    private final ListView<String> queue=new ListView<String>();
    private final Timeline timer;
    /** WP20：清单事件 → FX 线程合并刷新 */
    private final TaskBoardRefresh pump;
    private final SessionManager.Listener boardListener;
    private TeamBoardView teamBoard;
    private List<SessionHandle.QueuedMessage> queued=Collections.emptyList();
    /** 外壳（路线图 T13）：无边框窗口 + 左侧四项导航 + 内层页签 */
    private DashboardShell shell;
    private final HBox taskMetrics=new HBox(8),agentMetrics=new HBox(8),contextMetrics=new HBox(8);
    private final FlowPane evidenceBadges=new FlowPane(6,4),agentBadges=new FlowPane(6,4);
    /** WP21：这一轮怎么停的 / 正在为什么续接（已暂停：原因 · 怎么继续；正在继续：原因（第 n 次）；额度提示）。没有内容时不占位 */
    private final Label exitNote=new Label();
    /** 上下文构成条：四类各一列，宽度按占比 */
    private final GridPane shareBar=new GridPane();
    private final HBox shareLegend=new HBox(12);
    private String taskSignature="",agentSignature="",contextSignature="";
    private volatile int projectMemoryPending,globalMemoryPending;
    private volatile String projectMemorySignature,globalMemorySignature;
    private final java.util.concurrent.atomic.AtomicBoolean memoryCountsLoading=new java.util.concurrent.atomic.AtomicBoolean();

    public TaskDashboard(Stage owner,SessionManager manager,SessionHandle handle) {
        this.manager=manager; this.handle=handle;
        agents.getStyleClass().add("agents-table");
        board.getStyleClass().add("board-ledger");
        feedback.getStyleClass().add("dashboard-feedback");
        exitNote.setWrapText(true);exitNote.getStyleClass().add("dashboard-exit-note");
        stage.initOwner(owner); stage.initStyle(StageStyle.UNDECORATED);
        stage.setMinWidth(900);stage.setMinHeight(600);
        // 四个面板收敛原来的 10 个页签（结构见 PANEL_TABS）：每个 pane 的构造方法原样搬入，功能一项不少
        DashboardShell.Panel[] panels=new DashboardShell.Panel[PANEL_TABS.length];
        for(int i=0;i<panels.length;i++) {
            Tab[] tabs=new Tab[PANEL_TABS[i].length-1];
            for(int j=0;j<tabs.length;j++)tabs[j]=tab(PANEL_TABS[i][j+1],pane(PANEL_TABS[i][j+1]));
            panels[i]=new DashboardShell.Panel(PANEL_TABS[i][0],statusOf(i),tabs);
        }
        shell=new DashboardShell(stage,"任务面板 — "+(handle.title==null?handle.id:handle.title),feedback,() -> stage.close(),panels);
        Theme.apply(shell.frame(), Theme.activeId());
        Scene scene=new Scene(shell.frame(),1040,720); scene.getStylesheets().addAll(Theme.STYLESHEET,Theme.WORKBENCH); stage.setScene(scene);
        timer=new Timeline(new KeyFrame(Duration.seconds(1),e -> refresh())); timer.setCycleCount(Timeline.INDEFINITE);
        // WP20 §9.4.4：清单事件一到就在 FX 线程合并刷新，不等下一次 1 秒 tick（轮询保留，兜底子任务状态与后台输出）；
        // 监听跟着窗口的生命周期走：窗口关掉就摘掉，旧会话的事件不再送到已销毁的面板
        pump=new TaskBoardRefresh(TaskStrip::onFx, source -> source == handle, this::refreshBoard);
        boardListener=new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
            @Override public void onSessionDeleted(SessionHandle h) { if(h == handle) pump.invalidate(); }
            @Override public void onTaskBoardChanged(SessionHandle h, TaskBoardEvent event) { pump.offer(h, event); }
        };
        manager.addListener(boardListener);
        stage.setOnHidden(e -> {
            timer.stop();
            manager.removeListener(boardListener);
            pump.stop();
            if(teamBoard!=null)teamBoard.dispose();
        }); refresh();
    }
    public void show() { stage.show(); timer.play(); pump.invalidate(); }
    /** 供布局测试：外壳（导航列与各面板）。不显示窗口 */
    DashboardShell shell() { return shell; }

    /** 四个面板与各自的内层页签（纯数据，布局测试据此核对 10 个原页签一项不少、不重复） */
    static final String[][] PANEL_TABS={
            {"任务与验收","主任务与断点","任务/后台看板","待执行队列"},
            {"多 Agent 协同","子 Agent","团队协作","多Agent只读复核"},
            {"上下文与记忆","上下文预算","记忆解释","旁支提问"},
            {"门禁审计与自动化","Hooks","可靠执行工作台"}};

    /** 页签标题 → 原来的 pane（构造方法未改） */
    private Node pane(String title) {
        switch(title) {
            case "主任务与断点": return taskPane();
            case "任务/后台看板": return boardPane();
            case "待执行队列": return queuePane();
            case "子 Agent": return agentsPane();
            case "团队协作":
                teamBoard=new TeamBoardView(manager,handle);
                return teamBoard;
            case "多Agent只读复核": return reviewPane();
            case "上下文预算": return contextPane();
            case "记忆解释": return new ProjectMemoryPane(stage,manager,handle);
            case "旁支提问": return sidePane();
            case "Hooks": return new SessionHooksPane(stage,manager,handle);
            default: return new ReliabilityPanel(stage,manager,handle);
        }
    }

    /** 各面板顶部状态区：任务与验收 / 多 Agent 协同 / 上下文与记忆有，门禁审计与自动化没有（内容本身就是表格） */
    private Pane statusOf(int panel) {
        if(panel==0) return statusArea("dashboard-status",taskMetrics,evidenceBadges,exitNote);
        if(panel==1) return statusArea("dashboard-status",agentMetrics,agentBadges);
        if(panel==2) return statusArea("dashboard-status",contextMetrics,shareBar,shareLegend);
        return null;
    }

    private static VBox statusArea(String style,Node... rows) {
        VBox box=new VBox(8);
        box.getStyleClass().add(style);
        for(Node row:rows)box.getChildren().add(row);
        return box;
    }

    /** 把一组指标卡换成本次的取值；没变就不动节点（每秒刷新，避免无谓重绘） */
    private static void fillMetrics(HBox box,List<DashboardModel.Metric> metrics,String signature) {
        if(signature.equals(box.getUserData()))return;
        box.setUserData(signature);
        box.getChildren().clear();
        for(DashboardModel.Metric metric:metrics) {
            VBox card=new VBox(1);
            card.getStyleClass().add("dashboard-metric");
            Label name=new Label(metric.label);
            name.getStyleClass().add("dashboard-metric-name");
            Label value=new Label(metric.value);
            value.getStyleClass().add("dashboard-metric-value");
            card.getChildren().addAll(name,value);
            Tooltip.install(card,new Tooltip(metric.label+"：" +metric.value));
            box.getChildren().add(card);
        }
    }

    /** 把一组徽章换成本次的内容；配色沿用既有的 agent-status-* 徽标 */
    private static void fillBadges(FlowPane box,List<DashboardModel.Badge> badges,String signature) {
        if(signature.equals(box.getUserData()))return;
        box.setUserData(signature);
        box.getChildren().clear();
        for(DashboardModel.Badge badge:badges) {
            Label chip=new Label(badge.text);
            chip.getStyleClass().addAll("agent-status-chip",badge.styleClass);
            chip.setMaxWidth(260);
            Tooltip.install(chip,new Tooltip(badge.detail));
            box.getChildren().add(chip);
        }
    }

    /** 上下文构成条：四类各一列（强调蓝 / 成功绿 / 工具紫 / 警告琥珀，与进度环悬停明细同色） */
    private void fillShares(double[] shares,String[] labels) {
        StringBuilder signature=new StringBuilder();
        for(double share:shares)signature.append(DashboardModel.percent(share)).append('|');
        if(signature.toString().equals(shareBar.getUserData()))return;
        shareBar.setUserData(signature.toString());
        shareBar.getColumnConstraints().clear();
        shareBar.getChildren().clear();
        shareLegend.getChildren().clear();
        for(int i=0;i<shares.length;i++) {
            ColumnConstraints column=new ColumnConstraints();
            column.setPercentWidth(Math.max(0.5,shares[i]*100));   // 有内容就至少露一条边，占比再小也看得见
            column.setHgrow(Priority.ALWAYS);
            shareBar.getColumnConstraints().add(column);
            Region cell=new Region();
            cell.getStyleClass().addAll("dashboard-share","dashboard-share-"+i);
            cell.setMinHeight(8);
            cell.setMaxHeight(8);
            GridPane.setHgrow(cell,Priority.ALWAYS);
            cell.setMaxWidth(Double.MAX_VALUE);
            shareBar.add(cell,i,0);
            Label legend=new Label(labels[i]+" "+DashboardModel.percent(shares[i]));
            legend.getStyleClass().addAll("dashboard-legend","dashboard-share-text-"+i);
            shareLegend.getChildren().add(legend);
        }
    }

    /** 只刷新当前可见面板的状态区（每秒一次，其它面板不重绘） */
    private void refreshStatus() {
        TaskState state=handle.session.taskState;
        if(shell.selected()==0) {
            List<DashboardModel.Metric> metrics=Arrays.asList(DashboardModel.taskMetrics(state,handle.running,System.currentTimeMillis()));
            List<DashboardModel.Badge> badges=DashboardModel.evidenceBadges(state,12);
            // WP21 §10.6：已暂停：原因 / 怎么继续；正在继续：原因（第 n 次）；额度提示（取数是 DashboardModel 里的纯函数）
            String exit=DashboardModel.exitLine(state,handle.running);
            StringBuilder signature=new StringBuilder();
            for(DashboardModel.Metric metric:metrics)signature.append(metric.value).append('|');
            for(DashboardModel.Badge badge:badges)signature.append(badge.text).append('|');
            signature.append(exit);
            taskSignature=signature.toString();
            fillMetrics(taskMetrics,metrics,taskSignature);
            fillBadges(evidenceBadges,badges,taskSignature);
            if(!exit.equals(exitNote.getUserData())) {
                exitNote.setUserData(exit);exitNote.setText(exit);
                exitNote.setManaged(!exit.isEmpty());exitNote.setVisible(!exit.isEmpty());
            }
            if(evidenceBadges.getChildren().isEmpty()) {
                Label none=new Label("还没有证据：工具回执与断点登记后会出现在这里");
                none.getStyleClass().add("dashboard-empty");
                evidenceBadges.getChildren().add(none);
            }
        } else if(shell.selected()==1) {
            List<TaskState.Child> children=handle.session.taskState.childRows(64);
            fillMetrics(agentMetrics,Arrays.asList(
                    new DashboardModel.Metric("运行中 / 总数",DashboardModel.agentSummary(children)),
                    new DashboardModel.Metric("子 Agent 登记",String.valueOf(state.children.size()))),DashboardModel.agentSummary(children));
            fillBadges(agentBadges,DashboardModel.agentBadges(children),DashboardModel.agentSummary(children)+children.size());
            if(agentBadges.getChildren().isEmpty()) {
                Label none=new Label("这一轮还没有派发子 Agent");
                none.getStyleClass().add("dashboard-empty");
                agentBadges.getChildren().add(none);
            }
        } else if(shell.selected()==2&&handle.loop!=null) {
            try {   // 模型线程可能正在改历史（消息读的是快照）：这一拍算不出来就等下一拍
                long max=handle.loop.contextManager().maxTokens();
                ContextBudget.Estimate estimate=
                        ContextBudget.estimate(handle.loop.session().messagesSnapshot(),handle.loop.registry().schemas());
                long used=estimate.total();
                refreshMemoryCounts();
                contextSignature=used+"/"+max+"/"+projectMemoryPending+"/"+globalMemoryPending;
                fillMetrics(contextMetrics,Arrays.asList(
                        new DashboardModel.Metric("上下文占用",DashboardModel.percent(DashboardModel.contextUsed(used,max))),
                        new DashboardModel.Metric("已用 / 安全窗口",used+" / "+max),
                        new DashboardModel.Metric("项目待核验",projectMemoryPending+" 条"),
                        new DashboardModel.Metric("全局待核验",globalMemoryPending+" 条")),contextSignature);
                fillShares(DashboardModel.contextShares(estimate),com.minion.gui.input.ContextBreakdown.LABELS);
            } catch(RuntimeException historyChanging) { /* 下一拍再算 */ }
        }
    }

    private void refreshMemoryCounts(){
        try{
            final com.minion.core.context.ProjectMemoryStore projectStore=new com.minion.core.context.ProjectMemoryStore(
                    java.nio.file.Paths.get(handle.loop.workspace().workDir()));
            final com.minion.core.context.ProjectMemoryStore globalStore=com.minion.core.context.ProjectMemoryStore.global(manager.globalMemoryRoot());
            final String projectSignature=projectStore.storageSignature(),globalSignature=globalStore.storageSignature();
            if(projectSignature.equals(projectMemorySignature)&&globalSignature.equals(globalMemorySignature))return;
            if(!memoryCountsLoading.compareAndSet(false,true))return;
            if(manager.background(()->{
                try{
                    final int project=ProjectMemoryPane.pendingCount(projectStore.list());
                    final int global=ProjectMemoryPane.pendingCount(globalStore.list());
                    Platform.runLater(()->{projectMemoryPending=project;globalMemoryPending=global;memoryCountsLoading.set(false);});
                }catch(Exception unavailable){Platform.runLater(()->memoryCountsLoading.set(false));}
            })){projectMemorySignature=projectSignature;globalMemorySignature=globalSignature;}
            else memoryCountsLoading.set(false);
        }catch(Exception unavailable){memoryCountsLoading.set(false);}
    }

    /** §10.6/§10.7 任务/后台面板：共用可视化模型只读快照（变更走 TaskV2/TodoWrite/TaskStop 工具） */
    private VBox boardPane() {
        stopId.setPromptText("后台任务 id（任务/后台 段第一列）");
        Button refresh=button("刷新",() -> refreshBoard());
        Button stop=button("停止后台任务",() -> {
            String id=stopId.getText().trim();
            if(id.isEmpty()) { feedback.setText("先填后台任务 id"); return; }
            feedback.setText(manager.stopBackgroundTask(handle.id,id));
            refreshBoard();
        });
        Label note=new Label("面板只读——所有变更经 TaskV2/TodoWrite/TaskStop 工具串行提交；每秒自动刷新（含实时输出尾部与进程树停止）");
        note.setWrapText(true);
        VBox box=new VBox(8,note,new HBox(8,refresh,stopId,stop),board);
        VBox.setVgrow(board,Priority.ALWAYS);
        return box;
    }

    private void refreshBoard() {
        com.minion.core.agent.RuntimeJobRegistry jobs=manager.backgroundRegistryOf(handle.id);
        com.minion.core.agent.Session session=handle.session;
        // WP20 §9.4.8：面板与 TodoRead、/tasks、SDK 事件读同一份清单（带清单版本）
        setIfChanged(board, com.minion.core.agent.TaskBoardModel.render(
                com.minion.core.agent.TaskBoardModel.snapshot(session,jobs),
                com.minion.core.agent.TaskBoardModel.reconciliation(session),
                com.minion.core.agent.TaskBoardModel.listVersion(session)));
    }
    private static TextArea area() { TextArea a=new TextArea(); a.setEditable(false); a.setWrapText(true); return a; }
    private static Tab tab(String title,javafx.scene.Node body) { Tab t=new Tab(title,body); t.setClosable(false); return t; }
    private Button button(String text,Runnable action) { Button b=new Button(text); b.setOnAction(e -> {
        try { action.run(); } catch(Exception ex) { feedback.setText(ex.getMessage()); }
    }); return b; }
    private VBox taskPane() {
        Button verify=button("核验断点文件",() -> {
            feedback.setText("正在核验文件哈希…");
            manager.background(() -> {
                String result=handle.loop.authorizedCheckpointStatus();
                Platform.runLater(() -> {
                    feedback.setText("核验完成；哈希一致不代表业务结论正确");
                    if(!stage.isShowing()) return;
                    Alert a=new Alert(Alert.AlertType.INFORMATION); a.initOwner(stage); Theme.style(a); a.setHeaderText("断点文件核验");
                    TextArea output=area(); output.setText(result); output.setPrefSize(700,400); a.getDialogPane().setContent(output); a.show();
                });
            });
        });
        VBox body=new VBox(10,new Label("暂停保留记录；恢复时核对断点，不重新派发整个任务。"),
                new HBox(8,button("暂停主任务",() -> manager.stop(handle)),button("继续主任务",() -> {
                    if(handle.running) { feedback.setText("任务正在运行"); return; }
                    manager.send(handle,"继续未完成的任务");
                }),verify),task); VBox.setVgrow(task,Priority.ALWAYS); return body;
    }
    private void column(String label,java.util.function.Function<TaskState.Child,String> value,int width) {
        TableColumn<TaskState.Child,String> c=new TableColumn<TaskState.Child,String>(label);
        c.setCellValueFactory(v -> new ReadOnlyStringWrapper(value.apply(v.getValue()))); c.setPrefWidth(width); agents.getColumns().add(c);
    }
    private TaskState.Child selected() { TaskState.Child c=agents.getSelectionModel().getSelectedItem(); if(c==null) throw new IllegalArgumentException("请先选择子Agent"); return c; }
    private VBox agentsPane() {
        final com.minion.core.agent.OutputMerge.Plan[] mergePlan=new com.minion.core.agent.OutputMerge.Plan[1];
        final String[] mergeChild=new String[1];
        final long[] previewRequest={0}, previewRevision={0};
        column("ID",c -> c.id.substring(0,Math.min(8,c.id.length())),75);
        column("分工",c -> c.assignment,200);
        TableColumn<TaskState.Child,String> status=new TableColumn<TaskState.Child,String>("状态");
        status.setCellValueFactory(v -> new ReadOnlyStringWrapper(v.getValue().status));
        status.setPrefWidth(160);
        status.setCellFactory(col -> new TableCell<TaskState.Child,String>() {
            private final Label chip=new Label();
            { chip.getStyleClass().add("agent-status-chip"); }
            @Override protected void updateItem(String s,boolean empty) {
                super.updateItem(s,empty);
                if(empty||s==null) { setGraphic(null); return; }
                chip.setText(TaskStrip.zhStatus(s));
                chip.getStyleClass().removeAll("agent-status-running","agent-status-done","agent-status-failed","agent-status-other");
                chip.getStyleClass().add(statusClass(s));
                setGraphic(chip);
            }
        });
        agents.getColumns().add(status);
        column("模式 / 模型",c -> c.mode+" / "+(c.model==null||c.model.trim().isEmpty()?"inherit":c.model)
                +(c.modelTier==null||"inherit".equalsIgnoreCase(c.modelTier)?"":" · "+c.modelTier),175);
        column("上下文",c -> c.contextTokens+" / "+c.maxContextTokens,115);
        column("累计 in / out",c -> c.inputTokens+" / "+c.outputTokens+(c.usageEstimated?" (估算)":""),150);
        ComboBox<String> mode=new ComboBox<String>(FXCollections.observableArrayList("worker","explore")); mode.setValue(handle.session.subAgentMode);
        TextField tools=new TextField(handle.session.subAgentTools); tools.setPromptText("白名单，逗号分隔；留空=模式默认工具"); HBox.setHgrow(tools,Priority.ALWAYS);
        Button save=button("保存默认分工设置",() -> {
            manager.configureAgentDefaults(handle,null,mode.getValue(),tools.getText());
            feedback.setText("子Agent模型强制跟随主会话；模式和权限仅影响之后创建的子Agent");
        });
        Button review=button("只读复核说明",() -> {
            feedback.setText("请在多Agent只读复核页检查 attempt/revision/证据；本页不提升完成状态，也不刷新历史验收。");
        });
        Button record=button("查看记录摘要",() -> {
            TaskState.Child c=selected(); Alert dialog=new Alert(Alert.AlertType.INFORMATION);
            dialog.initOwner(stage); Theme.style(dialog); dialog.setTitle("子Agent记录"); dialog.setHeaderText(c.assignment);
            TextArea text=area(); text.setText("ID: "+c.id+"\n完整JSON记录: "+c.transcript+"\n\n[有界节选；不是完整记录或验收证明]\n"+c.result); text.setPrefSize(650,350);
            dialog.getDialogPane().setContent(text); dialog.show();
        });
        VBox body=new VBox(10,new Label("子Agent只使用主会话模型，不可单独指定。explore=只读探索；worker=允许获批工具。恢复只补缺项；重试开启新一轮并归档旧记录。"),
                new HBox(8,mode,tools,save),agents,new HBox(8,
                button("停止",() -> feedback.setText(manager.controlSubAgent(handle,selected().id,"stop"))),
                button("恢复",() -> feedback.setText(manager.controlSubAgent(handle,selected().id,"resume"))),
                button("重试",() -> {
                    TaskState.Child c=selected(); Alert a=new Alert(Alert.AlertType.CONFIRMATION,"重试会从分工重新开始，可能重复操作。确认已核对现有文件？",ButtonType.OK,ButtonType.CANCEL);
                    a.initOwner(stage); Theme.style(a); if(a.showAndWait().orElse(ButtonType.CANCEL)==ButtonType.OK) feedback.setText(manager.controlSubAgent(handle,c.id,"retry"));
                }),review,record,
                button("预览子Agent产物",()->{
                    if(handle.running)throw new IllegalArgumentException("先等主任务暂停/结束，避免预览期间继续改文件");TaskState.Child c=selected();
                    TextInputDialog source=new TextInputDialog();source.initOwner(stage);Theme.style(source);source.setHeaderText("填写独立输出目录内的相对文件名");String file=source.showAndWait().orElse("").trim();if(file.isEmpty())return;
                    TextInputDialog target=new TextInputDialog(file);target.initOwner(stage);Theme.style(target);target.setHeaderText("填写项目内目标相对路径");String dest=target.showAndWait().orElse("").trim();if(dest.isEmpty())return;
                    com.minion.core.agent.OutputMerge merger=new com.minion.core.agent.OutputMerge(handle.loop.workspace(),new com.minion.core.checkpoint.CheckpointStore(java.nio.file.Paths.get(handle.loop.workspace().workDir()),java.nio.file.Paths.get(handle.loop.workspace().workDir(),".minion","checkpoints",handle.id)));
                    final long request=++previewRequest[0];final long revision=handle.session.taskState.revision();
                    mergePlan[0]=null;mergeChild[0]=null;
                    manager.background(()->{try{
                        final com.minion.core.agent.OutputMerge.Plan plan=merger.inspect(c,file,dest);
                        Platform.runLater(()->{if(handle.deleted||!stage.isShowing()||request!=previewRequest[0]||revision!=handle.session.taskState.revision())return;mergePlan[0]=plan;mergeChild[0]=c.id;previewRevision[0]=revision;
                            // 路线图 T08：合并会把源文件内容写到目标，对照“目标当前内容 → 源文件”；哈希与说明放在弹窗备注里
                            com.minion.gui.DiffDialog.show(stage,"合并预览（合并后仍需主任务联合验证回执）",
                                    "目标："+plan.target,"合并后（源文件）："+plan.source,
                                    ()->java.nio.file.Files.isRegularFile(plan.target)?java.nio.file.Files.readAllBytes(plan.target):new byte[0],
                                    ()->java.nio.file.Files.readAllBytes(plan.source),plan.preview,null);});
                    }catch(Exception ex){Platform.runLater(()->feedback.setText("预览失败："+ex.getMessage()));}});

                }),button("合并已预览产物",()->{
                    if(handle.running)throw new IllegalArgumentException("先暂停主任务");TaskState.Child c=selected();if(mergePlan[0]==null||!c.id.equals(mergeChild[0]))throw new IllegalArgumentException("先预览该子Agent的产物");
                    final com.minion.core.agent.OutputMerge.Plan plan=mergePlan[0];final long revision=previewRevision[0];
                    Alert approve=new Alert(Alert.AlertType.CONFIRMATION,"确认合并："+plan.source+" → "+plan.target+"？系统会重新检查版本并建立检查点。",ButtonType.OK,ButtonType.CANCEL);approve.initOwner(stage);Theme.style(approve);
                    if(approve.showAndWait().orElse(ButtonType.CANCEL)!=ButtonType.OK)return;
                    mergePlan[0]=null;manager.background(()->{try{if(handle.deleted||handle.running||revision!=handle.session.taskState.revision())throw new IllegalStateException("会话/任务修订已变更，必须重新预览");String result=new com.minion.core.agent.OutputMerge(handle.loop.workspace(),new com.minion.core.checkpoint.CheckpointStore(java.nio.file.Paths.get(handle.loop.workspace().workDir()),java.nio.file.Paths.get(handle.loop.workspace().workDir(),".minion","checkpoints",handle.id))).apply(plan,handle.session.taskState);Platform.runLater(()->feedback.setText(result));}catch(Exception ex){Platform.runLater(()->feedback.setText("合并失败："+ex.getMessage()));}});
                }))); VBox.setVgrow(agents,Priority.ALWAYS); return body;
    }
    private VBox reviewPane() {
        TextArea out=area(); Button read=button("刷新只读复核快照",()->manager.background(()->{
            String report=AgentReviewReport.render(handle.session.taskState,handle.loop.workspace().workDir());
            Platform.runLater(()->{if(!handle.deleted)out.setText(report);});
        }));
        VBox box=new VBox(8,new Label("不会登记完成、刷新旧验收或核对文件。缺少 attempt/revision 标为未知。"),read,out);
        VBox.setVgrow(out,Priority.ALWAYS);return box;
    }
    private ComboBox<String> models(boolean inherit) {
        ComboBox<String> result=new ComboBox<String>(); if(inherit) result.getItems().add("跟随主模型");
        for(ModelConfig m:manager.models().list()) result.getItems().add(m.displayName);
        result.setValue(inherit?"跟随主模型":manager.modelForSession(handle).displayName); return result;
    }
    private VBox contextPane() {
        ComboBox<String> profile=new ComboBox<String>(FXCollections.observableArrayList("balanced","compact")); profile.setValue(handle.session.contextProfile);
        TextField window=new TextField(String.valueOf(handle.session.preferredContextLimit)); window.setPrefWidth(140);
        Button save=button("保存",() -> {
            manager.configureContext(handle,profile.getValue(),Integer.parseInt(window.getText().trim()));
            feedback.setText("设置已保存；当前自动压缩线 " + handle.loop.contextManager().autoCompressAtTokens()
                    + " token。手动安全窗口是上限，不是压缩线；服务端实际限制仍需实测");
        });
        Label modelCompression=new Label("自动压缩点按模型配置：设置 → 模型 → 修改 → 自动压缩点 (token)（留空 = 默认 150K）。\n本会话安全窗口是上限，不是压缩线：要按模型的自动压缩点走，这里应设为0（自动）。旧会话若学到更低窗口，请先核对服务端能力，再重置。/compact仍可手动使用。");
        modelCompression.setWrapText(true);
        // 说明文字允许被挤窄：中文整句没有空格，光设 wrapText 时最小宽度仍是整句宽度
        modelCompression.setMinWidth(0); modelCompression.setMaxWidth(Double.MAX_VALUE);
        // 控件用 FlowPane：面板变窄时自动换行，不把整页的首选宽度撑大
        FlowPane controls=new FlowPane(8,8,new Label("请求策略"),profile,new Label("本会话安全窗口"),window,save,button("重置学到的窗口",() -> {
            Alert a=new Alert(Alert.AlertType.CONFIRMATION,"只有确认服务端窗口已增加时才重置，以免再次超限。继续？",ButtonType.OK,ButtonType.CANCEL);
            a.initOwner(stage); Theme.style(a); if(a.showAndWait().orElse(ButtonType.CANCEL)==ButtonType.OK) { manager.resetObservedContext(handle); feedback.setText("已清除会话实测安全窗口，将按本会话设置重新判断"); }
        }));
        controls.setColumnHalignment(HPos.LEFT);
        VBox body=new VBox(10,wrapped("balanced=均衡，compact=节省工具输出/旧思考。安全窗口0=自动；不能超过模型配置窗口。"),modelCompression,controls,budget);
        VBox.setVgrow(budget,Priority.ALWAYS); return body;
    }
    /** 面板里的整段说明：可换行，也可被挤窄（否则会把左侧导航列挤窄） */
    private static Label wrapped(String text) {
        Label label=new Label(text); label.setWrapText(true);
        label.setMinWidth(0); label.setMaxWidth(Double.MAX_VALUE); return label;
    }
    private VBox queuePane() {
        VBox body=new VBox(10,new Label("等待主任务成功完成后顺序作为新任务发送；失败/暂停时保留，不自动串到旧任务。"),queue,
                button("编辑所选",() -> {
                    int index=queue.getSelectionModel().getSelectedIndex();if(index<0)throw new IllegalArgumentException("请选择条目");
                    com.minion.gui.dialog.QueueEditor.show(stage,manager,handle,queued.get(index));refresh();
                }),
                button("取消所选",() -> {
                    int index=queue.getSelectionModel().getSelectedIndex(); if(index<0) throw new IllegalArgumentException("请选择任务");
                    manager.cancelQueuedTask(handle,queued.get(index));
                })); VBox.setVgrow(queue,Priority.ALWAYS); return body;
    }
    private VBox sidePane() {
        TextArea question=new TextArea(); question.setWrapText(true); question.setPrefRowCount(3); question.setPromptText("仅问答，不执行工具，不改变主任务");
        TextArea answer=area(); ComboBox<String> model=models(false); ListView<SessionManager.SideQuestion> history=new ListView<SessionManager.SideQuestion>(); history.setPrefHeight(110);
        history.setCellFactory(list -> new ListCell<SessionManager.SideQuestion>() { protected void updateItem(SessionManager.SideQuestion q,boolean empty) { super.updateItem(q,empty); setText(empty||q==null?null:q.question); } });
        Runnable reload=() -> manager.background(() -> { List<SessionManager.SideQuestion> items=manager.sideQuestionHistory(handle); Platform.runLater(() -> history.setItems(FXCollections.observableArrayList(items))); });
        history.getSelectionModel().selectedItemProperty().addListener((obs,old,q) -> { if(q!=null) answer.setText(q.answer+"\n\n记录: "+q.record); });
        Button ask=new Button("单独提问"); ask.setOnAction(e -> {
            try { ask.setDisable(true); answer.setText("旁支模型正在回答，不影响主任务…");
                manager.askSideQuestion(handle,question.getText(),model.getValue(),q -> Platform.runLater(() -> { answer.setText(q.answer+"\n\n记录: "+q.record); ask.setDisable(false); reload.run(); }));
            } catch(Exception ex) { ask.setDisable(false); feedback.setText(ex.getMessage()); }
        });
        reload.run(); VBox body=new VBox(10,new Label("只携带最多6000字符的任务背景；没有文件访问，也不注入主任务历史。回答单独落盘。"),
                question,new HBox(8,model,ask,button("刷新提问历史",reload)),answer,history); VBox.setVgrow(answer,Priority.ALWAYS); return body;
    }
    private static void setIfChanged(TextArea area,String value) { if(!area.getText().equals(value)) { double scroll=area.getScrollTop(); area.setText(value); area.setScrollTop(scroll); } }
    private void refresh() {
        if(handle.deleted) { stage.close(); return; }
        refreshBoard();
        setIfChanged(task,"执行状态: "+(handle.running?"运行中":"空闲/暂停")+handle.session.taskState.render(null));
        com.minion.core.context.ContextManager cm=handle.loop.contextManager();
        String live="当前实时设置：配置窗口 " + cm.configuredMaxTokens() + "；安全窗口 " + cm.maxTokens()
                + "；自动压缩线 " + cm.autoCompressAtTokens() + "\n手动安全上限："
                + (handle.session.preferredContextLimit==0?"自动":handle.session.preferredContextLimit)
                + "；已学到的安全上限：" + (handle.session.observedContextLimit==0?"无":handle.session.observedContextLimit)
                + "\n\n最近一次模型请求快照（可能早于上方实时设置）：\n";
        setIfChanged(budget,live+handle.loop.contextBudget());
        String selected=agents.getSelectionModel().getSelectedItem()==null?null:agents.getSelectionModel().getSelectedItem().id;
        agents.setItems(FXCollections.observableArrayList(runningFirst(handle.session.taskState.childRows(64))));
        if(selected!=null) for(TaskState.Child c:agents.getItems()) if(selected.equals(c.id)) agents.getSelectionModel().select(c);
        List<SessionHandle.QueuedMessage> latest=handle.queuedSnapshot();
        if(!sameQueue(latest,queued)) { queued=latest; List<String> lines=new ArrayList<String>(); for(SessionHandle.QueuedMessage q:queued) lines.add((q.guidance?"[待引导/新任务] ":"")+q.text); queue.setItems(FXCollections.observableArrayList(lines)); }
        refreshStatus();
    }
    /** I3：运行中子Agent置顶；稳定排序，同秩内保持台账顺序 */
    static List<TaskState.Child> runningFirst(List<TaskState.Child> rows) {
        List<TaskState.Child> out=new ArrayList<TaskState.Child>(rows);
        out.sort((a,b) -> Integer.compare(statusRank(a),statusRank(b)));
        return out;
    }
    static int statusRank(TaskState.Child c) { return "running".equals(c.status)||"RUNNING".equals(c.status)?0:1; }
    /** I3：状态徽标配色类；中文文案复用 TaskStrip.zhStatus，避免两处漂移 */
    static String statusClass(String s) {
        if ("running".equals(s)||"RUNNING".equals(s)) return "agent-status-running";
        if ("completed".equals(s)||"COMPLETED".equals(s)||"reviewed".equals(s)||"validated".equals(s)) return "agent-status-done";
        if ("failed_or_interrupted".equals(s)||"FAILED".equals(s)||"merge_failed_needs_review".equals(s)) return "agent-status-failed";
        return "agent-status-other";
    }
    private static boolean sameQueue(List<SessionHandle.QueuedMessage> a,List<SessionHandle.QueuedMessage> b) {
        if(a.size()!=b.size()) return false; for(int i=0;i<a.size();i++) if(!a.get(i).id.equals(b.get(i).id)||a.get(i).revision!=b.get(i).revision) return false; return true;
    }
}
