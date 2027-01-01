//! پل JNI اپ اندروید Ai Massages به هسته Rust.
//!
//! دو بخش دارد:
//! ۱) سیاست صف ارسال از sms-core (توابع قدیمی، بدون تغییر).
//! ۲) لایه انتقال peer از sms-peer: هویت ثابت گوشی، جفت‌سازی با کد
//!    یک‌بارمصرف، حلقه پس‌زمینه نشست روی رله‌های کور WSS + Noise IK،
//!    صف درخواست RPC برای Kotlin و outbox پایدار رویدادها روی دیسک.
//!
//! قرارداد با Kotlin (کلاس NativeCore):
//! - peerStart(dir): وضعیت JSON؛ idempotent.
//! - peerPair(offer): مسدودکننده با مهلت؛ نتیجه JSON {ok,error?}.
//! - peerStatus(): وضعیت JSON.
//! - peerQueueEvent(json): رویداد در outbox دیسک می‌نشیند تا ack ایجنت.
//! - peerPollRequest(timeoutMs): درخواست {id,method,params} یا null.
//! - peerRespond(id, json): json به شکل {"result":...} یا {"error":"..."}.
//! - peerUnpair(): حذف جفت‌سازی (هویت گوشی می‌ماند).

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use serde::{Deserialize, Serialize};
use sms_core::QueuePolicy;
use sms_peer::relay::RelayPool;
use sms_peer::session::Session;
use sms_peer::{hex_decode, hex_encode, now_secs, pairing_topic, session_topic, Frame, Identity, PairingOffer};
use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, Instant};

// ---------- سیاست صف (قدیمی) ----------
// jlong اندروید همیشه i64 و jint همیشه i32 است.

/// فاصله حداقلی بین دو ارسال (ثانیه).
#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_minIntervalSecs() -> i64 {
    QueuePolicy::default().min_interval_secs
}

/// سقف ارسال ساعتی هر سیم.
#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_maxPerHour() -> i32 {
    QueuePolicy::default().max_per_hour as i32
}

/// سقف ارسال روزانه هر سیم.
#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_maxPerDay() -> i32 {
    QueuePolicy::default().max_per_day as i32
}

/// مدت cooldown پس از خطای اپراتور (ثانیه).
#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_cooldownSecs() -> i64 {
    QueuePolicy::default().cooldown_secs
}

/// برآورد حداقل زمان صف ارسال انبوه (دقیقه) با شبیه‌سازی دقیق هسته
/// (فاصله + سقف ساعت/روز هر سیم)؛ فرمول max قبلی کم‌برآورد می‌کرد.
#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_bulkEstimateMinutes(count: i32) -> i64 {
    let secs = sms_core::estimate_last_release_secs(
        count.max(0) as usize,
        QueuePolicy::default(),
    );
    (secs + 59) / 60
}

// ---------- حالت peer ----------

const MAX_OUTBOX: usize = 500;
/// سکوت طرف مقابل بیش از این یعنی نشست زامبی است؛ دیمن ایجنت زودتر
/// (۴۵ ثانیه) نشست تازه می‌سازد و گوشی آن را وسط نشست فعال می‌پذیرد.
const SESSION_IDLE_SECS: u64 = 60;
const EVENT_RESEND_SECS: u64 = 15;
/// گوشی هم مثل دیمن هر ۱۵ ثانیه سکوت ping می‌فرستد تا NAT/رله زنده
/// بماند و زامبی‌شدن نشست زود دیده شود (ping/pong متقارن دو سمت).
const PHONE_PING_SECS: u64 = 15;
/// سقف کلی تلاش جفت‌سازی روی گوشی؛ مهلت واقعی از انقضای کد می‌آید و
/// دست‌دهی در این بازه بازنشر می‌شود تا شنوندهٔ ایجنت (دیمن جفت‌سازی)
/// هر وقت روی رله مشترک شد آن را بگیرد.
const PAIR_TIMEOUT_SECS: u64 = 300;

#[derive(Serialize, Deserialize, Clone)]
struct OutboxEntry {
    id: String,
    event: serde_json::Value,
    queued_at: u64,
}

#[derive(Serialize, Deserialize, Default)]
struct PeerFile {
    agent_pub: Option<String>,
    #[serde(default)]
    relays: Vec<String>,
}

