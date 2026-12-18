# Iteration 3 — Run 生命周期、取消、重试与恢复

> 状态：生命周期与恢复基础能力已实现（同步、单实例模型）；分布式执行仍属于 Iteration 4。

## 1. 范围与边界

本迭代在 Iteration 2 User-Controlled Execution Engine 之上增加：

- Run 状态机与并发状态迁移保护。
- 协作式 Cancel、持久化 Deadline 和超时收敛。
- 手动 Retry 与有界自动重试，Attempt 链和退避事件。
- 进程启动时的保守 Crash Recovery。
- Owner-scoped Run 列表分页、详情查询和请求幂等。

MySQL 是 Run 生命周期事实来源。状态更新和 Event 同事务提交；LLM/Tool 外部调用不放在数据库事务内。

**执行边界：** Iteration 3 仍是同步、单实例执行。自动重试的 backoff 在请求线程内等待；没有 MQ、独立 Worker、Redis Lease、Outbox 或 fencing token。这些属于 Iteration 4。

## 2. Run 状态机

状态集合：

- PENDING、QUEUED、RUNNING
- WAITING_APPROVAL
- RETRY_WAIT
- CANCEL_REQUESTED
- SUCCEEDED、FAILED、CANCELLED、TIMED_OUT

当前执行模型主要使用 RUNNING、RETRY_WAIT 和终态。WAITING_APPROVAL/QUEUED/PENDING 是后续调度与审批流程预留状态。

关键迁移：

| 当前状态 | 允许迁移 |
|---|---|
| PENDING | QUEUED、RUNNING、CANCELLED |
| QUEUED | RUNNING、CANCEL_REQUESTED、CANCELLED、TIMED_OUT |
| RUNNING | WAITING_APPROVAL、RETRY_WAIT、CANCEL_REQUESTED、SUCCEEDED、FAILED、TIMED_OUT |
| WAITING_APPROVAL | RUNNING、CANCEL_REQUESTED、CANCELLED、TIMED_OUT |
| RETRY_WAIT | QUEUED、FAILED、CANCEL_REQUESTED、CANCELLED、TIMED_OUT |
| CANCEL_REQUESTED | CANCELLED、TIMED_OUT、FAILED |
| FAILED / TIMED_OUT | RETRY_WAIT（只用于已分类瞬时故障的自动重试） |
| SUCCEEDED / CANCELLED | 不可迁移 |

FAILED 和 TIMED_OUT 是一次 Attempt 的完成结果，但允许在符合策略时转入 RETRY_WAIT；SUCCEEDED、CANCELLED 是不可逆最终状态。手动/自动 Retry 都创建新的 Run Attempt，不把旧 Run 原地重置为 RUNNING。

## 3. Cancel 与 Timeout

API：

POST /api/ops/agent/{taskId}/cancel

- tenant/user 只从服务端 CallerContext 获取，跨用户/租户和不存在的 Run 统一 404。
- RUNNING 先进入 CANCEL_REQUESTED；Runtime 在 LLM/Tool 前后检查点将其收敛为 CANCELLED。
- PENDING、QUEUED、RETRY_WAIT 可直接进入 CANCELLED。
- FAILED、TIMED_OUT、SUCCEEDED、CANCELLED 不接受取消；重复请求有幂等结果。
- 如果取消与最终完成竞争，completeRun 会锁定 Run 行并再次检查状态；取消请求先提交时，迟到的模型答案不能覆盖 CANCELLED。
- 正在进行的 HTTP 请求不能保证被立即中止；下游调用仍需配置 connect/read timeout。工具调用完成后的迟到结果不能覆盖 Run 终态。

Deadline：

- Run 创建时持久化 deadline_at。
- Runtime 检查点读取数据库中的 Deadline，而不是只信任调用方内存值。
- completeRun 在最终提交时再次校验取消状态和 Deadline，覆盖“最后一次检查点后发生取消/超时”的竞争窗口。
- 超时进入 TIMED_OUT 并写入 RUN_TIMED_OUT Event。

## 4. Retry 与退避

手动重试：

POST /api/ops/agent/{taskId}/retry

- 仅 Run 所有者可重试 FAILED/TIMED_OUT。
- 每次创建新 Run；retry_of_run_id 指向直接父 Attempt，retry_root_run_id 指向根 Run。
- 根 Run 的 retry_count 统一限制整个链最多 3 次 Attempt（首次 + 最多两次重试）。
- 锁定根 Run 并检查整条链没有活动 Attempt，防止并行重试。
- 新 Run 创建、Deadline 写入、Attempt 关联和事件写入处于同一事务；前置条件失败不会留下孤儿 Run。

自动重试：

- 仅对明确识别的瞬时 LLM/模型网关基础设施异常重试，例如连接失败、Socket/请求超时、限流和可重试的 5xx。
- 不自动重试权限拒绝、参数错误、策略拒绝、取消等确定性失败。
- Tool 执行失败当前作为 Tool Result 返回给 LLM 做证据缺口处理，不由 AgentExecutor 自动重放工具。
- 默认最多自动重试 2 次，初始退避 500ms，指数增长并受 4s 上限约束；总 Attempt 数仍受根链 3 次限制。
- 退避期间状态为 RETRY_WAIT，持久化 retry_at 和 RUN_RETRY_WAIT Event；等待结束后，在新 Attempt 创建事务内将父 Run 从 RETRY_WAIT 收敛为 FAILED 并关联子 Run。取消可在该事务提交前将 RETRY_WAIT 收敛为 CANCELLED，从而阻止新 Attempt。
- 退避由本地单线程 ScheduledThreadPoolExecutor 延迟执行，最多接受 128 个待等待项；HTTP 请求仍同步等待结果，因此仍会占用请求线程。这不是持久化后台 Worker。进程在退避期间崩溃时，不自动恢复重放。

