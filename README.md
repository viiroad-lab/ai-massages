[فارسی](README-fa.md)

# Ai Massages

Okay, gossip first, because this app has a story. 📱

Your phone's SMS inbox knows *everything* — bank codes, delivery pings,
that one relative who forwards the same message to twelve groups. And your
AI agent? Brilliant, tireless, and completely locked out of all of it,
sitting on another machine like, "so... any news?" Meanwhile every service
that offers to connect the two wants to park your messages on its own
server first. Rude, honestly.

Ai Massages fixes that little drama. It is an open-source, Persian-first
Android SMS app — yes, it becomes your phone's **default SMS app** — plus a
Rust **MCP server** for your AI agent. The two talk over an end-to-end
encrypted peer channel: a blind WebSocket relay passes sealed envelopes
back and forth and never gets to read a single word. No storing
intermediary, no message warehouse, no nosy middleman. If the phone or the
agent goes offline, the queue waits patiently on that device — and only
there.

And because texting your agent through some third-party bot felt like
passing notes through the whole classroom, the app has its own **Agent
tab**: you chat with your agent directly inside the app, voice notes and
all, over the same encrypted channel.

Now, the formal part. Deep breath. 🤓

---

## Features

### The Android app

- **Default SMS app** with full conversation list and thread view,
  Persian RTL first, English included, Jalali dates where they belong.
- **Liquid Glass UI** — translucent cards, glowing edges, dark / light /
  automatic themes (true AMOLED black in dark mode), selectable
  backgrounds and embedded Persian fonts.
- **Lazy pagination everywhere**: conversations and messages load in pages,
  so a thread with ten thousand messages still opens like it means it.
- **Search** across conversations, with debounced queries.
- **Archive, spam/ads, and blocked sections.** Blocking works per number
  or per specific message; automatic spam rules are editable, with an
  allowlist and one-tap restore. These are local UI categories — nothing
  is deleted behind your back, and spam/blocked sections stay silent (no
  notifications, and hidden from the agent if you set it that way).
- **Swipe actions** (archive / delete with confirmation), a full
  long-press menu for conversations and messages (forward, copy, pin,
  mute, multi-select, …), haptic feedback, and pinch-to-zoom message text.
- **Real delivery status** for every SMS: queued → sent → delivered /
  not delivered / failed. "Sent" is never faked when there is no credit.
- **Single- and dual-SIM** support with per-message SIM selection,
  contacts integration, and notifications (including a minimal, silent
  foreground-service notification that Android insists on).
- **In-app bulk sending** through the same safe queue the agent uses, with
  preview, confirmation, and live queue status (pause / resume / cancel).
- **Agent tab**: direct chat with your AI agent over the encrypted peer
  channel — text, photos, video, voice notes (record and play in-app),
  music, and files up to a practical **100 MB** with chunked transfer,
  offline queueing, and delivery acknowledgements.
- **Extensive agent settings**: pairing with real status/error reporting,
  custom relay entry, agent access limits, and messenger preferences.

### The agent side (MCP server)

- A Rust MCP server over stdio exposing **22 tools**:
  `sms_pairing_offer`, `sms_pairing_status`, `sms_unpair`,
  `sms_device_status`, `sms_list_threads`, `sms_read_thread`,
  `sms_search`, `sms_send`, `sms_bulk_preview`, `sms_bulk_send`,
  `sms_queue_control`, `sms_queue_status`, `sms_get_limits`,
  `sms_set_limits`, `sms_list_contacts`, `sms_search_contacts`,
  `sms_add_relay`, `sms_agent_chat_list`, `sms_agent_chat_send`,
  `sms_agent_voice_reply`, `sms_agent_chat_clear`, `sms_recent_events`.
- **Safe bulk queue**: configurable spacing (default 8 seconds, 3–30 s),
  caps of 30/hour and 200/day per SIM, automatic stop on carrier errors,
  cooldown, automatic resume, and a feedback event after three consecutive
  stops (the classic "the SIM probably has no credit" situation).
- **Dry-run bulk batches** that simulate the whole run locally without
  sending a single real SMS, plus exact previews that flag invalid and
  duplicate numbers before anything happens.
- **Always-on connection**: a dedicated agent daemon owns the encrypted
  session; MCP tools talk to it over local IPC, so short-lived MCP
  processes can never zombie the session. Heartbeats, per-relay watchdogs,
  lost-frame recovery (nack + resend), and automatic reconnect keep it
  alive without polling.