struct State {
    dir: PathBuf,
    identity: Identity,
    agent_pub: Option<Vec<u8>>,
    relays: Vec<String>,
    connected_relays: usize,
    session_active: bool,
    acked_ids: Vec<String>,
    last_error: Option<String>,
    outbox: Vec<OutboxEntry>,
}

struct Core {
    runtime: tokio::runtime::Runtime,
    state: Mutex<State>,
    /// درخواست‌های RPC در انتظار اجرا در Kotlin.
    requests: (Mutex<VecDeque<String>>, Condvar),
    /// پاسخ‌های Kotlin برای ارسال روی نشست فعال: (id, json, زمان ثبت).
    responses_tx: tokio::sync::mpsc::UnboundedSender<(String, String, Instant)>,
    responses_rx: Mutex<tokio::sync::mpsc::UnboundedReceiver<(String, String, Instant)>>,
    /// بیدارکردن حلقه پس‌زمینه هنگام جفت‌سازی/لغو/رویداد تازه.
    generation: tokio::sync::watch::Sender<u64>,
}

static CORE: OnceLock<Mutex<Option<Arc<Core>>>> = OnceLock::new();

fn core_slot() -> &'static Mutex<Option<Arc<Core>>> {
    CORE.get_or_init(|| Mutex::new(None))
}

fn get_core() -> Option<Arc<Core>> {
    core_slot().lock().ok().and_then(|g| g.clone())
}

fn bump(core: &Core) {
    core.generation.send_modify(|g| *g = g.wrapping_add(1));
}

fn write_atomic(path: &PathBuf, data: &str) {
    let tmp = path.with_extension("json.tmp");
    if std::fs::write(&tmp, data).is_ok() {
        let _ = std::fs::rename(&tmp, path);
    }
}

fn save_peer_file(state: &State) {
    let file = PeerFile {
        agent_pub: state.agent_pub.as_ref().map(|k| hex_encode(k)),
        relays: state.relays.clone(),
    };
    if let Ok(json) = serde_json::to_string(&file) {
        write_atomic(&state.dir.join("peer.json"), &json);
    }
}

fn save_outbox(state: &State) {
    if let Ok(json) = serde_json::to_string(&state.outbox) {
        write_atomic(&state.dir.join("outbox.json"), &json);
    }
}

fn status_json(core: Option<&Arc<Core>>) -> String {
    let Some(core) = core else {
        return serde_json::json!({
            "started": false, "paired": false, "connected_relays": 0,
            "session_active": false, "outbox_pending": 0,
            "agent_pub": null, "phone_pub": null, "relays": [],
            "last_error": null
        })
        .to_string();
    };
    match core.state.lock() {
        Ok(s) => serde_json::json!({
            "started": true,
            "paired": s.agent_pub.is_some(),
            "connected_relays": s.connected_relays,
            "session_active": s.session_active,
            "outbox_pending": s.outbox.len(),
            "acked_ids": s.acked_ids,
            "agent_pub": s.agent_pub.as_ref().map(|k| hex_encode(k)),
            "phone_pub": hex_encode(&s.identity.public),
            "relays": s.relays,
            "last_error": s.last_error,
        })
        .to_string(),
        Err(_) => "{\"started\":true,\"paired\":false,\"error\":\"قفل وضعیت خراب است\"}".to_string(),
    }
}

fn start_core(dir: &str) -> Result<Arc<Core>, String> {
    if let Some(core) = get_core() {
        return Ok(core);
    }
    let dir = PathBuf::from(dir);
    std::fs::create_dir_all(&dir).map_err(|e| format!("پوشه داده ساخته نشد: {e}"))?;
    let identity = Identity::load_or_create_pair(&dir)
        .map_err(|e| format!("هویت گوشی بارگذاری نشد: {e}"))?;

    let peer_file: PeerFile = std::fs::read_to_string(dir.join("peer.json"))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default();
    let agent_pub = peer_file
        .agent_pub
        .as_deref()
        .and_then(|h| hex_decode(h).ok())
        .filter(|k| k.len() == 32);
    let relays: Vec<String> = peer_file
        .relays
        .into_iter()
        .filter(|r| r.starts_with("wss://") || r.starts_with("ws://127.0.0.1") || r.starts_with("ws://localhost"))
        .collect();
    let outbox: Vec<OutboxEntry> = std::fs::read_to_string(dir.join("outbox.json"))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default();

    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .map_err(|e| format!("runtime ساخته نشد: {e}"))?;
    let (responses_tx, responses_rx) = tokio::sync::mpsc::unbounded_channel();
    let (generation, _) = tokio::sync::watch::channel(0u64);
    let core = Arc::new(Core {
        runtime,
        state: Mutex::new(State {
            dir,
            identity,
            agent_pub,
            relays,
            connected_relays: 0,
            session_active: false,
            acked_ids: Vec::new(),
            last_error: None,
            outbox,
        }),
        requests: (Mutex::new(VecDeque::new()), Condvar::new()),
        responses_tx,
        responses_rx: Mutex::new(responses_rx),
        generation,
    });

    {
        let mut slot = core_slot().lock().map_err(|_| "قفل هسته خراب است".to_string())?;
        if let Some(existing) = slot.as_ref() {
            return Ok(existing.clone());
        }
        *slot = Some(core.clone());
    }
    let bg = core.clone();
    core.runtime.spawn(async move { background_loop(bg).await });
    Ok(core)
}

