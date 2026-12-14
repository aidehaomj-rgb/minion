package com.minion.gui;

import com.minion.core.context.ProjectMemoryStore;
import com.minion.gui.session.*;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Window;
import java.nio.file.Paths;

/** Project-local management; deliberately no global store or verification button. */
public final class ProjectMemoryPane extends VBox {
    private final SessionHandle handle;
    private final SessionManager manager;
    private final ProjectMemoryStore store;
    private final ListView<ProjectMemoryStore.Entry> list = new ListView<ProjectMemoryStore.Entry>();
    private final TextArea detail = new TextArea();
    private final Label state = new Label();
    private final Label pending = new Label();
    private boolean busy;
    private Boolean lastAuto;
    private final Button autoToggle=new Button("自动候选：未知（读取中）");
    private static final String SCOPE_NOTE="仅按当前已知 scope 解释（任务/修订；path 未提供）。路径限定项显示 not_applicable 仅表示本次缺少匹配路径，不代表永久失效；列表状态也不是完整范围核验。";
    /** 列表行：待核验的机器候选带来源标记——dream = 空闲整理从近期会话里提炼的（W16），其余是轮末的确定性候选 */
    static String label(ProjectMemoryStore.Entry e){return (e.candidate&&!e.verified?"[候选"+(e.candidateTrigger==null||e.candidateTrigger.isEmpty()?"":"·"+e.candidateTrigger)+"] ":"")+e.id+" ["+e.state+"] "+e.text;}
    private void showState(String message){state.setText("自动候选最后确认状态："+(lastAuto==null?"未知":lastAuto?"开启":"关闭")+"；"+message);}

    /**
     * 窗口重新拿到焦点时刷新（W16）。任务面板的页签是选中时才把内容放进场景的：这时场景早就在窗口里了，
     * windowProperty 不会再报变化——以前只听它，焦点监听永远挂不上去（自动刷新失效）；而且每切一次页签场景就换一次，
     * 旧监听不摘，越积越多（2026-12-10 审计 P1 #34）。
     *
     * @return 挂在 sceneProperty() 上的监听
     */
    static javafx.beans.value.ChangeListener<javafx.scene.Scene> focusRefresher(Runnable refresh) {
        final javafx.beans.value.ChangeListener<Boolean> onFocus = (f, wasFocused, focused) -> { if (focused) refresh.run(); };
        final javafx.stage.Window[] wired = new javafx.stage.Window[1];
        final javafx.beans.value.ChangeListener<javafx.stage.Window> onWindow =
                (w, oldWindow, window) -> { rewire(wired, onFocus, window); };
        return (o, wasScene, scene) -> {
            if (wasScene != null) wasScene.windowProperty().removeListener(onWindow);
            if (scene == null) { rewire(wired, onFocus, null); return; }        // 切到别的页签：窗口上的也摘掉
            scene.windowProperty().addListener(onWindow);                       // 场景以后才进窗口（或者换窗口）：跟着换
            if (scene.getWindow() != null) rewire(wired, onFocus, scene.getWindow());   // 场景已经在窗口里：直接挂
        };
    }

    private static void rewire(javafx.stage.Window[] wired,
                               javafx.beans.value.ChangeListener<Boolean> onFocus, javafx.stage.Window window) {
        if (wired[0] != null) wired[0].focusedProperty().removeListener(onFocus);
        wired[0] = window;
        if (window != null) window.focusedProperty().addListener(onFocus);
    }

