package com.minion.gui;

import com.minion.gui.session.SessionHandle;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.BorderPane;
import javafx.stage.Stage;
import com.minion.gui.session.SessionManager;

import java.nio.file.Path;
import java.util.function.Consumer;

/** Six-mode right dock (预览 / 文件 / 变更 / 运行 / 诊断 / 浏览器); preview is the default and every file-open entry switches to it.
 *  classic 界面（fullDock=false）只有预览，没有「浏览器」页（内网浏览器方案 §9 第 7 条）。 */
final class WorkspaceDock extends BorderPane implements AutoCloseable {
    private final boolean fullDock;
    private final ArtifactPreviewPane preview;
    private final WorkspaceChangesPane changes;
    private final WorkspaceRuntimePane runtime;
    private final WorkspaceFileTreePane files;
    private final TraceReplayPane trace;
    /** 「浏览器」页（内网浏览器方案 BR13）：只在看得见的时候连 Chrome，看不见就断 */
    private final BrowserDockPane browser;
    /** 浏览器「引用到对话」的落点（MainWindow 接到输入框）；可为 null（例如 classic 界面 / 单测） */
    private Consumer<String> browserQuoteSink;
    private final TabPane tabs=new TabPane();

    WorkspaceDock(Stage stage,SessionManager manager,ArtifactPreviewPane preview){
        this(stage,manager,preview,true);
    }
    WorkspaceDock(Stage stage,SessionManager manager,ArtifactPreviewPane preview,boolean fullDock){
        this.fullDock=fullDock;
        this.preview=preview;
        if(!fullDock){
            changes=null;runtime=null;files=null;trace=null;browser=null;
            setCenter(preview);
            return;
        }
        changes=new WorkspaceChangesPane(path->{showPreview();preview.open(path.toString());});
        runtime=new WorkspaceRuntimePane(stage,manager);
        trace=new TraceReplayPane();   // W18：任务时间轴的只读回放，与「运行」页并列
        browser=new BrowserDockPane(
                ()->manager.plugins()==null?null:manager.plugins().browserManager(),
                ()->owner==null||owner.loop==null?null:owner.loop.workspace(),
                ()->manager.browserScreencastFps());
        browser.setQuoteSink(reference -> {
            Consumer<String> sink = browserQuoteSink;
            if (sink != null) sink.accept(reference);
        });
        browser.setAutoShowBrowserAction(() -> showBrowser(false));
        runtime.setOpenBrowser(this::showBrowser);
        try{files=new WorkspaceFileTreePane(path->{showPreview();preview.open(path.toString());});}
        catch(java.io.IOException failed){throw new IllegalStateException("无法监听项目文件: "+failed.getMessage(),failed);}
        Tab filesTab=new Tab("文件",files);
        Tab previewTab=new Tab("预览",preview);
        Tab changesTab=new Tab("变更",changes);
        Tab runtimeTab=new Tab("运行",runtime);
        Tab traceTab=new Tab("诊断",trace);
        Tab browserTab=new Tab("浏览器",browser);
        previewTab.setClosable(false);changesTab.setClosable(false);runtimeTab.setClosable(false);
        filesTab.setClosable(false);traceTab.setClosable(false);browserTab.setClosable(false);
        tabs.getTabs().addAll(previewTab,filesTab,changesTab,runtimeTab,traceTab,browserTab);
        tabs.getSelectionModel().select(previewTab);
        tabs.getSelectionModel().selectedItemProperty().addListener((o,a,b)->{
            if(b==filesTab)files.setRoot(owner==null||owner.loop==null?null:java.nio.file.Paths.get(owner.loop.workspace().workDir()));
            if(b==changesTab)changes.refresh();
            if(b==runtimeTab)runtime.setSession(owner);
            if(b==traceTab)trace.setSession(owner);   // 切到这一页时重读：文件可能刚刚才有
            // 浏览器页看得见才开始镜像，看不见就断：别为一个没人看的面板占着一条调试连接
            if(a==browserTab)browser.panelHidden();
            if(a==browserTab&&!programmaticTabSwitch&&b!=browserTab&&owner!=null&&!owner.deleted)owner.suppressBrowserAutoShow=true;
            if(b==browserTab)browser.panelShown();
        });
        setCenter(tabs);
    }

