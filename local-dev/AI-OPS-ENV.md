# AI 运维系统环境总览（ENV-OVERVIEW）

> **给 AI 的阅读说明**：本文是唯一入口，只写主线（是什么、在哪、怎么启停、怎么验证）。
> 细节全部在 `docs/` 下的支线文档，按需跳转，不要通读所有文件。
> 所有路径均为绝对路径，可直接访问。

---

## 0. 一句话理解

本机（macOS）运行一套"可观测性 + AI 诊断"环境：
**order-standalone(28080) 产生日志与指标 → Filebeat 写入 ES、Prometheus 抓取指标 → ai-ops-agent(8080) 通过 LLM + 只读工具联合诊断**。

---

## 1. 快速事实卡（先看这张表）

| 组件 | 端口 | 地址 | 托管方式 | 状态检查 |
|---|---|---|---|---|
| order-standalone（业务服务 ticket-order） | 28080 | http://127.0.0.1:28080 | **launchd** `com.togic.ticket-order`（KeepAlive） | `curl -s http://127.0.0.1:28080/actuator/health` |
| ai-ops-agent（AI 诊断应用） | 8080 | http://127.0.0.1:8080 | `start-all.sh` 用 python3 setsid 启动 | `curl -s http://127.0.0.1:8080/actuator/health` |
| Elasticsearch | 9200 | http://127.0.0.1:9200 | docker compose 容器 `aiops-es` | `curl -s http://127.0.0.1:9200/_cluster/health` |
| Prometheus | 9090 | http://127.0.0.1:9090 | docker compose 容器 `aiops-prometheus` | `curl -s http://127.0.0.1:9090/-/ready` |
| Grafana | 3000 | http://127.0.0.1:3000 | docker compose 容器 `aiops-grafana` | 免登录（admin/admin） |
| Kibana | 5601 | http://127.0.0.1:5601 | docker compose 容器 `aiops-kibana` | 数据视图 `logs-*` |
| Filebeat（日志采集） | — | 宿主机进程，非容器 | **launchd** `com.local.filebeat-order`（KeepAlive）+ `~/opt/filebeat-order.sh` | `pgrep -f 'filebeat.*filebeat-order.yml'` |
| k3d 集群 `aiops` | 6550 | https://127.0.0.1:6550 | docker 容器 `k3d-aiops-server-0` / `serverlb` | `KUBECONFIG=/Volumes/AIOpsData/kubeconfig-aiops kubectl get nodes` |
| MySQL（ai-ops-agent 任务持久化） | 3306 | localhost | 宿主机 MySQL 5.7（历史本地环境；Iteration 4 需要 MySQL 8.0+） | — |
| Redis（order-standalone / Iteration 4 Worker Lease） | 6379 | localhost | 宿主机 `redis-server`（brew） | `redis-cli ping` |\n| RabbitMQ（Iteration 4 可选） | 5672 / 15672 | localhost | Docker Compose `--profile distributed` | 管理台 http://127.0.0.1:15672 |
| 数据卷 | — | `/Volumes/AIOpsData`（APFS sparsebundle，挂在 `/Volumes/HIKSEMI/AIOpsData.sparsebundle`） | 需 `hdiutil attach`，`start-all.sh` 自动挂载 | `mount \| grep AIOpsData` |

**所有服务的健康端点**：order/aiops 是 `/actuator/health`；ES 是 `/_cluster/health`；Prometheus 是 `/-/ready`。
注意：`/` 根路径返回 404/500 是正常行为，**不要用 `/` 判健康**。

---

## 2. 系统主线（数据流）

```
┌─────────────────────────────┐
│  order-standalone (:28080)  │  Spring Boot 2.1.4 + Actuator + Micrometer
│  launchd 托管，KeepAlive    │
└──────┬───────────┬──────────┘
       │           │
  日志(3 类)      指标
       │           │
┌──────▼──────┐  ┌─▼───────────────┐
│ Filebeat    │  │ Prometheus      │  4 个 job，均 up
│ 宿主机进程   │  │ (:9090)         │  aiops-gateway / aiops-auth-service /
└──────┬──────┘  └─────┬───────────┘  aiops-video-list / ticket-order
       │               │
┌──────▼──────┐        │
│ ES (:9200)  │        │
│ order-access-*      │
│ order-app-*         │
│ order-jvm-*         │
└──────┬──────┘        │
       │               │
       └───────┬───────┘
               │ 只读工具调用
       ┌───────▼────────────────────┐
       │ ai-ops-agent (:8080)       │
       │ LLM(OpenAI 兼容网关) + 工具  │
       └────────────────────────────┘
```

