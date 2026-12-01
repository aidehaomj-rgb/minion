package com.minion.gui;

import com.minion.core.tools.dev.GitCommand;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/** Read-only Git changes and diff reviewer for the right workspace. */
final class WorkspaceChangesPane extends BorderPane {
    private final ListView<Change> files=new ListView<Change>();
    private final TextArea diff=new TextArea();
    private final Label status=new Label();
    private final java.util.function.Consumer<Path> open;
    private SessionHandle handle;
    private volatile long viewGeneration;
    private volatile long restoreGeneration;

    WorkspaceChangesPane(java.util.function.Consumer<Path> open){
        this.open=open;
        getStyleClass().add("workspace-changes");
        Button refresh=new Button("刷新");refresh.setOnAction(e->refresh());
        Button openFile=new Button("打开文件");
        openFile.disableProperty().bind(files.getSelectionModel().selectedItemProperty().isNull());
        openFile.setOnAction(e->{Change c=files.getSelectionModel().getSelectedItem();if(c!=null)open.accept(c.path);});
        Button restoreFile=new Button("还原所选");
        restoreFile.disableProperty().bind(files.getSelectionModel().selectedItemProperty().isNull());
        restoreFile.setOnAction(e->restoreSelected());
        status.getStyleClass().add("artifact-meta");
        Region spacer=new Region();HBox.setHgrow(spacer,Priority.ALWAYS);
        HBox tools=new HBox(8,new Label("Git 变更"),status,spacer,refresh,openFile,restoreFile);
        tools.setAlignment(Pos.CENTER_LEFT);setTop(tools);
        files.setCellFactory(v->new ListCell<Change>(){
            @Override protected void updateItem(Change item,boolean empty){
                super.updateItem(item,empty);setText(empty||item==null?null:item.label());
            }
        });
        files.getSelectionModel().selectedItemProperty().addListener((o,a,b)->loadDiff(b));
        diff.setEditable(false);diff.setWrapText(false);
        SplitPane split=new SplitPane(files,diff);split.setDividerPositions(.32);
        setCenter(split);
        setBottom(new Label("只读审查：可通过聊天中的本轮变更栏执行回退或保留。"));
    }

    void setSession(SessionHandle handle){
        this.handle=handle;
        restoreGeneration++;
        refresh();
    }

    void refresh(){
        SessionHandle current=handle;
        if(current==null||current.loop==null){
            files.setItems(FXCollections.observableArrayList());diff.clear();status.setText("无活动会话");return;
        }
        Path root=Paths.get(current.loop.workspace().workDir()).toAbsolutePath().normalize();
        long ticket=++viewGeneration;files.getItems().clear();diff.clear();status.setText("正在读取…");
        Thread worker=new Thread(()->{
            List<Change> rows=new ArrayList<Change>();String error="";
            try{
                GitCommand.Result top=GitCommand.run(root,Arrays.asList("rev-parse","--show-toplevel"),5000,64*1024);
                if(top.exitCode!=0)throw new IllegalStateException(top.stderr==null||top.stderr.trim().isEmpty()
                        ?"当前目录不是 Git 仓库":top.stderr.trim());
                Path repoRoot=Paths.get(top.text().trim()).toAbsolutePath().normalize();
                GitCommand.Result result=GitCommand.run(repoRoot,Arrays.asList(
                        "-c","core.quotepath=false","status","--porcelain=v1","-z",
                        "--untracked-files=all","--","."),8000,2*1024*1024);
                if(result.exitCode!=0)error=result.stderr==null?"Git status 失败":result.stderr.trim();
                else rows.addAll(parseStatus(result.bytes,repoRoot,root));
            }catch(Exception failed){error=failed.getMessage();}
            final String message=error==null?"":error;final List<Change> ready=rows;
            Platform.runLater(()->{
                if(ticket!=viewGeneration)return;
                files.setItems(FXCollections.observableArrayList(ready));
                status.setText(message.isEmpty()?ready.size()+" 个文件":"读取失败: "+message);
                if(!ready.isEmpty())files.getSelectionModel().selectFirst();else diff.clear();
            });
        },"minion-workspace-git");
        worker.setDaemon(true);worker.start();
    }

