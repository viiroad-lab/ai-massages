//! سرور MCP «Ai Massages» روی stdio (JSON-RPC 2.0، tokio).
//!
//! گوشی جفت‌شده از کانال peer رمزنگاری‌شده (رلهٔ کور WSS + Noise IK،
//! crate ‏sms-peer) در دسترس است؛ هیچ سرور واسطی متن پیامک را نمی‌بیند.
//! حالت محلی در `AI_MASSAGES_HOME` یا `~/.local/state/ai-massages` می‌ماند:
//! هویت X25519 ماشین + `state.json` (کلید گوشی، رله‌ها، راز جفت‌سازی
//! در انتظار، صف آفلاین ماشین و رویدادهای اخیر؛ مجوز 0600).
//!
//! قواعد ایمنی: تا وقتی گوشی جفت نشده هیچ ارسالی نیست؛ ارسال انبوه فقط
//! با `confirmed=true`؛ اگر گوشی آفلاین باشد، ارسال تأییدشده در صف
//! آفلاین ماشین می‌ماند و در نشست بعدی، پیش از RPC اصلی، تحویل داده می‌شود.

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sms_peer::relay::RelayPool;
use sms_peer::session::Session;
use sms_peer::{
    hex_decode, hex_encode, now_secs, pairing_topic, session_topic, Frame, Identity, PairingOffer,
    DEFAULT_RELAYS,
};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::sync::Mutex;

const SERVER_NAME: &str = "ai-massages-mcp";
const SERVER_VERSION: &str = "0.6.1";
const DISPLAY_NAME: &str = "Ai Massages";
const PAIRING_TTL_SECS: u64 = 600; // راز جفت‌سازی: ۱۰ دقیقه، یک‌بارمصرف
/// بعد از جفت‌سازی موفق، شنونده این‌قدر می‌ماند تا تکرار دست‌دهی گوشی
/// (اگر pair_hello یا pair_ok اول گم شده باشد) دوباره پاسخ بگیرد.
const PAIRING_LINGER_SECS: u64 = 90;
const MAX_EVENTS: usize = 500;
/// ping متقارن با گوشی: هر ۱۵ ثانیه سکوت یک ping؛ سکوت ۴۵ ثانیه‌ای
/// (سه ping بی‌پاسخ) نشست زامبی است و از نو ساخته می‌شود. گوشی با
/// سکوت ۶۰ ثانیه‌ای نشست را رها می‌کند، پس دیمن همیشه اول بازسازی
/// می‌کند و گوشی دست‌دهی تازه را وسط نشست فعال می‌پذیرد.
const DAEMON_PING_SECS: u64 = 15;
const DAEMON_SILENCE_SECS: u64 = 45;

const NOT_PAIRED_FA: &str = "گوشی هنوز با Ai Massages جفت نشده است؛ اول با sms_pairing_offer کد جفت‌سازی بگیر و در اپ گوشی وارد کن. هیچ پیامکی ارسال نشد.";

// ---------- حالت محلی ----------

#[derive(Debug, Clone, Serialize, Deserialize)]
struct OutboxItem {
    id: String,
    method: String,
    params: Value,
    queued_at: u64,
}

/// دستهٔ انبوه خشک محلی ماشین: هیچ RPCای به گوشی نمی‌رود و هیچ
/// پیامکی ارسال نمی‌شود؛ پیشرفت از sms_core::DryRunBatch می‌آید.
#[derive(Debug, Clone, Serialize, Deserialize)]
struct DryBatchState {
    id: String,
    recipients: Vec<String>,
    text: String,
    sim: Option<i64>,
    interval_secs: i64,
    started_at: i64,
    paused_total_secs: i64,
    paused_since: Option<i64>,
    cancelled_at: Option<i64>,
}

impl DryBatchState {
    fn batch(&self) -> sms_core::DryRunBatch {
        sms_core::DryRunBatch {
            recipients: self.recipients.clone(),
            interval_secs: self.interval_secs,
            started_at: self.started_at,
            paused_total_secs: self.paused_total_secs,
            paused_since: self.paused_since,
            cancelled_at: self.cancelled_at,
        }
    }
    fn apply(&mut self, batch: &sms_core::DryRunBatch) {
        self.paused_total_secs = batch.paused_total_secs;
        self.paused_since = batch.paused_since;
        self.cancelled_at = batch.cancelled_at;
    }
    fn report(&self, now: i64) -> Value {
        let st = self.batch().status(now);
        let state = if st.cancelled {
            "cancelled"
        } else if st.finished {
            "finished"
        } else if st.paused {
            "paused"
        } else {
            "running"
        };
        json!({
            "batch_id": self.id,
            "dry_run": true,
            "real_sms_sent": 0,
            "state": state,
            "recipients": st.total,
            "sent_simulated": st.sent,
            "pending": st.pending,
            "interval_secs": self.interval_secs,
            "sim": self.sim,
            "started_at": self.started_at,
            "active_elapsed_secs": st.active_elapsed_secs,
            "eta_secs": st.eta_secs,
            "recipients_list": self.recipients,
        })
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct State {
    #[serde(default)]
    phone_pub: Option<String>,
    #[serde(default)]
    relays: Vec<String>,
    #[serde(default)]
    pending_secret: Option<String>,
    #[serde(default)]
    pending_expires: Option<u64>,
    #[serde(default)]
    outbox: Vec<OutboxItem>,
    #[serde(default)]
    events: Vec<Value>,
    #[serde(default)]
    dry_batches: Vec<DryBatchState>,
}

impl Default for State {
    fn default() -> Self {
        Self {
            phone_pub: None,
            relays: DEFAULT_RELAYS.iter().map(|s| s.to_string()).collect(),
            pending_secret: None,
            pending_expires: None,
            outbox: Vec::new(),
            events: Vec::new(),
            dry_batches: Vec::new(),
        }
    }
}

struct App {
    home: PathBuf,
    identity: Identity,
    state: State,
    pairing_task: Option<tokio::task::JoinHandle<()>>,
}

type Shared = Arc<Mutex<App>>;

fn home_dir() -> PathBuf {
    if let Ok(h) = std::env::var("AI_MASSAGES_HOME") {
        if !h.trim().is_empty() {
            return PathBuf::from(h);
        }
    }
    let base = std::env::var("HOME").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(base).join(".local/state/ai-massages")
}

impl App {
    fn load() -> Result<Self, String> {
        let home = home_dir();
        std::fs::create_dir_all(&home).map_err(|e| format!("ساخت پوشهٔ حالت Ai Massages نشد: {e}"))?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&home, std::fs::Permissions::from_mode(0o700));
        }
        let identity = Identity::load_or_create_pair(&home)
            .map_err(|e| format!("بارگذاری هویت Ai Massages نشد: {e}"))?;
        let mut state = State::default();
        let state_path = home.join("state.json");
        if let Ok(raw) = std::fs::read_to_string(&state_path) {
            match serde_json::from_str::<State>(&raw) {
                Ok(s) => state = s,
                Err(e) => eprintln!("[ai-massages] state.json خوانا نیست، از حالت پیش‌فرض شروع می‌شود: {e}"),
            }
        }
        if state.relays.is_empty() {
            state.relays = DEFAULT_RELAYS.iter().map(|s| s.to_string()).collect();
        }
        // بازنویسی فهرست رله از محیط: مسیر نصب رلهٔ ابری Cloudflare
        // (wss://…/relay) بدون دست‌کاری دستی state.json. مثال:
        // AI_MASSAGES_RELAYS="wss://ai-massages-relay.<sub>.workers.dev/relay,wss://nos.lol"
        if let Some(relays) = relays_from_env() {
            for r in relays.into_iter().rev() {
                state.relays.retain(|x| x != &r);
                state.relays.insert(0, r);
            }
        }
        // راز جفت‌سازی منقضی‌شده از اجرای قبلی را پاک کن.
        let expired_pending = matches!(state.pending_expires, Some(exp) if exp <= now_secs());
        if expired_pending {
            state.pending_secret = None;
            state.pending_expires = None;
        }
        let mut app = Self { home, identity, state, pairing_task: None };
        // بارگذاری هرگز بی‌قید نمی‌نویسد: هر فراخوانی MCP یک دیمن
        // تکراری spawn می‌کند و save هنگام load آن نمونهٔ تکراری
        // می‌توانست تغییر تازهٔ پروسهٔ دیگر (دستهٔ خشک، رویداد،
        // پاک‌کردن چت، صف آفلاین) را با نسخهٔ کهنه بازنویسی کند؛
        // در تست خشک دقیقاً دستهٔ تازه همین‌طور گم شد. فقط پاک‌سازی
        // راز منقضی، زیر قفل و بعد از خواندن دوباره، ذخیره می‌شود.
        if expired_pending {
            let _state_guard = app.state_lock();
            app.reload_state();
            if matches!(app.state.pending_expires, Some(exp) if exp <= now_secs()) {
                app.state.pending_secret = None;
                app.state.pending_expires = None;
                app.save();
            }
        }
        Ok(app)
    }

    /// خواندن دوبارهٔ state.json از دیسک؛ دیمن جفت‌سازی و پروسهٔ MCP
    /// هر دو این فایل را می‌نویسند و هیچ‌کدام نباید نسخهٔ کهنهٔ دیگری
    /// را روی تغییرات تازه بنویسد.
    fn reload_state(&mut self) {
        if let Ok(raw) = std::fs::read_to_string(self.home.join("state.json")) {
            if let Ok(mut state) = serde_json::from_str::<State>(&raw) {
                if state.relays.is_empty() {
                    state.relays = DEFAULT_RELAYS.iter().map(|s| s.to_string()).collect();
                }
                if let Some(relays) = relays_from_env() {
                    for r in relays.into_iter().rev() {
                        state.relays.retain(|x| x != &r);
                        state.relays.insert(0, r);
                    }
                }
                self.state = state;
            }
        }
    }