/// خواب backoff که با بیداری نسل (جفت‌سازی/لغو/رلهٔ تازه/رویداد)
/// قطع می‌شود؛ قبلاً خواب ۳۰ تا ۶۰ ثانیه‌ای این تغییرات را معطل
/// می‌کرد و «اتصال همیشه خودکار» دیر برمی‌گشت.
async fn sleep_or_bump(gen_rx: &mut tokio::sync::watch::Receiver<u64>, secs: u64) {
    tokio::select! {
        _ = tokio::time::sleep(Duration::from_secs(secs)) => {}
        _ = gen_rx.changed() => {}
    }
}

/// حلقه پس‌زمینه: اگر جفت شده به موضوع نشست وصل می‌ماند و نشست ورودی
/// فقط از کلید allowlist می‌پذیرد؛ قطع/وصل دوباره با backoff نمایی.
async fn background_loop(core: Arc<Core>) {
    let mut backoff_secs = 2u64;
    let mut last_sid: Option<String> = None;
    loop {
        // اشتراک پیش از خواندن وضعیت تا بیداری جفت‌سازی گم نشود.
        let mut gen_rx = core.generation.subscribe();
        let (identity, agent_pub, relays) = match core.state.lock() {
            Ok(s) => (s.identity.clone(), s.agent_pub.clone(), s.relays.clone()),
            Err(_) => return,
        };
        let Some(agent_pub) = agent_pub else {
            // جفت نشده: تا جفت‌سازی بعدی بخواب (با سقف برای اطمینان).
            let _ = tokio::time::timeout(Duration::from_secs(30), gen_rx.changed()).await;
            continue;
        };
        if relays.is_empty() {
            set_error(&core, Some("فهرست رله‌ها خالی است؛ دوباره جفت‌سازی کن".into()));
            sleep_or_bump(&mut gen_rx, 30).await;
            continue;
        }
        let topic = session_topic(&agent_pub, &identity.public);
        let mut pool = match tokio::time::timeout(
            Duration::from_secs(40),
            RelayPool::connect(&relays, &topic),
        )
        .await
        {
            Ok(Ok(pool)) => pool,
            Ok(Err(e)) => {
                set_error(&core, Some(e.to_string()));
                set_connected(&core, 0);
                sleep_or_bump(&mut gen_rx, backoff_secs).await;
                backoff_secs = (backoff_secs * 2).min(60);
                continue;
            }
            Err(_) => {
                set_error(&core, Some("اتصال به رله‌ها طول کشید".into()));
                sleep_or_bump(&mut gen_rx, backoff_secs).await;
                backoff_secs = (backoff_secs * 2).min(60);
                continue;
            }
        };
        set_connected(&core, pool.connected);
        set_error(&core, None);

        // منتظر فریم آغازین نشست از ایجنت؛ با لغو جفت‌سازی بیدار می‌شویم.
        // ناظر هر رله خودش دوباره وصل می‌شود، پس استخر در این انتظار
        // نمی‌میرد؛ فقط شمار رله‌های زنده برای وضعیت اپ تازه می‌شود.
        let raw = loop {
            tokio::select! {
                frame = pool.incoming.recv() => match frame {
                    Some(f) if f.seq == 0 && f.dir == "i"
                        && last_sid.as_deref() != Some(f.sid.as_str()) => break Some(f),
                    Some(_) => continue,
                    None => break None,
                },
                _ = tokio::time::sleep(Duration::from_secs(5)) => {
                    set_connected(&core, pool.live_connected());
                    continue;
                }
                _ = gen_rx.changed() => {
                    // لغو جفت‌سازی یا افزودن رله تازه: استخر از نو ساخته شود
                    let relays_changed = core.state.lock()
                        .map(|s| s.relays != relays).unwrap_or(false);
                    if !still_paired_to(&core, &agent_pub) || relays_changed { break None; }
                }
            }
        };
        let Some(raw) = raw else {
            set_connected(&core, 0);
            tokio::time::sleep(Duration::from_secs(1)).await;
            continue;
        };
        // پذیرش و اجرای نشست؛ اگر وسط نشست فعال دست‌دهی نشست تازه‌ای
        // از ایجنت برسد (مثلاً پاسخ hello قبلی گم شده و ایجنت دوباره
        // تلاش کرده)، همان استخر رله برای نشست تازه به کار می‌رود و
        // اتصال دوباره لازم نیست.
        let mut next = Some((pool, raw));
        while let Some((pool, raw)) = next.take() {
            last_sid = Some(raw.sid.clone());
            match Session::accept(pool, &identity, &agent_pub, raw).await {
                Ok((mut session, _first_payload)) => {
                    backoff_secs = 2;
                    if let Ok(mut s) = core.state.lock() {
                        s.session_active = true;
                        s.last_error = None;
                    }
                    run_session(&core, &mut session, &agent_pub).await;
                    if let Ok(mut s) = core.state.lock() {
                        s.session_active = false;
                    }
                    next = session.take_pending_handshake();
                    if next.is_none() {
                        set_connected(&core, 0);
                    }
                }
                Err(e) => {
                    // کلید غیرمجاز یا دست‌دهی خراب؛ استخر مصرف شد، دوباره وصل می‌شویم.
                    set_error(&core, Some(format!("نشست ورودی پذیرفته نشد: {e}")));
                    set_connected(&core, 0);
                    sleep_or_bump(&mut gen_rx, backoff_secs).await;
                    backoff_secs = (backoff_secs * 2).min(60);
                }
            }
        }
    }
}

