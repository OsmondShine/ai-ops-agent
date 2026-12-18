# Iteration 2 — User-Controlled Tool Calling 执行引擎

> 状态：已实现，CI 验证中。  
> 分支：feature/iteration-2-controlled-execution。  
> 主文档：[AI Ops Agent 架构主文档](../AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 目标与边界

Iteration 2 将 Spring AI 自动管理的 Tool Calling 循环迁移为 Java Runtime 自主控制。当前实现仍在同步 HTTP 请求内执行；不包含 Iteration 3 的取消/恢复/重试状态机，也不包含 Iteration 4 的 Worker/MQ。

- LLM 只返回文本或 Tool Call 候选，不直接执行工具。
- Java Runtime 校验 Tool Call、检查预算和策略，调用既有 ToolExecutor。
- 每轮 Assistant Message、Tool Call、Tool Result 和 Token Usage 可追踪。
- Spring AI 负责模型适配和工具 Schema 暴露，不拥有业务执行循环。

## 2. 核心组件

| 组件 | 实现 | 职责 |
|---|---|---|
| AgentExecutor | agent.AgentExecutor | 身份上下文、请求校验、创建 Run |
| AgentExecutionEngine | agent.runtime.AgentExecutionEngine | Java 主循环、预算、Tool Call 校验和执行 |
| LlmClient | agent.runtime.LlmClient | 模型接入抽象 |
| SpringAiLlmClient | agent.runtime.SpringAiLlmClient | Spring AI 单轮调用适配器 |
| AgentMessage / ToolCall | agent.runtime | Runtime 消息协议 |
| OpsAiTools | tool.OpsAiTools | 对模型公开的 Schema 与参数 allowlist |
| ToolRegistry / ToolExecutor | tool | 工具注册、权限风险、超时执行 |
| AgentRunPersistenceService | persistence | 消息、Step、Event、Token 持久化 |

## 3. 执行链路

```text
AgentExecutor -> createRun -> AgentExecutionEngine
  -> LlmClient.complete(messages)
  -> persist Assistant Message + Tool Calls + usage
  -> final answer: complete LLM Step + completeRun
  -> Tool Calls:
       normalize Tool Call ID
       validate exposed tool name / JSON object / argument allowlist & types
       enforce READ_ONLY + permission + resource scope
       enforce tool count / duplicate call / message / token / deadline budgets
       ToolExecutor.execute(toolName, args, context, toolCallId)
       sanitize + truncate Tool Result
       persist correlated TOOL Message
       append Tool Message to next LLM request
  -> next LLM iteration
```

同一轮多个 Tool Call 按模型给出的顺序串行执行；尚未声明工具并发安全属性前不并行。

## 4. Spring AI 接入

- 使用 Spring AI ChatClient 生成模型请求和工具 Schema。
- 每次请求显式调用 `AdvisorParams.toolCallingAdvisorAutoRegister(false)`。
- `spring.ai.chat.client.tool-calling.enabled=false` 全局关闭自动注册，避免意外回退到框架自动循环。
- Assistant Tool Call 映射为 Runtime 的 `ToolCall`；下一轮消息映射为 Spring AI System/User/Assistant/ToolResponse Message。
- 从 `ChatResponseMetadata` 获取 Provider Usage；缺失时按字符数估算，并标记 `tokenUsageEstimated=true`。

参考：[Spring AI ChatClient API](https://docs.spring.io/spring-ai/reference/api/chatclient.html)、[ChatModel Tool Calling](https://docs.spring.io/spring-ai/reference/api/tools/chatmodel-tool-calling.html)。

## 5. 消息协议与数据库

Flyway `V2__persist_tool_call_protocol.sql` 新增：
- `agent_step.tool_call_id`。
- `agent_message.tool_call_id`、`tool_name`、`tool_calls_json`、`metadata_json`。
- `provider`、`model`、`finish_reason`、`prompt_tokens`、`completion_tokens`。

Assistant Tool Call 参数落库前脱敏；Tool Result 在回送模型和落库前进行凭证字段脱敏、常见文本凭证模式替换和字节数截断。任务详情 API 的 Message/Step DTO 增加关联字段，旧字段保留。

角色包括 USER、ASSISTANT、TOOL；System Prompt 在本轮内存中使用，不作为数据库对话正文存储。

## 6. 执行预算

默认配置位于 `ops.agent`：

| 配置 | 默认值 |
|---|---:|
| max-llm-iterations | 8 |
| max-tool-calls | 8 |
| max-execution-seconds | 600 |
| max-llm-call-seconds | 120 |
| max-total-tokens | 32000 |
| max-messages | 64 |
| max-tool-call-arguments-bytes | 16384 |
| max-tool-result-bytes | 32768 |

LLM 使用独立有界线程池（4 线程、队列 16），与 ToolExecutor 隔离。超时会 cancel Future；底层 HTTP 请求是否立即中止取决于 Provider/HTTP 实现。Token Usage 缺失时按字符数粗略估算，不能当作精确计费值。

## 7. 安全控制

1. 仅允许 OpsAiTools 明确暴露的工具名；ToolRegistry 中未公开给模型的工具不会自动获得调用权。
2. Tool Call 参数必须是 JSON Object，限制字节数、字段 allowlist、必需字段和基础类型；AgentTool 继续执行业务参数校验。
3. ToolExecutor 再次执行 READ_ONLY、权限、资源范围、线程池和超时检查。
4. 缺失的 Tool Call ID 使用 Run/Iteration/Index 派生 ID。
5. 检查重复 Tool Call ID 和同一 Run 内重复的工具名/参数指纹。
6. 日志不再输出原始 Tool 参数，只记录字段名和数量。
7. SecurityException 作为策略拒绝终止 Run。

## 8. 测试与验收

- AgentExecutionEngineTest：两轮 LLM、Tool Result 回灌、Tool Call ID 关联。
- 非法 JSON 参数：运行时拒绝，工具不执行。
- 最大 LLM 轮次：阻止无限 Tool Calling。
- AgentPersistenceIntegrationTest：MySQL 8.4 验证 Tool Call/Tool Result/Step/Token 持久化。
- 保留 Iteration 1 租户和用户隔离测试。

CI：`mvn --batch-mode --no-transfer-progress clean verify`。

## 9. 当前限制

- 同步请求内执行，进程崩溃后不会自动恢复；由 Iteration 3/4 建设。
- 当前同一轮多个 Tool Call 串行执行。
- Provider 特有的 Reasoning/多模态 opaque payload 尚未作为通用消息协议持久化。
- 通用脱敏不替代数据源级字段脱敏、租户过滤和访问控制。
- 仍需验证不同 OpenAI-compatible Gateway 对 tool_calls / tool_call_id 的兼容性。

后续进入 [Iteration 3 — 生命周期与恢复](./ITERATION-3-LIFECYCLE-RECOVERY.md)。