    /// ذخیرهٔ اتمیک state.json با مجوز 0600 (نام موقت یکتا برای هر پروسه).
    fn save(&self) {
        let path = self.home.join("state.json");
        let tmp = self.home.join(format!("state.json.tmp.{}", std::process::id()));
        let Ok(raw) = serde_json::to_string_pretty(&self.state) else { return };
        if std::fs::write(&tmp, raw).is_err() {
            return;
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o600));
        }
        let _ = std::fs::rename(&tmp, &path);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
        }
    }

    /// قفل بین‌پروسه‌ای state.json: دیمن و پروسهٔ MCP هر دو می‌نویسند
    /// و reload+save بدون قفل می‌توانست تغییر هم‌زمان طرف دیگر را
    /// (مثلاً پاک‌کردن چت ایجنت) با نسخهٔ کهنه زنده کند. نگه‌دارنده
    /// باید reload_state و save را داخل همین قفل انجام دهد.
    fn state_lock(&self) -> Option<std::fs::File> {
        let file = std::fs::OpenOptions::new()
            .create(true)
            .write(true)
            .open(self.home.join("state.lock"))
            .ok()?;
        for _ in 0..500 {
            if file.try_lock().is_ok() {
                return Some(file);
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        None
    }
}

/// فهرست رله از AI_MASSAGES_RELAYS (جدا با کاما)؛ فقط wss و
/// ws روی loopback برای تست محلی پذیرفته می‌شود.
fn relays_from_env() -> Option<Vec<String>> {
    let raw = std::env::var("AI_MASSAGES_RELAYS").ok()?;
    let relays: Vec<String> = raw
        .split(',')
        .map(|r| r.trim().to_string())
        .filter(|r| {
            r.starts_with("wss://")
                || r.starts_with("ws://127.0.0.1")
                || r.starts_with("ws://localhost")
        })
        .collect();
    if relays.is_empty() { None } else { Some(relays) }
}

fn random_id() -> String {
    hex_encode(&rand::random::<[u8; 8]>())
}

// ---------- جفت‌سازی (پس‌زمینه) ----------

#[derive(Debug, PartialEq)]
enum PairingOutcome {
    Paired,
    Expired,
    /// کد تازه‌ای صادر شده؛ این شنونده باید کنار برود.
    Superseded,
    /// جفت‌سازی لغو شده (راز در انتظار پاک شده).
    Cancelled,
}

/// راز در انتظار روی دیسک؛ دیمن و پروسهٔ MCP از این راه هماهنگ می‌شوند.
fn disk_pending(home: &std::path::Path) -> Option<String> {
    let raw = std::fs::read_to_string(home.join("state.json")).ok()?;
    let state: State = serde_json::from_str(&raw).ok()?;
    state.pending_secret
}

fn pairing_log(msg: &str) {
    eprintln!("[ai-massages pairing {}] {msg}", now_secs());
}

/// گوش‌دادن به موضوع جفت‌سازی تا انقضای راز: اولین فریم گوشی با راز درست،
/// کلید گوشی را ثبت و پاسخ pair_ok می‌گیرد. راز اشتباه راز را مصرف نمی‌کند
/// (۱۶ بایت تصادفی است) ولی نشست رد می‌شود و گوش‌دادن ادامه می‌یابد.
/// بعد از موفقیت تا PAIRING_LINGER_SECS می‌ماند تا تکرار دست‌دهی همان
/// گوشی دوباره pair_ok بگیرد. این تابع در دیمن جدا اجرا می‌شود، نه فقط
/// در پروسهٔ stdio که با پایان نشست MCP بسته می‌شود؛ علت اصلی شکست
/// جفت‌سازی واقعی همین بود: کد صادر می‌شد، پروسه می‌مرد، شنونده‌ای
/// روی رلهٔ زودگذر نبود و گوشی تا انقضا منتظر می‌ماند.
async fn pairing_listener(shared: Shared, secret: String, expires_at: u64) -> PairingOutcome {
    let (identity, relays, home) = {
        let mut app = shared.lock().await;
        app.reload_state();
        (app.identity.clone(), app.state.relays.clone(), app.home.clone())
    };
    let topic = pairing_topic(&identity.public);
    let mut paired_remote: Option<Vec<u8>> = None;
    let mut linger_until: Option<u64> = None;
    pairing_log(&format!("شنونده شروع شد؛ رله‌ها: {}", relays.join(", ")));
    'reconnect: loop {
        let deadline = linger_until.unwrap_or(expires_at);
        if now_secs() >= deadline {
            break;
        }
        // هماهنگی با پروسهٔ MCP: کد تازه یا لغو جفت‌سازی.
        match disk_pending(&home).as_deref() {
            Some(current) if current != secret => return PairingOutcome::Superseded,
            None if paired_remote.is_none() => return PairingOutcome::Cancelled,
            _ => {}
        }
        let mut pool = match RelayPool::connect(&relays, &topic).await {
            Ok(p) => {
                pairing_log(&format!("به {} رله وصل شد", p.connected));
                p
            }
            Err(e) => {
                pairing_log(&format!("اتصال رله نشد: {e}"));
                tokio::time::sleep(Duration::from_secs(3)).await;
                continue 'reconnect;
            }
        };
        loop {
            let deadline = linger_until.unwrap_or(expires_at);
            let remaining = deadline.saturating_sub(now_secs());
            if remaining == 0 {
                break 'reconnect;
            }
            // برش کوتاه برای دیدن کد تازه/لغو و انقضا.
            let raw = match tokio::time::timeout(
                Duration::from_secs(remaining.min(2)),
                pool.incoming.recv(),
            )
            .await
            {
                Ok(Some(raw)) => raw,
                Ok(None) => continue 'reconnect, // همهٔ رله‌ها قطع شدند
                Err(_) => {
                    // بررسی دوره‌ای کد تازه/لغو، بدون اتصال دوبارهٔ رله‌ها.
                    match disk_pending(&home).as_deref() {
                        Some(current) if current != secret => {
                            return PairingOutcome::Superseded
                        }
                        None if paired_remote.is_none() => {
                            return PairingOutcome::Cancelled
                        }
                        _ => continue,
                    }
                }
            };
            if raw.seq != 0 || raw.dir != "i" {
                continue;
            }
            // accept_pairing استخر را مصرف می‌کند؛ بعد از هر تلاش
            // باید دوباره به رله‌ها وصل شد.
            let (mut session, payload, remote) =
                match Session::accept_pairing(pool, &identity, raw).await {
                    Ok(v) => v,
                    Err(e) => {
                        pairing_log(&format!("دست‌دهی جفت‌سازی رد شد: {e}"));
                        tokio::time::sleep(Duration::from_millis(500)).await;
                        continue 'reconnect;
                    }
                };
            let offered = serde_json::from_slice::<Value>(&payload)
                .ok()
                .and_then(|v| {
                    let kind_ok = v
                        .get("kind")
                        .and_then(|k| k.as_str())
                        .map(|k| k == "pair")
                        .unwrap_or(true);
                    if kind_ok {
                        v.get("secret").and_then(|s| s.as_str()).map(|s| s.to_string())
                    } else {
                        None
                    }
                });
            let same_phone = paired_remote
                .as_deref()
                .map(|p| p == remote.as_slice())
                .unwrap_or(true);
            let valid = offered.as_deref() == Some(secret.as_str())
                && now_secs() < expires_at
                && same_phone;
            if !valid {
                pairing_log("راز جفت‌سازی درست نبود یا گوشی دیگری بود؛ رد شد");
                let mut err = Frame::new("pair_error");
                err.error = Some("راز جفت‌سازی Ai Massages درست نیست یا منقضی شده؛ کد تازه بگیر.".into());
                let _ = session.send_frame(&err).await;
                continue 'reconnect;
            }
            if paired_remote.is_none() {
                let mut app = shared.lock().await;
                app.reload_state();
                // اگر در این فاصله کد تازه‌ای صادر شده، این راز دیگر معتبر نیست.
                if app.state.pending_secret.as_deref() != Some(secret.as_str()) {
                    return PairingOutcome::Superseded;
                }
                app.state.phone_pub = Some(hex_encode(&remote));
                app.state.pending_secret = None;
                app.state.pending_expires = None;
                app.save();
                paired_remote = Some(remote.clone());
                linger_until = Some((now_secs() + PAIRING_LINGER_SECS).min(expires_at));
                pairing_log(&format!(
                    "جفت‌سازی انجام شد؛ گوشی {}…",
                    &hex_encode(&remote)[..12]
                ));
            } else {
                pairing_log("تکرار دست‌دهی همان گوشی؛ pair_ok دوباره فرستاده شد");
            }
            let mut ok = Frame::new("pair_ok");
            ok.result = Some(json!({"paired": true, "name": DISPLAY_NAME}));
            let _ = session.send_frame(&ok).await;
            continue 'reconnect;
        }
    }
    if paired_remote.is_some() {
        return PairingOutcome::Paired;
    }
    // انقضا: راز در انتظار همین کد را پاک کن (بدون بازنویسی تغییرات تازه).
    let mut app = shared.lock().await;
    app.reload_state();
    if app.state.pending_secret.as_deref() == Some(secret.as_str()) {
        app.state.pending_secret = None;
        app.state.pending_expires = None;
        app.save();
    }
    pairing_log("کد جفت‌سازی منقضی شد و گوشی نیامد");
    PairingOutcome::Expired
}

/// راه‌اندازی دیمن جفت‌سازی به‌صورت پروسهٔ جدا (setsid) تا با بسته‌شدن
/// پروسهٔ stdio MCP نمیرد. قفل تک‌نمونه‌ای داخل خود دیمن است؛ راه‌اندازی
/// تکراری بی‌خطر است. لاگ در pairing-daemon.log کنار state می‌نشیند.
fn spawn_pairing_daemon(home: &std::path::Path) -> bool {
    spawn_daemon(home, "--pairing-daemon", "pairing-daemon.log")
}

/// دیمن اتصال دائمی: نشست را همیشه زنده نگه می‌دارد.
fn spawn_agent_daemon(home: &std::path::Path) -> bool {
    spawn_daemon(home, "--agent-daemon", "agent-daemon.log")
}

fn spawn_daemon(home: &std::path::Path, arg: &str, log_name: &str) -> bool {
    use std::os::unix::process::CommandExt;
    let Ok(exe) = std::env::current_exe() else {
        return false;
    };
    let log_path = home.join(log_name);
    let log = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&log_path);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&log_path, std::fs::Permissions::from_mode(0o600));
    }
    let mut cmd = std::process::Command::new(exe);
    cmd.arg(arg)
        .env("AI_MASSAGES_HOME", home)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null());
    if let Ok(log) = log {
        cmd.stderr(log);
    }
    // جلسهٔ جدا: مرگ پروسهٔ والد (MCP) دیمن را نمی‌کشد.
    unsafe {
        cmd.pre_exec(|| {
            extern "C" {
                fn setsid() -> i32;
            }
            setsid();
            Ok(())
        });
    }
    cmd.spawn().is_ok()
}

/// بدنهٔ دیمن جفت‌سازی: قفل تک‌نمونه، سپس شنیدن برای راز در انتظار
/// روی دیسک تا جفت‌سازی/انقضا/لغو؛ با کد تازه به آن سوییچ می‌کند.
async fn pairing_daemon() {
    let app = match App::load() {
        Ok(app) => app,
        Err(e) => {
            pairing_log(&format!("دیمن شروع نشد: {e}"));
            return;
        }
    };
    let home = app.home.clone();
    let lock_path = home.join("pairing-daemon.lock");
    let lock_file = match std::fs::OpenOptions::new()
        .create(true)
        .write(true)
        .open(&lock_path)
    {
        Ok(f) => f,
        Err(e) => {
            pairing_log(&format!("قفل دیمن ساخته نشد: {e}"));
            return;
        }
    };
    if lock_file.try_lock().is_err() {
        pairing_log("دیمن دیگری در حال اجراست؛ این نمونه خارج می‌شود");
        return;
    }
    let shared: Shared = Arc::new(Mutex::new(app));
    loop {
        let (secret, expires_at) = {
            let mut app = shared.lock().await;
            app.reload_state();
            match (app.state.pending_secret.clone(), app.state.pending_expires) {
                (Some(secret), Some(exp)) if exp > now_secs() => (secret, exp),
                (Some(_), _) => {
                    app.state.pending_secret = None;
                    app.state.pending_expires = None;
                    app.save();
                    pairing_log("راز منقضی‌شده پاک شد؛ دیمن خارج می‌شود");
                    return;
                }
                _ => {
                    pairing_log("راز در انتظاری نیست؛ دیمن خارج می‌شود");
                    return;
                }
            }
        };
        match pairing_listener(shared.clone(), secret, expires_at).await {
            PairingOutcome::Superseded => continue,
            outcome => {
                pairing_log(&format!("دیمن تمام شد: {outcome:?}"));
                return;
            }
        }
    }
}


/// درخواست RPC از پروسهٔ MCP به دیمن مالک نشست (IPC محلی Unix socket).
/// قبلاً هر ابزار MCP نشست تازه‌ای باز می‌کرد و گوشی به آن سوییچ می‌کرد؛
/// نشست دیمن زامبی می‌شد، pingهایش بی‌پاسخ می‌ماند و گوشی بعد از
/// بی‌کاری «در انتظار اتصال» نشان می‌داد (گزارش کیوان ۲۰۲۶-۱۲-۳۱).
/// حالا فقط دیمن نشست دارد و MCP از راه همین IPC حرف می‌زند.
struct DaemonRpc {
    id: String,
    method: String,
    params: Value,
    deadline: tokio::time::Instant,
    reply: tokio::sync::oneshot::Sender<Result<Value, (bool, String)>>,
}

struct PendingRpc {
    method: String,
    params: Value,
    deadline: tokio::time::Instant,
    sent: bool,
    outbox_id: Option<String>,
    reply: Option<tokio::sync::oneshot::Sender<Result<Value, (bool, String)>>>,
}

fn daemon_socket_path(home: &std::path::Path) -> PathBuf {
    home.join("agent-daemon.sock")
}

