#!/usr/bin/env bash
# ============================================================================
# ai-ops-agent 本地环境一键启动
#
# 依次完成：
#   1. 挂载外接盘上的 APFS 数据卷（Docker 虚拟磁盘就放在里面）
#   2. 启动 Docker Desktop 并等待引擎就绪
#   3. 确保 k3d 集群 aiops 存在（不存在则创建）
#   4. 刷新 K8s 只读 ServiceAccount token / CA
#   5. 启动 Prometheus + Elasticsearch 容器
#   6. 等待 ES 与 Prometheus 就绪
#   7. 幂等应用 K8s RBAC 与演示工作负载
#   8. Elasticsearch 无数据时写入演示日志
#   9. 构建 jar（缺失或指定 --rebuild 时）
#  10. 启动 ai-ops-agent 应用并做健康检查
#
# 用法：
#   ./start-all.sh                # 后台启动全部（推荐）
#   ./start-all.sh --foreground   # 前台启动应用（Ctrl+C 退出）
#   ./start-all.sh --restart      # 强制重启应用
#   ./start-all.sh --rebuild      # 先 mvn package 再启动
#   ./start-all.sh --seed         # 强制重写演示日志
#   ./start-all.sh --status       # 只看状态
#   ./start-all.sh --stop         # 停止应用与容器
#   ./start-all.sh --help
# ============================================================================
set -uo pipefail

# ---------- 路径与常量 ----------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

BUNDLE="/Volumes/HIKSEMI/AIOpsData.sparsebundle"
DATA_ROOT="/Volumes/AIOpsData"
KUBECONFIG_FILE="$DATA_ROOT/kubeconfig-aiops"
TOKEN_FILE="$DATA_ROOT/k8s-token"
CA_FILE="$DATA_ROOT/k8s-ca.crt"

CLUSTER_NAME="aiops"
K8S_API_PORT="6550"
K8S_API_URL="https://127.0.0.1:$K8S_API_PORT"

APP_PORT="${SERVER_PORT:-8080}"
JAR="$PROJECT_DIR/target/ai-ops-agent-0.1.0-SNAPSHOT.jar"
LOG_DIR="$DATA_ROOT/logs"
APP_LOG="$LOG_DIR/ai-ops-agent.log"        # 应用自身写入的结构化日志（logback）
ERROR_LOG="$LOG_DIR/ai-ops-agent-error.log" # 仅 ERROR
CONSOLE_LOG="$LOG_DIR/console.log"         # 进程 stdout/stderr 原始输出
PID_FILE="$DATA_ROOT/run/aiops-agent.pid"

# Filebeat 跑在宿主机上，不在 compose 里（容器版已加 profiles:manual 避免双写 ES）
HOST_FILEBEAT_SH="/Users/xieliang/opt/filebeat-order.sh"

# ---------- 输出 ----------
if [ -t 1 ]; then
  C_RESET=$'\033[0m'; C_BLUE=$'\033[1;34m'; C_GREEN=$'\033[1;32m'
  C_YELLOW=$'\033[1;33m'; C_RED=$'\033[1;31m'
else
  C_RESET=""; C_BLUE=""; C_GREEN=""; C_YELLOW=""; C_RED=""
fi

STEP=0
step() { STEP=$((STEP+1)); printf '\n%s[%d/10] %s%s\n' "$C_BLUE" "$STEP" "$*" "$C_RESET"; }
ok()   { printf '       %s✓%s %s\n' "$C_GREEN" "$C_RESET" "$*"; }
warn() { printf '       %s!%s %s\n' "$C_YELLOW" "$C_RESET" "$*"; }
die()  { printf '\n%s✗ %s%s\n' "$C_RED" "$*" "$C_RESET" >&2; exit 1; }

# ---------- 参数 ----------
MODE="start"
REBUILD=0
FORCE_SEED=0
RESTART=0

while [ $# -gt 0 ]; do
  case "$1" in
    -f|--foreground) MODE="foreground" ;;
    --restart)       RESTART=1 ;;
    --rebuild)       REBUILD=1 ;;
    --seed)          FORCE_SEED=1 ;;
    --status)        MODE="status" ;;
    --stop)          MODE="stop" ;;
    -h|--help)       sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *)               die "未知参数：$1（用 --help 查看用法）" ;;
  esac
  shift
