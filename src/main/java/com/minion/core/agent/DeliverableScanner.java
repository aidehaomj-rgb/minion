package com.minion.core.agent;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 工作区交付扫描；2026-12-06 从已删除的死界面 WorkspaceFilesPane 原样迁入 core。 */
public final class DeliverableScanner {
    private static final int LIMIT=400;
    private static final Set<String> INTERNAL=new HashSet<String>(Arrays.asList(".git",".minion",".session"));

    private DeliverableScanner(){ }

    /** 递归不超过 3 层、检查不超过 2000 项、最多返回 400 个交付文件；不跟随链接或越出项目。 */
    public static List<Path> scan(Path base)throws IOException{
        Path realBase=base.toRealPath();
        List<Path> out=new ArrayList<Path>();
        scan(realBase,realBase,0,new int[]{0},new boolean[]{false},out);
        out.sort(Comparator.comparing(p->p.getFileName().toString(),String.CASE_INSENSITIVE_ORDER));
        return out;
    }
    private static void scan(Path realBase,Path dir,int depth,int[] checked,boolean[] limited,List<Path> out)throws IOException{
        if(depth>3||limited[0])return;
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){
            for(Path p:stream){
                if(Thread.currentThread().isInterrupted())throw new IOException("目录读取已取消");
                if(++checked[0]>2000||out.size()>=LIMIT){limited[0]=true;return;}
                String name=p.getFileName().toString().toLowerCase(Locale.ROOT);
                if(INTERNAL.contains(name))continue;
                try{
                    if(Files.isSymbolicLink(p)||!p.toRealPath().startsWith(realBase))continue;
                    if(Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))scan(realBase,p,depth+1,checked,limited,out);
                    else if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&DeliverableFormats.isDeliverable(name))out.add(p);
                }catch(NoSuchFileException|AccessDeniedException ignored){/* entries can change during a scan */}
            }
        }
    }
}
