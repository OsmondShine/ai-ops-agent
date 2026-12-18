# 支线：Grafana 面板与指标查找

> 主线入口：[`../AI-OPS-ENV.md`](../AI-OPS-ENV.md)
> 前置阅读：[`METRICS-AND-PROMETHEUS.md`](METRICS-AND-PROMETHEUS.md)（指标链路与 job 配置）

---

## 1. 面板清单

地址 `http://localhost:3000`（admin/admin）。文件 provisioning：改 `local-dev/grafana/dashboards/*.json`
约 10 秒自动重载，无需重启容器。

| 面板 | UID | 文件 | 用途 |
|---|---|---|---|
| Ticket Order 核心监控 | `ticket-order-core` | `grafana/dashboards/ticket-order-core.json` | ticket-order 全链路核心指标，固定 `job="ticket-order"` |
| JVM Monitor | `jvm-monitor` | `grafana/dashboards/jvm-monitor.json` | JVM 通用面板，用 `$application` 变量切服务 |
| AI Ops Overview | `aiops-overview` | `grafana/dashboards/aiops-overview.json` | ai-ops-agent 自身指标概览 |

直达链接：

- 核心监控 `http://localhost:3000/d/ticket-order-core`
- JVM `http://localhost:3000/d/jvm-monitor`
- 概览 `http://localhost:3000/d/aiops-overview`

手动触发重载：

```bash
curl -s -X POST -u admin:admin http://localhost:3000/api/admin/provisioning/dashboards/reload
```

---

## 2. ticket-order-core 面板分组（37 个 panel，6 组）

| 分组 | 面板 | 依赖指标 |
|---|---|---|
| **概览**（8 个 stat） | 服务状态(UP)、请求速率、5xx 错误率、P95 延迟、堆使用率、CPU 使用率、Tomcat 线程使用率、Druid 活跃连接 | `up`、`http_server_requests_seconds_*`、`jvm_memory_*`、`process_cpu_usage`、`tomcat_threads_*`、`druid_connections_*` |
| **HTTP 请求** | 请求速率（按 URI）、延迟 P95/P99（按 URI）、状态码分布、5xx 错误率（按 URI）、异常类型分布、最大响应耗时（按 URI） | `http_server_requests_seconds_count/_bucket/_max` |
| **Tomcat 容器** | 线程池（busy/current/max）、会话数、网络吞吐（sent/received） | `tomcat_threads_*`、`tomcat_sessions_*`、`tomcat_global_*` |
| **JVM** | 堆内存（按区域）、非堆内存（按区域）、GC 暂停耗时速率、GC 次数速率、GC 最大暂停、线程数（live/daemon/peak）、线程状态分布、内存分配与晋升速率、类加载 | `jvm_memory_*`、`jvm_gc_*`、`jvm_threads_*`、`jvm_classes_*` |
| **数据库连接池（Druid）** | 连接池（active/idle/max/waiting）、SQL 执行与错误速率 | `druid_connections_*`、`druid_statement_*` |
| **日志与进程** | 日志事件速率（按级别）、文件句柄（open/max）、进程运行时长 | `logback_events_total`、`process_files_*`、`process_uptime_seconds` |

### 2.1 过滤约定（写 PromQL 时必须遵守）

1. 固定 `job="ticket-order"`。
2. 业务请求类面板加 `uri!~"/actuator/.*|root|NOT_FOUND"`：排除 `/actuator/*` 自监控与 Spring 默认的 `root`/`NOT_FOUND` 汇总行，否则 QPS 和 P95 被极快请求稀释。
3. 5xx 错误率分母 = 业务接口请求总量（含 2xx/4xx/5xx）。
4. 堆使用率分母用 `sum(jvm_memory_max_bytes{area="heap"} > 0)`：G1 下只有 Old Gen 有 max（等于 `-Xmx`），Eden/Survivor 的 max 是 `-1`。
   **不要用 `jvm_gc_max_data_size_bytes`**（本应用恒为 0，旧 jvm-monitor 面板曾因此算出 `+Inf`，已修）。
5. 状态码是业务码直写 HTTP 状态（411/450/401 等），5xx 里混有业务异常映射（如 502），判定要结合"异常类型分布"面板和 ES app 日志。

### 2.2 修改面板

- 长期维护改 JSON：编辑 `grafana/dashboards/ticket-order-core.json` → 等 10s → 刷新。
- UI 上改（`allowUiUpdates: true`）不回写 JSON，容器/卷重建后丢失；要保留需导出覆盖文件。
- 加新面板：复制同类型 panel 块，改 `id`（全局唯一）、`gridPos.y`（顺延）、`targets[].expr`。
- 改完跑一遍全量校验：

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

## 3. 如何查找指标（指标名 / 标签 / 取值）

改面板或写 PromQL 前先查一遍，不要凭猜。

