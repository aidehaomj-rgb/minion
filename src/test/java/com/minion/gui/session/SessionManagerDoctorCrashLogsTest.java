package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

public class SessionManagerDoctorCrashLogsTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static SessionManager manager(Path jar){
        return new SessionManager(new ConfirmUi(){
            @Override public Decision ask(String message){return Decision.APPROVE;}
        },Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
    }
    private static void write(Path file,String text)throws Exception{
        Files.createDirectories(file.getParent());
        Files.write(file,text.getBytes(StandardCharsets.UTF_8));
    }
    private static void has(String text,String needle){
        assertTrue("/doctor 输出里缺少「"+needle+"」; 实际输出: "+text,text.contains(needle));
    }

    @Test public void doctorListsCrashLogsAndTheLatestUncaughtException()throws Exception{
        Path jar=tmp.newFolder("jar").toPath();
        Path logs=jar.resolve("logs");
        write(logs.resolve("minion-stdout.log"),"minion 启动 2026-12-05 08:00:00  pid=1234\n");
        write(logs.resolve("minion-stderr.log"),"");
        write(logs.resolve("uncaught-20261204-093011.log"),
                (char)0xFEFF+"minion 未捕获异常\n时间: 2026-12-04 09:30:11\n线程: minion-tools-7\n\njava.io.IOException: 旧的一次\n");
        write(logs.resolve("uncaught-20261205-170212.log"),(char)0xFEFF+"minion 未捕获异常\n时间: 2026-12-05 17:02:12\n线程: JavaFX Application Thread\n\n"
                +"java.lang.IllegalStateException: 面板已关闭\n\tat com.minion.gui.chat.ChatView.lambda$null(ChatView.java:911)\n"
                +"\tat com.sun.javafx.application.PlatformImpl.lambda$runLater$173(PlatformImpl.java:291)\n");
        Files.write(logs.resolve("heapdump.hprof"),new byte[4096]);
        write(logs.resolve("hs_err_pid123.log"),"fatal");
        SessionManager manager=manager(jar);
        try{
            String text=manager.doctorText();
            has(text,"崩溃日志");has(text,logs.toString());has(text,"minion-stdout.log");
            has(text,"未捕获异常 2 份");has(text,"uncaught-20261205-170212.log");
            has(text,"java.lang.IllegalStateException: 面板已关闭");has(text,"ChatView.java:911");
            assertTrue(text,!text.contains("旧的一次"));
            has(text,"heapdump.hprof");has(text,"hs_err_pid123.log");
        }finally{manager.shutdown();}
    }

    @Test public void doctorSaysSoWhenThereAreNoCrashLogsYet()throws Exception{
        Path jar=tmp.newFolder("jar").toPath();
        SessionManager manager=manager(jar);
        try{
            String text=manager.doctorText();
            has(text,"崩溃日志");has(text,"未落盘");
            String crashLine="";
            for(String line:text.split("\\r?\\n"))if(line.contains("崩溃日志"))crashLine=line;
            assertFalse("没有 logs 目录是正常状态，不应把崩溃日志项标成失败: "+crashLine,crashLine.contains("[失败]"));
        }finally{manager.shutdown();}
    }
}