done

# ---------- 通用工具 ----------
# Docker VM 磁盘就放在外接卷上。卷一旦掉盘再挂回来，
# Docker 持有的文件句柄已经失效，VM 磁盘会被内核 remount 成只读，
# 之后所有 docker run / restart 都报 "read-only file system"。
# 唯一解法是重启 Docker Desktop 让它重新打开 Docker.raw。
docker_disk_writable() {
  local img id
  img=$(docker images --format '{{.Repository}}:{{.Tag}}' 2>/dev/null | grep -v '<none>' | head -1)
  [ -z "$img" ] && return 0
  # 用 create（不启动）写容器元数据，能直接触发只读错误
  if id=$(docker create "$img" 2>&1); then
    docker rm "$id" >/dev/null 2>&1
    return 0
  fi
  # create 失败也可能只是镜像没 CMD，只有 read-only 才是真问题
  case "$id" in
    *"read-only file system"*|*"Read-only file system"*) return 1 ;;
    *) return 0 ;;
  esac
}

need_cmd() { command -v "$1" >/dev/null 2>&1; }

find_k3d() {
  for c in "$DATA_ROOT/bin/k3d" /tmp/k3d "$(command -v k3d 2>/dev/null || true)"; do
    [ -n "$c" ] && [ -x "$c" ] && { echo "$c"; return 0; }
  done
  return 1
}

wait_for() {   # wait_for <秒> <描述> <命令...>
  local timeout=$1 desc=$2; shift 2
  local i=0
  while [ "$i" -lt "$timeout" ]; do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 2; i=$((i+2))
    [ $((i % 20)) -eq 0 ] && printf '       等待%s… %ds\n' "$desc" "$i"
  done
  return 1
}

app_healthy() { curl -sf -m 3 "http://localhost:$APP_PORT/actuator/health" >/dev/null 2>&1; }

app_pid() {
  local p
  if [ -f "$PID_FILE" ]; then
    p=$(cat "$PID_FILE" 2>/dev/null)
    [ -n "$p" ] && kill -0 "$p" 2>/dev/null && { echo "$p"; return 0; }
  fi
  p=$(lsof -nP -iTCP:"$APP_PORT" -sTCP:LISTEN 2>/dev/null | awk 'NR==2{print $2}')
  [ -n "$p" ] && echo "$p"
}

