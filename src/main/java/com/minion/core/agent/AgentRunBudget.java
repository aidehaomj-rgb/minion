package com.minion.core.agent;

import com.minion.core.llm.Usage;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 宿主控制的根任务运行预算（长任务可靠性修复 §8.1）。所有计数由主 Agent、DAG 子 Agent
 * 共享；模型工具不能修改。0 表示不限制，保持旧行为。
 */
public final class AgentRunBudget {
    private final long maxTokens,maxWallMillis,maxRequests,maxChildren,maxManualRetries;
    private final AtomicLong startedNanos=new AtomicLong(System.nanoTime());
    private final AtomicLong tokens=new AtomicLong();
    private final AtomicLong requests=new AtomicLong();
    private final AtomicLong children=new AtomicLong();
    private final AtomicLong manualRetries=new AtomicLong();

    private AgentRunBudget(long maxTokens,long maxWallMillis,long maxRequests,long maxChildren,long maxManualRetries){
        this.maxTokens=Math.max(0,maxTokens);this.maxWallMillis=Math.max(0,maxWallMillis);
        this.maxRequests=Math.max(0,maxRequests);this.maxChildren=Math.max(0,maxChildren);
        this.maxManualRetries=Math.max(0,maxManualRetries);
    }

    public static AgentRunBudget unlimited(){return new AgentRunBudget(0,0,0,0,0);}
    public static AgentRunBudget of(long maxTokens,long maxWallMillis,long maxRequests,long maxChildren,long maxManualRetries){
        return new AgentRunBudget(maxTokens,maxWallMillis,maxRequests,maxChildren,maxManualRetries);
    }
    public static AgentRunBudget ofTokens(long maxTokens){return of(maxTokens,0,0,0,0);}

    /** 根用户任务真正开始时重置本次墙钟与计数；子 Agent 必须共享该对象，不能调用此方法。 */
    public void beginRootRun(){
        startedNanos.set(System.nanoTime());
        tokens.set(0);requests.set(0);children.set(0);manualRetries.set(0);
    }

    public void beginRequest(){requests.incrementAndGet();}
    /** 原子准入：最多恰好放行 N 个子 Agent；超额时计数不增加。 */
    public boolean tryStartChild(){
        if(maxChildren<=0)return true;
        while(true){
            long current=children.get();
            if(current>=maxChildren)return false;
            if(children.compareAndSet(current,current+1))return true;
        }
    }
    /** 原子准入：最多恰好放行 N 次手工重试。 */
    public boolean tryManualRetry(){
        if(maxManualRetries<=0)return true;
        while(true){
            long current=manualRetries.get();
            if(current>=maxManualRetries)return false;
            if(manualRetries.compareAndSet(current,current+1))return true;
        }
    }
    public void record(Usage usage){
        if(usage==null)return;
        long detailed=(long)usage.inputTokens+usage.outputTokens+usage.reasoningTokens;
        long total=Math.max(Math.max(0,usage.totalTokens),Math.max(0,detailed));
        if(total>0)tokens.addAndGet(total);
    }

    public String exhaustedReason(){
        long elapsed=elapsedMillis();
        if(maxWallMillis>0&&elapsed>=maxWallMillis)return "根任务运行时间达到上限 "+maxWallMillis+"ms";
        if(maxTokens>0&&tokens.get()>=maxTokens)return "根任务累计 token 达到上限 "+maxTokens;
        if(maxRequests>0&&requests.get()>=maxRequests)return "根任务模型请求数达到上限 "+maxRequests;
        if(maxChildren>0&&children.get()>=maxChildren)return "根任务子 Agent 数达到上限 "+maxChildren;
        if(maxManualRetries>0&&manualRetries.get()>=maxManualRetries)return "根任务手工重试数达到上限 "+maxManualRetries;
        return null;
    }

    public long elapsedMillis(){return Math.max(0,(System.nanoTime()-startedNanos.get())/1_000_000L);}
    public long tokens(){return tokens.get();}
    public long requests(){return requests.get();}
    public long children(){return children.get();}
    public long manualRetries(){return manualRetries.get();}

    public String describe(){
        return "tokens="+(maxTokens>0?tokens.get()+"/"+maxTokens:String.valueOf(tokens.get()))
                +" requests="+(maxRequests>0?requests.get()+"/"+maxRequests:String.valueOf(requests.get()))
                +" children="+(maxChildren>0?children.get()+"/"+maxChildren:String.valueOf(children.get()))
                +" wall="+(maxWallMillis>0?elapsedMillis()+"/"+maxWallMillis:String.valueOf(elapsedMillis()))+"ms";
    }
}
