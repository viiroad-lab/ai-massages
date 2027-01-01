#!/usr/bin/env bash
# ناظر دیمن اتصال Ai Massages: اگر مرده راهش می‌اندازد و اگر
# هنگ کرده (ضربان کهنه ولی پروسه زنده) می‌کشد و تازه‌اش می‌کند.
# hook هر ۵ ثانیه صدایش می‌زند؛ اجرای تکراری بی‌خطر است (قفل
# تک‌نمونه‌ای داخل خود دیمن است).
set -uo pipefail
HOME_DIR="${AI_MASSAGES_HOME:-$HOME/.local/state/ai-massages}"
BIN="$(cd "$(dirname "$0")" && pwd)"
HB="$HOME_DIR/agent-daemon.heartbeat"
mkdir -p "$HOME_DIR"

# سریال‌سازی ناظرها: hook هر ۵ ثانیه و ابزارهای MCP ممکن است هم‌زمان
# صدا بزنند؛ بدون قفل، یکی دیمن هنگ‌کرده را می‌کشت و دیگری هم‌زمان
# نمونهٔ تازه می‌ساخت و ضربان‌ها قاطی می‌شد. قفل تک‌نمونه‌ای خود
# دیمن پشتیبان دوم است.
exec 9>"$HOME_DIR/ensure-daemon.lock"
if ! flock -w 10 9; then
  echo "قفل ناظر دیمن آزاد نشد" >&2
  exit 1
fi

log_line() {
  printf '[ai-massages ensure %s] %s\n' "$(date +%s)" "$1" >> "$HOME_DIR/agent-daemon.log" 2>/dev/null || true
}

read_hb() { # pid ts
  python3 - "$HB" <<'PY' 2>/dev/null || echo "0 0"
import json, sys
try:
    d = json.load(open(sys.argv[1]))
    print(int(d.get("pid", 0)), int(d.get("ts", 0)))
except Exception:
    print("0 0")
PY
}

is_daemon_pid() {
  local pid="$1"
  [ "$pid" -gt 0 ] 2>/dev/null || return 1
  [ -r "/proc/$pid/cmdline" ] || return 1
  tr '\0' ' ' < "/proc/$pid/cmdline" | grep -q "sms-mcp" || return 1
  tr '\0' ' ' < "/proc/$pid/cmdline" | grep -q -- "--agent-daemon" || return 1
  return 0
}

read -r PID TS <<< "$(read_hb)"
NOW="$(date +%s)"
AGE=$((NOW - TS))

# ضربان از آینده (پرش ساعت) هم کهنه حساب می‌شود.
if is_daemon_pid "$PID" && [ "$AGE" -ge -60 ] && [ "$AGE" -lt 20 ]; then
  echo "دیمن اتصال زنده است (pid=$PID، ضربان ${AGE} ثانیه پیش)"
  exit 0
fi

if is_daemon_pid "$PID"; then
  # پروسه زنده ولی ضربان کهنه است: هنگ کرده؛ بکش و تازه کن.
  echo "دیمن اتصال هنگ کرده (pid=$PID، ضربان ${AGE} ثانیه پیش)؛ کشته و دوباره راه‌اندازی می‌شود"
  log_line "دیمن هنگ‌کرده کشته شد (pid=$PID، ضربان ${AGE} ثانیه پیش)"
  kill "$PID" 2>/dev/null || true
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    [ -r "/proc/$PID/cmdline" ] || break
    sleep 0.3
  done
  kill -9 "$PID" 2>/dev/null || true
  rm -f "$HOME_DIR/agent-daemon.sock"
fi

log_line "دیمن اتصال راه‌اندازی می‌شود (setsid)"
# 9>&- حیاتی است: وگرنه دیمن قفل ناظر را به ارث می‌برد و تا ابد
# نگه می‌دارد و همهٔ ensureهای بعدی بی‌صدا رد می‌شوند.
setsid nohup "$BIN/sms-peer.sh" --agent-daemon \
  >> "$HOME_DIR/agent-daemon.log" 2>&1 < /dev/null 9>&- &

# تا ۸ ثانیه منتظر ضربان تازه بمان (نخ ضربان هر ۵ ثانیه می‌نویسد).
for _ in $(seq 1 40); do
  read -r PID TS <<< "$(read_hb)"
  NOW="$(date +%s)"
  if is_daemon_pid "$PID" && [ $((NOW - TS)) -ge -60 ] && [ $((NOW - TS)) -lt 20 ]; then
    echo "دیمن اتصال راه‌اندازی شد (pid=$PID)"
    exit 0
  fi
  sleep 0.2
done
log_line "دیمن اتصال در مهلت مقرر ضربان نزد"
echo "دیمن اتصال راه‌اندازی نشد؛ لاگ: $HOME_DIR/agent-daemon.log" >&2
exit 1
