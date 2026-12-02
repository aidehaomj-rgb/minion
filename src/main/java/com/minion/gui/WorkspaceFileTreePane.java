package com.minion.gui;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.scene.control.*;
import javafx.scene.layout.BorderPane;
import javafx.util.Duration;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import com.minion.core.tools.PathIdentity;

/** Lazy project tree with bounded directory handles and a debounced WatchService refresh loop. */
final class WorkspaceFileTreePane extends BorderPane implements AutoCloseable {
    private static final Set<String> SKIP=new HashSet<String>(Arrays.asList(
            ".git",".minion",".session","node_modules","target","build","dist"));
    private static final int MAX_CHILDREN=2000;
    private final TreeView<Path> tree=new TreeView<Path>();
    private final Consumer<Path> open;
    private final Label status=new Label();
    private final WatchService watch;
    private final Thread watcher;
    private final ExecutorService listing=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"minion-workspace-list");t.setDaemon(true);return t;
    });
    private final Map<Path,WatchKey> keys=new ConcurrentHashMap<Path,WatchKey>();
    private final Set<Path> dirty=ConcurrentHashMap.newKeySet();
    private final PauseTransition debounce=new PauseTransition(Duration.millis(300));
    private final AtomicLong generation=new AtomicLong();
    private volatile boolean closed;
    private volatile Path root;

    WorkspaceFileTreePane(Consumer<Path> open)throws IOException{
        this.open=open;
        tree.setShowRoot(true);
        tree.setCellFactory(v->new TreeCell<Path>(){
            @Override protected void updateItem(Path path,boolean empty){
                super.updateItem(path,empty);
                TreeItem<Path> item=getTreeItem();
                boolean dir=item instanceof DirectoryTreeItem&&((DirectoryTreeItem)item).directory;
                setText(empty||path==null?null:path.getFileName()==null?path.toString():path.getFileName().toString());
                setGraphic(empty||path==null?null:new Label(dir?"▸":"·"));
            }
        });
        tree.setOnMouseClicked(e->{
            if(e.getClickCount()==2){
                TreeItem<Path> selected=tree.getSelectionModel().getSelectedItem();
                if(selected instanceof DirectoryTreeItem&&!((DirectoryTreeItem)selected).directory
                        &&selected.getValue()!=null)open.accept(selected.getValue());
            }
        });
        Button refresh=new Button("刷新");
        refresh.setOnAction(e->reload());
        status.getStyleClass().add("artifact-meta");
        javafx.scene.layout.Region spacer=new javafx.scene.layout.Region();
        javafx.scene.layout.HBox.setHgrow(spacer,javafx.scene.layout.Priority.ALWAYS);
        setTop(new javafx.scene.layout.HBox(8,new Label("项目文件"),status,spacer,refresh));
        setCenter(tree);
        watch=FileSystems.getDefault().newWatchService();
        watcher=new Thread(this::watchLoop,"minion-workspace-watch");
        watcher.setDaemon(true);watcher.start();
        debounce.setOnFinished(e->flushDirty());
    }

    void setRoot(Path root){
        generation.incrementAndGet();cancelAllKeys();dirty.clear();
        if(root==null)this.root=null;
        else try{this.root=PathIdentity.canonical(root);}catch(IOException unavailable){this.root=root.toAbsolutePath().normalize();}
        reload();
    }

    private void reload(){
        generation.incrementAndGet();cancelAllKeys();dirty.clear();
        Path current=root;
        if(current==null||!Files.isDirectory(current)){
            tree.setRoot(null);status.setText("无活动工作区");return;
        }
        DirectoryTreeItem rootItem=new DirectoryTreeItem(current,true);
        rootItem.setExpanded(true);
        tree.setRoot(rootItem);
        status.setText(current.getFileName()==null?current.toString():current.getFileName().toString());
        register(current);
    }

    private void loadChildrenAsync(DirectoryTreeItem parent){
        if(parent==null||!parent.directory||closed)return;
        Path dir=parent.getValue();
        if(dir==null)return;
        final long ticket=generation.get();
        listing.submit(()->{
            List<Entry> rows=children(dir);
            Platform.runLater(()->{
                if(closed||ticket!=generation.get()||parent.getValue()==null)return;
                List<TreeItem<Path>> items=new ArrayList<TreeItem<Path>>();
                for(Entry row:rows)items.add(new DirectoryTreeItem(row.path,row.directory));
                parent.getChildren().setAll(items);
            });
        });
    }

    private List<Entry> children(Path dir){
        List<Entry> out=new ArrayList<Entry>();
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){
            List<Path> paths=new ArrayList<Path>();
            for(Path p:stream){
                if(paths.size()>=MAX_CHILDREN)break;
                if(SKIP.contains(p.getFileName().toString().toLowerCase(Locale.ROOT)))continue;
                if(Files.isSymbolicLink(p))continue;
                try{
                    Path real=p.toRealPath();
                    if(root==null||!real.startsWith(root))continue;
                    paths.add(real);
                }catch(Exception ignored){ }
            }
            paths.sort(Comparator.comparing((Path p)->!Files.isDirectory(p))
                    .thenComparing(p->p.getFileName().toString(),String.CASE_INSENSITIVE_ORDER));
            for(Path p:paths)out.add(new Entry(p,Files.isDirectory(p)));
        }catch(IOException ignored){ }
        return out;
    }
    TreeView<Path> treeForTest(){return tree;}

    private void register(Path dir){
        if(dir==null||closed||keys.containsKey(dir))return;
        try{
            WatchKey key=dir.register(watch,StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_DELETE,StandardWatchEventKinds.ENTRY_MODIFY);
            keys.put(dir,key);
        }catch(Exception ignored){ }
    }

    private void unregister(Path dir){
        if(dir==null)return;
        WatchKey key=keys.remove(dir);
        if(key!=null)key.cancel();
    }
    private void cancelSubtree(Path dir){
        if(dir==null)return;
        for(Path registered:new ArrayList<Path>(keys.keySet()))
            if(registered.equals(dir)||registered.startsWith(dir))unregister(registered);
    }

    private void cancelAllKeys(){
        for(WatchKey key:keys.values())key.cancel();
        keys.clear();
    }

    private void watchLoop(){
        while(!closed){
            try{
                WatchKey key=watch.poll(1,TimeUnit.SECONDS);
                if(key==null)continue;
                Path dir=(Path)key.watchable();
                boolean changed=false;
                for(WatchEvent<?> event:key.pollEvents()){
                    if(event.kind()!=StandardWatchEventKinds.OVERFLOW){
                        dirty.add(dir);
                        changed=true;
                    }
                }
                if(!key.reset()){
                    keys.remove(dir);
                    dirty.add(dir);
                    changed=true;
                }
                if(changed)Platform.runLater(debounce::playFromStart);
            }catch(InterruptedException stopped){Thread.currentThread().interrupt();return;}
            catch(Exception ignored){ }
        }
    }

    /** 不在界面上（工作区已收起）：看门线程照常收事件，flushDirty 直接返回并保留脏标记，resume 时补刷一次 */
    private volatile boolean suspended;

    void suspend(){suspended=true;}

    void resume(){
        if(closed||!suspended)return;
        suspended=false;
        if(!dirty.isEmpty())Platform.runLater(this::flushDirty);
    }

    private void flushDirty(){
        if(closed||suspended||tree.getRoot()==null)return;
        List<Path> paths=new ArrayList<Path>(dirty);dirty.clear();
        for(Path dir:paths){
            TreeItem<Path> item=find(tree.getRoot(),dir);
            if(item instanceof DirectoryTreeItem){
                cancelSubtree(dir);
                register(dir);
                item.getChildren().clear();
                if(item.isExpanded())loadChildrenAsync((DirectoryTreeItem)item);
            }
        }
    }

    private void onExpanded(DirectoryTreeItem item,boolean expanded){
        if(expanded){
            register(item.getValue());
            if(item.getChildren().isEmpty())loadChildrenAsync(item);
        }else{
            cancelSubtree(item.getValue());
        }
    }

    private static TreeItem<Path> find(TreeItem<Path> node,Path path){
        if(node==null)return null;
        if(path.equals(node.getValue()))return node;
        if(!node.isExpanded())return null;
        for(TreeItem<Path> child:node.getChildren()){
            TreeItem<Path> hit=find(child,path);if(hit!=null)return hit;
        }
        return null;
    }

    private final class DirectoryTreeItem extends TreeItem<Path>{
        final boolean directory;
        DirectoryTreeItem(Path path,boolean directory){
            super(path);this.directory=directory;
            expandedProperty().addListener((o,a,b)->onExpanded(this,b));
        }
        @Override public boolean isLeaf(){return !directory;}
    }

    private static final class Entry{
        final Path path;final boolean directory;
        Entry(Path path,boolean directory){this.path=path;this.directory=directory;}
    }

    @Override public void close(){
        closed=true;generation.incrementAndGet();debounce.stop();cancelAllKeys();
        try{watch.close();}catch(IOException ignored){}
        watcher.interrupt();listing.shutdownNow();tree.setRoot(null);
    }
}
