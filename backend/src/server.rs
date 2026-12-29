//! std-only HTTP/1.1 server: one thread per connection, explicit
//! per-interface listeners, optional rustls wrapping, SSE event stream.
//! No async runtime, no framework magic — every route is visible below.

use crate::gateway::{CallActionError, Gateway};
use crate::model::*;
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

const MAX_HEAD: usize = 32 * 1024;
const MAX_BODY: usize = 1024 * 1024;
const READ_TIMEOUT: Duration = Duration::from_secs(20);
const OPENAPI_JSON: &str = include_str!("../openapi.json");

pub fn sms_error_text(code: i64) -> &'static str {
    match code {
        -1 => "RESULT_OK",
        1 => "RESULT_ERROR_GENERIC_FAILURE",
        2 => "RESULT_ERROR_RADIO_OFF",
        3 => "RESULT_ERROR_NULL_PDU",
        4 => "RESULT_ERROR_NO_SERVICE",
        5 => "RESULT_ERROR_LIMIT_EXCEEDED",
        6 => "RESULT_ERROR_FD_LIMIT_EXCEEDED",
        8 => "RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED",
        9 => "RESULT_ERROR_SHORT_CODE_NOT_ALLOWED",
        16 => "RESULT_ERROR_SEND_FAILED",
        _ => "RESULT_ERROR_UNKNOWN",
    }
}

// ------------------------------------------------------------ connection IO

enum Conn {
    Plain(TcpStream),
    #[cfg(feature = "tls")]
    Tls(Box<TlsConn>),
}

#[cfg(feature = "tls")]
struct TlsConn {
    conn: rustls::server::ServerConnection,
    sock: TcpStream,
}

impl Read for Conn {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            Conn::Plain(s) => s.read(buf),
            #[cfg(feature = "tls")]
            Conn::Tls(t) => {
                let mut stream = rustls::Stream::new(&mut t.conn, &mut t.sock);
                stream.read(buf)
            }
        }
    }
}

impl Write for Conn {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            Conn::Plain(s) => s.write(buf),
            #[cfg(feature = "tls")]
            Conn::Tls(t) => {
                let mut stream = rustls::Stream::new(&mut t.conn, &mut t.sock);
                stream.write(buf)
            }
        }
    }
    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            Conn::Plain(s) => s.flush(),
            #[cfg(feature = "tls")]
            Conn::Tls(t) => {
                let mut stream = rustls::Stream::new(&mut t.conn, &mut t.sock);
                stream.flush()
            }
        }
    }
}

pub fn accept_loop(listener: TcpListener, gw: Gateway, stop: Arc<AtomicBool>) {
    while !stop.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((stream, peer)) => {
                let _ = stream.set_read_timeout(Some(READ_TIMEOUT));
                let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
                let _ = stream.set_nodelay(true);
                let inner = gw.inner.clone();
                inner.active_connections.fetch_add(1, Ordering::SeqCst);
                let gw2 = Gateway { inner: inner.clone() };
                let peer_ip = peer.ip().to_string();
                std::thread::spawn(move || {
                    handle_conn(stream, peer_ip, gw2);
                    inner.active_connections.fetch_sub(1, Ordering::SeqCst);
                });
            }
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                std::thread::sleep(Duration::from_millis(100));
            }
            Err(e) => {
                gw.store().warn("server", &format!("accept error: {e}"));
                std::thread::sleep(Duration::from_millis(100));
            }
        }
    }
}