async fn daemon_ipc_server(
    home: PathBuf,
    tx: tokio::sync::mpsc::UnboundedSender<DaemonRpc>,
) {
    let path = daemon_socket_path(&home);
    // ساخت سوکت نباید یک‌باره و مرگبار باشد: قبلاً خطای bind یعنی
    // دیمن زنده با ضربان تازه ولی بدون IPC می‌ماند و ناظر hook هم
    // چون ضربان تازه بود هرگز تازه‌اش نمی‌کرد؛ ابزارها تا ابد
    // «دیمن در دسترس نیست» می‌گرفتند. حالا تا موفقیت تلاش می‌شود
    // (قفل تک‌نمونه‌ای دیمن یعنی سوکت کهنه مال نمونهٔ مرده است).
    let listener = loop {
        let _ = std::fs::remove_file(&path);
        match tokio::net::UnixListener::bind(&path) {
            Ok(l) => break l,
            Err(e) => {
                pairing_log(&format!("سوکت IPC دیمن ساخته نشد: {e}؛ تلاش دوباره تا ۲ ثانیه"));
                tokio::time::sleep(Duration::from_secs(2)).await;
            }
        }
    };
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
    }
    loop {
        let Ok((stream, _)) = listener.accept().await else { continue };
        let tx = tx.clone();
        tokio::spawn(async move {
            let (read_half, mut write_half) = stream.into_split();
            let mut lines = BufReader::new(read_half).lines();
            let Ok(Some(line)) = lines.next_line().await else { return };
            let req: Value = match serde_json::from_str(&line) {
                Ok(v) => v,
                Err(_) => return,
            };
            let method = req.get("method").and_then(|v| v.as_str()).unwrap_or("").to_string();
            let params = req.get("params").cloned().unwrap_or(json!({}));
            let (reply_tx, reply_rx) = tokio::sync::oneshot::channel();
            // پیوست بزرگ ایجنت (تا ۱۰۰ مگ) در مهلت ۵۰ ثانیه‌ای جا
            // نمی‌شود؛ مهلت بر اساس حجم پارامترها تا ۱۵ دقیقه باز است.
            let params_len = params.to_string().len();
            let budget_secs = if params_len > 1_000_000 { 900 } else { 50 };
            let rpc = DaemonRpc {
                id: random_id(),
                method,
                params,
                deadline: tokio::time::Instant::now() + Duration::from_secs(budget_secs),
                reply: reply_tx,
            };
            if tx.send(rpc).is_err() {
                return;
            }
            let answer = match tokio::time::timeout(Duration::from_secs(budget_secs + 10), reply_rx).await {
                Ok(Ok(Ok(result))) => json!({"ok": true, "result": result}),
                Ok(Ok(Err((queueable, error)))) => {
                    json!({"ok": false, "queueable": queueable, "error": error})
                }
                _ => json!({"ok": false, "queueable": false,
                    "error": "پاسخ دیمن اتصال Ai Massages در مهلت مقرر نرسید."}),
            };
            let mut out = answer.to_string();
            out.push('\n');
            let _ = write_half.write_all(out.as_bytes()).await;
            let _ = write_half.flush().await;
        });
    }
}

/// ضربان دیمن برای ناظر بیرونی (hook): pid و زمان و وضعیت نشست.
/// hook هر ۵ ثانیه این فایل و سوکت IPC را چک می‌کند؛ دیمن مرده را
/// راه می‌اندازد و دیمن هنگ‌کرده (ضربان کهنه) را می‌کشد و تازه می‌کند.
/// قبلاً هیچ ناظری نبود و مرگ دیمن یعنی «در انتظار اتصال» تا ابد.
fn write_heartbeat(home: &std::path::Path, session_active: bool, relays_live: usize, last_rx_ago_secs: u64) {
    let body = json!({
        "pid": std::process::id(),
        "ts": now_secs(),
        "session_active": session_active,
        "relays_live": relays_live,
        "last_rx_ago_secs": last_rx_ago_secs,
        "version": SERVER_VERSION,
    })
    .to_string();
    let tmp = home.join(format!("agent-daemon.heartbeat.tmp.{}", std::process::id()));
    if std::fs::write(&tmp, body).is_ok() {
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o600));
        }
        let _ = std::fs::rename(&tmp, home.join("agent-daemon.heartbeat"));
    }
}

/// وضعیت زندهٔ دیمن برای ضربان؛ نخ ضربان جدا از حلقهٔ نشست هر
/// ۵ ثانیه می‌نویسد. قبلاً ضربان فقط داخل نشست فعال نوشته می‌شد و
/// هنگام initiate ‏(تا ۲۵ ثانیه) یا backoff یا جفت‌نبودن کهنه
/// می‌شد؛ ناظر hook دیمن سالمِ در حال اتصال را «هنگ‌کرده» می‌دید،
/// می‌کشت و چرخهٔ ری‌استارت می‌ساخت (قطعی‌های تکراری لاگ).
#[derive(Default)]
struct DaemonStatus {
    session_active: std::sync::atomic::AtomicBool,
    relays_live: std::sync::atomic::AtomicUsize,
    last_rx_unix: std::sync::atomic::AtomicU64,
}

impl DaemonStatus {
    fn set(&self, active: bool, relays: usize) {
        use std::sync::atomic::Ordering::Relaxed;
        self.session_active.store(active, Relaxed);
        self.relays_live.store(relays, Relaxed);
    }
    fn touch_rx(&self) {
        self.last_rx_unix
            .store(now_secs(), std::sync::atomic::Ordering::Relaxed);
    }
}