- **Agent-chat reply hook**: a small hook polls every 5 seconds, claims
  unanswered Agent-tab messages with an anti-duplicate watermark, and
  wakes the agent to reply in the same tab.
- **Offline queues on both ends**: confirmed sends wait on the agent
  machine while the phone is offline; incoming SMS events and queue
  feedback wait on the phone. Uncertain sends (connection lost after
  sending, before acknowledgement) are never silently retried, so nobody
  gets the same bulk SMS twice.

## Architecture

```
┌────────────────────────────┐         ┌────────────────────────────┐
│  Android phone             │         │  Agent machine             │
│                            │         │                            │
│  Ai Massages app (Kotlin)  │         │  sms-mcp (Rust, MCP stdio) │
│    └─ sms-native (JNI)     │         │    └─ agent daemon         │
│         ├─ sms-core        │         │         ├─ sms-core        │
│         └─ sms-peer ───────┼── WSS ──┼──────── └─ sms-peer        │
└────────────────────────────┘  blind  └────────────────────────────┘
                                 relay
                    (public Nostr relays and/or your own
                     Cloudflare Worker — ciphertext only)
```

- **`crates/sms-core`** — the Rust core: safe bulk queue policy, wire
  protocol, and agent limit settings. Shared by phone and agent so both
  sides play by exactly the same rules.
- **`crates/sms-peer`** — the peer transport: blind WSS relay + **Noise
  IK** handshake, fixed X25519 identities, a single-key allowlist,
  one-time pairing, frame deduplication/reordering, chunking of large
  payloads, and offline queues.
- **`crates/sms-mcp`** — the MCP stdio server (22 tools), the always-on
  agent daemon, and the separate pairing listener.
- **`crates/sms-native`** — the JNI bridge that runs the Rust core and
  transport inside the Android app (arm64-v8a, armeabi-v7a, x86_64).
- **`android/`** — the Kotlin app. Kotlin exists only where Android
  forces it (default-SMS role, native UI); queue policy and transport
  logic live in Rust.
- **`cloudflare-relay/`** — an optional, free, storage-free relay you
  deploy to **your own** Cloudflare account (Workers + Durable Objects).
- **`connector/`** — agent connector docs and helper scripts (daemon
  supervisor, agent-chat CLI).
- **`skill/`** — the agent skill definition (when to use the tools, and
  the confirmation rules).
- **`agent-setup/`** — the one-command installer, Cloudflare deploy, and
  the reply hook.
- **`dist/`** — a signed universal APK and the prebuilt MCP binary.

### Why a blind relay instead of a pure peer connection?

Honest answer: a pure peer-to-peer link between a phone behind carrier
CGNAT and an agent machine with no public IP, no inbound ports, and
blocked UDP is not a thing. So both sides make **outbound** WSS
connections on port 443 to one or more relays and exchange Noise-encrypted
frames as ephemeral events. The relay cannot read the content, holds no
keys, and stores nothing; topics are derived from the two peers' keys.
Frames are published to all configured relays at once and deduplicated on
arrival, so any single relay can die without taking the conversation with
it. On the phone only outbound WSS/443 is needed, which keeps things
working on filtered networks and with a VPN alike.

## Installation

### 1. The phone app

1. Install `dist/ai-massages.apk` on the phone.
2. Grant the requested permissions and set Ai Massages as the **default
   SMS app** when Android asks.
3. Allow the battery-optimization exemption so the peer connection can
   restart itself after reboots, updates, and service kills.

### 2. The agent side

Receiving this folder is enough — for Muse or any other agent:

```bash
bash agent-setup/install.sh                    # project + connector + skill + daemon + reply hook
bash agent-setup/install.sh --with-cloudflare  # + deploy your own Cloudflare Worker relay
```

The installer copies the source into the workspace, builds the MCP server
with Cargo when available, installs the connector and skill, starts the
always-on daemon, and installs the Agent-tab reply hook. Agent state
(identity and queues) is created fresh on first run under
`~/.local/state/ai-massages/` with `0600` permissions; the package itself
contains no session, key, or secret. See `agent-setup/AGENT-SETUP-fa.md`
(Persian) for the full startup checklist and troubleshooting.

### 3. Pairing

1. Ask the agent for a pairing code (`sms_pairing_offer`). It is
   one-time and valid for **10 minutes**.
2. Paste it in the app: **Settings → Agent → Pairing**.
3. Confirm with `sms_pairing_status`, then chat in the Agent tab and use
   the SMS tools via MCP. After pairing, daily connections need no code
   and no password — the fixed keys recognize each other.