fn handle_conn(stream: TcpStream, peer_ip: String, gw: Gateway) {
    let mut conn: Conn = {
        #[cfg(feature = "tls")]
        {
            match gw.tls_config() {
                Some(cfg) => match rustls::server::ServerConnection::new(cfg) {
                    Ok(c) => Conn::Tls(Box::new(TlsConn { conn: c, sock: stream })),
                    Err(_) => Conn::Plain(stream),
                },
                None => Conn::Plain(stream),
            }
        }
        #[cfg(not(feature = "tls"))]
        {
            Conn::Plain(stream)
        }
    };

    let req = match read_request(&mut conn) {
        Ok(Some(r)) => r,
        Ok(None) => return,
        Err(code) => {
            let _ = respond_json(&mut conn, code, &serde_json::json!({"error": "bad_request"}));
            return;
        }
    };

    gw.inner.last_api_ms.store(now_ms(), Ordering::SeqCst);
    gw.inner.api_requests.fetch_add(1, Ordering::SeqCst);

    // SSE stream (long-lived; handled separately after auth).
    if req.method == "GET" && (req.path == "/api/v1/messages/stream" || req.path == "/api/v1/events/stream" || req.path == "/api/v1/calls/stream") {
        if !gw.check_rate(&peer_ip) {
            let _ = respond_json(&mut conn, 429, &serde_json::json!({"error": "rate_limited"}));
            return;
        }
        match gw.check_auth(req.header("authorization")) {
            Some(actor) => {
                gw.record_auth_attempt(true, &peer_ip, &actor);
                gw.store().event("api_request", &format!("GET {} (SSE connect)", req.path), &peer_ip, &actor);
                handle_sse(&mut conn, &gw, &peer_ip);
            }
            None => {
                gw.record_auth_attempt(false, &peer_ip, "sse");
                let _ = respond_unauthorized(&mut conn);
            }
        }
        return;
    }

    let (status, payload) = route(&gw, &req, &peer_ip);
    let _ = respond_json(&mut conn, status, &payload);
}

// ------------------------------------------------------------ request parse

pub struct Request {
    method: String,
    path: String,
    query: HashMap<String, String>,
    headers: HashMap<String, String>,
    body: Vec<u8>,
}

impl Request {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers.get(name).map(|s| s.as_str())
    }
    fn q(&self, key: &str) -> Option<&str> {
        self.query.get(key).map(|s| s.as_str())
    }
    fn q_usize(&self, key: &str, default: usize) -> usize {
        self.q(key).and_then(|v| v.parse().ok()).unwrap_or(default)
    }
}

fn read_request(conn: &mut Conn) -> Result<Option<Request>, u16> {
    let mut buf: Vec<u8> = Vec::with_capacity(4096);
    let mut tmp = [0u8; 4096];
    let head_end = loop {
        if buf.len() > MAX_HEAD {
            return Err(431);
        }
        match conn.read(&mut tmp) {
            Ok(0) => return Ok(None),
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
            Err(_) => return Ok(None),
        }
        if let Some(pos) = find_subsequence(&buf, b"\r\n\r\n") {
            break pos;
        }
        if let Some(pos) = find_subsequence(&buf, b"\n\n") {
            break pos + 1; // treat \n\n like \r\n\r\n (head includes one \n)
        }
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
    let mut lines = head.lines();
    let first = lines.next().ok_or(400u16)?;
    let mut parts = first.split_whitespace();
    let method = parts.next().ok_or(400u16)?.to_string();
    let target = parts.next().ok_or(400u16)?.to_string();
    let mut headers: HashMap<String, String> = HashMap::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    let body_start = if buf.len() >= head_end + 4 && &buf[head_end..head_end + 4] == b"\r\n\r\n" {
        head_end + 4
    } else {
        head_end + 2
    };
    let content_length: usize = headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    if content_length > MAX_BODY {
        return Err(413);
    }
    let mut body: Vec<u8> = buf.into_iter().skip(body_start).collect();
    while body.len() < content_length {
        let mut t = [0u8; 8192];
        match conn.read(&mut t) {
            Ok(0) => break,
            Ok(n) => body.extend_from_slice(&t[..n]),
            Err(_) => break,
        }
    }
    body.truncate(content_length);

    let (path, qs) = match target.split_once('?') {
        Some((p, q)) => (p.to_string(), q.to_string()),
        None => (target.clone(), String::new()),
    };
    Ok(Some(Request {
        method,
        path: crate::util::percent_decode(&path),
        query: crate::util::parse_query(&qs),
        headers,
        body,
    }))
}

fn find_subsequence(hay: &[u8], needle: &[u8]) -> Option<usize> {
    hay.windows(needle.len()).position(|w| w == needle)
}

// ------------------------------------------------------------ responses

fn respond_json(conn: &mut Conn, status: u16, payload: &serde_json::Value) -> std::io::Result<()> {
    let body = payload.to_string();
    let reason = reason_phrase(status);
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n",
        body.len()
    );
    conn.write_all(head.as_bytes())?;
    conn.write_all(body.as_bytes())?;
    conn.flush()
}

