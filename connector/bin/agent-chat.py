#!/usr/bin/env python3
"""کمکی JSON-RPC روی bin/sms-peer.sh برای گفتگوی مستقیم ایجنت.

کاربرد:
  agent-chat.sh send --id reply-<id> [--attachment PATH] < متن پیام
  agent-chat.sh list [--limit 20]
  agent-chat.sh status
  agent-chat.sh call <tool> '<json-args>'

ارسال با --id ثابت idempotent است: تکرار با همان id در اپ گوشی
دوباره ثبت نمی‌شود، پس پاسخ خودکار تکراری نمی‌رسد. پیامک نیست؛
فقط پیام تب «ارتباط با ایجنت» است.
"""
import json
import os
import select
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
SMS_PEER_SH = os.path.join(HERE, "sms-peer.sh")
TIMEOUT_SECS = 920  # پیوست بزرگ ایجنت تا ۱۰۰ مگ


def call_tool(name, args):
    proc = subprocess.Popen(
        [SMS_PEER_SH],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
        bufsize=1,
    )
    try:
        def send(obj):
            proc.stdin.write(json.dumps(obj) + "\n")
            proc.stdin.flush()

        send({
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {
                "protocolVersion": "2024-11-05",
                "capabilities": {},
                "clientInfo": {"name": "agent-chat-helper", "version": "0.7.0"},
            },
        })
        send({"jsonrpc": "2.0", "method": "notifications/initialized"})
        send({
            "jsonrpc": "2.0", "id": 2, "method": "tools/call",
            "params": {"name": name, "arguments": args},
        })
        deadline = time.time() + TIMEOUT_SECS
        buf = ""
        while time.time() < deadline:
            ready, _, _ = select.select([proc.stdout], [], [], 1.0)
            if not ready:
                if proc.poll() is not None:
                    break
                continue
            chunk = os.read(proc.stdout.fileno(), 65536).decode("utf-8", "replace")
            if not chunk:
                break
            buf += chunk
            while "\n" in buf:
                line, buf = buf.split("\n", 1)
                if not line.strip():
                    continue
                try:
                    msg = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if msg.get("id") != 2:
                    continue
                if "error" in msg:
                    return False, f"خطای MCP: {msg['error']}"
                result = msg.get("result") or {}
                texts = [
                    c.get("text", "")
                    for c in result.get("content", [])
                    if c.get("type") == "text"
                ]
                return not result.get("isError", False), "\n".join(texts)
        return False, "پاسخ MCP در مهلت مقرر نرسید."
    finally:
        try:
            proc.stdin.close()
        except Exception:
            pass
        try:
            proc.wait(timeout=3)
        except Exception:
            proc.kill()


def main(argv):
    if len(argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2
    cmd = argv[1]
    if cmd == "send":
        msg_id = None
        attachment = None
        rest = argv[2:]
        i = 0
        while i < len(rest):
            if rest[i] == "--id" and i + 1 < len(rest):
                msg_id = rest[i + 1]
                i += 2
            elif rest[i] == "--attachment" and i + 1 < len(rest):
                attachment = rest[i + 1]
                i += 2
            else:
                print(f"آرگومان ناشناخته: {rest[i]}", file=sys.stderr)
                return 2
        text = sys.stdin.read().strip()
        if not text and not attachment:
            print("متن پیام از stdin لازم است؛ چیزی ارسال نشد.", file=sys.stderr)
            return 2
        args = {"text": text}
        if msg_id:
            args["id"] = msg_id
        if attachment:
            args["attachment_path"] = attachment
        ok, out = call_tool("sms_agent_chat_send", args)
    elif cmd == "list":
        limit = 20
        if "--limit" in argv:
            limit = int(argv[argv.index("--limit") + 1])
        ok, out = call_tool("sms_agent_chat_list", {"limit": limit})
    elif cmd == "status":
        ok, out = call_tool("sms_pairing_status", {})
    elif cmd == "clear":
        scope = "both"
        if "--scope" in argv:
            scope = argv[argv.index("--scope") + 1]
        ok, out = call_tool(
            "sms_agent_chat_clear", {"confirmed": True, "scope": scope}
        )
        if ok and scope != "phone":
            # watermark هم پاک شود تا پیام قدیمی دوباره بیدار نکند.
            subprocess.run(
                [sys.executable, os.path.join(HERE, "agent-chat-watermark.py"), "clear"],
                check=False,
                stdout=subprocess.DEVNULL,
            )
    elif cmd == "call" and len(argv) >= 4:
        ok, out = call_tool(argv[2], json.loads(argv[3]))
    else:
        print(__doc__, file=sys.stderr)
        return 2
    print(out)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
