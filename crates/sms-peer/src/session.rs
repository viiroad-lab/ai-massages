//! نشست Noise IK روی استخر رله: دست‌دهی، ترتیب‌دهی دوبارهٔ فریم‌ها
//! (چون از چند رله می‌رسند)، حذف تکراری و تکه‌کردن پیام‌های بزرگ.
//!
//! رویداد رله زودگذر است و ذخیره نمی‌شود؛ پس دست‌دهی تک‌انتشاری قبلی
//! اگر طرف مقابل هنوز روی رله مشترک نشده بود بی‌صدا گم می‌شد و آغازگر
//! تا پایان مهلت منتظر می‌ماند (یکی از علت‌های شکست جفت‌سازی واقعی).
//! حالا آغازگر فریم دست‌دهی را هر چند ثانیه بازنشر می‌کند و پاسخ‌دهنده
//! هم با دیدن تکرار همان دست‌دهی، پاسخش را دوباره می‌فرستد. دست‌دهی
//! نشست تازه‌ای که وسط نشست فعال برسد نگه داشته می‌شود تا پاسخ‌دهنده
//! بدون اتصال دوبارهٔ رله‌ها آن را بپذیرد.

use super::relay::RelayPool;
use super::*;

/// فاصلهٔ بازنشر فریم دست‌دهی تا رسیدن پاسخ.
const HANDSHAKE_REPUBLISH: Duration = Duration::from_secs(4);
/// خطای ویژهٔ recv وقتی دست‌دهی نشست تازه‌ای وسط نشست فعال رسیده است.
pub const NEW_SESSION_SIGNAL: &str = "دست‌دهی نشست تازه رسید";
/// شکاف seq: فریمی روی همهٔ رله‌ها گم شده و چون نانس Noise ترتیبی است
/// فریم‌های بعدی قابل رمزگشایی نیستند؛ نشست باید از نو ساخته شود.
pub const SEQ_GAP_SIGNAL: &str = "شکاف ترتیب فریم نشست؛ اتصال دوباره لازم است";
const SEQ_GAP_TIMEOUT: Duration = Duration::from_secs(15);
/// بازفرست فریم گم‌شده: فریم زودگذر رله ممکن است روی همهٔ رله‌ها گم
/// شود (مثلاً یک pong) و چون نانس Noise ترتیبی است، قبلاً همین یک
/// فریم کل نشست را می‌کشت و گوشی «در انتظار اتصال» می‌رفت. حالا
/// گیرنده با دیدن شکاف seq فریم nack می‌فرستد و فرستنده متن رمز‌شدهٔ
/// کش‌شده را با همان seq دوباره منتشر می‌کند؛ نشست زنده می‌ماند.
const SENT_CACHE_MAX: usize = 4096;
const NACK_INTERVAL: Duration = Duration::from_secs(2);
const RETRANSMIT_MIN_INTERVAL: Duration = Duration::from_secs(1);

pub struct Session {
    pool: RelayPool,
    transport: snow::TransportState,
    sid: String,
    send_seq: u64,
    recv_next: u64,
    reorder: HashMap<u64, Vec<u8>>,
    gap_since: Option<tokio::time::Instant>,
    seen: HashSet<String>,
    frag_parts: HashMap<String, (usize, HashMap<usize, String>)>,
    pub remote_public: Vec<u8>,
    my_dir: &'static str,
    peer_dir: &'static str,
    /// پاسخ دست‌دهی پاسخ‌دهنده، برای بازنشر هنگام تکرار دست‌دهی.
    handshake_reply: Option<Vec<u8>>,
    last_handshake_reply: Option<tokio::time::Instant>,
    /// دست‌دهی نشست تازه‌ای که وسط این نشست رسیده است.
    pending_handshake: Option<super::nostr::RawFrame>,
    /// متن رمز‌شدهٔ فریم‌های فرستاده‌شده برای بازفرست هنگام nack.
    sent_cache: std::collections::VecDeque<(u64, Vec<u8>)>,
    last_nack: Option<tokio::time::Instant>,
    last_retransmit: Option<tokio::time::Instant>,
}

fn random_sid() -> String {
    hex_encode(&rand::random::<[u8; 8]>())
}

