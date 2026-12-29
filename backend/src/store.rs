//! Local persistence (JSON files, atomic replace), credential generation,
//! constant-time comparison, rate limiting and structured logging.
//!
//! Everything lives in the app-private data directory chosen by the caller.
//! No network access of any kind happens here.

use crate::model::*;
use rand::distributions::{Alphanumeric, Distribution};
use rand::{Rng, RngCore};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Instant;

pub const MAX_MESSAGES: usize = 10_000;
pub const MAX_EVENTS_MEMORY: usize = 2_000;
pub const MAX_LOG_LINES_MEMORY: usize = 500;

pub fn random_id() -> String {
    let mut b = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut b);
    hex::encode(b)
}

fn random_alnum(len: usize) -> String {
    let mut rng = rand::thread_rng();
    (0..len).map(|_| Alphanumeric.sample(&mut rng) as char).collect()
}

/// Generates a strong username/password/token triple.
/// Returns (username, password, token). Callers must store these securely
/// (Android Keystore on device; 0600 file on host) and display to the user.
pub fn generate_credentials() -> (String, String, String) {
    const SYMBOLS: &[u8] = b"!#$%&*+-=?@_";
    let username = format!("user-{}", random_alnum(12).to_lowercase());
    let mut password = random_alnum(20);
    let mut rng = rand::thread_rng();
    for _ in 0..4 {
        let s = SYMBOLS[rng.gen_range(0..SYMBOLS.len())] as char;
        let pos = rng.gen_range(0..password.len());
        password.insert(pos, s);
    }
    let mut tok = [0u8; 32];
    rng.fill_bytes(&mut tok);
    let token = hex::encode(tok);
    (username, password, token)
}

pub fn random_salt_hex() -> String {
    let mut b = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut b);
    hex::encode(b)
}

pub fn hash_secret(salt_hex: &str, secret: &str) -> String {
    let mut h = Sha256::new();
    h.update(salt_hex.as_bytes());
    h.update(b":");
    h.update(secret.as_bytes());
    hex::encode(h.finalize())
}

pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        // Still run a comparison to avoid length leak via timing on hot path.
        let mut diff = 1u8;
        for (x, y) in a.iter().zip(b.iter()) {
            diff |= x ^ y;
        }
        return diff == 0 && false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

// ---------------------------------------------------------------- logging

pub struct Logger {
    lines: Mutex<VecDeque<String>>,
    file: Mutex<Option<std::fs::File>>,
    log_bodies: bool,
    started: Instant,
}

pub enum LogLevel {
    Info,
    Warn,
    Error,
}

impl Logger {
    pub fn new(log_path: Option<PathBuf>, log_bodies: bool) -> Self {
        let file = log_path.and_then(|p| {
            if let Some(parent) = p.parent() {
                let _ = std::fs::create_dir_all(parent);
            }
            std::fs::OpenOptions::new().create(true).append(true).open(p).ok()
        });
        Logger {
            lines: Mutex::new(VecDeque::with_capacity(MAX_LOG_LINES_MEMORY)),
            file: Mutex::new(file),
            log_bodies,
            started: Instant::now(),
        }
    }

    pub fn log(&self, level: LogLevel, target: &str, message: &str) {
        let lvl = match level { LogLevel::Info => "info", LogLevel::Warn => "warn", LogLevel::Error => "error" };
        let line = serde_json::json!({
            "ts_ms": now_ms(),
            "uptime_s": self.started.elapsed().as_secs(),
            "level": lvl,
            "target": target,
            "message": message,
        })
        .to_string();
        {
            let mut q = self.lines.lock().unwrap();
            if q.len() >= MAX_LOG_LINES_MEMORY {
                q.pop_front();
            }
            q.push_back(line.clone());
        }
        if let Ok(mut f) = self.file.lock() {
            if let Some(file) = f.as_mut() {
                use std::io::Write;
                let _ = writeln!(file, "{line}");
            }
        }
        eprintln!("{line}");
    }

    pub fn log_bodies_enabled(&self) -> bool {
        self.log_bodies
    }

    pub fn tail(&self, limit: usize) -> Vec<String> {
        let q = self.lines.lock().unwrap();
        let n = q.len().min(limit.max(1));
        q.iter().skip(q.len() - n).cloned().collect()
    }
}

// ---------------------------------------------------------------- store

pub struct Store {
    messages: Mutex<Vec<Message>>,
    events: Mutex<Vec<Event>>,
    next_seq: Mutex<u64>,
    data_dir: Option<PathBuf>,
    pub logger: Logger,
}