# ---------- 状态 / 停止 ----------
print_status() {
  printf '%s=== ai-ops-agent 本地环境状态 ===%s\n\n' "$C_BLUE" "$C_RESET"

  if mount | grep -q "on $DATA_ROOT "; then
    printf '  数据卷     %s已挂载%s  %s\n' "$C_GREEN" "$C_RESET" "$(df -h "$DATA_ROOT" | tail -1 | awk '{print $4" 可用"}')"
  else
    printf '  数据卷     %s未挂载%s\n' "$C_RED" "$C_RESET"
  fi

  if docker info >/dev/null 2>&1; then
    if docker_disk_writable; then
      printf '  Docker     %s运行中%s  v%s\n' "$C_GREEN" "$C_RESET" "$(docker info --format '{{.ServerVersion}}' 2>/dev/null)"
    else
      printf '  Docker     %s运行中但磁盘只读%s  → 跑 %s 自动修复\n' "$C_RED" "$C_RESET" "$0"
    fi
  else
    printf '  Docker     %s未运行%s\n' "$C_RED" "$C_RESET"
  fi

  for n in aiops-prometheus aiops-es aiops-grafana aiops-kibana; do
    s=$(docker inspect -f '{{.State.Status}}' "$n" 2>/dev/null || echo "不存在")
    label="${n#aiops-}"
    [ "$s" = "running" ] && printf '  %-11s %s%s%s\n' "$label" "$C_GREEN" "$s" "$C_RESET" \
                         || printf '  %-11s %s%s%s\n' "$label" "$C_RED" "$s" "$C_RESET"
  done

  # Filebeat 跑在宿主机上（容器版已加 profiles:manual，避免双写 ES）
  if [ -f "$HOST_FILEBEAT_SH" ]; then
    local fb_pid fb_state
    fb_pid=$(pgrep -f 'filebeat.*filebeat-order.yml' 2>/dev/null | head -1)
    if [ -n "$fb_pid" ]; then
      printf '  %-11s %s运行中%s  (宿主机 PID %s)\n' "filebeat" "$C_GREEN" "$C_RESET" "$fb_pid"
    else
      printf '  %-11s %s未运行%s  → %s start\n' "filebeat" "$C_RED" "$C_RESET" "$HOST_FILEBEAT_SH"
    fi
  fi

  if need_cmd kubectl && [ -f "$KUBECONFIG_FILE" ]; then
    local n; n=$(KUBECONFIG="$KUBECONFIG_FILE" kubectl get nodes --no-headers 2>/dev/null | wc -l | tr -d ' ')
    [ "$n" -gt 0 ] && printf '  k3d 集群   %s就绪%s  %s 个节点\n' "$C_GREEN" "$C_RESET" "$n" \
                   || printf '  k3d 集群   %s不可用%s\n' "$C_RED" "$C_RESET"
  fi

  local pid; pid=$(app_pid)
  if app_healthy; then
    printf '  应用       %sUP%s  :%s (PID %s)\n' "$C_GREEN" "$C_RESET" "$APP_PORT" "${pid:-?}"
  else
    printf '  应用       %sDOWN%s\n' "$C_RED" "$C_RESET"
  fi

  if [ -f "$APP_LOG" ]; then
    printf '  应用日志   %s  %s  最近写入 %s\n' "$APP_LOG" \
      "$(du -h "$APP_LOG" 2>/dev/null | cut -f1)" \
      "$(date -r "$APP_LOG" '+%H:%M:%S' 2>/dev/null)"
  fi

  # UI 入口（容器在跑才提示）
  if docker inspect -f '{{.State.Status}}' aiops-grafana 2>/dev/null | grep -q running; then
    printf '  Grafana    %shttp://localhost:3000%s  （免登录）\n' "$C_GREEN" "$C_RESET"
  fi
  if docker inspect -f '{{.State.Status}}' aiops-kibana 2>/dev/null | grep -q running; then
    printf '  Kibana     %shttp://localhost:5601%s  （视图 logs-*）\n' "$C_GREEN" "$C_RESET"
  fi

  printf '\n'
  if curl -s -m 3 'http://localhost:9090/api/v1/targets' 2>/dev/null \
      | python3 -c 'import json,sys;[print("    prom:",t["labels"].get("job"),t["health"]) for t in json.load(sys.stdin)["data"]["activeTargets"]]' 2>/dev/null; then :; fi
  if curl -s -m 3 'http://localhost:9200/_cluster/health' 2>/dev/null \
      | python3 -c 'import json,sys;d=json.load(sys.stdin);print("    es:  ",d["status"],"shards",d["active_shards"])' 2>/dev/null; then :; fi
  if [ -f "$KUBECONFIG_FILE" ]; then
    KUBECONFIG="$KUBECONFIG_FILE" kubectl get pods --no-headers 2>/dev/null | awk '{printf "    k8s:  %-30s %s\n",$1,$3}'
  fi
  printf '\n'
}

stop_all() {
  printf '%s=== 停止 ai-ops-agent 本地环境 ===%s\n' "$C_BLUE" "$C_RESET"

  local pid; pid=$(app_pid)
  if [ -n "$pid" ]; then
    printf '  停止应用 PID %s … ' "$pid"
    kill "$pid" 2>/dev/null
    for _ in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
    kill -0 "$pid" 2>/dev/null && kill -9 "$pid" 2>/dev/null
    echo "ok"
  else
    echo "  应用未运行"
  fi
  rm -f "$PID_FILE"

  if [ -f "$HOST_FILEBEAT_SH" ]; then
    printf '  停止 Filebeat（宿主机） … '
    bash "$HOST_FILEBEAT_SH" stop >/dev/null 2>&1 && echo "ok" || echo "跳过"
  fi

  if docker info >/dev/null 2>&1; then
    printf '  停止容器 … '
    ( cd "$SCRIPT_DIR" && docker compose stop >/dev/null 2>&1 ) && echo "ok" || echo "跳过"
  fi

  if k=$(find_k3d); then
    printf '  停止 k3d 集群 %s … ' "$CLUSTER_NAME"
    "$k" cluster stop "$CLUSTER_NAME" >/dev/null 2>&1 && echo "ok" || echo "跳过"
  fi

  echo "  完成（数据卷保持挂载，Docker Desktop 不关闭）"
}