/// دیمن اتصال دائمی ایجنت و مالک یگانهٔ نشست: ping هر ۱۵ ثانیه سکوت
/// و اگر ۴۵ ثانیه هیچ فریمی (pong/رویداد/پاسخ) نرسید نشست زامبی فرض
/// و از نو ساخته می‌شود. رویدادها همان لحظه ack و ذخیره می‌شوند؛ صف
/// آفلاین و RPCهای IPC در همان نشست می‌روند و بعد از reconnect،
/// درخواست‌های امن با همان شناسه دوباره فرستاده می‌شوند.
async fn agent_daemon() {
    let app = match App::load() {
        Ok(app) => app,
        Err(e) => { pairing_log(&format!("دیمن اتصال شروع نشد: {e}")); return; }
    };
    let home = app.home.clone();
    let lock_path = home.join("agent-daemon.lock");
    let lock_file = match std::fs::OpenOptions::new().create(true).write(true).open(&lock_path) {
        Ok(f) => f,
        Err(e) => { pairing_log(&format!("قفل دیمن اتصال ساخته نشد: {e}")); return; }
    };
    if lock_file.try_lock().is_err() {
        return; // نمونهٔ اصلی در حال اجراست؛ راه‌اندازی تکراری بی‌صداست
    }
    let shared: Shared = Arc::new(Mutex::new(app));
    let (rpc_tx, mut rpc_rx) = tokio::sync::mpsc::unbounded_channel::<DaemonRpc>();
    tokio::spawn(daemon_ipc_server(home.clone(), rpc_tx));
    pairing_log("دیمن اتصال شروع شد؛ مالک یگانهٔ نشست و IPC محلی فعال است");
    let status = Arc::new(DaemonStatus::default());
    status.touch_rx();
    {
        let status = status.clone();
        let home = home.clone();
        tokio::spawn(async move {
            use std::sync::atomic::Ordering::Relaxed;
            loop {
                let last_rx = status.last_rx_unix.load(Relaxed);
                write_heartbeat(
                    &home,
                    status.session_active.load(Relaxed),
                    status.relays_live.load(Relaxed),
                    now_secs().saturating_sub(last_rx),
                );
                tokio::time::sleep(Duration::from_secs(5)).await;
            }
        });
    }

    let mut backoff = 2u64;
    let mut queue: std::collections::VecDeque<DaemonRpc> = std::collections::VecDeque::new();
    let mut pending: std::collections::HashMap<String, PendingRpc> = std::collections::HashMap::new();

    'outer: loop {
        // درخواست‌های IPC رسیده را جمع کن و منقضی‌ها را جواب بده.
        while let Ok(r) = rpc_rx.try_recv() { queue.push_back(r); }
        let now = tokio::time::Instant::now();
        let mut i = 0;
        while i < queue.len() {
            if queue[i].deadline <= now {
                let r = queue.remove(i).unwrap();
                let _ = r.reply.send(Err((true,
                    "گوشی Ai Massages در مهلت مقرر دسترس‌پذیر نشد؛ اپ روی گوشی باز و آنلاین باشد.".into())));
            } else { i += 1; }
        }

        let (identity, phone_pub_hex, relays) = {
            let mut app = shared.lock().await;
            app.reload_state();
            (app.identity.clone(), app.state.phone_pub.clone(), app.state.relays.clone())
        };
        let Some(phone_pub_hex) = phone_pub_hex else {
            while let Some(r) = queue.pop_front() {
                let _ = r.reply.send(Err((false, NOT_PAIRED_FA.to_string())));
            }
            tokio::time::sleep(Duration::from_secs(2)).await;
            continue 'outer;
        };
        let Ok(phone_pub) = hex_decode(&phone_pub_hex) else {
            tokio::time::sleep(Duration::from_secs(5)).await;
            continue 'outer;
        };
        let topic = session_topic(&identity.public, &phone_pub);
        let hello = json!({"kind": "hello", "name": DISPLAY_NAME, "version": SERVER_VERSION}).to_string();
        let (mut session, _) = match Session::initiate(
            &relays, &topic, &identity, &phone_pub, hello.as_bytes(), Duration::from_secs(25),
        ).await {
            Ok(v) => v,
            Err(e) => {
                pairing_log(&format!("اتصال دائمی نشد: {e}؛ تلاش دوباره تا {backoff} ثانیه"));
                // درخواست منتظر را معطل نگه ندار؛ MCP می‌تواند صف آفلاین کند.
                while let Some(r) = queue.pop_front() {
                    let _ = r.reply.send(Err((true, format!(
                        "گوشی Ai Massages آفلاین یا دسترس‌ناپذیر است ({e})؛ اپ روی گوشی باز و آنلاین باشد."))));
                }
                let ids: Vec<String> = pending.keys().cloned().collect();
                for id in ids {
                    if let Some(p) = pending.remove(&id) {
                        if let Some(reply) = p.reply {
                            let _ = reply.send(Err((true, format!(
                                "گوشی Ai Massages آفلاین یا دسترس‌ناپذیر است ({e})؛ اپ روی گوشی باز و آنلاین باشد."))));
                        }
                    }
                }
                status.set(false, 0);
                // خواب backoff با جمع‌کردن درخواست‌های تازه قطع می‌شود
                // تا RPC وسط انتظار گم/معطلِ اضافه نشود.
                let jitter = rand::random::<u64>() % 3;
                let wake_at = tokio::time::Instant::now()
                    + Duration::from_secs(backoff + jitter);
                loop {
                    let remaining =
                        wake_at.saturating_duration_since(tokio::time::Instant::now());
                    if remaining.is_zero() { break; }
                    match tokio::time::timeout(remaining, rpc_rx.recv()).await {
                        Ok(Some(r)) => queue.push_back(r),
                        _ => break,
                    }
                }
                backoff = (backoff * 2).min(15);
                continue 'outer;
            }
        };
        pairing_log(&format!(
            "نشست دائمی با گوشی برقرار شد (رله زنده: {})",
            session.connected_relays()
        ));
        status.set(true, session.connected_relays());
        status.touch_rx();
        let session_started = tokio::time::Instant::now();
        let mut rx_frames: u64 = 0;
        let mut pings_sent: u64 = 0;
        let mut last_stats = tokio::time::Instant::now();
        let mut last_heartbeat = tokio::time::Instant::now();
        let mut last_rx = tokio::time::Instant::now();
        let mut last_ping = tokio::time::Instant::now();
        let mut last_outbox_check = tokio::time::Instant::now() - Duration::from_secs(10);

        'session: loop {
            while let Ok(r) = rpc_rx.try_recv() { queue.push_back(r); }

            // مهلت درخواست‌ها
            let now = tokio::time::Instant::now();
            let mut qi = 0;
            while qi < queue.len() {
                if queue[qi].deadline <= now {
                    let r = queue.remove(qi).unwrap();
                    let _ = r.reply.send(Err((true,
                        "پاسخ گوشی Ai Massages در مهلت مقرر نرسید.".into())));
                } else { qi += 1; }
            }
            let expired: Vec<String> = pending.iter()
                .filter(|(_, p)| p.deadline <= now && p.outbox_id.is_none())
                .map(|(id, _)| id.clone()).collect();
            for id in expired {
                if let Some(p) = pending.remove(&id) {
                    if let Some(reply) = p.reply {
                        let _ = reply.send(Err((!p.sent,
                            "پاسخ گوشی Ai Massages در مهلت مقرر نرسید.".into())));
                    }
                }
            }

            // سکوت طولانی = نشست زامبی (فریم گم‌شده/رله مرده/سوییچ گوشی)
            if last_rx.elapsed() >= Duration::from_secs(DAEMON_SILENCE_SECS) {
                pairing_log(&format!(
                    "نشست دائمی {} ثانیه بی‌پاسخ ماند؛ از نو ساخته می‌شود (عمر نشست {} ثانیه، فریم ورودی {rx_frames}، ping فرستاده {pings_sent}، رله زنده {})",
                    DAEMON_SILENCE_SECS,
                    session_started.elapsed().as_secs(),
                    session.connected_relays()
                ));
                break 'session;
            }
            if last_rx.elapsed() >= Duration::from_secs(DAEMON_PING_SECS)
                && last_ping.elapsed() >= Duration::from_secs(DAEMON_PING_SECS)
            {
                let mut ping = Frame::new("ping");
                ping.id = Some(random_id());
                if session.send_frame(&ping).await.is_err() { break 'session; }
                last_ping = tokio::time::Instant::now();
                pings_sent += 1;
            }
            // وضعیت ضربان (نخ جدا می‌نویسد) و آمار دوره‌ای لاگ.
            if last_heartbeat.elapsed() >= Duration::from_secs(5) {
                last_heartbeat = tokio::time::Instant::now();
                status.set(true, session.connected_relays());
            }
            if last_stats.elapsed() >= Duration::from_secs(60) {
                last_stats = tokio::time::Instant::now();
                pairing_log(&format!(
                    "نشست زنده: عمر {} ثانیه، فریم ورودی {rx_frames}، ping فرستاده {pings_sent}، آخرین فریم {} ثانیه پیش، رله زنده {}",
                    session_started.elapsed().as_secs(),
                    last_rx.elapsed().as_secs(),
                    session.connected_relays()
                ));
            }

            // صف آفلاین ماشین وارد pending شود
            if last_outbox_check.elapsed() >= Duration::from_secs(2) {
                last_outbox_check = tokio::time::Instant::now();
                let outbox = {
                    let mut app = shared.lock().await;
                    app.reload_state();
                    app.state.outbox.clone()
                };
                for item in outbox {
                    pending.entry(item.id.clone()).or_insert(PendingRpc {
                        method: item.method,
                        params: item.params,
                        deadline: tokio::time::Instant::now() + Duration::from_secs(3600),
                        sent: false,
                        outbox_id: Some(item.id),
                        reply: None,
                    });
                }
            }

            // ارسال درخواست‌های صف IPC
            while let Some(r) = queue.pop_front() {
                pending.insert(r.id.clone(), PendingRpc {
                    method: r.method,
                    params: r.params,
                    deadline: r.deadline,
                    sent: false,
                    outbox_id: None,
                    reply: Some(r.reply),
                });
            }
            let to_send: Vec<String> = pending.iter()
                .filter(|(_, p)| !p.sent)
                .map(|(id, _)| id.clone()).collect();
            for id in to_send {
                let Some((method, params)) = pending
                    .get(&id)
                    .map(|p| (p.method.clone(), p.params.clone()))
                else {
                    continue;
                };
                let mut frame = Frame::new("rpc");
                frame.id = Some(id.clone());
                frame.method = Some(method);
                frame.params = Some(params);
                if session.send_frame(&frame).await.is_err() {
                    pairing_log("ارسال روی نشست دائمی نشد؛ نشست از نو ساخته می‌شود");
                    break 'session;
                }
                if let Some(p) = pending.get_mut(&id) { p.sent = true; }
            }

            match session.recv_frame(Duration::from_millis(250)).await {
                Ok(frame) => {
                    last_rx = tokio::time::Instant::now();
                    status.touch_rx();
                    rx_frames += 1;
                    match frame.kind.as_str() {
                        "event" => {
                            let ev_type = frame.result.as_ref()
                                .and_then(|r| r.get("type")).and_then(|v| v.as_str())
                                .unwrap_or("event").to_string();
                            let mut app = shared.lock().await;
                            let _state_guard = app.state_lock();
                            app.reload_state();
                            let dup = frame.id.as_ref().map(|id| {
                                app.state.events.iter().any(|e| {
                                    e.get("id").and_then(|v| v.as_str()) == Some(id.as_str())
                                })
                            }).unwrap_or(false);
                            if !dup {
                                app.state.events.push(event_record(&frame));
                                let excess = app.state.events.len().saturating_sub(MAX_EVENTS);
                                if excess > 0 { app.state.events.drain(..excess); }
                                app.save();
                                pairing_log(&format!("رویداد گوشی رسید و ack شد: {ev_type}"));
                            }
                            // ack فقط بعد از ذخیره؛ کرش وسط کار رویداد را گم نمی‌کند
                            let mut ack = Frame::new("ack");
                            ack.id = frame.id.clone();
                            let _ = session.send_frame(&ack).await;
                        }
                        "ping" => {
                            let mut pong = Frame::new("pong");
                            pong.id = frame.id;
                            if session.send_frame(&pong).await.is_err() { break 'session; }
                        }
                        "pong" => {}
                        "rpc_result" | "rpc_error" | "error" => {
                            if let Some(id) = frame.id.clone() {
                                if let Some(p) = pending.remove(&id) {
                                    let is_error = frame.kind != "rpc_result";
                                    if let Some(outbox_id) = &p.outbox_id {
                                        let mut app = shared.lock().await;
                                        let _state_guard = app.state_lock();
                                        app.reload_state();
                                        app.state.outbox.retain(|i| &i.id != outbox_id);
                                        if is_error {
                                            app.state.events.push(json!({
                                                "id": outbox_id, "kind": "outbox_error",
                                                "method": p.method,
                                                "error": frame.error.clone().unwrap_or_default(),
                                                "received_at": now_secs(),
                                            }));
                                        }
                                        app.save();
                                    }
                                    if let Some(reply) = p.reply {
                                        if is_error {
                                            let _ = reply.send(Err((false, frame.error
                                                .unwrap_or_else(|| "گوشی Ai Massages خطای نامشخص برگرداند.".into()))));
                                        } else {
                                            let _ = reply.send(Ok(frame.result.unwrap_or(Value::Null)));
                                        }
                                    }
                                }
                            }
                        }
                        _ => {}
                    }
                }
                Err(e) => {
                    let msg = e.to_string();
                    if msg.contains("مهلت دریافت فریم") {
                        continue 'session;
                    }
                    pairing_log(&format!("نشست دائمی قطع شد: {msg}؛ از نو ساخته می‌شود"));
                    break 'session;
                }
            }
        }

        // بعد از قطع نشست: ارسال پیامک نامطمئن را تکرار نکن؛ بقیه با
        // همان شناسه در نشست بعدی دوباره می‌روند (گوشی تکراری را حذف می‌کند).
        let ids: Vec<String> = pending.keys().cloned().collect();
        for id in ids {
            let unsafe_sent = pending.get(&id)
                .map(|p| p.sent && (matches!(p.method.as_str(), "send" | "bulk_send")))
                .unwrap_or(false);
            if unsafe_sent {
                if let Some(p) = pending.remove(&id) {
                    // آیتم صف آفلاین هم باید از outbox برداشته شود؛
                    // قبلاً می‌ماند و در نشست بعدی دوباره فرستاده
                    // می‌شد یعنی انبوه/پیامک تکراری روی گوشی.
                    if let Some(outbox_id) = &p.outbox_id {
                        let mut app = shared.lock().await;
                        let _state_guard = app.state_lock();
                        app.reload_state();
                        app.state.outbox.retain(|i| &i.id != outbox_id);
                        app.state.events.push(json!({
                            "id": outbox_id, "kind": "outbox_uncertain",
                            "method": p.method,
                            "error": "اتصال هنگام ارسال قطع شد و نتیجه نامعلوم است؛ برای جلوگیری از ارسال تکراری خودکار تکرار نشد.",
                            "received_at": now_secs(),
                        }));
                        app.save();
                        pairing_log("ارسال صف آفلاین نامطمئن شد و برای جلوگیری از تکرار از صف برداشته شد");
                    }
                    if let Some(reply) = p.reply {
                        let _ = reply.send(Err((false,
                            "اتصال هنگام ارسال پیامک قطع شد و نتیجه نامعلوم است؛ برای جلوگیری از ارسال تکراری خودکار تکرار نشد.".into())));
                    }
                }
            } else if let Some(p) = pending.get_mut(&id) {
                p.sent = false;
            }
        }
        status.set(false, 0);
        // نشست کوتاه‌عمرِ پشت‌سرهم (گوشی/رله ناپایدار) با backoff
        // نمایی تا ۸ ثانیه؛ نشست پایدارِ قطع‌شده فقط ۱ ثانیه صبر
        // می‌کند تا اتصال خودکار سریع برگردد.
        if session_started.elapsed() < Duration::from_secs(30) {
            let jitter = rand::random::<u64>() % 2;
            tokio::time::sleep(Duration::from_secs(backoff + jitter)).await;
            backoff = (backoff * 2).min(8);
        } else {
            backoff = 2;
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    }
}


// ---------- RPC به گوشی ----------

enum RpcErr {
    /// گوشی جفت نشده؛ هیچ ارسالی نیست.
    NotPaired,
    /// گوشی آفلاین/دسترس‌ناپذیر و درخواست اصلی هنوز فرستاده نشده؛
    /// برای ارسال تأییدشده می‌شود در صف آفلاین ماشین گذاشت.
    Queueable(String),
    /// خطای قطعی (پاسخ خطای گوشی، یا قطع‌شدن بعد از ارسال درخواست).
    Failed(String),
}

impl RpcErr {
    fn message(&self) -> String {
        match self {
            RpcErr::NotPaired => NOT_PAIRED_FA.to_string(),
            RpcErr::Queueable(m) | RpcErr::Failed(m) => m.clone(),
        }
    }
}

fn event_record(frame: &Frame) -> Value {
    json!({
        "id": frame.id,
        "kind": "event",
        "method": frame.method,
        "result": frame.result,
        "params": frame.params,
        "received_at": now_secs(),
    })
}

/// RPC فقط از راه دیمن مالک یگانهٔ نشست (IPC محلی). مسیر مستقیم
/// قدیمی حذف شد: هر نشست تازه گوشی را از نشست دیمن می‌دزدید، نشست
/// دیمن زامبی می‌شد و گوشی «در انتظار اتصال» می‌رفت. اگر دیمن در
/// دسترس نباشد راهش می‌اندازیم و خطای قابل‌صف برمی‌گردانیم تا
/// ارسال تأییدشده در صف آفلاین بماند و ناظر hook دیمن را برگرداند.
async fn rpc(shared: &Shared, method: &str, params: Value) -> Result<Value, RpcErr> {
    let home = {
        let app = shared.lock().await;
        if app.state.phone_pub.is_none() {
            return Err(RpcErr::NotPaired);
        }
        app.home.clone()
    };
    let path = daemon_socket_path(&home);
    let mut stream = tokio::net::UnixStream::connect(&path).await.ok();
    if stream.is_none() {
        spawn_agent_daemon(&home);
    }
    for _ in 0..15 {
        if stream.is_some() { break; }
        match tokio::net::UnixStream::connect(&path).await {
            Ok(s) => { stream = Some(s); break; }
            Err(_) => tokio::time::sleep(Duration::from_millis(200)).await,
        }
    }
    let Some(stream) = stream else {
        pairing_log("IPC دیمن در دسترس نیست؛ دیمن راه‌اندازی شد و درخواست قابل‌صف برگشت");
        return Err(RpcErr::Queueable(
            "دیمن اتصال Ai Massages در دسترس نبود و دوباره راه‌اندازی شد؛ چند ثانیه دیگر دوباره تلاش کن.".into(),
        ));
    };
    let (read_half, mut write_half) = stream.into_split();
    let mut req = json!({"method": method, "params": params}).to_string();
    req.push('\n');
    if write_half.write_all(req.as_bytes()).await.is_err() {
        spawn_agent_daemon(&home);
        return Err(RpcErr::Queueable(
            "ارتباط با دیمن اتصال Ai Massages قطع شد و دیمن دوباره راه‌اندازی شد؛ چند ثانیه دیگر دوباره تلاش کن.".into(),
        ));
    }
    let _ = write_half.flush().await;
    let mut lines = BufReader::new(read_half).lines();
    let budget_secs = if req.len() > 1_000_000 { 920 } else { 60 };
    let line = match tokio::time::timeout(Duration::from_secs(budget_secs), lines.next_line()).await {
        Ok(Ok(Some(line))) => line,
        _ => return Err(RpcErr::Failed(
            "پاسخ دیمن اتصال Ai Massages در مهلت مقرر نرسید؛ درخواست خودکار تکرار نشد.".into())),
    };
    let answer: Value = serde_json::from_str(&line)
        .map_err(|_| RpcErr::Failed("پاسخ دیمن اتصال Ai Massages خوانا نیست.".into()))?;
    if answer.get("ok").and_then(|v| v.as_bool()) == Some(true) {
        Ok(answer.get("result").cloned().unwrap_or(Value::Null))
    } else {
        let error = answer.get("error").and_then(|v| v.as_str())
            .unwrap_or("خطای نامشخص دیمن اتصال").to_string();
        if answer.get("queueable").and_then(|v| v.as_bool()) == Some(true) {
            Err(RpcErr::Queueable(error))
        } else {
            Err(RpcErr::Failed(error))
        }
    }
}

/// کلید حذف تکراری صف آفلاین: روش + پارامترها بدون شناسهٔ
/// idempotency تولیدی، تا تلاش دوبارهٔ ایجنت هنگام آفلاین‌بودن
/// گوشی همان انبوه را دوبار صف نکند.
fn outbox_dedupe_key(method: &str, params: &Value) -> String {
    let mut clean = params.clone();
    if let Some(obj) = clean.as_object_mut() {
        obj.remove("client_id");
    }
    format!("{method}:{}", clean)
}

/// گذاشتن ارسال تأییدشده در صف آفلاین ماشین وقتی گوشی آفلاین است.
async fn queue_offline(shared: &Shared, method: &str, params: Value, why: &str) -> String {
    let mut app = shared.lock().await;
    let _state_guard = app.state_lock();
    app.reload_state();
    let key = outbox_dedupe_key(method, &params);
    if app
        .state
        .outbox
        .iter()
        .any(|i| outbox_dedupe_key(&i.method, &i.params) == key)
    {
        let total = app.state.outbox.len();
        return format!(
            "{why}\nهمین ارسال از قبل در صف آفلاین ماشین هست و دوباره صف نشد (مجموع صف: {total})؛ در اولین اتصال بعدی گوشی تحویل داده می‌شود."
        );
    }
    app.state.outbox.push(OutboxItem {
        id: random_id(),
        method: method.to_string(),
        params,
        queued_at: now_secs(),
    });
    let total = app.state.outbox.len();
    app.save();
    format!(
        "{why}\nارسال تأییدشده در صف آفلاین ماشین ماند (مجموع صف: {total}) و در اولین اتصال بعدی گوشی Ai Massages، پیش از درخواست‌های تازه تحویل داده می‌شود. هنوز هیچ پیامکی از گوشی ارسال نشده است."
    )
}

/// شمارهٔ گیرندهٔ معقول: رقم‌ها با + اختیاری و فاصله/خط تیره،
/// ۴ تا ۱۵ رقم (سرشماره تا شمارهٔ بین‌المللی).
fn valid_recipient(raw: &str) -> bool {
    let digits: String = raw.chars().filter(|c| c.is_ascii_digit()).collect();
    let allowed = raw
        .chars()
        .all(|c| c.is_ascii_digit() || matches!(c, '+' | ' ' | '-' | '(' | ')'));
    allowed && (4..=15).contains(&digits.len())
}

/// رویداد ذخیره‌شدهٔ گفتگوی مستقیم ایجنت است؟
fn is_agent_chat_event(event: &Value) -> bool {
    event
        .get("result")
        .and_then(|r| r.get("type"))
        .and_then(|v| v.as_str())
        == Some("agent_chat")
}

// ---------- ابزارها ----------

fn tool_ok(text: String) -> Value {
    json!({"content": [{"type": "text", "text": text}], "isError": false})
}

fn tool_err(text: String) -> Value {
    json!({"content": [{"type": "text", "text": text}], "isError": true})
}

fn result_text(result: &Value) -> String {
    match result {
        Value::String(s) => s.clone(),
        Value::Null => "انجام شد.".to_string(),
        other => serde_json::to_string_pretty(other).unwrap_or_else(|_| other.to_string()),
    }
}

fn req_str<'a>(args: &'a Value, key: &str) -> Result<&'a str, String> {
    args.get(key)
        .and_then(|v| v.as_str())
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| format!("پارامتر «{key}» لازم است و نباید خالی باشد."))
}

