# Iteration 5 — 分布式可靠性与生产化治理

> 状态：核心治理能力已实现；真实 MySQL/RabbitMQ/Redis 集成测试已加入 CI，最终 CI 结果以本分支最新提交为准。  
> 分支：feature/iteration-5-production-reliability  
> 前置：Iteration 4 分布式执行引擎。

## 1. 目标

在 Iteration 4 的 Outbox、RabbitMQ、Worker、Redis Lease 和 MySQL Fencing Token 基础上补齐：
- Outbox 有界重试和持久化 Dead Letter。
- RabbitMQ quorum queue、delivery limit 和 DLQ。
- Worker 异步持久化 Retry Wait / Retry Scheduler。
- Worker 优雅 Drain。
- 全局和租户级队列背压、租户并发配额和公平发布。
- 租约/配额修复和低基数 Micrometer 指标。
- MySQL、RabbitMQ、Redis Testcontainers 集成验证。

## 2. Outbox 与 DLQ

### 2.1 Publisher
- 只读取 PENDING、已到期且对应 Run 仍为 QUEUED 的 Outbox。
- 使用 MySQL 8 Window Function 按 tenant 分组计算 ROW_NUMBER()，批次内轮转租户；同时参考当前租户运行槽占用率，减少单租户独占发布批次。
- RabbitMQ Publisher Confirm ACK 后才将 Outbox 更新为 PUBLISHED。
- Publish 与更新 Outbox 不是同一分布式事务；进程在 Confirm 后、更新前崩溃可能重复发布，消费者仍必须幂等。
- 失败按指数退避重新安排；达到 AGENT_OUTBOX_MAX_PUBLISH_ATTEMPTS（默认 20）后将原始消息写入 agent_outbox_dead_letter，Outbox 状态变为 DEAD；仍处于 QUEUED 的 Run 收敛为 FAILED，并记录 OUTBOX_DEAD_LETTERED 事件。

### 2.2 RabbitMQ
- 主队列 aiops.agent.run 使用 quorum queue。
- 最大 delivery limit 默认 5；超过限制后经 aiops.agent.dlx 路由到 aiops.agent.run.dlq。
- DLQ 由独立 listener 消费并归档到 MySQL 的 agent_broker_dead_letter；如果对应 Run 仍为 QUEUED，则收敛为 FAILED/BROKER_DELIVERY_EXHAUSTED。数据库归档失败时 Rabbit listener 异常，消息保持未确认并重投。
- DB Outbox Dead Letter 与 RabbitMQ DLQ 是两个不同层次：前者代表持续发布失败，后者代表消息消费投递超过 broker 限制；两者均有持久化记录。

## 3. 异步 Retry

### 3.1 分类边界
只对 LlmInvocationException 且明确属于临时 Provider 故障的异常进行自动重试，例如连接失败、Socket/Provider Timeout、Rate Limit 和 HTTP 5xx。
以下情况不重试：
- 数据库和 Runtime 持久化错误。
- Tool 执行错误、权限拒绝和参数校验错误。
- SecurityException、IllegalArgumentException、InterruptedException。
- Run 取消、超时或 fencing token 失效。

### 3.2 持久化状态
- Worker 在确认当前 owner/token/lease 仍有效时，将 Run 从 RUNNING 原子转换为 RETRY_WAIT。
- execution_retry_count、retry_at、错误码和 Event 同事务提交；同时释放租约和租户运行槽。该计数独立于 Iteration 3 的 retry_count / retry_root_run_id Attempt 链，避免异步重试污染手动 Retry 血缘。
- Retry Scheduler 使用 FOR UPDATE SKIP LOCKED 扫描到期记录，原子转换为 QUEUED，并重置 Outbox 为 PENDING。
- 默认最多 2 次自动重试，默认退避 1s、2s，上限 30s；Run Deadline 优先，Deadline 已过的 Retry Wait 收敛为 TIMED_OUT。
- 当前分布式自动重试在同一个 Run 上重新执行诊断流程，历史 Step 保留；不是创建新的 retry child Run。若未来需要逐次 Attempt 独立审计，应再引入 Attempt 聚合。

## 4. Worker Drain

