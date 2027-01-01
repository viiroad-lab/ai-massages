//! پروب تک‌تک رله‌ها: زمان اتصال، پذیرش انتشار و تحویل رویداد زودگذر
//! به مشترک دیگر روی همان رله. با AI_MASSAGES_DEBUG=1 پاسخ خام رله
//! (OK/NOTICE/CLOSED) هم چاپ می‌شود. هیچ پیامک واقعی در کار نیست.
use sms_peer::relay::RelayPool;
use sms_peer::*;
use std::time::{Duration, Instant};

#[tokio::main]
async fn main() {
    let relays: Vec<String> = std::env::args().skip(1).collect();
    let relays = if relays.is_empty() {
        DEFAULT_RELAYS.iter().map(|s| s.to_string()).collect()
    } else {
        relays
    };
    for relay in &relays {
        let topic = hex_encode(&rand::random::<[u8; 16]>());
        let started = Instant::now();
        let sub = RelayPool::connect(std::slice::from_ref(relay), &topic).await;
        let sub_ms = started.elapsed().as_millis();
        let mut sub = match sub {
            Ok(p) => p,
            Err(e) => {
                println!("{relay}: CONNECT FAIL after {sub_ms}ms: {e}");
                continue;
            }
        };
        let started = Instant::now();
        let publisher = RelayPool::connect(std::slice::from_ref(relay), &topic).await;
        let pub_ms = started.elapsed().as_millis();
        let publisher = match publisher {
            Ok(p) => p,
            Err(e) => {
                println!("{relay}: sub ok {sub_ms}ms, publisher CONNECT FAIL after {pub_ms}ms: {e}");
                continue;
            }
        };
        tokio::time::sleep(Duration::from_millis(500)).await;
        publisher.publish("probe-sid", 0, "i", b"probe-payload").await;
        // پاسخ OK/NOTICE رله روی اتصال ناشر می‌آید ولی RelayPool آن را
        // دور می‌ریزد؛ با AI_MASSAGES_DEBUG=1 در لاگ دیده می‌شود.
        let delivered = tokio::time::timeout(Duration::from_secs(8), async {
            loop {
                match sub.incoming.recv().await {
                    Some(f) if f.sid == "probe-sid" => return true,
                    Some(_) => continue,
                    None => return false,
                }
            }
        })
        .await
        .unwrap_or(false);
        println!(
            "{relay}: connect sub={sub_ms}ms pub={pub_ms}ms delivered={delivered}"
        );
    }
}
