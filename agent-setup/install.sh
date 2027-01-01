#!/usr/bin/env bash
# Ai Massages — agent-side automatic installer.
# Run by Muse (or any agent) right after receiving this folder:
#   bash agent-setup/install.sh [--with-cloudflare]
# It installs the project, connector and skill into the agent workspace,
# builds the MCP binary if cargo exists, starts the persistent daemon,
# installs the reply hook, and optionally deploys your own Cloudflare
# Worker relay (needs CLOUDFLARE_API_TOKEN + CLOUDFLARE_ACCOUNT_ID env,
# or a connected Cloudflare connector token — never hard-code secrets).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WS="${AI_MASSAGES_WORKSPACE:-$HOME/workspace}"
PROJ="$WS/textbee-rebuild"
CONN="$WS/custom-connectors/custom.sms-peer"
SKILL="$WS/custom-skills/sms-peer"
STATE="${AI_MASSAGES_HOME:-$HOME/.local/state/ai-massages}"
mkdir -p "$PROJ" "$CONN/bin" "$SKILL" "$STATE" "$PROJ/dist"
chmod 700 "$STATE" || true

echo "== 1) project source -> $PROJ"
cp -r "$ROOT"/{Cargo.toml,Cargo.lock,LICENSE,DESIGN.md,README-fa.md,android,crates,cloudflare-relay,docs} "$PROJ/" 2>/dev/null || \
  cp -r "$ROOT"/android "$ROOT"/crates "$ROOT"/cloudflare-relay "$ROOT"/docs "$PROJ/"
cp "$ROOT"/Cargo.toml "$ROOT"/Cargo.lock "$ROOT"/LICENSE "$PROJ/" 2>/dev/null || true
[ -f "$ROOT/dist/ai-massages.apk" ] && cp "$ROOT/dist/ai-massages.apk" "$PROJ/dist/sms-peer.apk"
[ -f "$ROOT/dist/sms-mcp" ] && cp "$ROOT/dist/sms-mcp" "$PROJ/dist/sms-mcp" && chmod +x "$PROJ/dist/sms-mcp"

echo "== 2) build MCP (if cargo available)"
if command -v cargo >/dev/null 2>&1; then
  (cd "$PROJ" && cargo build --release -p sms-mcp && cp target/release/sms-mcp dist/sms-mcp)
else
  echo "cargo not found: using bundled dist/sms-mcp binary if present."
fi

echo "== 3) connector + skill"
cp "$ROOT/connector/CONNECTOR.md" "$ROOT/connector/connector.yaml" "$CONN/"
cp "$ROOT"/connector/bin/* "$CONN/bin/"; chmod +x "$CONN/bin/"*
cp "$ROOT/skill/SKILL.md" "$ROOT/skill/skill.yaml" "$SKILL/"

echo "== 4) Cloudflare relay (optional)"
if [ "${1:-}" = "--with-cloudflare" ]; then
  if [ -n "${CLOUDFLARE_API_TOKEN:-}" ] && [ -n "${CLOUDFLARE_ACCOUNT_ID:-}" ]; then
    python3 "$ROOT/agent-setup/deploy-cloudflare.py" --yes-deploy || \
      echo "Cloudflare deploy failed; public relays still work. See AGENT-SETUP-fa.md."
  else
    echo "Set CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID (your own account,"
    echo "Workers Scripts:Edit permission), then re-run with --with-cloudflare."
    echo "Or deploy manually: cd cloudflare-relay && npx wrangler deploy"
  fi
else
  echo "Skipped. Re-run with --with-cloudflare to deploy your own Worker relay."
  echo "Public Nostr relays work out of the box as fallback."
fi

echo "== 5) persistent daemon + reply hook"
"$CONN/bin/ensure-daemon.sh" || echo "daemon will start on first pairing/hook poll."
if [ -d "$HOME/hooks/scripts" ]; then
  cp "$ROOT/agent-setup/hook-script.sh" "$HOME/hooks/scripts/ai-massages-agent-chat.sh"
  chmod +x "$HOME/hooks/scripts/ai-massages-agent-chat.sh"
  mkdir -p "$HOME/hooks/definitions"
  cp "$ROOT/agent-setup/hook-definition.json" "$HOME/hooks/definitions/ai-massages-agent-chat.json"
  echo "hook installed: ai-massages-agent-chat (poll 5s, auto-reply in agent tab)"
else
  echo "No ~/hooks runtime found: create a 5s poll job running"
  echo "  $CONN/bin/ensure-daemon.sh && $CONN/bin/agent-chat-watermark.py poll"
  echo "and wake the agent with the JSON payload; see hook-definition.json."
fi

echo "== done"
echo "Next: install dist/ai-massages.apk on the phone, set it as default SMS app,"
echo "then ask the agent for a pairing code (sms_pairing_offer) and paste it in"
echo "the app: Settings -> Agent -> Pairing. No real SMS is sent by install."
