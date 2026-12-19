# Iteration 7 — 生产身份认证、RBAC 权限中心与安全审计

> 状态：实现基线已提交，需以 GitHub Actions 最终验证为准。生产启用前仍需完成 IdP 对接、首个 IAM 管理员引导和部署安全检查。

## 1. 目标与信任边界

生产请求身份来自 OIDC Provider 签发的 JWT。服务端验证签名、Issuer、Audience、exp/nbf；JWT 的 `sub` 和 `tenant_id` 是身份定位信息。JWT 中的 roles / permissions claims 一律不作为授权依据。

权限由 MySQL RBAC 实时解析：Tenant + User + Role + Permission + Role Assignment。服务、Namespace、Environment 范围由租户内 IAM scope 表管理。模型输出、请求体、URL 参数和任意客户端 Header 均不能声明权限或扩大资源范围。

## 2. OIDC / OAuth2 Resource Server

依赖 Spring Security OAuth2 Resource Server。配置：
- `OPS_AUTH_MODE=jwt`
- `OIDC_ISSUER_URI=https://idp.example.com/`
- `OIDC_AUDIENCES=ai-ops-agent`（多个 audience 逗号分隔）

JWT 必须包含非空 `sub` 和 `tenant_id`。服务端不信任 token 中的权限列表。JWKS 根据 Issuer 元数据发现并缓存。无效签名、Issuer、Audience 或时间声明均拒绝请求。

生产 Profile（`production` 或 `prod`）强制 `OPS_AUTH_MODE=jwt`。本地模拟身份只在 local auth mode 下启用，不应部署在生产环境。

## 3. RBAC 数据模型

- `agent_iam_user`：租户内用户启用状态与最大查询回溯范围。
- `agent_iam_role`：租户隔离的角色定义。
- `agent_iam_permission`：系统权限目录。
- `agent_iam_role_permission`：角色权限集合。
- `agent_iam_user_role`：用户角色分配，可设置过期时间。
- `agent_iam_user_scope`：SERVICE / NAMESPACE / ENVIRONMENT 资源范围。

用户必须存在于租户 IAM 表、状态 active，并具有明确 Environment scope 才能获得有效上下文。缺少范围时 fail closed。角色和用户角色分配都以 tenant_id 做复合键约束，避免跨租户引用。异步 Worker 在实际执行前重新从 IAM 数据库解析用户角色、权限和资源 Scope，不沿用提交时持久化的权限快照；角色撤销、用户禁用或 Scope 收缩会对尚未执行的 Run 生效。Worker 同时校验持久化 execution context 的 tenant/user 与 Run 所有者一致。

高权限 permission（IAM Super Admin、IAM Admin、生产审批、破坏性审批、审计读取、集群删除）不可由普通租户管理员分配；授予或配置 privileged 权限要求 `OPS_IAM_SUPER_ADMIN`。

## 4. API

所有 IAM API 都要求已认证身份和 `OPS_IAM_ADMIN`：
- `GET /api/ops/iam/permissions`
- `GET /api/ops/iam/roles`
- `POST /api/ops/iam/roles`
- `PUT /api/ops/iam/roles/{roleKey}/permissions`
- `GET /api/ops/iam/users/{userId}/roles`
- `POST /api/ops/iam/users/{userId}/roles`
- `DELETE /api/ops/iam/users/{userId}/roles/{roleKey}`
- `PUT /api/ops/iam/users/{userId}/scopes`

角色分配与 scope 变更不允许通过客户端传入 tenant_id / granted_by。租户身份和操作者来自 JWT + 服务端 RBAC。禁止自我角色分配和自我撤销。

权限目录包含 Agent 执行、Run 查询/取消/重试、Tool Catalog、审批、审计、IAM 和各工具能力权限。关键业务 API 增加服务端 PermissionGuard 检查。

## 5. 安全审计

所有通过 JWT 认证的 HTTP 请求写入 `AUTHENTICATED_REQUEST`。RBAC 角色创建、权限替换、角色授予/撤销、资源范围变更、审批生命周期和授权拒绝写入安全审计。

