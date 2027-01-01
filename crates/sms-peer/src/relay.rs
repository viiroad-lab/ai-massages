//! اتصال به چند رلهٔ WSS به‌صورت هم‌زمان؛ انتشار روی همه و حذف تکراری
//! در گیرنده. روی ماشین ایجنت، اتصال از پروکسی خروجی محیط (HTTP CONNECT)
//! می‌گذرد؛ روی گوشی مستقیم است و فقط اتصال خروجی WSS/443 لازم است.
//!
//! دو نوع رلهٔ کور پشتیبانی می‌شود و هر دو فقط فریم رمز‌شدهٔ Noise را
//! زنده رد می‌کنند (بدون ذخیره‌سازی):
//! - رلهٔ عمومی Nostr: `wss://nos.lol` — رویداد زودگذر امضاشده.
//! - رلهٔ ابری Cloudflare ‏(Workers + Durable Objects، پوشهٔ
//!   `cloudflare-relay/`): `wss://<worker>.workers.dev/relay` — اتاق
//!   هم‌موضوع، فریم JSON ‏{sid,seq,dir,payload} و پخش به بقیهٔ اتاق.
//!   مسیر `/relay` نشانهٔ نوع ابری است؛ موضوع در کوئری `?t=` می‌رود.
//! `ws://127.0.0.1:…/relay` فقط برای تست محلی همان پروتکل ابری است.
//!
//! نکته‌های ممیزی جفت‌سازی (۲۰۲۶-۱۲-۳۱):
//! - اتصال رله‌ها موازی است؛ قبلاً ترتیبی بود و هر رلهٔ فیلترشده روی گوشی
//!   ۱۵ ثانیه از مهلت جفت‌سازی می‌خورد (۵ رله = تا ۷۵ ثانیه قبل از انتشار).
//! - ALPN ‏http/1.1 صریح ست می‌شود؛ بدون آن رله‌های پشت Cloudflare
//!   ارتقای WebSocket را رد می‌کردند.
//! - DNS ناهمگام است (lookup_host) تا نخ worker توکیو روی گوشی قفل نشود.
//! - خطای هر رله نگه داشته و در خطای نهایی/لاگ اشکال‌زدایی دیده می‌شود؛
//!   قبلاً همهٔ علت‌ها پشت یک پیام کلی پنهان بودند.
//! - انتشار با فشار برگشتی و سقف زمانی است؛ فریم پیوست بزرگ بی‌صدا نمی‌افتد.

use super::nostr::{parse_event, subscribe_msg, EphemeralSigner, RawFrame};
use super::*;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(12);
/// WS ping دوره‌ای روی هر رله: NAT/پروکسی خروجی/Cloudflare اتصال
/// بی‌کار را بی‌صدا می‌کشند (نیمه‌باز) و بدون ping نشست زامبی می‌شود؛
/// علت «بعد چند دقیقه در انتظار اتصال» همین بود. هر فریم ورودی
/// (ازجمله Pong) نشانهٔ زنده‌بودن است؛ سکوت بیش از WS_IDLE_TIMEOUT
/// یعنی رله مرده و باید همان‌جا دوباره وصل شود، نه اینکه کل نشست بمیرد.
const WS_PING_INTERVAL: Duration = Duration::from_secs(15);
const WS_IDLE_TIMEOUT: Duration = Duration::from_secs(45);
/// ارسال روی رلهٔ مرده نباید خواندن را قفل کند.
const WS_SEND_TIMEOUT: Duration = Duration::from_secs(10);
const RELAY_RECONNECT_MAX_SECS: u64 = 30;
/// ظرفیت صف انتشار/دریافت هر رله؛ برای پیوست بزرگ (هزاران تکه) ۲۵۶
/// خیلی کم بود و try_send فریم‌ها را بی‌صدا می‌انداخت.
const RELAY_CHANNEL_CAP: usize = 2048;

#[derive(Debug, Clone, Copy, PartialEq)]
enum RelayKind {
    Nostr,
    Cloud,
}

enum Ws {
    Tls(tokio_tungstenite::WebSocketStream<tokio_rustls::client::TlsStream<tokio::net::TcpStream>>),
    Plain(tokio_tungstenite::WebSocketStream<tokio::net::TcpStream>),
}

fn debug_enabled() -> bool {
    std::env::var("AI_MASSAGES_DEBUG").is_ok()
}