**关联键**：`traceId`（访问日志 JSON 的 `traceId` 字段 ↔ 应用日志 message 里的 `%X{traceId}`）。
**服务名统一**：ES 和 Prometheus 里都叫 `ticket-order`（历史上叫过 `order-standalone`，已统一）。

---

## 3. 启动 / 停止 / 验证

### 3.1 一键命令

```bash
# 启动整套环境（幂等，可重复执行）
cd /Users/xieliang/Documents/ai-ops-agent/local-dev && ./start-all.sh

# 停止整套环境
cd /Users/xieliang/Documents/ai-ops-agent/local-dev && ./start-all.sh --stop

# 只看状态
cd /Users/xieliang/Documents/ai-ops-agent/local-dev && ./start-all.sh --status

# 只重启 ai-ops-agent 应用
cd /Users/xieliang/Documents/ai-ops-agent/local-dev && ./start-all.sh --restart
```

**注意**：`start-all.sh` **不管理 order-standalone(28080)**，它由 launchd 独立托管。
启动顺序建议：先确认 28080 在跑，再跑 `start-all.sh`。

### 3.2 单独管理 order-standalone

```bash
cd /Users/xieliang/work/code/order-standalone && ./start.sh start|stop|status|restart
```

**⚠ 关键：kill 掉 28080 的 java 进程后 10 秒内会被 launchd 重新拉起**，因为
`/Users/xieliang/Library/LaunchAgents/com.togic.ticket-order.plist` 里 `KeepAlive=true`。
要真正停掉，必须先卸载 launchd 作业：

```bash
launchctl bootout gui/$(id -u)/com.togic.ticket-order
```

### 3.3 单独管理 Filebeat

```bash
bash /Users/xieliang/opt/filebeat-order.sh start|stop|status|restart
```

---

## 4. 主线拆解（细节看支线文档）

| 支线 | 一句话 | 详细文档 |
|---|---|---|
| 日志采集与 ES | Filebeat 采 3 类日志 → 3 个索引；查询语义有坑（term 必须打 `.keyword`） | [`docs/LOGS-AND-ES.md`](docs/LOGS-AND-ES.md) |
| 指标采集 | Prometheus 抓 4 个 job；ticket-order 的 application 标签是应用侧打的 | [`docs/METRICS-AND-PROMETHEUS.md`](docs/METRICS-AND-PROMETHEUS.md) |
| AI 工具与 API | 3 个只读工具 + 诊断端点 + 业务码约定 | [`docs/AI-TOOLS-AND-API.md`](docs/AI-TOOLS-AND-API.md) |
| 故障排查 | 容器 exited、掉盘、28080 自动拉起、Filebeat 锁 | [`docs/TROUBLESHOOTING.md`](docs/TROUBLESHOOTING.md) |

**已有历史文档（深入细节时查，不要当主线读）**：

| 文档 | 内容 | 路径 |
|---|---|---|
| 可观测性接入说明 | order-standalone 侧改动、字段、Filebeat/Prometheus 接入细节 | `/Users/xieliang/Documents/ai-ops-agent/local-dev/OBSERVABILITY.md` |
| 安装与踩坑全记录 | 44KB，所有环境搭建过程与 30+ 个坑的完整复盘 | `/Users/xieliang/Documents/ai-ops-agent/local-dev/INSTALL-LOG.md` |
| 项目 README | ai-ops-agent 应用本身的说明与全部环境变量 | `/Users/xieliang/Documents/ai-ops-agent/README.md` |
| order-standalone 可观测性 | 业务服务侧（另一份） | `/Users/xieliang/work/code/order-standalone/OBSERVABILITY.md` |

---

## 5. 目录与关键文件地图

