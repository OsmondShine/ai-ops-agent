# 支线：AI 工具、诊断 API 与业务码约定

> 主线入口：[`../AI-OPS-ENV.md`](../AI-OPS-ENV.md)
> 负责：怎么调诊断接口、AI 有哪些工具、每个工具什么时候用、结果怎么读。

---

## 1. HTTP API（ai-ops-agent `:8080`）

| 方法 | 路径 | 作用 |
|---|---|---|
| POST | `/api/ops/agent/diagnose` | 发起一次诊断，同步返回结果（60~95s 正常） |
| GET | `/api/ops/agent/{taskId}` | 查历史诊断任务（按租户/用户隔离，越权返回 404） |
| GET | `/api/ops/tools` | 列出已注册工具（名称、描述、风险级别、权限、超时） |
| GET | `/actuator/health` | 健康检查 |
| GET | `/actuator/prometheus` | 自身指标（供 Prometheus 抓） |

**请求体**（`AgentRequest`）：

```json
{
  "serviceName": "ticket-order",
  "question": "分析最近半小时的错误率，哪个接口最慢",
  "lookbackMinutes": 30
}
```

| 字段 | 约束 | 说明 |
|---|---|---|
| `serviceName` | 必填，须在白名单 `OPS_ALLOWED_SERVICES` 内 | `ticket-order` / `gateway` / `auth-service` / `video-list` |
| `question` | 必填 | 自然语言问题，**一次只问一个问题**（多问题会超时） |
| `lookbackMinutes` | 1~120 | 回溯时间窗口 |

**调用示例**：

```bash
curl -s -m 150 -X POST http://127.0.0.1:8080/api/ops/agent/diagnose \
  -H 'Content-Type: application/json' \
  -d '{"serviceName":"ticket-order","question":"分析最近30分钟哪些接口错误率高","lookbackMinutes":30}' \
  | python3 -m json.tool
```

**响应**：`answer`（LLM 结论，引用工具数据）+ `toolCalls`（调了哪些工具、参数、是否成功）。

---

## 2. 已注册工具（`OpsAiTools.java` 的 `@Tool`）

| 工具名 | 风险 | 权限 | 用途 | 什么时候用 |
|---|---|---|---|---|
| `query_service_metrics` | READ_ONLY | `OPS_METRICS_READ` | 查一个服务的 QPS/5xx/p95 + JVM heap、GC、线程、Tomcat、Druid 连接池（13 条 PromQL） | 延迟高、GC 压力、线程饥饿、连接池耗尽 |
| `analyze_http_traffic` | READ_ONLY | `OPS_LOGS_READ` | **按 uri 聚合**访问日志：调用次数、错误数、错误率、平均/最大耗时、p50/p95/p99、状态码分布 | 统计类问题（"哪个接口错误率高""有没有 5xx""QPS 多少"）**必须用这个** |
| `search_service_logs` | READ_ONLY | `OPS_LOGS_READ` | 按关键词检索日志，支持 `logType=access\|app\|jvm`；无关键词时异常优先排序 | 找具体报错、OOM、异常堆栈 |
| ~~`get_k8s_pod_status`~~ | — | — | **已注释停用**（`OpsAiTools.java` 第 87 行） | 不要调用，未注册 |

### 2.1 工具使用约定（重要）

- **统计问题不要用 `search_service_logs`**：它最多返回 20 条，数不出比例/分位数，反复调用还会耗尽单轮工具预算（实测上限 4 次）。用 `analyze_http_traffic`，一次调用给出完整画像，结果数字可直接引用。
- **`search_service_logs` 必须传 `logType`**：`access` 看请求/状态码/耗时，`jvm` 看 OOM/崩溃，`app` 看业务异常。不传会三类混在一起，返回结果里会带 `hint` 提醒。
- **不要反复换关键词试探**：工具描述里已写明，无关键词时 ES 端已做异常优先 boost（OOM 得分最高）。
- `analyze_http_traffic` 的返回里有 `note` 字段，写明了业务码约定（见下节）。