fn proxy_from_env() -> Option<(String, u16, Option<String>)> {
    for key in ["HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy"] {
        if let Ok(raw) = std::env::var(key) {
            if let Some(rest) = raw.strip_prefix("http://") {
                let (auth, hostport) = match rest.rsplit_once('@') {
                    Some((a, h)) => (Some(a.to_string()), h),
                    None => (None, rest),
                };
                let hostport = hostport.trim_end_matches('/');
                if let Some((host, port)) = hostport.rsplit_once(':') {
                    if let Ok(port) = port.parse() {
                        return Some((host.to_string(), port, auth));
                    }
                }
            }
        }
    }
    None
}

/// حل نشانی بدون قفل‌کردن نخ worker؛ IPv4 مقدم است (روی شبکهٔ گوشی
/// مسیر IPv6 رله‌ها اغلب ناقص است) و اگر نبود هر نشانی دیگری.
async fn resolve(host: &str, port: u16) -> Result<std::net::SocketAddr> {
    let mut addrs: Vec<std::net::SocketAddr> =
        tokio::net::lookup_host((host, port)).await?.collect();
    if addrs.is_empty() {
        return Err(format!("نشانی {host} پیدا نشد").into());
    }
    addrs.sort_by_key(|a| !a.is_ipv4());
    Ok(addrs[0])
}

struct RelayUrl {
    kind: RelayKind,
    tls: bool,
    host: String,
    port: u16,
    /// نشانی کامل درخواست ارتقا (برای ابری شامل ?t=موضوع).
    request_uri: String,
}

fn parse_relay_url(relay: &str, topic: &str) -> Result<RelayUrl> {
    let (tls, rest) = if let Some(rest) = relay.strip_prefix("wss://") {
        (true, rest)
    } else if let Some(rest) = relay.strip_prefix("ws://") {
        (false, rest)
    } else {
        return Err("فقط رلهٔ wss پشتیبانی می‌شود".into());
    };
    let (hostport, path) = match rest.split_once('/') {
        Some((h, p)) => (h, format!("/{p}")),
        None => (rest, String::new()),
    };
    let (host, port) = match hostport.rsplit_once(':') {
        Some((h, p)) if p.parse::<u16>().is_ok() => (h.to_string(), p.parse::<u16>().unwrap()),
        _ => (hostport.to_string(), if tls { 443 } else { 80 }),
    };
    if !tls && host != "127.0.0.1" && host != "localhost" {
        return Err("رلهٔ بدون TLS فقط روی loopback برای تست مجاز است".into());
    }
    let kind = if path == "/relay" {
        RelayKind::Cloud
    } else {
        RelayKind::Nostr
    };
    let request_uri = match kind {
        RelayKind::Cloud => format!("{relay}?t={topic}"),
        RelayKind::Nostr => relay.to_string(),
    };
    Ok(RelayUrl {
        kind,
        tls,
        host,
        port,
        request_uri,
    })
}

async fn connect_tcp(url: &RelayUrl) -> Result<tokio::net::TcpStream> {
    // پروکسی خروجی فقط برای اتصال TLS ماشین ایجنت است؛ روی گوشی
    // متغیر پروکسی نیست و اتصال مستقیم است.
    if url.tls {
        if let Some((phost, pport, auth)) = proxy_from_env() {
            let addr = resolve(&phost, pport).await?;
            let mut stream = tokio::net::TcpStream::connect(addr).await?;
            let mut req = format!(
                "CONNECT {}:{} HTTP/1.1\r\nHost: {}:{}\r\nProxy-Connection: Keep-Alive\r\n",
                url.host, url.port, url.host, url.port
            );
            if let Some(auth) = auth {
                req += &format!(
                    "Proxy-Authorization: Basic {}\r\n",
                    B64.encode(auth.as_bytes())
                );
            }
            req += "\r\n";
            tokio::io::AsyncWriteExt::write_all(&mut stream, req.as_bytes()).await?;
            // خواندن سربرگ پاسخ پروکسی تا پایان دو خط خالی.
            let mut buf = Vec::new();
            let mut byte = [0u8; 1];
            while !buf.ends_with(b"\r\n\r\n") && buf.len() < 8192 {
                let n = tokio::io::AsyncReadExt::read(&mut stream, &mut byte).await?;
                if n == 0 {
                    break;
                }
                buf.push(byte[0]);
            }
            let head = String::from_utf8_lossy(&buf);
            if !head.contains(" 200") {
                return Err(format!(
                    "پروکسی اتصال به رله را رد کرد: {}",
                    head.lines().next().unwrap_or("")
                )
                .into());
            }
            return Ok(stream);
        }
    }
    let addr = resolve(&url.host, url.port).await?;
    Ok(tokio::net::TcpStream::connect(addr).await?)
}

