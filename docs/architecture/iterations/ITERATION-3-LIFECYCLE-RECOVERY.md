# Iteration 3 — Run 生命周期、取消、重试与恢复

> 状态：实施中（单实例生命周期基础能力）。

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

重试必须创建新的 Run Attempt 并保留原 Run 轨迹，不能将 FAILED/TIMED_OUT 原地重置为 RUNNING。只读诊断允许显式人工重试；自动重试仅针对已分类的瞬时故障，并受退避、次数和总 Deadline 限制。Iteration 3 后续实现需补充 retry API 与 attempt 链接。

## 6. 验收关注点

- 非法状态迁移和终态不可逆。
- Cancel/Complete 竞争时最多一个终态成功。
- Cancel 只能由 Run 所有者发起。
- Run Deadline 和安全检查点。
- 启动恢复不重放不确定外部调用。
- MySQL 并发集成测试与 CI。
