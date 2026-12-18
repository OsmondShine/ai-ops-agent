# 支线：指标采集与 Prometheus

> 主线入口：[`../AI-OPS-ENV.md`](../AI-OPS-ENV.md)
> 负责：指标从哪里来、Prometheus 怎么抓、指标名与查询注意点。

---

## 1. 指标链路

```
order-standalone (:28080)  Micrometer + Actuator
        │  GET /actuator/prometheus   (commonTags: application=ticket-order)
        ▼
Prometheus (:9090, 容器 aiops-prometheus)  scrape_interval: 15s
        │  配置文件: local-dev/prometheus.yml  → 容器内 /etc/prometheus/prometheus.yml
        ▼
ai-ops-agent (:8080)  PrometheusMetricsTool  13 条 PromQL
```

**服务名约定**：Prometheus 里该服务叫 `ticket-order`（job 名、`application` 标签值都是它）。
ES 里也是 `ticket-order`，两边统一。

---

## 2. Prometheus jobs（4 个，全部 up）

| job_name | 目标 | application 标签 | 说明 |
|---|---|---|---|
| `aiops-gateway` | `host.docker.internal:8080` | gateway | ai-ops-agent 自身指标（演示用） |
| `aiops-auth-service` | 同上 | auth-service | 演示：同目标多标签，验证服务白名单 |
| `aiops-video-list` | 同上 | video-list | 演示 |
| `ticket-order` | `host.docker.internal:28080` | **不写**（应用侧 commonTags 已打 `ticket-order`） | 业务服务指标 |

**为什么 `ticket-order` job 故意不写 `application` 标签**：
应用侧 `MetricsConfig` 用 commonTags 打了 `application=ticket-order`；如果 `static_configs.labels` 再打同名标签，
Prometheus 会把指标里的那个改名成 `exported_application`，所有按 `application` 过滤的 PromQL 全部查空。

**为什么 `scrape_protocols: [PrometheusText0.0.4]`**：Actuator 对 OpenMetrics 的 Accept 协商会返回 406，
应用侧转成 500，抓取失败。强制文本协议可规避。

改完配置 reload：
```bash
curl -X POST http://127.0.0.1:9090/-/reload
```

---

## 3. 指标清单（ai-ops-agent 用到的）

`PrometheusProperties` 里配置的指标名（均可在 `application.yml` 覆盖）：

| 类别 | 指标名 | 用途 |
|---|---|---|
| 请求量/错误 | `http_server_requests_seconds_count` | QPS、5xx 速率（按 `application`、`uri`、`status` 过滤） |
| 延迟分位 | `http_server_requests_seconds_bucket` | p95 延迟（`histogram_quantile`） |
| 堆内存 | `jvm_memory_used_bytes` / `jvm_memory_max_bytes` | Heap 使用率（`area="heap"`） |
| GC | `jvm_gc_pause_seconds_sum` / `jvm_gc_pause_seconds_max` | GC 开销、最大停顿 |
| GC 晋升 | `jvm_gc_memory_promoted_bytes_total` | 晋升速率（内存泄漏/GC 压力信号） |
| 线程 | `jvm_threads_live_threads` / `jvm_threads_states_threads` | 线程数与阻塞线程 |
| Tomcat | `tomcat_threads_busy_threads` | Tomcat 忙线程（线程饥饿） |
| Druid | `druid_connections_active` / `druid_connections_waiting` | 连接池耗尽 |

`query_service_metrics` 工具一次返回：HTTP rate / 5xx / p95 + JVM heap + GC pause & promotion + 线程状态 +
Metaspace + Tomcat busy + Druid 连接池（13 条查询）。

---

## 4. 常用验证与查询

```bash
# targets 状态
curl -s 'http://127.0.0.1:9090/api/v1/targets?state=active' | python3 -c "
import sys,json
for t in json.load(sys.stdin)['data']['activeTargets']:
    print(t['labels'].get('job'), t['health'], t.get('lastError','')[:60])"

# 确认 application 标签在（应为 ticket-order，不是 exported_application）
curl -s 'http://127.0.0.1:9090/api/v1/label/application/values'

# 直接用 PromQL 查
curl -s 'http://127.0.0.1:9090/api/v1/query' --data-urlencode 'query=sum by (application)(rate(http_server_requests_seconds_count{application="ticket-order"}[5m]))'
```

