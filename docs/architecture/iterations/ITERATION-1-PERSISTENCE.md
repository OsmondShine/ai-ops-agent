# Iteration 1 — Agent Run 任务持久化与查询

> 状态：当前分支已实现；MySQL 集成测试和 Maven Verify 已通过。  
> 主文档：[AI Ops Agent 架构主文档](../AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 目标与范围

把同步 Agent 诊断执行变成可持久化、可查询的 Run。Iteration 1 不负责异步调度、崩溃恢复、取消、重试和分布式执行。

交付范围：
- MySQL + Spring JDBC + Flyway。
- Run / Step / Message / Event 四张表。
- AgentExecutor 和 ToolExecutor 持久化接入。
- 任务详情 API。
- 事务边界和敏感数据记录策略。
- Testcontainers MySQL 集成测试和 Maven Verify CI。

## 2. 技术选择

Java 21、Spring Boot 4.2.x、Spring AI 2.1.x、Spring JDBC/JdbcTemplate、MySQL 8+、Flyway、Testcontainers MySQL。

选择 JDBC 而非 JPA，是为了显式控制条件更新、行锁和数据库行为。集成测试使用真实 MySQL，避免用 H2 模拟 MySQL JSON 和 InnoDB 锁语义。

## 3. 数据模型

### 3.1 agent_run

一次 Agent 任务的聚合根：
- run_id、tenant_id、user_id、agent_code。
- task_description、request_json、status。
- current_step、next_step_no、next_message_no、max_steps。
- total_tokens、total_tool_calls、cancel_requested、version。
- final_answer、error_code、error_message。
- created_at、started_at、completed_at、updated_at。

### 3.2 agent_step

每个 LLM 阶段或 Tool 执行形成 Step：
- step_id、run_id、step_no、step_type、name、status。
- input_json、output_json。
- error_code、error_message。
- started_at、completed_at、duration_ms。

### 3.3 agent_message

当前版本记录用户问题和最终 Assistant 回答。当前自动 Tool Calling 模式没有完整暴露 Provider 内部消息和 Tool Call ID，因此 Message 表还不是完整对话协议存档。

### 3.4 agent_event

记录 Run/Step 生命周期事件，例如 RUN_CREATED、RUN_STARTED、STEP_STARTED、STEP_SUCCEEDED、STEP_FAILED、RUN_SUCCEEDED、RUN_FAILED。

## 4. 持久化调用链

~~~text
AgentExecutor
  ├── createRun()
  │     ├── INSERT agent_run
  │     ├── append RUN_CREATED / RUN_STARTED
  │     └── append USER message
  ├── startStep(LLM)
  ├── ChatClient / Spring AI automatic Tool Calling
  │     └── OpsAiTools → ToolExecutor
  │             ├── startStep(TOOL)
  │             ├── execute AgentTool
  │             └── completeStep / failStep
  ├── completeStep(LLM)
  └── completeRun() / failRun()
        ├── update agent_run
        ├── append final ASSISTANT message (success)
        └── append lifecycle event
~~~

## 5. 事务与并发设计

- 每个持久化方法独立使用 Spring 事务。
- LLM / HTTP / Kubernetes 调用均在事务外执行。
- Step 序号：锁定 Run 行读取 next_step_no，递增后插入 Step。
- Message 序号：锁定 Run 行读取 next_message_no，递增后插入 Message。
- Step 完成：只允许 status=RUNNING 的记录更新为终态。
- Run 完成/失败：只允许 RUNNING Run 转换为终态。
- 状态更新与 Event 插入在同一事务内，避免状态已变更但事件未写入。

这些设计保证当前数据库事务内的一致性，不等于具备跨进程恢复或分布式 exactly-once 语义。

## 6. 任务详情 API

~~~http
GET /api/ops/agent/{taskId}
~~~

Controller 从服务端 OpsCallerContextProvider 读取 tenantId/userId，不允许客户端通过 query parameter 指定身份。查询约束：

~~~sql
WHERE run_id = ?
  AND tenant_id = ?
  AND user_id = ?
~~~

不存在、跨租户或跨用户任务统一返回 404 TASK_NOT_FOUND，避免泄露任务是否存在。

响应包括 Run、Step、Message、Event 和最终结果。为避免大任务响应无界增长，当前上限：
- Steps：200。
- Messages：200。
- Events：500。

stepsTruncated、messagesTruncated、eventsTruncated 表示是否截断。

## 7. 数据安全

- Tool Step 输入只保存参数名称和参数数量，不保存原始参数值。
- Tool Step 输出只保存结果类型和结果字段数量，不保存原始工具结果。
- Step 错误信息使用安全摘要。
- 用户问题和最终回答保存在 Message 表；生产环境仍需制定加密、脱敏、保留期和访问审计策略。
- 当前本地 CallerContext Provider 仅用于开发；生产必须从认证后的 SecurityContext/JWT 解析身份。

## 8. 测试策略

AgentPersistenceIntegrationTest 使用 Testcontainers MySQL 8.4，直接验证 PersistenceService 和 QueryService，覆盖：
1. 成功任务：Run、Step、Message、Event 的持久化和查询。
2. 失败任务：Step / Run 失败状态、错误码和事件。
3. 跨用户 / 跨租户访问：统一 Not Found。
4. 调用者身份缺失：拒绝查询。

**测试边界：** 当前该集成测试是 JDBC slice 测试，直接调用 QueryService，并非 MockMvc/HTTP 层测试。因此它验证了查询服务的数据访问与所有权过滤，但没有完整验证 Controller 路由、HTTP 状态码和 JSON 序列化。后续应补充 API 层测试。当前也没有 Run 列表/分页 API。

GitHub Actions 执行：

~~~bash
mvn --batch-mode --no-transfer-progress clean verify
~~~

CI 结果以当前分支最新 GitHub Actions 记录为准，不在文档中长期硬编码某次 Run ID。

## 9. 已知限制与后续工作

- 当前请求仍是同步执行。
- 当前使用 Spring AI 自动 Tool Calling，不能完整记录 Provider 原始每轮消息、Tool Call ID 和 Tool Result。
- 没有 Cancel / Retry / Timeout Run 状态机。
- 没有进程重启后的 RUNNING 任务恢复。
- 没有 MQ、Worker、Lease、fencing token。
- 当前没有任务列表、分页、筛选和保留策略。

下一步：[Iteration 2 — 可控执行引擎](./ITERATION-2-CONTROLLED-EXECUTION.md)。
