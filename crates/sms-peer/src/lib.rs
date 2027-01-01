//! لایه انتقال peer Ai Massages — رلهٔ کور WSS + Noise IK.
//!
//! چرا iroh نه: روی ماشین ایجنت UDP بسته است و پروب DNS/HTTPS رله‌های n0
//! از داخل پروکسی خروجی رد نمی‌شود؛ نمونهٔ iroh روی همین ماشین تست شد و
//! home relay هرگز برقرار نشد. مسیر پشتیبان طراحی مرحلهٔ ۱ پیاده شد:
//! هر دو طرف به چند رلهٔ عمومی WSS وصل می‌شوند و فریم‌های رمز‌شدهٔ Noise IK
//! را روی رویدادهای زودگذر (ephemeral) ردوبدل می‌کنند. رله متن را نمی‌خواند،
//! کلید ندارد و طبق قرارداد پروتکل رویداد زودگذر را ذخیره نمی‌کند؛ صف آفلاین
//! فقط روی گوشی و ماشین می‌ماند. هیچ سرور واسط دیگری در کار نیست.
//!
//! هویت هر طرف کلید ثابت X25519 است (نه آی‌پی)؛ احراز هویت دوطرفه با
//! Noise IK و allowlist تک‌کلیدی انجام می‌شود. جفت‌سازی یک‌بار با کد
//! (محتوای QR) و راز یک‌بارمصرف است.

use base64::{engine::general_purpose::STANDARD as B64, Engine};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::Message;

pub const NOISE_PARAMS: &str = "Noise_IK_25519_ChaChaPoly_BLAKE2s";
pub const EVENT_KIND: u32 = 20001;
/// رله‌های پیش‌فرض؛ ۲۰۲۶-۱۲-۳۱ روی همین ماشین زنده پروب شدند
/// (examples/relay_probe): nos.lol و primal و snort وصل و تحویل دادند،
/// damus از آی‌پی خروجی ماشین 503 داد ولی نگه داشته شد (اتصال موازی است
/// و هزینه‌ای ندارد)، nostr.wine حذف شد چون رلهٔ پولی است و انتشار را
/// با «restricted: sign up» رد می‌کند.
/// رله‌های عمومی پیش‌فرض نسخه منتشرشونده؛ هیچ رله شخصی/Cloudflare کاربر
/// این‌جا نیست. کاربر رله خودش (مثل Worker Cloudflare) را در اپ یا با
/// AI_MASSAGES_RELAYS در MCP اضافه می‌کند و همان نود کنار بقیه فعال می‌شود.
pub const DEFAULT_RELAYS: &[&str] = &[
    "wss://nos.lol",
    "wss://relay.primal.net",
    "wss://relay.snort.social",
    "wss://relay.damus.io",
];
const MAX_FRAME: usize = 60_000;

pub type BoxError = Box<dyn std::error::Error + Send + Sync>;
pub type Result<T> = std::result::Result<T, BoxError>;

pub fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

pub fn hex_encode(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn hex_decode(s: &str) -> Result<Vec<u8>> {
    if s.len() % 2 != 0 {
        return Err("hex نامعتبر".into());
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).map_err(|e| e.into()))
        .collect()
}

fn sha256_hex(data: &[u8]) -> String {
    hex_encode(&Sha256::digest(data))
}

/// موضوع رله برای نشست عادی؛ از کلید هر دو طرف مشتق می‌شود.
pub fn session_topic(agent_pub: &[u8], phone_pub: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(b"ai-massages/session/v1");
    h.update(agent_pub);
    h.update(phone_pub);
    hex_encode(&h.finalize())[..32].to_string()
}

/// موضوع رله برای جفت‌سازی؛ فقط از کلید ایجنت مشتق می‌شود.
pub fn pairing_topic(agent_pub: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(b"ai-massages/pairing/v1");
    h.update(agent_pub);
    hex_encode(&h.finalize())[..32].to_string()
}

/// هویت ثابت یک طرف: کلید خصوصی X25519 روی دیسک (0600 روی یونیکس).
#[derive(Clone)]
pub struct Identity {
    pub private: Vec<u8>,
    pub public: Vec<u8>,
}

impl Identity {
    /// بارگذاری هویت با فایل کلید عمومی همراه.
    pub fn load_or_create_pair(dir: &Path) -> Result<Self> {
        std::fs::create_dir_all(dir)?;
        let priv_path = dir.join("identity.key");
        let pub_path = dir.join("identity.pub");
        if let (Ok(p), Ok(u)) = (
            std::fs::read_to_string(&priv_path),
            std::fs::read_to_string(&pub_path),
        ) {
            let private = hex_decode(p.trim())?;
            let public = hex_decode(u.trim())?;
            if private.len() == 32 && public.len() == 32 {
                return Ok(Self { private, public });
            }
        }
        let kp = snow::Builder::new(NOISE_PARAMS.parse()?).generate_keypair()?;
        std::fs::write(&priv_path, hex_encode(&kp.private))?;
        std::fs::write(&pub_path, hex_encode(&kp.public))?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&priv_path, std::fs::Permissions::from_mode(0o600));
        }
        Ok(Self {
            private: kp.private,
            public: kp.public,
        })
    }

    pub fn public_hex(&self) -> String {
        hex_encode(&self.public)
    }
}

