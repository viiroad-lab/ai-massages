#!/usr/bin/env python3
"""Deploy the Ai Massages blind relay to YOUR Cloudflare account.

Usage:
  CLOUDFLARE_API_TOKEN=... CLOUDFLARE_ACCOUNT_ID=... \
    python3 deploy-cloudflare.py --yes-deploy

The token needs Workers Scripts:Edit on your account. It is read from
the environment only, never printed or stored. Without --yes-deploy
nothing is sent to your account. Alternatively: `npx wrangler deploy`
inside ../cloudflare-relay.
"""
import json, os, pathlib, sys, urllib.request, uuid

SCRIPT = "ai-massages-relay"
WORKER = pathlib.Path(__file__).resolve().parent.parent / "cloudflare-relay" / "worker.js"

def call(method, path, body=None, ctype=None):
    req = urllib.request.Request(
        f"https://api.cloudflare.com/client/v4{path}", data=body, method=method)
    req.add_header("Authorization", f"Bearer {os.environ['CLOUDFLARE_API_TOKEN']}")
    if ctype:
        req.add_header("Content-Type", ctype)
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.load(r)

def main():
    if "--yes-deploy" not in sys.argv:
        print("Dry run. With --yes-deploy this creates/updates Worker "
              f"'{SCRIPT}' (Workers + Durable Objects, free plan, stores nothing) "
              "on YOUR Cloudflare account and enables its workers.dev subdomain.")
        return 0
    account = os.environ.get("CLOUDFLARE_ACCOUNT_ID", "")
    if not account or not os.environ.get("CLOUDFLARE_API_TOKEN"):
        print("Set CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID first.")
        return 1
    base = f"/accounts/{account}"
    metadata = {
        "main_module": "worker.js", "compatibility_date": "2025-11-04",
        "bindings": [{"type": "durable_object_namespace", "name": "RELAY_ROOM",
                      "class_name": "RelayRoom"}],
        "migrations": {"new_tag": "v1", "new_sqlite_classes": ["RelayRoom"]},
    }
    b = uuid.uuid4().hex
    def part(name, data, filename=None, ctype="application/octet-stream"):
        h = f'--{b}\r\nContent-Disposition: form-data; name="{name}"'
        if filename: h += f'; filename="{filename}"'
        h += f"\r\nContent-Type: {ctype}\r\n\r\n"
        return h.encode() + data + b"\r\n"
    body = part("metadata", json.dumps(metadata).encode(), ctype="application/json")
    body += part("worker.js", WORKER.read_bytes(), "worker.js",
                 "application/javascript+module")
    body += f"--{b}--\r\n".encode()
    res = call("PUT", f"{base}/workers/scripts/{SCRIPT}", body,
               f"multipart/form-data; boundary={b}")
    print("worker deployed:", res.get("success"))
    if not res.get("success"):
        print(json.dumps(res.get("errors"))); return 1
    sub = call("GET", f"{base}/workers/subdomain")["result"]["subdomain"]
    call("POST", f"{base}/workers/scripts/{SCRIPT}/subdomain",
         json.dumps({"enabled": True}).encode(), "application/json")
    relay = f"wss://{SCRIPT}.{sub}.workers.dev/relay"
    print("relay:", relay)
    print("Put it first in AI_MASSAGES_RELAYS (connector bin/sms-peer.sh), then pair again:")
    print(f'AI_MASSAGES_RELAYS="{relay},wss://nos.lol,wss://relay.primal.net,wss://relay.snort.social"')
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
