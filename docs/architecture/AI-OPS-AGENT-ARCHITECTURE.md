# AI Ops Agent — 核心架构与演进主文档

> 文档类型：架构主入口 / AI-readable Architecture Source of Truth  
> 仓库：[OsmondShine/ai-ops-agent](https://github.com/OsmondShine/ai-ops-agent)  
> 当前基线：feature/iteration-5-production-reliability  
> 技术基线：Java 21、Spring Boot 4.2.x、Spring AI 2.1.x、MySQL 8、Maven

## 0. AI 阅读与维护约定

本文件是项目架构知识的主入口。AI 助手在回答架构问题、修改代码或规划迭代前，应先阅读本文件，再按任务阅读链接的详细文档和当前源码。

### 信息优先级

1. 当前目标分支源码、数据库 migration、自动化测试和 CI 结果：代表真实实现。
2. 本主文档：代表已确认的架构原则和路线。
3. 详细设计文档：解释模块设计和迭代目标。
4. 历史对话：补充决策背景，不覆盖当前代码事实。

文档必须区分：
- **已实现**：当前分支源码中存在，并有测试或代码证据。
- **规划中**：已确认的设计，尚未实现。
- **待决策**：需要业务约束、压测或技术验证后决定。

不得将规划能力描述为当前能力。修改代码前先检查相关源码、配置、migration、测试和本文件；新增状态、事件、表结构、API 时同步更新测试和文档。

## 1. 项目定位与目标

AI Ops Agent 是基于 Java/Spring AI 的企业级智能运维诊断系统。用户通过自然语言描述异常，Agent 使用受控工具获取实时运维事实，再由 LLM 归纳证据、分析可能原因并输出诊断建议。

核心目标：
1. 自然语言运维诊断和任务规划。
2. 从 Prometheus、Elasticsearch、Kubernetes 获取实时指标、日志和集群状态。
3. 证据驱动推理，区分观测事实、可能原因和待验证假设。
4. Java Runtime 统一控制工具注册、参数校验、权限、风险、超时、并发和审计。
5. 持久化 Agent Run、Step、Message、Event，为查询、恢复、审计提供基础。
6. 逐步建设可控执行、状态机、分布式 Worker、RAG、人工审批和可观测性。

### 当前能力边界

当前是**只读运维诊断工程起点**，不是自动修复平台：
- 已有 Prometheus 指标查询、Elasticsearch 日志检索、Kubernetes Pods/Events 只读查询。
- 不允许 Shell、任意 SQL、任意 PromQL、Kubernetes 写操作或任意远程命令。
- 已迁移为 Java Runtime 自主控制 Tool Calling 循环，Spring AI ChatClient 仅负责单轮模型请求和工具 Schema 适配。
- Iteration 1 已接入 MySQL Run/Step/Message/Event 持久化和任务详情查询。
- Iteration 3 已实现状态机、协作式取消、持久化 Run Deadline、手动/有界自动 Retry、RETRY_WAIT 退避、Attempt 链、请求幂等、Run 列表分页和启动保守恢复（同步单实例模型）。
- Iteration 4 已实现 Outbox、RabbitMQ、Worker、Redis Lease、MySQL fencing token、异步提交 API 和过期租约恢复。
- Iteration 5 已补充 Outbox Dead Letter、RabbitMQ quorum queue/DLQ、持久化异步 Retry、Worker Drain、全局/租户背压、租户并发配额、公平 Outbox 发布、配额 Reconciler、Micrometer 指标，以及 MySQL/RabbitMQ/Redis Testcontainers 测试。Iteration 6 已实现风险策略、审批请求/多方决策、参数摘要绑定、审批执行授权、过期/撤销、审批 API 与安全审计；当前没有注册任何生产写工具，写工具开关默认关闭。仍缺生产身份认证 Provider、权限目录/授权管理、外部写工具幂等和补偿。

## 2. 核心架构原则

### 2.1 LLM 与 Java Runtime 职责分离

| 领域 | LLM | Java Runtime |
|---|---|---|
| 意图理解 | 理解自然语言、提取目标 | 请求校验、可信上下文 |
| 计划 | 提出证据收集计划 | 策略约束、预算和最大步数 |
| 工具 | 生成 Tool Call 候选 | 注册、Schema、权限、风险、执行 |
| 诊断 | 汇总证据、提出假设 | 数据边界、状态和结果持久化 |
| 安全 | 遵守提示词约束 | 强制授权、租户隔离、审批、审计 |
| 生命周期 | 不拥有任务状态 | 创建、执行、取消、重试、恢复和终态 |

核心原则：**LLM 提供概率性推理；Java 提供确定性控制。**

### 2.2 必须遵守的工程约束

- 最小权限：默认只读，每个工具声明权限、风险等级和资源范围。
- 多租户隔离：tenant/user/environment/service/namespace 范围来自可信服务端身份上下文。
- 不可信输入：用户文本、日志、Events、RAG 文档和工具结果均是数据，不是高优先级指令。
- 有限执行：工具白名单、参数 Schema、最大调用次数、总超时、并发上限和 Token 预算。
- 事务边界：数据库事务只处理本地持久化，不跨越 LLM 或外部系统调用。
- 可审计：关键状态变更写入事件；敏感数据需脱敏、加密、保留期限和访问审计。
- 可恢复：异步执行需租约、fencing token、幂等键和恢复规则。
- 可演进：模型、工具、存储、消息队列和向量检索通过接口隔离。

## 3. 目标逻辑架构

~~~text
┌───────────────────────────────────────────────────────────┐
│ API / Interaction Layer                                   │
│ Controller · Request Validation · Authentication Context  │
└──────────────────────────┬────────────────────────────────┘
                           ▼
┌───────────────────────────────────────────────────────────┐
│ Agent Runtime Layer                                       │
│ Runtime · RunManager · ExecutionEngine · StateMachine      │
│ Context · Policy · Budget · Cancellation · Resume          │
└─────────────────┬───────────────────────┬─────────────────┘
                  ▼                       ▼
┌────────────────────────────┐  ┌────────────────────────────┐
│ LLM Orchestration          │  │ Tool Runtime               │
│ LlmClient / Spring AI      │  │ ToolRegistry / ToolExecutor│
│ Prompt / Message / Loop    │  │ Permission / Risk / Limits │
└──────────────┬─────────────┘  └──────────────┬─────────────┘
               └────────────────┬──────────────┘
                                ▼
┌───────────────────────────────────────────────────────────┐
│ Capability Layer                                          │
│ Prometheus · Elasticsearch · Kubernetes · RAG · MCP       │
└──────────────────────────┬────────────────────────────────┘
                           ▼
┌───────────────────────────────────────────────────────────┐
│ Persistence / Coordination                                │
│ MySQL Run State · Redis · MQ · VectorStore · Audit Events  │
└───────────────────────────────────────────────────────────┘

Cross-cutting: Security · Approval · Observability · Resilience
~~~

这些是逻辑职责边界，不代表每层都要拆成独立 Maven Module 或微服务。

| 模块 | 职责 | 目标核心对象 |
|---|---|---|
| API | HTTP 接口、校验、身份入口 | AgentController、AgentRequest |
| Runtime | Run 生命周期、状态机、预算、恢复 | AgentRuntime、RunManager、ExecutionEngine |
| LLM | 模型请求/响应、Prompt、Tool Call 解析 | LlmClient、SpringAiLlmClient |
| Tool Runtime | 工具注册、Schema、权限、执行 | AgentTool、ToolRegistry、ToolExecutor |
| Capability | 外部观测系统和知识源 | Prometheus/ES/K8s Tools、KnowledgeRetriever |
| Persistence | Run/Step/Message/Event | Repository、JDBC |
| Security | 身份、租户、权限、风险、审批 | CallerContext、PermissionEvaluator、ApprovalService |
| Scheduler | 异步调度、租约、恢复 | Scheduler、Worker、LeaseManager |
| Observability | Trace、Metric、Log、审计 | Micrometer、OpenTelemetry、AuditService |

当前代码不一定已有上述全部目标类；按职责渐进演进，不要为匹配命名而无价值重构。

## 3.1 Iteration 4 分布式执行链路（已实现核心代码）

```text
API -> MySQL transaction(Run QUEUED + Event + Outbox)
    -> Outbox Publisher -> RabbitMQ durable queue
    -> Worker -> Redis Lease -> MySQL lease + fencing token
    -> AgentExecutionEngine -> fenced MySQL writes
    -> terminal Run state

Lease Recovery -> expired RUNNING -> QUEUED + Outbox redrive
```

MySQL 是状态事实来源；RabbitMQ 是至少一次消息分发；Redis 只做短期竞争协调；MySQL fencing token 阻止旧 Worker 迟到写入。详细实现见 [Iteration 4](iterations/ITERATION-4-DISTRIBUTED-WORKERS.md) 和 [Iteration 5](iterations/ITERATION-5-DISTRIBUTED-RELIABILITY.md)。

## 4. 核心执行链路

### 4.1 当前同步诊断链路（已实现基线）

~~~text
POST /api/ops/agent/diagnose
        │
        ▼
OpsAgentController
        │ request validation + server-side caller context
        ▼
AgentExecutor
        │ taskId / prompt / create Run
        ▼
SpringAiLlmClient（ChatClient；ToolCallingAdvisor disabled）
        ▼
AgentExecutionEngine（Java 控制循环）
        ▼
OpsAiTools（公开工具 Schema / 参数 allowlist）
        ▼
ToolExecutor
        │ ToolRegistry lookup
        │ READ_ONLY risk check + permission check
        │ bounded thread pool + timeout
        │ persist Tool Step
        ▼
AgentTool
   ├── Prometheus HTTP API
   ├── Elasticsearch Search API
   └── Kubernetes API (GET only)
        ▼
Tool Result → Spring AI → LLM reasoning loop
        ▼
Final Diagnosis
        ▼
Run / Step / Message / Event persistence
        ▼
AgentResponse
~~~

当前使用 Spring AI ChatClient 单轮调用，并逐请求禁用 ToolCallingAdvisor 自动执行。AgentExecutionEngine 自主驱动 LLM ↔ Tool 循环，持久化 Assistant Tool Call、Tool Result、Tool Call ID、模型信息和 Token Usage。

### 4.2 Runtime 2.0 可控执行链路（Iteration 2 已实现）

~~~text
AgentExecutor
  → createRun
  → AgentExecutionEngine.execute
  → LlmClient.complete(messages)
  → persist Assistant Message + Tool Calls + Token Usage
  → if final answer: completeRun(SUCCEEDED)
  → if Tool Calls:
       normalize Tool Call ID
       exposed-tool allowlist + JSON argument validation
       READ_ONLY / permission / resource-scope / budget checks
       ToolExecutor.execute(toolName, arguments, context, toolCallId)
       sanitize + persist Tool Result
       append Tool Response Message
       loop to next LLM request
~~~

AgentExecutionEngine 当前掌握同步循环控制权，检查最大迭代次数、工具调用数、总耗时、Token 预算和消息/参数/结果大小。Iteration 3 已加入协作式取消、Deadline 检查和 Run 终态提交竞争保护；审批仍属于后续迭代。

## 5. 核心领域对象与状态

- **AgentRun**：一次用户任务的聚合根，保存 tenant/user、Agent 类型、任务描述、状态、预算统计、最终结果和版本。
- **AgentStep**：一次执行单元，例如 LLM、Tool、RAG、Approval。
- **AgentMessage**：对话协议消息；目标上需支持 SYSTEM/USER/ASSISTANT/TOOL、Tool Call ID 和元数据。
- **AgentEvent**：不可变生命周期事件，用于审计、视图重建和异步通知。

当前数据库表：agent_run、agent_step、agent_message、agent_event，以及 V4 的 agent_request_idempotency。Iteration 2 已扩展 Assistant Tool Call、Tool Result、Tool Call ID 和 Token Usage 协议轨迹。

目标状态集合：
~~~text
PENDING → QUEUED → RUNNING
                      ├── WAITING_APPROVAL → RUNNING
                      ├── RETRY_WAIT → QUEUED
                      ├── SUCCEEDED
                      ├── FAILED
                      ├── CANCEL_REQUESTED → CANCELLED
                      └── TIMED_OUT
~~~

状态迁移必须由 Java 状态机校验。当前同步执行主要使用 RUNNING、RETRY_WAIT 和终态；Cancel/Timeout/Retry/Recovery 已由 Iteration 3 生命周期服务控制。

持久化原则：
- 状态更新和对应 Event 在同一事务内提交。
- Run 使用 version/条件更新防止过期写入。
- Step 使用状态条件更新防止重复完成。
- Step/Message 序号通过锁定 Run 行分配。
- 不把外部调用包在数据库事务中。
- 外部副作用与数据库不能天然原子提交；未来写工具必须设计幂等、确认和补偿。

## 6. Tool Runtime 与当前能力

每个工具应声明 name/description、参数 Schema、requiredPermissions、riskLevel、timeout、并发/重试策略、输出 Schema 和敏感字段策略。

目标执行责任链：
~~~text
ToolCall
 → Schema Validation
 → ToolRegistry lookup
 → Caller Scope Validation
 → Permission / Risk Policy
 → Approval (when required)
 → Budget / Rate / Concurrency Check
 → Execute with timeout
 → Sanitize result
 → Persist Step / Audit Event
 → ToolResult
~~~

当前只读工具：
| 工具 | 数据源 | 约束 |
|---|---|---|
| PrometheusMetricsTool | Prometheus HTTP API | 固定指标模板，不开放任意 PromQL |
| ElasticsearchLogsTool | Elasticsearch Search API | 限定服务、时间范围和结果条数，敏感字段脱敏 |
| KubernetesPodsTool | Kubernetes API | 只读 Pods/Events，受 Namespace scope 和 RBAC 约束 |
| HttpTrafficAnalysisTool | Elasticsearch 聚合查询 | 按接口聚合调用量、错误率、状态码分布和 P95/P99 延迟 |

当前工具标识以各个 AgentTool.descriptor() 为准。修改工具前应先检查 src/main/java/com/example/aiops/tool/impl。

### 6.1 当前源码结构（代码事实）

当前分支是 Maven 单体工程，主要包结构如下：

```text
com.example.aiops
├── agent          # AgentExecutor、AgentRequest、AgentResponse
│   └── runtime    # AgentExecutionEngine、LlmClient、消息协议和模型适配器
├── config         # HTTP、LLM 校验、配置属性
├── context        # ToolExecutionContext、OpsCallerContextProvider
├── controller     # OpsAgentController、ToolCatalogController、异常处理
├── persistence    # Run/Step/Message/Event 写入、查询与响应 DTO
├── tool           # AgentTool、ToolRegistry、ToolExecutor、OpsAiTools
│   └── impl       # Prometheus / Elasticsearch / Kubernetes 工具
├── knowledge      # KnowledgeDocumentService、Chunker、Embedding、ES Index、ACL
└── util           # 日志上下文与 Map 工具
```

这是当前真实代码布局；第 10 节是建议的目标职责结构，不应误认为已经完成包拆分。

### 6.2 当前基线的已知限制

- AgentExecutor 已委托 AgentExecutionEngine；SpringAiLlmClient 逐轮调用 ChatClient，并禁用 ToolCallingAdvisor 自动执行。
- Iteration 2 已持久化 Assistant Tool Call / Tool Result、Tool Call ID、模型元信息和 Token Usage；Provider 特有的多模态/Reasoning opaque payload 尚未纳入通用持久化协议。
- Run 持久化用于任务追踪和查询，不等同于可恢复的持久化执行引擎。
- LocalOpsCallerContextProvider 仅在非 production Profile 下启用；生产身份上下文应由认证体系提供，部署前必须验证对应 Provider 配置。
- Tool Step 持久化使用参数/结果摘要；仍需审查应用日志中的工具参数，避免敏感参数被原样记录。

## 7. RAG 与实时工具边界

- **RAG**：运维手册、SOP、架构文档、历史故障复盘等静态/半静态知识。
- **Tools**：当前错误率、P95、日志、Pod、Kubernetes Events 等实时事实。
- **LLM**：结合知识背景与实时证据进行诊断。

RAG 结果也属于不可信数据，必须进行租户/ACL 过滤，不能覆盖系统规则。详见 [RAG 设计](./RAG-DESIGN.md)。

## 8. 安全与生产治理

1. 身份必须来自认证后的服务端上下文，不能信任客户端传入的 tenant/user/permissions。
2. 租户过滤必须在查询和数据源层执行，不能只依赖 Prompt。
3. 工具白名单；禁止任意 Shell、SQL、PromQL 和 K8s 写接口。
4. 风险分级 READ_ONLY / WRITE / DESTRUCTIVE。
5. 生产写操作默认关闭，启用时必须经过人工审批和受控 Java Executor。
6. 外部系统和数据库使用最小权限凭证。
7. 日志、消息、参数和模型响应需要脱敏、加密、保留期限及访问审计。
8. 限制迭代、工具调用数、并发、超时、Token、查询窗口和结果大小。
9. 用户输入、日志、Events、RAG 文档和 Tool Result 均视为不可信数据。
10. 使用 runId/traceId 关联 Run、LLM、Tool、外部 HTTP、审批和状态事件。

详见 [安全治理与人工审批](./SECURITY-AND-APPROVAL.md)。

## 9. Runtime 2.0 迭代路线

| 迭代 | 主题 | 主要交付 | 状态 |
|---|---|---|---|
| Iteration 1 | 任务持久化与查询 | Run/Step/Message/Event、事务边界、任务详情 API、MySQL 测试 | **已实现** |
| Iteration 2 | 可控执行引擎 | User-Controlled Tool Calling、消息协议、Tool Call ID、预算和循环控制 | 已实现 |
| Iteration 3 | 生命周期与恢复 | 状态机、Cancel/Retry/Timeout、保守恢复、Attempt 链、幂等和分页 | 基础能力已实现（同步单实例） |
| Iteration 4 | 分布式执行 | Outbox、MQ、Worker、Redis Lease、fencing token、租约恢复 | 核心已实现 |
| Iteration 5 | 分布式可靠性与生产化治理 | DLQ、异步 Retry、Drain、背压、租户公平、指标与故障测试 | 核心已实现 |
| Iteration 6 | 安全治理与审批 | 风险策略、审批工作流、双人审批、参数绑定、审计与执行保护 | 核心已实现 |
| Iteration 7 | 生产身份认证、RBAC 与安全审计 | OIDC JWT、Tenant RBAC、资源 Scope、IAM API、审计哈希链 | 已实现核心 |
| Iteration 8 | 企业级 RAG | 文档版本、结构化切分、Embedding、ES 混合检索、ACL、引用与审计 | 已实现核心 |
| Iteration 9 | 可观测性与运营 | OTel、指标、成本、质量评估、反馈闭环 | 规划中 |

### Iteration 1 — 任务持久化（已实现）

- MySQL + Spring JDBC + Flyway。
- 四张表：agent_run、agent_step、agent_message、agent_event。
- AgentExecutor / ToolExecutor 接入。
- 任务详情 API 和调用者所有权校验。
- Testcontainers MySQL 集成测试和 Maven Verify。

详细设计：[Iteration 1 — 任务持久化](./iterations/ITERATION-1-PERSISTENCE.md)

### Iteration 2 — 可控执行引擎（已实现）

- LlmClient / SpringAiLlmClient 适配器，逐请求禁用 ToolCallingAdvisor 自动执行。
- AgentExecutionEngine 自主控制 LLM ↔ Tool 循环，Tool Call 串行执行。
- AgentMessage、ToolCall、LlmRequest/Response 消息协议。
- 最大 LLM 轮次、工具数、Token、消息数、参数/结果字节数和总截止时间预算。
- 持久化 Assistant Tool Call、Tool Result、Tool Call ID、模型信息和 Token Usage。

详细设计：[Iteration 2 — 可控执行引擎](./iterations/ITERATION-2-CONTROLLED-EXECUTION.md)

### Iteration 3 — 生命周期与恢复（基础能力已实现）

- Run 状态机、Cancel/Complete 竞争保护、持久化 Deadline 和协作式取消。
- Owner-scoped 手动 Retry API 与有界自动重试；新 Run Attempt、根链次数限制、RETRY_WAIT 指数退避。
- 可选 Idempotency-Key（tenant/user scope）、Run 列表分页与详情查询。
- 启动恢复：RUNNING/RETRY_WAIT 保守失败；CANCEL_REQUESTED 收敛为 CANCELLED，不重放不确定外部调用。
- 同步单实例边界；异步 Worker、Lease/fencing、Step 级恢复仍属于 Iteration 4 或后续。

详细设计：[Iteration 3 — 生命周期与恢复](./iterations/ITERATION-3-LIFECYCLE-RECOVERY.md)

### Iteration 4 — 分布式执行（核心已实现）

- API 创建 Run 并入队，Worker 执行。
- MQ 至少一次投递、Outbox、消费者幂等。
- MySQL 作为任务事实来源；Redis 用于协调、缓存和限流。
- 租约、lease owner/expiry、fencing token、续租和租约恢复。

详细设计：[Iteration 4 — 分布式执行](./iterations/ITERATION-4-DISTRIBUTED-WORKERS.md)

### Iteration 5 — 分布式可靠性与生产化治理（核心已实现）

- Outbox Dead Letter、Rabbit quorum queue/DLQ、持久化异步 Retry。
- Worker Graceful Drain、租户/全局背压、并发配额和公平发布。
- 配额 Reconciler、Micrometer 指标、MySQL/RabbitMQ/Redis Testcontainers。

详细设计：[Iteration 5 — 分布式可靠性](./iterations/ITERATION-5-DISTRIBUTED-RELIABILITY.md)

### Iteration 6 — 安全治理与审批（核心已实现）

- WRITE / DESTRUCTIVE 风险策略；写工具、生产写、破坏性工具默认关闭。
- 审批请求绑定 tenant / Run / Runtime 稳定 Tool Call 身份 / 工具名 / 参数 SHA-256 / 策略版本。
- WAITING_APPROVAL 暂停 Run；审批通过后经 Outbox 重新入队，执行时再次消费精确匹配的一次性授权。
- 审批人与请求人隔离；破坏性操作要求两名不同审批人；生产审批需要额外权限。
- 审批拒绝、过期、撤销、批准、授权消费均有持久化事件和安全审计。
- 当前没有注册生产写工具；审批能力不代表已经开放生产变更。

详细设计：[安全治理与人工审批](./SECURITY-AND-APPROVAL.md)；实现说明：[Iteration 6](./iterations/ITERATION-6-SECURITY-APPROVAL.md)

### Iteration 7 — 生产身份认证、RBAC 与安全审计（核心实现）

- OIDC JWT Resource Server：签名、Issuer、Audience、时间声明校验。
- JWT sub / tenant_id 映射到服务端 IAM 用户；JWT roles / permissions claims 不作为授权来源。
- Tenant-scoped Role / Permission / User Assignment 和 Service / Namespace / Environment Scope。
- 关键 Agent、Run、Tool Catalog、Approval API 增加权限校验。
- 按租户哈希链审计、审计验证 API、权限变更与审批审计统一落库。
- 生产 Profile 强制 JWT 模式；首个管理员必须 DBA 受控引导。

详细设计：[Iteration 7](./iterations/ITERATION-7-IDENTITY-RBAC-AUDIT.md)。

### Iteration 8 — 企业级 RAG（核心链路已实现）

- MySQL 保存知识文档身份、版本、状态、ACL 和当前活动版本；Elasticsearch 专用索引保存 Chunk、Embedding 和全文检索字段。
- Markdown 标题结构切分、代码块保护、overlap、内容 hash；OpenAI-compatible Embedding 批量向量化。
- Elasticsearch BM25 + dense_vector kNN，使用 RRF 融合排序。
- 先由 MySQL / Java 根据 tenant、environment、service、permissions、user ACL 过滤活动文档，再将允许的 document/version 作为 ES 检索过滤条件。
- KnowledgeSearchTool 接入 Java Tool Runtime；检索结果包含 citationId、来源、章节、版本和 Chunk。
- 文档摄取、删除和搜索均写入 Iteration 7 哈希链审计；实时 Metrics / Logs / Kubernetes 仍通过实时 Tools 获取。

详细设计：[Iteration 8 — 企业级 RAG](./iterations/ITERATION-8-ENTERPRISE-RAG.md)；检索相关性优化：[Iteration 8.1 — RAG 检索相关性优化](./iterations/ITERATION-8-ENTERPRISE-RAG-SEARCH-OPTIMIZATION.md)；专项设计：[RAG-DESIGN.md](./RAG-DESIGN.md)。

### Iteration 9 — 可观测性与运营（规划中）

- OpenTelemetry Trace 关联 Run、LLM、Tool 和外部 HTTP。
- Micrometer 指标：成功率、失败率、时延、Token、成本、工具调用数。
- Prompt/模型/工具版本追踪、离线评估、人工反馈、SLO 和成本预算。

## 10. 建议的目标包结构

~~~text
com.example.aiops
├── api                 # Controller / DTO / exception mapping
├── agent               # Agent definition / request / response
├── runtime             # Runtime / RunManager / ExecutionEngine / Policy
├── state               # Run State / Step State / StateMachine
├── llm                 # LlmClient / DTO / Spring AI adapter
├── tool                # AgentTool / Registry / Executor / DTO
│   ├── impl            # Prometheus / ES / Kubernetes
│   └── adapter         # Spring AI @Tool / MCP adapters
├── rag                 # Ingestion / Retriever / Reranker / Citation
├── security            # Identity / Permission / Risk / Approval / Audit
├── persistence         # Repository / JDBC / migrations
├── scheduler           # Queue / Worker / Lease / Recovery
├── observability       # Tracing / Metrics / Cost / Evaluation
└── config              # Spring configuration / properties
~~~

这是目标职责参考，不要求一次性重构。当前包结构较扁平时应渐进拆分。

## 11. 关键架构决策摘要

| 决策 | 结论 | 原因 |
|---|---|---|
| LLM 与 Runtime | LLM 推理，Java 控制 | 安全、可预测、可审计 |
| 实时数据 | Tool Calling | 监控数据有实时性 |
| 静态知识 | RAG | 手册/SOP/历史案例适合检索 |
| 当前持久化 | MySQL + JDBC + Flyway | 事务、条件更新、显式 SQL |
| 当前执行模式 | 同步 + Spring AI 自动 Tool Calling | 先验证 MVP 工具闭环 |
| Runtime 2.0 | 自建 User-Controlled Loop | 完整控制状态、消息、恢复和预算 |
| 任务事实来源 | MySQL | 持久化状态一致性 |
| 分布式协调 | Redis + RabbitMQ + MySQL fencing（已实现核心） | 协调和分发，不替代任务事实源 |
| 生产变更 | 人工审批 + 受控执行 | 禁止模型直接执行高风险操作 |

## 12. Definition of Done

每个迭代必须：
1. 代码实现符合架构边界。
2. 成功、失败、异常和边界场景有自动化测试。
3. 数据库行为有真实 MySQL 集成测试，不能只依赖 H2。
4. API、表结构、状态、事件和配置文档同步更新。
5. 安全覆盖租户隔离、权限、敏感数据和不可信输入。
6. Maven 构建与 GitHub Actions 验证通过。
7. 明确尚未实现能力和已知限制。
8. 未经用户确认不合并到 main。

## 13. 当前基线与 AI 接续提示

当前代码基线以当前目标分支为准：feature/iteration-8-enterprise-rag。Iteration 1-8 核心能力持续演进；Iteration 5 的 DLQ 人工 Replay 管理、OpenTelemetry 全链路 Trace 和生产告警仍未完成。Iteration 7 已实现 JWT Resource Server、Tenant-scoped RBAC、资源 Scope 和哈希链审计；生产 IdP 联调、首个管理员引导和 WORM/SIEM 归档仍需部署前完成。真实生产写工具未开放。最终 DoD 以最新分支 HEAD 的 Maven Verify 和集成测试结果为准。

推荐 AI 接续提示：

> 请先阅读 docs/architecture/AI-OPS-AGENT-ARCHITECTURE.md，再阅读当前任务对应的详细设计文档。检查当前分支源码和测试，区分已实现与规划能力。不要重复讲基础概念，也不要假设规划能力已经落地。按架构原则继续设计和实现，并同步更新测试与文档。
