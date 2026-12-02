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
    /** 差异读取单独计数：与列表刷新共用一个代次时，用户在刷新途中点另一行会让那次刷新的结果被丢弃，状态栏停在“正在读取…” */
    private volatile long diffGeneration;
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
        // 先换代次：清空界面时在途的读取结果也不能再落回来（切项目后把旧项目的文件列表显示出来）
        long ticket=++viewGeneration;diffGeneration++;
        SessionHandle current=handle;
        if(current==null||current.loop==null){
            files.setItems(FXCollections.observableArrayList());diff.clear();status.setText("无活动会话");return;
        }
        Path root=Paths.get(current.loop.workspace().workDir()).toAbsolutePath().normalize();
        files.getItems().clear();diff.clear();status.setText("正在读取…");
        Thread worker=new Thread(()->{
            List<Change> rows=new ArrayList<Change>();String error="";boolean cut=false;
            try{
                GitCommand.Result top=GitCommand.run(root,Arrays.asList("rev-parse","--show-toplevel"),5000,64*1024);
                if(top.exitCode!=0)throw new IllegalStateException(top.stderr==null||top.stderr.trim().isEmpty()
                        ?"当前目录不是 Git 仓库":top.stderr.trim());
                Path repoRoot=Paths.get(top.text().trim()).toAbsolutePath().normalize();
                GitCommand.Result result=GitCommand.run(repoRoot,Arrays.asList(
                        "-c","core.quotepath=false","status","--porcelain=v1","-z",
                        "--untracked-files=all","--","."),8000,2*1024*1024);
                if(result.exitCode!=0)error=result.stderr==null?"Git status 失败":result.stderr.trim();
                else {rows.addAll(parseStatus(result.bytes,repoRoot,root));cut=result.truncated;}
            }catch(Exception failed){error=failed.getMessage();}
            final String message=error==null?"":error;final List<Change> ready=rows;final boolean truncated=cut;
            Platform.runLater(()->{
                if(ticket!=viewGeneration)return;
                files.setItems(FXCollections.observableArrayList(ready));
                // Git 输出被截断时列表不完整：要说出来，不能让用户以为只有这些变更
                status.setText(!message.isEmpty()?"读取失败: "+message
                        :ready.size()+" 个文件"+(truncated?"（文件太多，列表不完整）":""));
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
        SessionHandle current=handle;long ticket=++diffGeneration;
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
            Platform.runLater(()->{if(ticket==diffGeneration)diff.setText(ready);});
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
                "确认丢弃 "+change.relative+" 的改动（"+change.repoRelative+"）？\n"
                + "工作区和暂存区里这个文件的修改都会被撤销，回到最近一次提交的版本。\n"
                + "还原前会把当前文件留一份底到 .minion/restore-backup，需要时可以手动找回。",
                ButtonType.CANCEL,ButtonType.OK);
        confirm.setHeaderText("还原文件");Theme.style(confirm);
        try{if(getScene()!=null&&getScene().getWindow()!=null)confirm.initOwner(getScene().getWindow());}catch(Exception ignored){ }
        if(confirm.showAndWait().orElse(ButtonType.CANCEL)!=ButtonType.OK)return;
        if(handle!=current||ticket!=restoreGeneration)return;
        status.setText("正在还原 "+change.relative+"…");
        Path workDir=Paths.get(current.loop.workspace().workDir());
        Thread worker=new Thread(()->{
            final String ready=restoreFile(change,workDir);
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

    /** 还原一个文件到最近一次提交的版本：先留底，再检出。不碰界面，可脱离窗口用真实 Git 仓库测试。
     *  返回给状态栏的文案，以“已还原 ”开头表示成功。 */
    static String restoreFile(Change change,Path workDir){
        try{
            Path root=workDir.toAbsolutePath().normalize();
            GitCommand.Result top=GitCommand.run(root,Arrays.asList("rev-parse","--show-toplevel"),5000,64*1024);
            Path repoRoot=top.exitCode==0?Paths.get(top.text().trim()).toAbsolutePath().normalize():root;
            Path backup=backupBeforeRestore(change,root);
            GitCommand.Result result=GitCommand.run(repoRoot,restoreCommand(change.repoRelative),5000,1024*1024);
            if(result.exitCode!=0)
                return result.stderr==null||result.stderr.trim().isEmpty()?"还原失败":result.stderr.trim();
            return "已还原 "+change.relative+"（工作区与暂存区都回到最近一次提交的版本"
                    +(backup!=null?"；原文件已留底到 "+backup:"；原文件未能留底")+"）";
        }catch(Exception failed){return "还原失败: "+failed.getMessage();}
    }

    /** 从最近一次提交检出。以前是 `checkout -- <路径>`：它只动工作区，已经 git add 暂存的改动会原样留下，
     *  界面却提示“已还原”并把条目从列表里删掉；而且路径里的 [ * ? 会被 Git 当成通配符，可能还原到别的文件。
     *  --literal-pathspecs 让路径按字面量匹配。路径在 `--` 之后，以 `-` 开头的文件名也安全。 */
    static List<String> restoreCommand(String repoRelative){
        return Arrays.asList("--literal-pathspecs","checkout","HEAD","--",repoRelative);
    }

    /** 还原前把工作区里的这份文件留一份底：撤销（含已暂存）改动不可逆，留底后至少能手动找回。
     *  文件已不存在（工作区里被删除）时没有东西可留；留不了底不阻止还原。 */
    static Path backupBeforeRestore(Change change,Path workDir){
        try{
            if(change.path==null||!java.nio.file.Files.isRegularFile(change.path))return null;
            Path dir=workDir.resolve(".minion").resolve("restore-backup");
            java.nio.file.Files.createDirectories(dir);
            return java.nio.file.Files.copy(change.path,dir.resolve(System.currentTimeMillis()+"-"+change.relative));
        }catch(Exception failed){return null;}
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