impl Session {
    /// آغاز نشست (initiator): ایجنت به گوشی جفت‌شده، یا گوشی برای
    /// جفت‌سازی به ایجنت. فریم دست‌دهی تا رسیدن پاسخ یا پایان مهلت
    /// بازنشر می‌شود تا اگر طرف مقابل دیرتر روی رله مشترک شد گم نشود.
    pub async fn initiate(
        relays: &[String],
        topic: &str,
        identity: &Identity,
        remote_public: &[u8],
        first_payload: &[u8],
        timeout: Duration,
    ) -> Result<(Self, Vec<u8>)> {
        let deadline = tokio::time::Instant::now() + timeout;
        let mut pool = tokio::time::timeout_at(deadline, RelayPool::connect(relays, topic))
            .await
            .map_err(|_| "اتصال به رله‌ها در مهلت مقرر کامل نشد؛ اینترنت را بررسی کن")??;
        let sid = random_sid();
        let mut hs = snow::Builder::new(NOISE_PARAMS.parse()?)
            .local_private_key(&identity.private)
            .remote_public_key(remote_public)
            .build_initiator()?;
        let mut buf = vec![0u8; 65535];
        let n = hs.write_message(first_payload, &mut buf)?;
        let handshake = buf[..n].to_vec();
        pool.publish(&sid, 0, "i", &handshake).await;
        // پاسخ دست‌دهی طرف مقابل (seq=0 از سمت او)؛ بازنشر دوره‌ای.
        let mut seen = HashSet::new();
        let reply_payload = loop {
            let slice = HANDSHAKE_REPUBLISH.min(
                deadline.saturating_duration_since(tokio::time::Instant::now()),
            );
            if slice.is_zero() {
                return Err(format!(
                    "طرف مقابل پاسخ نداد (رله‌های وصل این سمت: {})؛ آنلاین‌بودن هر دو سر و بازبودن اپ Ai Massages روی گوشی را بررسی کن",
                    pool.live_connected()
                )
                .into());
            }
            let frame = match tokio::time::timeout(slice, pool.incoming.recv()).await {
                Ok(Some(frame)) => frame,
                Ok(None) => return Err("کانال رله بسته شد".into()),
                Err(_) => {
                    pool.publish(&sid, 0, "i", &handshake).await;
                    continue;
                }
            };
            if frame.sid != sid || frame.seq != 0 || frame.dir != "r" || !seen.insert(frame.dedupe_key) {
                continue;
            }
            let mut out = vec![0u8; 65535];
            match hs.read_message(&frame.payload, &mut out) {
                Ok(n) => break out[..n].to_vec(),
                Err(_) => continue,
            }
        };
        let transport = hs.into_transport_mode()?;
        Ok((
            Self {
                pool,
                transport,
                sid,
                send_seq: 1,
                recv_next: 1,
                reorder: HashMap::new(),
                gap_since: None,
                seen,
                frag_parts: HashMap::new(),
                remote_public: remote_public.to_vec(),
                my_dir: "i",
                peer_dir: "r",
                handshake_reply: None,
                last_handshake_reply: None,
                pending_handshake: None,
                sent_cache: std::collections::VecDeque::new(),
                last_nack: None,
                last_retransmit: None,
            },
            reply_payload,
        ))
    }

    /// پذیرش نشست از سمت گوشی (responder)؛ فقط کلید allowlist مجاز است.
    /// `pool` از قبل روی موضوع نشست مشترک است و فریم آغازین داده می‌شود.
    pub async fn accept(
        pool: RelayPool,
        identity: &Identity,
        allowed_remote: &[u8],
        first: super::nostr::RawFrame,
    ) -> Result<(Self, Vec<u8>)> {
        let mut hs = snow::Builder::new(NOISE_PARAMS.parse()?)
            .local_private_key(&identity.private)
            .build_responder()?;
        let mut out = vec![0u8; 65535];
        let n = hs.read_message(&first.payload, &mut out)?;
        let first_payload = out[..n].to_vec();
        let remote = hs
            .get_remote_static()
            .ok_or("کلید طرف مقابل در دست‌دهی نیست")?
            .to_vec();
        if remote != allowed_remote {
            return Err("کلید طرف مقابل در allowlist نیست".into());
        }
        let mut buf = vec![0u8; 65535];
        let n = hs.write_message(b"{\"kind\":\"hello\"}", &mut buf)?;
        let handshake_reply = buf[..n].to_vec();
        pool.publish(&first.sid, 0, "r", &handshake_reply).await;
        let transport = hs.into_transport_mode()?;
        let mut seen = HashSet::new();
        seen.insert(first.dedupe_key);
        Ok((
            Self {
                pool,
                transport,
                sid: first.sid,
                send_seq: 1,
                recv_next: 1,
                reorder: HashMap::new(),
                gap_since: None,
                seen,
                frag_parts: HashMap::new(),
                remote_public: remote,
                my_dir: "r",
                peer_dir: "i",
                handshake_reply: Some(handshake_reply),
                last_handshake_reply: Some(tokio::time::Instant::now()),
                pending_handshake: None,
                sent_cache: std::collections::VecDeque::new(),
                last_nack: None,
                last_retransmit: None,
            },
            first_payload,
        ))
    }

