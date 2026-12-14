#!/usr/bin/env bash
# 挂载外接盘上的 APFS 数据镜像（开机 / 拔插后必须先执行本脚本，再启动 Docker）
# 原因：Docker 的虚拟磁盘已软链到该卷，卷没挂载时 Docker 无法启动。
set -euo pipefail

BUNDLE="/Volumes/HIKSEMI/AIOpsData.sparsebundle"
MOUNT_POINT="/Volumes/AIOpsData"

if [ ! -e "$BUNDLE" ]; then
  echo "错误：找不到 $BUNDLE，请确认外接盘 HIKSEMI 已插好并挂载到 /Volumes/HIKSEMI" >&2
  exit 1
fi

if mount | grep -q "on $MOUNT_POINT "; then
  echo "已挂载：$MOUNT_POINT"
else
  echo "==> 挂载 $BUNDLE"
  hdiutil attach "$BUNDLE" >/dev/null
  sleep 2
  echo "    ok"
fi

df -h "$MOUNT_POINT" | tail -1
