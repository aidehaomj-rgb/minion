package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.TreeItem;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.*;

import static org.junit.Assert.*;

public class WorkspaceFileTreePaneTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void subdirectoriesExposeExpandableTreeItems()throws Exception{
        new JFXPanel();
        Path root=tmp.newFolder("project").toPath();
        Files.createDirectories(root.resolve("src/pkg"));
        Files.write(root.resolve("src/pkg/App.java"),"class App {}".getBytes("UTF-8"));
        WorkspaceFileTreePane pane=fx(()->new WorkspaceFileTreePane(path->{ }));
        try{
            fx(()->{pane.setRoot(root);return null;});
            TreeItem<Path> src=null;
            long deadline=System.currentTimeMillis()+5000;
            while(System.currentTimeMillis()<deadline&&src==null){
                src=fx(()->{
                    TreeItem<Path> rootItem=pane.treeForTest().getRoot();
                    if(rootItem==null)return null;
                    for(TreeItem<Path> child:rootItem.getChildren())
                        if(child.getValue().getFileName().toString().equals("src"))return child;
                    return null;
                });
                if(src==null)Thread.sleep(30);
            }
            assertNotNull("文件树应异步加载子目录",src);
            assertFalse("目录节点不能被 JavaFX 当作叶子",src.isLeaf());
        }finally{fx(()->{pane.close();return null;});}
    }

    @Test public void refreshingDirtyDirectoryKeepsItsWatcherRegistered()throws Exception{
        new JFXPanel();
        Path root=tmp.newFolder("watched").toPath();
        Files.write(root.resolve("a.txt"),"a".getBytes("UTF-8"));
        WorkspaceFileTreePane pane=fx(()->new WorkspaceFileTreePane(path->{ }));
        try{
            fx(()->{pane.setRoot(root);return null;});
            Path canonical=fx(()->field(pane,"root"));
            fx(()->{
                java.util.Set<Path> dirty=field(pane,"dirty");
                dirty.add(canonical);
                java.lang.reflect.Method flush=WorkspaceFileTreePane.class.getDeclaredMethod("flushDirty");
                flush.setAccessible(true);flush.invoke(pane);
                return null;
            });
            fx(()->{
                java.util.Map<Path,?> keys=field(pane,"keys");
                assertTrue("刷新目录后必须重新注册自身 WatchKey",keys.containsKey(canonical));
                return null;
            });
        }finally{fx(()->{pane.close();return null;});}
    }

    @SuppressWarnings("unchecked")
    private static <T>T field(Object owner,String name)throws Exception{
        java.lang.reflect.Field field=owner.getClass().getDeclaredField(name);
        field.setAccessible(true);return (T)field.get(owner);
    }

    private static <T>T fx(Callable<T> task)throws Exception{
        FutureTask<T> future=new FutureTask<T>(task);Platform.runLater(future);return future.get(10,TimeUnit.SECONDS);
    }
}
