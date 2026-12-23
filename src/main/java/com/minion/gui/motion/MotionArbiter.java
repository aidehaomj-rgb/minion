package com.minion.gui.motion;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 动效仲裁器：同一时间只保留一个主要运动区域。
 *
 * <p>优先级：审批/提问阻断 (APPROVAL) &gt; 浏览器光标动作中 (BROWSER) &gt; 05 输入框流光 (BEAM) &gt; 03 任务胶囊展开 (CAPSULE)。
 * 审批或提问任一存在时：05 静止只留细线，03 跳过装饰展开动画直接落位（审批/提问控件本身立即可操作）。
 * 浏览器动作期间：05 静止，03 允许展开显示任务信息。浏览器动作稳定 400ms 后由集成层调
 * {@link #setBrowserActionActive(boolean) setBrowserActionActive(false)} 恢复。</p>
 *
 * <p>线程安全：状态读写加锁，监听器副本遍历，回调在调用方线程同步触发（组件内部自行切回 FX 线程）。</p>
 */
public class MotionArbiter {

    public enum MotionOwner { NONE, APPROVAL, BROWSER, BEAM, CAPSULE }

    public interface ArbiterListener {
        void onArbiterChanged(MotionOwner winner, boolean beamAllowed, boolean capsuleDecorativeMotionAllowed);
    }

    private static MotionArbiter instance;

    public static synchronized MotionArbiter getInstance() {
        if (instance == null) instance = new MotionArbiter();
        return instance;
    }

    private final CopyOnWriteArrayList<ArbiterListener> listeners = new CopyOnWriteArrayList<ArbiterListener>();
    private final Object lock = new Object();
    private boolean approvalBlocking;
    private boolean questionBlocking;
    private boolean browserActionActive;
    private final Set<String> approvalOwnerKeys = new HashSet<String>();
    private final Set<String> questionOwnerKeys = new HashSet<String>();
    private final Set<String> browserOwnerKeys = new HashSet<String>();
    private MotionOwner winner = MotionOwner.BEAM;
    private boolean beamAllowed = true;
    private boolean capsuleDecorativeMotionAllowed = true;

    public MotionArbiter() { }

    public void setApprovalBlocking(boolean active) {
        List<ArbiterListener> snapshot = null;
        MotionOwner w;
        boolean beam;
        boolean capsule;
        synchronized (lock) {
            if (approvalBlocking == active) return;
            approvalBlocking = active;
            recomputeLocked();
            snapshot = new ArrayList<ArbiterListener>(listeners);
            w = winner;
            beam = beamAllowed;
            capsule = capsuleDecorativeMotionAllowed;
        }
        notifyListeners(snapshot, w, beam, capsule);
    }

    public boolean isApprovalBlocking() {
        synchronized (lock) {
            return approvalBlocking || questionBlocking
                    || !approvalOwnerKeys.isEmpty() || !questionOwnerKeys.isEmpty();
        }
    }

    /** 按窗口/来源 key 记账的审批阻断：多窗口并存时只增减本来源贡献，不误清其他窗口的阻断。 */
    public void setApprovalBlocking(String ownerKey, boolean active) {
        if (ownerKey == null) { setApprovalBlocking(active); return; }
        setOwnerBlocker(approvalOwnerKeys, ownerKey, active);
    }

    public void setQuestionBlocking(String ownerKey, boolean active) {
        if (ownerKey == null) { setQuestionBlocking(active); return; }
        setOwnerBlocker(questionOwnerKeys, ownerKey, active);
    }

    public void setBrowserActionActive(String ownerKey, boolean active) {
        if (ownerKey == null) { setBrowserActionActive(active); return; }
        setOwnerBlocker(browserOwnerKeys, ownerKey, active);
    }

    /** 注销本来源持有的全部审批/提问/浏览器阻断贡献，不影响其他 ownerKey。 */
    public void clearBlockers(String ownerKey) {
        if (ownerKey == null) return;
        List<ArbiterListener> snapshot;
        MotionOwner w;
        boolean beam;
        boolean capsule;
        synchronized (lock) {
            boolean changed = approvalOwnerKeys.remove(ownerKey)
                    | questionOwnerKeys.remove(ownerKey)
                    | browserOwnerKeys.remove(ownerKey);
            if (!changed) return;
            recomputeLocked();
            snapshot = new ArrayList<ArbiterListener>(listeners);
            w = winner;
            beam = beamAllowed;
            capsule = capsuleDecorativeMotionAllowed;
        }
        notifyListeners(snapshot, w, beam, capsule);
    }

    private void setOwnerBlocker(Set<String> owners, String ownerKey, boolean active) {
        List<ArbiterListener> snapshot;
        MotionOwner w;
        boolean beam;
        boolean capsule;
        synchronized (lock) {
            boolean changed = active ? owners.add(ownerKey) : owners.remove(ownerKey);
            if (!changed) return;
            recomputeLocked();
            snapshot = new ArrayList<ArbiterListener>(listeners);
            w = winner;
            beam = beamAllowed;
            capsule = capsuleDecorativeMotionAllowed;
        }
        notifyListeners(snapshot, w, beam, capsule);
    }

    /** 提问阻断与审批阻断分开记账：任一未解除都保持 APPROVAL 阻断（设计报告「动效仲裁和独立回退」第 1 条）。 */
    public void setQuestionBlocking(boolean active) {
        List<ArbiterListener> snapshot;
        MotionOwner w;
        boolean beam;
        boolean capsule;
        synchronized (lock) {
            if (questionBlocking == active) return;
            questionBlocking = active;
            recomputeLocked();
            snapshot = new ArrayList<ArbiterListener>(listeners);
            w = winner;
            beam = beamAllowed;
            capsule = capsuleDecorativeMotionAllowed;
        }
        notifyListeners(snapshot, w, beam, capsule);
    }

    public void setBrowserActionActive(boolean active) {
        List<ArbiterListener> snapshot;
        MotionOwner w;
        boolean beam;
        boolean capsule;
        synchronized (lock) {
            if (browserActionActive == active) return;
            browserActionActive = active;
            recomputeLocked();
            snapshot = new ArrayList<ArbiterListener>(listeners);
            w = winner;
            beam = beamAllowed;
            capsule = capsuleDecorativeMotionAllowed;
        }
        notifyListeners(snapshot, w, beam, capsule);
    }

    public boolean isBrowserActionActive() {
        synchronized (lock) { return browserActionActive || !browserOwnerKeys.isEmpty(); }
    }

    public MotionOwner currentWinner() {
        synchronized (lock) { return winner; }
    }

    public boolean isBeamAllowed() {
        synchronized (lock) { return beamAllowed; }
    }

    public boolean isCapsuleDecorativeMotionAllowed() {
        synchronized (lock) { return capsuleDecorativeMotionAllowed; }
    }

    /** 注册监听器并立即以当前状态回调一次。 */
    public void addListener(ArbiterListener listener) {
        if (listener == null) return;
        MotionOwner w;
        boolean beam;
        boolean capsule;
        synchronized (lock) {
            listeners.add(listener);
            w = winner;
            beam = beamAllowed;
            capsule = capsuleDecorativeMotionAllowed;
        }
        listener.onArbiterChanged(w, beam, capsule);
    }

    public void removeListener(ArbiterListener listener) {
        if (listener == null) return;
        listeners.remove(listener);
    }

    private void recomputeLocked() {
        boolean approvalEff = approvalBlocking || !approvalOwnerKeys.isEmpty();
        boolean questionEff = questionBlocking || !questionOwnerKeys.isEmpty();
        boolean browserEff = browserActionActive || !browserOwnerKeys.isEmpty();
        if (approvalEff || questionEff) {
            winner = MotionOwner.APPROVAL;
            beamAllowed = false;
            capsuleDecorativeMotionAllowed = false;
        } else if (browserEff) {
            winner = MotionOwner.BROWSER;
            beamAllowed = false;
            capsuleDecorativeMotionAllowed = true;
        } else {
            winner = MotionOwner.BEAM;
            beamAllowed = true;
            capsuleDecorativeMotionAllowed = true;
        }
    }

    private static void notifyListeners(List<ArbiterListener> snapshot, MotionOwner w, boolean beam, boolean capsule) {
        for (ArbiterListener listener : snapshot) {
            try {
                listener.onArbiterChanged(w, beam, capsule);
            } catch (RuntimeException ignored) {
                // 单个监听器异常不影响其他监听器的仲裁同步
            }
        }
    }
}