- WorkerDrainLifecycle 实现 Spring SmartLifecycle，应用关闭时先停止 Rabbit Listener 容器。
- Listener 容器停止过程等待在途消息处理结束；HTTP Server 使用 graceful shutdown。
- 已进入 Drain 的 Worker 不再领取新任务；若发生关闭竞态，任务 Outbox 延迟重置为 PENDING，消息 ACK 后由 Outbox 再次发布。
- 进程被 SIGKILL、机器断电或超过关闭窗口时，仍由 Lease Recovery 兜底；Drain 不替代租约恢复。

## 5. 背压与租户公平

### 5.1 API Admission
Migration V6 新增：
- agent_tenant_runtime_limit：每租户 max_running、max_queued、running_count。
- agent_global_runtime_limit：全局 queued 上限的单行互斥锁。

异步提交在同一个事务内锁定租户配额行和全局配额行后检查队列长度：
- 租户队列满：HTTP 429。
- 全局队列满：HTTP 503。
- 幂等重放优先返回原任务，不重复占用队列容量。

### 5.2 Worker Admission
- MySQL 原子锁定租户配额行后检查 running_count < max_running，再领取 Run 并递增 Fencing Token。
- 超出租户并发配额的消息不会启动 Agent；对应 Outbox 延迟重置为 PENDING，等待后续调度。
- Worker 释放、Retry Wait、Lease Recovery 释放运行槽；定时 Reconciler 对比 Run 状态重新计算租户运行数，修复进程崩溃导致的计数漂移。
- 默认每租户最多并发 2、排队 100；全局排队 5000。
- Publisher 批次采用租户分组轮转；这是基于 DB 队列的轻量公平策略，不是严格 WFQ，也不提供租户优先级保证。

### 5.3 Worker 并发
- 默认 Listener concurrency 2，最大 concurrency 8。
- Prefetch 默认 1，避免单 Worker 预取大量消息后形成隐性队头阻塞。
- 参数可通过环境变量调整；应结合 LLM Provider 限流、DB Pool、工具线程池和租户配额压测后设置。

## 6. 配额修复与可观测性

AgentTenantQuotaReconciler 默认每 30 秒重新计算活跃租户运行槽，涵盖 RUNNING 和 CANCEL_REQUESTED。

Micrometer 低基数指标：
- aiops.worker.active
- aiops.worker.draining
- aiops.worker.started
- aiops.worker.succeeded
- aiops.worker.failed
- aiops.worker.retry.scheduled
- aiops.worker.duplicate.delivery
- aiops.worker.tenant.capacity.deferred
- aiops.worker.lease.lost
- aiops.worker.fencing.rejected
- aiops.outbox.pending
- aiops.outbox.dead
- aiops.outbox.oldest.age.seconds
- aiops.rabbit.queue.depth
- aiops.rabbit.dlq.depth
- aiops.rabbit.dlq.archived
- aiops.worker.lease.expired
- aiops.worker.lease.recoveries
- aiops.outbox.published
- aiops.outbox.publish.failed
- aiops.runs.queued
- aiops.runs.running
- aiops.runs.retry.waiting

指标不使用 tenantId、runId、userId 等高基数标签。DB Gauge 刷新失败不会影响任务执行。

## 7. 配置

| 环境变量 | 默认值 | 说明 |
|---|---:|---|
| AGENT_WORKER_CONCURRENCY | 2 | Listener 最小并发 |
| AGENT_WORKER_MAX_CONCURRENCY | 8 | Listener 最大并发 |
| AGENT_WORKER_PREFETCH | 1 | Rabbit prefetch |
| AGENT_TENANT_MAX_RUNNING | 2 | 每租户最大并发 |
| AGENT_TENANT_MAX_QUEUED | 100 | 每租户最大排队 |
| AGENT_GLOBAL_MAX_QUEUED | 5000 | 全局最大排队 |
| AGENT_DISTRIBUTED_MAX_RETRIES | 2 | Provider 自动重试次数 |
| AGENT_DISTRIBUTED_RETRY_INITIAL_MILLIS | 1000 | Retry 初始退避 |
| AGENT_DISTRIBUTED_RETRY_MAX_MILLIS | 30000 | Retry 最大退避 |
| AGENT_RETRY_POLL_MILLIS | 1000 | Retry Scheduler 扫描周期 |
| AGENT_MAX_WORKER_RECOVERIES | 5 | Worker 租约恢复上限 |
| AGENT_OUTBOX_BATCH_SIZE | 50 | Outbox 发布批次 |
| AGENT_OUTBOX_MAX_PUBLISH_ATTEMPTS | 20 | Outbox Dead Letter 阈值 |
| AGENT_DRAIN_TIMEOUT | 5m | Spring 生命周期 Drain 等待 |
| AGENT_DRAIN_TIMEOUT_MILLIS | 300000 | Rabbit Listener Shutdown 等待 |

