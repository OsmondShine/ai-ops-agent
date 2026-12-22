# Iteration 4：分布式执行引擎

> **状态：** 核心执行链路已实现；分布式集成测试、故障注入测试及生产化治理仍待完成。  
> **对应分支：** `feature/iteration-4-distributed-workers`  
> **前置依赖：** Iteration 3 已实现的状态机、任务取消、重试、幂等及恢复策略。  
> **英文原文：** `ITERATION-4-DISTRIBUTED-WORKERS.md`

## 1. 建设目标与职责边界

本迭代的核心目标是将 API 请求接入与 Agent 任务执行解耦，建立可横向扩展的分布式执行引擎。

整体职责划分如下：

- **API 服务：** 负责调用方可信上下文校验、任务（Run）入队，并向调用方返回任务 ID；不直接承担耗时的 Agent 执行工作。
- **Worker 集群：** 负责消费任务消息、竞争并获取执行租约、运行 Agent Runtime，以及持久化执行结果。
- **MySQL：** 作为 Run、Step、Message、Event 和 Outbox 数据的权威事实来源（Source of Truth）。
- **RabbitMQ：** 负责任务消息的至少一次投递（At-least-once Delivery），不承担任务状态的权威存储职责。
- **Redis Lease：** 用于短期分布式竞争协调，帮助 Worker 竞争任务执行权。
- **MySQL Fencing Token：** 作为防止过期 Worker 写入数据的最终安全栅栏，确保旧 Worker 无法覆盖新 Worker 的执行结果。

需要明确：Redis 锁并不是最终的数据正确性保障。真正阻止旧 Worker 写入的是基于 MySQL 租约状态和 Fencing Token 的数据库校验。

## 2. 已实现的核心执行链路

当前分布式执行链路如下：

```text
POST /api/ops/agent/diagnose/async
  -> 校验调用方、服务身份及权限
  -> 开启 MySQL 事务：
       agent_run(status=QUEUED, execution_context_json, deadline_at)
       agent_event(RUN_QUEUED)
       agent_outbox(AGENT_RUN_QUEUED)
  -> OutboxPublisher 轮询待发布记录
  -> 等待 RabbitMQ Publisher Confirm（发布确认）
  -> 持久化队列 aiops.agent.run
  -> AgentRunWorker 消费消息，仅获取 runId（至少一次投递）
  -> 通过 Redis SET NX PX 获取租约
  -> 执行 MySQL 条件式任务认领：
       QUEUED -> RUNNING
       fencing_token = fencing_token + 1
       lease_owner / lease_until / heartbeat_at
  -> AgentExecutionEngine 执行任务
       Checkpoint 和持久化写入均校验当前 owner/token
  -> 写入终态及相关事件
```

### 2.1 Outbox：事务消息与可靠投递

数据库迁移脚本：

`V5__distributed_execution_outbox_and_leases.sql`

该脚本新增了 `agent_outbox` 表，用于实现业务数据变更与消息投递之间的可靠衔接。

**入队阶段的事务一致性**

创建任务时，在同一个 MySQL 事务中完成以下操作：

1. 创建 Run 记录。
2. 保存可信执行上下文（Trusted Execution Context）。
3. 创建初始任务事件。
4. 创建 Outbox 消息记录。

这样可以避免 Run 已成功入库，但消息记录未创建，导致任务永久无法投递的问题。

**消息发布阶段**

OutboxPublisher 轮询待发布记录，将消息发送到 RabbitMQ。只有收到 RabbitMQ Publisher Confirm（发布确认）后，才将对应 Outbox 记录标记为 `PUBLISHED`。

如果消息已经发布成功，但进程在更新 Outbox 状态之前崩溃，那么该消息可能再次被发布。因此，系统必须接受重复投递，并通过消费者侧的数据库任务认领机制保证重复消息不会导致重复执行。

**失败重试**

- 发布失败时，增加失败尝试次数（Attempts）。
- 根据有界指数退避策略（Bounded Exponential Backoff）安排下一次重试。
- 多个 Publisher 并发运行时，可能竞争并重复发布同一条消息。
- 因此，消费者必须保持幂等性（Idempotency）。