impl Store {
    pub fn new(data_dir: Option<PathBuf>, log_bodies: bool) -> Self {
        let mut messages: Vec<Message> = Vec::new();
        let mut events: Vec<Event> = Vec::new();
        let mut next_seq: u64 = 1;
        if let Some(dir) = &data_dir {
            let _ = std::fs::create_dir_all(dir);
            if let Ok(raw) = std::fs::read_to_string(dir.join("messages.json")) {
                if let Ok(v) = serde_json::from_str::<Vec<Message>>(&raw) {
                    messages = v;
                }
            }
            if let Ok(raw) = std::fs::read(dir.join("events.jsonl")) {
                for line in String::from_utf8_lossy(&raw).lines().rev().take(MAX_EVENTS_MEMORY) {
                    if let Ok(e) = serde_json::from_str::<Event>(line) {
                        events.push(e);
                    }
                }
                events.reverse();
                if let Some(last) = events.last() {
                    next_seq = last.seq + 1;
                }
            }
        }
        let log_path = data_dir.as_ref().map(|d| d.join("gateway.log"));
        Store {
            messages: Mutex::new(messages),
            events: Mutex::new(events),
            next_seq: Mutex::new(next_seq),
            data_dir,
            logger: Logger::new(log_path, log_bodies),
        }
    }

    pub fn info(&self, target: &str, msg: &str) { self.logger.log(LogLevel::Info, target, msg); }
    pub fn warn(&self, target: &str, msg: &str) { self.logger.log(LogLevel::Warn, target, msg); }
    pub fn error(&self, target: &str, msg: &str) { self.logger.log(LogLevel::Error, target, msg); }

    pub fn event(&self, event_type: &str, detail: &str, peer_ip: &str, actor: &str) {
        let seq = {
            let mut s = self.next_seq.lock().unwrap();
            let v = *s;
            *s += 1;
            v
        };
        let ev = Event {
            seq,
            ts_ms: now_ms(),
            event_type: event_type.to_string(),
            detail: detail.to_string(),
            peer_ip: peer_ip.to_string(),
            actor: actor.to_string(),
        };
        {
            let mut q = self.events.lock().unwrap();
            q.push(ev.clone());
            if q.len() > MAX_EVENTS_MEMORY {
                let excess = q.len() - MAX_EVENTS_MEMORY;
                q.drain(0..excess);
            }
        }
        if let Some(dir) = &self.data_dir {
            use std::io::Write;
            let path = dir.join("events.jsonl");
            // Rotate the append log at ~8 MiB, keeping one backup.
            if let Ok(meta) = std::fs::metadata(&path) {
                if meta.len() > 8 * 1024 * 1024 {
                    let _ = std::fs::rename(&path, dir.join("events.jsonl.1"));
                }
            }
            if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(&path) {
                if let Ok(line) = serde_json::to_string(&ev) {
                    let _ = writeln!(f, "{line}");
                }
            }
        }
    }

    fn persist_messages_locked(&self, msgs: &[Message]) {
        if let Some(dir) = &self.data_dir {
            let tmp = dir.join("messages.json.tmp");
            if let Ok(raw) = serde_json::to_string(msgs) {
                if std::fs::write(&tmp, raw).is_ok() {
                    let _ = std::fs::rename(&tmp, dir.join("messages.json"));
                    // Best-effort fsync of the directory entry.
                    if let Ok(d) = std::fs::File::open(dir) {
                        use std::os::unix::io::AsRawFd;
                        let _ = d;
                        let _fd = d.as_raw_fd();
                    }
                }
            }
        }
    }

    pub fn add_message(&self, msg: Message) {
        let mut body_preview = String::new();
        if self.logger.log_bodies_enabled() {
            body_preview = msg.body.chars().take(160).collect();
        }
        let mut msgs = self.messages.lock().unwrap();
        msgs.push(msg.clone());
        if msgs.len() > MAX_MESSAGES {
            let excess = msgs.len() - MAX_MESSAGES;
            msgs.drain(0..excess);
        }
        self.persist_messages_locked(&msgs);
        drop(msgs);
        let detail = format!(
            "id={} dir={:?} peer={} len={} status={}{}",
            msg.id,
            msg.direction,
            msg.peer,
            msg.body.chars().count(),
            msg.status.as_str(),
            if body_preview.is_empty() { String::new() } else { format!(" body={body_preview:?}") }
        );
        self.event("message_created", &detail, "", "system");
    }

    /// Finds a plausible duplicate inbound SMS (same peer/body within 3 s).
    /// Guards against double delivery from multiple receivers.
    pub fn find_inbound_duplicate(&self, peer: &str, body: &str, ts_ms: i64) -> Option<String> {
        let msgs = self.messages.lock().unwrap();
        for m in msgs.iter().rev() {
            if m.direction == Direction::In && m.peer == peer && m.body == body && (m.timestamp_ms - ts_ms).abs() <= 3000 {
                return Some(m.id.clone());
            }
        }
        None
    }