### 2.2 `analyze_http_traffic` 返回结构（要点）

```
{
  "windowMinutes": 30,
  "totalCalls": 199,
  "totalErrors": 189,
  "errorRate": "95.0%",
  "note": "...业务码约定...",
  "interfaces": [
    { "uri": "/api/order/condition", "calls": 126, "errors": 116, "errorRate": "92.1%",
      "avgMs": ..., "maxMs": ..., "p50Ms": ..., "p95Ms": 4914, "p99Ms": ...,
      "statusCodes": {"411": 108, "200": 10, "502": 8} }
  ]
}
```

> `errors` 含 4xx（可能是参数问题），`serverErrors` 只统计 5xx（服务端问题）。
> 某接口 4xx 占绝大多数且 p95 很低 → 通常是被参数校验拒绝，不是性能问题。

---

## 3. 业务码约定（必读，AI 最容易误判的点）

order-standalone 的 `GlobalExceptionHandler` 用 `response.setStatus(e.getCode())` 把**业务码直接写进 HTTP 状态码**：

| 状态码 | 本服务含义 | 不要理解成 |
|---|---|---|
| `411` | `OPERATION_FAIL_CODE`：参数校验失败 / 缺少查询条件（如 `/api/order/condition` 要求订单号、手机号、收货人、买家昵称至少传一个） | HTTP `Length Required` |
| `450` | 参数不可用 | — |
| `401` | 记录已存在 | 未授权（本服务未启用认证） |

判断是否真 HTTP 协议错误，要看同时段 app 日志有没有对应异常。
实测案例：`/api/order/condition` 411×108、`contentLength=31`、`duration_ms=13~15` → 极快返回，未进下游，是参数校验拒绝。

---

## 4. LLM 配置与诊断限制

| 配置 | 说明 |
|---|---|
| `LLM_GATEWAY_BASE_URL` | 默认 `https://api-inference.modelscope.cn/v1/`，OpenAI 兼容 |
| `LLM_API_KEY` | **必填**；为空时应用能启动，但诊断必失败（`LlmConfigurationValidator` 只打 WARN `api-key=MISSING`） |
| `LLM_MODEL` | 默认 `deepseek-ai/DeepSeek-V4-Pro-0813` |

赋值方式：`export LLM_API_KEY=...` 写进 `~/.zshrc` 或启动前 export，然后 `./start-all.sh --restart`。
验证：`grep "LLM gateway config" /Volumes/AIOpsData/logs/ai-ops-agent.log | tail -1` → `api-key=present`。

**已知限制**：
1. 模型网关单次调用 20~40s，**一次问多个问题会超时**（HTTP 000 / `OpenAIIoException`）。拆成单问题逐个问。
2. 单问题正常 67~95s 返回，客户端超时给足（示例用 `-m 150`）。
3. Java 不读 `http_proxy`，`start-app.sh` 会把 `HTTPS_PROXY` 转成 `-Dhttps.proxyHost/Port`。
4. 任务持久化在 MySQL `ai_ops_agent`（Flyway 迁移，`src/main/resources/db/migration`）。

---

## 5. 相关文件

| 文件 | 作用 |
|---|---|
| `OpsAiTools.java` | `@Tool` 注册与方法签名（改工具看这里） |
| `tool/impl/PrometheusMetricsTool.java` | 指标查询实现 |
| `tool/impl/ElasticsearchLogsTool.java` | 日志检索实现（keywordOrPlainTerm、boost 排序、logType） |
| `tool/impl/HttpTrafficAnalysisTool.java` | 流量聚合实现 |
| `controller/OpsAgentController.java` | 诊断端点 |
| `controller/ToolCatalogController.java` | `/api/ops/tools` |
| `/Users/xieliang/Documents/ai-ops-agent/src/main/resources/application.yml` | `spring.ai.openai.*`、`ops.*` 配置 |
| `/Users/xieliang/Documents/ai-ops-agent/README.md` | 环境变量全集与调用示例 |
