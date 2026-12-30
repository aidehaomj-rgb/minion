package com.minion.gui;

import com.minion.core.diff.HunkRevert;
import com.minion.core.diff.LineDiff;
import com.minion.core.diff.DiffAnnotations;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.TextFiles;
import com.minion.core.tools.dev.GitCommand;
import com.minion.gui.artifact.UnifiedDiffView;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/** Git changes and diff reviewer for the right workspace（W14：彩色分块对照、文件筛选、整文件与块级回滚）。 */
final class WorkspaceChangesPane extends BorderPane {
    /** 一次对照最多读这么多字节：再大的文件不做逐行对照（只提示） */
    static final int MAX_DIFF_BYTES = 2 * 1024 * 1024;
    /** 文件列表的分类筛选，第一项是“全部” */
    static final List<String> GROUPS = Arrays.asList("全部", "未暂存改动", "已暂存", "未跟踪", "删除或重命名");

    private final ObservableList<Change> all = FXCollections.observableArrayList();
    private final FilteredList<Change> filtered = new FilteredList<Change>(all, change -> true);
    private final ListView<Change> files = new ListView<Change>(filtered);
    private final StackPane diffHost = new StackPane();
    private final Label placeholder = new Label();
    private final ObjectProperty<UnifiedDiffView> diffView = new SimpleObjectProperty<UnifiedDiffView>();
    private final TextField filter = new TextField();
    private final ComboBox<String> group = new ComboBox<String>();
    private final Label status = new Label();
    /** 2.4.46（53 B2-c）：工作目录不是 Git 仓库时接在状态行后面的一句口径。这里只统计工作目录的未提交改动，本会话的产物在「预览」页 */
    static final String NOT_A_REPOSITORY_NOTE = "；Git 变更列表只统计工作目录的未提交改动，本会话的产物请到「预览」页查看";
    private final java.util.function.Consumer<Path> open;
    private SessionHandle handle;
    /** 当前对照的那个文件，以及对照时看到的两个字节串（块回滚动手前要核对它们没变） */
    private Change shown;
    private volatile byte[] workingSeen, headSeen;
    private volatile long viewGeneration;
    /** 差异读取单独计数：与列表刷新共用一个代次时，用户在刷新途中点另一行会让那次刷新的结果被丢弃，状态栏停在“正在读取…” */
    private volatile long diffGeneration;
    private volatile long restoreGeneration;
    /** M4-B：变更行内批注（只存在内存；按当前会话的变更面板保留，切换会话清空） */
    private final DiffAnnotations annotations = new DiffAnnotations();
    private final Button sendAnnotations = new Button("发给 Agent 修正");
    private java.util.function.Predicate<String> promptSink;

