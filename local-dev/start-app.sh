#!/usr/bin/env bash
# 以本地轻量环境启动 ai-ops-agent
# 依赖：Prometheus(9090) / Elasticsearch(9200) / k3d 集群(6550)
set -euo pipefail

export SERVER_PORT="${SERVER_PORT:-8080}"

# 非交互环境（后台 setsid / IDE 终端 / 工具调用）不会加载 ~/.zshrc，
# LLM_API_KEY 为空会让诊断在调用模型时返回 401。这里兜底从 ~/.zshrc 读取。
if [ -z "${LLM_API_KEY:-}" ] && [ -f "$HOME/.zshrc" ]; then
  _llm_key=$(grep -E '^[[:space:]]*export[[:space:]]+LLM_API_KEY=' "$HOME/.zshrc" | tail -1 \
    | sed -E 's/^[^=]*=//; s/^["'"'"']//; s/["'"'"']$//')
  [ -n "$_llm_key" ] && export LLM_API_KEY="$_llm_key"
  unset _llm_key
fi

# 日志目录：优先外接数据卷，卷没挂载时退回项目内 ./logs
DEFAULT_LOG_DIR="/Volumes/AIOpsData/logs"
if [ -z "${AIOPS_LOG_DIR:-}" ] && mkdir -p "$DEFAULT_LOG_DIR" 2>/dev/null; then
  export AIOPS_LOG_DIR="$DEFAULT_LOG_DIR"
fi
export AIOPS_LOG_DIR="${AIOPS_LOG_DIR:-logs}"
mkdir -p "$AIOPS_LOG_DIR" 2>/dev/null || true

# 三大只读数据源
export PROMETHEUS_URL="${PROMETHEUS_URL:-http://localhost:9090}"
export PROMETHEUS_SERVICE_LABEL="${PROMETHEUS_SERVICE_LABEL:-application}"

export ELASTICSEARCH_URL="${ELASTICSEARCH_URL:-http://localhost:9200}"
export ELASTICSEARCH_INDEX_PATTERN="${ELASTICSEARCH_INDEX_PATTERN:-logs-*,order-*}"

export KUBERNETES_API_URL="${KUBERNETES_API_URL:-https://127.0.0.1:6550}"
export KUBERNETES_TOKEN_FILE="${KUBERNETES_TOKEN_FILE:-/Volumes/AIOpsData/k8s-token}"
export KUBERNETES_CA_FILE="${KUBERNETES_CA_FILE:-/Volumes/AIOpsData/k8s-ca.crt}"
export KUBERNETES_ALLOWED_NAMESPACES="${KUBERNETES_ALLOWED_NAMESPACES:-default}"

# 本地调用者上下文（仅开发用）
export OPS_TENANT_ID="${OPS_TENANT_ID:-demo-tenant}"
export OPS_USER_ID="${OPS_USER_ID:-local-developer}"
export OPS_ENVIRONMENT="${OPS_ENVIRONMENT:-dev}"
export OPS_PERMISSIONS="${OPS_PERMISSIONS:-OPS_AGENT_EXECUTE,OPS_RUN_READ,OPS_RUN_CANCEL,OPS_RUN_RETRY,OPS_TOOL_CATALOG_READ,OPS_METRICS_READ,OPS_LOGS_READ,OPS_K8S_READ,OPS_KNOWLEDGE_READ,OPS_KNOWLEDGE_ADMIN}"
export OPS_ALLOWED_SERVICES="${OPS_ALLOWED_SERVICES:-gateway,auth-service,video-list,ticket-order}"

JAR="$(dirname "$0")/../target/ai-ops-agent-0.1.0-SNAPSHOT.jar"

# 端口占用保护：Spring Boot 启动时端口被占会直接退出（Web server failed to start），
# 而外接卷掉盘后 PID 文件可能丢失，导致 start-all.sh 误判"没在跑"。
# 这里以端口为准清理旧实例，避免重启时撞端口。
# 注意：lsof 无匹配时返回 1，配合 set -e + pipefail 会直接终止脚本，必须 || true 兜住。
if command -v lsof >/dev/null 2>&1; then
  OLD_PID=$(lsof -nP -iTCP:"$SERVER_PORT" -sTCP:LISTEN 2>/dev/null | awk 'NR==2{print $2}' || true)
  if [ -n "${OLD_PID:-}" ]; then
    echo "端口 $SERVER_PORT 被 PID $OLD_PID 占用，正在停止旧实例…"
    kill "$OLD_PID" 2>/dev/null || true
    for _ in $(seq 1 20); do
      kill -0 "$OLD_PID" 2>/dev/null || break
      sleep 1
    done
    if kill -0 "$OLD_PID" 2>/dev/null; then
      echo "旧实例未响应 SIGTERM，强制结束"
      kill -9 "$OLD_PID" 2>/dev/null || true
      sleep 2
    fi
    echo "旧实例已停止"
  fi
fi

# 如果当前 shell 配置了 HTTP(S) 代理，同步给 JVM。
# Java 不会读取 http_proxy 环境变量，只能通过系统属性生效。
# 兼容大小写变量、user:pass@ 凭据与尾部路径；ModelScope 网关直连可用，
# 走代理/被 TLS 拦截时会出现 "Remote host terminated the handshake"，因此固定绕过代理。
JAVA_OPTS="${JAVA_OPTS:-}"
PROXY_URL="${HTTPS_PROXY:-${https_proxy:-${HTTP_PROXY:-${http_proxy:-}}}}"
if [ -n "$PROXY_URL" ]; then
  PROXY="${PROXY_URL#*://}"
  PROXY="${PROXY##*@}"
  PROXY="${PROXY%%/*}"
  PROXY_HOST="${PROXY%%:*}"
  PROXY_PORT="${PROXY##*:}"
  if [ -n "$PROXY_HOST" ] && [ -n "$PROXY_PORT" ] && [ "$PROXY_HOST" != "$PROXY_PORT" ]; then
    JAVA_OPTS="$JAVA_OPTS -Dhttps.proxyHost=$PROXY_HOST -Dhttps.proxyPort=$PROXY_PORT"
    JAVA_OPTS="$JAVA_OPTS -Dhttp.proxyHost=$PROXY_HOST -Dhttp.proxyPort=$PROXY_PORT"
    JAVA_OPTS="$JAVA_OPTS -Dhttp.nonProxyHosts=localhost|127.0.0.1|*.local|api-inference.modelscope.cn|*.modelscope.cn"
  fi
fi

# 记录 PID：exec 会保留当前 shell 的 PID，所以 $$ 就是最终的 java 进程号。
# start-all.sh 的 app_pid() 优先读这个文件，写对了就不必每次 fallback 到 lsof。
PID_DIR="${AIOPS_PID_DIR:-$(dirname "$AIOPS_LOG_DIR")/run}"
mkdir -p "$PID_DIR" 2>/dev/null || true
[ -d "$PID_DIR" ] && echo $$ > "$PID_DIR/aiops-agent.pid" 2>/dev/null || true

exec java $JAVA_OPTS -jar "$JAR"
