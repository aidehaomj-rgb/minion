package com.minion.core.context;

import com.google.gson.Gson;
import com.minion.core.agent.Session;
import com.minion.core.agent.TaskState;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Lightweight cross-session episodic summaries stored offline as JSONL. */
public final class EpisodeStore {
    public static final class Episode {
        public String sessionId, taskId, objective, summary;
        public long at;
        public List<String> files=new ArrayList<String>();
        public List<String> artifacts=new ArrayList<String>();
    }

    private static final Map<String,LocalMemoryIndex<Episode>> INDEXES=
            new LinkedHashMap<String,LocalMemoryIndex<Episode>>(8,.75f,true){
                @Override protected boolean removeEldestEntry(Map.Entry<String,LocalMemoryIndex<Episode>> eldest){
                    return size()>8;
                }
            };
    private static final Map<String,Object> WRITE_LOCKS=
            new LinkedHashMap<String,Object>(8,.75f,true){
                @Override protected boolean removeEldestEntry(Map.Entry<String,Object> eldest){return size()>8;}
            };

    private final Path root,file;
    public EpisodeStore(Path projectRoot){
        root=projectRoot.toAbsolutePath().normalize();
        file=root.resolve(".minion").resolve("episodes.jsonl");
    }

    public Episode record(Session session,String assistantSummary)throws IOException{
        if(session==null||session.taskState==null||session.taskState.objective==null)return null;
        TaskState state=session.taskState;
        Episode episode=new Episode();
        episode.sessionId=session.id;episode.taskId=state.id;
        episode.objective=clip(com.minion.core.diagnostics.SecretRedactor.redact(state.objective),600);
        episode.at=System.currentTimeMillis();
        LinkedHashSet<String> files=new LinkedHashSet<String>(),artifacts=new LinkedHashSet<String>();
        synchronized(state){
            for(TaskState.Evidence evidence:state.evidence){
                if(evidence==null||evidence.file==null||evidence.file.path==null)continue;
                if(files.size()<20)files.add(evidence.file.path);
                if(Boolean.TRUE.equals(evidence.mutation)&&artifacts.size()<12)artifacts.add(evidence.file.path);
                if(files.size()>=20&&artifacts.size()>=12)break;
            }
        }
        episode.files.addAll(files);episode.artifacts.addAll(artifacts);
        episode.summary=clip(com.minion.core.diagnostics.SecretRedactor.redact((assistantSummary==null?"":assistantSummary.trim())
                +"\n目标: "+episode.objective
                +"\n触碰文件: "+String.join(", ",episode.files)
                +"\n交付: "+String.join(", ",episode.artifacts)),1200);
        synchronized(writeLock()){
            Files.createDirectories(file.getParent());
            // 上次写一半时进程崩了，文件末尾可能是不完整的一行：直接追加会粘连成一行损坏数据，
            // 这一条新记录也跟着读不出来。先补一个换行把半行隔开
            if(Files.isRegularFile(file)&&Files.size(file)>0){
                byte[] tail=new byte[1];
                try(java.nio.channels.FileChannel channel=java.nio.channels.FileChannel.open(file,
                        java.nio.file.StandardOpenOption.READ)){
                    channel.position(channel.size()-1);if(channel.read(java.nio.ByteBuffer.wrap(tail))>0&&tail[0]!='\n')
                        Files.write(file,"\n".getBytes(StandardCharsets.UTF_8),java.nio.file.StandardOpenOption.APPEND);
                }
            }
            Files.write(file,(new Gson().toJson(episode)+"\n").getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.APPEND);
            index().put(episode.sessionId+":"+episode.taskId,episode.objective+" "+episode.summary,episode);
            compactIfNeeded();
        }
        return episode;
    }

    public List<Episode> search(String query,String currentSessionId,int limit){
        List<Episode> loaded;
        synchronized(writeLock()){loaded=load();}
        LocalMemoryIndex<Episode> index=index();
        synchronized(index){
            for(Episode episode:loaded)index.put(key(episode),episode.objective+" "+episode.summary,episode);
            Set<String> ids=new LinkedHashSet<String>();
            for(Episode episode:loaded)ids.add(key(episode));
            index.retain(ids);
        }
        List<Episode> out=new ArrayList<Episode>();
        for(LocalMemoryIndex.Match<Episode> match:index.search(query)){
            Episode episode=match.value;
            if(episode==null||Objects.equals(currentSessionId,episode.sessionId))continue;
            out.add(episode);
            if(out.size()>=Math.max(1,Math.min(5,limit)))break;
        }
        return out;
    }

    private List<Episode> load(){
        if(!Files.isRegularFile(file))return Collections.emptyList();
        List<Episode> out=new ArrayList<Episode>();
        try{
            for(String line:Files.readAllLines(file,StandardCharsets.UTF_8)){
                if(line.trim().isEmpty())continue;
                try{
                    Episode episode=new Gson().fromJson(line,Episode.class);
                    if(episode!=null&&episode.objective!=null)out.add(episode);
                }catch(RuntimeException damaged){/* one corrupt JSONL row must not hide later rows */}
            }
        }catch(Exception ignored){ }
        return out;
    }

    private Object writeLock(){
        synchronized(WRITE_LOCKS){
            String key=root.toString().toLowerCase(java.util.Locale.ROOT);
            Object lock=WRITE_LOCKS.get(key);
            if(lock==null){lock=new Object();WRITE_LOCKS.put(key,lock);}
            return lock;
        }
    }

    private LocalMemoryIndex<Episode> index(){
        synchronized(INDEXES){
            String key=root.toString();
            LocalMemoryIndex<Episode> value=INDEXES.get(key);
            if(value==null){value=new LocalMemoryIndex<Episode>(false);INDEXES.put(key,value);}
            return value;
        }
    }

    private void compactIfNeeded()throws IOException{
        List<String> lines=Files.readAllLines(file,StandardCharsets.UTF_8);
        if(lines.size()<=500)return;
        List<String> keep=new ArrayList<String>(lines.subList(lines.size()-500,lines.size()));
        AtomicFiles.writeText(file,String.join("\n",keep)+"\n",StandardCharsets.UTF_8);
    }

    private static String key(Episode e){return String.valueOf(e.sessionId)+":"+String.valueOf(e.taskId);}
    private static String clip(String value,int max){
        if(value==null)return "";
        return value.length()<=max?value:value.substring(0,max)+"…";
    }
}
