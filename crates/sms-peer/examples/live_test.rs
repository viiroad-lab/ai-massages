//! تست زندهٔ انتقال روی رله‌های عمومی: جفت‌سازی + RPC رفت‌وبرگشت،
//! بدون هیچ پیامک واقعی. دو سر روی همین ماشین شبیه‌سازی می‌شوند.
use sms_peer::relay::RelayPool;
use sms_peer::session::Session;
use sms_peer::*;
use std::time::Duration;

#[tokio::main]
async fn main() -> Result<()> {
    let base = std::env::temp_dir().join(format!("ai-massages-live-{}", std::process::id()));
    let agent = Identity::load_or_create_pair(&base.join("agent"))?;
    let phone = Identity::load_or_create_pair(&base.join("phone"))?;
    let relays: Vec<String> = DEFAULT_RELAYS.iter().map(|s| s.to_string()).collect();
    let secret = hex_encode(&rand::random::<[u8; 16]>());
    let offer = PairingOffer {
        v: 1,
        agent_pub: agent.public_hex(),
        relays: relays.clone(),
        secret: secret.clone(),
        expires_at: now_secs() + 300,
    };
    println!("offer encoded ok: {}", offer.encode().starts_with("aimassages-pair:"));
    let decoded = PairingOffer::decode(&offer.encode())?;
    assert_eq!(decoded.secret, secret);

    // سمت ایجنت: گوش‌دادن به موضوع جفت‌سازی.
    let agent_task = {
        let agent = agent.clone();
        let relays = relays.clone();
        let secret = secret.clone();
        tokio::spawn(async move {
            let topic = pairing_topic(&agent.public);
            let mut pool = RelayPool::connect(&relays, &topic).await.expect("agent relay");
            println!("agent relays connected: {}", pool.connected);
            loop {
                let raw = pool.incoming.recv().await.expect("pair frame");
                if raw.seq != 0 { continue; }
                match Session::accept_pairing(pool, &agent, raw).await {
                    Ok((mut session, payload, remote)) => {
                        let v: serde_json::Value = serde_json::from_slice(&payload).unwrap();
                        assert_eq!(v["secret"].as_str().unwrap(), secret);
                        println!("paired phone: {}", hex_encode(&remote));
                        let mut ok = Frame::new("pair_ok");
                        ok.result = Some(serde_json::json!({"paired": true}));
                        session.send_frame(&ok).await.expect("pair ok");
                        return remote;
                    }
                    Err(e) => { println!("pair attempt rejected: {e}"); panic!("pairing failed"); }
                }
            }
        })
    };

    // سمت گوشی: آغاز جفت‌سازی با راز.
    tokio::time::sleep(Duration::from_secs(2)).await;
    let topic = pairing_topic(&agent.public);
    let payload = serde_json::json!({"kind":"pair","secret":secret,"device":"test-phone"}).to_string();
    let (mut phone_session, hello) = Session::initiate(
        &relays, &topic, &phone, &agent.public, payload.as_bytes(), Duration::from_secs(60),
    ).await?;
    println!("phone hello: {}", String::from_utf8_lossy(&hello));
    let frame = phone_session.recv_frame(Duration::from_secs(30)).await?;
    println!("phone got: kind={} result={:?}", frame.kind, frame.result);
    assert_eq!(frame.kind, "pair_ok");
    let paired_remote = agent_task.await?;
    assert_eq!(paired_remote, phone.public);

    // نشست عادی: ایجنت RPC می‌فرستد، گوشی جواب می‌دهد.
    let topic = session_topic(&agent.public, &phone.public);
    let phone_task = {
        let phone = phone.clone();
        let agent_pub = agent.public.clone();
        let relays = relays.clone();
        let topic = topic.clone();
        tokio::spawn(async move {
            let mut pool = RelayPool::connect(&relays, &topic).await.expect("phone relay");
            println!("phone relays connected: {}", pool.connected);
            loop {
                let raw = pool.incoming.recv().await.expect("rpc frame");
                if raw.seq != 0 { continue; }
                let (mut session, first) = Session::accept(pool, &phone, &agent_pub, raw).await.expect("accept");
                println!("phone first payload: {}", String::from_utf8_lossy(&first));
                let req = session.recv_frame(Duration::from_secs(30)).await.expect("rpc req");
                println!("phone rpc: {} {:?}", req.kind, req.method);
                let mut resp = Frame::new("rpc_result");
                resp.id = req.id.clone();
                resp.result = Some(serde_json::json!({"echo": req.params}));
                session.send_frame(&resp).await.expect("rpc resp");
                // رویداد پیامک ورودی شبیه‌سازی‌شده.
                let mut ev = Frame::new("event");
                ev.id = Some("evt-1".into());
                ev.result = Some(serde_json::json!({"address":"+989120000000","body":"تست"}));
                session.send_frame(&ev).await.expect("event");
                let ack = session.recv_frame(Duration::from_secs(30)).await.expect("ack");
                println!("phone ack: {} {:?}", ack.kind, ack.id);
                return;
            }
        })
    };
    tokio::time::sleep(Duration::from_secs(2)).await;
    let (mut agent_session, hello) = Session::initiate(
        &relays, &topic, &agent, &phone.public, b"{\"kind\":\"hello\"}", Duration::from_secs(60),
    ).await?;
    println!("agent hello: {}", String::from_utf8_lossy(&hello));
    let mut req = Frame::new("rpc");
    req.id = Some("req-1".into());
    req.method = Some("device_status".into());
    req.params = Some(serde_json::json!({"ping": true}));
    agent_session.send_frame(&req).await?;
    let resp = agent_session.recv_frame(Duration::from_secs(30)).await?;
    println!("agent rpc result: {} {:?}", resp.kind, resp.result);
    assert_eq!(resp.kind, "rpc_result");
    let ev = agent_session.recv_frame(Duration::from_secs(30)).await?;
    println!("agent event: {} {:?}", ev.kind, ev.result);
    assert_eq!(ev.kind, "event");
    let mut ack = Frame::new("ack");
    ack.id = ev.id.clone();
    agent_session.send_frame(&ack).await?;
    phone_task.await?;
    println!("LIVE TEST OK");
    Ok(())
}