async fn connect_one(relay: &str, topic: &str) -> Result<(RelayKind, Ws)> {
    let url = parse_relay_url(relay, topic)?;
    let tcp = connect_tcp(&url).await?;
    tcp.set_nodelay(true).ok();

    let request = tokio_tungstenite::tungstenite::http::Request::builder()
        .uri(&url.request_uri)
        .header("Host", &url.host)
        .header("Connection", "Upgrade")
        .header("Upgrade", "websocket")
        .header("Sec-WebSocket-Version", "13")
        .header(
            "Sec-WebSocket-Key",
            B64.encode(rand::random::<[u8; 16]>()),
        )
        .header("User-Agent", "AiMassages/0.5")
        .body(())?;

    if !url.tls {
        let (mut ws, _) = tokio_tungstenite::client_async(request, tcp).await?;
        if url.kind == RelayKind::Nostr {
            ws.send(Message::Text(subscribe_msg(topic).into())).await?;
        }
        return Ok((url.kind, Ws::Plain(ws)));
    }

    let _ = rustls::crypto::ring::default_provider().install_default();
    let mut roots = rustls::RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    // روی ماشین ایجنت، پروکسی خروجی برای بعضی دامنه‌ها (workers.dev)
    // گواهی با CA خودش می‌دهد؛ CA سیستم از SSL_CERT_FILE هم خوانده
    // می‌شود. روی گوشی این متغیر نیست و فقط ریشه‌های وب‌پی‌کی‌اند.
    if let Ok(path) = std::env::var("SSL_CERT_FILE") {
        if let Ok(pem) = std::fs::read_to_string(&path) {
            for block in pem.split("-----BEGIN CERTIFICATE-----").skip(1) {
                let b64: String = block
                    .split("-----END CERTIFICATE-----")
                    .next()
                    .unwrap_or("")
                    .chars()
                    .filter(|c| !c.is_whitespace())
                    .collect();
                if let Ok(der) = B64.decode(b64.as_bytes()) {
                    let _ = roots.add(rustls::pki_types::CertificateDer::from(der));
                }
            }
        }
    }
    let mut config = rustls::ClientConfig::builder()
        .with_root_certificates(roots)
        .with_no_client_auth();
    // بدون ALPN صریح، رله‌های پشت Cloudflare ارتقا را رد می‌کنند.
    config.alpn_protocols = vec![b"http/1.1".to_vec()];
    let connector = tokio_rustls::TlsConnector::from(Arc::new(config));
    let server_name = rustls::pki_types::ServerName::try_from(url.host.clone())
        .map_err(|_| "نام سرور رله نامعتبر است")?;
    let tls = connector.connect(server_name, tcp).await?;

    let (mut ws, _) = tokio_tungstenite::client_async(request, tls).await?;
    if url.kind == RelayKind::Nostr {
        ws.send(Message::Text(subscribe_msg(topic).into())).await?;
    }
    Ok((url.kind, Ws::Tls(ws)))
}

/// فریم رلهٔ ابری: {"sid","seq","dir","payload"(base64 رمز Noise)}.
fn parse_cloud_frame(text: &str) -> Option<RawFrame> {
    let v: serde_json::Value = serde_json::from_str(text).ok()?;
    let sid = v.get("sid")?.as_str()?;
    if sid.is_empty() || sid.len() > 64 {
        return None;
    }
    let seq = v.get("seq")?.as_u64()?;
    let dir = v.get("dir")?.as_str()?;
    if dir != "i" && dir != "r" {
        return None;
    }
    let payload = B64.decode(v.get("payload")?.as_str()?).ok()?;
    if payload.len() > 100_000 {
        return None;
    }
    Some(RawFrame {
        sid: sid.to_string(),
        seq,
        dir: dir.to_string(),
        dedupe_key: sha256_hex(&payload),
        payload,
    })
}