    public ProjectMemoryPane(Window owner, SessionManager manager, SessionHandle handle) {
        super(8); this.manager=manager; this.handle=handle;
        store=new ProjectMemoryStore(Paths.get(handle.loop.workspace().workDir()));
        detail.setEditable(false); detail.setWrapText(true);
        list.setCellFactory(v -> new ListCell<ProjectMemoryStore.Entry>() {
            protected void updateItem(ProjectMemoryStore.Entry e, boolean empty) {
                super.updateItem(e,empty); setText(empty||e==null?null:label(e));
            }
        });
        list.getSelectionModel().selectedItemProperty().addListener((o,a,e)->{if(e!=null) explain(e.id);});
        // 空闲整理（W16）可能在这个面板开着的时候写入新候选：窗口重新拿到焦点时读一遍，不用手点「刷新」
        sceneProperty().addListener(focusRefresher(this::reload));
        Button reload=new Button("刷新本项目"), approve=new Button("人工确认并启用召回"), edit=new Button("编辑（降为待核验）"), remove=new Button("删除到回收区"), toggle=new Button("切换所选启用/关闭"), auto=autoToggle;
        reload.setOnAction(e->reload());
        approve.setOnAction(ev->{ProjectMemoryStore.Entry e=selected();if(e==null)return;
            work(()->store.setVerified(e.id,true));});
        edit.setOnAction(ev->{ProjectMemoryStore.Entry e=selected();if(e==null)return;
            Dialog<ButtonType> d=new Dialog<ButtonType>();d.initOwner(owner);Theme.style(d);d.setTitle("编辑项目记忆（不会核验）");
            TextArea text=new TextArea(e.text);TextField source=new TextField(e.source);
            d.getDialogPane().setContent(new VBox(8,new Label("内容 / 来源；修改前版本保留审计"),text,source));
            d.getDialogPane().getButtonTypes().addAll(ButtonType.OK,ButtonType.CANCEL);
            if(d.showAndWait().orElse(ButtonType.CANCEL)==ButtonType.OK){String body=text.getText(),origin=source.getText();work(()->store.edit(e.id,body,origin));}
        });
        remove.setOnAction(ev->{ProjectMemoryStore.Entry e=selected();if(e==null)return;
            Alert a=new Alert(Alert.AlertType.CONFIRMATION,"删除本项目记忆 "+e.id+"？移至 memory/trash；不会恢复被替代旧决定。",ButtonType.OK,ButtonType.CANCEL);a.initOwner(owner);Theme.style(a);
            if(a.showAndWait().orElse(ButtonType.CANCEL)==ButtonType.OK)work(()->store.forget(e.id));});
        toggle.setOnAction(ev->{ProjectMemoryStore.Entry e=selected();if(e!=null)work(()->store.setDisabled(e.id,!e.disabled));});
        auto.setOnAction(ev->work(()->{store.setAutoExtractEnabled(!store.autoExtractEnabled());return null;}));
        pending.getStyleClass().add("settings-field-hint");
        FlowPane controls=new FlowPane(8,8,reload,approve,edit,remove,toggle,auto);
        Label scopeNotice=new Label("仅绑定本会话项目；启用/编辑不会重新核验。只解释现有资格，不更新验收。\n"+SCOPE_NOTE);
        scopeNotice.setWrapText(true);state.setWrapText(true);
        getChildren().addAll(scopeNotice,controls,pending,state,list,detail);
        VBox.setVgrow(detail,Priority.ALWAYS);reload();
    }
    private ProjectMemoryStore.Entry selected(){return busy||handle.deleted?null:list.getSelectionModel().getSelectedItem();}
    private ProjectMemoryStore.Scope scope(){ProjectMemoryStore.Scope s=new ProjectMemoryStore.Scope();synchronized(handle.session.taskState){s.taskId=handle.session.taskState.id;s.revision=handle.session.taskState.revision();}return s;}
    private void explain(String id){final ProjectMemoryStore.Scope s=scope();manager.background(()->{String value;try{value=store.explain(id,s);}catch(Exception e){value=e.getMessage();}final String out=value;Platform.runLater(()->{ProjectMemoryStore.Entry e=list.getSelectionModel().getSelectedItem();if(!handle.deleted&&e!=null&&id.equals(e.id))detail.setText(SCOPE_NOTE+"\n\n"+out);});});}
    private void work(java.util.concurrent.Callable<?> action){if(busy||handle.deleted)return;busy=true;setDisable(true);showState("正在处理，开关尚未重新读取；请勿将最后确认状态视为操作结果");manager.background(()->{String error=null;try{if(handle.deleted)throw new IllegalStateException("会话已删除");action.call();}catch(Exception e){error=e.getMessage();}final String message=error;Platform.runLater(()->{busy=false;setDisable(false);if(message!=null)showState("未完成: "+message+"；当前开关需重新读取确认");else reload();});});}
    private void reload(){if(busy||handle.deleted)return;busy=true;setDisable(true);showState("正在读取本项目；以上为最后确认状态");manager.background(()->{try{final java.util.List<ProjectMemoryStore.Entry> entries=store.list();final boolean auto=store.autoExtractEnabled();int candidates=0,dreams=0;for(ProjectMemoryStore.Entry entry:entries)if(entry.candidate&&!entry.verified){candidates++;if("dream".equals(entry.candidateTrigger))dreams++;}final int candidateCount=candidates,dreamCount=dreams;Platform.runLater(()->{busy=false;setDisable(false);if(handle.deleted)return;lastAuto=auto;autoToggle.setText("自动候选："+(auto?"开启（点击关闭）":"关闭（点击开启）"));pending.setText("待人工确认的新记忆（"+candidateCount+"，其中空闲整理从近期会话提炼的 "+dreamCount+" 条）；确认后会进入已验证记忆，并在后续匹配任务中被召回。请先核对来源与证据摘录。");list.getItems().setAll(entries);detail.clear();showState("项目: "+handle.loop.workspace().workDir()+"；候选默认待人工确认（memory.autoApproveVerified=true 时也只有用户原话为据、不敏感、置信度 ≥0.9 的偏好和纠正类会自动核验，其余仍等人工确认）");});}catch(Exception e){Platform.runLater(()->{busy=false;setDisable(false);showState("读取失败: "+e.getMessage()+"；当前状态未知，以上仅最后确认值");});}});}
}
