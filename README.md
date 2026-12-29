# AI Ops Agent — Runtime MVP

## 架构文档入口

项目核心架构、执行链路和 Runtime 2.0 演进计划统一维护在：

**[AI Ops Agent — 核心架构与演进主文档](docs/architecture/AI-OPS-AGENT-ARCHITECTURE.md)**

主文档按“架构原则 → 逻辑架构 → 核心链路 → 领域模型 → 安全边界 → 迭代路线”组织；具体迭代和专项设计拆分为独立文档并从主文档链接：
- [Iteration 1 — 任务持久化](docs/architecture/iterations/ITERATION-1-PERSISTENCE.md)
- [Iteration 2 — 可控执行引擎](docs/architecture/iterations/ITERATION-2-CONTROLLED-EXECUTION.md)
- [Iteration 3 — 生命周期与恢复](docs/architecture/iterations/ITERATION-3-LIFECYCLE-RECOVERY.md)
- [Iteration 4 — 分布式 Worker](docs/architecture/iterations/ITERATION-4-DISTRIBUTED-WORKERS.md)
- [Iteration 5 — 分布式可靠性与生产化治理](docs/architecture/iterations/ITERATION-5-DISTRIBUTED-RELIABILITY.md)
- [安全治理与人工审批](docs/architecture/SECURITY-AND-APPROVAL.md)
- [Iteration 7 — 生产身份认证、RBAC 与安全审计](docs/architecture/iterations/ITERATION-7-IDENTITY-RBAC-AUDIT.md)
- [Iteration 8 — 企业级 RAG](docs/architecture/iterations/ITERATION-8-ENTERPRISE-RAG.md)
- [Iteration 8.1 — RAG 检索相关性优化](docs/architecture/iterations/ITERATION-8-ENTERPRISE-RAG-SEARCH-OPTIMIZATION.md)
- [企业级 RAG 设计](docs/architecture/RAG-DESIGN.md)


一个只读的智能运维 Agent Maven 项目，演示以下核心链路：

- `AgentExecutor`：创建持久化 Run，执行生命周期策略和有界自动重试。
- `AgentExecutionEngine`：Java 自主控制 LLM ↔ Tool 循环；Spring AI ChatClient 仅执行单轮模型请求。
- `ToolRegistry`：注册和发现 `AgentTool`。
- `ToolExecutor`：统一执行权限、风险等级、超时、线程池和审计日志检查。
- `PrometheusMetricsTool`：调用 Prometheus HTTP API 查询固定指标模板。
- `ElasticsearchLogsTool`：调用 Elasticsearch Search API 查询日志（ELK 中的 Elasticsearch 接口）。
- `KubernetesPodsTool`：通过 Kubernetes API 只读查询 Pods 和 Events。
- `OpsAiTools`：Spring AI `@Tool` Facade，只向模型公开受控工具 Schema；自动 Tool Calling 已关闭，由 Java Runtime 校验并执行 Tool Call。

> 当前版本只允许 `READ_ONLY` 工具。没有 Shell、任意 PromQL、任意 SQL 或 Kubernetes 写操作。

## 1. 版本

- Java 21
- Spring Boot 4.2.0
- Spring AI 2.1.0
- MySQL 8.0+
- Maven 3.6.3+

Spring AI 2.1.x 要求 Spring Boot 4.2.x。项目依赖版本由 Spring AI BOM 管理。

## 2. 目录结构

```text
src/main/java/com/example/aiops
├── agent               # AgentExecutor、请求与响应 DTO
├── config              # RestClient 与线程池配置
├── context             # 工具执行上下文、调用者上下文 Provider
├── controller          # HTTP API
├── tool                # ToolRegistry、ToolExecutor、工具契约和 Spring AI Facade
├── persistence         # Agent Run / Step / Message / Event 持久化与查询
│   └── impl            # Prometheus / Elasticsearch / Kubernetes 工具
└── util                # Map 解析辅助类
```

## 3. 配置环境变量

任务持久化使用 Spring JDBC + MySQL + Flyway。首次启动会自动执行 `src/main/resources/db/migration` 下的数据库迁移。