本地启动 Redis 和 RabbitMQ：

~~~bash
docker compose -f local-dev/docker-compose.yml --profile distributed up -d redis rabbitmq
~~~

随后设置 AGENT_DISTRIBUTED_ENABLED=true 并配置 MySQL、Redis、RabbitMQ 连接。

## 8. 故障语义

| 故障 | 处理 |
|---|---|
| Rabbit 发布失败 | Outbox 指数退避；达到阈值进入 DB Dead Letter |
| Confirm 后 Outbox 更新前崩溃 | 允许重复消息，DB Claim 幂等 |
| Broker 重复投递 | Redis Lease + MySQL 条件 Claim；最多 delivery limit 后进入 Rabbit DLQ |
| Provider 临时错误 | 持久化 RETRY_WAIT，Retry Scheduler 到期重新入队 |
| Worker 崩溃 | Lease 到期后 Recovery 重新入队；Deadline 已过则 TIMED_OUT |
| 租户并发达到上限 | 延迟重置 Outbox，不启动新 Worker Run |
| 进程正常关闭 | 停止新消费并等待在途处理 |
| 配额计数漂移 | 定时 Reconciler 按 Run 状态重算 |
| Redis Lease 丢失 | Worker 停止后续持久化写入，MySQL Fencing Token 拒绝旧 Worker |

仍然是至少一次投递，不承诺 Exactly Once。Fencing Token 保护 MySQL，不会撤销已经发出的外部 HTTP 请求；当前工具仍为只读。

## 9. 测试覆盖

- MySQL 8 Testcontainers：Run + Outbox 原子入队、幂等、租户/全局队列背压、租户并发配额、过期 Lease 恢复与恢复上限、Retry Wait 到期重新入队、Outbox Dead Letter、Rabbit DLQ 归档。
- RabbitMQ Testcontainers：Publisher Confirm ACK、重复消息投递。
- Redis Testcontainers：Lease acquire、owner compare-and-renew、owner compare-and-release。
- Unit Test：仅对临时 LLM Provider 错误重试、指数退避上限。

## 10. 尚未纳入本迭代的生产工作

- Dead Letter 管理 API / Web UI、受 RBAC 保护的人工 Replay 和审计。
- OpenTelemetry Trace 跨 API / Outbox / MQ / Worker / Tool 的完整传播。
- RabbitMQ 队列深度、Consumer Utilization、DLQ 深度告警和 Prometheus Alert Rules。
- 多 Region、跨机房灾备、容量自动伸缩和严格 Weighted Fair Queuing。
- 生产身份认证、密钥管理、租户配额动态管理 API。
- 对未来写操作工具建立外部幂等键、操作回执和补偿协议。

## 11. 验收清单

- [x] Outbox 有界指数退避与 DB Dead Letter。
- [x] Rabbit quorum queue、delivery limit、DLQ。
- [x] LLM Provider 临时错误的持久化 Retry Wait。
- [x] Retry Scheduler 到期重新入队和 Deadline 收敛。
- [x] Worker Graceful Drain。
- [x] 全局 / 租户队列 Admission。
- [x] 租户运行槽与并发配额。
- [x] Outbox 批次租户轮转。
- [x] 租户配额定时 Reconciler。
- [x] Micrometer Worker / Outbox / Run 指标。
- [x] MySQL / RabbitMQ / Redis Testcontainers 测试。
- [ ] DLQ 人工 Replay 管理 API 与 RBAC。
- [ ] 生产级 OpenTelemetry 全链路 Trace 与告警规则。
