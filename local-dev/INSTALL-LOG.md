# AI Ops Agent 本地轻量环境 — 安装与复现记录

> 记录时间：2026-12-11
> 目标：在本机（macOS 15.4 / Apple Silicon / 16GB RAM）搭一套可用的只读运维数据源，让 `ai-ops-agent` 能真实调用 Prometheus、Elasticsearch、Kubernetes 三个工具。
> 本文件按"可照抄复现"的标准写：每条命令、每个坑、每个坑的解法都在。

---

## 0. 最终架构

```
                        ┌──────────────────────────────┐
                        │  ai-ops-agent (Java 21)      │
                        │  localhost:8080              │
                        └──────┬───────────┬───────────┘
                               │           │
             ┌─────────────────┘           └──────────────┐
             ▼                                            ▼
   ┌──────────────────┐                        ┌────────────────────┐
   │ Prometheus 3.1.0 │◄──────scrape───────────│ /actuator/prometheus│
   │ localhost:9090   │                        │ (micrometer)        │
   └──┬────────────┬──┘                        └────────────────────┘
      │ TSDB       │ PromQL
      ▼            ▼
┌──────────────┐ ┌──────────────────┐
│ Grafana 11.3 │ │ Elasticsearch    │   ┌──────────────────────┐
│ :3000        │ │ 8.15.3 :9200     │   │ k3d 集群 "aiops"     │
│ 免登录       │ │ data stream      │   │ k3s v1.31.5          │
└──────────────┘ │ logs-demo        │   │ API :6550            │
                 └────────┬─────────┘   │ SA ai-ops-reader     │
                          │ REST        └──────────────────────┘
                          ▼
                 ┌──────────────────┐   ┌──────────────────────┐
                 │ Kibana 8.15.3    │   │ 外接盘 APFS 镜像     │
                 │ :5601            │   │ /Volumes/AIOpsData   │
                 │ 视图 logs-*      │   │ 300GB，承载全部数据  │
                 └──────────────────┘   └──────────────────────┘
```

三个组件全部是**只读数据源**，项目本身不依赖它们的启动顺序，工具调用时才连接。

---

## 1. 环境基线（安装前实测）

| 项 | 值 |
|---|---|
| 机型 | macOS 15.4，arm64（Apple Silicon） |
| 内存 | 16 GB |
| 内置盘 | 228 GB，**已用 197 GB，可用仅 11.6 GB（95%）** |
| 外接盘 | `/Volumes/HIKSEMI` 954 GB，可用 590 GB，**文件系统 ExFAT** |
| 已装 | JDK 21.0.11、Maven 3.8.4、Docker Desktop 29.7.2（未启动）、kubectl（`~/.docker/bin/kubectl`） |
| 未装 | Prometheus、Elasticsearch、k3d、Kibana |

**关键判断**：内置盘 11.6 GB 装不下三件套（需 7–8 GB，装完只剩 3–4 GB，macOS 会开始告警、Docker VM 扩容失败）。外接盘空间充足，但 ExFAT 不能直接给 Docker / Lucene / Prometheus 用。

---

## 2. 核心决策（先看这段，能省你半天）

| 决策 | 选择 | 理由 |
|---|---|---|
| 外接盘怎么用 | 在 ExFAT 上建 **APFS 稀疏镜像**（`AIOpsData.sparsebundle`，300 GB） | ExFAT 不支持 POSIX 权限、文件锁、硬链接。ES 的 Lucene 锁、Prometheus 的 TSDB 锁会直接报错。稀疏镜像对外是标准 APFS 卷，对内只占实际写入的空间 |
| Kubernetes 用什么 | **k3d**（k3s in Docker） | Docker Desktop 内置 K8s 实测卡死在 `starting`（见问题 5），k3d 一条命令可控可删 |
| Elasticsearch 装不装真的 | **装真的**（8.15.3，单节点，1g 堆） | 有外接盘后磁盘不再是瓶颈，真 ES 比 mock 有价值 |
| Prometheus 怎么装 | **Docker 容器**（prom/prometheus:v3.1.0） | brew 在本机沙箱内跑不起来（见问题 1）；容器可绑定外接卷做数据目录 |
| Docker 虚拟磁盘放哪 | **搬到外接 APFS 卷 + 符号链接** | 原 Docker.raw 涨到 12 GB，内盘只剩 5 GB。搬走后内盘回收 12 GB |
| Kibana | **装**（8.15.3，1g 堆） | 应用只走 `_search` API，但排障时需要人工翻日志。ES 已有数据，Kibana 边际成本约 1.3 GB 内存 |
| Grafana | **装**（11.3.0） | 数据源 + 面板全自动 provision，开箱即用。容器仅 ~250 MB 内存 |

---

## 3. 存储布局

```
/Volumes/HIKSEMI/AIOpsData.sparsebundle      ← 163 GB（APFS 稀疏镜像，300 GB 容量）
└── /Volumes/AIOpsData                        ← 挂载点
    ├── docker/Docker.raw        12 GB 实际   ← Docker VM 磁盘（软链自内置盘）
    ├── es-data/                 252 KB      ← Elasticsearch 数据目录
    ├── prometheus-data/         376 KB      ← Prometheus TSDB
    ├── grafana-data/                        ← Grafana 状态（用户、偏好、快照）
    ├── logs/                                ← 应用日志（logback 写入）
    ├── k3d-storage/                         ← k3d local-path PV 落盘目录
    ├── kubeconfig-aiops                     ← k3d 的 kubeconfig
    ├── k8s-token                            ← ServiceAccount token（1 年）
    ├── k8s-ca.crt                           ← 集群 CA
    └── bin/                                 ← 备用二进制目录
```

内置盘上的软链：
```
~/Library/Containers/com.docker.docker/Data/vms/0/data/Docker.raw
  → /Volumes/AIOpsData/docker/Docker.raw
```

---

## 4. 分步安装

### 4.1 清理空间

```bash
# 删除 Docker 旧安装包残留（2.1 GB，纯垃圾）
trash ~/Library/Application\ Support/com.docker.install
```

结果：可用空间 11.6 GB → 13.8 GB。

> 未动的部分：`~/.m2`（3.6 GB，构建要用）、`~/Library/Caches`、`~/Downloads`、`~/Documents`。
> 最大的一块是 `~/Library/Containers/com.apple.mediaanalysisd`（**55 GB**，照片分析缓存），
> 删了系统会重建但会触发整库重新分析（CPU 长时间跑满），本次没动，需要时再单独处理。

