package com.minion.core.agent;

import java.io.IOException;
import java.util.Set;

/**
 * WP20 §9.2：清单所在会话提供的通道——当前任务与修订、落盘、证据回执、事件发布。
 * 根会话由 {@link AgentLoop} 装配；子 Agent 的本地清单没有宿主：不做修订校验、不落盘、不发事件，也不许碰根清单。
 * 所有方法都可能被会话线程调用；实现自己保证线程安全。
 */
public interface TodoListHost {

    /** 当前根任务的 ID（没有任务时为 null） */
    String taskId();

    /** 当前根任务的指令修订 */
    long revision();

    /** 根回合是否在跑：不带 expected* 的旧式写入只在模型回合的串行工具上下文里允许（进程外直接调工具不算） */
    boolean inModelTurn();

    /** 把会话状态记进写前日志。失败抛出异常，调用方据此把内存恢复到修改前——不能出现「界面已完成、重启丢失」。 */
    void persist() throws IOException;

    /** 当前根任务、当前修订下实际成功的工具回执 ID；清单的证据引用只能从这里出，不能由 TodoWrite 新造。 */
    Set<String> successfulReceiptIds();

    /** 发布清单事件：在提交成功之后、清单锁之外调用；不触发模型轮。 */
    void publish(TaskBoardEvent event);
}
