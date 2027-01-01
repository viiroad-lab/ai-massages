//! شبیه‌ساز سمت گوشی برای جفت‌سازی و نشست عادی: همان مسیر pair_async و
//! حلقه پس‌زمینه در sms-native (decode کد، initiate روی موضوع جفت‌سازی،
//! انتظار pair_ok، بعد پذیرش نشست ایجنت و پاسخ RPC) بدون اندروید و
//! بدون هیچ پیامک واقعی. کد از آرگومان اول خوانده می‌شود؛ با
//! `--serve-secs N` بعد از جفت‌سازی N ثانیه منتظر RPC ایجنت می‌ماند.
use sms_peer::relay::RelayPool;
use sms_peer::session::Session;
use sms_peer::*;
use std::time::Duration;

#[tokio::main]
async fn main() -> Result<()> {
    let code = std::env::args().nth(1).ok_or("کد جفت‌سازی لازم است")?;
    let serve_secs: u64 = std::env::args()
        .position(|a| a == "--serve-secs")
        .and_then(|i| std::env::args().nth(i + 1))
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let offer = PairingOffer::decode(&code)?;
    println!(
        "offer: relays={:?} expires_in={}s",
        offer.relays,
        offer.expires_at.saturating_sub(now_secs())
    );
    let base = std::env::temp_dir().join(format!("ai-massages-sim-phone-{}", std::process::id()));
    let phone = Identity::load_or_create_pair(&base)?;
    let agent_pub = hex_decode(&offer.agent_pub)?;
    let topic = pairing_topic(&agent_pub);
    let payload = serde_json::json!({
        "kind": "pair", "secret": offer.secret, "device": "Ai Massages"
    })
    .to_string();
    let started = std::time::Instant::now();
    let (mut session, hello) = Session::initiate(
        &offer.relays,
        &topic,
        &phone,
        &agent_pub,
        payload.as_bytes(),
        Duration::from_secs(120),
    )
    .await
    .map_err(|e| {
        println!("PAIR SIM FAIL after {:?}: {e}", started.elapsed());
        e
    })?;
    println!("hello after {:?}: {}", started.elapsed(), String::from_utf8_lossy(&hello));
    let frame = session.recv_frame(Duration::from_secs(60)).await?;
    println!("frame: kind={} error={:?}", frame.kind, frame.error);
    if frame.kind != "pair_ok" {
        return Err(format!("pair_ok نیامد: {}", frame.kind).into());
    }
    println!("PAIR SIM OK in {:?}", started.elapsed());
    if serve_secs == 0 {
        return Ok(());
    }
    // نشست عادی مثل حلقه پس‌زمینه گوشی: پذیرش فقط از کلید ایجنت.
    let topic = session_topic(&agent_pub, &phone.public);
    let mut pool = RelayPool::connect(&offer.relays, &topic).await?;
    println!("phone session relays connected: {}", pool.connected);
    let deadline = std::time::Instant::now() + Duration::from_secs(serve_secs);
    let raw = loop {
        let left = deadline.saturating_duration_since(std::time::Instant::now());
        if left.is_zero() {
            return Err("در مهلت شبیه‌سازی RPC ایجنت نیامد".into());
        }
        match tokio::time::timeout(left, pool.incoming.recv()).await {
            Ok(Some(f)) if f.seq == 0 && f.dir == "i" => break f,
            Ok(Some(_)) => continue,
            _ => return Err("کانال رله بسته شد".into()),
        }
    };
    let (mut session, first) = Session::accept(pool, &phone, &agent_pub, raw).await?;
    println!("phone first payload: {}", String::from_utf8_lossy(&first));
    loop {
        let req = session.recv_frame(Duration::from_secs(30)).await?;
        println!("phone rpc: {} {:?} id={:?}", req.kind, req.method, req.id);
        if req.kind != "rpc" {
            continue;
        }
        let mut resp = Frame::new("rpc_result");
        resp.id = req.id.clone();
        resp.result = Some(serde_json::json!({
            "app": "Ai Massages (sim)",
            "method": req.method,
            "params": req.params,
            "is_default_sms_app": false,
            "sims": []
        }));
        session.send_frame(&resp).await?;
        println!("PHONE SIM RPC OK");
        return Ok(());
    }
}