fn recipients(args: &Value) -> Result<Vec<String>, String> {
    let arr = args
        .get("recipients")
        .and_then(|v| v.as_array())
        .ok_or("پارامتر «recipients» باید آرایه‌ای از شماره‌ها باشد.")?;
    let list: Vec<String> = arr
        .iter()
        .filter_map(|v| v.as_str().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty())
        .collect();
    if list.is_empty() {
        return Err("فهرست گیرنده‌ها خالی است؛ چیزی ارسال نشد.".into());
    }
    Ok(list)
}

async fn pairing_offer(shared: &Shared) -> Value {
    let secret = hex_encode(&rand::random::<[u8; 16]>());
    let expires_at = now_secs() + PAIRING_TTL_SECS;
    let (code, already_paired) = {
        let mut app = shared.lock().await;
        if let Some(task) = app.pairing_task.take() {
            task.abort();
        }
        app.state.pending_secret = Some(secret.clone());
        app.state.pending_expires = Some(expires_at);
        app.save();
        let offer = PairingOffer {
            v: 1,
            agent_pub: app.identity.public_hex(),
            relays: app.state.relays.clone(),
            secret: secret.clone(),
            expires_at,
        };
        (offer.encode(), app.state.phone_pub.is_some())
    };
    // شنونده در دیمن جداست تا با بسته‌شدن پروسهٔ MCP نمیرد؛ اگر
    // راه‌اندازی دیمن نشد، شنوندهٔ داخل همین پروسه پشتیبان است.
    let home = shared.lock().await.home.clone();
    let daemon = spawn_pairing_daemon(&home);
    if !daemon {
        let shared2 = shared.clone();
        let task = tokio::spawn(async move {
            let _ = pairing_listener(shared2, secret, expires_at).await;
        });
        let mut app = shared.lock().await;
        app.pairing_task = Some(task);
    }
    let mut text = format!(
        "کد جفت‌سازی Ai Massages (۱۰ دقیقه معتبر، یک‌بارمصرف)؛ در اپ گوشی واردش کن یا QR همین کد را اسکن کن:\n{code}\nدیمن جفت‌سازی ماشین در پس‌زمینه منتظر گوشی است و با بسته‌شدن نشست MCP نمی‌میرد؛ بعد از واردکردن کد در اپ، با sms_pairing_status وضعیت را بررسی کن."
    );
    if already_paired {
        text.push_str("\nتوجه: یک گوشی از قبل جفت است؛ جفت‌سازی تازه جای آن را می‌گیرد.");
    }
    tool_ok(text)
}

async fn pairing_status(shared: &Shared) -> Value {
    let app = shared.lock().await;
    let now = now_secs();
    let pending = match (&app.state.pending_secret, app.state.pending_expires) {
        (Some(_), Some(exp)) if exp > now => Some(exp - now),
        _ => None,
    };
    let paired = app.state.phone_pub.is_some();
    let mut text = if paired {
        format!(
            "گوشی با Ai Massages جفت است (کلید گوشی: {}). صف آفلاین ماشین: {} آیتم؛ رویدادهای ذخیره‌شده: {}.",
            app.state.phone_pub.as_deref().unwrap_or(""),
            app.state.outbox.len(),
            app.state.events.len()
        )
    } else {
        "هنوز گوشی‌ای با Ai Massages جفت نشده است.".to_string()
    };
    if let Some(remaining) = pending {
        text.push_str(&format!(" کد جفت‌سازی در انتظار است و {remaining} ثانیه دیگر منقضی می‌شود."));
    }
    text.push_str(&format!(
        "\n{}",
        json!({
            "paired": paired,
            "phone_pub": app.state.phone_pub,
            "pending_pairing_seconds_left": pending,
            "local_outbox": app.state.outbox.len(),
            "stored_events": app.state.events.len(),
        })
    ));
    tool_ok(text)
}

async fn unpair(shared: &Shared) -> Value {
    let mut app = shared.lock().await;
    let _state_guard = app.state_lock();
    app.reload_state();
    if let Some(task) = app.pairing_task.take() {
        task.abort();
    }
    let was_paired = app.state.phone_pub.take().is_some();
    app.state.pending_secret = None;
    app.state.pending_expires = None;
    let dropped = app.state.outbox.len();
    app.state.outbox.clear();
    app.save();
    if was_paired {
        tool_ok(format!(
            "جفت‌سازی Ai Massages برداشته شد؛ گوشی دیگر از این ماشین پیامک نمی‌فرستد. {dropped} آیتم صف آفلاین ماشین هم حذف شد. برای اتصال دوباره sms_pairing_offer بگیر."
        ))
    } else {
        tool_ok("گوشی‌ای جفت نبود؛ کد جفت‌سازی در انتظار و صف آفلاین ماشین پاک شد.".into())
    }
}

fn bulk_interval(args: &Value, dry_run: bool) -> Result<i64, String> {
    // اینتروال واقعی تنظیم اپ است (۳ تا ۳۰، پیش‌فرض ۸)؛ خشک برای
    // تست سریع ۱ ثانیه را هم می‌پذیرد. بیرون از بازه خطاست، نه
    // clamp بی‌صدا، تا گزارش با واقعیت یکی باشد.
    let min = if dry_run { 1 } else { 3 };
    match args.get("interval_secs").and_then(|v| v.as_i64()) {
        Some(v) if (min..=30).contains(&v) => Ok(v),
        Some(v) => Err(format!(
            "interval_secs باید بین {min} تا ۳۰ ثانیه باشد (داده شد: {v})؛ چیزی ارسال نشد."
        )),
        None => Ok(8),
    }
}

