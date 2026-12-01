package com.minion.gui.dialog;

import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.search.RipgrepSidecar;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Stage;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded project-source search through the bundled ripgrep sidecar. */
public final class ProjectSearchDialog {
    private static final int MAX_RESULTS=300;
    private static final Pattern HIT=Pattern.compile("^(.+?):(\\d+):(.*)$");
    private ProjectSearchDialog(){}

    public static void show(Stage owner,SessionHandle handle,Consumer<String> open){
        show(owner,()->handle,open);
    }

    /** 对话框是非模态的，开着期间可能切了对话：每次搜索取当前对话的项目，不固定在打开时的那一个 */
    public static void show(Stage owner,java.util.function.Supplier<SessionHandle> live,Consumer<String> open){
        SessionHandle handle=live.get();
        if(handle==null||handle.loop==null)return;
        Stage stage=new Stage();stage.initOwner(owner);stage.setTitle("搜索项目源码");
        TextField query=new TextField();query.setPromptText("输入文本或正则");
        Button search=new Button("搜索");
        Label status=new Label();
        ListView<Hit> rows=new ListView<Hit>();
        AtomicLong generation=new AtomicLong();
        AtomicReference<RipgrepSidecar.Guard> current=new AtomicReference<RipgrepSidecar.Guard>();
        rows.setCellFactory(v->new ListCell<Hit>(){
            @Override protected void updateItem(Hit hit,boolean empty){
                super.updateItem(hit,empty);setText(empty||hit==null?null:hit.display);
            }
        });
        rows.setOnMouseClicked(e->{
            if(e.getClickCount()!=2)return;
            Hit hit=rows.getSelectionModel().getSelectedItem();
            if(hit==null)return;
            open.accept(hit.file.toAbsolutePath().normalize()+"#L"+hit.line);
            stage.close();
        });
        Runnable run=()->{
            String value=query.getText()==null?"":query.getText().trim();
            if(value.isEmpty())return;
            SessionHandle active=live.get();
            if(active==null||active.loop==null){status.setText("没有活动对话");return;}
            final Path projectRoot=Paths.get(active.loop.workspace().workDir()).toAbsolutePath().normalize();
            stage.setTitle("搜索项目源码 · "+projectRoot.getFileName());
            long ticket=generation.incrementAndGet();
            RipgrepSidecar.Guard prior=current.getAndSet(null);if(prior!=null)prior.close();
            rows.getItems().clear();status.setText("搜索中…");
            Thread worker=new Thread(()->{
                List<Hit> found=new ArrayList<Hit>();
                java.util.concurrent.atomic.AtomicReference<String> error=
                        new java.util.concurrent.atomic.AtomicReference<String>("");
                String rg=RipgrepSidecar.resolve();
                if(rg==null)error.set("未找到随包 ripgrep");
                else{
                    ProcessBuilder pb=new ProcessBuilder(rg,"--line-number","--no-heading","--color","never",
                            "--max-filesize","2M","--glob","!.git/**","--glob","!.minion/**","--",value,".");
                    pb.directory(projectRoot.toFile());
                    RipgrepSidecar.Guard guard=null;
                    try{
                        guard=RipgrepSidecar.startGuarded(pb,"项目源码搜索");
                        RipgrepSidecar.Guard replaced=current.getAndSet(guard);
                        if(replaced!=null&&replaced!=guard)replaced.close();
                        final RipgrepSidecar.Guard started=guard;
                        Thread stderr=new Thread(()->{
                            try(BufferedReader reader=new BufferedReader(new InputStreamReader(
                                    started.process().getErrorStream(),StandardCharsets.UTF_8))){
                                StringBuilder out=new StringBuilder();
                                String line;while((line=reader.readLine())!=null&&out.length()<8000)out.append(line).append('\n');
                                if(out.length()>0)synchronized(found){error.set(out.toString().trim());}
                            }catch(Exception ignored){}
                        },"minion-project-search-stderr");
                        stderr.setDaemon(true);stderr.start();
                        try(BufferedReader reader=new BufferedReader(new InputStreamReader(
                                guard.process().getInputStream(),StandardCharsets.UTF_8))){
                            String line;
                            while(ticket==generation.get()&&found.size()<MAX_RESULTS
                                    &&(line=reader.readLine())!=null){
                                Hit hit=parse(projectRoot,line);if(hit!=null)found.add(hit);
                            }
                            if(found.size()>=MAX_RESULTS)guard.process().destroyForcibly();
                            guard.throwIfAborted();
                        }
                        guard.process().waitFor();guard.throwIfAborted();
                        stderr.join(2000);
                    }catch(InterruptedException cancelled){Thread.currentThread().interrupt();}
                    catch(Exception failed){if(ticket==generation.get()&&error.get().isEmpty())error.set(failed.getMessage());}
                    finally{if(guard!=null)guard.close();if(guard!=null)current.compareAndSet(guard,null);}
                }
                final String problem=error.get();final List<Hit> ready=new ArrayList<Hit>(found);
                Platform.runLater(()->{
                    if(ticket!=generation.get())return;
                    rows.setItems(FXCollections.observableArrayList(ready));
                    status.setText(statusText(ready.size(),ready.size()>=MAX_RESULTS,problem));
                });
            },"minion-project-search");
            worker.setDaemon(true);worker.start();
        };
        search.setOnAction(e->run.run());query.setOnAction(e->run.run());
        HBox top=new HBox(8,query,search);HBox.setHgrow(query,Priority.ALWAYS);
        VBox rootBox=new VBox(10,top,status,rows);
        rootBox.getStyleClass().addAll("minion-workbench","runtime-workbench");
        rootBox.setPadding(new Insets(12));VBox.setVgrow(rows,Priority.ALWAYS);
        Theme.apply(rootBox,Theme.activeId());
        Scene scene=new Scene(rootBox,760,520);
        scene.getStylesheets().addAll(Theme.STYLESHEET,Theme.WORKBENCH);
        stage.setScene(scene);
        stage.setOnHidden(e->{generation.incrementAndGet();RipgrepSidecar.Guard running=current.getAndSet(null);if(running!=null)running.close();});
        stage.show();query.requestFocus();
    }

