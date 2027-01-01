#!/usr/bin/env python3
"""استقرار رلهٔ کور Ai Massages روی Cloudflare حساب کیوان.

بدون پرچم --yes-deploy هیچ درخواستی به حساب نمی‌رود و فقط توضیح
داده می‌شود چه اتفاقی می‌افتد. توکن از مسیر امن dynamic_credentials
می‌آید و هرگز چاپ/ذخیره نمی‌شود. بعد از استقرار، نشانی رله چاپ
می‌شود تا در AI_MASSAGES_RELAYS کانکتور sms-peer گذاشته شود.
"""
import json
import pathlib
import sys
import urllib.request
import uuid

sys.path.insert(0, "/opt/muse/skills/custom-connector-setup/bin")
from dynamic_credentials import add_surrogate_to_request, read_json_response

SCRIPT_NAME = "ai-massages-relay"
WORKER_JS = pathlib.Path(__file__).with_name("worker.js")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise RuntimeError("redirect refused")


def call(method, path, body=None, content_type=None):
    req = urllib.request.Request(
        f"https://api.cloudflare.com/client/v4{path}", data=body, method=method
    )
    if content_type:
        req.add_header("Content-Type", content_type)
    add_surrogate_to_request(req, "custom.cloudflare-api",
                             allowed_hosts=["api.cloudflare.com"])
    with urllib.request.build_opener(NoRedirect()).open(req, timeout=120) as r:
        return read_json_response(r)


def main():
    if "--yes-deploy" not in sys.argv:
        print("استقرار انجام نشد. این اسکریپت با --yes-deploy روی حساب "
              "Cloudflare کیوان این کارها را می‌کند:")
        print(f"  ۱) ساخت/به‌روزرسانی Worker با نام {SCRIPT_NAME} "
              "(کد worker.js همین پوشه)")
        print("  ۲) ساخت Durable Object class با نام RelayRoom "
              "(SQLite-backed، پلن رایگان؛ رله هیچ داده‌ای ذخیره نمی‌کند)")
        print("  ۳) فعال‌کردن زیردامنهٔ workers.dev برای همین Worker")
        print("  ۴) با --tcp-token-file گذاشتن secret مسیر /tcp تلگرام (بدون چاپ توکن)")
        print("بعد نشانی wss رله چاپ می‌شود تا در AI_MASSAGES_RELAYS "
              "کانکتور sms-peer گذاشته شود.")
        return 0

    accounts = call("GET", "/accounts")["result"]
    if not accounts:
        print("حساب Cloudflare پیدا نشد؛ اتصال توکن را بررسی کن.")
        return 1
    account = accounts[0]["id"]
    base = f"/accounts/{account}"

    metadata = {
        "main_module": "worker.js",
        "compatibility_date": "2025-11-04",
        "bindings": [{
            "type": "durable_object_namespace",
            "name": "RELAY_ROOM",
            "class_name": "RelayRoom",
        }],
        "migrations": {"new_tag": "v1", "new_sqlite_classes": ["RelayRoom"]},
    }
    boundary = uuid.uuid4().hex
    parts = []

    def part(name, data, filename=None, ctype="application/octet-stream"):
        head = f"--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\""
        if filename:
            head += f"; filename=\"{filename}\""
        head += f"\r\nContent-Type: {ctype}\r\n\r\n"
        return head.encode() + data + b"\r\n"

    body = part("metadata", json.dumps(metadata).encode(),
                ctype="application/json")
    body += part("worker.js", WORKER_JS.read_bytes(), "worker.js",
                 "application/javascript+module")
    body += f"--{boundary}--\r\n".encode()
    res = call("PUT", f"{base}/workers/scripts/{SCRIPT_NAME}", body,
               f"multipart/form-data; boundary={boundary}")
    print("worker deployed:", res.get("success"))
    if not res.get("success"):
        print(json.dumps(res.get("errors"), ensure_ascii=False))
        return 1

    # توکن مسیر /tcp تلگرام: فقط از فایل محلی 0600 خوانده و به‌صورت
    # secret روی Worker گذاشته می‌شود؛ هرگز چاپ یا داخل سورس ذخیره نمی‌شود.
    if "--tcp-token-file" in sys.argv:
        token_path = pathlib.Path(sys.argv[sys.argv.index("--tcp-token-file") + 1])
        token = token_path.read_text().strip()
        if len(token) < 32:
            print("توکن /tcp کوتاه است؛ secret گذاشته نشد.")
            return 1
        sec = call("PUT", f"{base}/workers/scripts/{SCRIPT_NAME}/secrets",
                   json.dumps({"name": "TCP_RELAY_TOKEN", "type": "secret_text",
                               "text": token}).encode(), "application/json")
        print("tcp secret set:", sec.get("success"))
        if not sec.get("success"):
            print(json.dumps(sec.get("errors"), ensure_ascii=False))
            return 1

    sub = call("GET", f"{base}/workers/subdomain")["result"]["subdomain"]
    call("POST", f"{base}/workers/scripts/{SCRIPT_NAME}/subdomain",
         json.dumps({"enabled": True}).encode(), "application/json")
    relay = f"wss://{SCRIPT_NAME}.{sub}.workers.dev/relay"
    print("relay:", relay)
    print("در کانکتور sms-peer بگذار:")
    print(f'AI_MASSAGES_RELAYS="{relay},wss://nos.lol,wss://relay.primal.net,wss://relay.snort.social"')
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