### 4.2 在外接盘创建 APFS 稀疏镜像

```bash
cd /Volumes/HIKSEMI
hdiutil create -type SPARSEBUNDLE -fs APFS -size 300g -volname AIOpsData AIOpsData.sparsebundle
hdiutil attach /Volumes/HIKSEMI/AIOpsData.sparsebundle
df -h /Volumes/AIOpsData     # 应看到 300Gi
```

> ⚠️ `hdiutil` **没有** `-bandsize` 参数（这是 zfs/其他工具的写法），加了会报 `unknown option`。
> 需要调 band 大小用 `-imagekey sparse-band-size=...`。

### 4.3 准备目录

```bash
mkdir -p /Volumes/AIOpsData/{bin,prometheus-data,es-data,k3d-storage}
chmod 777 /Volumes/AIOpsData/es-data    # ES 容器内 uid 1000 要能写
```

### 4.4 给应用补 Prometheus 指标依赖（必须，否则工具拿不到数据）

`pom.xml` 原来只有 `spring-boot-starter-actuator`，没有注册表实现，`/actuator/prometheus` 是 404/500。补：

```xml
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

```bash
cd /Users/xieliang/Documents/ai-ops-agent
mvn -q -DskipTests package
curl -s http://localhost:8080/actuator/prometheus | head   # 应有 177 行指标
```

### 4.5 Prometheus

`local-dev/prometheus.yml`（关键：`scrape_protocols` + 抓取时注入 `application` 标签）：

```yaml
global:
  scrape_interval: 15s
scrape_configs:
  - job_name: aiops-gateway
    metrics_path: /actuator/prometheus
    scrape_protocols: [PrometheusText0.0.4]   # 不加会 500，见问题 10
    static_configs:
      - targets: ['host.docker.internal:8080']
        labels: { application: gateway, environment: dev }
  # auth-service / video-list 同样三条，指向同一目标，仅标签不同（演示用）
```

```bash
cd /Users/xieliang/Documents/ai-ops-agent/local-dev
docker compose up -d prometheus
curl -s 'http://localhost:9090/api/v1/targets' | python3 -m json.tool | grep health
```

> 容器以 `user: "501:20"`（宿主用户）运行，否则写不进 APFS 挂载目录。

### 4.6 Elasticsearch

`docker-compose.yml` 关键配置：

```yaml
  elasticsearch:
    image: elasticsearch:8.15.3
    environment:
      - discovery.type=single-node
      - xpack.security.enabled=false
      - xpack.ml.enabled=false
      - ES_JAVA_OPTS=-Xms1g -Xmx1g
      - bootstrap.memory_lock=true
      - cluster.routing.allocation.disk.threshold_enabled=false   # 必须，见问题 11
    volumes:
      - /Volumes/AIOpsData/es-data:/usr/share/elasticsearch/data
```

```bash
docker compose up -d elasticsearch
curl -s localhost:9200/_cluster/health?pretty   # status: yellow（单节点正常）
```

### 4.7 Kubernetes（k3d）

```bash
# 下载（arm64）
curl -sSL -o /tmp/k3d https://github.com/k3d-io/k3d/releases/download/v5.8.3/k3d-darwin-arm64
chmod +x /tmp/k3d

/tmp/k3d cluster create aiops \
  --api-port 6550 \
  --agents 0 \
  --k3s-arg "--disable=traefik@server:0" \
  --volume /Volumes/AIOpsData/k3d-storage:/var/lib/rancher/k3s/storage@all \
  --wait

# kubeconfig 写到外接卷（~/.kube 被沙箱拒绝写入，见问题 6）
export KUBECONFIG=/Volumes/AIOpsData/kubeconfig-aiops
/tmp/k3d kubeconfig get aiops > $KUBECONFIG && chmod 600 $KUBECONFIG
kubectl get nodes        # k3d-aiops-server-0 Ready
```

只读 ServiceAccount + RBAC（对应 README 第 8 节）：

```bash
kubectl create serviceaccount ai-ops-reader -n default
kubectl apply -f - <<'EOF'
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata: { name: ai-ops-reader, namespace: default }
rules:
  - apiGroups: [""]
    resources: ["pods", "events"]
    verbs: ["get", "list"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata: { name: ai-ops-reader, namespace: default }
subjects: [{ kind: ServiceAccount, name: ai-ops-reader, namespace: default }]
roleRef: { apiGroup: rbac.authorization.k8s.io, kind: Role, name: ai-ops-reader }
EOF

kubectl create token ai-ops-reader -n default --duration=8760h > /Volumes/AIOpsData/k8s-token
kubectl config view --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}' \
  | base64 -d > /Volumes/AIOpsData/k8s-ca.crt

# 去掉 token 尾部换行，否则 HTTP 头非法
printf '%s' "$(cat /Volumes/AIOpsData/k8s-token)" > /tmp/t && mv /tmp/t /Volumes/AIOpsData/k8s-token
```

验证（模拟应用调用）：

```bash
curl -s --cacert /Volumes/AIOpsData/k8s-ca.crt \
  -H "Authorization: Bearer $(cat /Volumes/AIOpsData/k8s-token)" \
  https://127.0.0.1:6550/api/v1/namespaces/default/pods | head -c 200