    /// پذیرش جفت‌سازی از سمت ایجنت: طرف مقابل هنوز allowlist نشده و
    /// راز یک‌بارمصرف داخل اولین فریم بررسی می‌شود.
    pub async fn accept_pairing(
        pool: RelayPool,
        identity: &Identity,
        first: super::nostr::RawFrame,
    ) -> Result<(Self, Vec<u8>, Vec<u8>)> {
        let mut hs = snow::Builder::new(NOISE_PARAMS.parse()?)
            .local_private_key(&identity.private)
            .build_responder()?;
        let mut out = vec![0u8; 65535];
        let n = hs.read_message(&first.payload, &mut out)?;
        let first_payload = out[..n].to_vec();
        let remote = hs
            .get_remote_static()
            .ok_or("کلید گوشی در دست‌دهی نیست")?
            .to_vec();
        let mut buf = vec![0u8; 65535];
        let n = hs.write_message(b"{\"kind\":\"pair_hello\"}", &mut buf)?;
        let handshake_reply = buf[..n].to_vec();
        pool.publish(&first.sid, 0, "r", &handshake_reply).await;
        let transport = hs.into_transport_mode()?;
        let mut seen = HashSet::new();
        seen.insert(first.dedupe_key);
        Ok((
            Self {
                pool,
                transport,
                sid: first.sid,
                send_seq: 1,
                recv_next: 1,
                reorder: HashMap::new(),
                gap_since: None,
                seen,
                frag_parts: HashMap::new(),
                remote_public: remote.clone(),
                my_dir: "r",
                peer_dir: "i",
                handshake_reply: Some(handshake_reply),
                last_handshake_reply: Some(tokio::time::Instant::now()),
                pending_handshake: None,
                sent_cache: std::collections::VecDeque::new(),
                last_nack: None,
                last_retransmit: None,
            },
            first_payload,
            remote,
        ))
    }

    async fn send_raw(&mut self, plaintext: &[u8]) -> Result<()> {
        let mut buf = vec![0u8; plaintext.len() + 64];
        let n = self.transport.write_message(plaintext, &mut buf)?;
        let ciphertext = buf[..n].to_vec();
        self.pool.publish(&self.sid, self.send_seq, self.my_dir, &ciphertext).await;
        self.sent_cache.push_back((self.send_seq, ciphertext));
        while self.sent_cache.len() > SENT_CACHE_MAX {
            self.sent_cache.pop_front();
        }
        self.send_seq += 1;
        Ok(())
    }

    /// بازفرست فریم‌های کش‌شده از seq خواسته‌شده (پاسخ به nack طرف مقابل).
    async fn retransmit_from(&mut self, from_seq: u64) {
        let due = self
            .last_retransmit
            .map(|t| t.elapsed() >= RETRANSMIT_MIN_INTERVAL)
            .unwrap_or(true);
        if !due || from_seq == 0 || from_seq >= self.send_seq {
            return;
        }
        self.last_retransmit = Some(tokio::time::Instant::now());
        let frames: Vec<(u64, Vec<u8>)> = self
            .sent_cache
            .iter()
            .filter(|(seq, _)| *seq >= from_seq)
            .cloned()
            .collect();
        for (seq, ciphertext) in frames {
            self.pool.publish(&self.sid, seq, self.my_dir, &ciphertext).await;
        }
    }