# ---------- 前置检查 ----------
if [ "$MODE" = "status" ]; then print_status; exit 0; fi
if [ "$MODE" = "stop" ]; then stop_all; exit 0; fi

printf '%s╔══════════════════════════════════════════╗\n' "$C_BLUE"
printf '║   ai-ops-agent 本地环境启动              ║\n'
printf '╚══════════════════════════════════════════╝%s\n' "$C_RESET"

need_cmd docker || die "找不到 docker 命令，请先安装 Docker Desktop"
need_cmd curl   || die "找不到 curl 命令"
need_cmd java   || die "找不到 java 命令（需要 JDK 21+）"

# ---------- 1. 挂载数据卷 ----------
step "挂载外接数据卷 $DATA_ROOT"

[ -d /Volumes/HIKSEMI ] || die "外接盘 /Volumes/HIKSEMI 未挂载，请先插好硬盘"
[ -e "$BUNDLE" ]       || die "找不到数据镜像 $BUNDLE"

VOLUME_WAS_MISSING=0

# 同一 sparsebundle 被 attach 多次会同时写坏数据。
# 危险形态有两种，都必须清理：
#   a) 多个实例都挂到了 $DATA_ROOT（重复挂载）
#   b) 多个实例都处于 "已 attach 未挂载" 的僵尸态 —— 此时 hdiutil attach 会直接失败
# 判定依据只能是 hdiutil info，mount 输出看不到未挂载的实例。
bundle_attached_count() {
  hdiutil info 2>/dev/null | grep -c "^image-path *: *$BUNDLE\$" || true
}

detach_all_instances() {
  # 从 hdiutil info 里取出属于该镜像的所有 /dev/diskN（只取父设备，sN 会随父设备一起弹出）
  hdiutil info 2>/dev/null \
    | awk -v b="$BUNDLE" '
        $1=="image-path" { cur=""; for(i=3;i<=NF;i++) cur = cur (i>3?" ":"") $i }
        cur==b && $1 ~ /^\/dev\/disk[0-9]+$/ { print $1 }
      ' | sort -u
}

ATTACHED=$(bundle_attached_count)
MOUNTED_HERE=$(mount | awk -v p="$DATA_ROOT " '$0 ~ " on "p {print $1}' | wc -l | tr -d ' ')

if [ "${ATTACHED:-0}" -gt 0 ] && { [ "${MOUNTED_HERE:-0}" -eq 0 ] || [ "${ATTACHED:-0}" -gt 1 ]; }; then
  warn "数据镜像状态异常（attach ${ATTACHED} 次 / 挂载 ${MOUNTED_HERE} 次），正在清理"
  detach_all_instances | while read -r dev; do
    [ -n "$dev" ] || continue
    hdiutil detach "$dev" >/dev/null 2>&1 && echo "       已卸载 $dev"
  done
  sleep 2
  if [ "$(bundle_attached_count)" -gt 0 ]; then
    warn "普通卸载失败，强制卸载"
    detach_all_instances | while read -r dev; do
      [ -n "$dev" ] || continue
      hdiutil detach "$dev" -force >/dev/null 2>&1 && echo "       已强制卸载 $dev"
    done
    sleep 2
  fi
  [ "$(bundle_attached_count)" -eq 0 ] || die "无法清理残留的磁盘镜像实例，请手动执行：hdiutil info | grep -A5 $BUNDLE"
fi

if mount | grep -q "on $DATA_ROOT "; then
  ok "已挂载"
else
  hdiutil attach "$BUNDLE" >/dev/null 2>&1 || die "挂载失败：$BUNDLE"
  sleep 2
  mount | grep -q "on $DATA_ROOT " || die "挂载后仍未出现在 $DATA_ROOT"
  VOLUME_WAS_MISSING=1
  ok "挂载完成"
fi

mkdir -p "$LOG_DIR" "$DATA_ROOT/run"
export AIOPS_LOG_DIR="$LOG_DIR"

# ---------- 2. Docker ----------
step "启动 Docker Desktop"