fn bulk_preview(args: &Value) -> Value {
    let list = match recipients(args) {
        Ok(l) => l,
        Err(e) => return tool_err(e),
    };
    if let Err(e) = req_str(args, "text") {
        return tool_err(e);
    }
    let dry_run = args.get("dry_run").and_then(|v| v.as_bool()) == Some(true);
    let interval = match bulk_interval(args, dry_run) {
        Ok(v) => v,
        Err(e) => return tool_err(e),
    };
    let policy = sms_core::QueuePolicy {
        min_interval_secs: interval,
        ..sms_core::QueuePolicy::default()
    };
    let n = list.len();
    let unique: std::collections::HashSet<&String> = list.iter().collect();
    let invalid: Vec<&String> = list.iter().filter(|r| !valid_recipient(r)).collect();
    let eta_secs = sms_core::estimate_last_release_secs(n, policy);
    let eta_min = (eta_secs + 59) / 60;
    tool_ok(format!(
        "پیش‌نمایش ارسال انبوه Ai Massages{}: {n} گیرنده ({} شمارهٔ یکتا، {} تکراری، {} نامعتبر)، فاصلهٔ {} ثانیه بین ارسال‌های هر سیم، سقف {} در ساعت و {} در روز هر سیم؛ آخرین پیام دست‌کم حدود {eta_min} دقیقه پس از شروع از صف آزاد می‌شود. چیزی ارسال نشده است؛ برای شروع واقعی تأیید صریح کاربر و sms_bulk_send با confirmed=true لازم است و برای تست بدون پیامک sms_bulk_send با dry_run=true.\n{}",
        if dry_run { " (خشک)" } else { "" },
        unique.len(),
        n - unique.len(),
        invalid.len(),
        interval,
        policy.max_per_hour,
        policy.max_per_day,
        json!({
            "dry_run": dry_run,
            "recipients": n, "unique_recipients": unique.len(),
            "duplicate_recipients": n - unique.len(),
            "invalid_recipients": invalid,
            "min_interval_secs": interval,
            "max_per_hour_per_sim": policy.max_per_hour,
            "max_per_day_per_sim": policy.max_per_day,
            "eta_last_message_secs": eta_secs,
            "real_sms_sent": 0,
        })
    ))
}

/// ساخت دستهٔ خشک محلی؛ هیچ RPCای به گوشی نمی‌رود.
async fn bulk_dry_run_start(shared: &Shared, args: &Value) -> Value {
    let list = match recipients(args) {
        Ok(l) => l,
        Err(e) => return tool_err(e),
    };
    if list.len() > 1000 {
        return tool_err("سقف دستهٔ خشک ۱۰۰۰ گیرنده است؛ چیزی ساخته نشد.".into());
    }
    let text = match req_str(args, "text") {
        Ok(t) => t.to_string(),
        Err(e) => return tool_err(e),
    };
    let invalid: Vec<&String> = list.iter().filter(|r| !valid_recipient(r)).collect();
    if !invalid.is_empty() {
        return tool_err(format!(
            "{} شمارهٔ نامعتبر در فهرست هست ({}…)؛ دستهٔ خشک ساخته نشد و هیچ پیامکی ارسال نشد.",
            invalid.len(),
            invalid[0]
        ));
    }
    let interval = match bulk_interval(args, true) {
        Ok(v) => v,
        Err(e) => return tool_err(e),
    };
    let batch = DryBatchState {
        id: format!("dry-{}", random_id()),
        recipients: list,
        text,
        sim: args.get("sim").and_then(|v| v.as_i64()),
        interval_secs: interval,
        started_at: now_secs() as i64,
        paused_total_secs: 0,
        paused_since: None,
        cancelled_at: None,
    };
    let report = batch.report(now_secs() as i64);
    let mut app = shared.lock().await;
    let _state_guard = app.state_lock();
    app.reload_state();
    app.state.dry_batches.push(batch);
    let excess = app.state.dry_batches.len().saturating_sub(20);
    if excess > 0 {
        app.state.dry_batches.drain(..excess);
    }
    app.save();
    tool_ok(format!(
        "دستهٔ ارسال انبوه خشک روی ماشین شروع شد؛ هیچ پیامک واقعی ارسال نمی‌شود و گوشی درگیر نیست. با sms_queue_control (target=dry_run) توقف/ادامه/لغو و با sms_queue_status گزارش بگیر.\n{}",
        serde_json::to_string_pretty(&report).unwrap_or_default()
    ))
}

/// کنترل صف: خشک محلی یا صف واقعی گوشی (پروتکل queue_pause/
/// queue_resume/queue_cancel؛ اپ قدیمی خطای روش ناشناخته می‌دهد و
/// همان گزارش می‌شود، چیزی حدس زده نمی‌شود).
async fn queue_control(shared: &Shared, args: &Value) -> Value {
    let action = args.get("action").and_then(|v| v.as_str()).unwrap_or("");
    if !matches!(action, "pause" | "resume" | "cancel" | "status") {
        return tool_err("action باید pause یا resume یا cancel یا status باشد.".into());
    }
    let target = args.get("target").and_then(|v| v.as_str()).unwrap_or("dry_run");
    if target == "phone" {
        if action == "status" {
            return match rpc(shared, "queue_status", json!({})).await {
                Ok(result) => tool_ok(result_text(&result)),
                Err(e) => tool_err(e.message()),
            };
        }
        let method = format!("queue_{action}");
        return match rpc(shared, &method, json!({})).await {
            Ok(result) => tool_ok(format!(
                "فرمان {action} به صف گوشی رسید.\n{}",
                result_text(&result)
            )),
            Err(e) => tool_err(format!(
                "فرمان {action} به صف گوشی نرسید: {}",
                e.message()
            )),
        };
    }
    if target != "dry_run" {
        return tool_err("target باید dry_run یا phone باشد.".into());
    }
    let batch_id = args.get("batch_id").and_then(|v| v.as_str()).map(|s| s.to_string());
    let now = now_secs() as i64;
    let mut app = shared.lock().await;
    let _state_guard = app.state_lock();
    app.reload_state();
    let idx = match &batch_id {
        Some(id) => app.state.dry_batches.iter().position(|b| &b.id == id),
        None => app.state.dry_batches.len().checked_sub(1),
    };
    let Some(idx) = idx else {
        return tool_err("دستهٔ خشک فعالی نیست؛ اول sms_bulk_send با dry_run=true بساز.".into());
    };
    let mut batch = app.state.dry_batches[idx].batch();
    let changed = match action {
        "pause" => batch.pause(now),
        "resume" => batch.resume(now),
        "cancel" => batch.cancel(now),
        _ => false,
    };
    if changed {
        app.state.dry_batches[idx].apply(&batch);
        app.save();
    }
    let report = app.state.dry_batches[idx].report(now);
    tool_ok(format!(
        "گزارش دستهٔ خشک ({}؛ هیچ پیامک واقعی ارسال نشده است):\n{}",
        if changed { "اعمال شد" } else { "بدون تغییر" },
        serde_json::to_string_pretty(&report).unwrap_or_default()
    ))
}

/// پاک‌کردن چت ایجنت: محلی (رویدادهای agent_chat + پیوست‌ها) و/یا
/// گوشی (RPC ‏agent_chat_clear). گوشی آفلاین/اپ قدیمی باشد در صف
/// نمی‌نشیند، چون پاک‌کردن دیررس پیام‌های تازه‌تر از درخواست را
/// هم می‌خورد؛ همان لحظه گزارش می‌شود.
async fn agent_chat_clear(shared: &Shared, args: &Value) -> Value {
    if args.get("confirmed").and_then(|v| v.as_bool()) != Some(true) {
        return tool_err(
            "پاک‌کردن چت ایجنت فقط با confirmed=true انجام می‌شود؛ چیزی پاک نشد.".into(),
        );
    }
    let scope = args.get("scope").and_then(|v| v.as_str()).unwrap_or("both");
    if !matches!(scope, "both" | "local" | "phone") {
        return tool_err("scope باید both یا local یا phone باشد.".into());
    }
    let include_events = args.get("include_events").and_then(|v| v.as_bool()) == Some(true);
    let mut notes: Vec<String> = Vec::new();
    let mut phone_ok: Option<bool> = None;
    if scope != "local" {
        match rpc(shared, "agent_chat_clear", json!({})).await {
            Ok(result) => {
                phone_ok = Some(true);
                notes.push(format!("گوشی: {}", result_text(&result)));
            }
            Err(e) => {
                phone_ok = Some(false);
                notes.push(format!(
                    "گوشی پاک نشد ({}). در صف هم ننشست تا پیام تازه‌تر پاک نشود؛ وقتی گوشی آنلاین و اپ به‌روز بود دوباره بزن.",
                    e.message()
                ));
            }
        }
    }
    let mut removed_events = 0usize;
    let mut removed_files = 0usize;
    if scope != "phone" {
        let mut app = shared.lock().await;
        let _state_guard = app.state_lock();
        app.reload_state();
        let before = app.state.events.len();
        if include_events {
            app.state.events.clear();
        } else {
            app.state.events.retain(|e| !is_agent_chat_event(e));
        }
        removed_events = before - app.state.events.len();
        app.save();
        let dir = app.home.join("agent-chat-attachments");
        if let Ok(entries) = std::fs::read_dir(&dir) {
            for entry in entries.flatten() {
                if entry.path().is_file() && std::fs::remove_file(entry.path()).is_ok() {
                    removed_files += 1;
                }
            }
        }
        notes.push(format!(
            "ماشین: {removed_events} رویداد چت ایجنت و {removed_files} فایل پیوست پاک شد؛ hook دیگر برای پیام‌های قدیمی بیدار نمی‌شود."
        ));
    }
    let text = format!(
        "پاک‌کردن چت ایجنت:\n{}\n{}",
        notes.join("\n"),
        json!({
            "scope": scope,
            "removed_local_events": removed_events,
            "removed_attachment_files": removed_files,
            "phone_cleared": phone_ok,
        })
    );
    if scope == "phone" && phone_ok == Some(false) {
        tool_err(text)
    } else {
        tool_ok(text)
    }
}


