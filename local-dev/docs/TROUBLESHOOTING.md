# 支线：故障排查手册

> 主线入口：[`../AI-OPS-ENV.md`](../AI-OPS-ENV.md)
> 按"现象 → 根因 → 处理"组织，优先给可直接执行的命令。

---

## 1. 容器显示 exited（es / prometheus / grafana / kibana）

**根因（两条）**：
1. **外接盘掉盘**（合盖睡眠时 macOS 断 USB 供电）：`/Volumes/AIOpsData` 消失 → Docker 虚拟磁盘 `Docker.raw` 句柄失效/被 remount 成只读 → Docker 停掉所有容器；且 ES/Prometheus/Grafana 的数据目录都是 bind mount 到外接盘，掉盘后容器内旧挂载源 inode 失效。
2. **"手动停止"标记**：`./start-all.sh --stop` 里的 `docker compose stop` 会把容器标记为用户主动停止，该标记持久化在容器元数据里，**`restart: unless-stopped` 按设计不会拉回**（重启 Docker 引擎也不会）。

**处理**：直接重跑 `./start-all.sh`。脚本已含三层兜底：
- 第 1 步：检测并修复 sparsebundle 重复 attach / 僵尸态，`hdiutil attach` 重新挂载
- 第 2 步：`restart_docker_engine()` 重启引擎 + `ensure_docker_writable()` 做写探测（最多 3 次）
- 第 5 步：`docker compose up -d --force-recreate` 强制重建容器、重新绑定 bind mount；再对仍非 running 的容器逐个 `docker start`

手动兜底：
```bash
cd /Users/xieliang/Documents/ai-ops-agent/local-dev
docker compose up -d --force-recreate
for n in aiops-prometheus aiops-es aiops-grafana aiops-kibana; do docker start "$n"; done
```

---

## 2. 启动卡在第 3 步 / k3d 集群不可用

**根因**：`k3d cluster start` 失败时旧脚本用 `|| true` 吞掉错误，然后打印"集群已存在"假装成功，实际卡到第 4 步等 K8s API 超时才 die。

**处理**：已改为失败即 `die` 并等待 server 就绪（`1/1`）。手动：
```bash
/Volumes/AIOpsData/bin/k3d cluster list
/Volumes/AIOpsData/bin/k3d cluster start aiops
```

---

## 3. kill 掉 28080 的进程后又自动复活

**根因**：`/Users/xieliang/Library/LaunchAgents/com.togic.ticket-order.plist`，`KeepAlive=true`、`ThrottleInterval=10`。
**与 `start-all.sh` 无关**——脚本里没有任何 `28080` / `order-standalone` 的引用，这条链路是 launchd 独立托管的。

**处理**：
```bash
# 真正停掉（卸载 launchd 作业）
launchctl bootout gui/$(id -u)/com.togic.ticket-order
# 恢复
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.togic.ticket-order.plist
```
`~/Library/LaunchAgents/com.local.filebeat-order.plist` 同理（Filebeat 也是 KeepAlive）。

---

## 4. Filebeat 相关

| 现象 | 根因 | 处理 |
|---|---|---|
| 启动报 lock 冲突 / 反复退出 | 删过 `filebeat.lock`，Filebeat 认为锁被抢主动退出 | **不要删 lock**；清场只删 `filebeat.pid` |
| 有"幽灵进程"占锁 | 历史某次 data path 指错到 `~/.Trash`，锁在 `~/.Trash/filebeat.lock` | `lsof -p <pid> \| grep filebeat.lock` 定位后 `kill -9` |
| 进程随终端会话消失 | `nohup &` 挡不住会话回收 | 用 `filebeat-order.sh`（setsid）+ launchd plist |
| 容器内 Filebeat 看不到新日志 | Docker Desktop bind mount 缓存 size/mtime | Filebeat 改宿主机直跑（已改） |
| ES 里出现重复文档 | 容器版和宿主机版同时写 | compose 里 filebeat 已 `profiles: ["manual"]`，默认不启动 |

---

## 5. 其它高频问题

| 现象 | 根因 | 处理 |
|---|---|---|
| 应用启动报 `Port 8080 was already in use` | 旧进程未退 | `start-app.sh` 已内置 lsof 查端口并 SIGTERM→SIGKILL |
| 诊断返回 500 / `api-key=MISSING` | `LLM_API_KEY` 未传入 | `export LLM_API_KEY=...` 后 `./start-all.sh --restart`；用 `grep "LLM gateway config"` 验证 |
| 诊断超时 HTTP 000 / `OpenAIIoException` | 一次问多个问题，网关单次 20-40s 累计超时 | 拆成单问题（67-95s 可完成） |
| AI 查日志 0 命中 | `term` 查 text 字段；或没传 `logType` | 见 `LOGS-AND-ES.md` §4 |
| AI 反复调工具耗尽预算 | 用 `search_service_logs` 数比例 | 改用 `analyze_http_traffic` |
| 数据卷"未挂载"但外接盘在 | sparsebundle attach 了两次（僵尸态） | 跑 `./start-all.sh`（自动 detach 全部实例后重新 attach），或 `bash mount-data-volume.sh` |
| `docker info` 正常但容器起不来 | Docker.raw 被 remount 只读 | `./start-all.sh` 的 `ensure_docker_writable` 会自动重启引擎重试 |

**排查通用原则**：
- 进程详情用 `lsof -p <pid>`（沙箱里 `ps` 常报 operation not permitted）
- 容器状态：`docker compose ps -a`；退出原因：`docker inspect -f '{{.State.ExitCode}} {{.State.OOMKilled}} {{.State.FinishedAt}}' <name>`
- 容器日志：`docker logs --tail 50 <name>`
- 应用日志：`/Volumes/AIOpsData/logs/ai-ops-agent.log`、`ai-ops-agent-error.log`、`console.log`

---

## 6. 相关文件

| 文件 | 作用 |
|---|---|
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/start-all.sh` | 总启动脚本（10 步 + 自愈逻辑） |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/start-app.sh` | 应用启动（端口占用清理、代理转 JVM 参数） |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/mount-data-volume.sh` | 单独挂载数据卷 |
| `/Users/xieliang/Documents/ai-ops-agent/local-dev/INSTALL-LOG.md` | 30+ 个坑的完整复盘（含坑 #24/#25/#27 与本手册对应） |
| `/Users/xieliang/opt/filebeat-order.sh` | Filebeat 启停 |
| `~/Library/LaunchAgents/com.togic.ticket-order.plist` | order-standalone 的 launchd 托管 |