**Grafana**：`http://localhost:3000`（admin/admin），provisioning 在 `local-dev/grafana/`，面板清单见 §6。
**Kibana**：`http://localhost:5601`，数据视图 `logs-*`。

---

## 5. 相关文件

| 文件 | 作用 |
|---|---|
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/prometheus.yml` | 4 个 job 的抓取配置 |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/docker-compose.yml` | prometheus 容器挂载与端口 |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/grafana/dashboards/ticket-order-core.json` | **ticket-order 核心监控面板**（本次新增） |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/grafana/dashboards/jvm-monitor.json` | JVM 通用面板（按 `$application` 切换） |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/grafana/dashboards/aiops-overview.json` | ai-ops-agent 自身概览面板 |
| `PrometheusProperties.java` | 指标名配置（可被环境变量覆盖） |
| `PrometheusMetricsTool.java` | `query_service_metrics` 实现（13 条查询） |
| `/Users/xieliang/Documents/ai-ops-agent/src/main/resources/application.yml` | `ops.prometheus.*` 配置段 |

---

## 6. Grafana 面板

地址：`http://localhost:3000`（admin/admin，免登录）。

**加载方式**：文件 provisioning。`grafana/provisioning/dashboards/default.yml` 扫描容器内 `/var/lib/grafana/dashboards`
（宿主机 `local-dev/grafana/dashboards/`），**改完 JSON 约 10 秒自动重新加载**，不用重启容器。
手动触发 reload：

```bash
curl -s -X POST -u admin:admin http://localhost:3000/api/admin/provisioning/dashboards/reload
```

| 面板 | UID | 文件 | 用途 |
|---|---|---|---|
| Ticket Order 核心监控 | `ticket-order-core` | `grafana/dashboards/ticket-order-core.json` | **本次新增**：ticket-order 全链路核心指标，固定 `job="ticket-order"` |
| JVM Monitor | `jvm-monitor` | `grafana/dashboards/jvm-monitor.json` | JVM 通用面板，用 `$application` 变量切服务 |
| AI Ops Overview | `aiops-overview` | `grafana/dashboards/aiops-overview.json` | ai-ops-agent 自身指标概览 |

直达链接：
- 核心监控：`http://localhost:3000/d/ticket-order-core`
- JVM：`http://localhost:3000/d/jvm-monitor`
- 概览：`http://localhost:3000/d/aiops-overview`

### 6.1 ticket-order-core 面板分组（37 个 panel，6 组）

| 分组 | 面板 | 依赖指标 |
|---|---|---|
| **概览**（8 个 stat，每 30s 刷新） | 服务状态(UP)、请求速率、5xx 错误率、P95 延迟、堆使用率、CPU 使用率、Tomcat 线程使用率、Druid 活跃连接 | `up`、`http_server_requests_seconds_*`、`jvm_memory_*`、`process_cpu_usage`、`tomcat_threads_*`、`druid_connections_*` |
| **HTTP 请求** | 请求速率（按 URI）、延迟 P95/P99（按 URI）、状态码分布、5xx 错误率（按 URI）、异常类型分布、最大响应耗时（按 URI） | `http_server_requests_seconds_count` / `_bucket` / `_max` |
| **Tomcat 容器** | 线程池（busy/current/max）、会话数、网络吞吐（sent/received） | `tomcat_threads_*`、`tomcat_sessions_*`、`tomcat_global_*` |
| **JVM** | 堆内存（按区域）、非堆内存（按区域）、GC 暂停耗时速率、GC 次数速率、GC 最大暂停、线程数（live/daemon/peak）、线程状态分布、内存分配与晋升速率、类加载 | `jvm_memory_*`、`jvm_gc_*`、`jvm_threads_*`、`jvm_classes_*` |
| **数据库连接池（Druid）** | 连接池（active/idle/max/waiting）、SQL 执行与错误速率 | `druid_connections_*`、`druid_statement_*` |
| **日志与进程** | 日志事件速率（按级别）、文件句柄（open/max）、进程运行时长 | `logback_events_total`、`process_files_*`、`process_uptime_seconds` |