    pub async fn send_frame(&mut self, frame: &Frame) -> Result<()> {
        let json = serde_json::to_vec(frame)?;
        if json.len() <= MAX_FRAME {
            return self.send_raw(&json).await;
        }
        // تکه‌کردن پیام بزرگ با شناسهٔ مشترک.
        let frag_id = random_sid();
        let encoded = B64.encode(&json);
        let chunks: Vec<&str> = encoded
            .as_bytes()
            .chunks(40_000)
            .map(|c| std::str::from_utf8(c).unwrap_or(""))
            .collect();
        let total = chunks.len();
        for (i, chunk) in chunks.into_iter().enumerate() {
            let frag = serde_json::json!({
                "kind": "frag", "frag_id": frag_id, "index": i, "total": total, "data": chunk
            });
            self.send_raw(frag.to_string().as_bytes()).await?;
            // وسط انتقال بزرگ ping می‌فرستیم تا گیرنده پیشرفت را ببیند
            // و نشست سالم را با سکوت ظاهری نکشد؛ تکه‌ها در گیرنده
            // نگه داشته می‌شوند و بعد از ping ادامه پیدا می‌کنند.
            if (i + 1) % 256 == 0 && i + 1 < total {
                let mut ping = Frame::new("ping");
                ping.id = Some(format!("frag-{frag_id}-{i}"));
                self.send_raw(&serde_json::to_vec(&ping)?).await?;
            }
        }
        Ok(())
    }