async fn call_tool(shared: &Shared, name: &str, args: &Value) -> Value {
    // دیمن جفت‌سازی ممکن است وضعیت را عوض کرده باشد.
    {
        let mut app = shared.lock().await;
        app.reload_state();
    }
    match name {
        "sms_pairing_offer" => pairing_offer(shared).await,
        "sms_pairing_status" => pairing_status(shared).await,
        "sms_unpair" => unpair(shared).await,
        "sms_bulk_preview" => bulk_preview(args),
        "sms_queue_control" => queue_control(shared, args).await,
        "sms_agent_chat_clear" => agent_chat_clear(shared, args).await,
        "sms_agent_chat_list" => {
            // نشست تازه رویدادهای گفتگوی کاربر را جمع و ack می‌کند
            let _ = rpc(shared, "agent_chat_ping", json!({})).await;
            let limit = args.get("limit").and_then(|v| v.as_u64()).unwrap_or(50).clamp(1, 300) as usize;
            let app = shared.lock().await;
            let mut msgs: Vec<Value> = Vec::new();
            for e in &app.state.events {
                let r = e.get("result").cloned().unwrap_or(Value::Null);
                if r.get("type").and_then(|v| v.as_str()) != Some("agent_chat") { continue; }
                let mut m = json!({
                    "id": r.get("id"), "from": "user",
                    "text": r.get("text"), "ts": r.get("ts"),
                    "received_at": e.get("received_at"),
                });
                if let Some(att) = r.get("attachment") {
                    let name = att.get("name").and_then(|v| v.as_str()).unwrap_or("file")
                        .replace(|c: char| !c.is_ascii_alphanumeric() && c != '.' && c != '_' && c != '-', "_");
                    let mime = att.get("mime").and_then(|v| v.as_str()).unwrap_or("application/octet-stream");
                    let b64 = att.get("data_base64").and_then(|v| v.as_str()).unwrap_or("");
                    use base64::{engine::general_purpose::STANDARD as B64, Engine};
                    match B64.decode(b64) {
                        Ok(bytes) if bytes.len() <= 100_000_000 => {
                            let dir = app.home.join("agent-chat-attachments");
                            let _ = std::fs::create_dir_all(&dir);
                            let path = dir.join(format!("{}_{}", r.get("ts").and_then(|v| v.as_i64()).unwrap_or(0), name));
                            let saved = std::fs::write(&path, &bytes).is_ok();
                            m["attachment"] = json!({"name": name, "mime": mime,
                                "size": bytes.len(),
                                "path": if saved { path.display().to_string() } else { String::new() }});
                        }
                        _ => { m["attachment"] = json!({"name": name, "mime": mime, "error": "پیوست نامعتبر یا بزرگ‌تر از ۱۰۰ مگابایت"}); }
                    }
                }
                msgs.push(m);
            }
            let total = msgs.len();
            let recent: Vec<Value> = msgs.into_iter().skip(total.saturating_sub(limit)).collect();
            tool_ok(format!(
                "گفتگوی مستقیم کاربر با ایجنت ({} پیام اخیر از {total}؛ پیوست‌ها در agent-chat-attachments ذخیره شدند):\n{}",
                recent.len(), serde_json::to_string_pretty(&recent).unwrap_or_default()))
        }
        "sms_agent_chat_send" | "sms_agent_voice_reply" => {
            let text = args.get("text").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
            let att_path = args.get("attachment_path").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
            if text.is_empty() && att_path.is_empty() {
                return tool_err("text یا attachment_path لازم است؛ چیزی ارسال نشد.".into());
            }
            // id ثابت اختیاری برای ارسال idempotent: تکرار با همان id
            // در اپ گوشی دوباره ثبت نمی‌شود (پاسخ خودکار تکراری نمی‌شود).
            let msg_id = args.get("id").and_then(|v| v.as_str())
                .map(|v| v.trim().to_string())
                .filter(|v| !v.is_empty() && v.len() <= 128)
                .unwrap_or_else(|| format!("agent-{}", random_id()));
            let mut params = json!({"id": msg_id, "text": text});
            if !att_path.is_empty() {
                let path = std::path::Path::new(&att_path);
                let bytes = match std::fs::read(path) {
                    Ok(b) => b,
                    Err(e) => return tool_err(format!("پیوست خوانده نشد: {e}")),
                };
                if bytes.len() > 100_000_000 {
                    return tool_err("پیوست بزرگ‌تر از سقف عملی ۱۰۰ مگابایت است؛ چیزی ارسال نشد.".into());
                }
                use base64::{engine::general_purpose::STANDARD as B64, Engine};
                let name = path.file_name().map(|n| n.to_string_lossy().to_string())
                    .unwrap_or_else(|| "file".into());
                let mime = args.get("mime").and_then(|v| v.as_str()).map(|s| s.to_string())
                    .unwrap_or_else(|| match path.extension().and_then(|e| e.to_str()).unwrap_or("").to_lowercase().as_str() {
                        "jpg" | "jpeg" => "image/jpeg".into(),
                        "png" => "image/png".into(),
                        "mp4" => "video/mp4".into(),
                        "m4a" => "audio/mp4".into(),
                        "mp3" => "audio/mpeg".into(),
                        "ogg" => "audio/ogg".into(),
                        "pdf" => "application/pdf".into(),
                        _ => "application/octet-stream".into(),
                    });
                params["attachment"] = json!({"name": name, "mime": mime,
                    "data_base64": B64.encode(&bytes)});
            }
            match rpc(shared, "agent_chat", params.clone()).await {
                Ok(result) => tool_ok(format!("پیام ایجنت در اپ گوشی تحویل شد.\n{}", result_text(&result))),
                Err(RpcErr::Queueable(why)) => tool_ok(queue_offline(shared, "agent_chat", params, &why).await),
                Err(e) => tool_err(e.message()),
            }
        }
        "sms_add_relay" => {
            let url = match req_str(args, "url") {
                Ok(u) => u.trim().trim_end_matches('/').to_string(),
                Err(e) => return tool_err(e),
            };
            let mut relay = if let Some(rest) = url.strip_prefix("https://") {
                format!("wss://{rest}")
            } else if let Some(rest) = url.strip_prefix("http://") {
                format!("ws://{rest}")
            } else {
                url
            };
            if !relay.starts_with("wss://") {
                return tool_err("آدرس رله باید با https:// یا wss:// شروع شود؛ چیزی اضافه نشد.".into());
            }
            if !relay.ends_with("/relay") && relay.matches('/').count() == 2 {
                relay.push_str("/relay");
            }
            let mut app = shared.lock().await;
            let _state_guard = app.state_lock();
            app.reload_state();
            app.state.relays.retain(|r| r != &relay);
            app.state.relays.insert(0, relay.clone());
            app.save();
            tool_ok(format!(
                "رله سفارشی اضافه شد و در صدر فهرست نشست: {relay}\nبرای گوشی جفت‌شده، همین آدرس را در اپ (تنظیمات ایجنت ← رله سفارشی) هم وارد کن یا یک بار دوباره جفت‌سازی کن تا گوشی هم این نود را بگیرد."
            ))
        }
        "sms_recent_events" => {
            let limit = args
                .get("limit")
                .and_then(|v| v.as_u64())
                .unwrap_or(50)
                .clamp(1, MAX_EVENTS as u64) as usize;
            let app = shared.lock().await;
            let total = app.state.events.len();
            let recent: Vec<Value> = app
                .state
                .events
                .iter()
                .skip(total.saturating_sub(limit))
                .cloned()
                .collect();
            tool_ok(format!(
                "رویدادهای اخیر Ai Massages ({} از {total} رویداد ذخیره‌شده؛ قدیمی به تازه):\n{}",
                recent.len(),
                serde_json::to_string_pretty(&recent).unwrap_or_default()
            ))
        }
        "sms_send" | "sms_bulk_send" => {
            // اعتبارسنجی محلی پیش از هر تماس با گوشی.
            let (method, mut params) = if name == "sms_send" {
                if args.get("confirmed").and_then(|v| v.as_bool()) != Some(true) {
                    return tool_err("ارسال پیامک فقط با تأیید صریح کاربر (confirmed=true) انجام می‌شود؛ هیچ پیامکی ارسال نشد.".into());
                }
                if let Err(e) = req_str(args, "to").and_then(|_| req_str(args, "text")) {
                    return tool_err(e);
                }
                ("send", args.clone())
            } else {
                // خشک: کاملاً محلی، بدون RPC و بدون پیامک واقعی؛
                // تأیید کاربر لازم نیست چون چیزی ارسال نمی‌شود.
                if args.get("dry_run").and_then(|v| v.as_bool()) == Some(true) {
                    return bulk_dry_run_start(shared, args).await;
                }
                if args.get("confirmed").and_then(|v| v.as_bool()) != Some(true) {
                    return tool_err(
                        "ارسال انبوه فقط با پیش‌نمایش و تأیید صریح کاربر (confirmed=true) شروع می‌شود؛ هیچ پیامکی ارسال نشد. برای تست بدون پیامک dry_run=true بزن."
                            .into(),
                    );
                }
                let list = match recipients(args) {
                    Ok(l) => l,
                    Err(e) => return tool_err(e),
                };
                if let Err(e) = req_str(args, "text") {
                    return tool_err(e);
                }
                let invalid = list.iter().filter(|r| !valid_recipient(r)).count();
                if invalid > 0 {
                    return tool_err(format!(
                        "{invalid} شمارهٔ نامعتبر در فهرست انبوه هست؛ هیچ پیامکی ارسال نشد. اول sms_bulk_preview بگیر."
                    ));
                }
                if let Err(e) = bulk_interval(args, false) {
                    return tool_err(e);
                }
                ("bulk_send", args.clone())
            };
            if let Some(obj) = params.as_object_mut() {
                obj.remove("confirmed");
                obj.remove("dry_run");
                // شناسهٔ idempotency برای گوشی: تکرار همین درخواست
                // (مثلاً بعد از قطع اتصال) نباید انبوه دوم بسازد.
                let client_id = obj
                    .get("id")
                    .and_then(|v| v.as_str())
                    .map(|v| v.to_string())
                    .unwrap_or_else(|| format!("{}-{}", method, random_id()));
                obj.insert("client_id".into(), json!(client_id));
            }
            match rpc(shared, method, params.clone()).await {
                Ok(result) => tool_ok(result_text(&result)),
                Err(RpcErr::Queueable(why)) => {
                    tool_ok(queue_offline(shared, method, params, &why).await)
                }
                Err(e) => tool_err(e.message()),
            }
        }
        "sms_queue_status" => {
            let (local, dry_report) = {
                let mut app = shared.lock().await;
                app.reload_state();
                let dry = app
                    .state
                    .dry_batches
                    .last()
                    .map(|b| b.report(now_secs() as i64));
                (app.state.outbox.len(), dry)
            };
            let dry_text = match &dry_report {
                Some(r) => format!(
                    "\nآخرین دستهٔ خشک: {}",
                    serde_json::to_string_pretty(r).unwrap_or_default()
                ),
                None => String::new(),
            };
            match rpc(shared, "queue_status", args.clone()).await {
                Ok(result) => tool_ok(format!(
                    "صف آفلاین ماشین: {local} آیتم.\n{}{dry_text}",
                    result_text(&result)
                )),
                Err(RpcErr::Queueable(why)) => tool_ok(format!(
                    "{why}\nصف آفلاین ماشین: {local} آیتم در انتظار تحویل به گوشی Ai Massages است؛ وضعیت صف روی گوشی تا اتصال بعدی معلوم نیست.{dry_text}"
                )),
                Err(e) => tool_err(format!("{}{dry_text}", e.message())),
            }
        }
        // بقیهٔ ابزارهای گوشی: نام روش بدون پیشوند sms_ به گوشی می‌رود.
        "sms_device_status" | "sms_list_threads" | "sms_read_thread" | "sms_search"
        | "sms_list_contacts" | "sms_search_contacts"
        | "sms_get_limits" | "sms_set_limits" => {
            if name == "sms_read_thread" {
                if let Err(e) = req_str(args, "thread_id") {
                    return tool_err(e);
                }
            }
            if name == "sms_search" || name == "sms_search_contacts" {
                if let Err(e) = req_str(args, "query") {
                    return tool_err(e);
                }
            }
            let method = name.strip_prefix("sms_").unwrap_or(name);
            match rpc(shared, method, args.clone()).await {
                Ok(result) => tool_ok(result_text(&result)),
                Err(e) => tool_err(e.message()),
            }
        }
        _ => tool_err(format!("ابزار ناشناختهٔ Ai Massages: {name}")),
    }
}