/// پیشنهاد جفت‌سازی؛ محتوای QR و کد قابل چسباندن در اپ.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingOffer {
    pub v: u32,
    pub agent_pub: String,
    pub relays: Vec<String>,
    pub secret: String,
    pub expires_at: u64,
}

impl PairingOffer {
    pub fn encode(&self) -> String {
        format!(
            "aimassages-pair:{}",
            B64.encode(serde_json::to_string(self).unwrap_or_default())
        )
    }
    /// خواندن کد چسبانده‌شده با تحمل خطای انسانی: فاصله و خط تازهٔ
    /// وسط کد (شکستن خط در واتس‌اپ)، متن اضافه دور کد، base64
    /// یوآرال‌امن و padding گمشده همه پذیرفته می‌شوند.
    pub fn decode(s: &str) -> Result<Self> {
        let start = s
            .find("aimassages-pair:")
            .ok_or("کد جفت‌سازی نامعتبر است")?;
        let body: String = s[start + "aimassages-pair:".len()..]
            .chars()
            .filter(|c| !c.is_whitespace())
            .collect();
        // هرچه بعد از بدنهٔ base64 آمده (متن اضافه) بریده می‌شود.
        let body: String = body
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '/' | '-' | '_' | '='))
            .collect();
        let mut normalized: String = body
            .trim_end_matches('=')
            .chars()
            .map(|c| match c {
                '-' => '+',
                '_' => '/',
                other => other,
            })
            .collect();
        while normalized.len() % 4 != 0 {
            normalized.push('=');
        }
        let raw = B64.decode(normalized)?;
        Ok(serde_json::from_slice(&raw)?)
    }
}

/// فریم منطقی داخل کانال Noise.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Frame {
    pub kind: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub method: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub params: Option<serde_json::Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub result: Option<serde_json::Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl Frame {
    pub fn new(kind: &str) -> Self {
        Self {
            kind: kind.to_string(),
            id: None,
            method: None,
            params: None,
            result: None,
            error: None,
        }
    }
}

pub mod nostr;
pub mod relay;
pub mod session;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pairing_offer_roundtrip() {
        let offer = PairingOffer {
            v: 1,
            agent_pub: "aa".repeat(32),
            relays: vec!["wss://relay.example".into()],
            secret: "s3cret".into(),
            expires_at: 123,
        };
        let decoded = PairingOffer::decode(&offer.encode()).unwrap();
        assert_eq!(decoded.secret, "s3cret");
        assert_eq!(decoded.agent_pub, offer.agent_pub);
    }

    #[test]
    fn pairing_offer_decode_tolerates_paste_damage() {
        let offer = PairingOffer {
            v: 1,
            agent_pub: "aa".repeat(32),
            relays: vec!["wss://relay.example".into()],
            secret: "s3cret".into(),
            expires_at: 123,
        };
        let code = offer.encode();
        // خط تازه و فاصله وسط کد + متن اضافه دور آن.
        let mut damaged = String::from("کد جفت‌سازی:\n");
        for (i, chunk) in code.as_bytes().chunks(40).enumerate() {
            if i > 0 {
                damaged.push_str("\n  ");
            }
            damaged.push_str(std::str::from_utf8(chunk).unwrap());
        }
        damaged.push_str("\nموفق باشی");
        assert_eq!(PairingOffer::decode(&damaged).unwrap().secret, "s3cret");
        // padding گمشده.
        let no_pad = code.trim_end_matches('=');
        assert_eq!(PairingOffer::decode(no_pad).unwrap().secret, "s3cret");
        assert!(PairingOffer::decode("سلام").is_err());
    }

    #[test]
    fn topics_are_stable_and_distinct() {
        let a = vec![1u8; 32];
        let b = vec![2u8; 32];
        assert_eq!(session_topic(&a, &b), session_topic(&a, &b));
        assert_ne!(session_topic(&a, &b), session_topic(&b, &a));
        assert_ne!(session_topic(&a, &b), pairing_topic(&a));
    }

    #[test]
    fn nostr_event_parses_back() {
        let signer = nostr::EphemeralSigner::new();
        let text = signer.event("topic1", "sid1", 7, "i", &B64.encode(b"cipher"));
        let frame = nostr::parse_event(&text).unwrap();
        assert_eq!(frame.sid, "sid1");
        assert_eq!(frame.seq, 7);
        assert_eq!(frame.dir, "i");
        assert_eq!(frame.payload, b"cipher");
    }

    #[test]
    fn identity_persists() {
        let dir = std::env::temp_dir().join(format!("ai-massages-id-{}", std::process::id()));
        let first = Identity::load_or_create_pair(&dir).unwrap();
        let second = Identity::load_or_create_pair(&dir).unwrap();
        assert_eq!(first.public, second.public);
        assert_eq!(first.private.len(), 32);
    }
}
