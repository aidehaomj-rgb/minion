package com.minion.gui;

import com.minion.gui.session.SessionHandle;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.BorderPane;
import javafx.stage.Stage;
import com.minion.gui.session.SessionManager;

import java.nio.file.Path;

/** Five-mode right dock (预览 / 文件 / 变更 / 运行 / 诊断); preview is the default and every file-open entry switches to it. */
final class WorkspaceDock extends BorderPane implements AutoCloseable {
    private final boolean fullDock;
    private final ArtifactPreviewPane preview;
    private final WorkspaceChangesPane changes;
    private final WorkspaceRuntimePane runtime;
    private final WorkspaceFileTreePane files;
    private final TraceReplayPane trace;
    private final TabPane tabs=new TabPane();

    WorkspaceDock(Stage stage,SessionManager manager,ArtifactPreviewPane preview){
        this(stage,manager,preview,true);
    }
    WorkspaceDock(Stage stage,SessionManager manager,ArtifactPreviewPane preview,boolean fullDock){
        this.fullDock=fullDock;
        this.preview=preview;
        if(!fullDock){
            changes=null;runtime=null;files=null;trace=null;
            setCenter(preview);
            return;
        }
        changes=new WorkspaceChangesPane(path->{showPreview();preview.open(path.toString());});
        runtime=new WorkspaceRuntimePane(stage,manager);
        trace=new TraceReplayPane();   // W18：任务时间轴的只读回放，与「运行」页并列
        try{files=new WorkspaceFileTreePane(path->{showPreview();preview.open(path.toString());});}
        catch(java.io.IOException failed){throw new IllegalStateException("无法监听项目文件: "+failed.getMessage(),failed);}
        Tab filesTab=new Tab("文件",files);
        Tab previewTab=new Tab("预览",preview);
        Tab changesTab=new Tab("变更",changes);
        Tab runtimeTab=new Tab("运行",runtime);
        Tab traceTab=new Tab("诊断",trace);
        previewTab.setClosable(false);changesTab.setClosable(false);runtimeTab.setClosable(false);
        filesTab.setClosable(false);traceTab.setClosable(false);
        tabs.getTabs().addAll(previewTab,filesTab,changesTab,runtimeTab,traceTab);
        tabs.getSelectionModel().select(previewTab);
        tabs.getSelectionModel().selectedItemProperty().addListener((o,a,b)->{
            if(b==filesTab)files.setRoot(owner==null||owner.loop==null?null:java.nio.file.Paths.get(owner.loop.workspace().workDir()));
            if(b==changesTab)changes.refresh();
            if(b==runtimeTab)runtime.setSession(owner);
            if(b==traceTab)trace.setSession(owner);   // 切到这一页时重读：文件可能刚刚才有
        });
        setCenter(tabs);
    }

    private SessionHandle owner;
    void setSession(SessionHandle handle){
        if(owner==handle)return;
        owner=handle;
        if(!fullDock)return;
        changes.setSession(handle);runtime.setSession(handle);trace.setSession(handle);
        files.setRoot(handle==null||handle.loop==null?null:java.nio.file.Paths.get(handle.loop.workspace().workDir()));
    }
    void showPreview(){if(fullDock)tabs.getSelectionModel().select(0);}
    /** 工作区收起时文件树不再跟着磁盘变化刷新：看门线程照常收事件，重新展开时补刷一次 */
    void suspend(){if(fullDock)files.suspend();}
    void resume(){if(fullDock)files.resume();}
    void showChanges(){if(fullDock){tabs.getSelectionModel().select(2);changes.refresh();}}
    void showRuntime(){if(fullDock){tabs.getSelectionModel().select(3);runtime.setSession(owner);}}
    /** W18：切到「诊断」页看当前会话任务时间轴的只读回放 */
    void showTrace(){if(fullDock){tabs.getSelectionModel().select(4);trace.setSession(owner);}}
    ArtifactPreviewPane preview(){return preview;}
    void openPreview(String path){showPreview();preview.open(path);}
    // owner 必须一起清掉：setSession 以 owner==handle 短路，A → B → A 切回来后变更页会一直停在“无活动会话”
    void clear(){owner=null;preview.clear();if(fullDock){changes.setSession(null);runtime.setSession(null);trace.setSession(null);files.setRoot(null);tabs.getSelectionModel().select(0);}}
    @Override public void close(){preview.close();if(fullDock){runtime.close();trace.close();files.close();}}
}