fn still_paired_to(core: &Core, agent_pub: &[u8]) -> bool {
    core.state
        .lock()
        .map(|s| s.agent_pub.as_deref() == Some(agent_pub))
        .unwrap_or(false)
}

fn set_connected(core: &Core, n: usize) {
    if let Ok(mut s) = core.state.lock() {
        s.connected_relays = n;
    }
}

fn set_error(core: &Core, err: Option<String>) {
    if let Ok(mut s) = core.state.lock() {
        s.last_error = err;
    }
}

/// نشست فعال: درخواست RPC به صف Kotlin، پاسخ Kotlin به ایجنت،
/// رویدادهای outbox تا ack. بی‌کاری طولانی نشست را می‌بندد تا
/// دست‌دهی تازه ایجنت دوباره پذیرفته شود.
async fn run_session(core: &Arc<Core>, session: &mut Session, agent_pub: &[u8]) {
    let mut sent_at: HashMap<String, Instant> = HashMap::new();
    let mut last_rx = Instant::now();
    let mut last_ping = Instant::now();
    loop {
        if !still_paired_to(core, agent_pub) {
            return;
        }
        set_connected(core, session.connected_relays());
        // پاسخ‌های Kotlin
        let mut responses = Vec::new();
        if let Ok(mut rx) = core.responses_rx.lock() {
            while let Ok(item) = rx.try_recv() {
                responses.push(item);
            }
        }
        for (id, json, queued) in responses {
            if queued.elapsed() > Duration::from_secs(300) {
                continue; // پاسخ کهنه نشست قبلی
            }
            let value: serde_json::Value =
                serde_json::from_str(&json).unwrap_or(serde_json::Value::Null);
            let mut frame = Frame::new("rpc_result");
            frame.id = Some(id);
            if let Some(err) = value.get("error").and_then(|e| e.as_str()) {
                frame.error = Some(err.to_string());
            } else if let Some(result) = value.get("result") {
                frame.result = Some(result.clone());
            } else {
                frame.result = Some(value);
            }
            if session.send_frame(&frame).await.is_err() {
                return;
            }
        }
        // رویدادهای outbox (ارسال دوباره تا ack، با فاصله)
        let due: Vec<OutboxEntry> = match core.state.lock() {
            Ok(s) => s
                .outbox
                .iter()
                .filter(|e| {
                    sent_at
                        .get(&e.id)
                        .map(|t| t.elapsed() >= Duration::from_secs(EVENT_RESEND_SECS))
                        .unwrap_or(true)
                })
                .cloned()
                .collect(),
            Err(_) => return,
        };
        for entry in due {
            let mut frame = Frame::new("event");
            frame.id = Some(entry.id.clone());
            frame.result = Some(entry.event.clone());
            if session.send_frame(&frame).await.is_err() {
                return;
            }
            sent_at.insert(entry.id, Instant::now());
        }
        if last_rx.elapsed() >= Duration::from_secs(PHONE_PING_SECS)
            && last_ping.elapsed() >= Duration::from_secs(PHONE_PING_SECS)
        {
            let mut ping = Frame::new("ping");
            ping.id = Some(format!("phone-{}", now_secs()));
            if session.send_frame(&ping).await.is_err() {
                return;
            }
            last_ping = Instant::now();
        }
        // فریم ورودی با مهلت کوتاه تا پاسخ/رویداد تازه معطل نماند.
        match session.recv_frame(Duration::from_millis(500)).await {
            Ok(frame) => {
                last_rx = Instant::now();
                match frame.kind.as_str() {
                    "rpc" => {
                        if let (Some(id), Some(method)) = (frame.id, frame.method) {
                            let req = serde_json::json!({
                                "id": id, "method": method,
                                "params": frame.params.unwrap_or(serde_json::json!({}))
                            })
                            .to_string();
                            if let Ok(mut q) = core.requests.0.lock() {
                                if q.len() < 64 {
                                    q.push_back(req);
                                }
                            }
                            core.requests.1.notify_all();
                        }
                    }
                    "ack" => {
                        if let Some(id) = frame.id {
                            sent_at.remove(&id);
                            if let Ok(mut s) = core.state.lock() {
                                s.outbox.retain(|e| e.id != id);
                                if !s.acked_ids.contains(&id) {
                                    s.acked_ids.push(id);
                                    let excess = s.acked_ids.len().saturating_sub(200);
                                    if excess > 0 { s.acked_ids.drain(..excess); }
                                }
                                save_outbox(&s);
                            }
                        }
                    }
                    "ping" => {
                        let mut pong = Frame::new("pong");
                        pong.id = frame.id;
                        if session.send_frame(&pong).await.is_err() {
                            return;
                        }
                    }
                    _ => {}
                }
            }
            Err(e) => {
                let msg = e.to_string();
                if msg == sms_peer::session::NEW_SESSION_SIGNAL {
                    // نشست تازه در انتظار پذیرش است؛ خطا نیست.
                    return;
                } else if msg.contains("مهلت دریافت فریم") {
                    if last_rx.elapsed() >= Duration::from_secs(SESSION_IDLE_SECS) {
                        return;
                    }
                } else {
                    set_error(core, Some(msg));
                    return;
                }
            }
        }
    }
}