## 5. 请求幂等

POST /api/ops/agent/diagnose 和 Retry API 支持可选请求头：

Idempotency-Key: <client-generated-key>

- Key 在 tenant + user 范围内唯一，长度 1–128。
- 服务端计算请求内容 SHA-256；相同 Key + 相同请求复用原 Run，不会重复创建/执行。
- 相同 Key + 不同请求体返回 409。
- 已成功的重复 Diagnose 请求返回已保存的成功结果；仍在执行或已失败的重复请求返回 409，并给出原 Run ID。
- 自动 Retry 成功后，幂等记录指向最终 Attempt。
- 不传 Idempotency-Key 时保持兼容旧调用方式，但客户端重试 HTTP 请求不能获得去重保证。
- 当前没有幂等记录 TTL/清理任务；生产部署需要定义保留期和清理策略。

## 6. Run 列表与详情

列表：

GET /api/ops/agent/runs?page=0&size=20&status=RUNNING

- tenant/user 从服务端 CallerContext 获取。
- page 从 0 开始；size 范围 1–100；status 可选并必须是合法 Run 状态。
- 采用稳定排序 created_at DESC, run_id DESC 和 offset 分页。
- 返回 items、page、size、totalElements、totalPages。
- 只返回调用者自己的 Run。

详情：

GET /api/ops/agent/{taskId}

详情包括 Attempt lineage、recoveryCount、deadlineAt、retryAt，以及有上限的 Step/Message/Event 列表。

## 7. Crash Recovery

应用启动后扫描：

- RUNNING：标记 FAILED / PROCESS_RESTARTED，正在运行的 Step 标记失败。
- CANCEL_REQUESTED：尊重已持久化的取消意图，收敛为 CANCELLED。
- RETRY_WAIT：标记 FAILED / PROCESS_RESTARTED，不自动恢复睡眠中的 Retry。

当前不重放 LLM/Tool 调用。对于“外部调用已执行但响应未持久化”的不确定窗口，宁可失败并保留审计轨迹，也不自动重复调用。

启动恢复目前假设单实例部署。多实例同时启动或运行时恢复必须等待 Iteration 4 的 Worker Lease、fencing token 和租约恢复协议，不能直接复用当前全局扫描逻辑。

## 8. 数据库变更

- V3：retry_of_run_id、retry_root_run_id、attempt_no、retry_count、deadline_at、recovery_count 和恢复索引。
- V4：retry_at、agent_request_idempotency（tenant/user/key 唯一、request hash、Run ID）。

状态迁移和对应 Event 在一个事务提交。所有外部 LLM/Tool 请求都在事务之外执行。

## 9. API 汇总

| Method | Endpoint | 用途 |
|---|---|---|
| POST | /api/ops/agent/diagnose | 同步创建并执行诊断；支持 Idempotency-Key |
| GET | /api/ops/agent/runs | 当前用户 Run 列表分页 |
| GET | /api/ops/agent/{taskId} | Run 详情 |
| POST | /api/ops/agent/{taskId}/cancel | 协作式取消 |
| POST | /api/ops/agent/{taskId}/retry | 创建新的手动 Retry Attempt |

主要错误映射：

- 404：Run 不存在或不属于当前用户/租户。
- 409：非法状态迁移、重复请求正在执行、Retry 冲突或重试次数超限。
- 504：Run Deadline 超时。
- 400：分页参数、请求参数或状态过滤值非法。

## 10. 测试与验收

Testcontainers MySQL 集成测试覆盖：

- 状态迁移、Cancel/Complete 竞争、Deadline 最终提交检查。
- 取消后禁止新 Step。
- 手动 Retry Attempt lineage、根链重试上限、并发活动 Attempt 拒绝。
- Retry Wait 持久化、取消 Retry Wait、进程重启恢复。
- 幂等 Key 重复复用和请求体冲突。
- Owner-scoped 列表、状态过滤、分页和边界参数。
- 新 Retry Run 创建与父子关联的事务原子性。

另有 AgentExecutor 单元测试覆盖瞬时异常重试和非瞬时异常不重试。CI 必须以最新分支 HEAD 的 mvn clean verify 成功为准。

## 11. 已知限制 / 不属于本迭代

- 同步 HTTP 请求和同步 backoff；尚无异步 Worker/任务查询轮询模型。
- 自动重试只覆盖分类明确的模型网关瞬时故障；Tool 结果失败仍交给模型处理。
- 进程在 RETRY_WAIT 中崩溃会失败收敛，不会自动重试。
- 不支持安全的 Step 级断点恢复和外部副作用重放。
- 单实例启动恢复不能用于多实例并行运行。
- 幂等记录尚无 TTL/归档清理。
- 不包含 MQ、Redis Lease、Outbox、fencing token、分布式限流（Iteration 4）。
