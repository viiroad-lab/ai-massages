#!/usr/bin/env bash
# ارسال/خواندن گفتگوی مستقیم ایجنت از راه MCP (پیامک نیست).
#   agent-chat.sh send --id reply-<id> < متن
#   agent-chat.sh list [--limit 20] | status
exec python3 "$(dirname "$0")/agent-chat.py" "$@"
