package com.minion.gui.artifact;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.net.URI;
import java.nio.file.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

public class LocalFileLinksTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    @Test public void encodedUriRoundTripsChineseSpacesHashAndPlus()throws Exception {
        Path p=temp.newFolder().toPath().resolve("中文 空格+#100%.docx");
        assertEquals(p,LocalFileLinks.resolve(p.toUri().toASCIIString(),temp.getRoot().toPath()));
        assertEquals(p,LocalFileLinks.resolve(p.toString(),temp.getRoot().toPath()));
    }
    @Test public void relativeLinksUseConversationBaseNotProcessDirectory()throws Exception {
        Path base=temp.newFolder().toPath();
        assertEquals(base.resolve("子目录/报告 结果.md"),LocalFileLinks.resolve("子目录/报告%20结果.md",base));
        assertEquals(base.resolve("report.md"),LocalFileLinks.resolve("report.md#L12",base));
    }
    @Test public void unsupportedCloudJavascriptAndControlLinksDoNotBecomeLocalPaths()throws Exception {
        for(String value:new String[]{"javascript:alert(1)","sandbox:/mnt/data/file.docx","cmd:run","report\n.txt"})
            try{LocalFileLinks.resolve(value,temp.getRoot().toPath());fail(value);}catch(java.io.IOException expected){}
    }
    @Test public void fileOpenAndRevealAreExplicitAndDoNotInvokeCommandShell()throws Exception {
        Path p=temp.newFile("报告 & ! 文件.docx").toPath();BlockingQueue<String> calls=new LinkedBlockingQueue<String>();
        LocalFileLinks.Backend backend=new LocalFileLinks.Backend(){
            public void open(Path path){calls.add("open:"+path);}public void reveal(Path path){calls.add("reveal:"+path);}public void browse(URI uri){calls.add("web:"+uri);}};
        try(LocalFileLinks links=new LocalFileLinks(()->temp.getRoot().toPath(),()->null,path->calls.add("preview:"+path),calls::add,backend)) {
            links.open(p.toUri().toString());assertEquals("open:"+p,calls.poll(5,TimeUnit.SECONDS));
            links.reveal(p.toUri().toString());assertEquals("reveal:"+p,calls.poll(5,TimeUnit.SECONDS));
            links.open("https://example.com/help");assertEquals("web:https://example.com/help",calls.poll(5,TimeUnit.SECONDS));
        }
    }
    /** 目录链接：点开是打开文件夹窗口，不是“不是普通文件”的报错（Win7 内网适配开发文档 T8 实证缺陷） */
    @Test public void directoryLinksOpenTheFolder()throws Exception {
        Path dir=temp.newFolder("输出目录").toPath();BlockingQueue<String> calls=new LinkedBlockingQueue<String>();
        LocalFileLinks.Backend backend=new LocalFileLinks.Backend(){
            public void open(Path path){calls.add("open:"+path);}public void reveal(Path path){calls.add("reveal:"+path);}public void browse(URI uri){calls.add("web:"+uri);}};
        try(LocalFileLinks links=new LocalFileLinks(()->temp.getRoot().toPath(),()->null,path->calls.add("preview:"+path),calls::add,backend)) {
            links.open(dir.toUri().toString());
            assertEquals("open:"+dir,calls.poll(5,TimeUnit.SECONDS));
            links.open(dir.toString());
            assertEquals("open:"+dir,calls.poll(5,TimeUnit.SECONDS));
            // 不存在的路径仍然报错，不会悄悄打开别的东西
            links.open(dir.resolve("不存在").toString());
            String error=calls.poll(5,TimeUnit.SECONDS);
            assertTrue(String.valueOf(error),error!=null&&error.contains("文件不存在"));
        }
    }
    /** Windows：定位 = 在资源管理器里选中文件；目录则直接打开这个文件夹（/select, 对目录只会选中它自己，进不去） */
    @Test public void revealSelectsFilesButOpensDirectories()throws Exception {
        Path dir=temp.newFolder("docs").toPath(),file=Files.write(dir.resolve("a.txt"),new byte[0]);
        java.util.List<String> forFile=LocalFileLinks.revealCommand(file),forDir=LocalFileLinks.revealCommand(dir);
        assertTrue(forFile.toString(),forFile.size()==3&&"/select,".equals(forFile.get(1))&&file.toAbsolutePath().toString().equals(forFile.get(2)));
        assertTrue(forDir.toString(),forDir.size()==2&&!forDir.contains("/select,")&&dir.toAbsolutePath().toString().equals(forDir.get(1)));
        assertEquals("explorer 用系统目录里的那一份，不在当前目录 / PATH 里找",forFile.get(0),forDir.get(0));
        assertTrue(forFile.get(0),forFile.get(0).toLowerCase(java.util.Locale.ROOT).endsWith("explorer.exe"));
    }
    @Test public void directoryMenuOffersOpenFolderAndNothingThatCannotApply()throws Exception {
        Path dir=temp.newFolder("输出目录").toPath(),file=temp.newFile("报告.docx").toPath();
        java.util.List<String> dirItems=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        java.util.List<String> fileItems=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        fx(()->{
            LocalFileLinks links=new LocalFileLinks(()->temp.getRoot().toPath(),()->null,p->{},m->{});
            for(javafx.scene.control.MenuItem item:links.menu(dir.toUri().toString()).getItems())
                if(!(item instanceof javafx.scene.control.SeparatorMenuItem))dirItems.add(item.getText()+(item.isDisable()?"(禁用)":""));
            for(javafx.scene.control.MenuItem item:links.menu(file.toUri().toString()).getItems())
                if(!(item instanceof javafx.scene.control.SeparatorMenuItem))fileItems.add(item.getText()+(item.isDisable()?"(禁用)":""));
            links.close();
        });
        assertEquals(java.util.Arrays.asList("在右侧预览(禁用)","打开文件夹","用其他程序打开…","复制完整路径","复制文件链接","复制文件"),withoutSeparators(dirItems));
        assertEquals(java.util.Arrays.asList("在右侧预览","打开文件","用其他程序打开…","打开文件位置","复制完整路径","复制文件链接","复制文件","另存为…"),withoutSeparators(fileItems));
    }

    /** Win7 内网适配开发文档 T10：可执行 / 脚本文件不自动运行，但能做的放到最前面，并说明为什么 */
    @Test public void executableMenuLeadsWithWhatTheUserCanDo()throws Exception {
        Path script=Files.write(temp.newFolder().toPath().resolve("部署脚本.bat"),"echo hi".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.util.List<String> items=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        java.util.List<String> ids=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        fx(()->{
            LocalFileLinks links=new LocalFileLinks(()->temp.getRoot().toPath(),()->null,p->{},m->{});
            for(javafx.scene.control.MenuItem item:links.menu(script.toUri().toString()).getItems()) {
                if(item instanceof javafx.scene.control.SeparatorMenuItem)continue;
                items.add(item.getText()+(item.isDisable()?"(禁用)":""));ids.add(item.getId());
            }
            links.close();
        });
        assertEquals("打开文件位置置顶，其后是复制完整路径与换程序打开",java.util.Arrays.asList("打开文件位置","复制完整路径","用其他程序打开…",
                "在右侧预览","复制文件链接","复制文件","另存为…","打开文件（可执行 / 脚本文件不从聊天链接自动运行）(禁用)"),items);
        assertEquals("既有的节点 id 不变",java.util.Arrays.asList("file-reveal",null,"file-open-with","file-preview",null,null,"file-save","file-open"),ids);
    }

    /** “用其他程序打开…”：程序与目标各占一个参数，不经 shell */
    @Test public void openWithPassesProgramAndTargetAsSeparateArguments()throws Exception {
        Path target=temp.newFile("季度 报告(终稿).docx").toPath(),program=Paths.get(temp.getRoot().getAbsolutePath(),"工具","wps.exe");
        java.util.List<String> command=LocalFileLinks.openWithCommand(program,target);
        assertEquals(java.util.Arrays.asList(program.toAbsolutePath().normalize().toString(),target.toAbsolutePath().normalize().toString()),command);
        assertEquals(2,command.size());
    }
    private static java.util.List<String> withoutSeparators(java.util.List<String> items){return items;}
    private static void fx(Runnable r)throws Exception {
        new javafx.embed.swing.JFXPanel();
        java.util.concurrent.CompletableFuture<Void> done=new java.util.concurrent.CompletableFuture<Void>();
        javafx.application.Platform.runLater(()->{try{r.run();done.complete(null);}catch(Throwable e){done.completeExceptionally(e);}});
        done.get(30,TimeUnit.SECONDS);
    }
    @Test public void executableClassificationBlocksScriptsAndShortcutsButNotDocuments() {
        for(String n:new String[]{"a.EXE","a.cmd","a.js","a.jar","a.lnk","a.url","程序.py","a.pif","a.msc","a.scf"})assertTrue(n,LocalFileLinks.executable(Paths.get(n)));
        for(String n:new String[]{"报告.docx","说明.md","数据.xlsx","截图.png"})assertFalse(n,LocalFileLinks.executable(Paths.get(n)));
    }
}
