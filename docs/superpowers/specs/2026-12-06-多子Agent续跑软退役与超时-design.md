# 多子 Agent 续跑、软退役与超时口径设计（2026-12-06）

## 目标与边界

保留 A–F 的消息租约、转录、共享预算、三方合并、完成门禁和协调器 scope/attempt 约束。本轮只降低长任务控制摩擦，不重写调度器。

- 已返回的普通/后台子 Agent 可以带一条新补充继续同一转录；这与失败后 `retry` 不同。
- 用户修订要求时，后台排队任务取消；已在跑的只读 explore 可完成并保留回执；写 worker 仍停止，不能执行旧方向的新写入。
- 协调器的排队时间与实际执行时间分别计量；不能再让排队耗尽执行时限。
- 默认并行度、预算上限、复核和合并门禁不变。

## 续跑语义

新增 `AgentControl child_continue(childId,note)`，仅用于非协调器管理的已返回子 Agent：

- 接受 `returned_needs_review` 与 `reviewed`；运行中、已取消、失败或超时记录不用 continue，后者仍走有副作用核对的 retry。
- `note` 必填、有长度上限，是本次继续的新要求；不得把历史自报结果当用户授权。
- 复用原 childId、模型、工具白名单、scope/隔离目录和转录；恢复后通过子 Agent 自己的 steering 队列在下一请求前送达 note。
- 每次继续仍通过 `tryStartChild` 和根任务预算，不消耗手工重试次数；`TaskState.Child` 记录继续次数与最近继续原因。
- 原回执保留在转录与控制面，续跑结束后必须重新复核。模型不一致、worktree 身份变化和重复运行沿用既有拒绝。
- 协调记录不能绕过 scope/attempt：首版明确拒绝并指引 `child_retry`；后续若支持协调续跑，必须由协调器自己保存前一 attempt 和 continuation 契约。

## 后台软退役

修订变化不再对旧后台任务一律 `cancelAll`：

- 非当前修订且未 started：取消、标记未执行、归还队列名额。
- 非当前修订、已 started、mode=explore：标记 retired，保留运行与结果注入；它不打开主任务写闸门，也不自动重派。
- 非当前修订、worker：沿用取消与物理退出约束。
- 用户显式停止、会话关闭、切模型仍取消全部，包括 retired explore。
- retired explore 返回时仍走原有控制通知和完整转录，不改任务修订、不复活旧目标。

## 协调器超时

`Assignment` 增加可选 `queueTimeoutMillis`，缺省与 `timeoutMillis` 相同以保持有界等待：

- queued：`submittedAt + queueTimeoutMillis`。
- running：`startedAt + timeoutMillis`，排队不再吃掉执行预算。
- 旧快照缺字段时按上述默认回填；旧 running 记录 `startedAt=0` 时只用恢复口径，不伪造已执行时长。
- retry 重置 submittedAt/startedAt，两种超时都重新计数。
- `child_status` 分别给出 queueSeconds/runningSeconds/remainingTimeoutSeconds，并在剩余 20% 时给出 `timeoutWarning=true`；警告不是完成或失败证据。
- 超时仍 fail-closed，旧线程未退出前不释放物理名额和写租约。

## 测试

1. 成功返回的普通子 Agent continue 后复用同一 childId 和转录，新 note 出现在子 Agent 下一请求；不增加 manualRetries，增加 children 准入计数。
2. reviewed/returned 可 continue；running/failed/coordinated/null note 拒绝且不执行。
3. 恢复记录、模型不一致和 worktree 身份检查不被 continue 绕过。
4. 修订时后台 queued 取消、running explore 完成且回执可见、worker 停止；显式停止仍取消全部。
5. 协调任务排队超过旧总时限但开始后仍能获得完整执行时限；queued 自身到 queueTimeout 会超时；running 自身到 timeoutMillis 会超时。
6. retry 后两种计时重置，迟到成功不能覆盖 timed_out，既有写租约和恢复测试保持通过。

## 不做

不自动放行只读依赖，不减少复核请求，不开放任意 Python，不调整默认 childConcurrency，不让旧写任务“跑完再说”。