```bash
export DB_URL="jdbc:mysql://localhost:3306/ai_ops_agent?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC"
export DB_USERNAME="ai_ops_agent"
export DB_PASSWORD="替换为数据库密码"
export DB_POOL_MAX_SIZE="10"
```

请先创建数据库和最小权限数据库账号。生产环境应由 DBA 预先执行 Flyway migration，并按运行时所需权限收紧应用账号权限；不要把数据库密码提交到仓库。

至少准备以下外部系统：

- Prometheus：启用 Prometheus HTTP API。
- Elasticsearch：可访问的日志索引和只读账号。
- Kubernetes：具备只读 RBAC 权限的 ServiceAccount Token。
- 一个支持 Tool Calling 的模型或 OpenAI-compatible LLM Gateway。

示例：

```bash
export LLM_GATEWAY_BASE_URL="https://api.openai.com"
export LLM_API_KEY="替换为你的模型网关 API Key"
export LLM_MODEL="gpt-4o-mini"

export PROMETHEUS_URL="http://localhost:9090"
export PROMETHEUS_SERVICE_LABEL="application"

export ELASTICSEARCH_URL="http://localhost:9200"
export ELASTICSEARCH_INDEX_PATTERN="logs-*"
# 可选：二选一，API Key 或 Basic Auth
export ELASTICSEARCH_API_KEY=""
export ELASTICSEARCH_USERNAME=""
export ELASTICSEARCH_PASSWORD=""

export KUBERNETES_API_URL="https://your-kubernetes-api:6443"
export KUBERNETES_TOKEN_FILE="/path/to/read-only-service-account-token"
export KUBERNETES_CA_FILE="/path/to/kubernetes/ca.crt"
export KUBERNETES_ALLOWED_NAMESPACES="default,staging"

export OPS_TENANT_ID="demo-tenant"
export OPS_USER_ID="local-developer"
export OPS_ENVIRONMENT="dev"
export OPS_PERMISSIONS="OPS_METRICS_READ,OPS_LOGS_READ,OPS_K8S_READ"
export OPS_ALLOWED_SERVICES="gateway,auth-service,video-list"
# 多租户数据源具备标签时启用：
export PROMETHEUS_TENANT_LABEL="tenant_id"
export PROMETHEUS_ENVIRONMENT_LABEL="environment"
export ELASTICSEARCH_TENANT_FIELD="tenant.id"
export ELASTICSEARCH_ENVIRONMENT_FIELD="labels.environment"
```

如果 Elasticsearch 采用 Elastic API Key，`ELASTICSEARCH_API_KEY` 应为 Elasticsearch 要求的 Base64 编码 API Key 凭证，代码会按 `Authorization: ApiKey ...` 发送。

Kubernetes Token 可通过 `KUBERNETES_BEARER_TOKEN` 直接注入，也可以通过 `KUBERNETES_TOKEN_FILE` 指向 ServiceAccount token 文件。CA 可通过 `KUBERNETES_CA_FILE` 指向 PEM 格式证书；默认路径为集群内 ServiceAccount 的 `ca.crt`。代码只将该 CA 加入 Kubernetes HTTP Client 的信任链，HTTPS 证书校验保持开启；不要为了省事在生产环境关闭 TLS 校验。

## 4. 启动

```bash
# Docker 可用时会启动一次性 MySQL 8 容器执行集成测试；无 Docker 时该集成测试会跳过
mvn clean verify

# 启动应用
mvn spring-boot:run
```

或者：

```bash
mvn clean package
java -jar target/ai-ops-agent-0.1.0-SNAPSHOT.jar
```

检查健康状态：

```bash
curl http://localhost:8080/actuator/health
curl http://localhost:8080/api/ops/tools
```

调用诊断 API：

```bash
curl -X POST http://localhost:8080/api/ops/agent/diagnose \
  -H 'Content-Type: application/json' \
  -d '{
    "serviceName": "gateway",
    "question": "分析 gateway 最近半小时的错误率和延迟是否异常，结合日志与 Pod 状态分析可能原因。",
    "lookbackMinutes": 30
  }'
```

建议客户端为每个逻辑请求生成唯一幂等键，防止网络重试重复创建任务：

