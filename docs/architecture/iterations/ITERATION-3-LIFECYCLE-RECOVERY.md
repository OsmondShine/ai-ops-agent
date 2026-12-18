# Iteration 3 — Run 生命周期、取消、重试与恢复

> 状态：基础生命周期能力已实现；自动重试/退避和列表分页仍待补齐。

## 1. 范围与架构边界

本迭代在 Iteration 2 User-Controlled Execution Engine 之上增加持久化状态机、协作式取消、Run Deadline、启动恢复和终态保护。MySQL 是 Run 状态事实来源。所有状态更新与 Event 在同一事务内提交；LLM/Tool 外部调用不在数据库事务中。

本迭代仍是单实例执行模型，不引入 MQ、Redis Lease、Worker、Outbox 或 fencing token（这些属于 Iteration 4）。

## 2. 状态机

- PENDING → QUEUED/RUNNING/CANCELLED
- QUEUED → RUNNING/CANCEL_REQUESTED/CANCELLED/TIMED_OUT
- RUNNING → WAITING_APPROVAL/RETRY_WAIT/CANCEL_REQUESTED/SUCCEEDED/FAILED/TIMED_OUT
- WAITING_APPROVAL → RUNNING/CANCEL_REQUESTED/CANCELLED/TIMED_OUT
- RETRY_WAIT → QUEUED/CANCEL_REQUESTED/CANCELLED/TIMED_OUT
- CANCEL_REQUESTED → CANCELLED/TIMED_OUT/FAILED
- SUCCEEDED、FAILED、CANCELLED、TIMED_OUT 为不可变终态。

## 3. 取消与超时

取消 API 仅使用服务端 CallerContext 做 tenant/user 所有权过滤。RUNNING 任务先进入 CANCEL_REQUESTED；执行引擎在 LLM/Tool 前后安全检查点将其收敛为 CANCELLED。正在进行的 HTTP 请求不保证能立即终止；必须依赖下游客户端超时，迟到结果不得覆盖终态。

Run Deadline 在 Runtime 检查点执行，进入 TIMED_OUT 并记录事件。LLM/Tool 自身超时仍由各自执行器负责。

## 4. 崩溃恢复策略

启动时扫描 RUNNING/CANCEL_REQUESTED。由于当前持久化协议尚未提供可验证的外部调用幂等/确认协议，不能自动重放不确定的 LLM/Tool 调用。保守策略是将遗留 Run 和 RUNNING Step 标记为 FAILED，并记录 RUN_RECOVERY_FAILED / PROCESS_RESTARTED。未来引入可重放 Step 与幂等键后再扩展自动恢复。

## 5. 重试策略

- `POST /api/ops/agent/{taskId}/retry` 仅允许所有者重试 FAILED/TIMED_OUT Run。
- 每次重试创建新 Run，不原地复活旧 Run；通过 `retry_of_run_id` 和 `attempt_no` 保留 Attempt 链。
- 当前最多允许 3 次 Attempt（含首次执行），仅面向只读诊断；权限/参数/策略拒绝不应自动重试。
- 当前提供显式人工重试，不提供自动异常分类、指数退避或后台 RETRY_WAIT 调度；后续补充。

## 6. 已实现 API

- `POST /api/ops/agent/{taskId}/cancel`
- `POST /api/ops/agent/{taskId}/retry`
- `GET /api/ops/agent/{taskId}`：详情包含 `retryOfRunId`、`attemptNo`、`recoveryCount`、`deadlineAt`。

## 7. 验收关注点

- 非法状态迁移和终态不可逆。
- Cancel/Complete 竞争时最多一个终态成功。
- Cancel 只能由 Run 所有者发起。
- Run Deadline 和安全检查点。
- 启动恢复不重放不确定外部调用。
- MySQL 并发集成测试与 CI。