```

部署演示负载（`local-dev/k8s-demo.yaml`）：`gateway` 2 副本 nginx:alpine（正常），
`video-list` 用 `nginx:does-not-exist-tag`（故意 `ImagePullBackOff`，给 Agent 一个可诊断的故障）。

```bash
kubectl apply -f local-dev/k8s-demo.yaml
kubectl get pods
# gateway-xxx   1/1 Running
# video-list-yyy 0/1 ImagePullBackOff   ← 预期
```

### 4.8 灌日志数据

```bash
bash local-dev/seed-es.sh
# hits: {'value': 6, ...}  写入 8 条：gateway 超时→连接拒绝→5xx 越限→熔断→降级，video-list OOM
```

> ES 8 内置 `logs-*` 模板会创建 **data stream**，不能 `PUT /logs-demo-000001` 建索引（会 400）。
> 直接 `POST /logs-demo/_doc` 让它自动建流即可。

### 4.9 启动应用

`local-dev/start-app.sh` 已固化全部环境变量，直接跑：

```bash
cd /Users/xieliang/Documents/ai-ops-agent
./local-dev/start-app.sh
```

脚本做的事：注入三个数据源地址、token/CA 路径、服务白名单；
如果 shell 里有 `HTTPS_PROXY`，自动转成 JVM 的 `-Dhttps.proxyHost/Port`（见问题 13）。

### 4.10 Docker 磁盘搬到外接盘

```bash
docker desktop stop
# 稀疏复制（关键：不能直接 cp/mv，245 GB 的表观大小会被实体化）
python3 - <<'PY'
import os
src='/Users/xieliang/Library/Containers/com.docker.docker/Data/vms/0/data/Docker.raw'
dst='/Volumes/AIOpsData/docker/Docker.raw'
size=os.path.getsize(src)
with open(src,'rb',buffering=0) as fi, open(dst,'wb',buffering=0) as fo:
    fo.truncate(size)
    off=0
    while off < size:
        try: ds=os.lseek(fi.fileno(), off, os.SEEK_DATA)
        except OSError: break
        hs=os.lseek(fi.fileno(), ds, os.SEEK_HOLE)
        fi.seek(ds); fo.seek(ds); rem=hs-ds
        while rem>0:
            b=fi.read(min(8<<20, rem))
            if not b: break
            fo.write(b); rem-=len(b)
        off=hs
    fo.flush(); os.fsync(fo.fileno())
PY

D=~/Library/Containers/com.docker.docker/Data/vms/0/data
mv "$D/Docker.raw" "$D/Docker.raw.bak"
ln -s /Volumes/AIOpsData/docker/Docker.raw "$D/Docker.raw"
docker desktop start
docker images          # 镜像、容器、k3d 集群应全部还在
rm -f "$D/Docker.raw.bak"   # 验证无误后删除备份
```

### 4.11 开启 HTTP 直方图桶（P95 的前提）

Actuator 默认只导出 `http_server_requests_seconds_count/_sum/_max`，**没有 `_bucket`**，`histogram_quantile()` 算不出任何东西，Grafana 的 P95 面板会全空。

`src/main/resources/application.yml`：

```yaml
management:
  metrics:
    distribution:
      percentiles-histogram:
        http.server.requests: true   # 生成 _bucket 序列
      slo:
        http.server.requests: 50ms,100ms,200ms,500ms,1s,2s,5s   # 自定义桶边界
```

改完必须重新打包并重启应用：

```bash
mvn -q -DskipTests package
# 停旧进程 → ./local-dev/start-app.sh

# 验证：桶序列存在
curl -s localhost:8080/actuator/prometheus | grep -c http_server_requests_seconds_bucket
# 打点流量后查 P95（应返回非空，实测 21ms 量级）
curl -s -G localhost:9090/api/v1/query --data-urlencode \
 'query=histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{application="gateway"}[5m])))'