    WorkspaceChangesPane(java.util.function.Consumer<Path> open){
        this.open=open;
        getStyleClass().add("workspace-changes");
        Button refresh=new Button("刷新");refresh.setOnAction(e->refresh(null));
        Button openFile=new Button("打开文件");
        openFile.disableProperty().bind(files.getSelectionModel().selectedItemProperty().isNull());
        openFile.setOnAction(e->{Change c=selected();if(c!=null)open.accept(c.path);});
        Button restoreFile=new Button("还原所选");
        restoreFile.disableProperty().bind(files.getSelectionModel().selectedItemProperty().isNull());
        restoreFile.setOnAction(e->restoreSelected());
        Button copyDiff=new Button("复制差异");
        copyDiff.disableProperty().bind(Bindings.isNull(diffView));
        copyDiff.setOnAction(e->copyDiff());
        sendAnnotations.setTooltip(new Tooltip("把批注按文件 / 行号 / 上下文整理后送入当前会话输入框"));
        sendAnnotations.setDisable(true);
        sendAnnotations.setOnAction(e->sendAnnotationsToInput());
        status.getStyleClass().add("artifact-meta");
        Region spacer=new Region();HBox.setHgrow(spacer,Priority.ALWAYS);
        HBox tools=new HBox(8,new Label("Git 变更"),status,spacer,refresh,openFile,restoreFile,copyDiff,sendAnnotations);
        tools.setAlignment(Pos.CENTER_LEFT);setTop(tools);
        filter.setPromptText("筛选文件…");
        filter.textProperty().addListener((o,a,b)->refilter());
        group.getItems().addAll(GROUPS);group.getSelectionModel().selectFirst();
        group.valueProperty().addListener((o,a,b)->refilter());
        files.setCellFactory(v->new ListCell<Change>(){
            @Override protected void updateItem(Change item,boolean empty){
                super.updateItem(item,empty);setText(empty||item==null?null:item.label());
            }
        });
        files.getSelectionModel().selectedItemProperty().addListener((o,a,b)->loadDiff(b));
        placeholder.getStyleClass().add("artifact-meta");placeholder.setWrapText(true);
        diffHost.getChildren().add(placeholder);
        SplitPane split=new SplitPane(files,diffHost);split.setDividerPositions(.32);
        setCenter(split);
        Label hint=new Label("回滚都要先确认，动手前留底到 .minion/restore-backup：还原所选 = 整个文件回到最近一次提交；块上的「回滚此块」= 只撤销那一处。右键任意变更行可写批注，再点「发给 Agent 修正」按文件/行号/上下文整理到当前会话输入框。");
        hint.setWrapText(true);hint.getStyleClass().add("artifact-meta");
        setBottom(new VBox(6,filter,group,hint));
    }

    void setSession(SessionHandle handle){
        if(handle==null||this.handle!=handle){annotations.clear();updateAnnotationButton();}
        this.handle=handle;
        restoreGeneration++;
        refresh(null);
    }

    void setPromptSink(java.util.function.Predicate<String> sink){this.promptSink=sink;}

    DiffAnnotations annotations(){return annotations;}

    void refresh(){refresh(null);}

    /** 重新读取文件列表。keep 非 null 时刷新后重新选回这个路径的文件（块回滚之后用） */
    void refresh(Path keep){
        // 先换代次：清空界面时在途的读取结果也不能再落回来（切项目后把旧项目的文件列表显示出来）
        long ticket=++viewGeneration;diffGeneration++;
        SessionHandle current=handle;
        if(current==null||current.loop==null){
            all.clear();showDiff(null,null);
            placeholder.setText("无活动会话");status.setText("无活动会话");return;
        }
        Path root=Paths.get(current.loop.workspace().workDir()).toAbsolutePath().normalize();
        all.clear();showDiff(null,null);status.setText("正在读取…");
        Thread worker=new Thread(()->{
            List<Change> rows=new ArrayList<Change>();String error="";boolean cut=false,notARepository=false;
            try{
                GitCommand.Result top=GitCommand.run(root,Arrays.asList("rev-parse","--show-toplevel"),5000,64*1024);
                if(top.exitCode!=0){notARepository=true;throw new IllegalStateException(top.stderr==null||top.stderr.trim().isEmpty()
                        ?"当前目录不是 Git 仓库":top.stderr.trim());}
                Path repoRoot=Paths.get(top.text().trim()).toAbsolutePath().normalize();
                GitCommand.Result result=GitCommand.run(repoRoot,Arrays.asList(
                        "-c","core.quotepath=false","status","--porcelain=v1","-z",
                        "--untracked-files=all","--","."),8000,2*1024*1024);
                if(result.exitCode!=0)error=result.stderr==null?"Git status 失败":result.stderr.trim();
                else {rows.addAll(parseStatus(result.bytes,repoRoot,root));cut=result.truncated;}
            }catch(Exception failed){error=failed.getMessage();}
            final String message=error==null?"":error;final List<Change> ready=rows;final boolean truncated=cut;final boolean noRepository=notARepository;
            final Path keepPath=keep;
            Platform.runLater(()->{
                if(ticket!=viewGeneration)return;
                all.setAll(ready);
                // Git 输出被截断时列表不完整：要说出来，不能让用户以为只有这些变更
                status.setText(!message.isEmpty()?"读取失败: "+message+(noRepository?NOT_A_REPOSITORY_NOTE:"")
                        :ready.size()+" 个文件"+(truncated?"（文件太多，列表不完整）":""));
                Change again=null;
                for(Change change:ready)if(keepPath!=null&&change.path.equals(keepPath))again=change;
                // 块回滚之后重新选回同一个文件：选中会重新对照（文件已经变了，旧的那份对照不能留）
                if(again!=null)files.getSelectionModel().select(again);
                else if(!files.getItems().isEmpty())files.getSelectionModel().selectFirst();
                else showDiff(null,null);
            });
        },"minion-workspace-git");
        worker.setDaemon(true);worker.start();
    }

