# Iteration 4 — MQ、Worker 与分布式任务执行

> 状态：规划中。前置：Iteration 3 状态机、取消、重试和恢复策略。  
> 主文档：[AI Ops Agent 架构主文档](../AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 目标架构

将 API 接入和 Agent 执行解耦：
- API 创建 Run 并写入 QUEUED。
- Outbox/可靠发布机制将任务消息投递到 MQ。
- Worker 消费消息，竞争获取任务执行权。
- Worker 通过数据库租约执行 Run，定期续租。
- 任务完成后写状态和事件，通知查询/订阅端。

~~~text
Client
  → API / AgentRunManager
  → MySQL (Run + Outbox)
  → MQ
  → Agent Worker Group
       → acquire lease + fencing token
       → AgentExecutionEngine
       → LLM / Tool Runtime
       → MySQL state + event
~~~

## 2. MySQL、MQ、Redis 的职责

- **MySQL**：Run/Step/Message/Event 持久化事实来源，保存状态、租约和版本。
- **MQ**：异步任务分发，允许至少一次投递；消息不是任务最终事实。
- **Redis**：短期协调、缓存、分布式限流和可选轻量锁；不能成为唯一任务状态来源。
- **Outbox**：解决数据库事务提交与 MQ 发布之间的双写不一致。

## 3. Lease 与 fencing token

建议 Run 增加：
- lease_owner
- lease_until
- fencing_token
- attempt
- heartbeat_at

Worker 获取租约必须使用数据库原子条件更新。每次重新获得执行权时递增 fencing_token。所有后续状态写入都携带 token，拒绝旧 Worker 的迟到写入。

租约到期不代表旧 Worker 一定停止，因此 fencing token 比单纯分布式锁更重要。

## 4. 消息和幂等

- MQ 默认按至少一次投递设计。
- 消费者以 runId + attempt 或 messageId 去重。
- 任务入队采用 Outbox Pattern。
- Worker 领取任务必须校验状态和租约。
- Step 和 Tool Call 使用幂等标识；对外部非幂等写操作要有明确确认与补偿。
- 处理 poison message、死信、重放和人工恢复。

## 5. 伸缩与隔离

- Worker 按 Agent 类型、队列、租户等级或工具能力分组。
- 限制每个 Worker 的并发 Run、LLM 并发和 Tool 并发。
- 结合租户配额和公平调度，防止单租户耗尽资源。
- 优雅停机：停止领取新任务，当前任务在 Deadline 范围内完成或释放。

## 6. 验收标准

- DB Outbox 与 MQ 投递具备可靠性测试。
- 重复消息不会重复创建或执行同一任务。
- Worker 崩溃后租约到期可重新领取。
- 旧 Worker 的 fencing token 写入被拒绝。
- 长任务续租和停机释放正确。
- 多 Worker 并发压力测试通过。
