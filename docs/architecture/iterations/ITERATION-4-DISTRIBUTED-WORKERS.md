# Iteration 4 — 分布式执行引擎

> 状态：核心链路已实现，分布式集成/故障注入测试与生产化治理仍待完成。  
> 分支：`feature/iteration-4-distributed-workers`  
> 前置：Iteration 3 状态机、取消、重试、幂等和恢复策略。

## 1. 目标与边界

将 API 接入和 Agent 执行解耦：API 只负责可信上下文校验、Run 入队和返回任务 ID；独立 Worker 组负责消费、竞争租约、执行 Agent Runtime 和持久化结果。

MySQL 是 Run/Step/Message/Event/Outbox 的事实来源；RabbitMQ 只负责至少一次投递；Redis Lease 负责短期竞争协调；MySQL fencing token 是阻止旧 Worker 写入的最终栅栏。

## 2. 已实现链路

```text
POST /api/ops/agent/diagnose/async
  -> validate caller/service/permissions
  -> MySQL transaction:
       agent_run(status=QUEUED, execution_context_json, deadline_at)
       agent_event(RUN_QUEUED)
       agent_outbox(AGENT_RUN_QUEUED)
  -> OutboxPublisher polls pending rows
  -> RabbitMQ publisher confirm
  -> durable queue aiops.agent.run
  -> AgentRunWorker consumes runId (at-least-once)
  -> Redis SET NX PX lease
  -> MySQL conditional claim:
       QUEUED -> RUNNING
       fencing_token = fencing_token + 1
       lease_owner / lease_until / heartbeat_at
  -> AgentExecutionEngine
       checkpoint + persistence writes validate current owner/token
  -> terminal state and events
```

### 2.1 Outbox

Migration `V5__distributed_execution_outbox_and_leases.sql` adds `agent_outbox`.
Run row, trusted execution context, initial event and outbox record are created in one MySQL transaction. Publisher waits for RabbitMQ publisher confirm before marking the row PUBLISHED. If publish succeeds but process crashes before marking, message may be sent again; duplicate delivery is expected and handled by DB claim.

Publisher errors increment attempts and schedule bounded exponential retry. Multiple publishers may race and publish duplicates; consumers must remain idempotent.

### 2.2 MQ and Worker

- Durable direct exchange: `aiops.agent`.
- Durable queue: `aiops.agent.run`.
- Routing key: `run.execute`.
- Message payload: Run ID only; authoritative request/context is loaded from MySQL.
- Worker claims only `QUEUED` rows with an atomic conditional update. Duplicate messages for an already claimed or terminal Run become no-ops.
- Caller tenant/user/permissions/service/namespace scope are snapshotted from the trusted server-side ToolExecutionContext when enqueuing; they are never read from user-supplied JSON.

### 2.3 Redis Lease + MySQL Lease + fencing token

- Redis key: `aiops:run:lease:{runId}`; acquisition uses SET-if-absent with TTL.
- Worker owner is a per-process UUID.
- Lease TTL: 30 seconds; heartbeat interval: 10 seconds.
- MySQL claim increments `fencing_token` monotonically and stores `lease_owner`, `lease_until`, `heartbeat_at`.
- Heartbeat renews Redis first, then MySQL. If either renewal fails, DB renewal stops and the current worker will lose its lease.
- `WorkerLeaseContext` carries (runId, owner, token) on the worker execution thread.
- Lifecycle checkpoints and Run/Step/Message persistence mutations verify owner + token + unexpired DB lease. Old workers cannot commit later DB writes after a new token is issued.
- Redis lock is not treated as the final correctness boundary; fencing is enforced against MySQL.

### 2.4 Lease recovery

`AgentRunLeaseRecovery` periodically locks expired lease rows with `FOR UPDATE SKIP LOCKED`:
- Expired RUNNING: active Steps become FAILED with `WORKER_LEASE_EXPIRED`; Run returns to QUEUED; recovery count increments; existing Outbox row is reset to PENDING (or recreated) for redelivery.
- Expired CANCEL_REQUESTED: Run converges to CANCELLED and is not replayed.
- Old Worker token is rejected by database fencing after recovery/reclaim.
- Single-instance startup recovery is disabled in distributed mode to avoid one API instance marking another live Worker’s Run as abandoned.

