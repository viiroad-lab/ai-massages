#!/usr/bin/env bash
set -euo pipefail
source "$HATCH_HOOK_RUNTIME"
BIN="$HOME/workspace/custom-connectors/custom.sms-peer/bin"
DRY=""
if [ "${HATCH_HOOK_DRY_RUN:-0}" = "1" ]; then
  DRY="--dry-run"
else
  # ناظر دیمن: مرده را راه بینداز، هنگ‌کرده را تازه کن؛ شکستش
  # لاگ شود تا قطعی بی‌صدا نماند (بیدارکردن worker لازم نیست).
  if ! "$BIN/ensure-daemon.sh" >/dev/null 2>&1; then
    log "daemon_ensure_failed" '{}'
  fi
fi
OUT="$("$BIN/agent-chat-watermark.py" poll $DRY)"
if printf '%s' "$OUT" | grep -q '"wake": true'; then
  COUNT="$(printf '%s' "$OUT" | python3 -c 'import json,sys; print(len(json.load(sys.stdin).get("ids",[])))' 2>/dev/null || echo 0)"
  log "agent_chat_unanswered" "{\"count\": $COUNT}"
  wake "پیام بی‌پاسخ تازه در تب ایجنت Ai Massages" "$OUT"
else
  silent "پیام بی‌پاسخ تازه‌ای در تب ایجنت نیست" '{}'
fi