```bash
curl -X POST http://localhost:8080/api/ops/agent/diagnose \\
  -H 'Content-Type: application/json' \\
  -H 'Idempotency-Key: diagnose-gateway-2026-12-18-001' \\
  -d '{"serviceName":"gateway","question":"Check latency","lookbackMinutes":30}'
```

查询任务详情（任务 ID 使用诊断 API 返回的 `taskId`）：

```bash
curl http://localhost:8080/api/ops/agent/<taskId>
```

任务详情包含 Run 基本信息、步骤、用户/最终消息和生命周期事件。接口从服务端调用者上下文获取 tenant/user，并只允许任务创建者读取；不存在或不属于当前调用者的任务统一返回 `404 TASK_NOT_FOUND`。为控制响应大小，steps/messages/events 分别最多返回 200/200/500 条，并通过 `stepsTruncated`、`messagesTruncated`、`eventsTruncated` 标明是否截断。

## 5. 关键执行链路

```text
POST /api/ops/agent/diagnose
           |
           v
     AgentExecutor / Run Lifecycle
           | create Run + Deadline + optional Idempotency-Key
           v
     AgentExecutionEngine (Java loop)
           |
           +---- LlmClient.complete(messages)
           |          |
           |          v
           |    Spring AI ChatClient (one model turn)
           |          |
           |          v
           |    Assistant Tool Calls / Final Answer
           |
           +---- Tool Call validation / allowlist / budget
           |
           v
      ToolExecutor / AgentTool
           | READ_ONLY + permission + timeout + Step audit
           v
   Prometheus / Elasticsearch / Kubernetes (read-only)
           |
           v
      Sanitized Tool Result -> next LLM turn
           |
           v
      Final Answer / Run terminal state
```

## 6. Prometheus 指标映射

默认使用以下 Micrometer 常见指标名：

- `http_server_requests_seconds_count`
- `http_server_requests_seconds_bucket`
- `jvm_memory_used_bytes`

服务标签默认是 `application`。若你的 Prometheus 使用 `service`、`job` 或自定义标签，请通过 `PROMETHEUS_SERVICE_LABEL` 修改，并在 `PrometheusMetricsTool` 中按真实指标名调整查询模板。

工具并不开放任意 PromQL。它只会执行代码内的固定查询模板，并对 serviceName 和 label 配置做格式校验。

## 7. Elasticsearch 日志字段

默认按如下字段查询：

- `service.name`
- `@timestamp`
- `message`

如实际索引字段不同，请修改 `ELASTICSEARCH_SERVICE_FIELD`、`ELASTICSEARCH_TIMESTAMP_FIELD`、`ELASTICSEARCH_MESSAGE_FIELD`。日志结果限制为最多 20 条，并对字段名中包含 password/token/secret/authorization/api_key 的值做基本脱敏。生产环境仍应在索引层和数据访问层实施更严格的字段级权限与脱敏。

## 8. Kubernetes RBAC

建议创建只读 ServiceAccount，至少授予目标 namespace 下 pods 和 events 的 `get/list` 权限。示例（按集群安全规范调整）：

```yaml
apiVersion: v1
kind: ServiceAccount
metadata:
  name: ai-ops-reader
  namespace: ops
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: ai-ops-reader
  namespace: default
rules:
  - apiGroups: [""]
    resources: ["pods", "events"]
    verbs: ["get", "list"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: ai-ops-reader
  namespace: default
subjects:
  - kind: ServiceAccount
    name: ai-ops-reader
    namespace: ops
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: ai-ops-reader
```

当前代码还会同时校验：`ops.kubernetes.allowed-namespaces` 和工具执行上下文中的 `allowedNamespaces`。服务指标和日志工具也会校验调用者的 `allowedServices`；如果配置了 Prometheus / Elasticsearch 的租户与环境字段，还会在数据源查询端附加租户过滤。生产环境应配置这些数据源字段或使用等价的数据源访问隔离，不能只依赖 Agent Prompt。Kubernetes API 的 RBAC 是最后一道服务端权限边界。

## 9. 本地上下文与生产安全

`LocalOpsCallerContextProvider` 仅用于本地开发，默认给 demo 用户一组只读权限，以及 `gateway,auth-service,video-list` 的服务范围。生产部署时：