```

> 不开 `slo` 边界的话会用 micrometer 默认桶（1ms–10s 的指数分布），对 20ms 量级的延迟分辨率偏低。开了更准。

---

## 5. 遇到的问题与解决方案（踩坑清单）

| # | 现象 | 根因 | 解法 |
|---|---|---|---|
| 1 | `brew install` 报 `sandbox-exec: sandbox_apply: Operation not permitted`，退出 71 | Homebrew 需要 `sandbox-exec`，当前执行环境本身在沙箱内，不允许再嵌套 | 放弃 brew，改用 Docker 镜像 / 直接下二进制 |
| 2 | `curl https://github.com/...` 报 `CONNECT tunnel failed, response 502` | 代理隧道瞬时不可用 | 重试即可；后续优先走 Docker 拉镜像，避免依赖 shell 出网 |
| 3 | 外接盘是 ExFAT，Docker/Lucene 直接挂载会失败 | ExFAT 无 POSIX 权限、无文件锁、无硬链接 | 建 APFS 稀疏镜像（sparsebundle），挂载后当 APFS 卷用 |
| 4 | `hdiutil create -bandsize 128m` 报 `unknown option` | 该参数不存在 | 去掉；需要时用 `-imagekey sparse-band-size=` |
| 5 | Docker Desktop 内置 K8s 卡在 `State: starting` 12 分钟，`kindest/node` 镜像始终未拉取，无报错 | 该组件在代理环境下拉镜像失败且不报错 | 关闭内置 K8s（`settings-store.json` 里 `KubernetesEnabled=false` + 重启 Docker），改用 k3d |
| 6 | k3d 建集群成功但 `WARN failed to create output file '/Users/xieliang/.kube/config': operation not permitted` | 沙箱不允许写 `~/.kube` | `KUBECONFIG=/Volumes/AIOpsData/kubeconfig-aiops`，并 `k3d kubeconfig get aiops >` 导出 |
| 7 | `docker compose up` 报 `mkdir /host_mnt/Volumes/AIOpsData: permission denied` | 镜像卷当时被卸载，目标父目录不存在 | 先 `hdiutil attach` 挂载，再起容器 |
| 8 | 运行中外接 APFS 卷突然消失（`/Volumes/AIOpsData` 不见） | 镜像被卸载（Docker 重启期间掉盘） | `hdiutil attach` 重新挂载，数据未丢；已提供 `mount-data-volume.sh`，**开机必须先跑** |
| 9 | `/actuator/prometheus` 404/500 | `pom.xml` 缺 `micrometer-registry-prometheus` | 补依赖并重新打包 |
| 10 | Prometheus 抓取全部 `down`，`server returned HTTP status 500` | Prometheus 3.x 默认用 OpenMetrics 的 `Accept` 头，Actuator 协商失败抛 `HttpMediaTypeNotAcceptableException`，应用的 `ApiExceptionHandler` 把它包成 500 | 抓取配置加 `scrape_protocols: [PrometheusText0.0.4]` |
| 11 | ES 集群 `red`，5 个分片 unassigned，`can_allocate: no` | `disk_threshold` 判定节点超过 90% 高水位——ES 探到的是 Docker VM 的磁盘而不是外接卷 | 加 `cluster.routing.allocation.disk.threshold_enabled=false` |
| 12 | `PUT /logs-demo-000001` 返回 400 `cannot create index ... matches with template [logs] that creates data streams only` | ES 8 内置 `logs-*` 模板强制 data stream | 不建索引，直接 `POST /logs-demo/_doc` 自动建流 |
| 13 | 诊断接口 502 `LLM_GATEWAY_FAILURE / OpenAIIoException: SSL peer shut down incorrectly` | Java 不读 `http_proxy` 环境变量，直连被拦在 TLS 握手 | `start-app.sh` 里把 `HTTPS_PROXY` 转成 `-Dhttps.proxyHost/-Dhttps.proxyPort` |
| 14 | 诊断接口 502 `UPSTREAM_TOOL_FAILURE`，日志 `Not enough variable values available to expand 'application="gateway"'` | **项目 bug**：PromQL 里的 `{}` 被 Spring 的 URI 模板引擎当占位符 | 改 `PrometheusMetricsTool.queryRange`：`URLEncoder` 编码后 `URI.create()` 传入，不再走 `queryParam` |
| 15 | 内盘可用从 13.8 GB 掉到 5.1 GB | Docker.raw 涨到 12 GB + k3s 容器层 | 见 4.10，搬到外接卷 |
| 16 | `dd if=~/Library/.../Docker.raw` 报 `No such file or directory` | `dd` 的 `if=` 里 `~` 未展开（文件其实存在） | 用绝对路径 / Python 处理 |
| 17 | `seed-es.sh` 报 `NameError: name 'ts' is not defined` | 时间戳生成把 shell 变量塞进 python f-string | 改为 `python3 -c "...fromtimestamp($ts/1000)..."` |
| 18 | ES 数据目录容器内写入失败 | 容器内 uid 1000，宿主目录属主是当前用户 | `chmod 777 /Volumes/AIOpsData/es-data` |
| 19 | `docker pull` 全部超时，`registry-1.docker.io` 与 `docker.elastic.co` 均不可达；**容器内 HTTP/HTTPS 完全断网**（阿里云镜像站也失败），但容器能访问 `host.docker.internal` | Docker Desktop 的 VM 网络失效（宿主侧 `curl` 正常，说明是 VM NAT/DNS 问题） | 重启 Docker Desktop **无效**。改为宿主侧用 Python 脚本直连 Registry API 下载 blob，再 `docker load` 导入。脚本 `/tmp/oci_pull.py`（临时工具，未入库） |
| 20 | `docker load -i grafana.tar` 报 `invalid tar header` / 无镜像 | 脚本第一版打的是 **OCI layout** 格式，`docker load` 只认 `docker save` 格式 | 改为生成 `manifest.json` + `repositories` + 层 tar 的 Docker save 结构 |
| 21 | 脚本下载 `docker.elastic.co` 的 blob 返回 401 | urllib 默认 UA 被 Elastic 的 auth 服务拒绝（`curl` 带任意 UA 都正常） | 请求头显式加 `User-Agent: docker/29.7.2` |
| 22 | Grafana P95 面板空白，`http_server_requests_seconds_bucket` 指标不存在 | Actuator 默认只导出 `_count`/`_sum`/`_max`，**不导出直方图桶** | `application.yml` 加 `management.metrics.distribution.percentiles-histogram.http.server.requests: true` |
| 23 | Kibana 镜像导入后 compose 起不来（镜像名不匹配） | 从 Registry 直接下载时按仓库名保存为 `kibana/kibana:8.15.3` | `docker tag kibana/kibana:8.15.3 docker.elastic.co/kibana/kibana:8.15.3` |
| 24 | **Grafana 打不开**：根路径 302 跳 `/login`，`admin/admin` 登录返回 500，容器内 `ls /var/lib/grafana` 报 `Operation not permitted`；随后 `docker compose restart` 报 `read-only file system` | **外接卷运行中掉盘**。Docker VM 磁盘就在这块卷上，掉盘后内核把 Docker 的文件系统 remount 成只读，所有容器的挂载点失效。此时卷已不在 `mount` 里，`/Volumes/AIOpsData` 整个目录消失 | ① `./mount-data-volume.sh` 重新挂载；② **必须重启 Docker Desktop**（`docker desktop stop` → `open -a Docker`），否则只读状态不解除；③ 容器起来后应用要单独重启。已把这套自愈逻辑写进 `start-all.sh`（检测卷重挂 / 磁盘只读，自动重启引擎） |
| 25 | **`start-all.sh` 第一步就挂**：`✗ 挂载失败：/Volumes/HIKSEMI/AIOpsData.sparsebundle`，但外接盘和 sparsebundle 都在 | 同一个 sparsebundle 被 **attach 了两次**，且两个实例都处于「已 attach 未挂载」的僵尸态（`diskutil info` 显示 `Mounted: No`）。脚本的重复检测只 grep `mount` 输出，看不到未挂载的实例；`hdiutil attach` 因镜像已被占用而失败 | 脚本改为用 `hdiutil info` 统计 attach 次数：`attach > 0 且挂载 = 0`（僵尸态）或 `attach > 1`（重复）时，先 `hdiutil detach` 全部实例（失败则 `-force`），再重新 attach 一次。手工修法：`hdiutil info \| grep -A5 AIOpsData` 找到 `/dev/diskN`，逐个 `hdiutil detach /dev/diskN` |
| 26 | **`start-app.sh` 静默退出**，退出码 0、无任何输出、612ms 就结束 | `set -euo pipefail` 下 `OLD_PID=$(lsof ... \| awk ...)`，8080 空闲时 `lsof` 返回 **1**，`pipefail` 让整条管道失败，命令替换赋值失败直接触发 `set -e` 终止脚本 | 命令替换尾部加 `\|\| true`。**这是 `set -e` + `pipefail` 的通用陷阱**：任何"查不到就返回非 0"的探测命令（`lsof`、`grep`、`pgrep`）放在 `$(...)` 里都必须兜底 |
| 27 | 应用 `health` 是 UP，但日志文件停在几小时前不更新；重启时新进程报 `Web server failed to start. Port 8080 was already in use` | ① 掉盘期间旧进程的日志文件句柄失效，还在往已删除的 inode 写；② `start-app.sh` 直接 `exec java`，**没有端口占用检查**，`start-all.sh` 又因 PID 文件陈旧误判"没在跑" | ① `start-app.sh` 启动前用 `lsof` 查端口，有占用先 `SIGTERM`（等 20s）再 `SIGKILL`；② `start-app.sh` 启动时写 PID 文件（`exec` 保留 shell PID，所以 `$$` 就是 java 进程号），与 `start-all.sh` 的 PID 文件对齐 |

