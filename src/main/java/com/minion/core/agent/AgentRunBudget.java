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
    /** 已经结算的「等用户」时间；waiting 表示眼下正在等的一段（从 waitingSince 起） */
    private long userWaitNanos,waitingSince;
    private boolean waiting;
    private int rootWaitDepth,childWaitDepth,rootTurnDepth,childTurnDepth,rootBlockedDepth;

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
    /** 测试用：三项可消耗额度 + 可控时钟（WP21 §10.5 的 80% 提示要按可控时间验证） */
    static AgentRunBudget ofWithClock(long maxTokens,long maxWallMillis,long maxRequests,LongSupplier nanoClock){
        return new AgentRunBudget(maxTokens,maxWallMillis,maxRequests,0,0,nanoClock);
    }
    public static AgentRunBudget ofTokens(long maxTokens){return of(maxTokens,0,0,0,0);}

    /** WP21 §10.5：额度用到这个比例就提前提示（80% 左右），不要等停下来才给一句失败 */
    public static final double NEARING_LIMIT=0.8;
    /** 这次根任务运行有没有提示过「额度快用完」：只提示一次，额度重开（beginRootRun）后重新提示 */
    private final java.util.concurrent.atomic.AtomicBoolean nearingNotified=new java.util.concurrent.atomic.AtomicBoolean();

    /** 根用户任务真正开始时重置本次墙钟与计数；子 Agent 必须共享该对象，不能调用此方法。
     *  什么时候算「真正开始」由 TurnDriver 决定（WP21 §10.5：自动化回合接着同一个任务跑不算）。 */
    public void beginRootRun(){
        long now=nanoClock.getAsLong();
        synchronized(userWaitLock){
            startedNanos.set(now);
            userWaitNanos=0;waitingSince=0;waiting=false;
            rootWaitDepth=0;childWaitDepth=0;rootTurnDepth=0;childTurnDepth=0;rootBlockedDepth=0;
        }
        tokens.set(0);requests.set(0);children.set(0);manualRetries.set(0);
        nearingNotified.set(false);
    }

    /** 主 Agent 开始 / 结束等用户。嵌套或并发询问只算一段，新任务复位后的迟到结束直接丢弃。 */
    public void userWait(boolean started){
        synchronized(userWaitLock){
            if(started)rootWaitDepth++;
            else if(rootWaitDepth>0)rootWaitDepth--;
            settle();
        }
    }

    /**
     * 子 Agent（后台子任务、团队成员）开始 / 结束等用户。只有整个任务都停在等用户上时才暂停墙钟：
     * 主 Agent 或别的子 Agent 还在跑的这段时间是实实在在在消耗，照常计时（2026-12-10 审计 P1 #26）。
     * 以前任何一段等待都暂停整个根任务的墙钟：后台一张没人点的确认卡，就能让还在干活的根任务不受运行时间上限约束。
     * 主 Agent 自己在等（{@link #userWait}）时不受此限；它阻塞着等子 Agent（{@link #rootBlockedOnChild}）时，
     * 没有别的子 Agent 还在干活才停表。
     */
    public void childWait(boolean started){
        synchronized(userWaitLock){
            if(started)childWaitDepth++;
            else if(childWaitDepth>0)childWaitDepth--;
            settle();
        }
    }

    /** 子 Agent 开始 / 结束运行（SubAgentLoop 在一次运行的前后调用）：用来分辨「都停在等用户」和「还有别的子 Agent 在干活」。 */
    public void childTurn(boolean running){
        synchronized(userWaitLock){
            if(running)childTurnDepth++;
            else if(childTurnDepth>0)childTurnDepth--;
            settle();
        }
    }

    /** 根回合开始 / 结束（TurnDriver 在每个根回合前后调用）。根回合没在跑的期间，子 Agent 等用户照样不计时。 */
    public void rootTurn(boolean running){
        synchronized(userWaitLock){
            if(running)rootTurnDepth++;
            else if(rootTurnDepth>0)rootTurnDepth--;
            settle();
        }
    }

    /** 主 Agent 阻塞着等子 Agent（child_wait）：这段时间它什么也没干，子 Agent 在等用户就等于它在等用户——
     *  前提是没有别的子 Agent 还在干活（见 {@link #pauses}）。 */
    public void rootBlockedOnChild(boolean blocked){
        synchronized(userWaitLock){
            if(blocked)rootBlockedDepth++;
            else if(rootBlockedDepth>0)rootBlockedDepth--;
            settle();
        }
    }

    /** 此刻该不该暂停墙钟：主 Agent 自己在等；或者有子 Agent 在等，而整个任务已经停在它身上——没有别的子 Agent 还在干活，
     *  并且主 Agent 正阻塞着等它，或者主 Agent 的回合根本没在跑。调用方持 userWaitLock。
     *  2026-12-10 复核：主 Agent 阻塞着等子 Agent 时以前不看还有没有别的子 Agent 在干活，有一个还在跑也停表——
     *  它照样在消耗 token 和模型请求，根任务的运行时间上限却管不到它 */
    private boolean pauses(){
        if(rootWaitDepth>0)return true;
        if(childWaitDepth==0)return false;
        if(childTurnDepth>childWaitDepth)return false;   // 还有子 Agent 在干活
        return rootBlockedDepth>0||rootTurnDepth==0;
    }

    /** 状态变了之后结一次账：进入等待记下起点，离开等待把这一段累加进不计时的时间。调用方持 userWaitLock */
    private void settle(){
        long now=nanoClock.getAsLong();
        if(pauses()){
            if(!waiting){waiting=true;waitingSince=now;}
        }else if(waiting){
            userWaitNanos+=Math.max(0,now-waitingSince);
            waiting=false;
        }
    }

    private long notRunningNanos(long now){return userWaitNanos+(waiting?Math.max(0,now-waitingSince):0);}

    /** 此刻墙钟是不是停着（等用户）。测试与诊断用 */
    boolean wallClockPaused(){synchronized(userWaitLock){return waiting;}}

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
            return Math.max(0,now-startedNanos.get()-notRunningNanos(now))/1_000_000L;
        }
    }
    public long userWaitMillis(){
        synchronized(userWaitLock){return notRunningNanos(nanoClock.getAsLong())/1_000_000L;}
    }
    public long tokens(){return tokens.get();}
    public long requests(){return requests.get();}
    public long children(){return children.get();}
    public long manualRetries(){return manualRetries.get();}
    /** 准入上限本身（0 = 不限制）：拒绝文案要原样引用，模型才知道该调哪个键、调成多少 */
    public long maxChildren(){return maxChildren;}
    public long maxManualRetries(){return maxManualRetries;}

    /** 毫秒写成人能读的时长：86400000 → "24 小时"，90000 → "1 分钟 30 秒"，500 → "500 毫秒" */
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

    // ==================== WP21：额度看得见 ====================

    /** 有没有任何一项会被继续消耗的额度（墙钟 / token / 请求数）；都没有 = 不限 */
    public boolean limited(){return maxTokens>0||maxWallMillis>0||maxRequests>0;}

    /** 额度用到哪儿了（给人看的）：只列设了上限的那几项，格式「运行时间 …/…、请求 …/…、token …/…」 */
    public String remaining(){
        StringBuilder sb=new StringBuilder();
        long elapsed=elapsedMillis();
        if(maxWallMillis>0)unit(sb,"运行时间",humanMillis(elapsed)+"/"+humanMillis(maxWallMillis));
        if(maxRequests>0)unit(sb,"请求",requests.get()+"/"+maxRequests);
        if(maxTokens>0)unit(sb,"token",String.format("%,d",tokens.get())+"/"+String.format("%,d",maxTokens));
        return sb.toString();
    }

    /**
     * 有没有哪一项额度已经用到 fraction 以上（WP21 §10.5：80% 左右提前提示，不要等停下来才说）。
     * 有就返回越过线的那些项（「请求 330/400、运行时间 23 小时 40 分钟/24 小时」），没有返回 null。不计时的等待不算在运行时间里。
     */
    public String nearingLimit(double fraction){
        StringBuilder sb=new StringBuilder();
        long elapsed=elapsedMillis();
        if(maxRequests>0&&(double)requests.get()/maxRequests>=fraction)unit(sb,"请求",requests.get()+"/"+maxRequests);
        if(maxTokens>0&&(double)tokens.get()/maxTokens>=fraction)unit(sb,"token",String.format("%,d",tokens.get())+"/"+String.format("%,d",maxTokens));
        if(maxWallMillis>0&&(double)elapsed/maxWallMillis>=fraction)unit(sb,"运行时间",humanMillis(elapsed)+"/"+humanMillis(maxWallMillis));
        return sb.length()==0?null:sb.toString();
    }

    /** 这次根任务运行还没提示过「额度快用完」：登记并返回 true；已经提示过返回 false */
    public boolean markNearingNotified(){return nearingNotified.compareAndSet(false,true);}

    private static void unit(StringBuilder sb,String name,String value){
        if(sb.length()>0)sb.append("、");
        sb.append(name).append(" ").append(value);
    }
}