```
/Users/xieliang/Documents/ai-ops-agent/
├── README.md                     项目说明（环境变量全集）
├── src/main/resources/application.yml   所有配置（${ENV:default} 占位符）
├── src/main/java/com/example/aiops/
│   ├── tool/OpsAiTools.java      @Tool 注册（工具入口）
│   ├── tool/impl/                4 个工具实现
│   │   ├── PrometheusMetricsTool.java
│   │   ├── ElasticsearchLogsTool.java
│   │   ├── HttpTrafficAnalysisTool.java
│   │   └── KubernetesPodsTool.java  （工具已注释停用）
│   └── controller/OpsAgentController.java  诊断端点
└── local-dev/
    ├── AI-OPS-ENV.md            ← 本文（总入口）
    ├── docs/                    ← 支线细节文档
    ├── start-all.sh             总启动脚本（10 步，幂等）
    ├── start-app.sh             仅启动应用（会被 start-all.sh 调用）
    ├── docker-compose.yml       ES/Prometheus/Grafana/Kibana（+filebeat 已 profiles:manual 禁用）
    ├── prometheus.yml           4 个采集 job
    ├── mount-data-volume.sh     单独挂载外接卷
    ├── seed-es.sh               写演示日志
    ├── k8s-demo.yaml            k8s 演示工作负载
    ├── OBSERVABILITY.md         可观测性接入说明（历史）
    ├── INSTALL-LOG.md           踩坑全记录（历史）
    └── grafana/                 Grafana provisioning + dashboards

/Users/xieliang/work/code/order-standalone/   业务服务（ticket-order）
├── start.sh                      启停脚本
├── logs/                         console.log / access-json.log / access.log / gc.log / heapdump
└── target/ticket-order-standalone-0.0.1-SNAPSHOT.jar

/Users/xieliang/opt/
├── filebeat-7.17.28-darwin-x86_64/  Filebeat 二进制（锁 7.17，8.x 不兼容）
├── filebeat-order.yml               采集配置（3 路 input）
├── filebeat-order.sh                启停脚本
└── filebeat-data/                   registry / 日志

/Volumes/AIOpsData/                  外接盘上的数据卷
├── es-data/  prometheus-data/  grafana-data/   容器数据目录
├── logs/        ai-ops-agent.log / ai-ops-agent-error.log / console.log
├── run/         aiops-agent.pid
├── kubeconfig-aiops / k8s-token / k8s-ca.crt   K8s 凭证
└── bin/k3d     k3d 二进制

~/Library/LaunchAgents/
├── com.togic.ticket-order.plist       order-standalone（KeepAlive）
└── com.local.filebeat-order.plist     Filebeat（KeepAlive）
```

---

## 6. 环境变量（ai-ops-agent 关键项）

Iteration 4 分布式模式还需要 MySQL 8.0+（租约恢复使用 `FOR UPDATE SKIP LOCKED`）、Redis 和 RabbitMQ。当前主机清单记录的 MySQL 5.7 不能运行完整的分布式租约恢复 SQL；升级本地实例或使用独立 MySQL 8 容器后再设置 `AGENT_DISTRIBUTED_ENABLED=true`。RabbitMQ 可通过 `docker compose --profile distributed up -d rabbitmq` 启动；Redis 当前由宿主机 brew 服务提供。

`application.yml` 用 `${ENV:default}` 占位符，赋值方式 = 启动前 `export` 或写进 `~/.zshrc`。
**改完必须 `./start-all.sh --restart` 才生效**（`start-all.sh` 通过 `os.environ` 传给子进程）。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `LLM_GATEWAY_BASE_URL` | modelscope 网关 | OpenAI 兼容网关地址 |
| `LLM_API_KEY` | 空 | **必填**，为空应用能启动但诊断必失败（日志 `api-key=MISSING`） |
| `LLM_MODEL` | Qwen/Qwen3.8-Flash-Next | 模型名（原默认 deepseek-ai/DeepSeek-V4-Pro-0813 已无可用 provider，会报 400 has no provider supported） |
| `ELASTICSEARCH_URL` | http://localhost:9200 | ES 地址 |
| `ELASTICSEARCH_INDEX_PATTERN` | `logs-*,order-*` | 索引模式（必须含 `order-*`） |
| `PROMETHEUS_URL` | http://localhost:9090 | Prometheus 地址 |
| `OPS_ALLOWED_SERVICES` | gateway,auth-service,video-list,ticket-order | 服务白名单，含 `ticket-order` |
| `DB_URL/DB_USERNAME/DB_PASSWORD` | 本地 MySQL | 任务持久化（ai_ops_agent 库） |

`start-app.sh` 已固化导出：`SERVER_PORT=8080`、`PROMETHEUS_URL`、`ELASTICSEARCH_URL`、
`KUBERNETES_*`、`OPS_*` 等；`HTTPS_PROXY` 会被转成 JVM 的 `-Dhttps.proxyHost/Port`（Java 不读 `http_proxy`）。