---

## 6. 验证清单（照这个顺序查）

```bash
# 1 应用
curl -s localhost:8080/actuator/health                       # {"status":"UP"}
curl -s localhost:8080/api/ops/tools | python3 -m json.tool   # 3 个 READ_ONLY 工具

# 2 Prometheus
curl -s localhost:9090/api/v1/targets | python3 -c \
 'import json,sys;[print(t["labels"]["job"],t["health"]) for t in json.load(sys.stdin)["data"]["activeTargets"]]'
# 三个 job 全部 up

# 3 Elasticsearch
curl -s localhost:9200/_cluster/health?pretty | head -3       # status: yellow
curl -s "localhost:9200/logs-*/_count"                        # count: 8

# 4 Kubernetes
KUBECONFIG=/Volumes/AIOpsData/kubeconfig-aiops kubectl get pods
# gateway 1/1 Running ×2；video-list 0/1 ImagePullBackOff ×2（预期故障）

# 5 可观测性 UI
curl -s localhost:3000/api/health                             # {"database":"ok",...}
curl -s localhost:5601/api/status | python3 -c \
 'import json,sys;print(json.load(sys.stdin)["status"]["overall"]["level"])'   # available

# 6 端到端
curl -s -X POST localhost:8080/api/ops/agent/diagnose \
  -H 'Content-Type: application/json' \
  -d '{"serviceName":"gateway","question":"分析 gateway 最近半小时错误率，结合日志和 Pod 状态定位原因","lookbackMinutes":30}' \
  | python3 -c 'import json,sys;print(json.load(sys.stdin)["answer"][:800])'
```

期望输出（实测）：报告能指出 `video-list` 因 `nginx:does-not-exist-tag` 触发 `ImagePullBackOff`，
gateway 因上游无可用端点产生连接拒绝/超时 → 5xx 越限 12.4% → 熔断打开 → 降级兜底；
并主动指出「Prometheus 5xx 指标为 0 与日志矛盾」「p95 系列为空」这类数据缺口。

---

## 7. 日常启停

### 一键启动（推荐）

```bash
cd /Users/xieliang/Documents/ai-ops-agent/local-dev

./start-all.sh              # 后台启动全部：挂卷 → Docker → k3d → 容器 → K8s 资源 → 日志 → 应用
./start-all.sh --status     # 只看状态
./start-all.sh --stop       # 停止应用与容器（数据卷保持挂载）
./start-all.sh --restart    # 强制重启应用
./start-all.sh --rebuild    # 先 mvn package 再启动
./start-all.sh --seed       # 强制重写演示日志
./start-all.sh --foreground # 前台运行应用（Ctrl+C 退出）
```

`start-all.sh` 的 10 个步骤全部幂等，重复执行不会产生副作用：

| 步骤 | 动作 | 失败处理 |
|---|---|---|
| 1 | 挂载 `AIOpsData.sparsebundle` | 外接盘未插 / 镜像缺失直接报错退出 |
| 2 | 启动 Docker Desktop；**检测磁盘只读 / 卷重挂并自动重启引擎** | 最多等 15 分钟 |
| 3 | 确保 k3d 集群 `aiops` 存在 | 不存在则创建（含 6550 API 端口） |
| 4 | 刷新 SA token / CA | 旧 token 有效则跳过，401 才重签 |
| 5 | `docker compose up -d prometheus elasticsearch grafana kibana` | 失败即退出 |
| 6 | 等 ES / Prometheus 就绪 | ES 最多等 180 秒，超时只告警 |
| 7 | `kubectl apply k8s-demo.yaml` | 失败只告警 |
| 8 | ES 无数据时灌演示日志 | 已有数据跳过 |
| 9 | 检查 jar，缺失则 `mvn package` | 构建失败即退出 |
| 10 | 启动应用 + 健康检查 | 未就绪打印日志尾部 |

**额外保护**：脚本会检测数据卷的异常挂载状态，两种情况都会自动修复：

| 异常 | 判定 | 后果（不修的话） |
|---|---|---|
| 重复挂载 | `hdiutil info` 里该镜像 attach 次数 > 1 | 两个 APFS 容器同时写同一镜像，随时写坏 Docker 磁盘和 ES 数据 |
| 僵尸实例 | attach 次数 > 0，但 `mount` 里没有 `/Volumes/AIOpsData` | `hdiutil attach` 报「资源忙」直接失败，脚本第一步就退出 |

判定必须用 `hdiutil info`——`mount` 输出里根本看不到未挂载的实例，这是最初的漏洞。修复动作是 `hdiutil detach` 全部实例（普通卸载失败则 `-force`），确认清零后重新 attach 一次。

**掉盘自愈**：外接卷掉盘后，Docker 的文件系统会被 remount 成只读，容器还显示 `Up` 但完全不能用。脚本会做两件事——① 发现卷是本次刚挂载的，或 ② `docker create` 报 `read-only file system`，就自动 `docker desktop stop` + 重启，让 Docker 重新打开 `Docker.raw`。**遇到 UI 打不开、容器状态诡异，第一反应是跑 `./start-all.sh`，不要手动折腾容器。**

**后台模式的限制**：`nohup` 能让应用在关闭终端后继续运行，但在 IDE 内置终端、CI、AI 沙箱这类会回收子进程的环境里不成立。这些场景用 `--foreground`。

### 手动分步启动（排障时用）

```bash
# 开机 / 拔插外接盘后，第一步永远是它
./local-dev/mount-data-volume.sh

# 启动
docker desktop start
cd local-dev && docker compose up -d          # prometheus + elasticsearch + grafana + kibana
/Volumes/AIOpsData/bin/k3d cluster start aiops
cd .. && ./local-dev/start-app.sh

# 停止
cd local-dev && docker compose stop
/Volumes/AIOpsData/bin/k3d cluster stop aiops
docker desktop stop
```

> k3d 二进制已固化到 `/Volumes/AIOpsData/bin/k3d`，不要再用 `/tmp/k3d`（重启即失效）。

---

## 8. 日志输出

### 落盘位置

日志由 `src/main/resources/logback-spring.xml` 统一管理，目录取 `ops.logging.dir`（环境变量 `AIOPS_LOG_DIR`）：