    async fn recv_raw(&mut self, timeout: Duration) -> Result<Vec<u8>> {
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            if let Some(payload) = self.reorder.remove(&self.recv_next) {
                let mut out = vec![0u8; 65535];
                let n = self.transport.read_message(&payload, &mut out)?;
                self.recv_next += 1;
                if self.reorder.is_empty() {
                    self.gap_since = None;
                } else {
                    // پیشرفت شد ولی شکاف تازه‌ای هست؛ مهلت از نو.
                    self.gap_since = Some(tokio::time::Instant::now());
                    self.last_nack = None;
                }
                return Ok(out[..n].to_vec());
            }
            // فریم آینده رسیده ولی فریم موردانتظار گم شده است؛ بیش از
            // چند ثانیه صبر نمی‌کنیم، وگرنه نشست برای همیشه قفل می‌شود
            // (علت «در انتظار اتصال» ماندن گوشی در ۲۰۲۶-۱۲-۳۱).
            let wait_deadline = match self.gap_since {
                Some(since) if !self.reorder.is_empty() => {
                    deadline.min(since + SEQ_GAP_TIMEOUT)
                }
                _ => deadline,
            };
            let frame = match tokio::time::timeout_at(wait_deadline, self.pool.incoming.recv()).await {
                Ok(Some(frame)) => frame,
                Ok(None) => return Err("کانال رله بسته شد".into()),
                Err(_) => {
                    if !self.reorder.is_empty()
                        && self.gap_since.map(|t| t.elapsed() >= SEQ_GAP_TIMEOUT).unwrap_or(false)
                    {
                        return Err(SEQ_GAP_SIGNAL.into());
                    }
                    return Err("مهلت دریافت فریم تمام شد".into());
                }
            };
            if frame.dir != self.peer_dir {
                continue;
            }
            // فریم دست‌دهی از حذف تکراری مستثناست: بازنشرش عیناً همان
            // بایت‌هاست و باید دیده شود تا پاسخ دوباره فرستاده شود.
            if frame.seq == 0 && frame.sid == self.sid {
                let due = self
                    .last_handshake_reply
                    .map(|t| t.elapsed() >= Duration::from_secs(2))
                    .unwrap_or(true);
                if due {
                    if let Some(reply) = self.handshake_reply.clone() {
                        self.pool.publish(&self.sid, 0, self.my_dir, &reply).await;
                        self.last_handshake_reply = Some(tokio::time::Instant::now());
                    }
                }
                continue;
            }
            if frame.seq == 0 && self.my_dir == "r" {
                // دست‌دهی نشست تازه وسط نشست فعال؛ نگهش دار تا
                // پاسخ‌دهنده همین استخر رله را برای پذیرش آن به کار ببرد.
                self.pending_handshake = Some(frame);
                return Err(NEW_SESSION_SIGNAL.into());
            }
            if frame.sid != self.sid {
                continue;
            }
            // سقف حافظهٔ حذف تکراری در نشست طولانی؛ seq قدیمی با
            // مقایسهٔ recv_next هم دور ریخته می‌شود.
            if self.seen.len() > 8192 {
                self.seen.clear();
            }
            if !self.seen.insert(frame.dedupe_key) {
                continue;
            }
            if frame.seq > self.recv_next {
                if frame.seq > self.recv_next + 8192 {
                    continue; // seq نامعقول/خراب؛ حافظه را پر نمی‌کنیم
                }
                self.reorder.insert(frame.seq, frame.payload);
                if self.gap_since.is_none() {
                    self.gap_since = Some(tokio::time::Instant::now());
                }
                // از فرستنده بازفرست فریم گم‌شده را بخواه (با فاصلهٔ
                // حداقلی تا nack خودش طوفان نسازد).
                let nack_due = self
                    .last_nack
                    .map(|t| t.elapsed() >= NACK_INTERVAL)
                    .unwrap_or(true);
                if nack_due {
                    self.last_nack = Some(tokio::time::Instant::now());
                    let mut nack = Frame::new("nack");
                    nack.params = Some(serde_json::json!({"from": self.recv_next}));
                    let _ = self.send_frame(&nack).await;
                }
            } else if frame.seq == self.recv_next {
                self.reorder.insert(frame.seq, frame.payload);
            }
        }
    }

    pub async fn recv_frame(&mut self, timeout: Duration) -> Result<Frame> {
        // مهلت کلی است، نه به‌ازای هر تکه/nack؛ وگرنه فریم ناقص
        // نشست را بی‌نهایت معطل می‌کرد.
        // مهلت بی‌کاری است: هر تکه/nack تازه آن را از نو می‌کند تا
        // انتقال بزرگ سالم وسط راه با مهلت کلی کشته نشود.
        let mut deadline = tokio::time::Instant::now() + timeout;
        loop {
            let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
            if remaining.is_zero() {
                return Err("مهلت دریافت فریم تمام شد".into());
            }
            let raw = self.recv_raw(remaining).await?;
            let value: serde_json::Value = serde_json::from_slice(&raw)?;
            if value.get("kind").and_then(|k| k.as_str()) == Some("nack") {
                let from = value
                    .get("params")
                    .and_then(|p| p.get("from"))
                    .and_then(|f| f.as_u64())
                    .unwrap_or(0);
                self.retransmit_from(from).await;
                deadline = tokio::time::Instant::now() + timeout;
                continue;
            }
            if value.get("kind").and_then(|k| k.as_str()) == Some("frag") {
                let frag_id = value["frag_id"].as_str().unwrap_or("").to_string();
                let index = value["index"].as_u64().unwrap_or(0) as usize;
                let total = value["total"].as_u64().unwrap_or(0) as usize;
                let data = value["data"].as_str().unwrap_or("").to_string();
                // اعتبارسنجی تکه: total/index/data نامعقول یعنی فریم
                // خراب؛ حافظهٔ بازسازی نباید با آن پر شود.
                if frag_id.is_empty() || total == 0 || total > 10_000
                    || index >= total || data.len() > 45_000 {
                    continue;
                }
                if self.frag_parts.len() >= 4 && !self.frag_parts.contains_key(&frag_id) {
                    continue; // هم‌زمان بیش از ۴ پیام بزرگ بازسازی نمی‌شود
                }
                let entry = self
                    .frag_parts
                    .entry(frag_id.clone())
                    .or_insert_with(|| (total, HashMap::new()));
                if entry.0 != total {
                    continue;
                }
                entry.1.insert(index, data);
                if entry.1.len() == total && total > 0 {
                    let (_, parts) = self.frag_parts.remove(&frag_id).unwrap();
                    let mut joined = String::new();
                    for i in 0..total {
                        joined += parts.get(&i).map(|s| s.as_str()).unwrap_or("");
                    }
                    let decoded = B64.decode(joined)?;
                    return Ok(serde_json::from_slice(&decoded)?);
                }
                deadline = tokio::time::Instant::now() + timeout;
                continue;
            }
            return Ok(serde_json::from_value(value)?);
        }
    }

    pub fn sid(&self) -> &str {
        &self.sid
    }

    /// تعداد رله‌های زندهٔ همین لحظهٔ نشست.
    pub fn connected_relays(&self) -> usize {
        self.pool.live_connected()
    }

    /// اگر وسط این نشست دست‌دهی نشست تازه‌ای رسیده باشد، استخر رله و
    /// آن فریم را برمی‌گرداند تا پاسخ‌دهنده بدون اتصال دوباره بپذیردش.
    pub fn take_pending_handshake(self) -> Option<(RelayPool, super::nostr::RawFrame)> {
        let pending = self.pending_handshake?;
        Some((self.pool, pending))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, Ordering};

    /// رلهٔ ابری محلی که اولین فریم seq=2 سمت آغازگر را می‌اندازد؛
    /// نشست باید با nack و بازفرست همان فریم زنده بماند و ترتیب
    /// فریم‌ها حفظ شود (قبلاً همین گم‌شدن کل نشست را می‌کشت).
    #[tokio::test]
    async fn lost_frame_recovered_by_nack() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let dropped = Arc::new(AtomicBool::new(false));
        let peers: Arc<tokio::sync::Mutex<Vec<mpsc::Sender<String>>>> =
            Arc::new(tokio::sync::Mutex::new(Vec::new()));
        {
            let dropped = dropped.clone();
            let peers = peers.clone();
            tokio::spawn(async move {
                loop {
                    let Ok((tcp, _)) = listener.accept().await else { return };
                    let dropped = dropped.clone();
                    let peers = peers.clone();
                    tokio::spawn(async move {
                        let Ok(ws) = tokio_tungstenite::accept_async(tcp).await else {
                            return;
                        };
                        let (tx, mut rx) = mpsc::channel::<String>(64);
                        peers.lock().await.push(tx.clone());
                        let (mut sink, mut stream) = ws.split();
                        loop {
                            tokio::select! {
                                msg = rx.recv() => match msg {
                                    Some(text) => {
                                        if sink.send(Message::Text(text.into())).await.is_err() { break; }
                                    }
                                    None => break,
                                },
                                incoming = stream.next() => match incoming {
                                    Some(Ok(Message::Text(text))) => {
                                        let v: serde_json::Value =
                                            serde_json::from_str(&text).unwrap_or_default();
                                        let is_victim = v.get("seq").and_then(|s| s.as_u64()) == Some(2)
                                            && v.get("dir").and_then(|d| d.as_str()) == Some("i");
                                        if is_victim && !dropped.swap(true, Ordering::SeqCst) {
                                            continue; // فریم گم شد
                                        }
                                        for peer in peers.lock().await.iter() {
                                            if !peer.same_channel(&tx) {
                                                let _ = peer.try_send(text.to_string());
                                            }
                                        }
                                    }
                                    Some(Ok(Message::Ping(p))) => {
                                        let _ = sink.send(Message::Pong(p)).await;
                                    }
                                    _ => break,
                                },
                            }
                        }
                    });
                }
            });
        }

        let relays = vec![format!("ws://127.0.0.1:{port}/relay")];
        let base = std::env::temp_dir()
            .join(format!("ai-massages-nack-test-{}", std::process::id()));
        let agent = Identity::load_or_create_pair(&base.join("agent")).unwrap();
        let phone = Identity::load_or_create_pair(&base.join("phone")).unwrap();
        let topic = session_topic(&agent.public, &phone.public);

        let phone_task = {
            let relays = relays.clone();
            let topic = topic.clone();
            let phone = phone.clone();
            let agent_pub = agent.public.clone();
            tokio::spawn(async move {
                let mut pool = RelayPool::connect(&relays, &topic).await.unwrap();
                let first = loop {
                    let frame = pool.incoming.recv().await.unwrap();
                    if frame.seq == 0 && frame.dir == "i" {
                        break frame;
                    }
                };
                let (mut session, _) =
                    Session::accept(pool, &phone, &agent_pub, first).await.unwrap();
                let mut ids = Vec::new();
                for _ in 0..3 {
                    let frame = session
                        .recv_frame(Duration::from_secs(10))
                        .await
                        .expect("فریم باید با بازفرست برسد");
                    ids.push(frame.id.unwrap_or_default());
                }
                ids
            })
        };

        let (mut session, _) = Session::initiate(
            &relays,
            &topic,
            &agent,
            &phone.public,
            b"{\"kind\":\"hello\"}",
            Duration::from_secs(10),
        )
        .await
        .unwrap();
        for id in ["one", "two", "three"] {
            let mut frame = Frame::new("rpc");
            frame.id = Some(id.to_string());
            session.send_frame(&frame).await.unwrap();
        }
        // پردازش nack ورودی داخل recv_frame انجام می‌شود.
        let nack_pump = tokio::spawn(async move {
            let _ = session.recv_frame(Duration::from_secs(10)).await;
        });
        let ids = tokio::time::timeout(Duration::from_secs(15), phone_task)
            .await
            .expect("نشست نباید به‌خاطر یک فریم گم‌شده بمیرد")
            .unwrap();
        assert!(dropped.load(Ordering::SeqCst), "فریم قربانی باید انداخته شده باشد");
        assert_eq!(ids, vec!["one", "two", "three"]);
        nack_pump.abort();
    }
}