### 2.2 MQ 与 Worker：消息消费和任务执行

当前消息基础设施配置如下：

| 配置项 | 配置值 | 说明 |
|---|---|---|
| Exchange | `aiops.agent` | 持久化 Direct Exchange |
| Queue | `aiops.agent.run` | 持久化任务队列 |
| Routing Key | `run.execute` | 任务执行路由键 |
| Message Payload | Run ID | 消息中仅包含任务 ID |

**关键设计原则**

1. RabbitMQ 使用持久化 Direct Exchange 和持久化 Queue。
2. 消息载荷仅包含 Run ID，不携带完整的任务请求和执行上下文。
3. Worker 收到消息后，根据 Run ID 从 MySQL 加载权威任务数据和执行上下文。
4. Worker 通过原子条件更新（Atomic Conditional Update）认领任务，且只允许认领状态为 `QUEUED` 的 Run。
5. 对于已经被其他 Worker 认领或已经进入终态的 Run，重复消息应直接作为无操作（No-op）处理。

**可信执行上下文**

任务入队时，从服务端可信的 `ToolExecutionContext` 中快照保存以下信息：

- 调用方租户（Tenant）。
- 调用方用户（User）。
- 调用方权限（Permissions）。
- 服务身份（Service）。
- 命名空间范围（Namespace Scope）。

这些信息只能来自服务端可信上下文，绝不能从用户提交的 JSON 中直接读取或信任。

这样可以避免调用方通过伪造请求字段，篡改任务执行身份或扩大任务权限范围。

### 2.3 Redis Lease、MySQL Lease 与 Fencing Token

本节描述分布式 Worker 竞争任务执行权时的租约机制，以及防止旧 Worker 写入数据的最终一致性保障。

**Redis Lease 配置**

| 配置项 | 配置值 | 说明 |
|---|---|---|
| Redis Key | `aiops:run:lease:{runId}` | 每个 Run 对应一个租约 Key |
| 获取方式 | `SET NX PX` | 仅当 Key 不存在时创建，并设置过期时间 |
| Worker Owner | 每个进程独立生成的 UUID | 标识租约持有者 |
| Lease TTL | 30 秒 | 租约有效期 |
| Heartbeat Interval | 10 秒 | 心跳续约间隔 |

**MySQL 任务认领与 Fencing Token**

Worker 获取 Redis Lease 后，还需要通过 MySQL 条件更新完成任务认领：

1. 仅当 Run 状态为 `QUEUED` 时允许认领。
2. 将 Run 状态从 `QUEUED` 更新为 `RUNNING`。
3. 将 `fencing_token` 单调递增（`fencing_token = fencing_token + 1`）。
4. 保存 `lease_owner`、`lease_until` 和 `heartbeat_at`。

Fencing Token 是单调递增的任务执行世代标识。每次新的有效认领都会生成更大的 Token。旧 Worker 即使在网络分区、长时间暂停或租约过期后恢复，也无法使用旧 Token 写入数据库。

**心跳续约机制**

Worker 按照以下顺序执行续约：

1. 首先续约 Redis Lease。
2. Redis 续约成功后，再续约 MySQL Lease。
3. 如果任意一项续约失败，则停止数据库租约续约；当前 Worker 将失去任务租约。

**WorkerLeaseContext**

执行线程通过 `WorkerLeaseContext` 携带以下信息：

- `runId`：任务 ID。
- `owner`：当前 Worker 的唯一标识。
- `token`：当前任务认领对应的 Fencing Token。

**数据库写入栅栏**

以下操作均需要校验当前 Worker 的 Owner、Token，以及数据库租约是否仍然有效：

- 生命周期检查点（Lifecycle Checkpoints）。
- Run 持久化变更。
- Step 持久化变更。
- Message 持久化变更。

只有当前租约持有者使用匹配的 Owner 和 Token，且数据库租约尚未过期时，写入才允许通过。