restart_docker_engine() {
  warn "$1"
  printf '       正在重启 Docker 引擎'
  docker desktop stop >/dev/null 2>&1 || true
  sleep 8
  open -a Docker >/dev/null 2>&1 || die "无法启动 Docker Desktop"
  for i in $(seq 1 90); do
    if docker info >/dev/null 2>&1; then printf '\n'; ok "引擎已重启（${i}0s 内）"; return 0; fi
    printf '.'; sleep 10
  done
  printf '\n'; die "Docker 引擎重启后 15 分钟仍未就绪"
}

if docker info >/dev/null 2>&1; then
  if [ "$VOLUME_WAS_MISSING" = "1" ]; then
    restart_docker_engine "数据卷刚重新挂载，Docker 虚拟磁盘句柄已失效，必须重启引擎"
  elif ! docker_disk_writable; then
    restart_docker_engine "Docker 虚拟磁盘处于只读状态（外接卷曾掉盘），必须重启引擎"
  else
    ok "引擎已就绪 v$(docker info --format '{{.ServerVersion}}' 2>/dev/null)"
  fi
else
  open -a Docker >/dev/null 2>&1 || die "无法启动 Docker Desktop"
  printf '       等待 Docker 引擎'
  for i in $(seq 1 90); do
    if docker info >/dev/null 2>&1; then printf '\n'; ok "引擎就绪（${i}0s 内）"; break; fi
    printf '.'; sleep 10
    [ "$i" -eq 90 ] && { printf '\n'; die "Docker 引擎 15 分钟未就绪，请手动打开 Docker Desktop 查看"; }
  done
fi

# ---------- 3. k3d 集群 ----------
step "确保 k3d 集群 $CLUSTER_NAME"

K3D=$(find_k3d) || die "找不到 k3d 二进制（期望在 $DATA_ROOT/bin/k3d）"

if "$K3D" cluster list 2>/dev/null | awk 'NR>1{print $1}' | grep -qx "$CLUSTER_NAME"; then
  if ! "$K3D" cluster list 2>/dev/null | awk -v c="$CLUSTER_NAME" '$1==c{print $2}' | grep -q '^1/1'; then
    warn "集群存在但 server 未就绪，尝试启动"
    "$K3D" cluster start "$CLUSTER_NAME" >/dev/null 2>&1 || true
  fi
  ok "集群已存在"
else
  mkdir -p "$DATA_ROOT/k3d-storage"
  "$K3D" cluster create "$CLUSTER_NAME" \
      --api-port "$K8S_API_PORT" --agents 0 \
      --k3s-arg "--disable=traefik@server:0" \
      --volume "$DATA_ROOT/k3d-storage:/var/lib/rancher/k3s/storage@all" \
      --wait >/dev/null 2>&1 || die "k3d 集群创建失败"
  ok "集群创建完成"
fi

# ---------- 4. K8s 凭证 ----------
step "刷新 K8s 只读凭证"

need_cmd kubectl || die "找不到 kubectl"

"$K3D" kubeconfig get "$CLUSTER_NAME" > "$KUBECONFIG_FILE" 2>/dev/null \
  || die "导出 kubeconfig 失败"
chmod 600 "$KUBECONFIG_FILE"
export KUBECONFIG="$KUBECONFIG_FILE"

wait_for 90 "K8s API" kubectl get nodes || die "K8s API 不可达"

kubectl create serviceaccount ai-ops-reader -n default >/dev/null 2>&1 || true
kubectl apply -f - >/dev/null 2>&1 <<'EOF'
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: ai-ops-reader
  namespace: default
rules:
  - apiGroups: [""]
    resources: ["pods", "events"]
    verbs: ["get", "list"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: ai-ops-reader
  namespace: default
subjects:
  - kind: ServiceAccount
    name: ai-ops-reader
    namespace: default
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: ai-ops-reader
EOF

kubectl config view --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}' \
  | base64 -d > "$CA_FILE"

# token 有效期 1 年；先校验旧 token，失效才重签
NEED_TOKEN=1
if [ -s "$TOKEN_FILE" ]; then
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -m 5 --cacert "$CA_FILE" \
         -H "Authorization: Bearer $(tr -d '\n' < "$TOKEN_FILE")" \
         "$K8S_API_URL/api/v1/namespaces/default/pods" 2>/dev/null)
  [ "$CODE" = "200" ] && NEED_TOKEN=0
fi