fn tools_list() -> Value {
    json!({"tools": [
        {"name":"sms_pairing_offer","description":"ساخت کد جفت‌سازی یک‌بارمصرف Ai Massages (۱۰ دقیقه) برای واردکردن در اپ گوشی؛ ماشین در پس‌زمینه منتظر گوشی می‌ماند","inputSchema":{"type":"object","properties":{}}},
        {"name":"sms_pairing_status","description":"وضعیت جفت‌سازی Ai Massages: گوشی جفت‌شده، کد در انتظار، صف آفلاین ماشین و رویدادها","inputSchema":{"type":"object","properties":{}}},
        {"name":"sms_unpair","description":"برداشتن جفت‌سازی Ai Massages و پاک‌کردن صف آفلاین ماشین","inputSchema":{"type":"object","properties":{}}},
        {"name":"sms_device_status","description":"وضعیت گوشی و سیم‌کارت‌های جفت‌شده و صف ارسال","inputSchema":{"type":"object","properties":{}}},
        {"name":"sms_list_threads","description":"فهرست گفتگوهای پیامکی گوشی","inputSchema":{"type":"object","properties":{"limit":{"type":"integer","minimum":1,"maximum":200,"default":50}}}},
        {"name":"sms_read_thread","description":"خواندن پیام‌های یک گفتگو","inputSchema":{"type":"object","properties":{"thread_id":{"type":"string"},"limit":{"type":"integer","minimum":1,"maximum":200,"default":50}},"required":["thread_id"]}},
        {"name":"sms_search","description":"جست‌وجو در پیامک‌ها","inputSchema":{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer","minimum":1,"maximum":200,"default":50}},"required":["query"]}},
        {"name":"sms_send","description":"ارسال پیامک از سیم‌کارت گوشی؛ فقط پس از تأیید صریح کاربر. اگر گوشی آفلاین باشد در صف آفلاین ماشین می‌ماند","inputSchema":{"type":"object","properties":{"sim":{"type":"integer"},"to":{"type":"string"},"text":{"type":"string"},"confirmed":{"type":"boolean"},"id":{"type":"string"}},"required":["to","text","confirmed"]}},
        {"name":"sms_bulk_preview","description":"پیش‌نمایش محلی ارسال انبوه: تعداد، یکتا/تکراری/نامعتبر، اینتروال، زمان دقیق صف و سقف‌ها؛ چیزی ارسال نمی‌کند","inputSchema":{"type":"object","properties":{"sim":{"type":"integer"},"recipients":{"type":"array","items":{"type":"string"}},"text":{"type":"string"},"interval_secs":{"type":"integer","minimum":1,"maximum":30},"dry_run":{"type":"boolean"}},"required":["recipients","text"]}},
        {"name":"sms_bulk_send","description":"شروع ارسال انبوه پس از پیش‌نمایش و تأیید صریح کاربر (confirmed=true)؛ صف با اینتروال تنظیم اپ (پیش‌فرض ۸ ثانیه) و سقف ۳۰/ساعت و ۲۰۰/روز هر سیم. با dry_run=true دستهٔ خشک کاملاً محلی روی ماشین ساخته می‌شود و هیچ پیامک واقعی نمی‌رود (برای تست صف/اینتروال/توقف/ادامه/گزارش). اگر گوشی آفلاین باشد ارسال واقعی در صف آفلاین ماشین می‌ماند","inputSchema":{"type":"object","properties":{"sim":{"type":"integer"},"recipients":{"type":"array","items":{"type":"string"}},"text":{"type":"string"},"confirmed":{"type":"boolean"},"dry_run":{"type":"boolean"},"interval_secs":{"type":"integer","minimum":1,"maximum":30},"id":{"type":"string","description":"شناسهٔ ثابت اختیاری idempotency"}},"required":["recipients","text"]}},
        {"name":"sms_queue_control","description":"توقف/ادامه/لغو/گزارش صف ارسال: target=dry_run دستهٔ خشک محلی (batch_id اختیاری، پیش‌فرض آخرین) و target=phone صف واقعی گوشی","inputSchema":{"type":"object","properties":{"action":{"type":"string","enum":["pause","resume","cancel","status"]},"target":{"type":"string","enum":["dry_run","phone"],"default":"dry_run"},"batch_id":{"type":"string"}},"required":["action"]}},
        {"name":"sms_queue_status","description":"وضعیت صف ارسال گوشی، cooldown و توقف‌های پیاپی، به‌همراه صف آفلاین ماشین","inputSchema":{"type":"object","properties":{}}},
        {"name":"sms_get_limits","description":"تنظیمات محدودسازی ایجنت روی گوشی","inputSchema":{"type":"object","properties":{}}},
        {"name":"sms_set_limits","description":"تغییر تنظیمات محدودسازی ایجنت روی گوشی (خواندن/ارسال/انبوه/شماره‌های پنهان)","inputSchema":{"type":"object","properties":{"can_read":{"type":"boolean"},"can_send":{"type":"boolean"},"can_bulk_send":{"type":"boolean"},"hidden_addresses":{"type":"array","items":{"type":"string"}}}}},
        {"name":"sms_list_contacts","description":"فهرست مخاطبین گوشی جفت‌شده (نام و شماره)؛ شماره‌های پنهان/بلاک/اسپم طبق تنظیمات اپ حذف می‌شوند","inputSchema":{"type":"object","properties":{"limit":{"type":"integer","minimum":1,"maximum":200,"default":50}}}},
        {"name":"sms_search_contacts","description":"جست‌وجوی مخاطب گوشی با نام یا شماره","inputSchema":{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer","minimum":1,"maximum":200,"default":50}},"required":["query"]}},
        {"name":"sms_add_relay","description":"افزودن رله سفارشی کاربر (مثل آدرس Worker Cloudflare خودش) به فهرست رله‌های MCP برای جفت‌سازی بعدی؛ در اپ هم از تنظیمات ایجنت قابل افزودن است. رله شخصی هیچ‌وقت پیش‌فرض نسخه منتشرشونده نیست","inputSchema":{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}},
        {"name":"sms_agent_chat_list","description":"خواندن گفتگوی مستقیم کاربر با ایجنت از تب «ارتباط با ایجنت» اپ (متن و پیوست عکس/فیلم/ویس/موزیک/فایل تا ۱۰۰ مگابایت با ارسال تکه‌تکه؛ پیوست روی ماشین ذخیره و مسیرش داده می‌شود). نشست تازه رویدادها را جمع و ack می‌کند","inputSchema":{"type":"object","properties":{"limit":{"type":"integer","minimum":1,"maximum":300,"default":50}}}},
        {"name":"sms_agent_chat_send","description":"ارسال پیام مستقیم ایجنت به کاربر در تب «ارتباط با ایجنت» اپ، با پیوست اختیاری از فایل محلی ماشین (تا ۱۰۰ مگابایت با ارسال تکه‌تکه)؛ گوشی آفلاین باشد در صف آفلاین ماشین می‌ماند. پیامک نیست","inputSchema":{"type":"object","properties":{"text":{"type":"string"},"attachment_path":{"type":"string"},"mime":{"type":"string"},"id":{"type":"string","description":"شناسهٔ ثابت اختیاری برای ارسال idempotent؛ تکرار با همان id در اپ دوباره ثبت نمی‌شود"}}}},
        {"name":"sms_agent_voice_reply","description":"پاسخ صوتی ایجنت در گفتگوی مستقیم اپ: فایل صوتی محلی (m4a/mp3/ogg تا ۱۰۰ مگابایت با ارسال تکه‌تکه) با متن اختیاری؛ مکالمه زنده دوطرفه ممکن نیست و این نزدیک‌ترین حالت واقعی است","inputSchema":{"type":"object","properties":{"text":{"type":"string"},"attachment_path":{"type":"string"},"mime":{"type":"string"}},"required":["attachment_path"]}},
        {"name":"sms_agent_chat_clear","description":"پاک‌کردن چت مستقیم ایجنت و پیام‌های داده‌شده به ایجنت: رویدادهای agent_chat و پیوست‌های ماشین و با scope=both/phone چت روی گوشی هم (فقط زنده، در صف نمی‌نشیند). فقط با confirmed=true","inputSchema":{"type":"object","properties":{"confirmed":{"type":"boolean"},"scope":{"type":"string","enum":["both","local","phone"],"default":"both"},"include_events":{"type":"boolean","description":"همهٔ رویدادهای ذخیره‌شدهٔ ماشین هم پاک شوند"}},"required":["confirmed"]}},
        {"name":"sms_recent_events","description":"رویدادهای اخیر دریافتی از گوشی (پیامک ورودی، نتیجهٔ ارسال و بازخورد صف) از حافظهٔ محلی ماشین","inputSchema":{"type":"object","properties":{"limit":{"type":"integer","minimum":1,"maximum":500,"default":50}}}}
    ]})
}

// ---------- حلقهٔ stdio JSON-RPC ----------

async fn handle(shared: &Shared, req: &Value) -> Option<Value> {
    let method = req.get("method").and_then(|m| m.as_str()).unwrap_or("");
    let id = req.get("id").cloned();
    let is_notification = id.is_none();
    let result: Result<Value, (i64, String)> = match method {
        "initialize" => {
            let protocol = req
                .get("params")
                .and_then(|p| p.get("protocolVersion"))
                .and_then(|v| v.as_str())
                .unwrap_or("2024-11-05")
                .to_string();
            Ok(json!({
                "protocolVersion": protocol,
                "capabilities": {"tools": {"listChanged": false}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
                "instructions": "Ai Massages: پیامک از گوشی جفت‌شدهٔ کاربر، روی کانال رمزنگاری‌شدهٔ peer. اول sms_pairing_status؛ ارسال انبوه فقط با پیش‌نمایش و تأیید صریح کاربر."
            }))
        }
        "ping" => Ok(json!({})),
        "tools/list" => Ok(tools_list()),
        "tools/call" => {
            let params = req.get("params").cloned().unwrap_or(Value::Null);
            let name = params.get("name").and_then(|n| n.as_str()).unwrap_or("");
            let args = params
                .get("arguments")
                .cloned()
                .unwrap_or_else(|| json!({}));
            Ok(call_tool(shared, name, &args).await)
        }
        _ if method.starts_with("notifications/") => return None,
        _ => Err((-32601, format!("روش پشتیبانی نمی‌شود: {method}"))),
    };
    if is_notification {
        return None;
    }
    Some(match result {
        Ok(result) => json!({"jsonrpc": "2.0", "id": id, "result": result}),
        Err((code, message)) => {
            json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": message}})
        }
    })
}

#[tokio::main]
async fn main() {
    if std::env::args().any(|a| a == "--pairing-daemon") {
        pairing_daemon().await;
        return;
    }
    if std::env::args().any(|a| a == "--agent-daemon") {
        agent_daemon().await;
        return;
    }
    let app = match App::load() {
        Ok(app) => app,
        Err(e) => {
            eprintln!("[ai-massages] {e}");
            std::process::exit(1);
        }
    };
    // اگر کد جفت‌سازی معتبری از اجرای قبلی مانده و دیمنش مرده است،
    // دوباره راهش بینداز (قفل تک‌نمونه‌ای داخل دیمن است).
    if app.state.pending_secret.is_some() {
        spawn_pairing_daemon(&app.home);
    }
    // اتصال دائمی ایجنت همیشه برقرار باشد
    spawn_agent_daemon(&app.home);
    let shared: Shared = Arc::new(Mutex::new(app));
    let stdin = tokio::io::stdin();
    let mut lines = BufReader::new(stdin).lines();
    let mut stdout = tokio::io::stdout();
    while let Ok(Some(line)) = lines.next_line().await {
        if line.trim().is_empty() {
            continue;
        }
        let response = match serde_json::from_str::<Value>(&line) {
            Ok(req) => handle(&shared, &req).await,
            Err(e) => Some(json!({
                "jsonrpc": "2.0", "id": Value::Null,
                "error": {"code": -32700, "message": format!("JSON نامعتبر: {e}")}
            })),
        };
        if let Some(resp) = response {
            let mut out = resp.to_string();
            out.push('\n');
            if stdout.write_all(out.as_bytes()).await.is_err() {
                break;
            }
            let _ = stdout.flush().await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recipient_validation() {
        assert!(valid_recipient("09120000001"));
        assert!(valid_recipient("+98 912 000 0001"));
        assert!(!valid_recipient("سلام"));
        assert!(!valid_recipient("12"));
        assert!(!valid_recipient("0912abc0001"));
    }

    #[test]
    fn outbox_dedupe_ignores_client_id() {
        let a = json!({"recipients": ["09120000001"], "text": "x", "client_id": "a"});
        let b = json!({"recipients": ["09120000001"], "text": "x", "client_id": "b"});
        assert_eq!(outbox_dedupe_key("bulk_send", &a), outbox_dedupe_key("bulk_send", &b));
        assert_ne!(outbox_dedupe_key("send", &a), outbox_dedupe_key("bulk_send", &a));
    }

    #[test]
    fn agent_chat_event_detection() {
        assert!(is_agent_chat_event(&json!({"result": {"type": "agent_chat"}})));
        assert!(!is_agent_chat_event(&json!({"result": {"type": "sms_incoming"}})));
        assert!(!is_agent_chat_event(&json!({"kind": "outbox_error"})));
    }

    #[test]
    fn bulk_interval_bounds() {
        assert_eq!(bulk_interval(&json!({}), false).unwrap(), 8);
        assert_eq!(bulk_interval(&json!({"interval_secs": 1}), true).unwrap(), 1);
        assert!(bulk_interval(&json!({"interval_secs": 1}), false).is_err());
        assert!(bulk_interval(&json!({"interval_secs": 31}), true).is_err());
    }

    #[test]
    fn dry_batch_report_never_claims_real_sms() {
        let batch = DryBatchState {
            id: "dry-test".into(),
            recipients: vec!["09120000001".into(), "09120000002".into()],
            text: "تست".into(),
            sim: None,
            interval_secs: 8,
            started_at: 100,
            paused_total_secs: 0,
            paused_since: None,
            cancelled_at: None,
        };
        let report = batch.report(108);
        assert_eq!(report["real_sms_sent"], 0);
        assert_eq!(report["sent_simulated"], 2);
        assert_eq!(report["state"], "finished");
    }
}
