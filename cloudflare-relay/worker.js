// رلهٔ کور Ai Massages روی Cloudflare Workers + Durable Objects.
//
// هر «اتاق» یک Durable Object با شناسهٔ موضوع (هش کلیدهای دو طرف) است.
// گوشی و ایجنت هر دو اتصال خروجی WSS به همین Worker می‌زنند و فریم‌های
// رمز‌شدهٔ Noise IK ‏({sid,seq,dir,payload}) را زنده از هم می‌گیرند.
// هیچ ذخیره‌سازی‌ای در کار نیست: نه DO storage، نه KV، نه D1، نه لاگ
// متن فریم؛ پیام فقط در حافظهٔ همان لحظه به بقیهٔ اتاق پخش می‌شود و
// رمزنگاری سرتاسری Noise یعنی Cloudflare متن پیامک را نمی‌بیند.
// WebSocket Hibernation API به کار می‌رود تا اتاق بی‌کار هزینهٔ مدت
// اجرا ندهد و در پلن رایگان بماند.
//
// مسیر دوم، ‏/tcp (تلگرام): پل WSS→TCP خام فقط به دیتاسنترهای تلگرام
// روی پورت ۴۴۳، با توکن مخفی (secret ‏TCP_RELAY_TOKEN). گوشی یک پل
// محلی SOCKS5 دارد که TDLib را به این endpoint وصل می‌کند؛ بایت‌های
// MTProto همان‌طور که هستند رد می‌شوند و Worker متن پیام را نمی‌بیند
// (رمزنگاری MTProto سرتاسری بین گوشی و دیتاسنتر است). این مسیر ربطی
// به ‏/relay ندارد و آن را دست نمی‌زند.

import { connect } from "cloudflare:sockets";

const MAX_MESSAGE_BYTES = 131072; // فریم Noise حداکثر ~۶۰KB + سربار JSON
const MAX_SOCKETS_PER_ROOM = 8; // گوشی + ایجنت + اتصال‌های در حال تعویض

export class RelayRoom {
  constructor(state, env) {
    this.state = state;
    this.env = env;
  }

