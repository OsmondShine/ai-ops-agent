# 支线：日志采集与 Elasticsearch

> 主线入口：[`../AI-OPS-ENV.md`](../AI-OPS-ENV.md)
> 负责：order-standalone 的日志如何进入 ES，以及 ES 里的查询语义与坑。

---

## 1. 采集链路

```
order-standalone (:28080) 的 /Users/xieliang/work/code/order-standalone/logs/
├── access-json.log  (AccessLogFilter 每请求一行 JSON)  → Filebeat → ES  order-access-YYYY.MM.DD  log_type=access
├── access.log       (logback 应用日志，带 traceId)      → Filebeat → ES  order-app-YYYY.MM.DD     log_type=app
└── console.log      (stdout/stderr，JVM 致命错误 OOM/hs_err) → Filebeat → ES order-jvm-YYYY.MM.DD log_type=jvm
```

| 项 | 值 |
|---|---|
| Filebeat 二进制 | `/Users/xieliang/opt/filebeat-7.17.28-darwin-x86_64/filebeat`（**锁 7.17**） |
| 配置 | `/Users/xieliang/opt/filebeat-order.yml` |
| 数据目录（registry/lock） | `/Users/xieliang/opt/filebeat-data` |
| 启停 | `bash /Users/xieliang/opt/filebeat-order.sh start\|stop\|status\|restart` |
| 托管 | launchd `com.local.filebeat-order`（KeepAlive）+ 上述脚本 |
| 采集延迟 | `scan_frequency: 3s`，实测写入到入库约 10~15s |

**Filebeat 必须跑在宿主机，不能放容器里**：Docker Desktop for Mac 的 bind mount 会缓存文件 size/mtime，容器内永远看到旧文件，harvester 读不到新日志。
`docker-compose.yml` 里的 filebeat 服务已加 `profiles: ["manual"]`，默认不启动（防止双写 ES）。

---

## 2. 三种日志的字段

### 2.1 access（`order-access-*`，`log_type=access`）
一行一个 JSON，`json.keys_under_root: true`，字段直接平铺：

| 字段 | 类型 | 说明 |
|---|---|---|
| `@timestamp` | date | 请求时间 |
| `traceId` | keyword/text | 链路 ID，与 app 日志 join 用 |
| `method` / `uri` / `query` | keyword/text | HTTP 方法与路径 |
| `status` | integer | **HTTP 状态码，但业务错误码也被写进这里（见下）** |
| `duration_ms` | long | 耗时（毫秒） |
| `clientIp` / `userAgent` / `referer` / `contentLength` / `thread` | — | 请求上下文 |
| `service.name` | object | 固定 `ticket-order` |
| `log_type` / `env` | keyword | `access` / `dev` |

> ⚠ **业务码约定**：`GlobalExceptionHandler` 把业务错误码直接写进 HTTP 状态码。
> `411` 不是 HTTP `Length Required`，而是 `OPERATION_FAIL_CODE`（参数校验失败/缺少查询条件）；
> `450` 参数不可用；`401` 记录已存在。判断是否真 HTTP 协议错误要同时看 app 日志。
> `HttpTrafficAnalysisTool` 的 `note` 字段里已写明这一点。

### 2.2 app（`order-app-*`，`log_type=app`）
logback 文本日志，经 `dissect` 拆出 `@timestamp`，其余进 `message`（已配 multiline 合并堆栈）。

### 2.3 jvm（`order-jvm-*`，`log_type=jvm`）
`console.log`（stdout/stderr）。JVM 致命错误（`OutOfMemoryError`、`hs_err_pid*.log`）不走 logback，只在这里。
已配 multiline：`pattern: '^\d{4}-\d{2}-\d{2}|^Exception in thread|^====='`，`negate: true`，`match: after`，
OOM 头 + 堆栈合并成一条文档（`max_lines: 500`）。

**multiline 语义（容易写反）**：`negate: true` + `match: after` 表示"**不匹配** pattern 的行是上一条的续行"。
所以 pattern 必须匹配**新事件的起始行**，不是堆栈行。

---

## 3. ES 索引与配置

| 索引 | 文档数（示例） | 说明 |
|---|---|---|
| `order-access-YYYY.MM.DD` | 441 | 访问日志 |
| `order-app-YYYY.MM.DD` | 4268 | 应用日志 |
| `order-jvm-YYYY.MM.DD` | 509 | JVM/控制台日志 |

| 配置 | 名称 | 关键内容 |
|---|---|---|
| 索引模板 | `order-message-override`（priority 600） | `message` 用自定义 analyzer `log_text`（standard + lowercase + `word_delimiter_graph` 拆驼峰，`preserve_original`）；`index.number_of_shards=1`、`replicas=0`；绑定 ILM |
| ILM 策略 | `order-logs-policy` | hot: rollover `1d` / `5gb` → warm: `2d`（forcemerge/shrink/set_priority） → **delete: `7d`** |