**过滤约定（写 PromQL 时必须遵守）**：

1. 所有面板固定 `job="ticket-order"`（不要用 `application=~"$application"`，这个面板就是专属的）。
2. 业务请求类面板额外加 `uri!~"/actuator/.*|root|NOT_FOUND"`：排除 `/actuator/health`、`/actuator/prometheus`
   自监控和 Spring 默认的 `root`、`NOT_FOUND` 汇总行，否则 QPS 和 P95 会被这些极快请求稀释。
3. 5xx 错误率分母用**业务接口的请求总量**（含 2xx/4xx/5xx），不是只含 5xx。
4. 堆使用率分母是 `sum(jvm_memory_max_bytes{area="heap"} > 0)`：G1 下只有 Old Gen 有 max（等于 `-Xmx`），
   Eden/Survivor 的 max 是 `-1`，不过滤会得到负数/NaN。**不要用 `jvm_gc_max_data_size_bytes`**（本应用恒为 0，
   旧 jvm-monitor 面板曾因此算出 `+Inf`，已修）。
5. 状态码是业务码直写 HTTP 状态（411/450/401 等），5xx 里也混有业务异常映射（如 502），
   判定要结合"异常类型分布"面板和 ES app 日志。

### 6.2 修改面板

- **长期维护改 JSON**：直接编辑 `grafana/dashboards/ticket-order-core.json` → 等 10s → 刷新浏览器。
- **UI 上改**：`allowUiUpdates: true`，可以改，但不会回写 JSON，容器/卷重建后丢失。要保留就导出 JSON 覆盖文件。
- **加新面板**：复制一个同类型 panel 块，改 `id`（全局唯一）、`gridPos.y`（顺延）、`targets[].expr`。
- **验证 PromQL 是否有效**（改完必跑）：

```bash
python3 - <<'EOF'
import json, urllib.parse, urllib.request
d = json.load(open('/Users/xieliang/Documents/ai-ops-agent/local-dev/grafana/dashboards/ticket-order-core.json'))
for p in d['panels']:
    if p['type'] == 'row': continue
    for t in p.get('targets', []):
        q = t['expr'].replace('$__rate_interval', '2m')
        r = json.load(urllib.request.urlopen('http://127.0.0.1:9090/api/v1/query?' + urllib.parse.urlencode({'query': q})))
        if r['status'] != 'success':
            print('ERR', p['title'], r.get('error'))
        elif not r['data']['result']:
            print('EMPTY', p['title'])
EOF
```

---

## 7. 如何查找指标（指标名 / 标签 / 取值）

四种方式，从快到慢。**改面板或写 PromQL 前先按 7.1 查一遍，不要凭猜。**

### 7.1 Prometheus UI / API（推荐）

浏览器：`http://localhost:9090/graph`，在查询框输入前缀（如 `http_server`）会自动补全指标名；
`http://localhost:9090/targets` 看 4 个 job 的抓取状态与 `lastError`。

命令行（本机最实用）：

```bash
# 1) 列出 ticket-order 的全部指标名（共 63 个）
curl -s --get 'http://127.0.0.1:9090/api/v1/series' --data-urlencode 'match[]={job="ticket-order"}' \
 | python3 -c "import sys,json;print('\n'.join(sorted({s['__name__'] for s in json.load(sys.stdin)['data']})))"

# 2) 按前缀筛指标名（如 jvm_ / tomcat_ / druid_ / http_）
curl -s 'http://127.0.0.1:9090/api/v1/label/__name__/values' \
 | python3 -c "import sys,json;print('\n'.join(n for n in json.load(sys.stdin)['data'] if n.startswith('jvm_')))"

# 3) 看某个指标的标签维度与取值（判断能按什么分组）
curl -s --get 'http://127.0.0.1:9090/api/v1/series' \
  --data-urlencode 'match[]=http_server_requests_seconds_count{job="ticket-order"}' \
 | python3 -m json.tool | head -30

# 4) 某个标签的全部取值（uri / status / level / action / state ...）
curl -s 'http://127.0.0.1:9090/api/v1/label/uri/values'
curl -s 'http://127.0.0.1:9090/api/v1/label/state/values'

# 5) 直接跑一条 PromQL 看有没有数
curl -s --get 'http://127.0.0.1:9090/api/v1/query' \
  --data-urlencode 'query=sum by (uri)(rate(http_server_requests_seconds_count{job="ticket-order"}[2m]))'
```