  async fetch(request) {
    if (request.headers.get("Upgrade") !== "websocket") {
      return new Response("websocket required", { status: 426 });
    }
    if (this.state.getWebSockets().length >= MAX_SOCKETS_PER_ROOM) {
      return new Response("room full", { status: 429 });
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    // پذیرش hibernatable: بدون نگه‌داشتن هیچ داده‌ای کنار سوکت.
    this.state.acceptWebSocket(server);
    return new Response(null, { status: 101, webSocket: client });
  }

  webSocketMessage(ws, message) {
    if (typeof message !== "string" || message.length > MAX_MESSAGE_BYTES) {
      return;
    }
    // پخش کور به بقیهٔ اتاق؛ محتوا رمز Noise است و خوانده/ذخیره نمی‌شود.
    for (const other of this.state.getWebSockets()) {
      if (other !== ws) {
        try {
          other.send(message);
        } catch (_) {
          // سوکت مرده؛ Cloudflare خودش جمعش می‌کند.
        }
      }
    }
  }

  webSocketClose(ws) {
    try {
      ws.close();
    } catch (_) {}
  }

  webSocketError(ws) {
    try {
      ws.close();
    } catch (_) {}
  }
}

// بازه‌های رسمی دیتاسنترهای تلگرام (DCهای اصلی و مدیا). هر مقصدی
// بیرون از این بازه‌ها یا روی پورتی غیر از ۴۴۳ رد می‌شود تا Worker
// پروکسی عمومی نشود.
const TELEGRAM_V4_CIDRS = [
  ["91.108.4.0", 22],
  ["91.108.8.0", 22],
  ["91.108.12.0", 22],
  ["91.108.16.0", 22],
  ["91.108.20.0", 22],
  ["91.108.56.0", 22],
  ["149.154.160.0", 20],
  ["185.76.151.0", 24],
];
// پیشوندهای IPv6 دیتاسنترهای تلگرام (به‌صورت رشتهٔ نرمال‌شده).
const TELEGRAM_V6_PREFIXES = [
  "2001:b28:f23c:",
  "2001:b28:f23d:",
  "2001:b28:f23f:",
  "2001:67c:4e8:",
];
const TCP_MAX_FRAME_BYTES = 1048576; // سقف هر فریم باینری ورودی
const TCP_IDLE_MS = 30 * 60 * 1000; // بستن اتصال بی‌کار

function ipv4ToInt(ip) {
  const parts = ip.split(".");
  if (parts.length !== 4) return null;
  let n = 0;
  for (const p of parts) {
    if (!/^\d{1,3}$/.test(p)) return null;
    const v = Number(p);
    if (v > 255 || (p.length > 1 && p.startsWith("0"))) return null;
    n = n * 256 + v;
  }
  return n >>> 0;
}

function isTelegramHost(host) {
  const h = host.toLowerCase().replace(/^\[|\]$/g, "");
  const ip = ipv4ToInt(h);
  if (ip !== null) {
    return TELEGRAM_V4_CIDRS.some(([base, bits]) => {
      const mask = bits === 0 ? 0 : (0xffffffff << (32 - bits)) >>> 0;
      return (ip & mask) === (ipv4ToInt(base) & mask);
    });
  }
  // فقط IPv6 با پیشوند دیتاسنتر تلگرام؛ نام دامنه قبول نیست.
  if (/^[0-9a-f:]+$/.test(h) && h.includes(":")) {
    return TELEGRAM_V6_PREFIXES.some((p) => h.startsWith(p));
  }
  return false;
}

// مقایسهٔ زمان‌ثابت توکن: هر دو طرف اول هش می‌شوند تا طول هم لو نرود.
async function tokenOk(given, expected) {
  if (!given || !expected) return false;
  const enc = new TextEncoder();
  const [a, b] = await Promise.all([
    crypto.subtle.digest("SHA-256", enc.encode(given)),
    crypto.subtle.digest("SHA-256", enc.encode(expected)),
  ]);
  const av = new Uint8Array(a);
  const bv = new Uint8Array(b);
  let diff = 0;
  for (let i = 0; i < av.length; i++) diff |= av[i] ^ bv[i];
  return diff === 0;
}

async function handleTcp(request, env, url) {
  // بدون secret تنظیم‌شده، مسیر کاملاً بسته است (fail-closed).
  if (!env.TCP_RELAY_TOKEN) {
    return new Response("tcp relay not configured", { status: 503 });
  }
  const auth = request.headers.get("Authorization") || "";
  const given = auth.startsWith("Bearer ") ? auth.slice(7) : "";
  if (!(await tokenOk(given, env.TCP_RELAY_TOKEN))) {
    return new Response("unauthorized", { status: 401 });
  }
  if (request.headers.get("Upgrade") !== "websocket") {
    return new Response("websocket required", { status: 426 });
  }
  const host = url.searchParams.get("host") || "";
  const port = Number(url.searchParams.get("port") || "443");
  if (port !== 443 || !isTelegramHost(host)) {
    return new Response("destination not allowed", { status: 403 });
  }

  let socket;
  try {
    // TCP خام (بدون TLS): MTProto خودش رمزنگاری سرتاسری دارد و
    // TDLib روی پورت ۴۴۳ دیتاسنتر همین را انتظار دارد.
    socket = connect({ hostname: host.replace(/^\[|\]$/g, ""), port: 443 });
  } catch (_) {
    return new Response("connect failed", { status: 502 });
  }

  const pair = new WebSocketPair();
  const [client, server] = Object.values(pair);
  server.binaryType = "arraybuffer";
  server.accept();

  const writer = socket.writable.getWriter();
  let closed = false;
  let idleTimer = null;
  const closeBoth = () => {
    if (closed) return;
    closed = true;
    if (idleTimer) clearTimeout(idleTimer);
    try { server.close(); } catch (_) {}
    try { socket.close(); } catch (_) {}
  };
  const armIdle = () => {
    if (idleTimer) clearTimeout(idleTimer);
    idleTimer = setTimeout(closeBoth, TCP_IDLE_MS);
  };
  armIdle();

  // گوشی → دیتاسنتر: نوشتن‌ها زنجیره‌ای‌اند تا ترتیب بایت‌ها حفظ شود.
  let writeChain = Promise.resolve();
  server.addEventListener("message", (event) => {
    armIdle();
    if (typeof event.data === "string" || event.data.byteLength > TCP_MAX_FRAME_BYTES) {
      closeBoth();
      return;
    }
    const chunk = new Uint8Array(event.data);
    writeChain = writeChain
      .then(() => writer.write(chunk))
      .catch(closeBoth);
  });
  server.addEventListener("close", closeBoth);
  server.addEventListener("error", closeBoth);

  // دیتاسنتر → گوشی
  (async () => {
    const reader = socket.readable.getReader();
    try {
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        armIdle();
        server.send(value);
      }
    } catch (_) {
      // خطای خواندن/بسته‌شدن سوکت؛ پایین جمع می‌شود.
    } finally {
      closeBoth();
    }
  })();

  return new Response(null, { status: 101, webSocket: client });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/tcp") {
      return handleTcp(request, env, url);
    }
    if (url.pathname === "/") {
      return new Response("ai-massages relay ok\n", {
        headers: { "content-type": "text/plain" },
      });
    }
    if (url.pathname !== "/relay") {
      return new Response("not found", { status: 404 });
    }
    const topic = url.searchParams.get("t") || "";
    // موضوع همیشه ۳۲ نویسهٔ hex است (هش بریدهٔ کلیدهای دو طرف).
    if (!/^[0-9a-f]{32}$/.test(topic)) {
      return new Response("bad topic", { status: 400 });
    }
    const id = env.RELAY_ROOM.idFromName(topic);
    const stub = env.RELAY_ROOM.get(id);
    return stub.fetch(request);
  },
};