### 3.1 Prometheus UI / API（推荐）

浏览器：`http://localhost:9090/graph` 查询框输入前缀（如 `http_server`）自动补全；
`http://localhost:9090/targets` 看 4 个 job 抓取状态与 `lastError`。

```bash
# 1) 列出 ticket-order 的全部指标名（共 63 个）
curl -s --get 'http://127.0.0.1:9090/api/v1/series' --data-urlencode 'match[]={job="ticket-order"}' \
 | python3 -c "import sys,json;print('\n'.join(sorted({s['__name__'] for s in json.load(sys.stdin)['data']})))"

# 2) 按前缀筛指标名
curl -s 'http://127.0.0.1:9090/api/v1/label/__name__/values' \
 | python3 -c "import sys,json;print('\n'.join(n for n in json.load(sys.stdin)['data'] if n.startswith('jvm_')))"

# 3) 看某个指标的标签维度与取值（判断能按什么分组）
curl -s --get 'http://127.0.0.1:9090/api/v1/series' \
  --data-urlencode 'match[]=http_server_requests_seconds_count{job="ticket-order"}' \
 | python3 -m json.tool | head -30

# 4) 某个标签的全部取值
curl -s 'http://127.0.0.1:9090/api/v1/label/uri/values'
curl -s 'http://127.0.0.1:9090/api/v1/label/state/values'

# 5) 直接跑一条 PromQL 看有没有数
curl -s --get 'http://127.0.0.1:9090/api/v1/query' \
  --data-urlencode 'query=sum by (uri)(rate(http_server_requests_seconds_count{job="ticket-order"}[2m]))'
```

### 3.2 Grafana Explore（看图找指标）

`http://localhost:3000/explore` → 数据源选 `Prometheus` → 查询框右侧 **Metrics browser** →
按前缀浏览指标名、标签名与标签值，选中即出图。适合"先看有哪些指标，再挑着放进面板"。

### 3.3 应用端点（最原始、最完整）

```bash
# Micrometer 暴露的全集（Prometheus 抓到的只是子集 + job/instance 标签）
curl -s http://127.0.0.1:28080/actuator/prometheus | grep -E '^http_server_requests_seconds_count' | head
curl -s http://127.0.0.1:28080/actuator/prometheus | grep -E '^# HELP' | head -30
```

### 3.4 命名规则（Micrometer → Prometheus）

| 规则 | 例子 |
|---|---|
| 驼峰转下划线 | `httpServerRequests` → `http_server_requests` |
| 计时器带单位后缀 | `http_server_requests_seconds_*`、`jvm_gc_pause_seconds_*` |
| Counter 带 `_total` | `jvm_gc_memory_allocated_bytes_total`、`logback_events_total` |
| Histogram 展开成 4 个 | `_bucket`（分位数）、`_sum`、`_count`（速率）、`_max`（滚动最大） |
| 通用标签 | `job="ticket-order"`、`instance="host.docker.internal:28080"`、`application="ticket-order"`、`environment="dev"` |

**各指标组关键标签**：

| 指标组 | 关键标签 | 说明 |
|---|---|---|
| `http_server_requests_seconds_*` | `uri`、`method`、`status`、`exception`、`outcome` | `exception=None` 表示正常 |
| `jvm_memory_*` | `area`（heap/nonheap）、`id`（内存池名） | 堆只取 `area="heap"` |
| `jvm_gc_*` | `action`（end of minor/major GC）、`cause` | **没有 `gc` 标签**，按 `action` 分组 |
| `jvm_threads_states_threads` | `state` | runnable/blocked/waiting/timed-waiting/new/terminated |
| `tomcat_threads_*` | `name`（`http-nio-28080`） | |
| `druid_*` | `pool`（`ticket`） | 连接池 max=20 |
| `logback_events_total` | `level` | error/warn/info/debug/trace |

**63 个指标按来源分组**：

| 前缀 | 来源 | 典型指标 |
|---|---|---|
| `http_server_requests_*` | Spring MVC（Micrometer） | `_seconds_count/_bucket/_max/_sum` |
| `tomcat_*` | 内嵌 Tomcat | `tomcat_threads_busy_threads`、`tomcat_sessions_active_current_sessions` |
| `jvm_*` | JVM / Micrometer | `jvm_memory_used_bytes`、`jvm_gc_pause_seconds_sum`、`jvm_threads_live_threads` |
| `druid_*` | Druid 连接池 | `druid_connections_active`、`druid_statement_execute_total` |
| `logback_events_total` | logback | 按 `level` 的日志计数 |
| `process_*` | 进程 | `process_cpu_usage`、`process_files_open_files`、`process_uptime_seconds` |
| `system_*` | 主机 | `system_cpu_usage`、`system_load_average_1m` |
| `up` / `scrape_*` | Prometheus 自身 | `up`、`scrape_duration_seconds` |