| 场景 | 目录 |
|---|---|
| `start-all.sh` 启动 | `/Volumes/AIOpsData/logs`（外接盘，不占内置盘） |
| `start-app.sh` 直接启动 | 同上；卷未挂载时退回项目内 `./logs` |
| 打好的 jar 单独跑 | `./logs` |

目录下会有三个文件：

| 文件 | 内容 | 滚动策略 |
|---|---|---|
| `ai-ops-agent.log` | 全量日志，INFO 及以上 | 50MB/文件，按天归档 gzip，保留 30 天，上限 2GB |
| `ai-ops-agent-error.log` | 仅 ERROR，快速定位故障 | 20MB/文件，保留 60 天，上限 500MB |
| `console.log` | 进程 stdout/stderr 原始输出（由 `start-all.sh` 重定向） | 每次启动清空 |

归档落在 `<日志目录>/archive/`，首次滚动时才创建。

### 日志格式

```
2026-12-11 15:00:16.284 INFO  [ops-tool-66] [ac3b811c-ee0f-4443-b447-cc3b7f2d23b9] c.e.a.tool.impl.PrometheusMetricsTool - Prometheus query done: ...
```

四个关键字段：时间、级别、线程、**任务 ID**。任务 ID 来自 SLF4J MDC，一次诊断请求产生的所有日志——包括线程池里的工具日志——都带同一个 ID，直接 `grep <taskId>` 就能把整条链路捞出来：

```bash
grep ac3b811c-ee0f-4443-b447-cc3b7f2d23b9 /Volumes/AIOpsData/logs/ai-ops-agent.log
```

### 关键埋点

| 位置 | 级别 | 记录内容 |
|---|---|---|
| `AgentExecutor` | INFO | 请求受理（服务/回溯窗口/租户/用户/环境/namespace）、完成（耗时、回答长度）、失败（耗时、异常类型） |
| `AgentExecutor` | WARN | 模型返回空回答、lookback 越界 |
| `ToolExecutor` | INFO | 工具开始（入参）、成功（耗时、结果字段数） |
| `ToolExecutor` | WARN/ERROR | 权限拒绝、超时、执行失败、线程池饱和、非只读工具拦截 |
| `ToolRegistry` | INFO | 启动时注册的工具清单 |
| `PrometheusMetricsTool` | INFO/WARN | 查询耗时与各指标序列数；**全空序列单独 WARN**（数据缺口不能被误判成正常） |
| `ElasticsearchLogsTool` | INFO/WARN | 索引、关键词、命中条数；0 命中 WARN |
| `KubernetesPodsTool` | INFO/WARN | Pod/Event 数量；**非 Running 或容器未就绪的 Pod 单独 WARN 点名** |
| `ApiExceptionHandler` | WARN/ERROR | 参数校验、越权、上游失败、模型网关失败、兜底异常 |

### 调级别

默认 `com.example.aiops` 是 INFO。要看工具入参细节：

```bash
# 方式一：环境变量
export LOGGING_LEVEL_COM_EXAMPLE_AIOPS=DEBUG

# 方式二：application.yml 的 logging.level 改掉

# 方式三：加 --spring.profiles.active=dev，logback-spring.xml 里有 dev 分支直接放开 DEBUG
```

三方库已压噪（`reactor.netty`、`org.apache.http`、`actuator` 等设为 WARN），避免刷屏。

### 异步与可靠性

文件 appender 全部套 `AsyncAppender`（队列 2048 / 512），USB 外接盘抖动不阻塞业务线程。`discardingThreshold=0` + `neverBlock=false`：队列满时阻塞而不是丢日志——运维审计日志丢一条，事后就说不清发生了什么。

---

## 9. 可观测性 UI（Grafana + Kibana）

两个 UI 都**不需要手工配置**，容器起来即用。

### 访问入口

| UI | 地址 | 账号 | 用途 |
|---|---|---|---|
| Grafana | http://localhost:3000 | 免登录（匿名 Admin）；账号 `admin` / `admin` | 指标看板、PromQL 探索 |
| Kibana | http://localhost:5601 | 无（安全功能关闭） | 日志检索、Discover |

### Grafana：全自动 provision

配置全在 `local-dev/grafana/`，容器启动时读取，**改完重启容器生效**：

```
grafana/
├── provisioning/
│   ├── datasources/prometheus.yml   ← 数据源，uid 固定为 prometheus
│   └── dashboards/default.yml       ← 面板自动加载（目录：AI Ops）
└── dashboards/
    ├── aiops-overview.json          ← 服务总览（8 面板）
    └── jvm-monitor.json             ← JVM 专项监控（17 面板）
```

预置面板「AI Ops Overview」（8 个图，4 stat + 4 timeseries）：

| 面板 | 类型 | 查询要点 |
|---|---|---|
| 请求速率 | stat | `sum(rate(http_server_requests_seconds_count{application="$application"}[5m]))` |
| 5xx 速率 | stat | 同维度加 `status=~"5.."`，红黄阈值 1% / 5% |
| P95 延迟 | stat | `histogram_quantile(0.95, sum by (le) (..._bucket))`，**依赖直方图桶**（见 4.11） |
| JVM 堆使用 | stat | `jvm_memory_used_bytes{area="heap"}` 求和 |
| 请求速率（按 URI） | timeseries | `sum by (uri)` |
| 5xx 错误速率（按状态码） | timeseries | `sum by (status)` |
| P95 延迟（按 URI） | timeseries | `histogram_quantile` + `sum by (le, uri)` |
| JVM 堆内存（按区域） | timeseries | `jvm_memory_used_bytes` 按 `area` / `id` 拆 |

顶部变量 `application` 可在 `gateway` / `auth-service` / `video-list` 间切换（对应 Prometheus 的三个 job 标签）。

> **数据源 uid 是硬编码的 `prometheus`**，面板 JSON 里的 `datasource.uid` 直接引用它。改 uid 会同时打散所有面板。

### JVM Monitor：17 个面板，每个对应一类可诊断的故障

地址 `http://localhost:3000/d/jvm-monitor`。设计原则：**不做"看着好看但诊断不出问题"的图**，每块面板都必须能回答一个具体的故障假设。

