package com.minion.gui;

import com.minion.core.agent.AutomationGrants;
import com.minion.core.agent.AutomationRun;
import com.minion.core.agent.CronExpr;
import com.minion.core.agent.LocalJobs;
import com.minion.core.agent.ModelProbe;
import com.minion.core.config.WorkspaceConfig;
import com.minion.gui.session.ProjectPicker;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;
import javafx.util.StringConverter;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** Offline automation manager over the existing per-conversation LocalJobs ledger. */
public final class AutomationCenter {
    /** 触发方式的下拉项，顺序即 kindIndex：每隔一段时间 / 目录文件变化 / 按 Cron 时间表 */
    private static final String[] KINDS={"每隔一段时间","目录文件变化","按 Cron 时间表"};
    /** 内网浏览器方案 BR18：编辑框里浏览器那一段说明（浏览器授权是放开浏览器工具的开关；无人值守做不到的按失败记并提示） */
    static final String BROWSER_NOTE = "浏览器：勾了「浏览器只读 / 操作」，这项任务就能用浏览器工具（Browser / BrowserAction / BrowserScreenshot）。"
            + "Chrome 没在运行（附着模式）、停在登录页或者要点危险按钮时，这一轮按失败记并提示你，不会替你登录、不会自己点。";
    private final SessionManager manager;
    private final Stage stage=new Stage();
    private final ComboBox<String> projects=new ComboBox<String>();
    private final ComboBox<SessionHandle> sessions=new ComboBox<SessionHandle>();
    private final ListView<LocalJobs.Job> list=new ListView<LocalJobs.Job>();
    private final TextArea details=new TextArea();
    private final Label notice=new Label();
    private final Button add=new Button("新建自动化"),edit=new Button("编辑"),
            toggle=new Button("启用"),remove=new Button("删除"),
            runNow=new Button("立即运行"),stopRun=new Button("停止当前运行"),results=new Button("查看结果");
    private final Timeline clock;
    private LocalJobs ledger;
    private String rendered;
    /** 有一张扩展授权确认卡在等用户点（窗口这会儿收着） */
    private boolean grantPending;

