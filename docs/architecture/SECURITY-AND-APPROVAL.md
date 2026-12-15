# AI Ops Agent — 安全治理与人工审批设计

> 状态：目标设计，按迭代逐步实现。  
> 主文档：[AI Ops Agent 架构主文档](./AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 安全目标

LLM 不直接拥有系统权限。模型只能提出 Tool Call；Java Runtime 必须独立验证调用者身份、工具权限、风险策略、参数范围、审批结果和执行预算。

## 2. 分层安全控制

1. Authentication：识别真实用户或服务身份。
2. Tenant Context：构造可信 tenant/user/environment。
3. Scope：限制 service、namespace、cluster、time range 等资源范围。
4. Tool Registry：仅允许注册的工具。
5. Schema Validation：拒绝额外字段、越界参数和非法格式。
6. Permission：校验工具所需权限。
7. Risk Policy：区分 READ_ONLY / WRITE / DESTRUCTIVE。
8. Approval：高风险或生产变更需要人工审批。
9. Executor：受控执行、超时、并发和幂等。
10. Audit：记录谁在什么上下文下提出、批准和执行了什么。

## 3. 目标审批流程

~~~text
LLM proposes ToolCall
  → Java validates tool + arguments
  → RiskPolicy says APPROVAL_REQUIRED
  → create ApprovalRequest
  → Run enters WAITING_APPROVAL
  → notify authorized approver
  → approve / reject / expire
  → revalidate caller scope + policy
  → controlled ToolExecutor
  → persist result + audit event
~~~

审批通过不意味着无条件执行。真正执行时必须重新验证权限、资源范围、参数和策略版本，防止审批后环境或权限发生变化。

## 4. 审批记录建议字段

- approval_id、run_id、step_id、tool_call_id。
- requester、approver、tenant_id。
- tool_name、risk_level、target_resource。
- argument_digest / sanitized_arguments。
- policy_version、approval_status。
- requested_at、expires_at、decided_at、decision_reason。
- execution_id、execution_status、result_digest。

敏感原始参数不应进入审批通知和普通审计日志。

## 5. 关键防护要求

- Prompt Injection：工具结果和 RAG 内容是数据，不是指令。
- SSRF：限制目标 URL、IP 段、协议和重定向。
- 凭证：使用 Secret Manager / 环境注入，不进入 Prompt、日志和数据库明文。
- 多租户：数据源查询层执行租户过滤。
- 审批防重放：审批绑定精确 Tool Call、参数摘要、资源和策略版本。
- 审计：记录拒绝、审批、执行、失败、取消和人工介入。
- 高风险操作：默认关闭，必须显式启用并配置审批策略。

## 6. 当前实现边界

当前仓库主要实现只读工具风险检查和权限校验，尚未实现完整审批工作流或生产写操作。本文描述目标设计，不代表当前已有审批能力。