    private Change selected(){return files.getSelectionModel().getSelectedItem();}

    private void refilter(){
        filtered.setPredicate(change->visible(change,filter.getText(),group.getValue()));
        if(files.getItems().isEmpty())showDiff(null,null);
    }

    /** 文件列表的筛选：路径里含关键字（不分大小写），并且属于所选的那一类 */
    static boolean visible(Change change,String query,String category){
        if(change==null)return false;
        if(query!=null&&!query.trim().isEmpty()){
            String needle=query.trim().toLowerCase(Locale.ROOT);
            if(!change.repoRelative.toLowerCase(Locale.ROOT).contains(needle))return false;
        }
        String chosen=category==null?GROUPS.get(0):category;
        if(GROUPS.get(0).equals(chosen))return true;
        if(GROUPS.get(1).equals(chosen))return change.unstaged();
        if(GROUPS.get(2).equals(chosen))return change.staged();
        if(GROUPS.get(3).equals(chosen))return change.untracked();
        if(GROUPS.get(4).equals(chosen))return change.code.contains("D")||change.code.contains("R");
        return true;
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
                if(Files.exists(resolved)){
                    try{
                        String realRoot=lexicalWork.toRealPath().toString().toLowerCase(Locale.ROOT);
                        String realFile=resolved.toRealPath().toString().toLowerCase(Locale.ROOT);
                        if(!realFile.equals(realRoot)&&!realFile.startsWith(realRoot+java.io.File.separator))continue;
                    }catch(java.io.IOException unresolvedLink){continue;}
                }
                String repoRelative=repoRoot.relativize(resolved).toString().replace('\\','/');
                out.add(new Change(code,code.trim(),resolved,repoRelative));
            }catch(RuntimeException invalid){ /* Git can report an unrepresentable path; skip one row, not the page. */ }
        }
        return out;
    }

    // ==================== 差异视图 ====================

    /** 一个文件的对照内容。note 为 null = 可以逐行对照；否则 note 就是给用户看的那句话（二进制 / 太大 / 读不了） */
    static final class DiffContent{
        final byte[] working,head;
        final List<String> before,after;
        final String note;
        DiffContent(byte[] working,byte[] head,String note){
            this.working=working;this.head=head;this.note=note;
            before=head==null?Collections.<String>emptyList():LineDiff.lines(TextFiles.decode(head).text);
            after=working==null||working.length==0?Collections.<String>emptyList():LineDiff.lines(TextFiles.decode(working).text);
        }
        boolean same(){return before.equals(after);}
    }

    /** 读一个文件的对照内容：现在的文件，与最近一次提交里的那一份（未跟踪的新文件没有后一方） */
    static DiffContent readDiff(Change change,Path workDir){
        try{
            Path root=workDir.toAbsolutePath().normalize();
            byte[] working=Files.isRegularFile(change.path)?Files.readAllBytes(change.path):new byte[0];
            byte[] head=headBlob(repoRoot(root),change.repoRelative);
            if(working.length>MAX_DIFF_BYTES||head!=null&&head.length>MAX_DIFF_BYTES)
                return new DiffContent(working,head,"文件太大（超过 "+(MAX_DIFF_BYTES/1024/1024)+" MB），不做逐行对照");
            if(binary(working)||binary(head))return new DiffContent(working,head,"二进制文件，不显示逐行差异");
            return new DiffContent(working,head,null);
        }catch(Exception failed){return new DiffContent(null,null,"无法读取差异: "+failed.getMessage());}
    }

    /** 开头一段里有 NUL 字节就当二进制（Git 的口径） */
    static boolean binary(byte[] data){
        if(data==null)return false;
        for(int i=0;i<Math.min(data.length,8000);i++)if(data[i]==0)return true;
        return false;
    }

    static Path repoRoot(Path root) throws Exception {
        GitCommand.Result top=GitCommand.run(root,Arrays.asList("rev-parse","--show-toplevel"),5000,64*1024);
        return top.exitCode==0?Paths.get(top.text().trim()).toAbsolutePath().normalize():root;
    }

    /** 最近一次提交里的那一份；提交里没有这个文件（未跟踪、只在暂存区新增）返回 null。
     *  读取上限比对照上限多 1 个字节：被截断的那一份正好超出上限，按“太大”处理 */
    static byte[] headBlob(Path repoRoot,String repoRelative) throws Exception {
        GitCommand.Result result=GitCommand.run(repoRoot,
                Arrays.asList("--literal-pathspecs","show","HEAD:"+repoRelative),5000,MAX_DIFF_BYTES+1);
        return result.exitCode!=0?null:result.bytes;
    }

    private void loadDiff(Change change){
        long ticket=++diffGeneration;
        if(change==null||handle==null||handle.loop==null){showDiff(null,null);return;}
        SessionHandle current=handle;
        Path root=Paths.get(current.loop.workspace().workDir());
        Thread worker=new Thread(()->{
            final DiffContent ready=readDiff(change,root);
            Platform.runLater(()->{if(ticket==diffGeneration)showDiff(change,ready);});
        },"minion-workspace-git-diff");
        worker.setDaemon(true);worker.start();
    }

    /** 把对照画出来。content 为 null = 清空；note 非 null = 只显示那句话 */
    private void showDiff(Change change,DiffContent content){
        UnifiedDiffView view=diffView.get();
        if(view!=null){diffHost.getChildren().remove(view);diffView.set(null);}
        shown=null;workingSeen=null;headSeen=null;
        if(content==null){placeholder.setText("");setPlaceholder(true);return;}
        if(content.note!=null){placeholder.setText(content.note);setPlaceholder(true);return;}
        if(content.same()){placeholder.setText("与最近一次提交相比没有文本差异（改动只在暂存区，或只是换行符 / 权限变了）。");setPlaceholder(true);return;}
        shown=change;workingSeen=content.working;headSeen=content.head;
        UnifiedDiffView fresh=new UnifiedDiffView(content.before,content.after);
        fresh.fillHeight();
        final Change target=change;
        fresh.setAnnotationLookup(row->{
            DiffAnnotations.Annotation found=annotations.get(target.repoRelative,row.oldNumber,row.newNumber);
            return found==null?null:found.comment;
        });
        fresh.setLineAnnotationHandler(new UnifiedDiffView.LineAnnotationHandler(){
            @Override public void annotate(LineDiff.Row row,List<String> before,List<String> after,String existing){
                editAnnotation(target,row,before,after,existing);
            }
            @Override public void remove(LineDiff.Row row){
                if(shown!=target)return;
                if(annotations.remove(target.repoRelative,row.oldNumber,row.newNumber)){
                    refreshAnnotationMarks();
                    status.setText("已删除批注（剩余 "+annotations.size()+" 条）");
                }
            }
        });
        // 块级回滚只给“提交里有、工作区里也有、不是未跟踪”的文件：其余情况整文件还原就够了
        if(content.head!=null&&Files.isRegularFile(change.path)&&!change.code.contains("?"))
            fresh.setHunkAction("回滚此块",hunk->revertHunk(change,hunk));
        diffView.set(fresh);
        setPlaceholder(false);
        diffHost.getChildren().add(fresh);
    }

    // ==================== M4-B：Diff 行内批注 ====================

    private void editAnnotation(final Change target,final LineDiff.Row row,List<String> before,List<String> after,String existing){
        if(shown!=target||row==null||row.sign=='.')return;
        final long ticket=diffGeneration;
        final TextArea area=new TextArea(existing==null?"":existing);
        area.setWrapText(true);
        area.setPrefRowCount(3);
        area.setPromptText("写一句希望 Agent 怎么改（最多 "+DiffAnnotations.MAX_COMMENT_CHARS+" 字）");
        Dialog<String> dialog=new Dialog<String>();
        dialog.setTitle("变更行批注");
        dialog.setHeaderText(target.repoRelative+" · "+(row.newNumber>0?"新行 "+row.newNumber:row.oldNumber>0?"旧行 "+row.oldNumber:"行 ?"));
        dialog.getDialogPane().setContent(new VBox(6,new Label("批注（可编辑/保存/取消，最多 "+DiffAnnotations.MAX_COMMENT_CHARS+" 字）："),area));
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.CANCEL,ButtonType.OK);
        dialog.setResultConverter(button->button==ButtonType.OK?area.getText():null);
        Theme.style(dialog);
        try{if(getScene()!=null&&getScene().getWindow()!=null)dialog.initOwner(getScene().getWindow());}catch(Exception ignored){ }
        Optional<String> result=dialog.showAndWait();
        if(!result.isPresent())return;   // 取消：不改动已有批注
        if(ticket!=diffGeneration||shown!=target){
            status.setText("对照已切换，批注未保存；请重新打开该文件后再写");
            return;
        }
        applyAnnotation(target,row,result.get(),before,after);
    }

    /** 纯逻辑 / 测试入口：清洗并保存一条批注，刷新行尾标记与按钮状态 */
    boolean applyAnnotation(Change target,LineDiff.Row row,String rawComment,List<String> before,List<String> after){
        if(target==null||row==null||row.sign=='.'){
            status.setText("请选择一条变更行后再写批注");
            return false;
        }
        DiffAnnotations.Annotation annotation=DiffAnnotations.of(target.repoRelative,row.oldNumber,row.newNumber,
                row.text,rawComment,before,after);
        if(annotation==null){
            status.setText("批注不能为空（或这一行没有可定位的行号）");
            return false;
        }
        if(annotations.put(annotation)==null){
            status.setText("批注数量已达上限（"+DiffAnnotations.MAX_ANNOTATIONS+" 条）");
            return false;
        }
        refreshAnnotationMarks();
        status.setText("已保存批注（共 "+annotations.size()+" 条）；可点「发给 Agent 修正」");
        return true;
    }

    private void refreshAnnotationMarks(){
        UnifiedDiffView view=diffView.get();
        if(view!=null)view.refreshAnnotations();
        updateAnnotationButton();
    }

    private void updateAnnotationButton(){
        boolean empty=annotations.isEmpty();
        sendAnnotations.setDisable(empty);
        sendAnnotations.setTooltip(new Tooltip(empty?"还没有批注：右键变更行写一句批注"
                :"把 "+annotations.size()+" 条批注按文件 / 行号 / 上下文整理到当前会话输入框"));
    }

    /** 一键把批注整理成结构化文本送入当前会话输入框（不自动发送，由用户确认后发送） */
    boolean sendAnnotationsToInput(){
        if(annotations.isEmpty()){status.setText("还没有批注：右键变更行先写一句");return false;}
        SessionHandle current=handle;
        if(current==null||current.deleted||current.session==null){
            status.setText("当前会话已关闭或未打开，批注只保留在内存中");
            return false;
        }
        String prompt=annotations.formatForAgent();
        if(prompt.isEmpty()){status.setText("还没有可发送的批注");return false;}
        if(promptSink==null||!promptSink.test(prompt)){
            status.setText("批注已整理好，但当前输入框不可用（请先打开一个对话）");
            return false;
        }
        status.setText("已把 "+annotations.size()+" 条批注整理到当前会话输入框，请确认后发送");
        return true;
    }

    private void setPlaceholder(boolean on){
        placeholder.setVisible(on);placeholder.setManaged(on);
    }

    private void copyDiff(){
        UnifiedDiffView view=diffView.get();
        if(view==null||shown==null)return;
        try{
            ClipboardContent content=new ClipboardContent();
            content.putString("对比 "+shown.repoRelative+"（最近一次提交 → 现在）\n"+view.toPlainText());
            Clipboard.getSystemClipboard().setContent(content);
            status.setText("差异已复制到剪贴板");
        }catch(Exception failed){status.setText("复制失败");}
    }

    // ==================== 回滚 ====================

    private void restoreSelected(){
        Change change=selected();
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
                    all.remove(change);
                    if(files.getItems().isEmpty())showDiff(null,null);
                    else if(selected()==null)files.getSelectionModel().selectFirst();
                }
                status.setText(ready);
            });
        },"minion-workspace-git-restore");
        worker.setDaemon(true);worker.start();
    }

    /** 块级回滚：先确认，再把选中的那一处换回去，然后重新对照并刷新列表（文件可能与提交一致了，条目要消失） */
    private void revertHunk(Change change,LineDiff.Hunk hunk){
        SessionHandle current=handle;
        if(current==null||current.loop==null)return;
        // 和 restoreSelected 一样：进确认框之前先取票、先把对照时看到的那两个字节串攥在手里。框是模态的，但会话仍可能
        // 被别处切走（切走时会换代次）——以前是关了框才取票、也不核会话，回滚就落到了新切过来的那个会话头上（2026-12-10 审计 P1 #29）
        long ticket=++restoreGeneration;
        final byte[] working=workingSeen,head=headSeen;
        Alert confirm=new Alert(Alert.AlertType.CONFIRMATION,
                "回滚 "+change.repoRelative+" 的一处改动？\n"
                + "只撤销选中的这一块："+hunk.newCount+" 行新内容换回原来的 "+hunk.oldCount+" 行，文件里其它改动保留。\n"
                + "回滚前会把当前文件留一份底到 .minion/restore-backup，需要时可以手动找回。",
                ButtonType.CANCEL,ButtonType.OK);
        confirm.setHeaderText("回滚这一块");Theme.style(confirm);
        try{if(getScene()!=null&&getScene().getWindow()!=null)confirm.initOwner(getScene().getWindow());}catch(Exception ignored){ }
        if(confirm.showAndWait().orElse(ButtonType.CANCEL)!=ButtonType.OK)return;
        if(handle!=current||ticket!=restoreGeneration)return;
        status.setText("正在回滚 "+change.relative+" 的一处改动…");
        Path workDir=Paths.get(current.loop.workspace().workDir());
        Thread worker=new Thread(()->{
            final String ready=revertHunk(change,workDir,hunk,working,head);
            Platform.runLater(()->{
                if(handle!=current||ticket!=restoreGeneration)return;
                status.setText(ready);
                if(ready.startsWith("已回滚 "))refresh(change.path);
            });
        },"minion-workspace-git-hunk");
        worker.setDaemon(true);worker.start();
    }

    /** 把一个变更块反过来套用（块级回滚，W14）。对照时看到的两个字节串要原样传进来：动手前再读一遍，对不上就不动
     *  （文件在对照之后变过）。写入之前再核一次路径：列表是刚才列的，这中间文件可能被换成链接、或者这条记录根本不是
     *  从当前项目的列表里来的（2026-12-10 审计 P1 #29）。不碰界面，可脱离窗口用真实 Git 仓库测试。
     *  返回给状态栏的文案，以“已回滚 ”开头表示成功。 */
    static String revertHunk(Change change,Path workDir,LineDiff.Hunk hunk,byte[] workingSeen,byte[] headSeen){
        try{
            if(workingSeen==null||headSeen==null||hunk==null)return "没有可回滚的对照（文件在对照之后变过？请刷新后重试）";
            Path root=workDir.toAbsolutePath().normalize();
            if(change.path==null||Files.isSymbolicLink(change.path)
                    ||!com.minion.core.tools.PathsGuard.inside(root.toString(),change.path))
                return "文件不在当前项目里，或者是链接：没有回滚 "+change.repoRelative;
            byte[] workingNow=Files.readAllBytes(change.path);
            byte[] headNow=headBlob(repoRoot(root),change.repoRelative);
            if(!Arrays.equals(workingNow,workingSeen)||!Arrays.equals(headNow,headSeen))
                return "文件在对照之后变过，没有回滚；请刷新后重试";
            byte[] target=HunkRevert.revert(workingNow,headNow,hunk);
            Path backup=backupBeforeRestore(change,root);
            if(!Arrays.equals(Files.readAllBytes(change.path),workingNow))
                return "文件在回滚时又被改动，没有写入；请刷新后重试";
            AtomicFiles.writeBytes(change.path,target);
            return "已回滚 "+change.relative+" 的一处改动（"+hunk.newCount+" 行换回 "+hunk.oldCount+" 行"
                    +(backup!=null?"；回滚前的文件已留底到 "+backup:"；原文件未能留底")+"）";
        }catch(IllegalArgumentException mismatch){return mismatch.getMessage();}
        catch(Exception failed){return "回滚失败: "+failed.getMessage();}
    }

    /** 还原一个文件到最近一次提交的版本：先留底，再检出。不碰界面，可脱离窗口用真实 Git 仓库测试。
     *  返回给状态栏的文案，以“已还原 ”开头表示成功。 */
    static String restoreFile(Change change,Path workDir){
        try{
            Path root=workDir.toAbsolutePath().normalize();
            Path repoRoot=repoRoot(root);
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
     *  文件已不存在（工作区里被删除）时没有东西可留；留不了底不阻止还原。
     *  工作区里是符号链接的，留底留的是链接本身（指向哪儿）：以前顺着链接把它指向的文件内容拷进项目里，
     *  链接着项目外面的文件时等于把外面的内容带进了 .minion（2026-12-10 复核） */
    static Path backupBeforeRestore(Change change,Path workDir){
        try{
            if(change.path==null||!Files.isRegularFile(change.path))return null;
            Path dir=workDir.resolve(".minion").resolve("restore-backup");
            Files.createDirectories(dir);
            if(Files.isSymbolicLink(change.path)){
                Path note=dir.resolve(System.currentTimeMillis()+"-"+change.relative+".link.txt");
                Files.write(note,("还原前这里是符号链接，指向："+Files.readSymbolicLink(change.path)
                        +System.lineSeparator()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return note;
            }
            return Files.copy(change.path,dir.resolve(System.currentTimeMillis()+"-"+change.relative));
        }catch(Exception failed){return null;}
    }

    static final class Change{
        final String code,relative,repoRelative;final Path path;
        /** 原样的两字符状态码（第一列 = 暂存区，第二列 = 工作区）；旧调用方给的可能是去过空格的，那就分不出暂存与未暂存 */
        final String raw;
        Change(String code,Path path,String repoRelative){this(code,code,path,repoRelative);}
        Change(String raw,String code,Path path,String repoRelative){
            this.raw=raw==null?"":raw;
            this.code=code;this.path=path;this.repoRelative=repoRelative;
            this.relative=path.getFileName().toString();
        }
        String label(){return (code.isEmpty()?"M":code)+"  "+repoRelative;}
        boolean staged(){return !raw.isEmpty()&&!Character.isWhitespace(raw.charAt(0))&&raw.charAt(0)!='?';}
        boolean unstaged(){return raw.length()>1&&!Character.isWhitespace(raw.charAt(1));}
        boolean untracked(){return raw.startsWith("??");}
    }
}