    /** 状态文案：有结果时 stderr 只算提示（ripgrep 对读不了的文件会报警告，但照常输出匹配；以前结果列出来了却写“搜索失败”），
     *  没有结果才算失败。只取 stderr 第一行 */
    static String statusText(int hits,boolean capped,String problem){
        String first=problem==null?"":problem.split("\\R",2)[0].trim();
        if(hits>0)return hits+(capped?"+":"")+" 条（双击打开）"
                +(first.isEmpty()?"":"；部分文件未能搜索："+first);
        return first.isEmpty()?"没有匹配":"搜索失败: "+first;
    }

    static Hit parse(Path root,String raw){
        Matcher matcher=HIT.matcher(raw==null?"":raw);
        if(!matcher.find())return null;
        String relative=matcher.group(1);
        while(relative.startsWith(".\\")||relative.startsWith("./"))relative=relative.substring(2);
        try{
            Path file=root.resolve(relative).normalize();
            if(!PathsGuard.inside(root.toString(),file)||!Files.isRegularFile(file))return null;
            int line=Integer.parseInt(matcher.group(2));
            String preview=matcher.group(3)==null?"":matcher.group(3).trim();
            if(preview.length()>180)preview=preview.substring(0,180)+"…";
            return new Hit(file,line,file.getFileName()+" : "+line+"  "+preview);
        }catch(RuntimeException invalid){return null;}
    }

    static final class Hit{
        final Path file;final int line;final String display;
        Hit(Path file,int line,String display){this.file=file;this.line=line;this.display=display;}
    }
}
