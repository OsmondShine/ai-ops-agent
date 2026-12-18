# order-standalone 可观测性接入说明

进程：`com.togic.ticket.OrderApplication`，端口 28080。
目标：访问日志进 Elasticsearch，关键指标进 Prometheus，供 ai-ops-agent 做联合诊断。

---

## 1. 数据流

```
order-standalone (28080)
  ├─ AccessLogFilter ──> logs/access-json.log ──> Filebeat(宿主机) ──> ES order-access-*
  ├─ logback ──────────> logs/access.log ───────> Filebeat(宿主机) ──> ES order-app-*
  └─ Micrometer ───────> /actuator/prometheus ──> Prometheus ───────> ticket-order job
                                                        │
                                              ai-ops-agent (8080) 统一消费
```

关联键：`traceId`。访问日志写入 MDC 并回写响应头 `X-Trace-Id`，
应用日志 pattern 里带 `%X{traceId}`，两边可 join。

---

## 2. 应用侧改动

| 文件 | 作用 |
|---|---|
| `pom.xml` | 加 `spring-boot-starter-actuator` + `micrometer-registry-prometheus` |
| `config/MetricsConfig.java` | commonTags(`application=ticket-order`)、HTTP 直方图、Druid 8 个 Gauge |
| `filter/AccessLogFilter.java` | 每请求一行 JSON，生成/透传 traceId |
| `resources/logback.xml` | 新增 `ACCESS_JSON` appender，pattern 加 traceId |
| `resources/application.properties` | 暴露 `/actuator/prometheus` |
| `config/TicketDataSourceConfig.java` | 修复 `@Value("{...}")` 缺 `$`，让 Druid stat filter 真正生效 |

启动参数建议 `-Xmx512m`（原 256m 偏小）。

---

## 3. 访问日志字段

```json
{"@timestamp":"2026-12-13T15:20:05.948+08:00","traceId":"60cff028fed947d9",
 "method":"GET","uri":"/api/order/statistics","query":null,"status":400,
 "duration_ms":3,"clientIp":"0:0:0:0:0:0:0:1","userAgent":"curl/8.7.1",
 "referer":null,"contentLength":-1,"thread":"http-nio-28080-exec-5"}
```

`/actuator/*`、`/druid/*`、`/favicon*` 已被 Filter 排除，
否则 Prometheus 每 15s 抓一次会把真实请求淹没。

---

## 4. Filebeat（宿主机进程，不是容器）

**必须跑在宿主机。** Docker Desktop for Mac 的 bind mount 会缓存文件的
size/mtime，容器内永远看到旧状态：实测宿主机 `access-json.log` 已 10 行，
容器内仍只显示 3 行，harvester 因此读不到新日志。

| 项 | 路径 |
|---|---|
| 二进制 | `~/opt/filebeat-7.17.28-darwin-x86_64/filebeat` |
| 配置 | `~/opt/filebeat-order.yml` |
| 数据/registry | `~/opt/filebeat-data` |
| 启停脚本 | `~/opt/filebeat-order.sh start\|stop\|status\|restart` |

版本锁 7.17：8.x 强制写 data stream（`.ds-order-*`），
且 `setup.template.type=index` 在 8.15 已失效，实测报
`no matching index template found for data stream [order]` 直接断连。

`docker-compose.yml` 里的 filebeat 服务已 `stop`，保留配置仅作参考。

---

## 5. Prometheus

`local-dev/prometheus.yml` 新增 job：

```yaml
- job_name: ticket-order
  metrics_path: /actuator/prometheus
  scrape_protocols: [PrometheusText0.0.4]
  static_configs:
    - targets: ['host.docker.internal:28080']
      labels: { environment: dev }
```

**故意不写 `application` 标签。** 应用侧 commonTags 已经打了
`application=ticket-order`，抓取时再打同名标签会让指标里的被改名成
`exported_application`，所有按 application 过滤的 PromQL 全部查空。

reload：`curl -X POST http://localhost:9090/-/reload`

---

## 6. ai-ops-agent 侧改动

| 文件 | 改动 |
|---|---|
| `PrometheusProperties` | 补 heapMax / gcPause / gcPromoted / threads / tomcat / druid 指标名 |
| `PrometheusMetricsTool` | 4 条查询扩到 13 条，覆盖 GC 开销、最大停顿、晋升速率、阻塞线程、Metaspace、Tomcat 忙线程、Druid 连接池 |
| `ElasticsearchProperties` | indexPattern `logs-*` → `logs-*,order-*` |
| `ElasticsearchLogsTool` | keyword 查询从 `match message` 改为 `simple_query_string` 跨字段；`_source` 从白名单改为排除 Filebeat 元数据；新增 `logType` 过滤 |
| `OpsAiTools` | `search_service_logs` 新增 `logType` 参数与使用说明 |
| `application.yml` | `allowed-services` 加 `ticket-order` |

---

## 7. 已踩的坑

| 现象 | 根因 | 处理 |
|---|---|---|
| Filebeat 8.15 全部事件 400 | 默认写 data stream，`setup.template.type=index` 已失效 | 降级 7.17 |
| `object mapping for [service]` 400 | `service` 是 ECS 保留字段，模板里是 object，塞了字符串 | 写成 `service.name` 嵌套对象 |
| 容器内日志不更新 | Docker Desktop bind mount 缓存 size/mtime | Filebeat 改宿主机直跑 |
| AI 查日志 0 命中 | Prometheus 用 `ticket-order`，ES 用 `order-standalone` | 统一为 `ticket-order` |
| AI 查到日志但看不到状态码 | `_source` 白名单写死 message/trace.id | 改为排除元数据 |
| AI 关键词 GET/POST 查不到 | 只 match message，结构化日志没这个字段 | 改 `simple_query_string` |
| AI 把应用日志当访问日志 | 两类日志同索引模式、结构不同 | 加 `logType` 参数 |
| `nohup` 启动的 Filebeat 随会话消失 | 工具会话回收子进程 | 用任务托管；长期请用 `filebeat-order.sh` |

---

## 8. 已知缺口（2026-12-16 更新）

> 环境总览与最新状态请看 [`AI-OPS-ENV.md`](AI-OPS-ENV.md)，本文是接入过程的历史记录。

1. **k8s 工具已停用**：token 文件（`/Volumes/AIOpsData/k8s-token`）已签发且可用，
   但 `get_k8s_pod_status` 在 `OpsAiTools.java` 中已被注释，未注册。
2. **索引保留策略已配置**：ILM `order-logs-policy`（hot rollover 1d/5gb → warm 2d → delete 7d），
   索引模板 `order-message-override` 已绑定 `order-*`。
3. **launchd 常驻已就位**：`com.togic.ticket-order.plist`（order-standalone，KeepAlive）与
   `com.local.filebeat-order.plist`（Filebeat，KeepAlive）均在 `~/Library/LaunchAgents/`。
