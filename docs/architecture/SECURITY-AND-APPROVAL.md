# AI Ops Agent — 安全治理与人工审批

> 状态：Iteration 6 核心审批工作流已实现；真实生产写工具仍未开放。  
> 主文档：[AI Ops Agent 架构主文档](./AI-OPS-AGENT-ARCHITECTURE.md)。

## 1. 安全边界

LLM 只生成 Tool Call 候选。Java Runtime 对身份、租户、权限、风险、审批、参数摘要和执行许可做确定性检查。模型提示词不是安全控制；模型不能批准自己的操作。

当前注册工具仍然全部只读。未来新增 WRITE / DESTRUCTIVE 工具时，必须显式声明 riskLevel 和 requiredPermissions；不得把工具直接加入 Registry 就视为允许执行。

## 2. 风险策略

| 风险 | 行为 | 审批 |
|---|---|---|
| READ_ONLY | 走现有只读执行链 | 不需要 |
| WRITE | 写工具开关开启后才能申请审批 | 1 名不同于请求人的审批人 |
| DESTRUCTIVE | 破坏性工具开关开启后才能申请审批 | 2 名不同审批人 |
| 任意风险 + prod | 生产写开关开启后才能申请审批 | 额外要求 OPS_APPROVAL_PROD_APPROVE |

所有开关默认 false：
- AGENT_WRITE_TOOLS_ENABLED
- AGENT_PRODUCTION_WRITE_ENABLED
- AGENT_DESTRUCTIVE_TOOLS_ENABLED

人工审批依赖分布式执行，因此 ops.agent.distributed.enabled 也必须开启；ApprovalService 还要求当前线程持有与 Run 匹配的 WorkerLeaseContext，并在状态变更/授权消费时校验 lease_owner、fencing_token 和 lease_until。同步 AgentExecutor 路径没有 Worker Lease，写工具一律拒绝。

## 3. 精确审批绑定

每条审批绑定：
- tenant_id、run_id、requester_user_id
- runtime_tool_call_id、tool_name、risk_level
- environment、target_resource
- argument_digest（SHA-256）
- policy_version
- required_approvals、expires_at

审批摘要不保存原始敏感参数。审批展示使用 sanitized_arguments，对 password / secret / token / authorization / apiKey / privateKey 等字段脱敏；参数摘要用于精确比对。

审批通过不等于立即执行。Run 重新入队后，Agent Runtime 必须再次收到同一 Runtime 稳定 Tool Call 身份、工具名和参数；ApprovalService 才能将 APPROVED 原子消费为 CONSUMED 并签发仅在进程内使用的 ApprovalGrant。参数、Runtime Tool Call 身份、工具名或策略版本变化均不能复用原审批。

如果模型重试后未生成相同 Tool Call，Runtime 会阻止执行并要求新的审批，不会放宽绑定规则。

## 4. 生命周期

~~~text
RUNNING
  -> request WRITE / DESTRUCTIVE Tool Call
  -> persist ApprovalRequest + APPROVAL_REQUESTED audit/event
  -> WAITING_APPROVAL; Worker releases lease and tenant slot
  -> approver decision(s)
       ├── REJECTED -> Run FAILED
       ├── EXPIRED  -> Run FAILED
       ├── all approvals received -> Run QUEUED + Outbox PENDING
       └── requester cancellation -> CANCELLED + approval REVOKED
  -> Worker re-executes the Run
  -> exact approval binding matched and consumed once
  -> ToolExecutor requires ApprovalGrant for non-READ_ONLY tools
~~~

Worker 在 WAITING_APPROVAL 时 ACK 当前消息并释放 Lease；审批完成后通过原 Outbox 记录重新发布。审批过期调度仅在分布式调度启用时运行。

## 5. 审批权限