1. 激活 `production` profile。
2. 实现新的 `OpsCallerContextProvider`，从 Spring Security `SecurityContext` / JWT claims 中解析真实 tenant、user、environment、permissions、namespace scope。
3. 为 `production` profile 注册该 Provider Bean；不要直接信任客户端 Header 或请求体中的 tenantId / permissions。
4. 对 Elasticsearch 账号和 Kubernetes ServiceAccount 实施最小权限。

当前 Iteration 1 已增加 MySQL 任务持久化和任务详情查询 API：`agent_run` 保存任务状态与最终结果，`agent_step` 保存可观测的 LLM/Tool 阶段，`agent_message` 保存用户问题和最终回答，`agent_event` 保存生命周期事件。状态更新与对应事件在同一数据库事务内提交，外部 LLM/工具调用不放在数据库事务中。

Iteration 2 已将 Tool Calling 迁移为 Java 控制循环：Spring AI ChatClient 每轮只请求模型，逐请求禁用 ToolCallingAdvisor 自动执行；AgentExecutionEngine 负责校验、预算、ToolExecutor 调用和下一轮消息。MySQL V2 migration 增加 Tool Call ID、Assistant Tool Calls、Tool Result、模型元信息和 Token Usage 字段。Iteration 3 已增加协作式取消、Deadline、手动/有界自动 Retry、请求幂等、分页查询和保守启动恢复。Iteration 4 在独立分支实现了异步 Outbox + RabbitMQ + Worker + Redis Lease + MySQL fencing token + 租约恢复；需配置 Redis/RabbitMQ 并显式开启分布式模式。

## 10. Iteration 3 生命周期 API

```bash
# Run 列表（tenant/user 从服务端身份上下文获取）
curl 'http://localhost:8080/api/ops/agent/runs?page=0&size=20&status=RUNNING'

# 请求取消
curl -X POST http://localhost:8080/api/ops/agent/<taskId>/cancel

# 手动创建新的 Retry Attempt（建议每次 Retry 使用新的幂等键）
curl -X POST http://localhost:8080/api/ops/agent/<taskId>/retry \
  -H 'Idempotency-Key: retry-gateway-2026-12-18-001'
```

Run 列表只返回当前调用者的任务，size 最大 100。Cancel 是协作式取消，不保证立即终止已发出的外部 HTTP 请求。自动 Retry 仅针对明确分类的瞬时模型网关异常，默认最多两次，退避由本地有界调度器触发，但 HTTP 请求仍同步等待结果；它不是可跨进程恢复的后台 Worker。

## 11. Iteration 4：分布式异步执行

Iteration 4 新增异步入口，原同步入口保留兼容：

```bash
curl -X POST http://localhost:8080/api/ops/agent/diagnose/async \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: diagnose-gateway-async-001' \
  -d '{"serviceName":"gateway","question":"分析最近半小时错误率和延迟","lookbackMinutes":30}'
```

返回 HTTP 202 和 `taskId`，之后通过 `GET /api/ops/agent/{taskId}` 轮询任务状态。

启用分布式模式前，准备 MySQL 8.0+、RabbitMQ 和 Redis，并设置：

```bash
export AGENT_DISTRIBUTED_ENABLED=true
export RABBITMQ_HOST=localhost
export RABBITMQ_PORT=5672
export RABBITMQ_USERNAME=aiops
export RABBITMQ_PASSWORD='替换为安全密码'
export REDIS_HOST=localhost
export REDIS_PORT=6379
```

默认 `AGENT_DISTRIBUTED_ENABLED=false`，不影响现有同步模式。启用后 Flyway 执行 V5，应用启动 Outbox Publisher、RabbitMQ Worker 和租约恢复调度器。详细状态机、消息语义和限制见 [Iteration 4 设计与实现](docs/architecture/iterations/ITERATION-4-DISTRIBUTED-WORKERS.md)。

本轮已实现 Outbox 原子入队、RabbitMQ Publisher Confirm、重复投递幂等领取、Redis Lease、MySQL fencing token、租约续期和过期恢复。Iteration 5 已补充真实 MySQL/RabbitMQ/Redis Testcontainers 验证、DLQ、Worker Drain、队列背压、租户配额、公平发布、持久化异步 Retry 和基础指标。

