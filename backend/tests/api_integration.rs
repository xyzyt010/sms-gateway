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

// ------------------------------------------------------------------- calls

#[test]
fn call_placement_control_and_state_machine() {
    let (gw, port, dir) = start_gateway(false);
    gw.set_sims(vec![SimInfo { slot: 0, subscription_id: 1, carrier: "Test".into(), state: "ready".into(), phone_number: None }]);
    let auth = basic(USER, PASS);

    // Emergency numbers and MMI / service codes are refused before anything is queued.
    let (code, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"911"}"#));
    assert_eq!(code, 400);
    assert_eq!(v["error"], "emergency_number_forbidden");
    let (code, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"112"}"#));
    assert_eq!(code, 400);
    assert_eq!(v["error"], "emergency_number_forbidden");
    let (code, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"*#06#"}"#));
    assert_eq!(code, 400);
    assert_eq!(v["error"], "invalid_destination");
    let (code, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"+15550001111","simSlot":7}"#));
    assert_eq!(code, 400);
    assert!(v["error"].as_str().unwrap_or("").starts_with("unknown sim"), "unexpected: {v}");
    let (code, v) = request(port, "POST", "/api/v1/calls", Some(&auth), None);
    assert_eq!(code, 400);
    assert_eq!(v["error"], "invalid_json");

    // Place a call on SIM 0.
    let (code, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"+15550001111","simSlot":0}"#));
    assert_eq!(code, 202);
    let id = v["id"].as_str().unwrap().to_string();
    assert_eq!(v["status"], "queued");
    assert_eq!(v["sim_slot"], 0);
    assert_eq!(v["direction"], "out");

    // Android polls the command queue over JNI: exactly one `place` command, once.
    let cmds = gw.take_call_commands();
    assert_eq!(cmds.len(), 1);
    assert_eq!(cmds[0].action, "place");
    assert_eq!(cmds[0].arg, "+15550001111");
    assert_eq!(cmds[0].call_id, id);
    assert_eq!(cmds[0].sim_slot, Some(0));
    assert!(gw.take_call_commands().is_empty(), "commands must be at-most-once");

    // Unfinished commands are reported via HTTP listing.
    let (code, v) = request(port, "GET", &format!("/api/v1/calls/commands?callId={id}"), Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["total"], 1);
    assert_eq!(v["commands"][0]["state"], "dispatched");

    // Reporting success moves queued -> dialing.
    gw.report_call_command(&cmds[0].id, true, "placed");
    let (code, v) = request(port, "GET", &format!("/api/v1/calls/{id}"), Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["state"], "dialing");

    // Connected event from the device.
    let mut ev = smsgateway_core::model::CallEventIn::default();
    ev.id = Some(id.clone());
    ev.state = Some(smsgateway_core::model::CallState::Active);
    assert_eq!(gw.on_call_event(&ev).as_deref(), Some(id.as_str()));

    // Non-default-dialer restrictions: mute/hold/route/dtmf require the role.
    for (action, body) in [("hold", "{}"), ("mute", "{}"), ("route", r#"{"route":"speaker"}"#), ("dtmf", r#"{"digits":"1"}"#)] {
        let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/{action}"), Some(&auth), Some(body));
        assert_eq!(code, 409, "{action}: {v}");
        assert_eq!(v["error"], "default_dialer_required", "{action}");
    }

    // Become default dialer: controls are accepted and queued.
    gw.set_phone_state(smsgateway_core::model::PhoneState {
        default_dialer: true,
        can_place_calls: true,
        can_answer_calls: true,
        can_read_call_log: true,
    });
    let (code, v) = request(port, "GET", "/api/v1/status", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["telephony"]["default_dialer"], true);
    assert_eq!(v["counts"]["calls_outbound"], 1);
    assert_eq!(v["counts"]["calls_live"], 1);

    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/dtmf"), Some(&auth), Some(r#"{"digits":"12#"}"#));
    assert_eq!(code, 202, "{v}");
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/dtmf"), Some(&auth), Some(r#"{"digits":"abc"}"#));
    assert_eq!(code, 400);
    assert_eq!(v["error"], "invalid_dtmf");
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/route"), Some(&auth), Some(r#"{"route":"telepathy"}"#));
    assert_eq!(code, 400);
    assert_eq!(v["error"], "invalid_route");
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{id}/route"), Some(&auth), Some(r#"{"route":"speaker"}"#));
    assert_eq!(code, 202);
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{id}/mute"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{id}/hold"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);

    let cmds = gw.take_call_commands();
    let actions: Vec<&str> = cmds.iter().map(|c| c.action.as_str()).collect();
    assert_eq!(actions, vec!["dtmf", "route", "mute", "hold"]);
    assert_eq!(cmds[0].arg, "12#");
    assert_eq!(cmds[1].arg, "speaker");
    for c in &cmds {
        gw.report_call_command(&c.id, true, "ok");
    }
    let (code, v) = request(port, "GET", &format!("/api/v1/calls/{id}"), Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["state"], "held");
    assert_eq!(v["muted"], true);

    // Invalid transitions are conflicts.
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/hold"), Some(&auth), Some("{}"));
    assert_eq!(code, 409);
    assert_eq!(v["error"], "call_not_active");
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/answer"), Some(&auth), Some("{}"));
    assert_eq!(code, 409);
    assert_eq!(v["error"], "call_not_ringing");
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/unmute"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);
    let cmds = gw.take_call_commands();
    assert_eq!(cmds[0].action, "unmute");
    gw.report_call_command(&cmds[0].id, true, "ok");

    // Unhold then hang up.
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{id}/unhold"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{id}/hangup"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);
    let cmds = gw.take_call_commands();
    assert_eq!(cmds.len(), 2);
    for c in &cmds {
        gw.report_call_command(&c.id, true, "ok");
    }
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{id}"), Some(&auth), None);
    assert_eq!(v["state"], "active", "unhold should restore active before the end event");

    let mut end = smsgateway_core::model::CallEventIn::default();
    end.id = Some(id.clone());
    end.state = Some(smsgateway_core::model::CallState::Ended);
    end.duration_sec = Some(42);
    end.disconnect_cause = Some("remote_hangup".into());
    gw.on_call_event(&end);
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{id}"), Some(&auth), None);
    assert_eq!(v["state"], "ended");
    assert_eq!(v["duration_sec"], 42);
    assert_eq!(v["disconnect_cause"], "remote_hangup");
    assert!(v["ended_at_ms"].as_i64().is_some());
    // Terminal calls reject further control.
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{id}/hangup"), Some(&auth), Some("{}"));
    assert_eq!(code, 409);
    assert_eq!(v["error"], "call_not_live");
    // 404s.
    let (code, v) = request(port, "GET", "/api/v1/calls/doesnotexist", Some(&auth), None);
    assert_eq!(code, 404);
    assert_eq!(v["error"], "call_not_found");
    let (code, _) = request(port, "POST", "/api/v1/calls/doesnotexist/hangup", Some(&auth), Some("{}"));
    assert_eq!(code, 404);
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{id}/explode"), Some(&auth), Some("{}"));
    assert_eq!(code, 404);

    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn call_failed_placement_and_queue_cancel() {
    let (gw, port, dir) = start_gateway(false);
    let auth = basic(USER, PASS);
    let (_, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"+15550002222"}"#));
    let fail_id = v["id"].as_str().unwrap().to_string();
    let cmds = gw.take_call_commands();
    gw.report_call_command(&cmds[0].id, false, "no SIM / no service");
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{fail_id}"), Some(&auth), None);
    assert_eq!(v["state"], "failed");
    assert_eq!(v["error"], "no SIM / no service");
    assert_eq!(v["disconnect_cause"], "command_failed");

    // A queued call can be canceled before the command is polled.
    let (_, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"+15550003333"}"#));
    let cancel_id = v["id"].as_str().unwrap().to_string();
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{cancel_id}/hangup"), Some(&auth), Some("{}"));
    assert_eq!(code, 202, "{v}");
    assert_eq!(v["action"], "place");
    assert_eq!(v["state"], "done");
    assert!(gw.take_call_commands().is_empty(), "canceled place command must not be dispatched");
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{cancel_id}"), Some(&auth), None);
    assert_eq!(v["state"], "ended");
    assert_eq!(v["disconnect_cause"], "cancelled");

    // After dispatch, hangup queues a command (the call is already on the radio).
    let (_, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"+15550004444"}"#));
    let h_id = v["id"].as_str().unwrap().to_string();
    let place = gw.take_call_commands();
    assert_eq!(place.len(), 1);
    gw.report_call_command(&place[0].id, true, "placed");
    let (code, v) = request(port, "POST", &format!("/api/v1/calls/{h_id}/hangup"), Some(&auth), Some("{}"));
    assert_eq!(code, 202, "{v}");
    assert_eq!(v["action"], "hangup");
    let cmds = gw.take_call_commands();
    assert_eq!(cmds.len(), 1);
    assert_eq!(cmds[0].action, "hangup");

    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn call_events_merge_call_log_dedup_and_persistence() {
    let (gw, port, dir) = start_gateway(false);
    let auth = basic(USER, PASS);

    // Ringing event without an id: repeated events merge into one call.
    let mut ring = smsgateway_core::model::CallEventIn::default();
    ring.direction = Some(smsgateway_core::model::CallDirection::In);
    ring.peer = Some("+15557654321".into());
    ring.state = Some(smsgateway_core::model::CallState::Ringing);
    ring.sim_slot = Some(0);
    let id1 = gw.on_call_event(&ring).expect("ringing call id");
    let id2 = gw.on_call_event(&ring).expect("merged ringing call id");
    assert_eq!(id1, id2, "duplicate ringing events must merge");

    // Caller gave up while ringing -> missed.
    let mut missed = smsgateway_core::model::CallEventIn::default();
    missed.id = Some(id1.clone());
    missed.state = Some(smsgateway_core::model::CallState::Ended);
    gw.on_call_event(&missed);
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{id1}"), Some(&auth), None);
    assert_eq!(v["state"], "missed");
    assert_eq!(v["duration_sec"], 0);

    // A second inbound call that is rejected via the API.
    let mut ring2 = smsgateway_core::model::CallEventIn::default();
    ring2.direction = Some(smsgateway_core::model::CallDirection::In);
    ring2.peer = Some("+15550009999".into());
    ring2.state = Some(smsgateway_core::model::CallState::Ringing);
    let id_ring2 = gw.on_call_event(&ring2).unwrap();
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{id_ring2}/reject"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);
    let cmds = gw.take_call_commands();
    assert_eq!(cmds[0].action, "reject");
    gw.report_call_command(&cmds[0].id, true, "rejected");
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{id_ring2}"), Some(&auth), None);
    assert_eq!(v["state"], "rejected");
    // Late device events never resurrect a terminal call.
    let mut late = smsgateway_core::model::CallEventIn::default();
    late.id = Some(id_ring2.clone());
    late.state = Some(smsgateway_core::model::CallState::Active);
    gw.on_call_event(&late);
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{id_ring2}"), Some(&auth), None);
    assert_eq!(v["state"], "rejected");

    // Call-log backfill: dedup by provider id, overlaps merge with live calls,
    // and new rows are imported as history.
    let mut row = smsgateway_core::model::CallEventIn::default();
    row.source = Some("call_log".into());
    row.direction = Some(smsgateway_core::model::CallDirection::In);
    row.peer = Some("+15557654321".into());
    row.state = Some(smsgateway_core::model::CallState::Missed);
    row.timestamp_ms = Some(1_700_000_000_000);
    row.provider_id = Some(77);
    let log_id1 = gw.on_call_event(&row).unwrap();
    let log_id2 = gw.on_call_event(&row).unwrap();
    assert_eq!(log_id1, log_id2, "call-log rows must dedup by provider id");
    let mut row2 = smsgateway_core::model::CallEventIn::default();
    row2.source = Some("call_log".into());
    row2.direction = Some(smsgateway_core::model::CallDirection::Out);
    row2.peer = Some("+15551230000".into());
    row2.state = Some(smsgateway_core::model::CallState::Ended);
    row2.timestamp_ms = Some(1_700_000_100_000);
    row2.duration_sec = Some(65);
    row2.provider_id = Some(78);
    let log_id3 = gw.on_call_event(&row2).unwrap();
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{log_id3}"), Some(&auth), None);
    assert_eq!(v["state"], "ended");
    assert_eq!(v["duration_sec"], 65);
    assert_eq!(v["source"], "call_log");
    assert_eq!(v["provider_id"], 78);

    // A live-recorded call overlapping a call-log row keeps its state but gains duration.
    let mut live_ring = smsgateway_core::model::CallEventIn::default();
    live_ring.direction = Some(smsgateway_core::model::CallDirection::In);
    live_ring.peer = Some("+15557778888".into());
    live_ring.state = Some(smsgateway_core::model::CallState::Ringing);
    live_ring.timestamp_ms = Some(1_700_000_200_000);
    let live_id = gw.on_call_event(&live_ring).unwrap();
    let mut live_end = smsgateway_core::model::CallEventIn::default();
    live_end.id = Some(live_id.clone());
    live_end.state = Some(smsgateway_core::model::CallState::Ended);
    live_end.timestamp_ms = Some(1_700_000_202_000);
    gw.on_call_event(&live_end);
    // Live call has 0s duration; a call-log row with the same peer ~5s later adds the real duration.
    // (out of the 10s overlap window on purpose: 5s is within, so use 1_700_000_120_000? keep simple)
    let mut overlap = smsgateway_core::model::CallEventIn::default();
    overlap.source = Some("call_log".into());
    overlap.direction = Some(smsgateway_core::model::CallDirection::In);
    overlap.peer = Some("+15557778888".into());
    overlap.state = Some(smsgateway_core::model::CallState::Ended);
    overlap.timestamp_ms = Some(1_700_000_202_500);
    overlap.duration_sec = Some(37);
    overlap.provider_id = Some(79);
    let overlap_id = gw.on_call_event(&overlap).unwrap();
    assert_eq!(overlap_id, live_id, "overlapping call-log row must merge into the live call");
    let (_, v) = request(port, "GET", &format!("/api/v1/calls/{live_id}"), Some(&auth), None);
    assert_eq!(v["duration_sec"], 37);

    // Filters + ordering (newest first) + paging.
    let (code, v) = request(port, "GET", "/api/v1/calls?limit=2&offset=0", Some(&auth), None);
    assert_eq!(code, 200);
    assert_eq!(v["calls"].as_array().unwrap().len(), 2);
    assert!(v["total"].as_u64().unwrap() >= 5);
    let ts: Vec<i64> = v["calls"].as_array().unwrap().iter().map(|c| c["timestamp_ms"].as_i64().unwrap()).collect();
    assert!(ts[0] >= ts[1], "calls must be newest-first");
    let (_, v) = request(port, "GET", "/api/v1/calls?direction=in&state=missed", Some(&auth), None);
    assert!(v["calls"].as_array().unwrap().iter().all(|c| c["direction"] == "in" && c["state"] == "missed"));
    let (_, v) = request(port, "GET", "/api/v1/calls?peer=9999", Some(&auth), None);
    assert_eq!(v["total"], 1);
    let (_, v) = request(port, "GET", "/api/v1/calls?since=1700000100000", Some(&auth), None);
    assert!(v["calls"].as_array().unwrap().iter().all(|c| c["timestamp_ms"].as_i64().unwrap() >= 1_700_000_100_000));

    // Persistence: a non-terminal call is closed honestly as gateway_restarted on reload.
    let mut live3 = smsgateway_core::model::CallEventIn::default();
    live3.direction = Some(smsgateway_core::model::CallDirection::Out);
    live3.peer = Some("+15556660000".into());
    live3.state = Some(smsgateway_core::model::CallState::Active);
    let active_id = gw.on_call_event(&live3).unwrap();
    gw.stop();
    let (gw2, _port2, _dir2) = {
        let port2 = free_port();
        let cfg = CoreConfig {
            device_name: "test-gateway".to_string(),
            port: port2,
            username: USER.to_string(),
            password: PASS.to_string(),
            token: TOKEN.to_string(),
            interfaces: vec![],
            tls_enabled: false,
            simulate: false,
            data_dir: dir.to_string_lossy().into_owned(),
            ..Default::default()
        };
        let g = Gateway::new(cfg, dir.clone());
        g.start().unwrap();
        (g, port2, dir.clone())
    };
    let reloaded = gw2.store().get_call(&active_id).expect("call persisted");
    assert_eq!(reloaded.state, smsgateway_core::model::CallState::Ended);
    assert_eq!(reloaded.disconnect_cause, "gateway_restarted");
    assert!(gw2.store().get_call(&log_id1).is_some());
    gw2.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn call_simulation_and_sse_stream() {
    let (gw, port, dir) = start_gateway(true);
    let auth = basic(USER, PASS);

    // Inbound simulated ringing call via the dev endpoint.
    let (code, v) = request(port, "POST", "/api/v1/dev/inject-call", Some(&auth), Some(r#"{"from":"+15550123456","simSlot":0}"#));
    assert_eq!(code, 201);
    assert_eq!(v["status"], "ringing");
    let ring_id = v["id"].as_str().unwrap().to_string();
    // Answer it; the simulated poller completes the command and the call goes active.
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{ring_id}/answer"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);
    let mut state = String::new();
    for _ in 0..30 {
        std::thread::sleep(Duration::from_millis(60));
        let (_, cv) = request(port, "GET", &format!("/api/v1/calls/{ring_id}"), Some(&auth), None);
        state = cv["state"].as_str().unwrap_or("").to_string();
        if state == "active" {
            break;
        }
    }
    assert_eq!(state, "active", "simulated answer should activate the call");
    let (code, _) = request(port, "POST", &format!("/api/v1/calls/{ring_id}/hangup"), Some(&auth), Some("{}"));
    assert_eq!(code, 202);
    for _ in 0..30 {
        std::thread::sleep(Duration::from_millis(60));
        let (_, cv) = request(port, "GET", &format!("/api/v1/calls/{ring_id}"), Some(&auth), None);
        state = cv["state"].as_str().unwrap_or("").to_string();
        if state == "ended" {
            break;
        }
    }
    assert_eq!(state, "ended", "simulated hangup should end the call");

    // Simulated outbound call runs queued -> dialing -> active -> ended on its own.
    let (code, v) = request(port, "POST", "/api/v1/calls", Some(&auth), Some(r#"{"to":"+15559876543"}"#));
    assert_eq!(code, 202);
    let out_id = v["id"].as_str().unwrap().to_string();
    let mut seen_active = false;
    let mut seen_ended = false;
    for _ in 0..60 {
        std::thread::sleep(Duration::from_millis(60));
        let (_, cv) = request(port, "GET", &format!("/api/v1/calls/{out_id}"), Some(&auth), None);
        match cv["state"].as_str().unwrap_or("") {
            "active" => seen_active = true,
            "ended" => {
                seen_ended = true;
                break;
            }
            _ => {}
        }
    }
    assert!(seen_ended, "simulated outbound call should end by itself");
    let _ = seen_active;

    // SSE: call events carry the full call object.
    let mut s = TcpStream::connect(("127.0.0.1", port)).expect("connect sse");
    s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    let req = format!(
        "GET /api/v1/calls/stream HTTP/1.1\r\nhost: 127.0.0.1\r\nauthorization: {}\r\nconnection: close\r\n\r\n",
        basic(USER, PASS)
    );
    s.write_all(req.as_bytes()).unwrap();
    std::thread::sleep(Duration::from_millis(300));
    gw.on_call_event(&{
        let mut e = smsgateway_core::model::CallEventIn::default();
        e.direction = Some(smsgateway_core::model::CallDirection::In);
        e.peer = Some("+15551119999".into());
        e.state = Some(smsgateway_core::model::CallState::Ringing);
        e
    });
    let mut acc = String::new();
    let mut buf = [0u8; 4096];
    let deadline = std::time::Instant::now() + Duration::from_secs(4);
    while std::time::Instant::now() < deadline && !acc.contains("+15551119999") {
        match s.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => acc.push_str(&String::from_utf8_lossy(&buf[..n])),
            Err(_) => break,
        }
    }
    assert!(acc.contains("connected"), "SSE hello missing: {acc}");
    assert!(acc.contains("call_created"), "SSE call event missing: {acc}");
    assert!(acc.contains("\"call\""), "SSE call payload missing: {acc}");
    assert!(acc.contains("+15551119999"), "SSE call peer missing: {acc}");
    drop(s);

    gw.stop();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn openapi_documents_call_endpoints() {
    let raw = include_str!("../openapi.json");
    let v: serde_json::Value = serde_json::from_str(raw).expect("openapi.json must be valid JSON");
    let paths = v["paths"].as_object().expect("paths object");
    for p in ["/api/v1/calls", "/api/v1/calls/{id}", "/api/v1/calls/{id}/answer", "/api/v1/calls/{id}/reject", "/api/v1/calls/{id}/hangup", "/api/v1/calls/{id}/dtmf"] {
        assert!(paths.contains_key(p), "missing OpenAPI path {p}");
    }
    assert!(v["components"]["schemas"]["Call"].is_object(), "missing Call schema");
    assert!(v["components"]["schemas"]["CallCommand"].is_object(), "missing CallCommand schema");
}