调用者身份和权限必须来自服务端可信的 OpsCallerContextProvider：
- OPS_APPROVAL_REVIEW：查看租户内审批列表。
- OPS_APPROVAL_APPROVE：批准 WRITE。
- OPS_APPROVAL_REJECT：拒绝审批。
- OPS_APPROVAL_PROD_APPROVE：批准生产环境操作。
- OPS_APPROVAL_DESTRUCTIVE_APPROVE：批准破坏性操作。

请求人不得批准或拒绝自己的请求。DESTRUCTIVE 要求两个不同的 approver_user_id。审批决策按 tenant 隔离，重复投票不增加计数。

当前仓库支持两种身份模式：local 模式使用 LocalOpsCallerContextProvider，仅限开发；jwt 模式由 Spring Security OAuth2 Resource Server 验证 OIDC JWT，再由 RbacService 从租户 IAM 数据库解析权限和资源范围。production / prod Profile 强制 OPS_AUTH_MODE=jwt。JWT roles / permissions claims、HTTP 请求体和模型输出均不作为授权来源。

## 6. API

- GET /api/ops/agent/approvals?status=PENDING&limit=50
- POST /api/ops/agent/approvals/{approvalId}/approve
- POST /api/ops/agent/approvals/{approvalId}/reject

列表仅允许有 OPS_APPROVAL_REVIEW 的租户审批人查看租户全量记录；普通请求人只能查看自己发起的记录。决策 API 使用当前服务端调用者上下文，不接受客户端传入 approverId / tenantId。

## 7. 持久化与审计

Migration V7 新增：
- agent_approval_request：审批快照、参数摘要、状态和期限。
- agent_approval_decision：每个审批人唯一决策记录。
- agent_security_audit：追加式安全审计事件。

审批请求、决策、Run 状态和 Outbox 调度在本地 MySQL 事务中提交。创建审批和消费批准记录时，数据库更新必须匹配当前 Worker 的 owner、fencing token 和未过期 Lease。审计详情不包含原始参数和凭证。拒绝、过期、撤销、投票、最终批准、授权消费均写入安全审计与 Run Event。

## 8. 安全与可靠性约束

- ApprovalGrant 仅由 ApprovalService 创建，ToolExecutor 对非只读工具强制要求 grant。
- grant 绑定 Run / Runtime Tool Call ID / toolName；ApprovalService 在签发 grant 前已验证 argument_digest 和 policy_version。
- 审批只消费一次。进程在消费授权后、外部写入前崩溃时，不会自动重放；必须人工核查外部结果后重新发起。这是当前保守的 fail-closed 策略。
- 数据库 fencing token 只保护数据库写入，不能撤销已发出的外部请求。
- 真正写工具上线前必须实现外部幂等键、执行回执、超时后结果核查、补偿/回滚方案和资源级授权。

## 9. Iteration 7 身份与 RBAC 接入

- JWT 必须具有 sub 和 tenant_id；Issuer、Audience、签名和时间声明由 Resource Server 验证。
- 服务端 IAM 解析用户状态、角色、权限、Service / Namespace / Environment scope；没有 Environment scope 时 fail closed。
- Agent Execute、Run Read / Cancel / Retry、Tool Catalog、Approval 和 IAM API 都有权限检查。
- 首个 IAM Super Admin 不能通过公开 API bootstrap，必须由 DBA 受控插入；Privileged permission 的授予需要 OPS_IAM_SUPER_ADMIN。
- 审批事件与 IAM 变更统一写入 SecurityAuditService 哈希链；旧 V7 审计行未被追溯性签名，verify 会报告 legacyUnchainedEvents。

## 10. 尚未实现

- OIDC Authorization Code + PKCE 浏览器登录前端、Logout UI 和 IdP 管理控制台。
- 审批通知渠道、Web UI、审批委托和审批 SLA 报表。
- 更细的策略 DSL、动态策略发布和策略变更审批。
- 真实写工具及其外部幂等、回执和补偿协议。
- 审批授权消费后的异常恢复 / 人工核查 UI。
- OpenTelemetry 全链路 Trace 与告警规则。
