package com.minion.gui;

import com.minion.core.agent.TaskState;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.*;
import javafx.stage.Stage;

import java.util.*;

/** Background jobs and child-agent control snapshot for the right workspace. */
final class WorkspaceRuntimePane extends BorderPane implements AutoCloseable {
    private final ListView<Row> agents=new ListView<Row>();
    private final TextArea output=new TextArea();
    private final Label status=new Label();
    private final javafx.animation.Timeline timer;
    private final SessionManager manager;
    private final Stage stage;
    private SessionHandle handle;
    private volatile long generation;
    private volatile boolean closed;
    private final java.util.concurrent.atomic.AtomicBoolean refreshing=new java.util.concurrent.atomic.AtomicBoolean();
    /** 「打开浏览器」按钮和它的回调（内网浏览器方案 BR13）：回调由 WorkspaceDock 装上 */
    private final Button openBrowserButton;
    private volatile Runnable openBrowser;
    /** 浏览器写动作的局部回执缩略图（M4-A）：默认折叠，有回执才出现 */
    private final BrowserReceiptStrip receipts=new BrowserReceiptStrip();
    /** 去哪里拿浏览器管理器（内网浏览器方案 BR14：browser 子 Agent 那一行要看它正在做哪一步）；默认走会话管理器的插件管理器 */
    private final java.util.function.Supplier<com.minion.core.tools.plugin.BrowserManager> browser;

    /** 接上「打开浏览器」：点了切到右侧的「浏览器」页 */
    void setOpenBrowser(Runnable action){
        this.openBrowser=action;
        openBrowserButton.setDisable(action==null);
    }

    WorkspaceRuntimePane(Stage stage,SessionManager manager){
        this(stage,manager,()->manager.plugins()==null?null:manager.plugins().browserManager());
    }

    /** 浏览器管理器可以换成测试自己的 */
    WorkspaceRuntimePane(Stage stage,SessionManager manager,java.util.function.Supplier<com.minion.core.tools.plugin.BrowserManager> browser){
        this.stage=stage;this.manager=manager;this.browser=browser;
        getStyleClass().add("workspace-runtime");
        Button refresh=new Button("刷新");
        refresh.setOnAction(e->refresh());
        Button stop=new Button("停止所选");
        stop.disableProperty().bind(agents.getSelectionModel().selectedItemProperty().isNull());
        stop.setOnAction(e->stopSelected());
        Button copy=new Button("复制");
        copy.setOnAction(e->copyOutput());
        Button dashboard=new Button("打开任务面板");
        dashboard.setOnAction(e->{if(handle!=null)new TaskDashboard(stage,manager,handle).show();});
        status.getStyleClass().add("artifact-meta");
        Region spacer=new Region();HBox.setHgrow(spacer,Priority.ALWAYS);
        // 内网浏览器方案 BR13：切到右侧的「浏览器」页看实时画面。接线的回调由 WorkspaceDock 稍后装上，没装上时按钮是灰的
        openBrowserButton=new Button("打开浏览器");
        openBrowserButton.setDisable(true);
        openBrowserButton.setOnAction(e->{if(openBrowser!=null)openBrowser.run();});
        HBox tools=new HBox(8,new Label("运行与子 Agent"),status,spacer,refresh,stop,copy,dashboard,openBrowserButton);
        tools.setAlignment(Pos.CENTER_LEFT);setTop(tools);
        agents.getSelectionModel().selectedItemProperty().addListener((o,a,b)->show(b));
        agents.setCellFactory(v->new ListCell<Row>(){
            @Override protected void updateItem(Row row,boolean empty){
                super.updateItem(row,empty);
                setText(empty||row==null?null:row.label);
            }
        });
        output.setEditable(false);output.setWrapText(false);
        SplitPane split=new SplitPane(agents,output);split.setDividerPositions(.35);
        setCenter(split);
        setBottom(receipts);
        timer=new javafx.animation.Timeline(new javafx.animation.KeyFrame(
                javafx.util.Duration.seconds(3),e->{
                    if(isVisible()&&getScene()!=null&&getScene().getWindow()!=null
                            &&getScene().getWindow().isShowing())refresh();
                }));
        timer.setCycleCount(javafx.animation.Animation.INDEFINITE);timer.play();
    }

    void setSession(SessionHandle handle){
        this.handle=handle;
        agents.getItems().clear();
        output.clear();
        receipts.setReceipts(Collections.<com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt>emptyList());
        refresh();
    }