**验证 LLM 配置是否生效**：
```bash
grep "LLM gateway config" /Volumes/AIOpsData/logs/ai-ops-agent.log | tail -1
# 期望: api-key=present；若为 MISSING 则变量没传进去
```

---

## 7. 常用验证清单（改完东西后跑一遍）

```bash
# 1) 进程与端口
lsof -nP -iTCP -sTCP:LISTEN | grep -E ':(28080|8080|9200|9090|3000|5601|6550) '

# 2) 健康
curl -s -o /dev/null -w 'order %{http_code}\n' http://127.0.0.1:28080/actuator/health
curl -s -o /dev/null -w 'aiops %{http_code}\n' http://127.0.0.1:8080/actuator/health
curl -s http://127.0.0.1:9200/_cluster/health
curl -s -o /dev/null -w 'prom %{http_code}\n' http://127.0.0.1:9090/-/ready

# 3) Prometheus targets 是否全 up
curl -s 'http://127.0.0.1:9090/api/v1/targets?state=active' | python3 -c "
import sys,json
for t in json.load(sys.stdin)['data']['activeTargets']:
    print(t['labels'].get('job'), t['health'])"

# 4) ES 索引与条数
curl -s 'http://127.0.0.1:9200/_cat/indices/order-*?h=index,docs.count&s=index'

# 5) 工具注册情况
curl -s http://127.0.0.1:8080/api/ops/tools

# 6) 一键状态
cd /Users/xieliang/Documents/ai-ops-agent/local-dev && ./start-all.sh --status
```

---

## 8. 常见故障速查（详见 TROUBLESHOOTING.md）

| 现象 | 首选排查 |
|---|---|
| 容器显示 `exited`（es/prometheus/grafana/kibana） | 掉盘或 compose stop 留下手动停止标记 → 直接重跑 `./start-all.sh`（已含 `--force-recreate` + 强制 start 兜底） |
| 启动卡在第 3 步 / k3d 集群不可用 | 查 `k3d cluster list`，必要时 `k3d cluster start aiops`；脚本已改为失败即报错 |
| kill 28080 进程后自动复活 | launchd `KeepAlive`，要停用 `launchctl bootout gui/$(id -u)/com.togic.ticket-order` |
| AI 查日志 0 命中 | `term` 查 text 字段必须打 `.keyword`；`logType` 要传 |
| AI 诊断 500 / 超时 | 查 `LLM_API_KEY` 是否 present；单问题 60-95s 正常，多问题可能超网关超时 |
| Filebeat 反复退出 | 不要删 `filebeat.lock`；看 `~/opt/filebeat-data/logs/filebeat` |

---

## 9. 已知限制（写文档时点）

1. `get_k8s_pod_status` 工具在 `OpsAiTools.java` 中**已注释停用**（k8s token 文件存在但工具未注册）。
2. 多问题综合诊断（一次问 3 个问题）会超时：模型网关单次 20-40s，累计超 HTTP 客户端超时。单问题可完成（67-95s）。
3. `@Authentication` 在 order-standalone 的 `/api/order/condition` 仍是注释状态（未登录可查订单数据，演示环境有意保留）。
4. 外接盘 `/Volumes/AIOpsData` 在合盖睡眠后可能掉盘，导致 Docker 虚拟磁盘只读、容器全停。`start-all.sh` 已带自愈（重挂卷 → 重启引擎 → 写探测 → 重建容器）。
5. 索引保留：ILM `order-logs-policy`（hot rollover 1d/5gb → warm 2d → delete 7d）已配置并绑定 `order-*`。

---

## 10. 文档索引

| 文档 | 什么时候看 |
|---|---|
| `docs/LOGS-AND-ES.md` | 查日志、改日志格式、查 ES 索引/字段/ILM/Filebeat 配置 |
| `docs/METRICS-AND-PROMETHEUS.md` | 查指标、加 job、写 PromQL |
| `docs/AI-TOOLS-AND-API.md` | 调诊断接口、改工具、看业务码约定 |
| `docs/TROUBLESHOOTING.md` | 环境异常、容器 exited、进程复活、掉盘 |
| `OBSERVABILITY.md` | 接入细节（历史文档，部分结论已被新文档修正） |
| `INSTALL-LOG.md` | 完整踩坑记录（排查冷门问题时全文搜索） |
| `../README.md` | 应用配置、环境变量全集 |
