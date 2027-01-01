#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

PORT="${PORT:-8080}"
PID_FILE="$(pwd)/app.pid"
STOPPED=0
STOPPED_PIDS=""

get_proc_cmdline() {
  local pid="$1"
  ps -ww -p "$pid" -o args= 2>/dev/null || ps -p "$pid" -o args= 2>/dev/null || true
}

is_our_jar_proc() {
  local pid="$1"
  local cmdline
  local jar_re='db-migration-tester(-[^[:space:]"'\''/]+)?\.jar'
  cmdline="$(get_proc_cmdline "$pid")"
  [[ "$cmdline" =~ $jar_re ]]
}

proc_matches_port() {
  local pid="$1"
  local port="$2"
  local cmdline
  local jar_re='db-migration-tester(-[^[:space:]"'\''/]+)?\.jar'
  local port_re='(^|[[:space:]"'\''])(--port=|--server\.port=|-Dserver\.port=)([0-9]+)([[:space:]"'\'']|$)'
  cmdline="$(get_proc_cmdline "$pid")"
  if ! [[ "$cmdline" =~ $jar_re ]]; then
    return 1
  fi
  if [[ "$cmdline" =~ $port_re ]]; then
    [ "${BASH_REMATCH[3]}" = "$port" ]
    return $?
  fi
  [ "$port" = "8080" ]
}

is_already_stopped() {
  local pid="$1"
  [[ " $STOPPED_PIDS " == *" $pid "* ]]
}

stop_pid_gracefully() {
  local pid="$1"
  if ! [[ "$pid" =~ ^[0-9]+$ ]] || [ "$pid" = "$$" ]; then
    return 0
  fi
  if is_already_stopped "$pid"; then
    return 0
  fi
  if ! kill -0 "$pid" 2>/dev/null; then
    return 0
  fi
  if ! is_our_jar_proc "$pid"; then
    return 0
  fi

  echo "正在停止 DB Migration Tester (端口: $PORT, PID: $pid) ..."
  kill -TERM "$pid" 2>/dev/null || true
  for _ in $(seq 1 40); do
    if ! kill -0 "$pid" 2>/dev/null; then
      break
    fi
    sleep 0.25
  done
  if kill -0 "$pid" 2>/dev/null; then
    kill -KILL "$pid" 2>/dev/null || true
  fi
  STOPPED=1
  STOPPED_PIDS="$STOPPED_PIDS $pid"
}

find_listen_pids() {
  local port="$1"
  local pids=""
  if command -v lsof >/dev/null 2>&1; then
    pids="$(lsof -tiTCP:"$port" -sTCP:LISTEN 2>/dev/null || true)"
  fi
  if [ -z "$pids" ] && command -v ss >/dev/null 2>&1; then
    pids="$({ ss -ltnp "sport = :$port" 2>/dev/null | grep -oE 'pid=[0-9]+' | cut -d= -f2; } || true)"
  fi
  printf '%s\n' "$pids" | awk '/^[0-9]+$/ && !seen[$0]++'
}

FILE_PID=""
if [ -f "$PID_FILE" ]; then
  FILE_PID="$(head -n 1 "$PID_FILE" 2>/dev/null | tr -d '[:space:]' || true)"
  if [[ "$FILE_PID" =~ ^[0-9]+$ ]] && kill -0 "$FILE_PID" 2>/dev/null; then
    if proc_matches_port "$FILE_PID" "$PORT"; then
      stop_pid_gracefully "$FILE_PID"
    fi
  fi
fi

if [ "$STOPPED" -eq 0 ]; then
  while IFS= read -r pid; do
    [ -n "$pid" ] || continue
    if is_our_jar_proc "$pid"; then
      stop_pid_gracefully "$pid"
    fi
  done < <(find_listen_pids "$PORT")
fi

if [ "$STOPPED" -eq 0 ] && command -v pgrep >/dev/null 2>&1; then
  while IFS= read -r pid; do
    [ -n "$pid" ] || continue
    if proc_matches_port "$pid" "$PORT"; then
      stop_pid_gracefully "$pid"
    fi
  done < <(pgrep -f "[d]b-migration-tester(-[^[:space:]/]+)?\.jar" 2>/dev/null || true)
fi

if [ -f "$PID_FILE" ]; then
  if ! [[ "$FILE_PID" =~ ^[0-9]+$ ]] || is_already_stopped "$FILE_PID" || ! kill -0 "$FILE_PID" 2>/dev/null; then
    rm -f "$PID_FILE"
  fi
fi

if [ "$STOPPED" -eq 1 ]; then
  echo "[完成] DB Migration Tester (端口 $PORT) 已关闭。"
else
  echo "[提示] 未发现监听端口 $PORT 的 DB Migration Tester 进程。"
fi
