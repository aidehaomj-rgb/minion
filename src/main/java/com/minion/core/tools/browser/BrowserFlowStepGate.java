package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;

import java.util.concurrent.Callable;

/**
 * 流程里每一步执行之前的门禁（内网浏览器方案 BR16）。
 *
 * <p>流程（{@code BrowserAction flow_run}）是在一次工具调用里面再调几次工具。危险点击的确认、暂停 / 接管的闩锁、审计、步骤标记都在各个工具自己里面，
 * 每一步本来就过；但「看这一次调用的参数」的那一段门禁——输入校验、PreToolUse 钩子、待澄清闸、计划任务白名单、确认门里用户自己配的允许 / 拒绝规则——
 * 以前只有外层那一次调用过（按 flow_run 自己的参数判的），里面的每一步没过：用户停用了 BrowserScreenshot，流程里的截图步骤照样跑。</p>
 *
 * <p>所以每一步执行之前先问一次这里。实现由工具执行器给（主 Agent 和子 Agent 各按自己那一条调用路径的规矩），记在执行外层调用的那条线程上
 * （{@link #around}）；流程是同步跑的，里外同一条线程。没有执行器经手的时候（测试里直接调工具）没有门禁，行为和以前一样。</p>
 *
 * <p>回合一整轮级别的检查（浏览器锁、步骤台账、只读回合）外层那一次调用已经过过，这里不重复；也不再进一层 {@code ToolExecutionGuard}——
 * 它的检查点分组是单层的，嵌套会把外层的分组顶掉。</p>
 */
public interface BrowserFlowStepGate {
    /** 看一步。放行 = null（{@code argsInOut[0]} 可以换成改写后的参数，这一步就按它执行）；拦下 = 给模型看的结果（没有副作用） */
    ToolResult review(Tool tool, JsonObject[] argsInOut);

    /** 正在跑的那次工具调用的门禁；不在流程里（或者执行器没有给）= null */
    static BrowserFlowStepGate current() { return FlowStepGateScope.CURRENT.get(); }

    /** 执行器包住外层那一次调用：是 BrowserAction 才把门禁记在这条线程上，跑完就清（抛异常也清）；别的工具原样调 */
    static <T> T around(Tool outer, BrowserFlowStepGate gate, Callable<T> body) throws Exception {
        if (!(outer instanceof BrowserActionTool) || gate == null) return body.call();
        BrowserFlowStepGate previous = FlowStepGateScope.CURRENT.get();
        FlowStepGateScope.CURRENT.set(gate);
        try { return body.call(); }
        finally { if (previous == null) FlowStepGateScope.CURRENT.remove(); else FlowStepGateScope.CURRENT.set(previous); }
    }
}

/** 门禁记在哪条线程上（包内可见：只有 {@link BrowserFlowStepGate#around} 写它） */
final class FlowStepGateScope {
    static final ThreadLocal<BrowserFlowStepGate> CURRENT = new ThreadLocal<BrowserFlowStepGate>();
    private FlowStepGateScope() { }
}
