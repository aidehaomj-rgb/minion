package com.minion.core.agent;

import com.minion.core.llm.Usage;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 宿主控制的根任务运行预算（长任务可靠性修复 §8.1）。所有计数由主 Agent、DAG 子 Agent
 * 共享；模型工具不能修改。0 表示不限制，保持旧行为。
 *
 * <p>两类边界：墙钟 / token / 模型请求数是会被继续消耗的预算，用完就在 {@link #exhaustedReason()}
 * 里报耗尽、在途执行停下；子 Agent 数 / 手工重试数只是准入上限（{@link #tryStartChild()} /
 * {@link #tryManualRetry()}），拿到名额的那一个执行照常跑完，之后新的启动才被拒绝。
 */
public final class AgentRunBudget {
    private final long maxTokens,maxWallMillis,maxRequests,maxChildren,maxManualRetries;
    private final LongSupplier nanoClock;
    private final AtomicLong startedNanos;
    private final AtomicLong tokens=new AtomicLong();
    private final AtomicLong requests=new AtomicLong();
    private final AtomicLong children=new AtomicLong();
    private final AtomicLong manualRetries=new AtomicLong();
    private final Object userWaitLock=new Object();
    private long userWaitNanos,userWaitDepth,userWaitStarted;

    private AgentRunBudget(long maxTokens,long maxWallMillis,long maxRequests,long maxChildren,long maxManualRetries){
        this(maxTokens,maxWallMillis,maxRequests,maxChildren,maxManualRetries,System::nanoTime);
    }
    private AgentRunBudget(long maxTokens,long maxWallMillis,long maxRequests,long maxChildren,long maxManualRetries,
            LongSupplier nanoClock){
        this.maxTokens=Math.max(0,maxTokens);this.maxWallMillis=Math.max(0,maxWallMillis);
        this.maxRequests=Math.max(0,maxRequests);this.maxChildren=Math.max(0,maxChildren);
        this.maxManualRetries=Math.max(0,maxManualRetries);this.nanoClock=nanoClock;
        this.startedNanos=new AtomicLong(nanoClock.getAsLong());
    }

    public static AgentRunBudget unlimited(){return new AgentRunBudget(0,0,0,0,0);}
    public static AgentRunBudget of(long maxTokens,long maxWallMillis,long maxRequests,long maxChildren,long maxManualRetries){
        return new AgentRunBudget(maxTokens,maxWallMillis,maxRequests,maxChildren,maxManualRetries);
    }
    static AgentRunBudget ofWithClock(long maxWallMillis,LongSupplier nanoClock){
        return new AgentRunBudget(0,maxWallMillis,0,0,0,nanoClock);
    }
    public static AgentRunBudget ofTokens(long maxTokens){return of(maxTokens,0,0,0,0);}

    /** 根用户任务真正开始时重置本次墙钟与计数；子 Agent 必须共享该对象，不能调用此方法。 */
    public void beginRootRun(){
        long now=nanoClock.getAsLong();
        synchronized(userWaitLock){
            startedNanos.set(now);
            userWaitNanos=0;userWaitDepth=0;userWaitStarted=0;
        }
        tokens.set(0);requests.set(0);children.set(0);manualRetries.set(0);
    }

    /** 主 Agent 开始 / 结束等用户。嵌套或并发询问只算一段，新任务复位后的迟到结束直接丢弃。 */
    public void userWait(boolean started){
        synchronized(userWaitLock){
            long now=nanoClock.getAsLong();
            if(started){
                if(userWaitDepth++==0)userWaitStarted=now;
                return;
            }
            if(userWaitDepth==0)return;
            if(--userWaitDepth==0){
                userWaitNanos+=Math.max(0,now-userWaitStarted);
                userWaitStarted=0;
            }
        }
    }
    private long waitingNanos(long now){return userWaitDepth>0?Math.max(0,now-userWaitStarted):0;}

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

    /** 在途执行该不该停：只看会被继续消耗的预算（墙钟 / token / 模型请求数）。
     *  子 Agent 数与手工重试数是准入上限，只由 tryStartChild / tryManualRetry 把关：拿到名额的那一个必须跑完，
     *  第 N+1 个才被拒绝。以前这两项也算“耗尽”，结果是上限 N 时第 N 个子 Agent 一开跑就被判预算耗尽，
     *  主 Agent 下一轮也跟着以 task_budget 整轮暂停（哪怕子 Agent 早已正常跑完）。 */
    /** 文案里带上键名、上限与口径：模型和用户才知道该调哪个键、为什么到上限了 */
    public String exhaustedReason(){
        long elapsed=elapsedMillis();
        if(maxWallMillis>0&&elapsed>=maxWallMillis){
            long waited=userWaitMillis();
            return "根任务运行时间达到上限 "+humanMillis(maxWallMillis)+"（agent.run.maxWallMillis="+maxWallMillis
                    +"，从收到用户消息起算，不含等用户确认 / 回答的时间"
                    +(waited>0?"；已等用户 "+humanMillis(waited):"")+"）";
        }
        if(maxTokens>0&&tokens.get()>=maxTokens)
            return "根任务累计 token 达到上限 "+String.format("%,d",maxTokens)
                    +"（agent.run.maxTokens="+maxTokens+"；每次模型请求的输入 token 也计入，主 Agent 与子 Agent 共用）";
        if(maxRequests>0&&requests.get()>=maxRequests)
            return "根任务模型请求数达到上限 "+maxRequests+"（agent.run.maxRequests="+maxRequests+"；主 Agent 与子 Agent 的请求都算）";
        return null;
    }

    public long elapsedMillis(){
        synchronized(userWaitLock){
            long now=nanoClock.getAsLong();
            return Math.max(0,now-startedNanos.get()-userWaitNanos-waitingNanos(now))/1_000_000L;
        }
    }
    public long userWaitMillis(){
        synchronized(userWaitLock){
            long now=nanoClock.getAsLong();
            return (userWaitNanos+waitingNanos(now))/1_000_000L;
        }
    }
    public long tokens(){return tokens.get();}
    public long requests(){return requests.get();}
    public long children(){return children.get();}
    public long manualRetries(){return manualRetries.get();}
    /** 准入上限本身（0 = 不限制）：拒绝文案要原样引用，模型才知道该调哪个键、调成多少 */
    public long maxChildren(){return maxChildren;}
    public long maxManualRetries(){return maxManualRetries;}

    /** 毫秒写成人能读的时长：7200000 → "2 小时"，90000 → "1 分钟 30 秒"，500 → "500 毫秒" */
    static String humanMillis(long millis){
        if(millis<1000)return millis+" 毫秒";
        if(millis<60_000)return millis/1000+" 秒";
        StringBuilder sb=new StringBuilder();
        appendUnit(sb,millis/3_600_000L,"小时");
        appendUnit(sb,millis%3_600_000L/60_000L,"分钟");
        appendUnit(sb,millis%60_000L/1000L,"秒");
        return sb.toString();
    }
    private static void appendUnit(StringBuilder sb,long value,String unit){
        if(value<=0)return;
        if(sb.length()>0)sb.append(' ');
        sb.append(value).append(' ').append(unit);
    }

    public String describe(){
        long elapsed=elapsedMillis();
        return "tokens="+(maxTokens>0?tokens.get()+"/"+maxTokens:String.valueOf(tokens.get()))
                +" requests="+(maxRequests>0?requests.get()+"/"+maxRequests:String.valueOf(requests.get()))
                +" children="+(maxChildren>0?children.get()+"/"+maxChildren:String.valueOf(children.get()))
                +" wall="+(maxWallMillis>0?elapsed+"/"+maxWallMillis:String.valueOf(elapsed))+"ms"
                +" userWait="+userWaitMillis()+"ms";
    }
}
