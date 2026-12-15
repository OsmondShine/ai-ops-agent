# Iteration 3 — Run 生命周期、取消、重试与恢复

> 状态：规划中。  
> 主文档：[AI Ops Agent 架构主文档](../AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 目标

让 Agent Run 不再只是一次同步方法调用，而是具备明确状态机、可查询生命周期、可取消、可重试和进程异常后的恢复能力。先解决单实例/单数据库条件下的生命周期正确性，为 Iteration 4 分布式 Worker 奠定基础。

## 2. Run 状态机

建议状态：
- PENDING：已创建，尚未调度。
- QUEUED：等待执行。
- RUNNING：正在执行。
- WAITING_APPROVAL：等待人工审批。
- RETRY_WAIT：等待重试。
- CANCEL_REQUESTED：已请求取消，执行线程尚未完全停止。
- SUCCEEDED：成功终态。
- FAILED：失败终态。
- CANCELLED：取消终态。
- TIMED_OUT：超时终态。

状态迁移必须集中由 StateMachine 校验。数据库条件更新和 version 乐观锁用于阻止竞争更新。

## 3. 必须实现的能力

### 3.1 Cancel

- Cancel API 只接受授权用户/租户的 Run。
- RUNNING 任务先进入 CANCEL_REQUESTED，再由执行循环在安全检查点停止。
- 不可假设 Future.cancel(true) 能终止所有外部调用；HTTP 客户端需要超时和取消传播。
- 终止后记录 CANCELLED 和对应 Event。

### 3.2 Retry

- 明确哪些异常可重试：网络瞬时故障、模型限流等。
- 参数错误、权限拒绝、策略阻断默认不可重试。
- 只读工具可按退避策略重试；未来写工具必须具备幂等键和结果确认。
- 区分同一 Run 内的 Step Retry 与创建新 Run Attempt，保留历史轨迹。

### 3.3 Timeout

- 区分请求超时、LLM 单次超时、Tool 单次超时和 Run 总 Deadline。
- Timeout 必须进入明确终态并写入事件。
- 超时后的外部任务可能仍在运行，需要定义隔离和迟到结果处理规则。

### 3.4 Crash Recovery

- 启动时扫描遗留 RUNNING Run/Step。
- 判断可恢复、需重试、需标记失败还是人工介入。
- 只有可重放的状态和工具调用才自动恢复。
- 使用 Run version、Step 状态、幂等键避免重复执行。
- 明确“外部工具已执行但结果尚未持久化”的不确定窗口。

## 4. API 建议

- GET /api/ops/agent/{taskId}
- GET /api/ops/agent?status=&page=&size=
- POST /api/ops/agent/{taskId}/cancel
- POST /api/ops/agent/{taskId}/retry

所有接口必须执行 tenant/user/role 范围校验；taskId 本身不是授权凭证。

## 5. 验收标准

- 状态迁移表和非法迁移测试。
- 并发 Cancel/Complete 不产生双终态。
- 重试次数、退避和异常分类可配置。
- 超时和取消能在循环检查点生效。
- 进程重启后遗留任务按恢复策略收敛。
- 对外部调用不确定窗口有明确幂等/人工核对方案。
- MySQL 并发集成测试和 CI 通过。

下一阶段：[Iteration 4 — 分布式 Worker](./ITERATION-4-DISTRIBUTED-WORKERS.md)。
