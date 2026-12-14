#!/usr/bin/env bash
# 向本地 Elasticsearch 写入演示日志数据
# 用法：./seed-es.sh [elasticsearch-url]
#
# 说明：ES 8 内置 logs-* 索引模板会自动创建 data stream，因此不能手动 PUT 索引，
# 直接向 data stream 写入文档即可自动建流。
set -euo pipefail

ES_URL="${1:-http://localhost:9200}"
STREAM="logs-demo"

echo "==> 等待 Elasticsearch 就绪: $ES_URL"
for _ in $(seq 1 60); do
  if curl -sf "$ES_URL/_cluster/health" >/dev/null 2>&1; then
    echo "    ready"
    break
  fi
  sleep 2
done

NOW_MS=$(python3 -c 'import time; print(int(time.time()*1000))')

emit() {
  local offset_ms=$1 svc=$2 level=$3 msg=$4 err=$5
  local ts=$((NOW_MS - offset_ms))
  local iso
  iso=$(python3 -c "import datetime;print(datetime.datetime.fromtimestamp($ts/1000, datetime.timezone.utc).isoformat(timespec='milliseconds').replace('+00:00','Z'))")
  curl -sS -X POST "$ES_URL/$STREAM/_doc" -H 'Content-Type: application/json' \
    -d "{\"@timestamp\":\"$iso\",\"service.name\":\"$svc\",\"message\":\"$msg\",\"log.level\":\"$level\",\"trace.id\":\"trace-$(printf '%08x' "$offset_ms")\",\"error.type\":\"$err\",\"labels.environment\":\"dev\"}" \
    -o /dev/null -w "" 
}

echo "==> 写入演示日志（gateway 故障链路 + video-list OOM）"
emit 180000 gateway INFO  "GET /api/videos 200 in 43ms" ""
emit 120000 gateway WARN  "upstream video-list timeout after 3000ms, retrying" "UpstreamTimeout"
emit 90000  gateway ERROR "upstream video-list failed: connection refused to 10.0.0.42:8080" "ConnectException"
emit 60000  gateway ERROR "5xx rate exceeded threshold: 12.4% over 5m" "ErrorRateBreach"
emit 45000  gateway INFO  "circuit breaker OPEN for video-list" ""
emit 20000  gateway ERROR "fallback response served for /api/videos, degraded mode" "DegradedMode"
emit 15000  video-list ERROR "OOMKilled: container exceeded 128Mi memory limit" "OOMKilled"
emit 8000   video-list ERROR "failed to load video manifest: no space left on device" "IOError"

echo "==> 等待 data stream 可查询"
for _ in $(seq 1 20); do
  N=$(curl -s "$ES_URL/$STREAM/_count" | python3 -c 'import json,sys;print(json.load(sys.stdin).get("count",0))' 2>/dev/null || echo 0)
  if [ "${N:-0}" -ge 8 ]; then break; fi
  sleep 1
done

echo "==> 校验"
curl -sS -X POST "$ES_URL/logs-*/_search" -H 'Content-Type: application/json' \
  -d '{"size":3,"query":{"bool":{"filter":[{"term":{"service.name":"gateway"}}]}},"sort":[{"@timestamp":{"order":"desc"}}],"_source":["@timestamp","service.name","message","log.level","error.type"]}' \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print("hits:", d["hits"]["total"]); [print("  -", h["_source"].get("log.level"), h["_source"].get("message")[:60]) for h in d["hits"]["hits"]]'