当新的 Worker 重新认领任务并获得更大的 Fencing Token 后，旧 Worker 的 Token 将无法通过数据库校验，因此不能再提交后续写入。

**核心结论：** Redis 锁负责分布式竞争协调，MySQL Lease 负责持有者和租约状态管理，Fencing Token 负责阻止过期 Worker 写入。三者职责不同，不能将 Redis 锁本身视为最终正确性边界。

### 2.4 Lease Recovery：租约过期与任务恢复

系统通过 `AgentRunLeaseRecovery` 定期扫描和处理租约过期的任务。

恢复过程使用 `FOR UPDATE SKIP LOCKED` 锁定过期租约记录，避免多个恢复实例同时处理同一条记录。

根据任务当前状态，采取不同的恢复策略：

**场景一：RUNNING 状态的租约过期**

1. 将正在执行的 Step 标记为 `FAILED`。
2. 失败原因记录为 `WORKER_LEASE_EXPIRED`。
3. 将 Run 状态恢复为 `QUEUED`。
4. 增加任务恢复次数（Recovery Count）。
5. 将已有 Outbox 记录重置为 `PENDING`；如果原记录不存在，则重新创建 Outbox 记录。
6. 后续由 OutboxPublisher 重新投递任务。

**场景二：CANCEL_REQUESTED 状态的租约过期**

- 将 Run 收敛为 `CANCELLED`。
- 不再重新投递或执行该任务。

**旧 Worker 的隔离**

恢复和重新认领后，数据库中的 Fencing Token 已更新。旧 Worker 后续尝试写入时，将因 Token 不匹配而被数据库拒绝。

**分布式模式下的启动恢复约束**

分布式模式下禁用单实例启动恢复逻辑，避免某个 API 实例错误地将其他仍在正常运行的 Worker 所持有的 Run 标记为 abandoned（已遗弃）。

## 3. API 设计

### 3.1 异步任务提交接口

```http
POST /api/ops/agent/diagnose/async
```

该接口负责提交异步诊断任务，并立即返回任务标识，不等待 Agent Runtime 执行完成。

**幂等请求头**

支持可选的：

```http
Idempotency-Key: <caller-generated-key>
```

幂等键按照以下维度进行调用方隔离：

- Tenant。
- User。
- Request Fingerprint（请求指纹）。

因此，不同租户或用户即使使用相同的幂等键，也不会相互影响。

**响应**

接口返回 HTTP `202 Accepted`，包含：

- `taskId`：任务 ID。
- `status=QUEUED`：任务已进入排队状态。
- `statusUrl`：任务状态查询地址。

### 3.2 任务详情查询接口

```http
GET /api/ops/agent/{taskId}
```

调用方通过该接口查询异步任务详情和执行状态。

### 3.3 同步接口兼容性

原有的：

```http
POST /diagnose
```

仍然保留同步执行语义，以保证向后兼容（Backward Compatibility）。

启用分布式模式后，应使用异步提交接口。

## 4. 配置说明

分布式基础设施采用显式启用机制，默认关闭（Opt-in）。

| 配置项 | 示例值 / 默认值 | 说明 |
|---|---|---|
| `AGENT_DISTRIBUTED_ENABLED` | `true` | 启用分布式执行模式 |
| `RABBITMQ_HOST` | 按环境配置 | RabbitMQ 主机地址 |
| `RABBITMQ_PORT` | 按环境配置 | RabbitMQ 端口 |
| `RABBITMQ_USERNAME` | 按环境配置 | RabbitMQ 用户名 |
| `RABBITMQ_PASSWORD` | 按环境配置 | RabbitMQ 密码 |
| `REDIS_HOST` | 按环境配置 | Redis 主机地址 |
| `REDIS_PORT` | 按环境配置 | Redis 端口 |
| `AGENT_OUTBOX_POLL_MILLIS` | `500` | Outbox 轮询间隔，单位毫秒 |
| `AGENT_RECOVERY_POLL_MILLIS` | `5000` | 租约恢复轮询间隔，单位毫秒 |