    static List<Change> parseStatus(byte[] bytes,Path repoRoot,Path workRoot){
        List<Change> out=new ArrayList<Change>();
        int start=0,i=0;
        while(i<bytes.length){
            if(bytes[i]!=(byte)0){i++;continue;}
            if(i-start<3){start=i+1;i++;continue;}
            String record=new String(bytes,start,i-start,StandardCharsets.UTF_8);
            start=i+1;i++;
            String code=record.substring(0,2);
            String relative=record.substring(3);
            if(code.charAt(0)=='R'||code.charAt(0)=='C'||code.charAt(1)=='R'||code.charAt(1)=='C'){
                while(i<bytes.length&&bytes[i]!=(byte)0)i++;
                if(i<bytes.length){i++;start=i;}
            }
            try{
                Path resolved=repoRoot.resolve(relative).normalize().toAbsolutePath();
                Path lexicalWork=workRoot.toAbsolutePath().normalize();
                if(!resolved.startsWith(lexicalWork))continue;
                if(java.nio.file.Files.exists(resolved)){
                    try{
                        String realRoot=lexicalWork.toRealPath().toString().toLowerCase(java.util.Locale.ROOT);
                        String realFile=resolved.toRealPath().toString().toLowerCase(java.util.Locale.ROOT);
                        if(!realFile.equals(realRoot)&&!realFile.startsWith(realRoot+java.io.File.separator))continue;
                    }catch(java.io.IOException unresolvedLink){continue;}
                }
                String repoRelative=repoRoot.relativize(resolved).toString().replace('\\','/');
                out.add(new Change(code.trim(),resolved,repoRelative));
            }catch(RuntimeException invalid){ /* Git can report an unrepresentable path; skip one row, not the page. */ }
        }
        return out;
    }

    private void loadDiff(Change change){
        if(change==null||handle==null||handle.loop==null){diff.clear();return;}
        SessionHandle current=handle;long ticket=++viewGeneration;
        Path root=Paths.get(current.loop.workspace().workDir()).toAbsolutePath().normalize();
        Thread worker=new Thread(()->{
            String text="";
            try{
                GitCommand.Result top=GitCommand.run(root,Arrays.asList("rev-parse","--show-toplevel"),5000,64*1024);
                Path repoRoot=top.exitCode==0?Paths.get(top.text().trim()).toAbsolutePath().normalize():root;
                GitCommand.Result result=GitCommand.run(repoRoot,Arrays.asList(
                        "-c","core.quotepath=false","diff","--no-ext-diff","--",change.repoRelative),
                        5000,2*1024*1024);
                text=result.text();
                if(result.exitCode!=0)text=result.stderr;
                if(text.trim().isEmpty())text="未暂存差异为空（新文件或已暂存改动）。";
            }catch(Exception failed){text="无法读取差异: "+failed.getMessage();}
            final String ready=text;
            Platform.runLater(()->{if(ticket==viewGeneration)diff.setText(ready);});
        },"minion-workspace-git-diff");
        worker.setDaemon(true);worker.start();
    }

    private void restoreSelected(){
        Change change=files.getSelectionModel().getSelectedItem();
        SessionHandle current=handle;
        if(change==null||current==null||current.loop==null)return;
        if(change.code.contains("?")){
            status.setText("未跟踪新文件不做自动删除；请在文件树中核对后处理");
            return;
        }
        long ticket=++restoreGeneration;
        Alert confirm=new Alert(Alert.AlertType.CONFIRMATION,
                "确认丢弃 "+change.relative+" 的工作区修改并还原到 Git 版本？\n此操作不可撤销。",
                ButtonType.CANCEL,ButtonType.OK);
        confirm.setHeaderText("还原文件");Theme.style(confirm);
        if(confirm.showAndWait().orElse(ButtonType.CANCEL)!=ButtonType.OK)return;
        if(handle!=current||ticket!=restoreGeneration)return;
        status.setText("正在还原 "+change.relative+"…");
        Thread worker=new Thread(()->{
            String message;
            try{
                Path root=Paths.get(current.loop.workspace().workDir()).toAbsolutePath().normalize();
                GitCommand.Result top=GitCommand.run(root,Arrays.asList("rev-parse","--show-toplevel"),5000,64*1024);
                Path repoRoot=top.exitCode==0?Paths.get(top.text().trim()).toAbsolutePath().normalize():root;
                GitCommand.Result result=GitCommand.run(repoRoot,Arrays.asList(
                        "-c","core.quotepath=false","checkout","--",change.repoRelative),5000,1024*1024);
                message=result.exitCode==0?"已还原 "+change.relative:result.stderr;
            }catch(Exception failed){message="还原失败: "+failed.getMessage();}
            final String ready=message;
            Platform.runLater(()->{
                if(handle!=current||ticket!=restoreGeneration)return;
                if(ready.startsWith("已还原 ")){
                    files.getItems().remove(change);
                    if(files.getItems().isEmpty())diff.clear();
                    else if(files.getSelectionModel().getSelectedItem()==null)
                        files.getSelectionModel().selectFirst();
                }
                status.setText(ready);
            });
        },"minion-workspace-git-restore");
        worker.setDaemon(true);worker.start();
    }

    static final class Change{
        final String code,relative,repoRelative;final Path path;
        Change(String code,Path path,String repoRelative){
            this.code=code;this.path=path;this.repoRelative=repoRelative;
            this.relative=path.getFileName().toString();
        }
        String label(){return (code.isEmpty()?"M":code)+"  "+repoRelative;}
    }
}