    public AutomationCenter(SessionManager manager,Window owner){
        this.manager=manager;
        if(owner!=null)stage.initOwner(owner);
        stage.setTitle("自动化 · Minion");
        Label heading=new Label("自动化");heading.getStyleClass().add("automation-heading");
        Label intro=new Label("定时运行或监听目录变动。仅在 Minion 打开时调度，不补跑关机期间的任务。");
        intro.getStyleClass().add("automation-muted");intro.setWrapText(true);
        projects.setPromptText("选择项目");sessions.setPromptText("选择绑定对话");
        projects.setConverter(projectNames());   // W14：默认工作空间显示为「默认项目」，选项里存的仍是内部名
        sessions.setConverter(new StringConverter<SessionHandle>(){
            @Override public String toString(SessionHandle h){
                if(h==null)return "";
                return (h.session.archived?"[归档] ":"")+(h.title==null||h.title.isEmpty()?"新对话":h.title)+" · "+h.id.substring(0,Math.min(8,h.id.length()));
            }
            @Override public SessionHandle fromString(String s){return null;}
        });
        projects.setMaxWidth(Double.MAX_VALUE);sessions.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(sessions,Priority.ALWAYS);
        Button refresh=new Button("刷新");
        HBox scope=new HBox(8,projects,sessions,refresh);scope.setAlignment(Pos.CENTER_LEFT);
        list.setPlaceholder(new Label("该对话没有自动化任务"));
        list.setCellFactory(v->new ListCell<LocalJobs.Job>(){
            @Override protected void updateItem(LocalJobs.Job j,boolean empty){
                super.updateItem(j,empty);setGraphic(null);setText(null);
                if(empty||j==null)return;
                Label title=new Label(title(j));title.getStyleClass().add("automation-card-title");
                title.setMaxWidth(215);
                Label meta=new Label(schedule(j)+"  ·  "+status(j));meta.getStyleClass().add("automation-muted");
                meta.setWrapText(true);meta.setMaxWidth(215);setGraphic(new VBox(4,title,meta));
            }
        });
        details.setEditable(false);details.setWrapText(true);details.setPromptText("选择一项自动化查看详情");
        SplitPane content=new SplitPane(list,details);content.setDividerPositions(.38);
        VBox.setVgrow(content,Priority.ALWAYS);
        notice.getStyleClass().add("automation-muted");notice.setWrapText(true);
        HBox actions=new HBox(8,add,edit,toggle,remove,new Separator(javafx.geometry.Orientation.VERTICAL),runNow,stopRun,results);
        add.getStyleClass().add("automation-primary");
        VBox pane=new VBox(12,heading,intro,scope,content,actions,notice);pane.getStyleClass().addAll("automation-center","minion-workbench");
        Theme.apply(pane, Theme.activeId());
        Scene scene=new Scene(pane,730,520);scene.getStylesheets().addAll(Theme.STYLESHEET,Theme.WORKBENCH);stage.setScene(scene);
        stage.setMinWidth(630);stage.setMinHeight(420);
        projects.valueProperty().addListener((o,a,b)->loadSessions(null));
        sessions.valueProperty().addListener((o,a,b)->loadLedger());
        list.getSelectionModel().selectedItemProperty().addListener((o,a,b)->showDetails());
        refresh.setOnAction(e->loadProjects(sessions.getValue()));
        add.setOnAction(e->editor(null));edit.setOnAction(e->editor(selected()));
        toggle.setOnAction(e->toggle());remove.setOnAction(e->remove());
        runNow.setOnAction(e->runNow());stopRun.setOnAction(e->stopRun());results.setOnAction(e->showResults());
        clock=new Timeline(new KeyFrame(Duration.seconds(4),e->refreshRows()));
        clock.setCycleCount(Timeline.INDEFINITE);
        stage.setOnHidden(e->clock.stop());
        showDetails();
    }
    /** 项目下拉的显示名：内部名 default 显示为「默认项目」（与侧栏一致）；下拉里选中的值仍是内部名 */
    static StringConverter<String> projectNames(){
        return new StringConverter<String>(){
            @Override public String toString(String name){return name==null?"":ProjectPicker.displayName(name);}
            @Override public String fromString(String text){return null;}
        };
    }
    public void show(){
        if(!stage.isShowing()){loadProjects(manager.currentSession());stage.show();clock.play();}
        stage.toFront();
    }
    private void loadProjects(SessionHandle preferred){
        String project=preferred!=null?preferred.workspaceName:projects.getValue();
        if(project==null)project=manager.workspaces().currentName();
        List<String> names=new ArrayList<String>();
        for(WorkspaceConfig w:manager.workspaces().list())names.add(w.workSpaceName);
        projects.getItems().setAll(names);
        projects.setValue(names.contains(project)?project:names.isEmpty()?null:names.get(0));
        loadSessions(preferred);
    }
    private void loadSessions(SessionHandle preferred){
        String project=projects.getValue();
        sessions.getItems().setAll(project==null?java.util.Collections.emptyList():manager.sessions(project,true));
        sessions.setValue(sessions.getItems().contains(preferred)?preferred:sessions.getItems().isEmpty()?null:sessions.getItems().get(0));
        loadLedger();
    }
    private void loadLedger(){
        ledger=null;rendered=null;
        SessionHandle h=sessions.getValue();
        notice.setText(h==null?"请先创建一个对话，再将自动化绑定到它。":"新增或编辑后默认停用。启用前请核对提示词、只读工具和扩展授权。");
        try{if(h!=null)ledger=manager.jobs(h);}
        catch(Exception e){notice.setText("读取失败："+e.getMessage());}
        refreshRows();
    }
    private void refreshRows(){
        if(sessions.getValue()!=null&&sessions.getValue().deleted){ledger=null;notice.setText("绑定对话已删除，请刷新选择。");}
        String now=ledger==null?"":ledger.json();
        if(now.equals(rendered))return;
        rendered=now;
        String id=selected()==null?null:selected().id;
        list.getItems().setAll(ledger==null?java.util.Collections.emptyList():ledger.snapshot());
        for(LocalJobs.Job j:list.getItems())if(j.id.equals(id)){list.getSelectionModel().select(j);break;}
        showDetails();
    }
    private LocalJobs.Job selected(){return list.getSelectionModel().getSelectedItem();}
    private void showDetails(){
        LocalJobs.Job j=selected();
        // WP14：「在跑」包括等重试——那也是一条还没结束的运行，这时不能编辑、删除或再点立即运行
        boolean active=j!=null&&("dispatched".equals(j.status)||"retry_wait".equals(j.status));
        add.setDisable(ledger==null||grantPending);edit.setDisable(j==null||active);   // 确认卡没点之前不再开第二张编辑框
        remove.setDisable(j==null||active);toggle.setDisable(j==null||active&&!j.enabled);
        toggle.setText(j!=null&&j.enabled?"暂停":"启用");
        runNow.setDisable(j==null||active||!j.enabled||grantPending);
        stopRun.setDisable(j==null||!active);
        results.setDisable(j==null||runCount(j)==0);
        details.setText(j==null?"":title(j)+"\n"+schedule(j)+"\n状态："+status(j)
                +"\n最近触发："+(j.lastRun<=0?"尚未触发":stamp(j.lastRun))
                +"\n下一次触发："+nextFire(j)
                +"\n当前运行："+currentRun(j)
                +"\n最近运行："+(runCount(j)==0?"还没有":historyText(j,5))
                +"\n工具："+String.join("、",j.allowedTools)+"\n扩展授权："+AutomationGrants.describe(j.grants)
                +(AutomationGrants.has(j.grants,AutomationGrants.DELIVER)?("（交付目录："+j.deliverDir+"）"):"")
                +"\n\n"+j.prompt);
    }
    // WP14：状态 / 下一次触发 / 当前运行 / 最近运行的说法和 Cron 工具共用一份（AutomationText）——所有运行面同一套口径
    static String nextFire(LocalJobs.Job j){return com.minion.core.agent.AutomationText.nextFire(j);}
    static String currentRun(LocalJobs.Job j){return com.minion.core.agent.AutomationText.currentRun(j);}
    static String historyText(LocalJobs.Job j,int limit){return com.minion.core.agent.AutomationText.history(j,limit);}
    private static int runCount(LocalJobs.Job j){return com.minion.core.agent.AutomationText.runCount(j);}
    private static String stamp(long at){return com.minion.core.agent.AutomationText.stamp(at);}
    /** WP14：用户点「立即运行」。认领一次手动运行并马上唤醒调度器——排在对话当前任务之后，不改定时的那一次；不假成功 */
    private void runNow(){
        SessionHandle h=sessions.getValue();LocalJobs.Job j=selected();
        if(h==null||j==null)return;
        try{
            com.minion.core.agent.AutomationRun run=manager.automationScheduler(h).runNow(j.id);
            notice.setText("已把「"+title(j)+"」交给对话队列（"+AutomationRun.triggerLabel(run.trigger)+"运行），排在当前任务之后；结局见「查看结果」。");
        }catch(Exception e){notice.setText("没能立即运行："+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));}
        refreshRows();
    }
    /** WP14：用户点「停止当前运行」。只停这一次运行；计划任务本身不动（要停用它点「暂停」） */
    private void stopRun(){
        SessionHandle h=sessions.getValue();LocalJobs.Job j=selected();
        if(h==null||j==null)return;
        try{
            com.minion.core.agent.AutomationRun cancelled=manager.automationScheduler(h).cancel(j.id,"用户在自动化窗口停止");
            notice.setText(cancelled==null?"这项任务当前没有在跑的运行。"
                    :"已停止这一次运行；计划任务本身没有变，下一次到点照常。要停用它请点「暂停」。");
        }catch(Exception e){notice.setText("没能停止："+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));}
        refreshRows();
    }
    /** WP14：「查看结果」——这项任务的运行记录（有界，新的在前）。只有状态、时间、分类和摘要，不展示正文 */
    private void showResults(){
        LocalJobs.Job j=selected();if(j==null)return;
        Alert d=new Alert(Alert.AlertType.INFORMATION,"「"+title(j)+"」的运行记录（新的在前；最多保留最近若干条）：\n\n"+historyText(j,Integer.MAX_VALUE),ButtonType.CLOSE);
        d.setTitle("自动化");d.setHeaderText("运行结果");d.initOwner(stage);d.getDialogPane().setPrefWidth(680);Theme.style(d);
        d.showAndWait();
    }
    /** 定义变了（新建 / 编辑 / 启用 / 暂停 / 删除）：让调度器马上看一眼，不等下一拍兜底轮询 */
    private void wake(SessionHandle h){
        try{if(h!=null)manager.automationScheduler(h).requestTick();}catch(Exception notAssembled){ /* 没有调度器的运行面：下一拍兜底轮询会看 */ }
    }
    private void toggle(){
        SessionHandle h=sessions.getValue();LocalJobs.Job j=selected();
        if(h==null||j==null)return;
        boolean enable=!j.enabled;
        if(enable&&!confirm("启用「"+title(j)+"」？",enableMessage(j)))return;
        try{
            manager.jobs(h).setEnabled(j.id,enable,ModelProbe.fingerprint(manager.modelForSession(h)));
            notice.setText(enable?"已启用，等待下一次触发。":"已暂停后续触发；正在执行的轮次不会被强制终止（还没派出去的重试一并取消）。");
            wake(h);
            refreshRows();
        }catch(Exception e){notice.setText("操作失败："+e.getMessage());}
    }
    private void remove(){
        SessionHandle h=sessions.getValue();LocalJobs.Job j=selected();
        if(h==null||j==null||!confirm("删除「"+title(j)+"」？","仅删除这条自动化规则，保留项目及对话历史。"))return;
        try{manager.jobs(h).deleteJob(j.id);notice.setText("已删除规则。");wake(h);refreshRows();}
        catch(Exception e){notice.setText("删除失败："+e.getMessage());}
    }
    private boolean confirm(String title,String message){
        Alert d=new Alert(Alert.AlertType.CONFIRMATION,message,ButtonType.OK,ButtonType.CANCEL);
        d.setTitle("自动化");d.setHeaderText(title);d.initOwner(stage);Theme.style(d);
        return d.showAndWait().orElse(ButtonType.CANCEL)==ButtonType.OK;
    }
    private void editor(LocalJobs.Job original){
        SessionHandle owner=sessions.getValue();
        if(owner==null||ledger==null||grantPending)return;
        LocalJobs.Job initial=original==null?new LocalJobs.Job():original;
        Dialog<ButtonType> dialog=new Dialog<ButtonType>();dialog.initOwner(stage);
        dialog.setTitle(original==null?"新建自动化":"编辑自动化");Theme.style(dialog);
        dialog.getDialogPane().getStyleClass().add("automation-center");
        dialog.getDialogPane().setPrefWidth(600);
        ButtonType save=new ButtonType("保存为停用",ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(save,ButtonType.CANCEL);
        TextField name=new TextField(initial.title==null?"":initial.title);name.setPromptText("可选，例如：每日资料巡检");
        ComboBox<String> kind=new ComboBox<String>();kind.getItems().addAll(KINDS);
        kind.getSelectionModel().select(kindIndex(initial.kind));
        TextField minutes=new TextField(Integer.toString(initial.intervalMinutes));
        TextField directory=new TextField(initial.watchDir);directory.setPromptText("项目内相对路径，如 src 或 reports");
        TextField depth=new TextField(Integer.toString(initial.watchDepth));
        TextField cron=new TextField(initial.cron==null?"":initial.cron);cron.setPromptText("分 时 日 月 周，如 0 9 * * 1-5");
        Label preview=new Label();preview.setWrapText(true);preview.getStyleClass().add("automation-muted");
        Runnable refreshPreview=()->preview.setText(cronPreview(cron.getText()));
        cron.textProperty().addListener((o,a,b)->refreshPreview.run());refreshPreview.run();
        VBox timer=new VBox(4,new Label("间隔（分钟）"),minutes);
        VBox file=new VBox(4,new Label("监听目录（项目内相对路径；文件稳定 30 秒后触发）"),directory,
                new Label("往深处看几层（1 = 只看第一层，最多 "+LocalJobs.MAX_WATCH_DEPTH+"）"),depth);
        VBox cronBox=new VBox(4,new Label("Cron 时间表（分 时 日 月 周；0 9 * * 1-5 = 周一到周五 9 点）"),cron,preview);
        Runnable visibility=()->{int i=kind.getSelectionModel().getSelectedIndex();
            timer.setVisible(i==0);timer.setManaged(i==0);file.setVisible(i==1);file.setManaged(i==1);
            cronBox.setVisible(i==2);cronBox.setManaged(i==2);};
        kind.valueProperty().addListener((o,a,b)->visibility.run());visibility.run();
        TextArea prompt=new TextArea(initial.prompt);prompt.setWrapText(true);prompt.setPrefRowCount(5);
        FlowPane tools=new FlowPane(9,6);
        List<CheckBox> checks=new ArrayList<CheckBox>();
        for(String tool:new String[]{"Read","ViewImage","Glob","Grep","Knowledge","Document","Excel"}){
            CheckBox c=new CheckBox(tool);c.setSelected(initial.allowedTools.contains(tool));checks.add(c);tools.getChildren().add(c);
        }
        // W14：扩展授权。保存前过一张确认卡（见 persist）；运行期只在代表这项任务的回合里对这几类调用放行
        FlowPane grants=new FlowPane(9,6);
        List<CheckBox> grantChecks=new ArrayList<CheckBox>();
        for(String grant:AutomationGrants.SUPPORTED){
            CheckBox c=new CheckBox(AutomationGrants.label(grant));c.setUserData(grant);
            c.setSelected(initial.grants!=null&&initial.grants.contains(grant));grantChecks.add(c);grants.getChildren().add(c);
        }
        TextField deliver=new TextField(initial.deliverDir==null?"":initial.deliverDir);deliver.setPromptText("项目内已存在的目录，如 reports");
        VBox deliverBox=new VBox(4,new Label("交付目录（必须已存在、在项目之内；文档只能写进这里）"),deliver);
        Runnable deliverVisibility=()->{boolean on=false;
            for(CheckBox c:grantChecks)if(c.isSelected()&&AutomationGrants.DELIVER.equals(c.getUserData()))on=true;
            deliverBox.setVisible(on);deliverBox.setManaged(on);};
        for(CheckBox c:grantChecks)c.selectedProperty().addListener((o,a,b)->deliverVisibility.run());deliverVisibility.run();
        Label grantNote=new Label("扩展授权只对这项任务有效。保存时会在主窗口出一张确认卡，列出授了什么；启用后它无人值守运行，这几类调用不再逐次确认。");
        grantNote.setWrapText(true);grantNote.getStyleClass().add("automation-muted");
        // 内网浏览器方案 BR18：浏览器授权是放开浏览器工具的那一个开关（它们不在上面的「只读工具」里）；无人值守意味着什么在确认卡上逐条说明
        Label browserNote=new Label(BROWSER_NOTE);
        browserNote.setWrapText(true);browserNote.getStyleClass().add("automation-muted");
        Label error=new Label();error.setWrapText(true);error.getStyleClass().add("automation-error");
        VBox fields=new VBox(7,new Label("任务名称"),name,new Label("触发方式"),kind,timer,file,cronBox,
                new Label("要执行的指令"),prompt,new Label("允许的工具（仅只读动作）"),tools,
                new Label("扩展授权（可选，需要确认）"),grants,deliverBox,grantNote,browserNote,error);
        ScrollPane scroll=new ScrollPane(fields);scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);scroll.setFitToWidth(true);scroll.setMaxHeight(470);
        dialog.getDialogPane().setContent(scroll);
        final LocalJobs.Job[] drafted=new LocalJobs.Job[1];
        dialog.getDialogPane().lookupButton(save).addEventFilter(javafx.event.ActionEvent.ACTION,e->{
            try{
                drafted[0]=form(name.getText(),kind.getSelectionModel().getSelectedIndex(),minutes.getText(),directory.getText(),
                        depth.getText(),cron.getText(),prompt.getText(),checks,grantChecks,deliver.getText());
                String problem=ledger.problemWith(original==null?null:original.id,drafted[0]);
                if(problem!=null){error.setText(problem);e.consume();}
            }catch(NumberFormatException bad){error.setText(bad.getMessage());e.consume();}
            catch(Exception ex){error.setText(ex.getMessage());e.consume();}
        });
        dialog.showAndWait();
        if(drafted[0]!=null)persist(owner,original,drafted[0]);
    }
    /** 编辑框里的内容整理成任务表单；数字填得不对时抛 NumberFormatException，消息直接给人看 */
    private static LocalJobs.Job form(String title,int kindIndex,String minutes,String directory,String depth,String cron,
                                      String prompt,List<CheckBox> tools,List<CheckBox> grants,String deliver){
        LocalJobs.Job form=new LocalJobs.Job();form.title=title;form.prompt=prompt;
        form.kind=kindOf(kindIndex);
        form.intervalMinutes=0==kindIndex?positive(minutes,"间隔须为正整数分钟"):60;
        form.watchDepth=1==kindIndex?(depth.trim().isEmpty()?1:positive(depth,"监听深度须为 1 到 "+LocalJobs.MAX_WATCH_DEPTH+" 的整数")):1;
        form.watchDir=directory;form.cron=2==kindIndex?cron:"";
        form.allowedTools.clear();for(CheckBox c:tools)if(c.isSelected())form.allowedTools.add(c.getText());
        form.grants=new ArrayList<String>();for(CheckBox c:grants)if(c.isSelected())form.grants.add((String)c.getUserData());
        form.deliverDir=deliver;
        return form;
    }
    private static int positive(String raw,String message){
        try{return Integer.parseInt(raw.trim());}catch(NumberFormatException bad){throw new NumberFormatException(message);}
    }
    /** 编辑框关掉之后落盘。新建的、或者扩展授权改过的，先过一张确认卡（{@link AutomationGrants#confirmWith}） */
    private void persist(SessionHandle owner,LocalJobs.Job original,LocalJobs.Job form){
        LocalJobs jobs;
        try{jobs=manager.jobs(owner);}catch(Exception e){notice.setText("读取失败："+e.getMessage());return;}
        String id=original==null?null:original.id,fingerprint=ModelProbe.fingerprint(manager.modelForSession(owner));
        boolean sameGrants=original!=null&&sameGrants(original,form);
        if(form.grants.isEmpty()||sameGrants){
            try{jobs.saveJob(id,form,fingerprint,sameGrants);notice.setText("已保存为停用。检查无误后可单独启用。");}
            catch(Exception ex){notice.setText("保存失败："+ex.getMessage());}
            wake(owner);refreshRows();return;
        }
        requestGrants(owner,jobs,id,form,fingerprint);
    }
    /** 授权和交付目录跟原来一样（只是改了提示词之类的）：不用再确认一遍 */
    static boolean sameGrants(LocalJobs.Job stored,LocalJobs.Job form){
        return new ArrayList<String>(stored.grants==null?java.util.Collections.<String>emptyList():stored.grants)
                .equals(new ArrayList<String>(form.grants==null?java.util.Collections.<String>emptyList():form.grants))
                &&(stored.deliverDir==null?"":stored.deliverDir.trim()).equals(form.deliverDir==null?"":form.deliverDir.trim());
    }
    /** 授予扩展授权走哪个对话的确认门：装载过的对话用它循环里那扇；没装载过的历史对话（loop 还是 null）用它自己的会话门。
     *  以前这种情况直接传 null，等于永远确认不了——确认卡根本不出，窗口上只有一句“扩展授权没有确认，任务未保存”
     *  （2026-12-10 审计 P1 #28） */
    static com.minion.core.tools.confirm.ConfirmGate gateFor(SessionManager manager,SessionHandle owner) {
        return owner != null && owner.loop != null ? owner.loop.confirmGate() : manager.gateFor(owner);
    }
    /** 确认卡在主窗口里，本窗口永远盖在主窗口上面：先把本窗口收起来，用户点了再回来 */
    private void requestGrants(final SessionHandle owner,final LocalJobs jobs,final String id,final LocalJobs.Job form,final String fingerprint){
        grantPending=true;add.setDisable(true);
        stage.hide();
        Thread worker=new Thread(()->{
            boolean allowed=false;String failure=null;
            try{allowed=AutomationGrants.confirmWith(gateFor(manager,owner),form.title,form.grants,form.deliverDir);}
            catch(RuntimeException failed){failure=failed.getMessage()==null?failed.getClass().getSimpleName():failed.getMessage();}
            final boolean ok=allowed;final String why=failure;
            try{javafx.application.Platform.runLater(()->grantDecided(owner,jobs,id,form,fingerprint,ok,why));}
            catch(IllegalStateException exiting){grantPending=false;}   // 界面已经关了（程序在退出）
        },"automation-grant-confirm");
        worker.setDaemon(true);worker.start();
    }
    private void grantDecided(SessionHandle owner,LocalJobs jobs,String id,LocalJobs.Job form,String fingerprint,boolean ok,String why){
        grantPending=false;add.setDisable(ledger==null);
        if(!stage.isShowing()){stage.show();clock.play();}
        if(owner.deleted){notice.setText("绑定对话已删除，任务没有保存。");refreshRows();return;}
        if(ok){
            try{jobs.saveJob(id,form,fingerprint,true);notice.setText("扩展授权已确认，已保存为停用。检查无误后可单独启用。");}
            catch(Exception ex){notice.setText("保存失败："+ex.getMessage());}
        }else notice.setText(why==null?"扩展授权没有确认，任务未保存。可以去掉扩展授权后再保存。"
                :"扩展授权没有确认（"+why+"），任务未保存。可以去掉扩展授权后再保存。");
        wake(owner);refreshRows();
    }
    private static String title(LocalJobs.Job j){
        if(j.title!=null&&!j.title.trim().isEmpty())return j.title;
        String text=j.prompt.replaceAll("\\s+"," ").trim();return text.length()>32?text.substring(0,32)+"…":text;
    }
    static int kindIndex(String kind){return "file".equals(kind)?1:"cron".equals(kind)?2:0;}
    static String kindOf(int index){return 1==index?"file":2==index?"cron":"timer";}
    /** 这项任务怎么触发（列表与详情里的一句话） */
    static String schedule(LocalJobs.Job j){
        if("file".equals(j.kind))return "目录变化 · "+j.watchDir+(j.watchDepth>1?"（往下 "+j.watchDepth+" 层）":"");
        if("cron".equals(j.kind))return "Cron "+j.cron;
        return "每 "+j.intervalMinutes+" 分钟";
    }
    /** Cron 输入框下面的一行：下一次什么时候触发；写错了就说哪里不对 */
    static String cronPreview(String raw){
        String text=raw==null?"":raw.trim();
        if(text.isEmpty())return "填好 5 个字段后这里显示下一次触发时间";
        try{
            long next=CronExpr.nextAfter(text,System.currentTimeMillis());
            return next<0?"这个时间表等不到触发日期（如 2 月 30 日）":"下一次："
                    +new SimpleDateFormat("yyyy-MM-dd HH:mm（EEE）").format(new Date(next));
        }catch(IllegalArgumentException bad){return bad.getMessage();}
    }
    /** 启用前的确认文字：带扩展授权的把授了什么、交付目录在哪写明白 */
    static String enableMessage(LocalJobs.Job j){
        String text="将使用所选对话当前模型和指定只读工具执行，不会立即补跑。";
        if(j.grants==null||j.grants.isEmpty())return text;
        return text+"\n\n扩展授权（无人值守运行时这几类调用不再逐次确认）："+AutomationGrants.describe(j.grants)
                +(AutomationGrants.has(j.grants,AutomationGrants.DELIVER)?"；交付目录："+j.deliverDir:"");
    }
    static String status(LocalJobs.Job j){return com.minion.core.agent.AutomationText.status(j);}
}
