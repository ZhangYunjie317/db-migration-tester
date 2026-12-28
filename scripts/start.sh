#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

PORT="${PORT:-8080}"
DATA_DIR="${DATA_DIR:-$(pwd)/migration-data}"
JAVA_OPTS="${JAVA_OPTS:--Xms256m -Xmx1024m}"
if [ -z "${JAR_FILE:-}" ]; then
  if [ -f "$(pwd)/db-migration-tester-0.10.0.jar" ]; then
    JAR_FILE="$(pwd)/db-migration-tester-0.10.0.jar"
  else
    JAR_FILE="$(ls -1r "$(pwd)"/db-migration-tester-*.jar 2>/dev/null | head -n 1 || true)"
    if [ -z "$JAR_FILE" ]; then
      if [ -f "$(pwd)/db-migration-tester.jar" ]; then
        JAR_FILE="$(pwd)/db-migration-tester.jar"
      else
        JAR_FILE="$(pwd)/db-migration-tester-0.10.0.jar"
      fi
    fi
  fi
fi
PID_FILE="$(pwd)/app.pid"
OUT_LOG="$(pwd)/app.log"

if [ ! -f "$JAR_FILE" ]; then
  echo "[错误] 未找到 JAR 文件: $JAR_FILE" >&2
  exit 1
fi

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"

if [ -f "$PID_FILE" ]; then
  OLD_PID="$(cat "$PID_FILE" 2>/dev/null || true)"
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    echo "[提示] DB Migration Tester 已在运行中 (PID: $OLD_PID)，端口: $PORT"
    exit 0
  fi
  rm -f "$PID_FILE"
fi

echo "正在启动 DB Migration Tester (端口: $PORT, 数据目录: $DATA_DIR) ..."
nohup "$JAVA_BIN" $JAVA_OPTS -jar "$JAR_FILE" --port="$PORT" --data="$DATA_DIR" >"$OUT_LOG" 2>&1 &
NEW_PID=$!
echo "$NEW_PID" > "$PID_FILE"

for _ in $(seq 1 60); do
  if ! kill -0 "$NEW_PID" 2>/dev/null; then
    echo "[错误] 进程已退出，最近日志:" >&2
    tail -n 30 "$OUT_LOG" >&2 || true
    rm -f "$PID_FILE"
    exit 1
  fi
  if curl -fsS "http://127.0.0.1:${PORT}/" >/dev/null 2>&1; then
    echo "[成功] DB Migration Tester 已启动 (PID: $NEW_PID): http://0.0.0.0:${PORT}"
    exit 0
  fi
  sleep 0.5
done

echo "[提示] 进程已启动 (PID: $NEW_PID)，请稍后查看日志: $OUT_LOG"