/// حلقهٔ یک اتصال WS رله: انتشار، دریافت، WS ping هر ۱۵ ثانیه و
/// تشخیص زامبی با سکوت ۴۵ ثانیه‌ای. خروجی true یعنی «دوباره وصل شو»
/// و false یعنی استخر رله رها شده و ناظر باید تمام شود.
/// ارسال‌ها مهلت دارند تا رلهٔ مرده خواندن را قفل نکند و تحویل به
/// کانال ورودی try_send است تا مصرف‌کنندهٔ کند نویسنده را نگه ندارد
/// (همان فریم از رله‌های دیگر هم می‌رسد).
async fn relay_loop<S>(
    ws: tokio_tungstenite::WebSocketStream<S>,
    out_rx: &mut mpsc::Receiver<String>,
    in_tx: &mpsc::Sender<RawFrame>,
) -> bool
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send + 'static,
{
    let (mut sink, mut stream) = ws.split();
    let mut last_activity = tokio::time::Instant::now();
    let mut next_ping = tokio::time::Instant::now() + WS_PING_INTERVAL;
    loop {
        tokio::select! {
            msg = out_rx.recv() => {
                match msg {
                    Some(text) => {
                        let sent = tokio::time::timeout(
                            WS_SEND_TIMEOUT,
                            sink.send(Message::Text(text.into())),
                        ).await;
                        if !matches!(sent, Ok(Ok(()))) { return true; }
                    }
                    None => return false,
                }
            }
            incoming = stream.next() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        last_activity = tokio::time::Instant::now();
                        if debug_enabled() {
                            let head: String = text.chars().take(300).collect();
                            eprintln!("[relay] {head}");
                        }
                        let frame = parse_event(&text)
                            .or_else(|| parse_cloud_frame(&text));
                        if let Some(frame) = frame {
                            // فشار برگشتی محدود: مصرف‌کنندهٔ کند فریم را
                            // بی‌صدا از دست نمی‌دهد؛ فقط اگر ۵ ثانیه صف
                            // پر ماند، این نسخه (تکراری روی رله‌های دیگر)
                            // رها می‌شود تا خواندن WS قفل نشود.
                            match tokio::time::timeout(
                                Duration::from_secs(5),
                                in_tx.send(frame),
                            ).await {
                                Ok(Ok(())) => {}
                                Ok(Err(_)) => return false,
                                Err(_) => {}
                            }
                        }
                    }
                    Some(Ok(Message::Ping(p))) => {
                        last_activity = tokio::time::Instant::now();
                        let sent = tokio::time::timeout(
                            WS_SEND_TIMEOUT,
                            sink.send(Message::Pong(p)),
                        ).await;
                        if !matches!(sent, Ok(Ok(()))) { return true; }
                    }
                    Some(Ok(Message::Close(_))) => return true,
                    Some(Ok(_)) => {
                        // Pong/Binary: نشانهٔ زنده‌بودن رله است.
                        last_activity = tokio::time::Instant::now();
                    }
                    _ => return true,
                }
            }
            _ = tokio::time::sleep_until(next_ping) => {
                if last_activity.elapsed() >= WS_IDLE_TIMEOUT {
                    if debug_enabled() {
                        eprintln!("[relay] سکوت {} ثانیه‌ای؛ رله زامبی فرض و دوباره وصل می‌شود",
                            WS_IDLE_TIMEOUT.as_secs());
                    }
                    return true;
                }
                next_ping = tokio::time::Instant::now() + WS_PING_INTERVAL;
                let sent = tokio::time::timeout(
                    WS_SEND_TIMEOUT,
                    sink.send(Message::Ping(Vec::new().into())),
                ).await;
                if !matches!(sent, Ok(Ok(()))) { return true; }
            }
        }
    }
}

/// خواب قابل‌قطع با رها شدن استخر رله (بسته‌شدن کانال انتشار).
async fn sleep_unless_closed(out_rx: &mpsc::Receiver<String>, dur: Duration) -> bool {
    let deadline = tokio::time::Instant::now() + dur;
    loop {
        if out_rx.is_closed() {
            return false;
        }
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() {
            return true;
        }
        tokio::time::sleep(remaining.min(Duration::from_millis(250))).await;
    }
}