    private SessionHandle owner;
    private boolean programmaticTabSwitch;
    /** 自动弹出时的外层完整展开（由 MainWindow 注入：把 dock 放回 workspaceSplit、resume、恢复分隔条后再选中浏览器页）；null 时退回内部切页 */
    private Runnable autoShowContainerReveal;
    void setAutoShowContainerReveal(Runnable action){ this.autoShowContainerReveal = action; }
    void setBrowserAutoShowSuppressSupplier(java.util.function.BooleanSupplier supplier){ if(fullDock)browser.cursorBridge().setAutoShowSuppressSupplier(supplier); }
    void resetBrowserAutoShowForNewTurn(){ if(fullDock)browser.cursorBridge().onNewTurnStarted(); }
    private java.util.function.Predicate<String> promptSink;
    /** M4-B：把「变更」Diff 里的批注整理文本送入当前会话输入框（由 MainWindow 接到 InputView.prefillPrompt） */
    void setPromptSink(java.util.function.Predicate<String> sink){
        this.promptSink=sink;
        if(changes!=null)changes.setPromptSink(sink);
    }
    void setBrowserQuoteSink(Consumer<String> sink){ browserQuoteSink = sink; }
    void setSession(SessionHandle handle){
        if(owner==handle)return;
        owner=handle;
        if(!fullDock)return;
        changes.setSession(handle);runtime.setSession(handle);trace.setSession(handle);browser.setSession(handle==null?null:handle.id);
        files.setRoot(handle==null||handle.loop==null?null:java.nio.file.Paths.get(handle.loop.workspace().workDir()));
    }
    void showPreview(){if(fullDock){boolean prev=programmaticTabSwitch;programmaticTabSwitch=true;try{tabs.getSelectionModel().select(0);}finally{programmaticTabSwitch=prev;}}}
    /** 工作区收起时文件树不再跟着磁盘变化刷新：看门线程照常收事件，重新展开时补刷一次；浏览器页的镜像也停掉 */
    void suspend(){if(fullDock){files.suspend();browser.panelHidden();}}
    void resume(){
        if(!fullDock)return;
        files.resume();
        if(tabs.getSelectionModel().getSelectedIndex()==5)browser.panelShown();
    }
    void showChanges(){if(fullDock){boolean prev=programmaticTabSwitch;programmaticTabSwitch=true;try{tabs.getSelectionModel().select(2);changes.refresh();}finally{programmaticTabSwitch=prev;}}}
    void showRuntime(){if(fullDock){boolean prev=programmaticTabSwitch;programmaticTabSwitch=true;try{tabs.getSelectionModel().select(3);runtime.setSession(owner);}finally{programmaticTabSwitch=prev;}}}
    /** W18：切到「诊断」页看当前会话任务时间轴的只读回放 */
    void showTrace(){if(fullDock){boolean prev=programmaticTabSwitch;programmaticTabSwitch=true;try{tabs.getSelectionModel().select(4);trace.setSession(owner);}finally{programmaticTabSwitch=prev;}}}
    /** 内网浏览器方案 BR13：切到「浏览器」页看当前会话绑定的页签的实时画面（选中页签那一下监听器会让它开始镜像） */
    void showBrowser(){showBrowser(true);}
    private void showBrowser(boolean manual){
        if(!fullDock)return;
        boolean prev=programmaticTabSwitch;programmaticTabSwitch=true;
        try{
            if(!manual&&autoShowContainerReveal!=null){autoShowContainerReveal.run();return;}
            browser.setSession(owner==null?null:owner.id);tabs.getSelectionModel().select(5);if(manual)browser.browserShownManually();
        }finally{programmaticTabSwitch=prev;}
    }
    /** MainWindow 完整展开容器后选中「浏览器」页：不再回调 autoShowContainerReveal，也不调 browserShownManually 把自动弹出计数去抖清回 false。 */
    void showBrowserAutoSelected(){showBrowserAutoSelected(null);}
    void showBrowserAutoSelected(String preferredTargetId){if(fullDock){boolean prev=programmaticTabSwitch;programmaticTabSwitch=true;try{
        if(preferredTargetId!=null&&!preferredTargetId.trim().isEmpty())browser.setSessionForDisplay(owner==null?null:owner.id,preferredTargetId);
        else browser.setSession(owner==null?null:owner.id);
        tabs.getSelectionModel().select(5);
        if(!browser.shown())browser.panelShown();   // 已经停在第 5 页但镜像停过/刚恢复：幂等补启动，不重复走页签监听
    }finally{programmaticTabSwitch=prev;}}}
    BrowserDockPane browserPane(){return browser;}
    /** 2.4.46 只读：工作区此刻选中的是第几页（完整界面 0=预览 … 5=浏览器；经典界面只有预览） */
    int selectedTabIndexForSessionSwitch(){return tabs.getSelectionModel().getSelectedIndex();}
    /** 2.4.46 只读：此刻是不是正停在「浏览器」页（经典界面恒 false） */
    boolean isBrowserTabSelectedForSwitch(){return fullDock&&tabs.getSelectionModel().getSelectedIndex()==5;}
    /** 2.4.46 切对话时用户正停在「浏览器」页：各页跟着换到新会话、仍停在浏览器页。不改 suppressBrowserAutoShow，不碰模型句柄和租约 */
    void keepBrowserOnSessionSwitch(SessionHandle handle){
        if(!fullDock){setSession(handle);return;}
        boolean prev=programmaticTabSwitch;
        programmaticTabSwitch=true;
        try{
            setSession(handle);
            if(tabs.getSelectionModel().getSelectedIndex()!=5)tabs.getSelectionModel().select(5);
            if(browser!=null&&!browser.shown())browser.panelShown();
        }finally{programmaticTabSwitch=prev;}
    }
    ArtifactPreviewPane preview(){return preview;}
    void openPreview(String path){showPreview();preview.open(path);}
    // owner 必须一起清掉：setSession 以 owner==handle 短路，A → B → A 切回来后变更页会一直停在“无活动会话”
    void clear(){boolean prev=programmaticTabSwitch;programmaticTabSwitch=true;try{owner=null;preview.clear();if(fullDock){changes.setSession(null);runtime.setSession(null);trace.setSession(null);browser.setSession(null);files.setRoot(null);tabs.getSelectionModel().select(0);}}finally{programmaticTabSwitch=prev;}}
    @Override public void close(){preview.close();if(fullDock){runtime.close();trace.close();browser.close();files.close();}}
}