## 12. Iteration 5：分布式可靠性与生产化治理

Iteration 5 在独立分支实现 Outbox Dead Letter、RabbitMQ quorum queue/DLQ、持久化异步 Retry、Worker Graceful Drain、全局/租户队列背压、租户运行槽、公平 Outbox 批次、配额 Reconciler 和 Micrometer 指标。新增 MySQL、RabbitMQ、Redis Testcontainers 测试。

本地启动分布式依赖：

~~~bash
docker compose -f local-dev/docker-compose.yml --profile distributed up -d redis rabbitmq
~~~

启用分布式模式前应用 Flyway V6 migration。详见 [Iteration 5 设计与实现](docs/architecture/iterations/ITERATION-5-DISTRIBUTED-RELIABILITY.md)。仍未完成 DLQ 人工 Replay API/RBAC、OpenTelemetry 全链路 Trace 和生产告警规则。

## 13. Iteration 7：生产身份认证、RBAC 与安全审计

Iteration 7 引入 Spring Security OAuth2 Resource Server，生产 JWT 校验 Issuer / Audience / 时间声明；服务端通过租户隔离的 IAM 表解析角色、权限和 Service / Namespace / Environment scope。新增 IAM 管理 API、敏感路由 PermissionGuard、按租户串行追加的哈希链审计，以及审计完整性验证 API。生产 Profile 强制 `OPS_AUTH_MODE=jwt`；本地模拟身份仅用于 local 模式。详见 [Iteration 7 设计与实现](docs/architecture/iterations/ITERATION-7-IDENTITY-RBAC-AUDIT.md)。

生产启用前必须由 DBA 通过受控流程引导首个 IAM Super Admin，并为应用账号撤销审计表 UPDATE / DELETE 权限；真实写工具保持关闭。

## 14. Iteration 8：企业级 RAG

Iteration 8 增加受租户、环境、服务和文档 ACL 约束的企业知识检索：
- MySQL 保存文档版本、ACL 和 active-version；Elasticsearch 专用 dense_vector 索引保存 Chunk 与 Embedding。
- Markdown / Word（DOC、DOCX）/ PDF 文件接入；Markdown 标题感知、Office/PDF 段落切分、代码块保护、overlap、内容 hash。
- OpenAI-compatible Embedding API；BM25 + kNN + RRF 混合检索。
- KnowledgeSearchTool 由 Java Runtime 校验 OPS_KNOWLEDGE_READ；实时 Metrics / Logs / Kubernetes 仍由原 Tools 获取。
- 返回 citationId 和来源章节，Agent 只能引用实际返回的知识引用。

配置：

~~~bash
export OPS_KNOWLEDGE_ENABLED=true
export OPS_KNOWLEDGE_INDEX=aiops-knowledge-v2
export OPS_KNOWLEDGE_LEGACY_INDEX=aiops-knowledge-v1
export EMBEDDING_PROVIDER=bailian
export EMBEDDING_BASE_URL="https://YOUR_WORKSPACE_ID.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1"
export EMBEDDING_API_KEY="百炼新加坡地域 API Key"
export EMBEDDING_MODEL=text-embedding-v4
export EMBEDDING_DIMENSIONS=1024
export EMBEDDING_BATCH_SIZE=10
export EMBEDDING_TIMEOUT_SECONDS=60
export EMBEDDING_MAX_RETRIES=3
~~~

生产 JWT 模式必须在 Iteration 7 IAM 中为知识管理员授予 OPS_KNOWLEDGE_ADMIN，为检索用户授予 OPS_KNOWLEDGE_READ。不要在生产环境通过本地模拟身份配置授权。

知识文档 API：

~~~http
POST   /api/ops/knowledge/documents
POST   /api/ops/knowledge/documents/upload
GET    /api/ops/knowledge/documents
DELETE /api/ops/knowledge/documents/{documentId}
POST   /api/ops/knowledge/search
~~~

