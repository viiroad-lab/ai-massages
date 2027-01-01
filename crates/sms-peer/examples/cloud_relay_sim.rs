//! شبیه‌ساز محلی رلهٔ ابری Cloudflare: سرور WebSocket روی loopback با
//! همان قرارداد Worker ‏(اتاق بر اساس ?t=موضوع، پخش کور فریم به بقیهٔ
//! اتاق، بدون ذخیره‌سازی) و بعد جفت‌سازی + RPC کامل فقط از همین مسیر
//! ابری. بدون هیچ پیامک واقعی و بدون انتشار چیزی روی حساب Cloudflare.
use futures_util::{SinkExt, StreamExt};
use sms_peer::relay::RelayPool;
use sms_peer::session::Session;
use sms_peer::*;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{mpsc, Mutex};
use tokio_tungstenite::tungstenite::Message;

type Rooms = Arc<Mutex<HashMap<String, Vec<mpsc::Sender<String>>>>>;

async fn run_room_server(listener: tokio::net::TcpListener) {
    let rooms: Rooms = Arc::new(Mutex::new(HashMap::new()));
    loop {
        let Ok((tcp, _)) = listener.accept().await else {
            return;
        };
        let rooms = rooms.clone();
        tokio::spawn(async move {
            let mut topic = String::new();
            let ws = tokio_tungstenite::accept_hdr_async(
                tcp,
                |req: &tokio_tungstenite::tungstenite::handshake::server::Request,
                 resp: tokio_tungstenite::tungstenite::handshake::server::Response| {
                    let uri = req.uri().to_string();
                    topic = uri
                        .split("t=")
                        .nth(1)
                        .unwrap_or("")
                        .chars()
                        .take_while(|c| c.is_ascii_hexdigit())
                        .collect();
                    Ok(resp)
                },
            )
            .await;
            let Ok(ws) = ws else { return };
            if topic.len() != 32 {
                return;
            }
            let (tx, mut rx) = mpsc::channel::<String>(64);
            rooms
                .lock()
                .await
                .entry(topic.clone())
                .or_default()
                .push(tx.clone());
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
                            // پخش کور به بقیهٔ اتاق، عیناً مثل Worker.
                            let peers = rooms.lock().await
                                .get(&topic).cloned().unwrap_or_default();
                            for peer in peers {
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
            if let Some(peers) = rooms.lock().await.get_mut(&topic) {
                peers.retain(|p| !p.same_channel(&tx));
            }
        });
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    // حالت فقط‌سرور برای تست سرتاسری MCP + شبیه‌ساز گوشی روی مسیر ابری.
    if let Some(i) = std::env::args().position(|a| a == "--serve") {
        let port: u16 = std::env::args()
            .nth(i + 1)
            .and_then(|v| v.parse().ok())
            .unwrap_or(18787);
        let listener = tokio::net::TcpListener::bind(("127.0.0.1", port)).await?;
        println!("cloud relay sim serving ws://127.0.0.1:{port}/relay");
        run_room_server(listener).await;
        return Ok(());
    }
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let port = listener.local_addr()?.port();
    tokio::spawn(run_room_server(listener));
    let relays = vec![format!("ws://127.0.0.1:{port}/relay")];
    println!("cloud relay sim: {}", relays[0]);

    let base = std::env::temp_dir().join(format!("ai-massages-cloud-sim-{}", std::process::id()));
    let agent = Identity::load_or_create_pair(&base.join("agent"))?;
    let phone = Identity::load_or_create_pair(&base.join("phone"))?;
    let secret = hex_encode(&rand::random::<[u8; 16]>());

    // جفت‌سازی فقط از مسیر ابری.
    let agent_task = {
        let agent = agent.clone();
        let relays = relays.clone();
        let secret = secret.clone();
        tokio::spawn(async move {
            let topic = pairing_topic(&agent.public);
            let mut pool = RelayPool::connect(&relays, &topic).await.expect("agent cloud relay");
            println!("agent cloud relays connected: {}", pool.connected);
            loop {
                let raw = pool.incoming.recv().await.expect("pair frame");
                if raw.seq != 0 {
                    continue;
                }
                let (mut session, payload, remote) =
                    Session::accept_pairing(pool, &agent, raw).await.expect("accept pairing");
                let v: serde_json::Value = serde_json::from_slice(&payload).unwrap();
                assert_eq!(v["secret"].as_str().unwrap(), secret);
                let mut ok = Frame::new("pair_ok");
                ok.result = Some(serde_json::json!({"paired": true}));
                session.send_frame(&ok).await.expect("pair ok");
                return remote;
            }
        })
    };
    tokio::time::sleep(Duration::from_millis(300)).await;
    let topic = pairing_topic(&agent.public);
    let payload = serde_json::json!({"kind":"pair","secret":secret,"device":"sim-phone"}).to_string();
    let (mut phone_session, hello) = Session::initiate(
        &relays,
        &topic,
        &phone,
        &agent.public,
        payload.as_bytes(),
        Duration::from_secs(30),
    )
    .await?;
    println!("phone hello: {}", String::from_utf8_lossy(&hello));
    let frame = phone_session.recv_frame(Duration::from_secs(10)).await?;
    assert_eq!(frame.kind, "pair_ok");
    assert_eq!(agent_task.await?, phone.public);
    println!("CLOUD PAIRING OK");

    // نشست عادی و RPC فقط از مسیر ابری.
    let topic = session_topic(&agent.public, &phone.public);
    let phone_task = {
        let phone = phone.clone();
        let agent_pub = agent.public.clone();
        let relays = relays.clone();
        let topic = topic.clone();
        tokio::spawn(async move {
            let mut pool = RelayPool::connect(&relays, &topic).await.expect("phone cloud relay");
            loop {
                let raw = pool.incoming.recv().await.expect("rpc frame");
                if raw.seq != 0 {
                    continue;
                }
                let (mut session, _first) =
                    Session::accept(pool, &phone, &agent_pub, raw).await.expect("accept");
                let req = session.recv_frame(Duration::from_secs(10)).await.expect("rpc req");
                let mut resp = Frame::new("rpc_result");
                resp.id = req.id.clone();
                resp.result = Some(serde_json::json!({"echo": req.params}));
                session.send_frame(&resp).await.expect("rpc resp");
                return;
            }
        })
    };
    tokio::time::sleep(Duration::from_millis(300)).await;
    let (mut agent_session, _hello) = Session::initiate(
        &relays,
        &topic,
        &agent,
        &phone.public,
        b"{\"kind\":\"hello\"}",
        Duration::from_secs(30),
    )
    .await?;
    let mut req = Frame::new("rpc");
    req.id = Some("req-cloud-1".into());
    req.method = Some("device_status".into());
    req.params = Some(serde_json::json!({"via": "cloudflare-sim"}));
    agent_session.send_frame(&req).await?;
    let resp = agent_session.recv_frame(Duration::from_secs(10)).await?;
    assert_eq!(resp.kind, "rpc_result");
    println!("agent rpc result: {:?}", resp.result);
    phone_task.await?;
    println!("CLOUD RELAY SIM OK");
    Ok(())
}