if [ "$NEED_TOKEN" = "1" ]; then
  kubectl create token ai-ops-reader -n default --duration=8760h 2>/dev/null \
    | tr -d '\n' > "$TOKEN_FILE" || die "生成 ServiceAccount token 失败"
  ok "已重新签发 token（有效期 1 年）"
else
  ok "现有 token 有效"
fi

# ---------- 5. 容器 ----------
step "启动 Prometheus、Elasticsearch、Grafana、Kibana"

mkdir -p "$DATA_ROOT/grafana-data" && chmod 777 "$DATA_ROOT/grafana-data" 2>/dev/null || true

( cd "$SCRIPT_DIR" && docker compose up -d >/dev/null 2>&1 ) \
  || die "docker compose 启动失败，请检查 $SCRIPT_DIR/docker-compose.yml"

ok "容器已拉起"

# ---------- 6. 等待就绪 ----------
step "等待数据源就绪"

ES_OK=0
for i in $(seq 1 60); do
  if curl -sf -m 3 'http://localhost:9200/_cluster/health' >/dev/null 2>&1; then ES_OK=1; break; fi
  sleep 3
done
[ "$ES_OK" = "1" ] && ok "Elasticsearch 就绪（$(curl -s localhost:9200/_cluster/health | python3 -c 'import json,sys;print(json.load(sys.stdin)["status"])' 2>/dev/null)）" \
                   || warn "Elasticsearch 90 秒未就绪，继续执行"

curl -sf -m 3 'http://localhost:9090/-/ready' >/dev/null 2>&1 \
  && ok "Prometheus 就绪" || warn "Prometheus 尚未就绪"

# ---------- 6.5 Filebeat（宿主机） ----------
# 必须在 ES 就绪之后启动：Filebeat 连不上 ES 会直接退出，
# 而 compose 里的 filebeat 服务已加 profiles:manual 默认不启动
# （宿主机版和容器版采同一批文件、写同一批索引，两个都跑会双写）。
if [ -f "$HOST_FILEBEAT_SH" ]; then
  if pgrep -f 'filebeat.*filebeat-order.yml' >/dev/null 2>&1; then
    ok "Filebeat 已在运行（宿主机 PID $(pgrep -f 'filebeat.*filebeat-order.yml' | head -1)）"
  else
    bash "$HOST_FILEBEAT_SH" start >/dev/null 2>&1 \
      && ok "Filebeat 已启动（宿主机）" \
      || warn "Filebeat 启动失败，可手动执行 $HOST_FILEBEAT_SH start"
  fi
fi

# ---------- 7. 演示工作负载 ----------
step "应用 K8s 演示工作负载"

if [ -f "$SCRIPT_DIR/k8s-demo.yaml" ]; then
  kubectl apply -f "$SCRIPT_DIR/k8s-demo.yaml" >/dev/null 2>&1 \
    && ok "已应用 k8s-demo.yaml" || warn "k8s-demo.yaml 应用失败（可忽略）"
else
  warn "未找到 k8s-demo.yaml，跳过"
fi

# ---------- 8. 演示日志 ----------
step "准备 Elasticsearch 演示日志"

CUR=$(curl -s -m 5 'http://localhost:9200/logs-*/_count' 2>/dev/null \
      | python3 -c 'import json,sys;print(json.load(sys.stdin).get("count",0))' 2>/dev/null || echo 0)
if [ "$FORCE_SEED" = "1" ] || [ "${CUR:-0}" -eq 0 ]; then
  bash "$SCRIPT_DIR/seed-es.sh" >/dev/null 2>&1 && ok "已写入演示日志" || warn "演示日志写入失败"
else
  ok "已有 $CUR 条日志，跳过（--seed 可强制重写）"
fi

# ---------- 9. 构建 ----------
step "检查应用构建产物"

if [ "$REBUILD" = "1" ] || [ ! -f "$JAR" ]; then
  need_cmd mvn || die "找不到 mvn，无法构建"
  printf '       正在 mvn package …\n'
  ( cd "$PROJECT_DIR" && mvn -q -DskipTests package ) || die "Maven 构建失败"
  ok "构建完成 $(du -h "$JAR" | cut -f1)"
else
  ok "已存在 $(du -h "$JAR" | cut -f1) 的 jar"
fi