文本摄取请求包含 externalKey、title、sourceUri、serviceName、environment、knowledgeType、content，以及可选 requiredPermissions / allowedUserIds。tenantId、userId 和授权信息始终来自服务端身份上下文。

文件上传接口使用 multipart/form-data，支持 Markdown（.md/.markdown）、Word（.doc/.docx）和 PDF。externalKey 为可选参数：传入时用于更新同一外部文档的版本；未传或传空值时服务端自动生成 upload-{UUID}，响应中返回实际 externalKey。

Swagger UI 提供浏览器本地文件选择控件，启动后访问 http://localhost:8080/swagger-ui.html，展开 POST /api/ops/knowledge/documents/upload，点击 file 的 Choose File 选择本机文件，再填写 knowledgeType 等字段并执行。JWT 模式下文档页面匿名可访问，但业务接口仍要求 JWT 和 OPS_KNOWLEDGE_ADMIN；点击 Swagger UI 的 Authorize 输入 Bearer Token。

~~~bash
curl -X POST http://localhost:8080/api/ops/knowledge/documents/upload \
  -H "Authorization: Bearer <JWT_TOKEN>" \
  -F "file=@./gateway-runbook.pdf" \
  -F "title=Gateway 故障排查手册" \
  -F "serviceName=gateway" \
  -F "environment=dev" \
  -F "knowledgeType=RUNBOOK" \
  -F "requiredPermissions=OPS_LOGS_READ"
~~~

上传接口要求调用者具有 OPS_KNOWLEDGE_ADMIN。文件正文由服务端解析后交给现有 KnowledgeChunker 和统一摄取链路，sourceUri 使用 upload:// 文件名标识；不会信任客户端传入的 tenantId/userId。

上传保护配置：
- 默认单文件上限 20 MB，请求体上限 22 MB，Multipart 临时文件内存阈值 1 MB。
- 默认解析后文本上限 200,000 字符，避免超大文档造成 Chunk / Embedding 内存和费用失控。
- 通过 OPS_KNOWLEDGE_MAX_UPLOAD_SIZE、OPS_KNOWLEDGE_MAX_REQUEST_SIZE、OPS_KNOWLEDGE_UPLOAD_MEMORY_THRESHOLD、OPS_KNOWLEDGE_MAX_UPLOAD_BYTES 和 OPS_KNOWLEDGE_MAX_DOCUMENT_CHARS 调整限制。
- PDF / Word 使用 Apache Tika 提取文本；Markdown 使用 UTF-8 流式读取；Embedding 使用百炼 text-embedding-v4，1024 维，每批最多 10 条；API Key 只从环境变量读取。旧索引保留，新索引 v2 不会自动导入旧 Chunk。请按 Iteration 8 架构文档执行 re-embedding/backfill 后再正式切换。

注意：当前文件上传请求在 HTTP 请求内完成解析、Chunk、Embedding 和 ES 索引，适合受控大小的文档接入；Embedding 网关较慢或大批量并发上传时仍可能拉长请求耗时。生产高吞吐场景建议下一步将文件落对象存储并通过持久化摄取任务 + RabbitMQ Worker 异步处理，提供 taskId / 状态查询 / 失败重试，而不是单纯扩大 HTTP 超时。详细说明见 [Iteration 8](docs/architecture/iterations/ITERATION-8-ENTERPRISE-RAG.md) 和 [RAG 设计](docs/architecture/RAG-DESIGN.md)。

## 15. Iteration 9：可观测性与运营（规划中）

- OpenTelemetry Trace 关联 Run、LLM、Tool 和外部 HTTP。
- Micrometer 指标：成功率、失败率、时延、Token、成本、工具调用数。
- Prompt/模型/工具版本追踪、离线评估、人工反馈、SLO 和成本预算。

## 13. 重要说明

本代码仍是生产化建设中的工程基线，不应直接视为自动运维生产就绪。Iteration 6 已实现审批核心工作流；Iteration 7 增加 JWT Resource Server、数据库 RBAC、资源 Scope 和哈希链审计，但仍需真实 IdP 联调、首个管理员受控引导、WORM/SIEM 归档、生产部署审查和故障演练。真实生产写工具仍未注册，写操作开关默认关闭；不支持 Step 级断点续跑。