**启用前置条件**

1. Redis 和 RabbitMQ 必须已经部署，并且应用能够正常连接。
2. 启用异步 API 前，必须确认 Redis 和 RabbitMQ 的连通性。
3. 必须先通过 Flyway 执行数据库迁移脚本 V5。
4. 生产环境中应通过安全的配置或密钥管理机制注入账号密码，不应将敏感凭据硬编码到代码仓库。

## 5. 正确性保证与故障语义

系统采用至少一次消息投递，并通过数据库条件认领、租约和 Fencing Token 保证任务状态的一致性。

| 故障场景 | 预期处理行为 |
|---|---|
| API 已提交 Run，但在消息发布前进程崩溃 | Outbox 记录仍为 `PENDING`，后续 Publisher 会继续发布 |
| MQ 消息发布成功，但 Outbox 状态更新失败 | 可能产生重复投递；数据库任务认领保证只有一个 Worker 成功认领 |
| MQ 对同一个 Run ID 重复投递 | 第一个 Worker 成功认领后，后续条件更新影响零行，不会重复认领 |
| Worker 执行期间崩溃 | MySQL Lease 过期，恢复任务将 Run 重新入队 |
| Redis Lease 丢失 | Worker 停止续约 MySQL Lease；后续检查点或持久化写入会受到 Fencing Token 约束 |
| 旧 Worker 在新 Worker 认领后恢复运行 | 旧 Fencing Token 无法通过数据库栅栏校验 |
| 执行过程中收到取消请求 | Worker 在检查点处理取消并最终收敛到 `CANCELLED`；如果 Worker 崩溃，则由租约恢复流程完成取消收敛 |
| MQ 不可用 | Outbox 记录保留为待发布状态，并按照退避策略重试 |

**消息投递语义**

系统明确采用 At-least-once Delivery（至少一次投递），不承诺 Exactly-once Execution（恰好执行一次）。

需要区分以下两个概念：

- **消息至少一次投递：** MQ 可能重复投递同一条消息。
- **任务执行幂等性：** 消费者通过数据库条件认领等机制，避免重复消息造成重复任务认领。

**外部副作用边界**

Fencing Token 只能保护 MySQL 中的任务状态和持久化数据，无法撤销已经发送到以下外部系统的副作用：

- Prometheus。
- Elasticsearch。
- Kubernetes。
- 模型服务提供商（Model Provider）。

因此，不能仅凭数据库 Fencing Token 就认为外部操作具备 exactly-once 语义。

当前已注册的 Tools 均为只读工具。在引入任何具备写入能力的 Tool 之前，必须先验证其外部操作幂等性，并设计必要的去重、补偿和结果核验机制。

## 6. 待完成工作与生产化加固

当前核心链路已经实现，但距离完整的生产级分布式执行能力仍有以下工作需要完成。

### 6.1 分布式集成测试与故障注入

使用 Testcontainers 启动真实的 MySQL、RabbitMQ 和 Redis，补充以下测试：

- Outbox 发布过程中的崩溃窗口测试。
- MQ 重复投递测试。
- 多 Worker 并发认领测试。
- 租约过期测试。
- 过期 Fencing Token 写入拒绝测试。
- 取消请求与任务恢复之间的竞态测试。
- 租约恢复及消息重新投递测试。

### 6.2 MQ 消息治理

补充以下能力：

- 死信交换机与死信队列（Dead Letter Exchange / Dead Letter Queue，DLX / DLQ）。
- 毒消息处理策略（Poison Message Policy）。
- 队列 TTL 和长度限制。
- 消息重新投递及回放工具（Replay Tooling）。

### 6.3 Worker 调度与资源治理

补充以下能力：

- Worker 并发数可配置。
- RabbitMQ Prefetch 可配置。
- 按租户实施公平调度（Per-tenant Fairness）。
- 租户级任务配额（Quotas）。
- 队列隔离（Queue Isolation）。
- 背压控制（Backpressure）。

### 6.4 异步重试机制