**索引模板为什么重要**：默认标准分词器不拆驼峰，`OutOfMemoryError` 会被当成一个 token。
`word_delimiter_graph` + `split_on_case_change` 后才能搜 `heap` 命中 `OutOfMemoryError: Java heap space`。

查看命令：
```bash
curl -s 'http://127.0.0.1:9200/_cat/indices/order-*?h=index,docs.count,store.size&s=index'
curl -s 'http://127.0.0.1:9200/_ilm/policy/order-logs-policy' | python3 -m json.tool | head -40
curl -s 'http://127.0.0.1:9200/_index_template/order-message-override' | python3 -m json.tool | head -60
```

---

## 4. 查询语义（必读，全是踩过的坑）

| 坑 | 说明 | 正确做法 |
|---|---|---|
| `term` 查 `text` 字段**静默 0 命中** | `service.name` 是 text（无 keyword 子字段时），`term service.name=ticket-order` 对三类日志全 0，且不报错 | 打 `.keyword` 子字段，或用 `bool.should` 同时匹配两者（`ElasticsearchLogsTool.keywordOrPlainTerm`） |
| 无关键词时全是 DEBUG 噪声 | 默认按时间排序，AI 只能猜关键词，几次耗尽工具预算 | `ElasticsearchLogsTool` 用 `should + match_phrase + boost`（OOM 50 / hs_err 50 / StackOverflow 45 / Exception in thread 40 / FATAL 30 / ERROR 20 / Caused by 15）做异常优先排序 |
| 不传 `logType` 三类混在一起 | 返回结果看不出是访问日志还是应用日志 | 调工具**必须传** `logType=access\|app\|jvm`；未传时返回 `hint` 提示 |
| `sort` 里用 painless 读 `_source` 不可靠 | sort context 下 `params['_source']` 取不到值，所有文档同分不报错 | 放弃脚本排序，改用 query 阶段 boost |
| 统计类问题别用原始日志 | `search_service_logs` 最多返回 20 条，数不出比例/分位数 | 用 `analyze_http_traffic` 聚合工具（见 AI-TOOLS 文档） |

**常用查询示例**：
```bash
# 最新访问日志
curl -s 'http://127.0.0.1:9200/order-access-*/_search?size=3&sort=@timestamp:desc' | python3 -m json.tool | head -40

# 按 log_type 统计
curl -s 'http://127.0.0.1:9200/order-*/_count' -H 'Content-Type: application/json' \
  -d '{"query":{"bool":{"should":[{"term":{"service.name.keyword":"ticket-order"}},{"term":{"service.name":"ticket-order"}}],"minimum_should_match":1}}}'

# 找 OOM
curl -s 'http://127.0.0.1:9200/order-jvm-*/_search?q=message:OutOfMemoryError&size=2' | python3 -m json.tool | head -50
```

---

## 5. Filebeat 配置要点（`/Users/xieliang/opt/filebeat-order.yml`）

- 3 路 `type: log` input：access-json / access / console，各自 `fields: {service.name: ticket-order, log_type: ..., env: dev}` + `fields_under_root: true`
- 全局 `dissect`：`tokenizer: "%{+log_time} %{+log_time} %{}"`、`target_prefix: ""`，把前两段（日期+时间）拼成 `@timestamp`
- `%{?name}` 可选前缀在 7.17 **无效**（只对字段值可选，不用于前缀匹配）；启动横幅 `===== starting ====` 时间戳退化为采集时刻，可接受
- **不要删 `filebeat.lock`**：删了 Filebeat 会认为锁被抢而主动退出
- 历史幽灵进程可能把锁持在 `~/.Trash/filebeat.lock`（data path 指错），用 `lsof -p <pid> | grep filebeat.lock` 定位
- 版本锁 7.17：8.x 强制 data stream（`.ds-order-*`），`setup.template.type=index` 在 8.15 已失效，实测直接断连

---

## 6. 相关文件

| 文件 | 作用 |
|---|---|
| `/Users/xieliang/opt/filebeat-order.yml` | Filebeat 主配置（3 路 input + dissect + multiline） |
| `/Users/xieliang/opt/filebeat-order.sh` | 启停脚本（setsid 方式，防会话回收） |
| `/Users/xieliang/Library/LaunchAgents/com.local.filebeat-order.plist` | launchd 常驻（KeepAlive） |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/OBSERVABILITY.md` | 接入过程与改动清单（历史） |
| `ElasticsearchLogsTool.java` | `search_service_logs` 实现（keywordOrPlainTerm / boost 排序 / logType 过滤） |
| `HttpTrafficAnalysisTool.java` | `analyze_http_traffic` 实现（按 uri 聚合） |
