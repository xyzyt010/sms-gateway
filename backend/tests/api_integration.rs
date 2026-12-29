//! End-to-end tests over raw TCP HTTP against the real gateway core.
//! Plain HTTP on loopback (TLS is covered by the host-binary smoke test).

use smsgateway_core::model::{CoreConfig, Direction, NetInterface, SimInfo};
use smsgateway_core::util::b64_encode;
use smsgateway_core::Gateway;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::time::Duration;

const USER: &str = "tester";
const PASS: &str = "correct-horse-battery";
const TOKEN: &str = "test-token-0123456789abcdef";

fn free_port() -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let p = l.local_addr().unwrap().port();
    drop(l);
    p
}

fn basic(user: &str, pass: &str) -> String {
    format!("Basic {}", b64_encode(format!("{user}:{pass}").as_bytes()))
}

fn start_gateway(simulate: bool) -> (Gateway, u16, std::path::PathBuf) {
    let port = free_port();
    let dir = std::env::temp_dir().join(format!("smsgw-test-{}-{port}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let cfg = CoreConfig {
        device_name: "test-gateway".to_string(),
        port,
        username: USER.to_string(),
        password: PASS.to_string(),
        token: TOKEN.to_string(),
        interfaces: vec![NetInterface {
            name: "lo".to_string(),
            kind: "loopback".to_string(),
            addresses: vec!["127.0.0.1".to_string()],
            is_active: true,
            is_vpn: false,
            api_enabled: true,
            discovery_enabled: false,
        }],
        tls_enabled: false,
        simulate,
        data_dir: dir.to_string_lossy().into_owned(),
        ..Default::default()
    };
    let gw = Gateway::new(cfg, dir.clone());
    gw.start().expect("gateway start");
    // Wait until accept loop is ready.
    for _ in 0..50 {
        if TcpStream::connect(("127.0.0.1", port)).is_ok() {
            break;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    (gw, port, dir)
}

fn request(port: u16, method: &str, path: &str, auth: Option<&str>, body: Option<&str>) -> (u16, serde_json::Value) {
    let mut s = TcpStream::connect(("127.0.0.1", port)).expect("connect");
    s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut req = format!("{method} {path} HTTP/1.1\r\nhost: 127.0.0.1\r\nconnection: close\r\n");
    if let Some(a) = auth {
        req.push_str(&format!("authorization: {a}\r\n"));
    }
    if let Some(b) = body {
        req.push_str(&format!("content-type: application/json\r\ncontent-length: {}\r\n", b.len()));
    }
    req.push_str("\r\n");
    if let Some(b) = body {
        req.push_str(b);
    }
    s.write_all(req.as_bytes()).unwrap();
    let mut raw = String::new();
    let _ = s.read_to_string(&mut raw);
    let status: u16 = raw
        .split_whitespace()
        .nth(1)
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let body_json = raw
        .split("\r\n\r\n")
        .nth(1)
        .and_then(|b| serde_json::from_str(b).ok())
        .unwrap_or(serde_json::Value::Null);
    (status, body_json)
}

#[test]
fn health_is_public_and_status_requires_auth() {
    let (gw, port, dir) = start_gateway(false);
    let (code, v) = request(port, "GET", "/api/v1/health", None, None);
    assert_eq!(code, 200);
    assert_eq!(v["status"], "ok");

    let (code, _) = request(port, "GET", "/api/v1/status", None, None);
    assert_eq!(code, 401, "unauthenticated status must be rejected");

    let (code, v) = request(port, "GET", "/api/v1/status", Some(&basic(USER, PASS)), None);
    assert_eq!(code, 200);
    assert_eq!(v["auth_configured"], true);
    assert!(v["listeners"].as_array().map(|a| !a.is_empty()).unwrap_or(false));

    let (code, _) = request(port, "GET", "/api/v1/status", Some(&basic(USER, "wrong")), None);
    assert_eq!(code, 401);

    let (code, _) = request(port, "GET", "/api/v1/status", Some(&format!("Bearer {TOKEN}")), None);
    assert_eq!(code, 200, "bearer token must work");

    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn config_endpoint_never_leaks_secrets() {
    let (gw, port, dir) = start_gateway(false);
    let (code, v) = request(port, "GET", "/api/v1/config", Some(&basic(USER, PASS)), None);
    assert_eq!(code, 200);
    let raw = v.to_string();
    assert!(!raw.contains(PASS), "password leaked in /config");
    assert!(!raw.contains(TOKEN), "token leaked in /config");
    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn inbound_message_flow_and_filters() {
    let (gw, port, dir) = start_gateway(false);
    let id = gw.on_sms_inbound("+15551234567", "hello gateway", Some(0), Some(1), Some("TestCarrier".into()), 1_700_000_000_000);
    // duplicate suppression
    let id2 = gw.on_sms_inbound("+15551234567", "hello gateway", Some(0), Some(1), None, 1_700_000_000_500);
    assert_eq!(id, id2, "duplicate inbound must be deduplicated");

    let auth = basic(USER, PASS);
    let (code, v) = request(port, "GET", "/api/v1/messages", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 1);
    assert_eq!(v["messages"][0]["body"], "hello gateway");
    assert_eq!(v["messages"][0]["direction"], "in");

    let (code, v) = request(port, "GET", "/api/v1/messages?sender=9999", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 0);

    let (code, v) = request(port, "GET", &format!("/api/v1/messages/{id}"), Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["id"], id);

    let (code, v) = request(port, "GET", &format!("/api/v1/messages/{id}/status"), Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["status"], "received");

    let (code, _) = request(port, "GET", "/api/v1/messages/does-not-exist", Some(&auth), None);
    assert_eq!(code, 404);

    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn outbound_queue_and_delivery_reporting() {
    let (gw, port, dir) = start_gateway(false);
    gw.set_sims(vec![
        SimInfo { slot: 0, subscription_id: 11, carrier: "A".into(), state: "ready".into(), phone_number: None },
        SimInfo { slot: 1, subscription_id: 22, carrier: "B".into(), state: "ready".into(), phone_number: None },
    ]);
    let auth = basic(USER, PASS);

    let (code, _) = request(port, "POST", "/api/v1/messages/send", Some(&auth), Some(r#"{"to":"not a number!!","body":"hi"}"#));
    assert_eq!(code, 400, "invalid destination must be rejected");

    let (code, _) = request(port, "POST", "/api/v1/messages/send", Some(&auth), Some(r#"{"to":"+15550001111","body":"hi","simSlot":7}"#));
    assert_eq!(code, 400, "unknown SIM slot must be rejected");

    let (code, v) = request(port, "POST", "/api/v1/messages/send", Some(&auth), Some(r#"{"to":"+15550001111","body":"hello out","simSlot":1}"#));
    assert_eq!(code, 202);
    let id = v["id"].as_str().unwrap().to_string();
    assert_eq!(v["sim_slot"], 1);

    // Kotlin poller view
    let queued = gw.take_outbound();
    assert_eq!(queued.len(), 1);
    assert_eq!(queued[0].direction, Direction::Out);

    gw.report_outbound(&id, "sending", 0, "");
    gw.report_outbound(&id, "sent", -1, "");
    let (code, v) = request(port, "GET", &format!("/api/v1/messages/{id}/status"), Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["status"], "sent");

    gw.report_outbound(&id, "delivered", -1, "");
    let (code, v) = request(port, "GET", &format!("/api/v1/messages/{id}/status"), Some(&auth), None);
    assert_eq!(v["status"], "delivered");
    assert!(gw.take_outbound().is_empty());

    // Failed send records an error but not a body in the audit detail.
    let (code, v) = request(port, "POST", "/api/v1/messages/send", Some(&auth), Some(r#"{"to":"+15550001111","body":"will fail"}"#));
    assert_eq!(code, 202);
    let fid = v["id"].as_str().unwrap().to_string();
    gw.report_outbound(&fid, "failed", 4, "");
    let (code, v) = request(port, "GET", &format!("/api/v1/messages/{fid}"), Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["status"], "failed");
    assert!(v["error"].as_str().unwrap().contains("NO_SERVICE"));

    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn openapi_and_interfaces_endpoints() {
    let (gw, port, dir) = start_gateway(false);
    let auth = basic(USER, PASS);
    let (code, v) = request(port, "GET", "/api/v1/openapi.json", Some(&auth), None);
    assert_eq!(code, 200);
    assert!(v["paths"].as_object().unwrap().contains_key("/api/v1/messages/send"));

    let (code, v) = request(port, "GET", "/api/v1/interfaces", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["interfaces"][0]["name"], "lo");

    let (code, v) = request(port, "GET", "/api/v1/sim", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["count"], 0);

    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn simulate_dev_endpoint() {
    let (gw, port, dir) = start_gateway(true);
    let auth = basic(USER, PASS);
    let (code, v) = request(port, "POST", "/api/v1/dev/inject-sms", Some(&auth), Some(r#"{"from":"+15557654321","body":"simulated inbound"}"#));
    assert_eq!(code, 201);
    assert!(v["id"].as_str().is_some());
    let (code, v) = request(port, "GET", "/api/v1/messages?direction=in", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 1);
    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);

    // Without simulate, the dev endpoint must not exist.
    let (gw, port, dir) = start_gateway(false);
    let (code, _) = request(port, "POST", "/api/v1/dev/inject-sms", Some(&basic(USER, PASS)), Some(r#"{"from":"+1","body":"x"}"#));
    assert_eq!(code, 404);
    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn messages_persist_across_restart() {
    let (gw, port, dir) = start_gateway(false);
    gw.on_sms_inbound("+15550009999", "persist me", None, None, None, 0);
    gw.stop();
    std::thread::sleep(Duration::from_millis(200));

    // New instance on the same data dir + same port.
    let cfg = CoreConfig {
        device_name: "test-gateway".to_string(),
        port,
        username: USER.to_string(),
        password: PASS.to_string(),
        token: TOKEN.to_string(),
        interfaces: vec![NetInterface {
            name: "lo".to_string(),
            kind: "loopback".to_string(),
            addresses: vec!["127.0.0.1".to_string()],
            is_active: true,
            is_vpn: false,
            api_enabled: true,
            discovery_enabled: false,
        }],
        tls_enabled: false,
        data_dir: dir.to_string_lossy().into_owned(),
        ..Default::default()
    };
    let gw2 = Gateway::new(cfg, dir.clone());
    gw2.start().expect("restart");
    for _ in 0..50 {
        if TcpStream::connect(("127.0.0.1", port)).is_ok() {
            break;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    let (code, v) = request(port, "GET", "/api/v1/messages", Some(&basic(USER, PASS)), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 1);
    assert_eq!(v["messages"][0]["body"], "persist me");
    gw2.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn older_messages_are_backfilled_and_paginated_newest_first() {
    let (gw, port, dir) = start_gateway(false);
    let auth = basic(USER, PASS);
    // Newest live message first...
    gw.on_sms_inbound("+15550000001", "newest", None, None, None, 1_700_000_300_000);
    // ...then older messages inserted later (inbox backfill after the
    // gateway was off / pending queue drained on start).
    gw.on_sms_inbound("+15550000002", "middle", None, None, None, 1_700_000_200_000);
    gw.on_sms_inbound("+15550000003", "oldest", None, None, None, 1_700_000_100_000);

    // Listing is newest-first by SMS timestamp, regardless of insert order.
    let (code, v) = request(port, "GET", "/api/v1/messages", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 3);
    let bodies: Vec<&str> = v["messages"].as_array().unwrap().iter()
        .map(|m| m["body"].as_str().unwrap()).collect();
    assert_eq!(bodies, vec!["newest", "middle", "oldest"]);

    // `before` retrieves only messages older than a timestamp.
    let (code, v) = request(port, "GET", "/api/v1/messages?before=1700000250000", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 2);
    let bodies: Vec<&str> = v["messages"].as_array().unwrap().iter()
        .map(|m| m["body"].as_str().unwrap()).collect();
    assert_eq!(bodies, vec!["middle", "oldest"]);

    // Offset paging reaches the oldest backfilled message.
    let (code, v) = request(port, "GET", "/api/v1/messages?limit=1&offset=2", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 3);
    assert_eq!(v["messages"][0]["body"], "oldest");

    // Backfilled messages persist across a gateway restart.
    gw.stop();
    std::thread::sleep(Duration::from_millis(200));
    let port2 = free_port();
    let cfg = CoreConfig {
        device_name: "test-gateway".to_string(),
        port: port2,
        username: USER.to_string(),
        password: PASS.to_string(),
        token: TOKEN.to_string(),
        interfaces: vec![NetInterface {
            name: "lo".to_string(),
            kind: "loopback".to_string(),
            addresses: vec!["127.0.0.1".to_string()],
            is_active: true,
            is_vpn: false,
            api_enabled: true,
            discovery_enabled: false,
        }],
        tls_enabled: false,
        data_dir: dir.to_string_lossy().into_owned(),
        ..Default::default()
    };
    let gw2 = Gateway::new(cfg, dir.clone());
    gw2.start().expect("restart");
    for _ in 0..50 {
        if TcpStream::connect(("127.0.0.1", port2)).is_ok() {
            break;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    let (code, v) = request(port2, "GET", "/api/v1/messages?limit=2&offset=1", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 3);
    assert_eq!(v["messages"][0]["body"], "middle");
    assert_eq!(v["messages"][1]["body"], "oldest");
    gw2.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn sse_stream_reports_new_messages() {
    let (gw, port, dir) = start_gateway(false);
    let mut s = TcpStream::connect(("127.0.0.1", port)).expect("connect sse");
    s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    let req = format!(
        "GET /api/v1/messages/stream HTTP/1.1\r\nhost: 127.0.0.1\r\nauthorization: {}\r\nconnection: close\r\n\r\n",
        basic(USER, PASS)
    );
    s.write_all(req.as_bytes()).unwrap();

    // Inject after connecting; expect a message_created event frame.
    let gw_clone_ts = std::time::Instant::now();
    let _ = gw_clone_ts;
    std::thread::sleep(Duration::from_millis(300));
    gw.on_sms_inbound("+15551112222", "stream hello", None, None, None, 0);

    let mut acc = String::new();
    let mut buf = [0u8; 4096];
    let deadline = std::time::Instant::now() + Duration::from_secs(4);
    while std::time::Instant::now() < deadline && !acc.contains("stream hello") {
        match s.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => acc.push_str(&String::from_utf8_lossy(&buf[..n])),
            Err(_) => break,
        }
    }
    assert!(acc.contains("connected"), "SSE hello missing: {acc}");
    assert!(acc.contains("message_created"), "SSE event missing: {acc}");
    assert!(acc.contains("stream hello"), "SSE payload missing: {acc}");
    drop(s);
    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn credential_generation_and_hash_verify() {
    use smsgateway_core::store;
    let (u1, p1, t1) = store::generate_credentials();
    let (u2, p2, t2) = store::generate_credentials();
    assert_ne!(p1, p2);
    assert_ne!(t1, t2);
    assert!(u1.starts_with("user-") && u2.starts_with("user-"));
    assert!(p1.len() >= 24 && t1.len() >= 32);
    let salt = store::random_salt_hex();
    assert_eq!(store::hash_secret(&salt, &p1), store::hash_secret(&salt, &p1));
    assert_ne!(store::hash_secret(&salt, &p1), store::hash_secret(&salt, &p2));
}