每个 tenant 使用单独的 audit head 行串行化追加：
`event_hash = SHA-256(previous_hash + newline + canonical_payload)`

审计 API：
- `GET /api/ops/security/audit?from=...&to=...&limit=...`
- `GET /api/ops/security/audit/verify`

verify 检查哈希链、head 指针和遗留未链式事件。V7 之前的历史审计行无法被追溯性地补签，因此在遗留事件存在时会报告 valid=false / legacyUnchainedEvents > 0。哈希链能发现普通篡改/删除，但不能替代数据库权限隔离、WORM 存储或外部 SIEM；生产环境必须给应用账号撤销 UPDATE/DELETE 审计表权限，并异步归档到不可变存储。

## 6. 首个管理员引导

不提供公开 bootstrap API。由 DBA 在受控窗口执行一次性 SQL，使用 IdP 中已验证的 tenant_id 和 sub 替换占位值：
1. 插入 agent_iam_user。
2. 创建 tenant scoped IAM role。
3. 为角色授予 OPS_IAM_ADMIN、OPS_IAM_SUPER_ADMIN 及最小必要权限。
4. 插入 agent_iam_user_role。
5. 至少分配一个 ENVIRONMENT scope，以及所需 SERVICE / NAMESPACE scopes。

bootstrap SQL 必须通过受控变更流程执行并留存 DBA 审计记录。示例（替换 tenant / sub / 环境和资源范围）：

```sql
SET @tenant = 'tenant-from-verified-id-token';
SET @subject = 'oidc-subject-from-verified-id-token';
INSERT INTO agent_iam_user(tenant_id,user_id,active,max_lookback_minutes)
VALUES(@tenant,@subject,1,120);

INSERT INTO agent_iam_role(tenant_id,role_key,display_name,description,created_by)
VALUES(@tenant,'TENANT_IAM_SUPER_ADMIN','Tenant IAM Super Admin','Bootstrap administrator','dba-bootstrap');
SET @role_id = LAST_INSERT_ID();

INSERT INTO agent_iam_role_permission(tenant_id,role_id,permission_key,granted_by)
VALUES
(@tenant,@role_id,'OPS_IAM_ADMIN','dba-bootstrap'),
(@tenant,@role_id,'OPS_IAM_SUPER_ADMIN','dba-bootstrap'),
(@tenant,@role_id,'OPS_AUDIT_READ','dba-bootstrap');

INSERT INTO agent_iam_user_role(tenant_id,user_id,role_id,granted_by)
VALUES(@tenant,@subject,@role_id,'dba-bootstrap');

INSERT INTO agent_iam_user_scope(tenant_id,user_id,scope_type,scope_value,granted_by)
VALUES(@tenant,@subject,'ENVIRONMENT','staging','dba-bootstrap');
```

不要在应用初始化脚本或普通部署账号中自动创建超级管理员。后续角色管理走受控 IAM API。

## 7. 本地与生产配置

本地开发：
```bash
export OPS_AUTH_MODE=local
```
本地身份和权限由 `OPS_TENANT_ID`、`OPS_USER_ID`、`OPS_PERMISSIONS` 等配置提供，只用于开发。

生产：
```bash
export SPRING_PROFILES_ACTIVE=production
export OPS_AUTH_MODE=jwt
export OIDC_ISSUER_URI=https://idp.example.com/
export OIDC_AUDIENCES=ai-ops-agent
```
生产必须配置 TLS、可信反向代理、JWT JWKS 出站访问、数据库最小权限账号、密钥管理和审计外部归档。

## 8. 当前边界

- 当前以 JWT Bearer Access Token 接入 OIDC；尚未实现浏览器 Authorization Code + PKCE 登录前端、Logout/Session UI、IdP 管理控制台。
- IAM API 是基础租户级 RBAC，不包含组织树、ABAC 策略 DSL、审批式权限变更、权限模拟器。
- 审计哈希链是防篡改检测机制，不是强不可变存储；需要外部 WORM/SIEM 与 DB 权限治理。
- 不包含 MFA 策略、设备姿态、JIT 临时提权工作流和自动化密钥轮换。
- 真实生产写工具仍然关闭，不能因接入认证就默认开放。
