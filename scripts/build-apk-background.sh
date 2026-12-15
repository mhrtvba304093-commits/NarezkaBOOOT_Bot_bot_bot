#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STATE_DIR="$ROOT/app/build/manual/background"
PID_FILE="$STATE_DIR/build.pid"
LOG_FILE="$STATE_DIR/build.log"
STATUS_FILE="$STATE_DIR/exit-code"

usage() {
  echo "Usage: $0 {start|status|logs}"
}

command="${1:-start}"
mkdir -p "$STATE_DIR"

case "$command" in
  start)
    if [[ -f "$PID_FILE" && ! -f "$STATUS_FILE" ]]; then
      old_pid="$(cat "$PID_FILE" 2>/dev/null || true)"
      if [[ -n "$old_pid" ]] && kill -0 "$old_pid" 2>/dev/null; then
        echo "APK build already running (PID $old_pid)."
        echo "Log: $LOG_FILE"
        exit 0
      fi
    fi
    rm -f "$STATUS_FILE" "$LOG_FILE"
    nohup bash -c '
      root="$1"
      log="$2"
      status="$3"
      "$root/scripts/build-apk.sh" >"$log" 2>&1
      result=$?
      temp="$status.tmp.$$"
      printf "%s\n" "$result" >"$temp"
      mv "$temp" "$status"
      exit "$result"
    ' _ "$ROOT" "$LOG_FILE" "$STATUS_FILE" >/dev/null 2>&1 </dev/null &
    pid=$!
    printf '%s\n' "$pid" >"$PID_FILE"
    echo "APK build started in the background (PID $pid)."
    echo "Check: $ROOT/scripts/build-apk-background.sh status"
    echo "Log:   $LOG_FILE"
    ;;
  status)
    if [[ ! -f "$PID_FILE" ]]; then
      echo "No background APK build is recorded."
      exit 1
    fi
    pid="$(cat "$PID_FILE")"
    if [[ ! -f "$STATUS_FILE" ]] && kill -0 "$pid" 2>/dev/null; then
      echo "APK build is running (PID $pid)."
      echo "Log: $LOG_FILE"
      exit 0
    fi
    if [[ -f "$STATUS_FILE" ]]; then
      result="$(cat "$STATUS_FILE")"
      if [[ "$result" == "0" ]]; then
        echo "APK build completed successfully."
        echo "APK: $ROOT/release/narezka-bot-1.2.1-android12+.apk"
        echo "Log: $LOG_FILE"
        exit 0
      fi
      echo "APK build failed (exit code $result)."
      echo "Log: $LOG_FILE"
      exit "$result"
    fi
    echo "The build process stopped before recording its result. See: $LOG_FILE"
    exit 1
    ;;
  logs)
    if [[ ! -f "$LOG_FILE" ]]; then
      echo "No build log yet."
      exit 1
    fi
    tail -n 80 "$LOG_FILE"
    ;;
  *)
    usage >&2
    exit 2
    ;;
esac
