#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

PID_FILE="$(pwd)/app.pid"
STOPPED=0

if [ -f "$PID_FILE" ]; then
  PID="$(cat "$PID_FILE" 2>/dev/null || true)"
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    echo "正在停止 DB Migration Tester (PID: $PID) ..."
    kill "$PID" 2>/dev/null || true
    for _ in $(seq 1 40); do
      if ! kill -0 "$PID" 2>/dev/null; then
        break
      fi
      sleep 0.25
    done
    if kill -0 "$PID" 2>/dev/null; then
      kill -9 "$PID" 2>/dev/null || true
    fi
    STOPPED=1
  fi
  rm -f "$PID_FILE"
fi

if [ "$STOPPED" -eq 1 ]; then
  echo "[完成] DB Migration Tester 已关闭。"
else
  echo "[提示] 未发现正在运行的 DB Migration Tester 进程。"
fi