    private void refresh(){
        SessionHandle current=handle;
        if(closed||current==null||current.loop==null||current.session==null){
            agents.setItems(FXCollections.observableArrayList());
            output.clear();
            receipts.setReceipts(Collections.<com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt>emptyList());
            status.setText("无活动会话");
            return;
        }
        if(!refreshing.compareAndSet(false,true))return;
        final long ticket=++generation;
        status.setText("正在刷新…");
        manager.background(()->{
            List<Row> rows=new ArrayList<Row>();
            // browser 子 Agent 的行要带上它正在做哪一步、最近做过什么（内网浏览器方案 BR14）：只读内存里的字段，不拿会话的锁
            com.minion.core.tools.plugin.BrowserManager browserManager=browser.get();
            final com.minion.core.tools.browser.BrowserTabHandle.Step inFlight=browserManager==null?null:browserManager.inFlightBrowserAction(current.id);
            final List<String> steps=browserManager==null?Collections.<String>emptyList():browserManager.recentBrowserSteps(current.id);
            final List<com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt> receiptList=new ArrayList<com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt>();
            if(browserManager!=null&&browserManager.existingSession()!=null){
                com.minion.core.tools.browser.BrowserTabHandle bound=browserManager.tabHandle(current.id);
                String target=bound==null||!bound.bound()?"":bound.targetId();
                // 2.4.46 browser.runtimeReceiptSessionScopeEnabled：只显示当前对话和它派出的子 Agent 那些页签的回执（别的对话的不混进来，
                // 没有页签的杂项也不混显）；关着时走原来的过滤。只读内存里的租约和句柄，不连 Chrome
                com.minion.core.config.Config scopeCfg=MinionApp.config();
                boolean scopeOn=scopeCfg==null||scopeCfg.browserRuntimeReceiptSessionScopeEnabled();
                java.util.Set<String> family=scopeOn?browserManager.familyTargetIds(current.id):java.util.Collections.<String>emptySet();
                for(com.minion.core.tools.browser.BrowserReceiptThumbnails.Receipt receipt:browserManager.existingSession().receiptThumbnails().recent())
                    if(receiptShown(receipt.targetId,target,scopeOn,family))receiptList.add(receipt);
            }
            try{
                // W13：子任务现在也登记在运行任务账本里；同一个子 Agent 在上面 TaskState 行上信息更全、能 resume，账本里那行就不再重复列
                Set<String> listedChildren=new HashSet<String>();
                synchronized(current.session.taskState){
                    for(TaskState.Child child:current.session.taskState.childSnapshot()){
                        rows.add(Row.child(child,inFlight,steps));listedChildren.add(child.id);
                    }
                }
                com.minion.core.agent.RuntimeJobRegistry registry=manager.backgroundRegistryOf(current.session.id);
                if(registry!=null)for(com.minion.core.agent.RuntimeJobRegistry.JobRecord job:registry.list()){
                    if(Row.duplicatesChild(job,listedChildren))continue;
                    rows.add(Row.job(job));
                }
            }catch(Exception ignored){ }
            final List<Row> ready=rows;
            Platform.runLater(()->{
                refreshing.set(false);
                if(closed||handle!=current||ticket!=generation)return;
                Row selected=agents.getSelectionModel().getSelectedItem();
                agents.setItems(FXCollections.observableArrayList(ready));
                selectById(selected==null?null:selected.id);
                status.setText(ready.isEmpty()?"当前没有后台任务":ready.size()+" 项");
                receipts.setReceipts(receiptList);
            });
        });
    }

    /** 2.4.46 这条浏览器回执要不要在「运行」页显示。开关开：只显示落在当前对话家族页签上的（没有页签的杂项不显示）；
     *  开关关：原来的规矩——这个会话没绑页签时全都显示，绑了就只显示绑的那一页的 */
    static boolean receiptShown(String receiptTargetId,String boundTarget,boolean scopeOn,java.util.Set<String> family){
        if(receiptTargetId==null)receiptTargetId="";
        if(scopeOn)return !receiptTargetId.isEmpty()&&family!=null&&family.contains(receiptTargetId);
        return boundTarget==null||boundTarget.isEmpty()||receiptTargetId.isEmpty()||boundTarget.equals(receiptTargetId);
    }

    private void selectById(String id){
        if(id==null)return;
        for(int i=0;i<agents.getItems().size();i++)
            if(id.equals(agents.getItems().get(i).id)){agents.getSelectionModel().select(i);return;}
    }

    private void show(Row row){
        if(row==null||handle==null){output.clear();return;}
        output.setText(row.detail);
    }

    private void stopSelected(){
        Row row=agents.getSelectionModel().getSelectedItem();
        SessionHandle current=handle;
        if(row==null||current==null)return;
        status.setText("正在停止 "+shortId(row.id)+"…");
        manager.background(()->{
            String result=row.type==Type.CHILD
                    ?manager.controlSubAgent(current,row.id,"stop")
                    :manager.stopBackgroundTask(current.id,row.id);
            Platform.runLater(()->{
                if(closed||handle!=current)return;
                output.setText(result==null?"已请求停止":result);
                status.setText(result==null?"已请求停止":result);
            });
        });
    }

    private void copyOutput(){
        ClipboardContent content=new ClipboardContent();
        content.putString(output.getText()==null?"":output.getText());
        Clipboard.getSystemClipboard().setContent(content);
        status.setText("已复制运行信息");
    }

