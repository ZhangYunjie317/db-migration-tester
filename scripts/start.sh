#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

PORT="${PORT:-8080}"
DATA_DIR="${DATA_DIR:-$(pwd)/migration-data}"
JAVA_OPTS="${JAVA_OPTS:--Xms256m -Xmx1024m}"

find_latest_jar() {
  local dir="$1"
  local f base ver core suffix is_rel major minor patch extra
  for f in "$dir"/db-migration-tester-*.jar; do
    [ -f "$f" ] || continue
    base="${f##*/}"
    ver="${base#db-migration-tester-}"
    ver="${ver%.jar}"
    if [[ "$ver" == *-* ]]; then
      core="${ver%%-*}"
      suffix="${ver#*-}"
      is_rel=0
    else
      core="$ver"
      suffix=""
      is_rel=1
    fi
    IFS='.' read -r major minor patch extra <<< "$core"
    if ! [[ "${major:-}" =~ ^[0-9]+$ ]]; then
      major=0
      minor=0
      patch=0
      extra=0
      is_rel=0
    fi
    [[ "${minor:-}" =~ ^[0-9]+$ ]] || minor=0
    [[ "${patch:-}" =~ ^[0-9]+$ ]] || patch=0
    [[ "${extra:-}" =~ ^[0-9]+$ ]] || extra=0
    printf '%d\t%d\t%d\t%d\t%d\t%s\t%s\n' "$major" "$minor" "$patch" "$extra" "$is_rel" "$suffix" "$f"
  done | LC_ALL=C sort -t $'\t' -k1,1nr -k2,2nr -k3,3nr -k4,4nr -k5,5nr -k6,6r \
    | awk -F'\t' 'NR==1 { out=$7; for (i=8; i<=NF; i++) out=out "\t" $i; print out }'
}

get_proc_cmdline() {
  local pid="$1"
  ps -ww -p "$pid" -o args= 2>/dev/null || ps -p "$pid" -o args= 2>/dev/null || true
}

is_proc_alive() {
  local pid="$1"
  local stat
  [[ "$pid" =~ ^[0-9]+$ ]] || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  stat="$(ps -p "$pid" -o stat= 2>/dev/null | tr -d '[:space:]' || true)"
  [ -n "$stat" ] || return 1
  [[ "$stat" != Z* ]]
}

is_our_jar_proc() {
  local pid="$1"
  local cmdline
  local jar_re='db-migration-tester(-[^[:space:]"'\''/]+)?\.jar'
  cmdline="$(get_proc_cmdline "$pid")"
  [[ "$cmdline" =~ $jar_re ]]
}

if [ -z "${JAR_FILE:-}" ]; then
  if [ -f "$(pwd)/db-migration-tester-0.10.0.jar" ]; then
    JAR_FILE="$(pwd)/db-migration-tester-0.10.0.jar"
  else
    JAR_FILE="$(find_latest_jar "$(pwd)")"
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
  OLD_PID="$(head -n 1 "$PID_FILE" 2>/dev/null | tr -d '[:space:]' || true)"
  if [ -n "$OLD_PID" ] && is_proc_alive "$OLD_PID" && is_our_jar_proc "$OLD_PID"; then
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
  if curl --noproxy '*' -fsS "http://127.0.0.1:${PORT}/" >/dev/null 2>&1; then
    echo "[成功] DB Migration Tester 已启动 (PID: $NEW_PID): http://0.0.0.0:${PORT}"
    exit 0
  fi
  sleep 0.5
done

echo "[提示] 进程已启动 (PID: $NEW_PID)，请稍后查看日志: $OUT_LOG"