async fn pair_async(core: Arc<Core>, offer_text: String) -> Result<serde_json::Value, String> {
    let offer = PairingOffer::decode(&offer_text)
        .map_err(|_| "کد جفت‌سازی نامعتبر است؛ کد کامل را از ایجنت بگیر و دوباره بچسبان".to_string())?;
    if offer.v != 1 {
        return Err("نسخه کد جفت‌سازی پشتیبانی نمی‌شود".into());
    }
    if offer.expires_at <= now_secs() {
        return Err("کد جفت‌سازی منقضی شده است؛ کد تازه بگیر".into());
    }
    let agent_pub = hex_decode(&offer.agent_pub)
        .ok()
        .filter(|k| k.len() == 32)
        .ok_or("کلید ایجنت در کد جفت‌سازی نامعتبر است")?;
    let relays: Vec<String> = offer
        .relays
        .iter()
        .filter(|r| r.starts_with("wss://") || r.starts_with("ws://127.0.0.1") || r.starts_with("ws://localhost"))
        .cloned()
        .collect();
    if relays.is_empty() {
        return Err("در کد جفت‌سازی رله معتبری نیست".into());
    }
    let identity = core
        .state
        .lock()
        .map_err(|_| "قفل وضعیت خراب است".to_string())?
        .identity
        .clone();
    let topic = pairing_topic(&agent_pub);
    let payload = serde_json::json!({
        "kind": "pair", "secret": offer.secret, "device": "Ai Massages"
    })
    .to_string();
    // مهلت دست‌دهی: تا نزدیک انقضای کد (با سقف کلی)، منهای ذخیره‌ای
    // برای رسیدن pair_ok. قبلاً ۶۰ ثانیه ثابت بود و اگر شنوندهٔ ایجنت
    // دیرتر روی رله می‌آمد، فریم زودگذر گم و جفت‌سازی شکست می‌خورد.
    let remaining = offer.expires_at.saturating_sub(now_secs());
    let budget = remaining.min(PAIR_TIMEOUT_SECS);
    if budget < 20 {
        return Err("کد جفت‌سازی در آستانهٔ انقضاست؛ کد تازه بگیر".into());
    }
    let initiate_timeout = Duration::from_secs(budget.saturating_sub(15).max(10));
    let (mut session, _hello) = Session::initiate(
        &relays,
        &topic,
        &identity,
        &agent_pub,
        payload.as_bytes(),
        initiate_timeout,
    )
    .await
    .map_err(|e| e.to_string())?;
    // منتظر pair_ok از ایجنت (ممکن است فریم دیگری زودتر برسد).
    let deadline = Instant::now() + Duration::from_secs(30);
    loop {
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err("ایجنت جفت‌سازی را تأیید نکرد؛ کد تازه بگیر".into());
        }
        let frame = session
            .recv_frame(left)
            .await
            .map_err(|e| format!("ایجنت جفت‌سازی را تأیید نکرد: {e}"))?;
        if frame.kind == "pair_ok" {
            break;
        }
        if frame.kind == "pair_reject" || frame.kind == "pair_error" || frame.error.is_some() {
            return Err(frame
                .error
                .unwrap_or_else(|| "ایجنت جفت‌سازی را رد کرد".into()));
        }
    }
    {
        let mut s = core.state.lock().map_err(|_| "قفل وضعیت خراب است".to_string())?;
        s.agent_pub = Some(agent_pub.clone());
        s.relays = relays.clone();
        s.last_error = None;
        save_peer_file(&s);
    }
    bump(&core);
    Ok(serde_json::json!({
        "ok": true, "paired": true,
        "agent_pub": hex_encode(&agent_pub), "relays": relays
    }))
}