    private static String safe(String value){return value==null?"":value;}
    BrowserReceiptStrip receiptStrip(){return receipts;}
    private static String shortId(String value){return value==null?"":value.substring(0,Math.min(8,value.length()));}
    @Override public void close(){closed=true;generation++;timer.stop();agents.getItems().clear();}

    private enum Type{CHILD,JOB}
    static final class Row{
        final Type type;final String id;final String status;final String label;final String detail;
        Row(Type type,String id,String status,String label,String detail){
            this.type=type;this.id=id;this.status=status;this.label=label;this.detail=detail;
        }
        static Row child(TaskState.Child child){
            return child(child,null,Collections.<String>emptyList());
        }
        /**
         * 经 subagent_type=browser 派出去的子 Agent 另有一段浏览器步骤（内网浏览器方案 BR14）：行尾写它正在做哪一步，
         * 详情里是「浏览器：正在 … / 空闲（最近一步：…）/ 还没有动过页面」和最近 20 步。步骤是按 minion 会话记的（主 Agent 和它派出的
         * browser 子 Agent 共用一份）；别的子 Agent 的行和详情和以前逐字一样。
         */
        static Row child(TaskState.Child child,com.minion.core.tools.browser.BrowserTabHandle.Step inFlight,List<String> steps){
            String id=safe(child.id);
            boolean browserChild="browser".equals(child.subagentType),running="running".equals(child.status);
            List<String> done=steps==null?Collections.<String>emptyList():steps;
            String label=shortId(id)+"  ["+(browserChild?"浏览器子Agent":"子Agent")+" "+safe(child.status)+"]  "+(child.assignment==null?"":child.assignment)
                    +(browserChild&&running&&inFlight!=null?"  · 正在 "+inFlight.label():"");
            StringBuilder detail=new StringBuilder();
            detail.append("类型: ").append(browserChild?"浏览器子 Agent":"子 Agent").append("\nID: ").append(id).append("\n状态: ").append(safe(child.status))
                    .append("\n模式: ").append(safe(child.mode)).append("\n模型: ").append(safe(child.model)).append('\n');
            if(browserChild){
                if(running&&inFlight!=null)
                    detail.append("浏览器: 正在 ").append(inFlight.label()).append("（").append(elapsedSeconds(inFlight)).append(" 秒）\n");
                else if(done.isEmpty())detail.append("浏览器: 还没有动过页面\n");
                else detail.append("浏览器: 空闲（最近一步：").append(done.get(done.size()-1)).append("）\n");
                if(!done.isEmpty()){
                    detail.append("最近步骤:\n");
                    for(String step:done)detail.append("  ").append(step).append('\n');
                }
            }
            detail.append("结果:\n").append(safe(child.result)).append("\n记录: ").append(safe(child.transcript));
            return new Row(Type.CHILD,id,child.status,label,detail.toString());
        }
        private static long elapsedSeconds(com.minion.core.tools.browser.BrowserTabHandle.Step step){
            return Math.max(0,(System.currentTimeMillis()-step.startedAt())/1000);
        }
        /** 账本里的子任务行和上面某个 TaskState 行是同一个子 Agent：只列信息更全的那一行 */
        static boolean duplicatesChild(com.minion.core.agent.RuntimeJobRegistry.JobRecord job,Set<String> listedChildren){
            return com.minion.core.agent.AgentLoop.CHILD_JOB_KIND.equals(job.kind)&&job.externalInstanceId!=null
                    &&listedChildren.contains(job.externalInstanceId);
        }
        /** 面板上给这类作业看的名字：统一账本里的三类写明白，其余仍叫“后台” */
        static String kindLabel(com.minion.core.agent.RuntimeJobRegistry.JobRecord job){
            String kind=job.kind==null?"":job.kind.toLowerCase(Locale.ROOT);
            if(com.minion.core.agent.AgentLoop.CHILD_JOB_KIND.equals(kind))return "子任务";
            if(com.minion.core.agent.AgentLoop.AUTOMATION_JOB_KIND.equals(kind))return "自动化";
            if(kind.startsWith(com.minion.core.agent.AgentLoop.BROWSER_JOB_KIND_PREFIX))return "浏览器下载";
            return "后台";
        }
        static Row job(com.minion.core.agent.RuntimeJobRegistry.JobRecord job){
            String id=safe(job.jobId);
            String jobStatus=job.status==null?"unknown":job.status.name().toLowerCase(Locale.ROOT);
            String label=shortId(id)+"  ["+kindLabel(job)+" "+jobStatus+"]  "+safe(job.description);
            String detail="类型: "+kindLabel(job)+"\nID: "+id+"\n状态: "+jobStatus
                    +"\n种类: "+safe(job.kind)+"\n说明: "+safe(job.description)
                    +"\n详情: "+safe(job.detail)+"\n结果: "+safe(job.resultPath)
                    +"\n取消: "+(job.cancelRequested?"已请求 "+(job.cancelReason==null?"":job.cancelReason):"否");
            return new Row(Type.JOB,id,jobStatus,label,detail);
        }
    }
}