fn respond_unauthorized(conn: &mut Conn) -> std::io::Result<()> {
    let body = serde_json::json!({"error": "unauthorized", "message": "Valid Basic credentials or Bearer token required"}).to_string();
    let head = format!(
        "HTTP/1.1 401 Unauthorized\r\ncontent-type: application/json\r\nwww-authenticate: Basic realm=\"smsgateway\"\r\ncontent-length: {}\r\nconnection: close\r\n\r\n",
        body.len()
    );
    conn.write_all(head.as_bytes())?;
    conn.write_all(body.as_bytes())?;
    conn.flush()
}

fn reason_phrase(code: u16) -> &'static str {
    match code {
        200 => "OK",
        201 => "Created",
        202 => "Accepted",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        405 => "Method Not Allowed",
        413 => "Payload Too Large",
        429 => "Too Many Requests",
        431 => "Request Header Fields Too Large",
        500 => "Internal Server Error",
        _ => "OK",
    }
}

fn err(status: u16, msg: &str) -> (u16, serde_json::Value) {
    (status, serde_json::json!({"error": msg}))
}

// ------------------------------------------------------------ routing

fn route(gw: &Gateway, req: &Request, peer_ip: &str) -> (u16, serde_json::Value) {
    let p = req.path.as_str();
    let cfg = gw.config();

    // Public endpoints (no sensitive data).
    if req.method == "GET" && (p == "/api/v1/health" || p == "/health") {
        return (200, serde_json::json!({
            "status": if gw.is_running() { "ok" } else { "stopped" },
            "service": "smsgateway",
            "version": API_VERSION,
            "device_name": cfg.device_name,
            "scheme": if cfg.tls_enabled { "https" } else { "http" },
            "auth_required": true,
        }));
    }
    if req.method == "GET" && p == "/" {
        return (200, serde_json::json!({
            "service": "smsgateway-local",
            "version": API_VERSION,
            "api_base": "/api/v1",
            "health": "/api/v1/health",
            "openapi": "/api/v1/openapi.json",
            "note": "All API endpoints except / require authentication. This gateway is fully local: no cloud, relay or telemetry.",
        }));
    }

    // Everything below requires auth. Rate limit first.
    if !gw.check_rate(peer_ip) {
        gw.store().event("rate_limited", &format!("{} {}", req.method, p), peer_ip, "");
        return err(429, "rate_limited");
    }
    let actor = match gw.check_auth(req.header("authorization")) {
        Some(a) => a,
        None => {
            gw.record_auth_attempt(false, peer_ip, &format!("{} {}", req.method, p));
            return (401, serde_json::json!({"error": "unauthorized", "message": "Valid Basic credentials or Bearer token required"}));
        }
    };
    gw.record_auth_attempt(true, peer_ip, &actor);
    gw.store().event("api_request", &format!("{} {}", req.method, p), peer_ip, &actor);

    match route_authed(gw, req, peer_ip, &actor) {
        Some(r) => r,
        None => err(404, "not_found"),
    }
}

