# Iteration 2 — User-Controlled Tool Calling 执行引擎

> 状态：规划中。前置：Iteration 1 Run/Step/Message/Event 持久化。  
> 主文档：[AI Ops Agent 架构主文档](../AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 目标

把当前 Spring AI 自动管理的 Tool Calling 循环迁移为 Runtime 自己掌握控制权的循环。Spring AI 继续负责模型交互和 Tool Schema/Callback 适配，但 Run 生命周期、消息状态、工具执行和预算由 Java Runtime 管理。

核心价值：
- 每轮 LLM Request/Response 可观察、可持久化。
- 完整记录 Tool Call ID、工具名、参数摘要和 Tool Result。
- 每轮模型调用前后检查状态、预算、取消和策略。
- 为 Iteration 3 恢复执行、Iteration 4 Worker 做准备。

## 2. 目标核心组件

| 组件 | 职责 |
|---|---|
| AgentRuntime | Runtime 门面，接收请求并启动 Run |
| AgentExecutionEngine | 控制 LLM ↔ Tool 循环 |
| LlmClient | 屏蔽模型供应商和 Spring AI 细节 |
| SpringAiLlmClient | 使用 Spring AI ChatClient/ChatModel 实现 LlmClient |
| AgentExecutionContext | 本次 Run 的身份、状态、预算和取消信息 |
| AgentState | 当前对话消息、步骤、Tool Call 和结果 |
| ToolRegistry | 根据 Tool Name 获取 Definition/Executor |
| ToolExecutor | 权限、风险、超时、并发、执行和审计 |
| AgentRunPersistenceService | 持久化每轮消息和 Step |

目标 DTO：LlmRequest、LlmResponse、AgentMessage、ToolCall、ToolResult、AgentExecutionPolicy。

## 3. 主执行循环

~~~text
load Run + AgentState
  ↓
check Run status / deadline / budget
  ↓
LlmClient.call(messages, toolDefinitions)
  ↓
persist assistant message + usage
  ↓
if final answer:
    persist final answer; transition SUCCEEDED; exit
else if tool calls:
    for each ToolCall:
        validate schema
        check permission / scope / risk / budget
        execute ToolExecutor
        persist Tool Step + ToolResult
        append tool result message (correlate toolCallId)
    loop
~~~

必须支持一次 Assistant Response 包含多个 Tool Call。是否并行执行需按工具声明的并发安全性决定；消息顺序和 Tool Call ID 关联必须保持确定性。

## 4. 关键设计

### 4.1 Spring AI 不是 Runtime

Spring AI 是模型接入、消息类型、Tool Schema/Callback 集成层，不负责完整企业级任务状态机、租约、恢复和审批工作流。

### 4.2 Tool Call 是不可信输入

每次执行前必须：
1. 解析并验证 JSON 参数。
2. 校验 Tool Name 是否注册。
3. 校验 Schema、参数范围和租户 Scope。
4. 进行权限、风险和审批判断。
5. 检查剩余工具调用次数、时间和 Token 预算。
6. 由 ToolExecutor 执行，不能直接反射调用任意 Bean 或方法。

### 4.3 Message 持久化协议

Message 至少应表达：
- role：SYSTEM / USER / ASSISTANT / TOOL。
- content：文本或结构化内容。
- toolCalls：Assistant 发起的工具调用列表。
- toolCallId：Tool 结果对应的调用 ID。
- toolName。
- provider/model、finishReason、token usage、时间戳和必要 metadata。

敏感参数和原始 Tool Result 应脱敏、加密或摘要存储，不要无差别落库。

### 4.4 预算与防失控

Execution Policy 限制：
- 最大 LLM iteration。
- 最大 Tool Call 数。
- Run deadline / 总执行时长。
- 单次 LLM / Tool timeout。
- Token / 成本预算。
- 最大消息数、上下文长度和 Tool Result 字节数。
- 重复 Tool Call 检测和模型无进展检测。

## 5. 异常处理

| 异常 | 处理原则 |
|---|---|
| LLM 超时/限流 | 按 Provider 错误分类，有限重试 |
| Tool 参数非法 | 不执行，生成受控错误结果或终止 |
| 未注册 Tool | 拒绝执行并记录安全事件 |
| Tool 权限不足 | 拒绝执行，不能通过模型重试绕过 |
| 部分 Tool 失败 | 保留成功证据，明确失败和缺失数据 |
| LLM 返回空响应 | 有界重试或失败，防止空转 |
| 超预算 | 终止或按策略生成部分结论 |

## 6. 交付与验收

- 自动 Tool Calling 与 User-Controlled Loop 有明确迁移策略。
- 每轮 Assistant Message、Tool Call、Tool Result 可追踪。
- 多 Tool Call、未知工具、非法参数、超时、部分失败均有测试。
- Runtime 限制最大循环、工具数、时间和 Token。
- 不破坏 Iteration 1 持久化与租户隔离。
- CI 通过，README 和架构文档同步更新。

完成后进入 [Iteration 3 — 生命周期与恢复](./ITERATION-3-LIFECYCLE-RECOVERY.md)。