/// ناظر هر رله: اتصال اول را از استخر می‌گیرد و بعد از هر قطع/زامبی
/// خودش با backoff دوباره وصل می‌شود. قبلاً مرگ یک رله دائمی بود و
/// مرگ همهٔ رله‌ها کل نشست را می‌کشت («کانال رله بسته شد»)؛ حالا
/// کانال ورودی استخر تا وقتی خود استخر زنده است بسته نمی‌شود و
/// نشست فقط با سکوت واقعی طرف مقابل از نو ساخته می‌شود.
fn spawn_relay_supervisor(
    relay: String,
    topic: String,
    first_ws: Option<Ws>,
    mut out_rx: mpsc::Receiver<String>,
    in_tx: mpsc::Sender<RawFrame>,
    live: Arc<std::sync::atomic::AtomicUsize>,
) {
    use std::sync::atomic::Ordering;
    tokio::spawn(async move {
        let mut current = first_ws;
        let mut backoff_secs = 1u64;
        loop {
            let ws = match current.take() {
                Some(ws) => ws,
                None => {
                    // اتصال دوباره؛ فریم‌های کهنهٔ صف انتشار دور ریخته
                    // می‌شوند (نسخه‌شان از رله‌های دیگر رفته یا نشست
                    // با nack/دست‌دهی تازه جبران می‌کند).
                    match tokio::time::timeout(CONNECT_TIMEOUT, connect_one(&relay, &topic)).await {
                        Ok(Ok((_kind, ws))) => {
                            // backoff این‌جا صفر نمی‌شود: رله‌ای که وصل
                            // می‌شود و فوراً می‌افتد نباید هر ثانیه
                            // طوفان اتصال بسازد؛ فقط اتصال پایدار
                            // (پایین) آن را صفر می‌کند.
                            while out_rx.try_recv().is_ok() {}
                            if debug_enabled() {
                                eprintln!("[relay] {relay} دوباره وصل شد");
                            }
                            ws
                        }
                        _ => {
                            if !sleep_unless_closed(
                                &out_rx,
                                Duration::from_secs(backoff_secs),
                            )
                            .await
                            {
                                return;
                            }
                            backoff_secs = (backoff_secs * 2).min(RELAY_RECONNECT_MAX_SECS);
                            continue;
                        }
                    }
                }
            };
            live.fetch_add(1, Ordering::Relaxed);
            let connected_at = tokio::time::Instant::now();
            let reconnect = match ws {
                Ws::Tls(ws) => relay_loop(ws, &mut out_rx, &in_tx).await,
                Ws::Plain(ws) => relay_loop(ws, &mut out_rx, &in_tx).await,
            };
            live.fetch_sub(1, Ordering::Relaxed);
            if !reconnect {
                return;
            }
            // اتصال پایدار (≥۳۰ ثانیه) backoff را صفر می‌کند؛ قطع
            // زودهنگام با backoff نمایی تا سقف ۳۰ ثانیه صبر می‌کند
            // تا رلهٔ ناپایدار/فیلترشده حلقهٔ داغ نسازد. بقیهٔ رله‌ها
            // در این مدت نشست را نگه می‌دارند.
            let wait_secs = if connected_at.elapsed() >= Duration::from_secs(30) {
                backoff_secs = 1;
                1
            } else {
                let wait = backoff_secs;
                backoff_secs = (backoff_secs * 2).min(RELAY_RECONNECT_MAX_SECS);
                wait
            };
            if debug_enabled() {
                eprintln!("[relay] {relay} قطع شد؛ اتصال دوباره تا {wait_secs} ثانیه");
            }
            if !sleep_unless_closed(&out_rx, Duration::from_secs(wait_secs)).await {
                return;
            }
        }
    });
}

/// استخر رله‌ها برای یک موضوع مشخص.
pub struct RelayPool {
    pub topic: String,
    signer: EphemeralSigner,
    senders: Vec<(RelayKind, mpsc::Sender<String>)>,
    pub incoming: mpsc::Receiver<RawFrame>,
    /// تعداد رله‌های وصل در لحظهٔ ساخت استخر.
    pub connected: usize,
    /// تعداد زندهٔ رله‌های وصل همین حالا (ناظرها به‌روزش می‌کنند).
    live: Arc<std::sync::atomic::AtomicUsize>,
}

impl RelayPool {
    pub fn live_connected(&self) -> usize {
        self.live.load(std::sync::atomic::Ordering::Relaxed)
    }
}

