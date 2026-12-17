package com.minion.core.agent;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** 计划任务账本（jobs.json）的互斥锁（2026-12-17 复核：账本「读 → 核对 → 写」的跨进程覆盖窗口）。
 *
 * <p>第四批给账本加的是乐观并发：每个改动入口先采用盘上的，写之前再核对一次，核对不过就不写。可是两个进程都核对通过之后
 *  才分别落盘时，后一次原子替换仍然盖掉前一次——原子改名防的是半写，防不了这种丢失更新。
 *  现在凡是走 {@link LocalJobs} 的写入（界面里编辑任务、一次性命令行的 Cron 工具、调度器认领和结算）都在同一把锁里做完整段
 *  「读盘 → 核对 → 原子替换」：后到的等前一个写完，再按盘上的最新内容改。
 *
 * <p>一份账本一把锁（{@link #of}）：锁文件是账本旁边的 {@code jobs.json.lock}。同一个进程里的几个实例（界面 + 工具）靠进程内的
 *  可重入锁互斥，进程之间靠文件锁互斥；握着锁的线程重入直接进去（兼容入口 {@code tick} 里再调 {@code finish} / {@code claimDue}）。
 *
 * <p>不复用调度器的 {@code scheduler.lock}：那是「谁在调度」的身份锁，调度器装配期间一直握着，不能拿来给每一次写入上开；
 *  账本的写入方也不全走调度器（界面里编辑任务、一次性进程用 Cron 工具都没有调度器）。
 *
 * <p>别的进程（或线程）握着账本没放时最多等 {@link #waitMillis}，过了按 {@link #BUSY} 报给调用方（这次修改没有保存，稍后重试）。
 *  进程退出时文件锁由操作系统收回。锁文件本身不删：删了会出现两个进程各锁各的、都以为拿到了。
 *  不走 {@link LocalJobs} 的写入（有人手改文件）拿不到这把锁，那一种仍靠第四批的「写之前核对」。 */
final class LedgerLock {
    /** 别的进程（或本进程里别的线程）握着账本没放时，最多等这么久（毫秒）；测试里可以改小 */
    static volatile long waitMillis=5000L;
    /** 等的时候隔这么久（毫秒）再试一次 */
    static final long RETRY_MILLIS=20L;
    /** 等不到账本报给调用方的这句话（界面把它当作一般的落盘失败显示：这次修改没有保存） */
    static final String BUSY="计划任务账本正被别的进程改写，这次修改没有保存；请稍后重试";
    /** 每一次试了拿不到（别的进程或别的线程握着）时调用一次，默认不做。测试用它知道确实是等过 */
    static volatile Runnable onContention;
    /** 锁文件路径 → 这把锁（一份账本一把，同一个进程里共用） */
    private static final ConcurrentHashMap<Path,LedgerLock> REGISTRY=new ConcurrentHashMap<Path,LedgerLock>();
    /** 本进程内的互斥：同一份账本的几个实例（界面、工具）之间 */
    private final ReentrantLock inProcess=new ReentrantLock();
    private final Path file;
    private FileChannel channel;
    private FileLock held;
    /** 握着锁的线程和它重入了几层；只在握着 inProcess 时读写（重入的判断只由握着锁的那个线程自己做） */
    private Thread owner;
    private int depth;

    private LedgerLock(Path file){this.file=file;}

    /** 这份账本的锁：锁文件是账本旁边的 jobs.json.lock（账本在哪，锁就在哪） */
    static LedgerLock of(Path ledger){
        Path file=ledger.toAbsolutePath().normalize().resolveSibling(ledger.getFileName()+".lock");
        LedgerLock lock=REGISTRY.get(file);
        if(lock==null){
            LedgerLock fresh=new LedgerLock(file);
            lock=REGISTRY.putIfAbsent(file,fresh);
            if(lock==null)lock=fresh;
        }
        return lock;
    }

    /** 拿锁：同一线程重入直接进去；本进程里别的线程握着、或者别的进程握着，就等到它放开（最多 {@link #waitMillis}）。
     *  调用方用完就关（{@link Held#close}），关到最外层那一层才真的放开 */
    Held acquire() throws IOException {
        Thread me=Thread.currentThread();
        if(owner==me){depth++;return new Held(this);}
        long deadline=System.currentTimeMillis()+Math.max(0L,waitMillis);
        while(true){
            if(inProcess.tryLock()){
                boolean taken=false;
                try{taken=lockFile(me);}
                finally{if(!taken)inProcess.unlock();}       // 没拿到文件锁（或者出错了）：先放开进程内的，让别人也有机会试
                if(taken)return new Held(this);
            }
            Runnable hook=onContention;
            if(hook!=null)hook.run();
            if(System.currentTimeMillis()>=deadline)throw new IOException(BUSY);
            try{Thread.sleep(RETRY_MILLIS);}
            catch(InterruptedException interrupted){
                Thread.currentThread().interrupt();
                throw new IOException(BUSY);
            }
        }
    }

    /** 已经握着进程内的锁：再拿文件锁。别的进程握着时返回 false；打不开锁文件照常报错 */
    private boolean lockFile(Thread me) throws IOException {
        Files.createDirectories(file.getParent());
        FileChannel opened=FileChannel.open(file,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        FileLock lock;
        try{lock=opened.tryLock();}
        catch(OverlappingFileLockException overlapping){lock=null;}
        if(lock==null){opened.close();return false;}
        channel=opened;held=lock;owner=me;depth=1;
        return true;
    }

    /** 最外层关掉时才真的放开：先放文件锁、关句柄，再放进程内的锁 */
    void release(){
        if(--depth>0)return;
        try{held.release();}catch(IOException ignored){ }
        try{channel.close();}catch(IOException ignored){ }
        held=null;channel=null;owner=null;
        inProcess.unlock();
    }

    /** 拿到的一把锁；用完就关。{@link #NONE} 是不加锁时给的空把，什么都不做 */
    static final class Held implements AutoCloseable {
        static final Held NONE=new Held(null);
        private final LedgerLock lock;
        private boolean closed;
        Held(LedgerLock lock){this.lock=lock;}
        @Override public void close(){if(lock==null||closed)return;closed=true;lock.release();}
    }
}