## 3. API

`POST /api/ops/agent/diagnose/async`

Optional `Idempotency-Key` is caller-scoped by tenant + user and request fingerprint. Response is HTTP 202 with `taskId`, `status=QUEUED`, and `statusUrl`. Query task detail through `GET /api/ops/agent/{taskId}`.

The original `/diagnose` endpoint remains synchronous for backward compatibility. Use the async endpoint when distributed mode is enabled.

## 4. Configuration

Distributed infrastructure is opt-in and disabled by default:

- `AGENT_DISTRIBUTED_ENABLED=true`
- `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD`
- `REDIS_HOST`, `REDIS_PORT`
- `AGENT_OUTBOX_POLL_MILLIS` (default 500)
- `AGENT_RECOVERY_POLL_MILLIS` (default 5000)

Redis/RabbitMQ connectivity is required before enabling the async API. DB migration V5 must be applied by Flyway.

## 5. Correctness and failure semantics

| Failure | Expected behavior |
|---|---|
| API commits Run but process dies before publish | Outbox remains PENDING; publisher sends later |
| MQ publish succeeds but Outbox update fails | Duplicate delivery; DB claim allows one Worker |
| MQ redelivers same Run ID | Claim update affects zero rows after first claim |
| Worker crashes | DB lease expires; recovery requeues Run |
| Redis lease lost | Worker stops renewing DB lease; later checkpoint/persistence write is fenced |
| Old Worker returns after a new claim | Old token fails DB fence |
| Cancellation requested during work | Worker checkpoints and converges to CANCELLED; if it crashes, lease recovery finalizes CANCELLED |
| MQ unavailable | Outbox remains pending and retries with backoff |

At-least-once delivery is intentional. Exactly-once execution is not claimed. Fencing protects MySQL state, not external side effects already sent to Prometheus/Elasticsearch/Kubernetes or a model provider. Current registered tools are read-only.

## 6. Remaining work / production hardening

- Add Testcontainers integration tests with real MySQL + RabbitMQ + Redis for Outbox crash windows, duplicate delivery, concurrent claims, lease expiry, stale-token writes, cancellation races and recovery.
- Add dead-letter exchange/queue, poison-message policy, queue TTL/limits and replay tooling.
- Add configurable Worker concurrency, prefetch, per-tenant fairness/quotas, queue isolation and backpressure.
- Integrate asynchronous Retry Attempts and durable retry scheduling; Iteration 3 synchronous retry/backoff is not yet reused by distributed Worker path.
- Add graceful drain: stop new deliveries, wait for active Runs or release/requeue safely on shutdown.
- Add metrics for Outbox lag, queue depth, lease renewal failures, expired leases, duplicate deliveries and Worker saturation.
- Add distributed auth provider and production-grade secret management. The local context provider remains demo-only.
- Validate external tool idempotency before adding any write-capable tool.

## 7. Acceptance checklist

- [x] Atomic Run + Outbox enqueue.
- [x] RabbitMQ durable queue and publisher confirm.
- [x] Duplicate message safe DB claim.
- [x] Redis lease acquisition, compare-and-renew and compare-and-release.
- [x] Monotonic MySQL fencing token.
- [x] Fencing checks on lifecycle checkpoints and persistence mutations.
- [x] Expired RUNNING lease recovery and re-dispatch.
- [x] Expired cancellation lease convergence.
- [x] Async submit API and caller-scoped idempotency.
- [x] MySQL 8 integration tests: atomic Run + Outbox enqueue, caller-scoped idempotency, stale-token rejection, expired-lease recovery and Outbox redrive.\n- [ ] RabbitMQ/Redis real-infrastructure integration and fault-injection tests.
- [ ] DLQ, graceful drain, configurable concurrency and durable async retries.