| # | 面板 | 类型 | 诊断什么 |
|---|---|---|---|
| 1 | 堆使用率 | stat | 会不会 OOM。>85% 且 GC 后不回落 = 泄漏或堆不足 |
| 2 | GC 开销 | stat | JVM 花在 GC 上的时间占比。>5% 开始抢业务 CPU，>15% 基本不可用 |
| 3 | GC 最大暂停 | stat | 单次最长停顿。用最大值不用均值——均值会掩盖长尾 |
| 4 | 活跃线程 | stat | 单调查涨 = 线程泄漏 |
| 5 | 堆内存分区 | timeseries | Eden/Survivor/Old 分别的走势 |
| 6 | 堆使用率趋势 | timeseries | 带 70%/85% 阈值线，看 GC 后的**谷底**是否逐轮抬高 |
| 7 | GC 次数速率 | timeseries | 按代际分组。Old/Full GC 出现任何非零都要警觉 |
| 8 | GC 耗时速率 | timeseries | 每秒花在 GC 的秒数，看停顿集中在哪一代 |
| 9 | 分配速率与晋升速率 | timeseries | **早期预警**。晋升突然抬升 = 对象存活变长（缓存没上限、连接没释放） |
| 10 | 非堆内存 | timeseries | Metaspace 单调上涨 = 类加载泄漏 |
| 11 | GC 后存活 vs 堆上限 | timeseries | **泄漏检测核心图**。存活线逼近上限 = 迟早 OOM |
| 12 | 线程状态分布 | timeseries（堆叠） | **blocked 持续 >0 = 死锁/锁竞争** |
| 13 | 线程数趋势 | timeseries | 存活/守护/峰值三条线 |
| 14 | CPU 使用率 | timeseries | 进程 vs 系统。CPU 高 + GC 高 = 在回收垃圾，不是业务忙 |
| 15 | 类加载 | timeseries | 总数稳定后仍有加载速率 = 在反复生成类 |
| 16 | 直接内存缓冲 | timeseries | **OOM: Direct buffer memory 就是它爆的，堆监控看不出来** |
| 17 | 文件句柄 | timeseries | 逼近上限报 Too many open files，容易误判成网络问题 |

**踩过的三个坑（写面板时踩的，不是猜的）**：

1. **`jvm_memory_max_bytes{id="G1 Eden Space"}` 是 `-1`**。G1 的 Eden/Survivor 是动态的，没有固定上限。直接拿它算使用率会画出负值。堆上限必须用 `jvm_gc_max_data_size_bytes`。
2. **GC 暂停没有直方图桶**，`histogram_quantile` 算不出 P99。只能用 `jvm_gc_pause_seconds_max`（滑动窗口最大值）和 `sum/count` 求均值。
3. **`jvm_gc_live_data_size_bytes` 在 G1 下恒为 0**。它是"上次 Full GC 后的老年代存活量"，不做 Full GC 就不更新。泄漏检测要用 `jvm_memory_used_after_last_gc_bytes`。

**两个查询写法上的坑**：

- **除零会返回 `inf`**：`sum(rate(_sum)) / sum(rate(_count))` 在 5 分钟内没有 GC 时，分子有浮点残留（~4e-06）、分母为 0 → `inf`。`(a/b > 0)` 这种写法拦不住，因为 `inf > 0` 为真。要么把过滤加在分母上 `a / (b > 0)`，要么干脆改用 `_max` gauge。
- **三个 job 打同一实例会导致重影**：`aiops-gateway` / `aiops-auth-service` / `aiops-video-list` 指向同一个 `host.docker.internal:8080`，同一份数据被贴三个 `application` 标签。变量选 All 时每个时序图会出现 3 条完全重合的线。所有时序查询统一加 `max by (<关键标签>)` 聚合去重。

**与 AI 诊断的联动（当前是断的，见第 10 节限制 11）**：

面板只能"发现"，不能"解释"。理论上发现异常后可以调：

```bash
curl -X POST localhost:8080/api/ops/agent/diagnose \
  -H 'Content-Type: application/json' \
  -d '{"serviceName":"gateway","question":"GC 开销持续 30%，堆使用率 88%，帮我定位原因","lookbackMinutes":30}'
```

但**现在这条路走不通**——Agent 的 `query_service_metrics` 工具只查 4 条写死的 PromQL（请求速率、5xx、P95、堆用量），拿不到 GC 次数/耗时、线程数、Metaspace。要打通必须给工具加查询，见第 10 节。

### Kibana：只有一个数据视图

启动后用 API 建了数据视图 `logs-*`（显示名「应用日志」，时间字段 `@timestamp`）。直接在 **Discover** 里就能查。

```bash
# 重建数据视图（如果被删了）
curl -X POST "localhost:5601/api/data_views/data_view" \
  -H 'kbn-xsrf: true' -H 'Content-Type: application/json' \
  -d '{"data_view":{"title":"logs-*","name":"应用日志","timeFieldName":"@timestamp"}}'
```

Kibana 是**手工建视图**，不是 provision 的——容器重建后视图仍在（存在 ES 的 `.kibana` 索引里），但清空 ES 数据就会丢。

### 为什么 Kibana 装了

原决策是"不装，白占 1.5 GB"。改主意的原因：ES 里已经有演示日志，而排障时要看的是 `message` 字段原文和 `@timestamp` 分布，用 `curl` 查 `_search` 拼 DSL 效率太低。实测内存增量 1.3 GB，Docker VM 8.3 GB 有余量。

---

## 10. 已知限制