### 7.2 Grafana Explore（看图找指标）

`http://localhost:3000/explore` → 数据源选 `Prometheus` → 点查询框右侧 **Metrics browser** →
可按前缀浏览指标名、标签名和标签值，选中后直接出图。适合"先看有哪些指标，再决定往面板放什么"。
`/api/datasources/proxy/uid/prometheus/api/v1/label/__name__/values` 也能从 Grafana 侧查（走代理）。

### 7.3 应用端点（最原始、最完整）

```bash
# 原始指标文本（Micrometer 暴露的全集，Prometheus 抓到的只是它的子集 + job/instance 标签）
curl -s http://127.0.0.1:28080/actuator/prometheus | grep -E '^http_server_requests_seconds_count' | head

# 所有指标名 + HELP 说明
curl -s http://127.0.0.1:28080/actuator/prometheus | grep -E '^# HELP' | head -30
```

### 7.4 指标命名规则（Micrometer → Prometheus）

| 规则 | 例子 |
|---|---|
| 驼峰转下划线 | `httpServerRequests` → `http_server_requests` |
| 计时器带单位后缀 | `http_server_requests_seconds_*`、`jvm_gc_pause_seconds_*` |
| Counter 带 `_total` | `jvm_gc_memory_allocated_bytes_total`、`logback_events_total`、`tomcat_global_sent_bytes_total` |
| Histogram 展开成 4 个 | `_bucket`（分位数用）、`_sum`、`_count`（速率用）、`_max`（滚动最大值） |
| 通用标签 | `job="ticket-order"`、`instance="host.docker.internal:28080"`、`application="ticket-order"`（应用侧 commonTags）、`environment="dev"` |

**各指标组的关键标签（分组/过滤用）**：

| 指标组 | 关键标签 | 说明 |
|---|---|---|
| `http_server_requests_seconds_*` | `uri`、`method`、`status`、`exception`、`outcome` | `status` 是业务码直写的 HTTP 状态；`exception` 为 `None` 表示正常 |
| `jvm_memory_*` | `area`（heap/nonheap）、`id`（G1 Eden/Survivor/Old、Metaspace…） | 堆使用率只取 `area="heap"` |
| `jvm_gc_*` | `action`（end of minor/major GC）、`cause` | **没有 `gc` 标签**，按 `action` 分组 |
| `jvm_threads_states_threads` | `state`（runnable/blocked/waiting/timed-waiting/new/terminated） | |
| `tomcat_threads_*` | `name`（`http-nio-28080`） | |
| `druid_*` | `pool`（`ticket`） | 连接池 max=20 |
| `logback_events_total` | `level`（error/warn/info/debug/trace） | |

**63 个指标按来源分组**（用 7.1 的 API 可复核）：

| 前缀 | 来源 | 典型指标 |
|---|---|---|
| `http_server_requests_*` | Spring MVC（Micrometer） | `_seconds_count/_bucket/_max/_sum` |
| `tomcat_*` | 内嵌 Tomcat | `tomcat_threads_busy_threads`、`tomcat_sessions_active_current_sessions`、`tomcat_global_sent_bytes_total` |
| `jvm_*` | JVM / Micrometer | `jvm_memory_used_bytes`、`jvm_gc_pause_seconds_sum`、`jvm_threads_live_threads`、`jvm_classes_loaded_classes` |
| `druid_*` | Druid 连接池 | `druid_connections_active`、`druid_statement_execute_total` |
| `logback_events_total` | logback | 按 `level` 的日志计数 |
| `process_*` | 进程 | `process_cpu_usage`、`process_files_open_files`、`process_uptime_seconds` |
| `system_*` | 主机 | `system_cpu_usage`、`system_load_average_1m` |
| `up` / `scrape_*` | Prometheus 自身 | `up`、`scrape_duration_seconds` |
