#!/usr/bin/env bash
# Ai Massages MCP launcher. Set AI_MASSAGES_RELAYS to put your own
# Cloudflare Worker relay first; public relays are the fallback.
export AI_MASSAGES_RELAYS="${AI_MASSAGES_RELAYS:-wss://nos.lol,wss://relay.primal.net,wss://relay.snort.social,wss://relay.damus.io}"
BIN="${AI_MASSAGES_MCP_BIN:-$HOME/workspace/textbee-rebuild/dist/sms-mcp}"
exec "$BIN" "$@"
