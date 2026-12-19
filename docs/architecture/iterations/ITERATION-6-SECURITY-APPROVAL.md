# Iteration 6 — 安全治理与人工审批

> 状态：核心代码已实现；生产写工具默认关闭，尚未具备生产上线认证。  
> 基线：feature/iteration-5-production-reliability @ 5b9e43b0c4b9f0cbee6119b9b19197e0c3405ed6。

## 1. 交付目标

建立确定性的安全执行边界：LLM 提议，Java Runtime 授权；WRITE / DESTRUCTIVE 工具不能绕过人工审批；审批结果必须绑定精确 Tool Call 和参数。

## 2. 实现内容

1. ToolRiskPolicy：READ_ONLY / WRITE / DESTRUCTIVE 风险策略；写工具、生产写和破坏性工具开关默认关闭。
2. ApprovalService：创建审批请求、参数 SHA-256 摘要、审批投票、拒绝、过期、撤销、一次性授权消费。
3. ApprovalController：租户隔离的审批列表、批准和拒绝 API。
4. AgentExecutionEngine：非只读 Tool Call 进入审批门禁；ApprovalRequiredException 让 Worker 暂停 Run。
5. ToolExecutor：WRITE / DESTRUCTIVE 必须持有精确 ApprovalGrant。
6. Worker：WAITING_APPROVAL 不按失败重试；释放 Lease 和租户运行槽，等待审批后 Outbox 重投。
7. AgentRunLifecycleService：等待审批的 Run 可立即取消，并撤销未决审批。
8. ApprovalExpiryScheduler：过期审批定时收敛。
9. Migration V7：审批请求、决策记录和安全审计表。
10. MySQL 8 Testcontainers：审批绑定、重新入队、一次性授权消费、双人审批、自审批拒绝和拒绝收敛测试。

## 3. API

~~~http
GET  /api/ops/agent/approvals?status=PENDING&limit=50
POST /api/ops/agent/approvals/{approvalId}/approve
POST /api/ops/agent/approvals/{approvalId}/reject
~~~

决策请求体可包含 reason，最大 512 字符。身份、租户和审批权限全部从服务端 OpsCallerContextProvider 获取。

## 4. 配置

| 环境变量 | 默认值 | 说明 |
|---|---:|---|
| AGENT_WRITE_TOOLS_ENABLED | false | 允许 WRITE 工具进入审批流程 |
| AGENT_PRODUCTION_WRITE_ENABLED | false | 允许生产环境 WRITE 工具进入审批流程 |
| AGENT_DESTRUCTIVE_TOOLS_ENABLED | false | 允许 DESTRUCTIVE 工具进入审批流程 |
| AGENT_APPROVAL_TTL_SECONDS | 1800 | 审批有效期，范围 60-86400 秒 |
| AGENT_APPROVAL_EXPIRY_POLL_MILLIS | 30000 | 过期审批扫描周期 |
| AGENT_SECURITY_POLICY_VERSION | v1 | 审批绑定策略版本 |

写操作审批要求分布式模式开启，且必须由持有当前有效 WorkerLeaseContext 的异步 Worker 执行；同步 AgentExecutor 路径会被拒绝。即使上述开关开启，当前仓库也没有任何已注册生产写工具。

## 5. 测试

AgentApprovalIntegrationTest 使用 MySQL 8 Testcontainers，验证：
- 精确 Tool Call / 参数摘要审批绑定。
- 审批完成后 Run 重新入队，Outbox 回到 PENDING。
- 重新执行时审批被一次性消费并签发 ApprovalGrant。
- DESTRUCTIVE 需要两个不同审批人。
- 请求人不能审批自己的请求。
- 拒绝后 Run 收敛为 FAILED。

完整 Maven Verify / CI 结果以本迭代分支最终 HEAD 为准。

## 6. 安全限制

- 当前审批人权限来自 OpsCallerContextProvider 的权限集合；本地 Provider 只用于开发。生产必须接入可信认证身份。
- 模型重新执行时若工具名或参数变化，不会消费旧审批；Provider 临时 Tool Call ID 会被 Runtime 稳定身份取代，以支持相同操作的安全重试。
- ApprovalGrant 消费后若进程在外部副作用前崩溃，不自动重放，避免不确定写操作重复执行。
- 生产写工具上线前必须完成外部幂等、执行回执、结果核查和补偿设计。
- 审批通知 / Web UI、审批后人工核查界面、OIDC/SSO 和策略管理不属于本迭代完成范围。

## 7. 验收清单

- [x] 写工具默认关闭；生产写和破坏性工具独立开关。
- [x] 审批请求绑定 tenant / Run / Runtime Tool Call ID / tool / 参数摘要 / policy version。
- [x] WAITING_APPROVAL 暂停 Worker 并释放租约。
- [x] 审批通过后 Outbox 重新入队。
- [x] 审批人在租户内隔离；禁止请求人自批。
- [x] DESTRUCTIVE 双人审批。
- [x] 生产审批额外权限。
- [x] 拒绝、过期、撤销、投票、批准、消费审计。
- [x] ToolExecutor 对非只读工具强制 ApprovalGrant。
- [x] MySQL 8 集成测试。
- [ ] 生产认证 Provider / OIDC / SSO。
- [ ] 真实生产写工具及外部幂等 / 回执 / 补偿。
- [ ] 审批通知与管理 UI。
- [ ] 全链路 OTel / 告警。