fn route_authed(gw: &Gateway, req: &Request, peer_ip: &str, _actor: &str) -> Option<(u16, serde_json::Value)> {
    let p = req.path.as_str();
    let m = req.method.as_str();

    if m == "GET" && p == "/api/v1/status" {
        return Some((200, gw.status_json()));
    }
    if m == "GET" && p == "/api/v1/interfaces" {
        let cfg = gw.config();
        return Some((200, serde_json::json!({"interfaces": cfg.interfaces, "listeners": gw.status_json()["listeners"]})));
    }
    if m == "GET" && p == "/api/v1/config" {
        return Some((200, gw.config_json_redacted()));
    }
    if m == "GET" && p == "/api/v1/tls-cert" {
        // Lets an authenticated client bootstrap trust (TOFU/pinning): the
        // self-signed certificate PEM + its SHA-256 fingerprint. Auth required.
        let fp = gw.status_json()["tls_fingerprint_sha256"].as_str().unwrap_or("").to_string();
        let pem = match gw.inner.data_dir.join("tls/cert.pem").canonicalize() {
            Ok(path) => std::fs::read_to_string(path).unwrap_or_default(),
            Err(_) => String::new(),
        };
        return Some((200, serde_json::json!({"cert_pem": pem, "fingerprint_sha256": fp})));
    }
    if m == "GET" && p == "/api/v1/sim" {
        return Some((200, serde_json::json!({"sims": gw.sims(), "count": gw.sims().len()})));
    }
    if m == "GET" && (p == "/api/v1/openapi.json" || p == "/openapi.json") {
        // Served as raw JSON via direct write would need special-casing in
        // handle_conn; here return parsed value (equivalent bytes).
        let v: serde_json::Value = serde_json::from_str(OPENAPI_JSON).unwrap_or(serde_json::json!({}));
        return Some((200, v));
    }
    if m == "GET" && p == "/api/v1/diagnostics" {
        let (events, _) = gw.store().list_events(50, 0, None, None);
        let st = gw.status_json();
        return Some((200, serde_json::json!({
            "status": st["running"],
            "listeners": st["listeners"],
            "tls_fingerprint_sha256": st["tls_fingerprint_sha256"],
            "auth": st["auth"],
            "counts": st["counts"],
            "telephony": st["telephony"],
            "last_received_sms_ms": st["last_received_sms_ms"],
            "last_api_request_ms": st["last_api_request_ms"],
            "last_auth_attempt_ms": st["last_auth_attempt_ms"],
            "last_network_change_ms": st["last_network_change_ms"],
            "active_connections": st["active_connections"],
            "recent_events": events,
            "log_tail": gw.store().logger.tail(50),
            "offline_mode": true,
        })));
    }

    // ---- calls collection
    if m == "GET" && p == "/api/v1/calls" {
        let limit = req.q_usize("limit", 50);
        let offset = req.q_usize("offset", 0);
        let peer = req.q("peer").or_else(|| req.q("number")).or_else(|| req.q("sender"));
        let direction = req.q("direction").and_then(|d| match d {
            "in" | "incoming" => Some(CallDirection::In),
            "out" | "outgoing" => Some(CallDirection::Out),
            _ => None,
        });
        let state = req.q("state").or_else(|| req.q("status")).and_then(CallState::parse);
        let sim_slot = req.q("sim").or_else(|| req.q("simSlot")).and_then(|v| v.parse().ok());
        let since = req.q("since").and_then(|v| v.parse().ok());
        let before = req.q("before").and_then(|v| v.parse().ok());
        let (calls, total) = gw.store().list_calls(limit, offset, peer, direction, state, sim_slot, since, before);
        return Some((200, serde_json::json!({"calls": calls, "total": total, "limit": limit, "offset": offset})));
    }

    if m == "POST" && p == "/api/v1/calls" {
        let v: serde_json::Value = match serde_json::from_slice(&req.body) {
            Ok(v) => v,
            Err(_) => return Some(err(400, "invalid_json")),
        };
        let to = v.get("to").or_else(|| v.get("destination")).or_else(|| v.get("number"))
            .and_then(|x| x.as_str()).unwrap_or("");
        let sim_slot = v.get("simSlot").or_else(|| v.get("sim_slot")).or_else(|| v.get("sim"))
            .and_then(|x| x.as_i64());
        match gw.queue_call(to, sim_slot) {
            Ok(call) => {
                gw.store().event(
                    "call_requested",
                    &format!("id={} to={} sim={:?}", call.id, call.peer, call.sim_slot),
                    peer_ip,
                    _actor,
                );
                return Some((202, serde_json::json!({
                    "id": call.id,
                    "status": call.state.as_str(),
                    "to": call.peer,
                    "direction": call.direction,
                    "sim_slot": call.sim_slot,
                    "subscription_id": call.subscription_id,
                    "timestamp_ms": call.timestamp_ms,
                })));
            }
            Err(e) => return Some(err(400, &e)),
        }
    }

    // ---- call commands (queue inspection; Android polls via JNI)
    if m == "GET" && p == "/api/v1/calls/commands" {
        let limit = req.q_usize("limit", 50);
        let offset = req.q_usize("offset", 0);
        let (cmds, total) = gw.store().list_call_commands(limit, offset, req.q("callId").or_else(|| req.q("call_id")));
        return Some((200, serde_json::json!({"commands": cmds, "total": total, "limit": limit, "offset": offset})));
    }
    if p.starts_with("/api/v1/calls/commands/") && m == "GET" {
        let id = &p["/api/v1/calls/commands/".len()..];
        return match gw.store().get_call_command(id) {
            Some(cmd) => Some((200, serde_json::json!(cmd))),
            None => Some(err(404, "command_not_found")),
        };
    }

    // ---- dev simulation of an inbound call (ringing)
    if m == "POST" && p == "/api/v1/dev/inject-call" {
        if !gw.config().simulate {
            return Some(err(404, "not_found"));
        }
        let v: serde_json::Value = match serde_json::from_slice(&req.body) {
            Ok(v) => v,
            Err(_) => return Some(err(400, "invalid_json")),
        };
        let from = v.get("from").or_else(|| v.get("peer")).or_else(|| v.get("number"))
            .and_then(|x| x.as_str()).unwrap_or("+10000000000");
        let sim_slot = v.get("simSlot").or_else(|| v.get("sim_slot")).or_else(|| v.get("sim"))
            .and_then(|x| x.as_i64());
        let call = gw.dev_inject_call(from, sim_slot);
        return Some((201, serde_json::json!({"id": call.id, "status": call.state.as_str(), "from": call.peer})));
    }

    // ---- /calls/{id}...
    if p.starts_with("/api/v1/calls/") {
        let rest = &p["/api/v1/calls/".len()..];
        let mut seg = rest.split('/');
        let id = seg.next().unwrap_or("");
        let action = seg.next().unwrap_or("");
        if id.is_empty() || id == "commands" {
            return Some(err(404, "not_found"));
        }
        if m == "GET" && action.is_empty() {
            return match gw.store().get_call(id) {
                Some(call) => Some((200, serde_json::json!(call))),
                None => Some(err(404, "call_not_found")),
            };
        }
        if m == "POST" && !action.is_empty() {
            let mut arg = String::new();
            match action {
                "answer" | "reject" | "hangup" | "hold" | "unhold" | "mute" | "unmute" => {}
                "route" => {
                    let v: serde_json::Value = serde_json::from_slice(&req.body).unwrap_or(serde_json::json!({}));
                    arg = v
                        .get("route")
                        .or_else(|| v.get("arg"))
                        .and_then(|x| x.as_str())
                        .unwrap_or("")
                        .to_string();
                    if !matches!(arg.as_str(), "earpiece" | "speaker" | "bluetooth" | "wired") {
                        return Some(err(400, "invalid_route"));
                    }
                }
                "dtmf" => {
                    let v: serde_json::Value = serde_json::from_slice(&req.body).unwrap_or(serde_json::json!({}));
                    arg = v
                        .get("digits")
                        .or_else(|| v.get("arg"))
                        .and_then(|x| x.as_str())
                        .unwrap_or("")
                        .to_string();
                    if arg.is_empty()
                        || arg.len() > 32
                        || !arg.chars().all(|c| c.is_ascii_digit() || c == '*' || c == '#')
                    {
                        return Some(err(400, "invalid_dtmf"));
                    }
                }
                _ => return Some(err(404, "not_found")),
            }
            return match gw.call_action(id, action, &arg) {
                Ok(cmd) => Some((202, serde_json::json!({
                    "id": cmd.id,
                    "call_id": cmd.call_id,
                    "action": cmd.action,
                    "state": cmd.state,
                    "created_at_ms": cmd.created_at_ms,
                }))),
                Err(CallActionError::NotFound) => Some(err(404, "call_not_found")),
                Err(CallActionError::Conflict(code)) => Some(err(409, code)),
                Err(CallActionError::BadRequest(code)) => Some(err(400, code)),
            };
        }
        return Some(err(404, "not_found"));
    }

    // ---- messages collection
    if m == "GET" && p == "/api/v1/messages" {
        let limit = req.q_usize("limit", 50);
        let offset = req.q_usize("offset", 0);
        let sender = req.q("sender").or_else(|| req.q("peer"));
        let direction = req.q("direction").and_then(|d| match d {
            "in" | "incoming" => Some(Direction::In),
            "out" | "outgoing" => Some(Direction::Out),
            _ => None,
        });
        let status = req.q("status").and_then(MessageStatus::parse);
        let sim_slot = req.q("sim").and_then(|v| v.parse().ok());
        let since = req.q("since").and_then(|v| v.parse().ok());
        let before = req.q("before").and_then(|v| v.parse().ok());
        let (msgs, total) = gw.store().list_messages(limit, offset, sender, direction, status, sim_slot, since, before);
        return Some((200, serde_json::json!({"messages": msgs, "total": total, "limit": limit, "offset": offset})));
    }

    if m == "POST" && p == "/api/v1/messages/send" {
        let v: serde_json::Value = match serde_json::from_slice(&req.body) {
            Ok(v) => v,
            Err(_) => return Some(err(400, "invalid_json")),
        };
        let to = v.get("to").or_else(|| v.get("destination")).or_else(|| v.get("number"))
            .and_then(|x| x.as_str()).unwrap_or("");
        let body = v.get("body").or_else(|| v.get("message")).or_else(|| v.get("text"))
            .and_then(|x| x.as_str()).unwrap_or("");
        if !crate::util::validate_phone_number(to) {
            return Some(err(400, "invalid_destination"));
        }
        if body.is_empty() || body.chars().count() > 16_000 {
            return Some(err(400, "invalid_body"));
        }
        let sim_slot = v.get("simSlot").or_else(|| v.get("sim_slot")).or_else(|| v.get("sim"))
            .and_then(|x| x.as_i64());
        match gw.queue_outbound(to, body, sim_slot) {
            Ok(msg) => {
                gw.store().event("sms_send_requested", &format!("id={} to={} sim={:?} len={}", msg.id, to, msg.sim_slot, body.chars().count()), peer_ip, _actor);
                return Some((202, serde_json::json!({
                    "id": msg.id, "status": msg.status.as_str(), "to": to,
                    "sim_slot": msg.sim_slot, "segments": msg.segments,
                    "timestamp_ms": msg.timestamp_ms,
                })));
            }
            Err(e) => return Some(err(400, &e)),
        }
    }

    if m == "GET" && p == "/api/v1/events" {
        let limit = req.q_usize("limit", 50);
        let offset = req.q_usize("offset", 0);
        let since = req.q("since").and_then(|v| v.parse().ok());
        let kind = req.q("type");
        let (evs, total) = gw.store().list_events(limit, offset, since, kind);
        return Some((200, serde_json::json!({"events": evs, "total": total, "limit": limit, "offset": offset})));
    }

    // ---- dev simulation (runtime-flagged; never set on production Android)
    if m == "POST" && p == "/api/v1/dev/inject-sms" {
        if !gw.config().simulate {
            return Some(err(404, "not_found"));
        }
        let v: serde_json::Value = match serde_json::from_slice(&req.body) {
            Ok(v) => v,
            Err(_) => return Some(err(400, "invalid_json")),
        };
        let from = v.get("from").or_else(|| v.get("sender")).and_then(|x| x.as_str()).unwrap_or("+10000000000");
        let body = v.get("body").or_else(|| v.get("message")).and_then(|x| x.as_str()).unwrap_or("");
        let sim_slot = v.get("simSlot").or_else(|| v.get("sim")).and_then(|x| x.as_i64());
        let id = gw.on_sms_inbound(from, body, sim_slot, None, None, now_ms());
        return Some((201, serde_json::json!({"id": id, "status": "received"})));
    }

    // ---- /messages/{id}...
    if p.starts_with("/api/v1/messages/") {
        let rest = &p["/api/v1/messages/".len()..];
        let mut seg = rest.split('/');
        let id = seg.next().unwrap_or("");
        let action = seg.next().unwrap_or("");
        if id.is_empty() {
            return Some(err(404, "not_found"));
        }
        if m == "GET" && action.is_empty() {
            return match gw.store().get_message(id) {
                Some(msg) => Some((200, serde_json::json!(msg))),
                None => Some(err(404, "message_not_found")),
            };
        }
        if m == "GET" && action == "status" {
            return match gw.store().get_message(id) {
                Some(msg) => Some((200, serde_json::json!({
                    "id": msg.id,
                    "status": msg.status.as_str(),
                    "sent_result_code": msg.sent_result_code,
                    "delivery_result_code": msg.delivery_result_code,
                    "error": msg.error,
                    "updated_at_ms": msg.updated_at_ms,
                }))),
                None => Some(err(404, "message_not_found")),
            };
        }
        if m == "POST" && action == "read" {
            match gw.store().update_message(id, |msg| {
                if msg.direction == Direction::In {
                    msg.status = MessageStatus::Read;
                }
            }) {
                Some(msg) => {
                    gw.bump();
                    return Some((200, serde_json::json!({"id": msg.id, "status": msg.status.as_str()})));
                }
                None => return Some(err(404, "message_not_found")),
            }
        }
        return Some(err(404, "not_found"));
    }

    None
}