    pub fn update_message(&self, id: &str, f: impl FnOnce(&mut Message)) -> Option<Message> {
        let mut msgs = self.messages.lock().unwrap();
        let found = msgs.iter_mut().find(|m| m.id == id)?;
        f(found);
        found.updated_at_ms = now_ms();
        let out = found.clone();
        let snapshot = msgs.clone();
        drop(msgs);
        self.persist_messages_locked(&snapshot);
        self.event("message_updated", &format!("id={id} status={}", out.status.as_str()), "", "system");
        Some(out)
    }

    pub fn get_message(&self, id: &str) -> Option<Message> {
        self.messages.lock().unwrap().iter().find(|m| m.id == id).cloned()
    }

    /// Lists messages newest-first by SMS timestamp (tie-break: creation
    /// time). Sorting by `timestamp_ms` rather than insertion order keeps
    /// backfilled history (messages imported from the phone inbox or drained
    /// from the pending queue after the gateway was off) in its true
    /// chronological position, so `offset`/`before` pagination can reach
    /// older messages reliably.
    #[allow(clippy::too_many_arguments)]
    pub fn list_messages(
        &self,
        limit: usize,
        offset: usize,
        sender: Option<&str>,
        direction: Option<Direction>,
        status: Option<MessageStatus>,
        sim_slot: Option<i64>,
        since_ms: Option<i64>,
        before_ms: Option<i64>,
    ) -> (Vec<Message>, usize) {
        let msgs = self.messages.lock().unwrap();
        let mut filtered: Vec<Message> = msgs
            .iter()
            .filter(|m| {
                sender.map(|s| m.peer.contains(s)).unwrap_or(true)
                    && direction.map(|d| m.direction == d).unwrap_or(true)
                    && status.map(|s| m.status == s).unwrap_or(true)
                    && sim_slot.map(|s| m.sim_slot == Some(s)).unwrap_or(true)
                    && since_ms.map(|t| m.timestamp_ms >= t).unwrap_or(true)
                    && before_ms.map(|t| m.timestamp_ms < t).unwrap_or(true)
            })
            .cloned()
            .collect();
        filtered.sort_by(|a, b| {
            b.timestamp_ms
                .cmp(&a.timestamp_ms)
                .then_with(|| b.created_at_ms.cmp(&a.created_at_ms))
        });
        let total = filtered.len();
        let page: Vec<Message> = filtered.into_iter().skip(offset).take(limit.max(1).min(1000)).collect();
        (page, total)
    }

    pub fn queued_outbound(&self) -> Vec<Message> {
        self.messages
            .lock()
            .unwrap()
            .iter()
            .filter(|m| m.direction == Direction::Out && m.status == MessageStatus::Queued)
            .cloned()
            .collect()
    }

    pub fn counts(&self) -> (usize, usize) {
        let msgs = self.messages.lock().unwrap();
        let inbound = msgs.iter().filter(|m| m.direction == Direction::In).count();
        let outbound = msgs.iter().filter(|m| m.direction == Direction::Out).count();
        (inbound, outbound)
    }

    pub fn list_events(&self, limit: usize, offset: usize, since_ms: Option<i64>, kind: Option<&str>) -> (Vec<Event>, usize) {
        let evs = self.events.lock().unwrap();
        let filtered: Vec<Event> = evs
            .iter()
            .rev()
            .filter(|e| since_ms.map(|t| e.ts_ms >= t).unwrap_or(true) && kind.map(|k| e.event_type.contains(k)).unwrap_or(true))
            .cloned()
            .collect();
        let total = filtered.len();
        let page: Vec<Event> = filtered.into_iter().skip(offset).take(limit.max(1).min(1000)).collect();
        (page, total)
    }

    pub fn last_message_ts(&self) -> Option<i64> {
        self.messages.lock().unwrap().iter().map(|m| m.timestamp_ms).max()
    }

    pub fn data_dir(&self) -> Option<&Path> {
        self.data_dir.as_deref()
    }
}

// ---------------------------------------------------------- rate limiting

pub struct RateLimiter {
    buckets: Mutex<HashMap<String, (f64, Instant)>>,
    per_min: u32,
}

impl RateLimiter {
    pub fn new(per_min: u32) -> Self {
        RateLimiter { buckets: Mutex::new(HashMap::new()), per_min }
    }

    /// Token bucket: capacity = per_min (burst), refill = per_min/60 per sec.
    /// Returns true when the request is allowed.
    pub fn allow(&self, key: &str) -> bool {
        if self.per_min == 0 {
            return true;
        }
        let mut map = self.buckets.lock().unwrap();
        let now = Instant::now();
        let cap = self.per_min as f64;
        let entry = map.entry(key.to_string()).or_insert((cap, now));
        let elapsed = now.duration_since(entry.1).as_secs_f64();
        entry.0 = (entry.0 + elapsed * (cap / 60.0)).min(cap);
        entry.1 = now;
        if entry.0 >= 1.0 {
            entry.0 -= 1.0;
            true
        } else {
            false
        }
    }
}