# ---------- 10. 启动应用 ----------
step "启动 ai-ops-agent 应用"

if [ "$RESTART" = "1" ]; then
  P=$(app_pid)
  if [ -n "$P" ]; then
    warn "停止已有实例 PID $P"
    kill "$P" 2>/dev/null
    for _ in $(seq 1 20); do kill -0 "$P" 2>/dev/null || break; sleep 1; done
    kill -9 "$P" 2>/dev/null || true
  fi
  rm -f "$PID_FILE"
fi

if app_healthy && [ "$RESTART" != "1" ]; then
  P=$(app_pid)
  ok "应用已在运行（PID ${P:-?}），跳过启动"
  warn "如需重启请加 --restart"
elif [ "$MODE" = "foreground" ]; then
  printf '       前台模式，日志直接输出。Ctrl+C 退出。\n\n'
  exec "$SCRIPT_DIR/start-app.sh"
else
  # 后台模式：用 setsid 让进程脱离当前会话，而不是 nohup &。
  # nohup 只挡 SIGHUP，挡不住"会话/进程组被回收"——实测应用会随工具会话结束而死，
  # 表现为 --status 显示应用 DOWN 但日志里刚启动过。
  # 用 python3 而不是 setsid 命令：macOS 没有 setsid 这个二进制。
  #
  # PID 以 start-app.sh 自己写的为准（它 exec java 后 $$ 就是 java 进程号），
  # 这里不要覆盖：nohup 的 $! 是中间 shell 的 pid，写进去会指向一个已退出的进程。
  : > "$CONSOLE_LOG"
  python3 - "$SCRIPT_DIR/start-app.sh" "$CONSOLE_LOG" "$PID_FILE" <<'PYEOF'
import os, subprocess, sys
script, console_log, pid_file = sys.argv[1:4]
log = open(console_log, "ab", buffering=0)
env = dict(os.environ)
p = subprocess.Popen(["/bin/bash", script], stdout=log, stderr=log,
                     stdin=subprocess.DEVNULL, env=env,
                     start_new_session=True)
print(p.pid)
PYEOF

  printf '       等待应用健康检查'
  UP=0
  for i in $(seq 1 60); do
    if app_healthy; then UP=1; break; fi
    # 进程已退出就不必再等，直接报错
    if [ $((i % 3)) -eq 0 ] && ! kill -0 "$(cat "$PID_FILE" 2>/dev/null)" 2>/dev/null; then
      printf '\n'
      warn "后台进程已退出（受限环境可能不允许脱离终端）"
      warn "改用前台模式：$0 --foreground"
      break
    fi
    printf '.'; sleep 3
  done
  printf '\n'
  if [ "$UP" = "1" ]; then
    ok "应用已就绪 PID $(cat "$PID_FILE")  日志 $APP_LOG"
  else
    warn "应用 3 分钟内未就绪，控制台输出尾部："
    tail -20 "$CONSOLE_LOG" | sed 's/^/       /'
  fi
fi

# ---------- 汇总 ----------
sleep 3
print_status

if app_healthy; then
  printf '%s环境已启动。%s\n' "$C_GREEN" "$C_RESET"
  printf '  诊断接口： curl -X POST http://localhost:%s/api/ops/agent/diagnose \\\n' "$APP_PORT"
  printf '             -H "Content-Type: application/json" \\\n'
  printf '             -d '"'"'{"serviceName":"gateway","question":"分析最近半小时错误率","lookbackMinutes":30}'"'"'\n'
  printf '  应用日志： tail -f %s\n' "$APP_LOG"
  printf '  错误日志： tail -f %s\n' "$ERROR_LOG"
  printf '  看板入口： Grafana  http://localhost:3000  （匿名可进，admin/admin）\n'
  printf '            Kibana   http://localhost:5601  （数据视图 logs-*）\n'
  printf '            Prom     http://localhost:9090\n'
  printf '  停止环境： %s --stop\n' "$0"
  printf '  提示：若在 IDE 内置终端或受限沙箱中运行，后台进程可能随终端回收，\n'
  printf '        请改用 %s --foreground 前台运行。\n\n' "$0"
else
  printf '%s应用未正常运行，请查看 %s%s\n\n' "$C_RED" "$APP_LOG" "$C_RESET"
  exit 1
fi