1. **外接盘是单点，而且会自己掉盘**：Docker 虚拟磁盘、ES 数据、k3d PV 全在这块 USB 盘上。实测运行中会突然卸载，后果不是"数据没了"而是更麻烦的**Docker 文件系统变只读**——容器还显示 Up，但所有写入失败、挂载点失效、UI 打不开。恢复要三步：重挂卷 → 重启 Docker → 重启应用。`start-all.sh` 已能自动识别并处理。
2. **APFS 稀疏镜像在 ExFAT 上并不真稀疏**：`Docker.raw` 表观 245 GB，实际分配了约 159 GB，容器卷 300 GB 只剩 141 GB。如果 Docker 继续往高地址写，有触顶风险，届时需要 `hdiutil resize -size 600g`。
3. **单节点 ES 是 yellow**：副本无法分配，属正常。生产要多节点。
4. **Prometheus 三个 job 打同一个目标**：`auth-service`/`video-list` 只是标签不同，用于验证服务白名单。真实环境要换成各自的抓取目标。
5. **内置盘仍紧张**：清理后可用 7.4 GB（删了 2.1 GB 垃圾、搬走 12 GB Docker 盘）。真正的大头是 `com.apple.mediaanalysisd` 的 55 GB 照片缓存，未动。
6. **演示负载是假数据**：`video-list` 的故障是人为构造的 `nginx:does-not-exist-tag`，日志由 `seed-es.sh` 写入。
7. **应用仍用 `LocalOpsCallerContextProvider`**：固定 demo 租户和只读权限，没有任何认证。仅供本地开发。
8. **两个 UI 都无认证**：Grafana 开了匿名 Admin，Kibana 关了 xpack.security。`localhost` 以外能访问到就意味着完全敞开。不要在公司内网暴露 3000/5601。
9. **Grafana 面板只有应用自身指标**：`application` 变量切三个服务，实际数据都来自同一个 8080 端点（见第 4 条），所以三个选项的曲线完全一样。
10. **镜像依赖手工导入**：Docker VM 出网失效时，Grafana/Kibana 镜像是宿主侧脚本下载后 `docker load` 进来的。VM 网络不修，以后换版本还得走这条路。`oci_pull.py` 是临时脚本，没入库。
11. **AI 诊断拿不到 JVM 深度指标（重要缺口）**：`PrometheusMetricsTool` 只查 4 条写死的 PromQL——`requestRate`、`fiveXXRate`、`p95LatencySeconds`、`jvmHeapUsedBytes`。JVM Monitor 面板上的 GC 开销、GC 暂停、晋升速率、线程状态、Metaspace **全都不在 Agent 的视野里**。所以现在能出现"面板显示 GC 开销 30%，AI 却说指标正常"这种矛盾结论。补法见下方。
12. **`jvm_gc_overhead` 是 micrometer 的滑动窗口估算**，不是精确的 GC 时间占比。它和 `rate(jvm_gc_pause_seconds_sum)` 会有出入，别拿两个数互相校验。

### 补法：让 AI 能诊断 JVM（约 10 行代码）

改 `src/main/java/com/example/aiops/tool/impl/PrometheusMetricsTool.java` 第 85-88 行附近，在现有 4 条查询后追加：

```java
queries.put("jvmGcOverhead", "max(jvm_gc_overhead{" + selector + "})");
queries.put("jvmGcPauseMaxSeconds",
        "max(jvm_gc_pause_seconds_max{" + selector + "})");
queries.put("jvmGcCountRate",
        "sum by (gc) (rate(jvm_gc_pause_seconds_count{" + selector + "}[5m]))");
queries.put("jvmThreadsLive", "max(jvm_threads_live_threads{" + selector + "})");
queries.put("jvmThreadsBlocked",
        "sum(jvm_threads_states_threads{" + selector + ",state=\"blocked\"})");
queries.put("jvmMetaspaceUsed",
        "sum(jvm_memory_used_bytes{" + selector + ",area=\"nonheap\",id=\"Metaspace\"})");
queries.put("jvmGcPromotedRate",
        "sum(rate(jvm_gc_memory_promoted_bytes_total{" + selector + "}[5m]))");
```

同时要在 `application.yml` 的 `ops.prometheus.*` 里加对应 metric 名配置（或直接写死，看项目风格），并更新系统提示词，明确告诉模型"这些 JVM 指标异常时应该怎么推断"。

**注意**：这会增加每次诊断的 Prometheus 查询次数（从 4 次到 11 次）和 tool 返回体积，token 消耗上升。如果只想保一个，优先加 `jvmGcOverhead` 和 `jvmGcPromotedRate`——这两个对 GC 类故障的诊断价值最高。

---

## 11. 改动清单

| 文件 | 改动 |
|---|---|
| `pom.xml` | 新增 `io.micrometer:micrometer-registry-prometheus` |
| `src/main/resources/logback-spring.xml` | 新增：控制台 + 全量文件 + 仅 ERROR 文件，异步写入，按天/大小滚动，MDC 任务 ID |
| `src/main/resources/application.yml` | 新增 `ops.logging.dir`（`AIOPS_LOG_DIR`）；新增 `management.metrics.distribution.percentiles-histogram.http.server.requests` + SLO 桶边界 |
| `src/main/java/com/example/aiops/util/OpsLogContext.java` | 新增：MDC 绑定/清理/跨线程传递 |
| `src/.../AgentExecutor.java` | 补请求受理、完成耗时、失败日志；绑定 MDC |
| `src/.../tool/ToolExecutor.java` | 补入参/耗时/结果规模日志；向工具线程传递 MDC |
| `src/.../tool/ToolRegistry.java` | 补启动时工具注册清单日志 |
| `src/.../tool/impl/*Tool.java` | 补查询耗时、结果规模、数据缺口与异常 Pod 告警 |
| `.gitignore` | 排除 `logs/` |
| `src/.../PrometheusMetricsTool.java` | 修 PromQL 花括号被 URI 模板解析的 bug（新增 `URI`/`URLEncoder` 导入 + `encode()` 方法） |
| `local-dev/prometheus.yml` | 新增：3 个抓取 job + `scrape_protocols` |
| `local-dev/docker-compose.yml` | 新增：Prometheus + Elasticsearch（含水位关闭、外接卷绑定）+ Grafana + Kibana |
| `local-dev/grafana/provisioning/datasources/prometheus.yml` | 新增：Prometheus 数据源，uid 固定 `prometheus` |
| `local-dev/grafana/provisioning/dashboards/default.yml` | 新增：面板自动加载到「AI Ops」目录 |
| `local-dev/grafana/dashboards/aiops-overview.json` | 新增：8 面板总览看板 + `application` 变量 |
| `local-dev/grafana/dashboards/jvm-monitor.json` | 新增：17 面板 JVM 专项监控（堆/GC/线程/非堆/直接内存/句柄） |
| `local-dev/k8s-demo.yaml` | 新增：gateway / video-list 演示负载 |
| `local-dev/seed-es.sh` | 新增：日志种子脚本（data stream 方式） |
| `local-dev/start-app.sh` | 新增：环境变量 + 代理自动探测；端口占用自动清理（SIGTERM→SIGKILL）；启动时写 PID 文件（`exec` 保留 `$$`） |
| `local-dev/start-all.sh` | 新增：一键启动（10 步幂等流程 + `--status/--stop/--restart/--rebuild/--seed/--foreground`） |
| `local-dev/mount-data-volume.sh` | 新增：外接卷挂载脚本 |
| `local-dev/INSTALL-LOG.md` | 本文件 |
