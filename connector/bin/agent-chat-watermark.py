#!/usr/bin/env python3
"""Watermark پاسخ خودکار تب ایجنت: پیام بی‌پاسخ را یک بار claim می‌کند.

  agent-chat-watermark.py poll [--dry-run]
      state.json را می‌خواند؛ پیام‌های agent_chat که نه answered
      شده‌اند و نه در ۱۰ دقیقهٔ اخیر claim، claim و به‌صورت JSON
      چاپ می‌شوند: {"wake": true, "ids": [...], "messages": [...]}
      اگر پیام تازه‌ای نباشد: {"wake": false}
  agent-chat-watermark.py mark-answered <id>...
      بعد از ارسال موفق پاسخ صدا زده می‌شود؛ پیام دوباره بیدار نمی‌کند.
  agent-chat-watermark.py release <id>...
      claim را آزاد می‌کند تا poll بعدی دوباره بیدار کند (خطای ارسال).
  agent-chat-watermark.py clear
      answered/claimed پاک می‌شود؛ همراه پاک‌کردن چت ایجنت
      (sms_agent_chat_clear) تا وضعیت کهنه نماند.

claim پیش از بیدارکردن worker ثبت می‌شود تا poll پنج‌ثانیه‌ای
در طول پاسخ‌گویی، worker دوم نسازد و پاسخ تکراری نرود. اگر worker
بمیرد، claim بعد از ۱۰ دقیقه منقضی و پیام دوباره بیدار می‌شود.
"""
import fcntl
import json
import os
import sys
import time

HOME_DIR = os.environ.get(
    "AI_MASSAGES_HOME",
    os.path.expanduser("~/.local/state/ai-massages"),
)
STATE_PATH = os.path.join(HOME_DIR, "state.json")
WM_PATH = os.path.join(HOME_DIR, "agent-chat-watermark.json")
CLAIM_TTL_SECS = 600
MAX_ANSWERED = 1000
MAX_TEXT = 3000


def load_wm():
    try:
        with open(WM_PATH) as f:
            wm = json.load(f)
    except Exception:
        wm = {}
    wm.setdefault("answered", [])
    wm.setdefault("claimed", {})
    return wm


def save_wm(wm):
    wm["answered"] = wm["answered"][-MAX_ANSWERED:]
    tmp = WM_PATH + f".tmp.{os.getpid()}"
    with open(tmp, "w") as f:
        json.dump(wm, f, ensure_ascii=False)
    os.chmod(tmp, 0o600)
    os.replace(tmp, WM_PATH)


def locked(fn):
    os.makedirs(HOME_DIR, exist_ok=True)
    with open(WM_PATH + ".lock", "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        return fn()


def poll(dry_run):
    def run():
        try:
            with open(STATE_PATH) as f:
                state = json.load(f)
        except Exception as e:
            print(json.dumps({"wake": False, "error": str(e)}, ensure_ascii=False))
            return 0
        wm = load_wm()
        now = int(time.time())
        answered = set(wm["answered"])
        claimed = {
            k: v for k, v in wm["claimed"].items()
            if now - int(v) < CLAIM_TTL_SECS
        }
        messages = []
        for event in state.get("events", []):
            result = event.get("result") or {}
            if result.get("type") != "agent_chat":
                continue
            msg_id = result.get("id") or event.get("id")
            if not msg_id or msg_id in answered or msg_id in claimed:
                continue
            att = result.get("attachment") or {}
            messages.append({
                "id": msg_id,
                "text": (result.get("text") or "")[:MAX_TEXT],
                "ts": result.get("ts"),
                "attachment": (
                    {"name": att.get("name"), "mime": att.get("mime")}
                    if att else None
                ),
            })
        if not messages:
            if not dry_run and claimed != wm["claimed"]:
                wm["claimed"] = claimed
                save_wm(wm)
            print(json.dumps({"wake": False}, ensure_ascii=False))
            return 0
        if not dry_run:
            for m in messages:
                claimed[m["id"]] = now
            wm["claimed"] = claimed
            save_wm(wm)
        print(json.dumps(
            {"wake": True,
             "ids": [m["id"] for m in messages],
             "messages": messages},
            ensure_ascii=False,
        ))
        return 0
    return locked(run)


def mark(ids, answered):
    def run():
        wm = load_wm()
        for msg_id in ids:
            wm["claimed"].pop(msg_id, None)
            if answered and msg_id not in wm["answered"]:
                wm["answered"].append(msg_id)
        save_wm(wm)
        print(json.dumps({"ok": True, "ids": ids}, ensure_ascii=False))
        return 0
    return locked(run)


def main(argv):
    if len(argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2
    cmd = argv[1]
    if cmd == "poll":
        return poll("--dry-run" in argv)
    if cmd == "mark-answered" and len(argv) > 2:
        return mark(argv[2:], answered=True)
    if cmd == "release" and len(argv) > 2:
        return mark(argv[2:], answered=False)
    if cmd == "clear":
        def run_clear():
            save_wm({"answered": [], "claimed": {}})
            print(json.dumps({"ok": True, "cleared": True}, ensure_ascii=False))
            return 0
        return locked(run_clear)
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