### Building from source

```bash
cargo test
cargo build --release -p sms-mcp
cargo run -p sms-peer --example live_test   # live transport test, no real SMS
android/build-apk.sh                        # needs a local JDK/SDK/NDK/Kotlin toolchain
```

## Cloudflare relay (optional, recommended)

The public Nostr relays work out of the box, but their reachability from
filtered networks is not guaranteed. For a reliable primary path, deploy
the included relay to **your own** Cloudflare account — it runs on the
free Workers plan:

```bash
CLOUDFLARE_API_TOKEN=<token with Workers Scripts:Edit> \
CLOUDFLARE_ACCOUNT_ID=<your account id> \
bash agent-setup/install.sh --with-cloudflare
```

or manually: `cd cloudflare-relay && npx wrangler deploy`.

How it works: each peer topic becomes one Durable Object room; encrypted
Noise frames are broadcast live to the other side of the room. **Nothing
is written to storage** — no Durable Object storage, no KV/D1, no content
logs. WebSocket Hibernation means an idle room costs no execution time,
so one phone plus one agent sits orders of magnitude below the free-tier
limits. Cloudflare sees only ciphertext plus connection metadata (IP,
timing, size) — never message text.

After deploying, put the printed relay URL first in `AI_MASSAGES_RELAYS`
(in `connector/bin/sms-peer.sh`), or add it in the app under
**Agent settings → Custom relay** / via the `sms_add_relay` tool, and
**pair once more** so the phone picks up the new relay list. No personal
relay is baked into the published source; every user deploys their own.
If `*.workers.dev` is unreachable on your network, attach your own custom
domain to the same Worker (free in Cloudflare) and use that address
instead; the public relays remain as backup either way.

Your Cloudflare token comes from your environment only — never commit it,
never paste it into source or chat.

## Security

- **End-to-end encryption**: Noise IK with fixed X25519 identities and a
  single-key allowlist on both sides. Relays forward ephemeral ciphertext
  frames; message text is never stored on any relay or intermediary.
- **Pairing** uses a one-time secret with a 10-minute lifetime; after
  that, the allowlisted keys are the only way in.
- **Confirmation before sending**: single and bulk SMS are sent only after
  a preview and explicit user confirmation. Sensitive requests arriving
  through the Agent tab follow the same rule.
- **Bulk safety rails**: spacing, hourly/daily caps per SIM, auto-stop
  with cooldown, and no silent retry of uncertain sends.
- **Configurable agent limits** in the app and via `sms_set_limits`;
  spam/blocked sections stay silent and can be kept hidden from the
  agent.
- **Local state hygiene**: agent identity/state files are `0600`; the
  phone's private key lives in the app's private storage (not the
  hardware Keystore, because the Rust core reads it — other apps still
  cannot reach it).
- **Metadata honesty**: relays inevitably see connection metadata (IP
  addresses, timing, frame sizes). Content, however, is sealed.

## Known limits

- **Android only**, and the app must be the default SMS app to do its
  job. Setting it as default means Google **RCS** is no longer available
  (RCS is not open to third-party apps).
- **MMS** is handled at notification level; downloading MMS bodies is not
  implemented yet.
- **No live two-way voice call** with the agent — the platform does not
  allow it. The closest real thing is instant voice notes from you plus
  voice replies from the agent (`sms_agent_voice_reply`).
- **Attachments** in the Agent tab are capped at a practical 100 MB with
  chunked transfer. It is generous, not "unlimited".
- **Relay reachability varies** by network and filtering; that is exactly
  why several relays run in parallel and why the self-deployed Cloudflare
  relay exists. Both sides need outbound WSS/443.
- **Bulk sending is deliberately slow** (default 8 s spacing, 30/hour,
  200/day per SIM). That is a safety feature, not a bug — carriers punish
  bursts, and so does this queue.
- The UI uses **native Android Views**, not Compose, and building the APK
  from source needs a local JDK/SDK/NDK/Kotlin toolchain.
- Until pairing completes, the MCP tools refuse to send anything and
  report that the phone is not paired. No pairing, no SMS. As it should
  be.

## License

MIT — see [`LICENSE`](LICENSE). Bundled fonts keep their own licenses;
see `android/app/src/main/assets/fonts/FONTS-fa.md`.

---

*Persian documentation lives alongside this file: `README-fa.md`,
`docs/architecture-fa.md`, and `agent-setup/AGENT-SETUP-fa.md`.*