// ---------- توابع JNI peer ----------

fn jstring_to_string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    env.get_string(s).ok().map(|js| js.into())
}

fn string_to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    match env.new_string(s) {
        Ok(js) => js.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerStart(
    mut env: JNIEnv,
    _class: JClass,
    dir: JString,
) -> jstring {
    let Some(dir) = jstring_to_string(&mut env, &dir) else {
        return string_to_jstring(&mut env, "{\"started\":false,\"error\":\"مسیر داده نامعتبر است\"}");
    };
    let out = match start_core(&dir) {
        Ok(core) => status_json(Some(&core)),
        Err(e) => serde_json::json!({"started": false, "paired": false, "error": e}).to_string(),
    };
    string_to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerPair(
    mut env: JNIEnv,
    _class: JClass,
    offer: JString,
) -> jstring {
    let out = (|| -> String {
        let Some(offer) = jstring_to_string(&mut env, &offer) else {
            return "{\"ok\":false,\"error\":\"کد جفت‌سازی نامعتبر است\"}".into();
        };
        let Some(core) = get_core() else {
            return "{\"ok\":false,\"error\":\"لایه همتا شروع نشده است؛ اول سرویس Ai Massages را باز کن\"}".into();
        };
        let result = core.runtime.block_on(async {
            tokio::time::timeout(
                Duration::from_secs(PAIR_TIMEOUT_SECS + 45),
                pair_async(core.clone(), offer),
            )
            .await
        });
        let out = match result {
            Ok(Ok(v)) => return v.to_string(),
            Ok(Err(e)) => e,
            Err(_) => {
                "جفت‌سازی طول کشید؛ اینترنت گوشی و آنلاین‌بودن ایجنت را بررسی کن و کد تازه بگیر"
                    .to_string()
            }
        };
        // خطا در وضعیت هم می‌ماند تا در اپ دیده شود، نه فقط پیام گذرا.
        set_error(&core, Some(out.clone()));
        serde_json::json!({"ok": false, "error": out}).to_string()
    })();
    string_to_jstring(&mut env, &out)
}

#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerStatus(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let core = get_core();
    string_to_jstring(&mut env, &status_json(core.as_ref()))
}

#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerQueueEvent(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) {
    let Some(json) = jstring_to_string(&mut env, &json) else { return };
    let Some(core) = get_core() else { return };
    let event: serde_json::Value = match serde_json::from_str(&json) {
        Ok(v) => v,
        Err(_) => return,
    };
    let id = event
        .get("id")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .unwrap_or_else(|| {
            format!(
                "evt-{}-{}",
                now_secs(),
                hex_encode(&rand_id())
            )
        });
    if let Ok(mut s) = core.state.lock() {
        if s.outbox.iter().any(|e| e.id == id) {
            return;
        }
        s.outbox.push(OutboxEntry {
            id,
            event,
            queued_at: now_secs(),
        });
        if s.outbox.len() > MAX_OUTBOX {
            let excess = s.outbox.len() - MAX_OUTBOX;
            s.outbox.drain(0..excess);
        }
        save_outbox(&s);
    }
    bump(&core);
}