// ------------------------------------------------------------ SSE stream

fn write_chunked(conn: &mut Conn, payload: &[u8]) -> std::io::Result<()> {
    write!(conn, "{:x}\r\n", payload.len())?;
    conn.write_all(payload)?;
    conn.write_all(b"\r\n")?;
    conn.flush()
}

fn handle_sse(conn: &mut Conn, gw: &Gateway, _peer_ip: &str) {
    let head = "HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\ncache-control: no-cache\r\ntransfer-encoding: chunked\r\nconnection: keep-alive\r\n\r\n";
    if conn.write_all(head.as_bytes()).is_err() {
        return;
    }
    let _ = conn.flush();
    let mut last_seq: u64 = gw.store().list_events(1, 0, None, None).0.first().map(|e| e.seq).unwrap_or(0);
    let hello = format!(
        "data: {}\n\n",
        serde_json::json!({"type": "connected", "version": gw.version(), "ts_ms": now_ms()})
    );
    if write_chunked(conn, hello.as_bytes()).is_err() {
        return;
    }
    let mut last_heartbeat = std::time::Instant::now();
    loop {
        let stop = gw.inner.server_stop.read().unwrap().clone();
        if let Some(s) = stop {
            if s.load(Ordering::SeqCst) {
                break;
            }
        }
        let (mut evs, _) = gw.store().list_events(100, 0, None, None);
        evs.retain(|e| e.seq > last_seq);
        evs.reverse();
        let mut failed = false;
        for e in &evs {
            last_seq = e.seq;
            let mut payload = serde_json::json!({"type": "event", "event": e});
            // Attach the full message for message_created events.
            if e.event_type == "message_created" {
                if let Some(id) = e.detail.split("id=").nth(1).map(|s| s.split_whitespace().next().unwrap_or("")) {
                    if let Some(msg) = gw.store().get_message(id) {
                        payload["message"] = serde_json::json!(msg);
                    }
                }
            }
            // Attach the full call for call_created / call_updated events.
            if e.event_type == "call_created" || e.event_type == "call_updated" {
                if let Some(id) = e.detail.split("id=").nth(1).map(|s| s.split_whitespace().next().unwrap_or("")) {
                    if let Some(call) = gw.store().get_call(id) {
                        payload["call"] = serde_json::json!(call);
                    }
                }
            }
            let line = format!("data: {payload}\n\n");
            if write_chunked(conn, line.as_bytes()).is_err() {
                failed = true;
                break;
            }
        }
        if failed {
            break;
        }
        if last_heartbeat.elapsed() >= Duration::from_secs(15) {
            if write_chunked(conn, b": heartbeat\n\n").is_err() {
                break;
            }
            last_heartbeat = std::time::Instant::now();
        }
        std::thread::sleep(Duration::from_millis(250));
    }
    let _ = write_chunked(conn, b"0\r\n\r\n");
}