impl RelayPool {
    /// اتصال موازی به همهٔ رله‌ها؛ دست‌کم یکی باید وصل شود.
    /// رلهٔ کند/فیلترشده بقیه را معطل نمی‌کند.
    pub async fn connect(relays: &[String], topic: &str) -> Result<Self> {
        let (in_tx, in_rx) = mpsc::channel::<RawFrame>(RELAY_CHANNEL_CAP);
        let mut joins = Vec::new();
        for relay in relays {
            let relay = relay.clone();
            let topic = topic.to_string();
            joins.push(tokio::spawn(async move {
                let result =
                    tokio::time::timeout(CONNECT_TIMEOUT, connect_one(&relay, &topic)).await;
                (relay, result)
            }));
        }
        let mut senders = Vec::new();
        let mut errors: Vec<String> = Vec::new();
        let mut connected_initial = 0usize;
        let live = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        for join in joins {
            let (relay, result) = match join.await {
                Ok(v) => v,
                Err(e) => {
                    errors.push(format!("رله: نخ اتصال خراب شد: {e}"));
                    continue;
                }
            };
            // رله‌ای که اول کار وصل نشد هم ناظر می‌گیرد تا در طول عمر
            // استخر خودش برگردد؛ فقط دست‌کم یک اتصال اولیه لازم است.
            let (kind, first_ws) = match result {
                Ok(Ok((kind, ws))) => (kind, Some(ws)),
                Ok(Err(e)) => {
                    if debug_enabled() {
                        eprintln!("[relay] {relay} وصل نشد: {e}");
                    }
                    errors.push(format!("{relay}: {e}"));
                    match parse_relay_url(&relay, topic) {
                        Ok(url) => (url.kind, None),
                        Err(_) => continue,
                    }
                }
                Err(_) => {
                    if debug_enabled() {
                        eprintln!("[relay] {relay} در مهلت اتصال جواب نداد");
                    }
                    errors.push(format!("{relay}: مهلت اتصال تمام شد"));
                    match parse_relay_url(&relay, topic) {
                        Ok(url) => (url.kind, None),
                        Err(_) => continue,
                    }
                }
            };
            if first_ws.is_some() {
                connected_initial += 1;
            }
            let (out_tx, out_rx) = mpsc::channel::<String>(RELAY_CHANNEL_CAP);
            senders.push((kind, out_tx));
            spawn_relay_supervisor(
                relay,
                topic.to_string(),
                first_ws,
                out_rx,
                in_tx.clone(),
                live.clone(),
            );
        }
        let connected = connected_initial;
        if connected == 0 {
            return Err(format!(
                "به هیچ رله‌ای وصل نشد؛ اینترنت گوشی/ماشین را بررسی کن ({})",
                errors.join("؛ ")
            )
            .into());
        }
        Ok(Self {
            topic: topic.to_string(),
            signer: EphemeralSigner::new(),
            senders,
            incoming: in_rx,
            connected,
            live,
        })
    }

    /// انتشار یک فریم رمز‌شده روی همهٔ رله‌ها با قالب هر نوع.
    /// رلهٔ مرده یا کند انتشار را قفل نمی‌کند؛ فریم زودگذر است و
    /// تکرارش با فرستنده است.
    pub async fn publish(&self, sid: &str, seq: u64, dir: &str, payload: &[u8]) {
        let payload_b64 = B64.encode(payload);
        let mut nostr_text: Option<String> = None;
        let mut cloud_text: Option<String> = None;
        for (kind, tx) in &self.senders {
            let text = match kind {
                RelayKind::Nostr => nostr_text
                    .get_or_insert_with(|| {
                        self.signer.event(&self.topic, sid, seq, dir, &payload_b64)
                    })
                    .clone(),
                RelayKind::Cloud => cloud_text
                    .get_or_insert_with(|| {
                        serde_json::json!({
                            "sid": sid, "seq": seq, "dir": dir, "payload": payload_b64
                        })
                        .to_string()
                    })
                    .clone(),
            };
            // انتشار نباید بی‌صدا بیفتد: تا جا باز شود صبر می‌کنیم
            // (سقف ۳ ثانیه برای رلهٔ مرده؛ بقیهٔ رله‌ها نسخه را دارند).
            let _ = tokio::time::timeout(Duration::from_secs(3), tx.send(text)).await;
        }
    }
}