当前 Iteration 3 已实现同步重试和退避机制，但分布式 Worker 执行路径尚未复用这套机制。

需要补充：

- 异步 Retry Attempts。
- 持久化重试调度（Durable Retry Scheduling）。
- 与任务状态机、租约恢复和 MQ 投递机制的协同。

### 6.5 Worker 优雅停机

实现 Graceful Drain：

1. 停止接收新的消息投递。
2. 等待当前正在执行的 Run 完成。
3. 如果无法等待任务完成，则安全释放租约或重新入队。
4. 确保停机过程不会造成任务丢失或不受控的重复执行。

### 6.6 可观测性与运行指标

增加以下监控指标：

- Outbox 消息积压延迟（Outbox Lag）。
- MQ 队列深度（Queue Depth）。
- 租约续约失败次数（Lease Renewal Failures）。
- 租约过期次数（Expired Leases）。
- 重复消息投递次数（Duplicate Deliveries）。
- Worker 资源饱和度（Worker Saturation）。

### 6.7 身份认证与密钥管理

补充分布式身份认证提供方（Distributed Auth Provider）和生产级密钥管理（Production-grade Secret Management）。

当前本地上下文提供者（Local Context Provider）仅用于 Demo 和本地开发环境，不能直接用于生产环境。

### 6.8 外部工具幂等性

在引入任何具备写入能力的 Tool 之前，必须验证外部工具操作的幂等性，明确重复执行、超时重试、执行结果不确定等场景下的处理策略。

## 7. 验收清单

以下清单用于跟踪 Iteration 4 的实现状态。

### 7.1 已完成

- [x] Run 与 Outbox 的原子事务入队。
- [x] RabbitMQ 持久化队列及 Publisher Confirm。
- [x] 基于数据库条件认领的重复消息安全处理。
- [x] Redis Lease 获取、比较后续约（Compare-and-Renew）和比较后释放（Compare-and-Release）。
- [x] MySQL 单调递增 Fencing Token。
- [x] 生命周期检查点和持久化变更中的 Fencing 校验。
- [x] RUNNING 状态下租约过期后的任务恢复与重新分发。
- [x] 取消状态下租约过期后的状态收敛。
- [x] 异步任务提交 API 和调用方维度的幂等控制。
- [x] MySQL 8 集成测试：Run 与 Outbox 原子入队、调用方维度幂等、过期 Token 拒绝、租约过期恢复及 Outbox 重新投递。

### 7.2 尚未完成

- [ ] 基于真实 RabbitMQ 和 Redis 基础设施的集成测试及故障注入测试。
- [ ] 死信队列（DLQ）。
- [ ] Worker 优雅停机（Graceful Drain）。
- [ ] Worker 并发数可配置。
- [ ] 持久化异步重试机制（Durable Async Retries）。

---

## 附录：核心术语对照

| 英文术语 | 中文说明 |
|---|---|
| Agent Runtime | Agent 运行时 |
| Worker | 后台任务执行工作节点 |
| Run | 一次 Agent 任务执行实例 |
| Step | 任务执行步骤 |
| Message | 消息记录 |
| Event | 事件记录 |
| Outbox | 事务发件箱 |
| MQ / Message Queue | 消息队列 |
| Publisher Confirm | 消息发布确认 |
| At-least-once Delivery | 至少一次投递 |
| Idempotency | 幂等性 |
| Lease | 租约 |
| Heartbeat | 心跳 |
| Fencing Token | 栅栏令牌，用于阻止过期执行者写入 |
| Checkpoint | 执行检查点 |
| Lease Recovery | 租约过期恢复 |
| Redrive | 重新投递 |
| Dead Letter Queue | 死信队列 |
| Poison Message | 毒消息，指持续无法被正常处理的消息 |
| Graceful Drain | 优雅排空，停止接收新任务并安全处理存量任务 |
| Backpressure | 背压控制 |
| Source of Truth | 权威事实来源 |
| Fault Injection | 故障注入测试 |
| Testcontainers | 基于容器的集成测试工具 |
| Exactly-once Execution | 恰好执行一次 |