fn rand_id() -> [u8; 6] {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let mixed = nanos ^ ((std::process::id() as u128) << 64);
    let bytes = mixed.to_le_bytes();
    [bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5]]
}

#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerPollRequest(
    mut env: JNIEnv,
    _class: JClass,
    timeout_ms: i64,
) -> jstring {
    let Some(core) = get_core() else {
        return std::ptr::null_mut();
    };
    let deadline = Instant::now() + Duration::from_millis(timeout_ms.max(0) as u64);
    let (lock, cvar) = &core.requests;
    let Ok(mut queue) = lock.lock() else {
        return std::ptr::null_mut();
    };
    loop {
        if let Some(req) = queue.pop_front() {
            drop(queue);
            return string_to_jstring(&mut env, &req);
        }
        let now = Instant::now();
        if now >= deadline {
            return std::ptr::null_mut();
        }
        match cvar.wait_timeout(queue, deadline - now) {
            Ok((q, _)) => queue = q,
            Err(_) => return std::ptr::null_mut(),
        }
    }
}

#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerRespond(
    mut env: JNIEnv,
    _class: JClass,
    id: JString,
    json: JString,
) {
    let (Some(id), Some(json)) = (
        jstring_to_string(&mut env, &id),
        jstring_to_string(&mut env, &json),
    ) else {
        return;
    };
    if let Some(core) = get_core() {
        let _ = core.responses_tx.send((id, json, Instant::now()));
    }
}

#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerUnpair(_env: JNIEnv, _class: JClass) {
    if let Some(core) = get_core() {
        if let Ok(mut s) = core.state.lock() {
            s.agent_pub = None;
            s.relays.clear();
            s.connected_relays = 0;
            s.session_active = false;
            save_peer_file(&s);
        }
        bump(&core);
    }
}

/// افزودن رله سفارشی کاربر (مثل Worker Cloudflare خودش) کنار رله‌های
/// موجود؛ آدرس https به wss و مسیر /relay نرمال می‌شود. خروجی JSON وضعیت.
#[no_mangle]
pub extern "C" fn Java_ir_smspeer_app_NativeCore_peerAddRelay(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    let out = (|| -> String {
        let Some(raw) = jstring_to_string(&mut env, &url) else {
            return "{\"ok\":false,\"error\":\"آدرس رله نامعتبر است\"}".into();
        };
        let mut u = raw.trim().trim_end_matches('/').to_string();
        if let Some(rest) = u.strip_prefix("https://") {
            u = format!("wss://{rest}");
        } else if let Some(rest) = u.strip_prefix("http://") {
            u = format!("ws://{rest}");
        }
        if !u.starts_with("wss://") && !u.starts_with("ws://127.0.0.1") && !u.starts_with("ws://localhost") {
            return "{\"ok\":false,\"error\":\"آدرس رله باید با https:// یا wss:// شروع شود\"}".into();
        }
        if !u.ends_with("/relay") && u.matches('/').count() == 2 {
            u.push_str("/relay");
        }
        let Some(core) = get_core() else {
            return "{\"ok\":false,\"error\":\"لایه همتا شروع نشده است\"}".into();
        };
        if let Ok(mut s) = core.state.lock() {
            s.relays.retain(|r| r != &u);
            s.relays.insert(0, u.clone());
            save_peer_file(&s);
        }
        bump(&core);
        serde_json::json!({"ok": true, "relay": u}).to_string()
    })();
    string_to_jstring(&mut env, &out)
}
