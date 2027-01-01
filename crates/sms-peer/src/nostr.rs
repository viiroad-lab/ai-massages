//! رویداد زودگذر Nostr به‌عنوان رلهٔ کور: فقط فریم رمز‌شدهٔ Noise را
//! زنده رد می‌کند. کلید امضای رویداد هر نشست تازه و یک‌بارمصرف است و
//! هیچ ربطی به هویت Ai Massages ندارد.

use super::*;
use k256::schnorr::SigningKey;

pub struct EphemeralSigner {
    key: SigningKey,
    pub pubkey_hex: String,
}

impl EphemeralSigner {
    pub fn new() -> Self {
        let key = SigningKey::random(&mut rand::rngs::OsRng);
        let pubkey_hex = hex_encode(&key.verifying_key().to_bytes());
        Self { key, pubkey_hex }
    }

    /// ساخت رویداد امضاشده با برچسب موضوع/نشست/ترتیب.
    pub fn event(&self, topic: &str, sid: &str, seq: u64, dir: &str, payload_b64: &str) -> String {
        let created_at = now_secs();
        let tags = serde_json::json!([["t", topic], ["sid", sid], ["s", seq.to_string()], ["d", dir]]);
        let serialized = serde_json::json!([
            0,
            self.pubkey_hex,
            created_at,
            EVENT_KIND,
            tags,
            payload_b64
        ])
        .to_string();
        let id = sha256_hex(serialized.as_bytes());
        let id_bytes = hex_decode(&id).unwrap_or_default();
        let mut digest = [0u8; 32];
        digest.copy_from_slice(&id_bytes[..32.min(id_bytes.len())]);
        // امضای BIP340 روی خود شناسهٔ رویداد، بدون هش دوباره.
        let sig = self
            .key
            .sign_prehash_with_aux_rand(&digest, &rand::random::<[u8; 32]>())
            .expect("schnorr sign");
        serde_json::json!([
            "EVENT",
            {
                "id": id,
                "pubkey": self.pubkey_hex,
                "created_at": created_at,
                "kind": EVENT_KIND,
                "tags": tags,
                "content": payload_b64,
                "sig": hex_encode(&sig.to_bytes()),
            }
        ])
        .to_string()
    }
}

/// فریم خام دریافتی از رله، قبل از رمزگشایی Noise.
#[derive(Debug, Clone)]
pub struct RawFrame {
    pub sid: String,
    pub seq: u64,
    pub dir: String,
    pub payload: Vec<u8>,
    pub dedupe_key: String,
}

pub fn parse_event(text: &str) -> Option<RawFrame> {
    let v: serde_json::Value = serde_json::from_str(text).ok()?;
    let arr = v.as_array()?;
    if arr.first()?.as_str()? != "EVENT" {
        return None;
    }
    let ev = if arr.len() >= 3 { arr.get(2)? } else { arr.get(1)? };
    if ev.get("kind")?.as_u64()? != EVENT_KIND as u64 {
        return None;
    }
    let content = ev.get("content")?.as_str()?;
    if content.len() > 140_000 { return None; }
    let payload = B64.decode(content).ok()?;
    if payload.len() > 100_000 { return None; }
    let mut sid = String::new();
    let mut seq = 0u64;
    let mut dir = String::new();
    for tag in ev.get("tags")?.as_array()? {
        let t = tag.as_array()?;
        match t.first()?.as_str()? {
            "sid" => sid = t.get(1)?.as_str()?.to_string(),
            "s" => seq = t.get(1)?.as_str()?.parse().ok()?,
            "d" => dir = t.get(1)?.as_str()?.to_string(),
            _ => {}
        }
    }
    if sid.is_empty() || sid.len() > 64 || (dir != "i" && dir != "r") {
        return None;
    }
    Some(RawFrame {
        sid,
        seq,
        dir,
        dedupe_key: sha256_hex(&payload),
        payload,
    })
}

pub fn subscribe_msg(topic: &str) -> String {
    // since فقط فیلتر created_at است؛ رویداد زودگذر ذخیره نمی‌شود.
    // پنجرهٔ ۱۰ دقیقه‌ای اختلاف ساعت گوشی و ماشین را پوشش می‌دهد؛
    // با پنجرهٔ ۱۲۰ ثانیه‌ای قبلی، ساعت جلو/عقب گوشی فریم دست‌دهی
    // طرف مقابل را بی‌صدا در رله فیلتر می‌کرد.
    serde_json::json!([
        "REQ",
        "ai-massages",
        {"kinds": [EVENT_KIND], "#t": [topic], "since": now_secs().saturating_sub(600)}
    ])
    .to_string()
}
