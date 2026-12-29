//! Local persistence (JSON files, atomic replace), credential generation,
//! constant-time comparison, rate limiting and structured logging.
//!
//! Everything lives in the app-private data directory chosen by the caller.
//! No network access of any kind happens here.

use crate::model::*;
use serde::Serialize;
use rand::distributions::{Alphanumeric, Distribution};
use rand::{Rng, RngCore};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Instant;

pub const MAX_MESSAGES: usize = 10_000;
pub const MAX_CALLS: usize = 5_000;
pub const MAX_CALL_COMMANDS: usize = 500;
pub const MAX_EVENTS_MEMORY: usize = 2_000;
pub const MAX_LOG_LINES_MEMORY: usize = 500;

pub fn random_id() -> String {
    let mut b = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut b);
    hex::encode(b)
}

/// Atomic JSON persistence: write `<name>.tmp`, then rename over `<name>`.
fn persist_json<T: Serialize>(dir: &Option<PathBuf>, name: &str, value: &T) {
    if let Some(dir) = dir {
        let tmp = dir.join(format!("{name}.tmp"));
        if let Ok(raw) = serde_json::to_string(value) {
            if std::fs::write(&tmp, raw).is_ok() {
                let _ = std::fs::rename(&tmp, dir.join(name));
            }
        }
    }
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
    calls: Mutex<Vec<Call>>,
    call_commands: Mutex<VecDeque<CallCommand>>,
    events: Mutex<Vec<Event>>,
    next_seq: Mutex<u64>,
    data_dir: Option<PathBuf>,
    pub logger: Logger,
}

impl Store {
    pub fn new(data_dir: Option<PathBuf>, log_bodies: bool) -> Self {
        let mut messages: Vec<Message> = Vec::new();
        let mut calls: Vec<Call> = Vec::new();
        let mut call_commands: VecDeque<CallCommand> = VecDeque::new();
        let mut events: Vec<Event> = Vec::new();
        let mut next_seq: u64 = 1;
        if let Some(dir) = &data_dir {
            let _ = std::fs::create_dir_all(dir);
            if let Ok(raw) = std::fs::read_to_string(dir.join("messages.json")) {
                if let Ok(v) = serde_json::from_str::<Vec<Message>>(&raw) {
                    messages = v;
                }
            }
            // Calls: whatever was live when the previous core process died can
            // no longer be tracked/controlled with certainty. Close those
            // records honestly instead of leaving stale "active" entries.
            let mut calls_dirty = false;
            if let Ok(raw) = std::fs::read_to_string(dir.join("calls.json")) {
                if let Ok(mut v) = serde_json::from_str::<Vec<Call>>(&raw) {
                    let now = now_ms();
                    for c in v.iter_mut() {
                        if !c.state.is_terminal() {
                            c.state = CallState::Ended;
                            c.ended_at_ms = Some(now.max(c.timestamp_ms));
                            c.duration_sec = c.duration_sec.or_else(|| c.connected_at_ms.map(|t| ((now - t) / 1000).max(0))).or(Some(0));
                            c.disconnect_cause = "gateway_restarted".to_string();
                            c.updated_at_ms = now;
                            calls_dirty = true;
                        }
                    }
                    calls = v;
                }
            }
            // Call commands: never replay a stale dial/answer command from a
            // previous process (at-most-once; a surprise call would be worse
            // than a failed command). Mark unfinished commands as failed.
            let mut cmds_dirty = false;
            if let Ok(raw) = std::fs::read_to_string(dir.join("call_commands.json")) {
                if let Ok(mut v) = serde_json::from_str::<VecDeque<CallCommand>>(&raw) {
                    let now = now_ms();
                    for cmd in v.iter_mut() {
                        if cmd.state == "pending" || cmd.state == "dispatched" {
                            cmd.state = "failed".to_string();
                            cmd.detail = "gateway restarted before the command completed".to_string();
                            cmd.updated_at_ms = now;
                            cmds_dirty = true;
                        }
                    }
                    call_commands = v;
                }
            }
            if calls_dirty {
                persist_json(&data_dir, "calls.json", &calls);
            }
            if cmds_dirty {
                persist_json(&data_dir, "call_commands.json", &call_commands);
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
            calls: Mutex::new(calls),
            call_commands: Mutex::new(call_commands),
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
        persist_json(&self.data_dir, "messages.json", &msgs);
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

    // ---------------------------------------------------------------- calls

    fn persist_calls_locked(&self, calls: &[Call]) {
        persist_json(&self.data_dir, "calls.json", &calls);
    }

    fn persist_call_commands_locked(&self, cmds: &VecDeque<CallCommand>) {
        persist_json(&self.data_dir, "call_commands.json", &cmds);
    }

    fn prune_calls(calls: &mut Vec<Call>) {
        if calls.len() <= MAX_CALLS {
            return;
        }
        let mut excess = calls.len() - MAX_CALLS;
        let mut i = 0;
        while excess > 0 && i < calls.len() {
            if calls[i].state.is_terminal() {
                calls.remove(i);
                excess -= 1;
            } else {
                i += 1;
            }
        }
        while calls.len() > MAX_CALLS {
            calls.remove(0);
        }
    }

    pub fn add_call(&self, call: Call) {
        {
            let mut calls = self.calls.lock().unwrap();
            calls.push(call.clone());
            Self::prune_calls(&mut calls);
            self.persist_calls_locked(&calls);
        }
        self.event(
            "call_created",
            &format!(
                "id={} dir={} peer={} state={} source={}",
                call.id,
                call.direction.as_str(),
                if call.peer.is_empty() { "unknown" } else { &call.peer },
                call.state.as_str(),
                call.source
            ),
            "",
            "system",
        );
    }

    /// Applies `f` to a call; persists and emits `call_updated` only when
    /// something actually changed. Returns the (possibly unchanged) call.
    pub fn update_call(&self, id: &str, f: impl FnOnce(&mut Call)) -> Option<Call> {
        let mut calls = self.calls.lock().unwrap();
        let idx = calls.iter().position(|c| c.id == id)?;
        let before = calls[idx].clone();
        let mut updated = before.clone();
        f(&mut updated);
        if updated == before {
            return Some(before);
        }
        updated.updated_at_ms = now_ms();
        calls[idx] = updated.clone();
        self.persist_calls_locked(&calls);
        drop(calls);
        self.event(
            "call_updated",
            &format!(
                "id={} dir={} peer={} state={}",
                updated.id,
                updated.direction.as_str(),
                if updated.peer.is_empty() { "unknown" } else { &updated.peer },
                updated.state.as_str()
            ),
            "",
            "system",
        );
        Some(updated)
    }

    pub fn get_call(&self, id: &str) -> Option<Call> {
        self.calls.lock().unwrap().iter().find(|c| c.id == id).cloned()
    }

    #[allow(clippy::too_many_arguments)]
    pub fn list_calls(
        &self,
        limit: usize,
        offset: usize,
        peer: Option<&str>,
        direction: Option<CallDirection>,
        state: Option<CallState>,
        sim_slot: Option<i64>,
        since_ms: Option<i64>,
        before_ms: Option<i64>,
    ) -> (Vec<Call>, usize) {
        let calls = self.calls.lock().unwrap();
        let mut filtered: Vec<Call> = calls
            .iter()
            .filter(|c| {
                peer.map(|p| c.peer.contains(p)).unwrap_or(true)
                    && direction.map(|d| c.direction == d).unwrap_or(true)
                    && state.map(|s| c.state == s).unwrap_or(true)
                    && sim_slot.map(|s| c.sim_slot == Some(s)).unwrap_or(true)
                    && since_ms.map(|t| c.timestamp_ms >= t).unwrap_or(true)
                    && before_ms.map(|t| c.timestamp_ms < t).unwrap_or(true)
            })
            .cloned()
            .collect();
        filtered.sort_by(|a, b| {
            b.timestamp_ms
                .cmp(&a.timestamp_ms)
                .then_with(|| b.created_at_ms.cmp(&a.created_at_ms))
        });
        let total = filtered.len();
        let page: Vec<Call> = filtered.into_iter().skip(offset).take(limit.max(1).min(1000)).collect();
        (page, total)
    }

    /// (inbound, outbound, live) call counts.
    pub fn call_counts(&self) -> (usize, usize, usize) {
        let calls = self.calls.lock().unwrap();
        let inbound = calls.iter().filter(|c| c.direction == CallDirection::In).count();
        let outbound = calls.iter().filter(|c| c.direction == CallDirection::Out).count();
        let live = calls.iter().filter(|c| !c.state.is_terminal()).count();
        (inbound, outbound, live)
    }

    /// Merges a live call event / partial update from Android and returns the
    /// Rust call id. `source == "call_log"` rows are imported as history.
    pub fn apply_call_event(&self, ev: &CallEventIn) -> Option<String> {
        let source = ev.source.clone().filter(|s| !s.is_empty()).unwrap_or_else(|| "device".to_string());
        if source == "call_log" {
            return self.import_call_log_row(ev);
        }
        let now = now_ms();
        let explicit_id = ev.id.clone().filter(|s| !s.is_empty());
        if let Some(id) = explicit_id.as_deref() {
            if let Some(existing) = self.get_call(id) {
                let existing_terminal = existing.state.is_terminal();
                // "ended" for a call that never left ringing = caller gave up.
                let mapped = if existing.state == CallState::Ringing
                    && existing.direction == CallDirection::In
                    && ev.state == Some(CallState::Ended)
                {
                    Some(CallState::Missed)
                } else {
                    None
                };
                let updated = self.update_call(id, |c| {
                    apply_event_fields(c, ev, now, existing_terminal, mapped);
                });
                return updated.map(|c| c.id);
            }
            // Unknown id (e.g. the core restarted while the call was up):
            // recreate/merge instead of dropping the event.
            let state = ev.state?;
            return self.merge_or_create_call(ev, &source, now, state, Some(id.to_string()));
        }
        let state = ev.state?;
        self.merge_or_create_call(ev, &source, now, state, None)
    }

    fn merge_or_create_call(&self, ev: &CallEventIn, source: &str, now: i64, state: CallState, id_override: Option<String>) -> Option<String> {
        let peer = ev.peer.clone().unwrap_or_default();
        let ts = ev.timestamp_ms.filter(|t| *t > 0).unwrap_or(now);
        let direction_hint = ev.direction;

        // Find the most recent compatible live call to merge into.
        let candidate: Option<(String, CallState)> = {
            let calls = self.calls.lock().unwrap();
            let compatible = |c: &Call| {
                if c.state.is_terminal() {
                    return false;
                }
                if let (Some(a), Some(b)) = (c.sim_slot, ev.sim_slot) {
                    if a != b {
                        return false;
                    }
                }
                if let (Some(a), Some(b)) = (c.subscription_id, ev.subscription_id) {
                    if a != b {
                        return false;
                    }
                }
                c.peer.is_empty() || peer.is_empty() || c.peer == peer
            };
            // Ignore ancient calls that happen to share a peer number.
            let recent = |c: &Call| (now - c.timestamp_ms).abs() <= 120_000 || (ts - c.timestamp_ms).abs() <= 120_000;
            let find = |pred: &dyn Fn(&Call) -> bool| -> Option<(String, CallState)> {
                calls
                    .iter()
                    .rev()
                    .find(|c| compatible(c) && recent(c) && pred(c))
                    .map(|c| (c.id.clone(), c.state))
            };
            match state {
                CallState::Ringing => find(&|c| c.direction == CallDirection::In && c.state == CallState::Ringing),
                CallState::Dialing => find(&|c| c.direction == CallDirection::Out && matches!(c.state, CallState::Queued | CallState::Dialing)),
                CallState::Active => {
                    let inbound = |c: &Call| c.direction == CallDirection::In && c.state == CallState::Ringing;
                    let outbound = |c: &Call| c.direction == CallDirection::Out && matches!(c.state, CallState::Queued | CallState::Dialing);
                    match direction_hint {
                        Some(CallDirection::In) => find(&inbound).or_else(|| find(&outbound)),
                        Some(CallDirection::Out) => find(&outbound),
                        None => find(&inbound).or_else(|| find(&outbound)),
                    }
                }
                CallState::Held => find(&|c| c.state == CallState::Active),
                CallState::Missed | CallState::Rejected => find(&|c| c.direction == CallDirection::In && c.state == CallState::Ringing),
                CallState::Ended => {
                    find(&|c| matches!(c.state, CallState::Active | CallState::Held)).or_else(|| find(&|_| true))
                }
                CallState::Failed => {
                    find(&|c| matches!(c.state, CallState::Queued | CallState::Dialing)).or_else(|| find(&|_| true))
                }
                CallState::Queued => None,
            }
        };

        if let Some((id, prev)) = candidate {
            // "ended" for a call that never left ringing = caller gave up.
            let mapped = if state == CallState::Ended && prev == CallState::Ringing { Some(CallState::Missed) } else { None };
            let updated = self.update_call(&id, |c| {
                apply_event_fields(c, ev, now, false, mapped);
            });
            return updated.map(|c| c.id);
        }

        let direction = direction_hint.unwrap_or(match state {
            CallState::Ringing | CallState::Missed | CallState::Rejected => CallDirection::In,
            CallState::Queued | CallState::Dialing => CallDirection::Out,
            _ => CallDirection::Out,
        });
        let mut call = Call {
            id: id_override.unwrap_or_else(random_id),
            direction,
            peer,
            state,
            sim_slot: ev.sim_slot,
            subscription_id: ev.subscription_id,
            carrier: ev.carrier.clone().filter(|s| !s.is_empty()),
            timestamp_ms: ts,
            created_at_ms: now,
            updated_at_ms: now,
            connected_at_ms: None,
            ended_at_ms: None,
            duration_sec: None,
            muted: ev.muted.unwrap_or(false),
            source: source.to_string(),
            provider_id: None,
            disconnect_cause: ev.disconnect_cause.clone().filter(|s| !s.is_empty()).unwrap_or_default(),
            error: ev.error.clone().unwrap_or_default(),
        };
        // Apply optional fields using the shared helper (sets the state,
        // connected/ended timestamps and duration consistently).
        apply_event_fields(&mut call, ev, now, false, None);
        let id = call.id.clone();
        self.add_call(call);
        Some(id)
    }

    /// History backfill from Android's CallLog provider. Historical rows never
    /// override a live-captured call; overlapping rows (same direction, peer
    /// compatible, start within 10 s) are treated as the same call.
    fn import_call_log_row(&self, ev: &CallEventIn) -> Option<String> {
        let now = now_ms();
        let direction = ev.direction?;
        let state = match ev.state.unwrap_or(CallState::Ended) {
            s if s.is_terminal() => s,
            _ => CallState::Ended,
        };
        let ts = ev.timestamp_ms.filter(|t| *t > 0).unwrap_or(now);
        let peer = ev.peer.clone().unwrap_or_default();
        let duration = ev.duration_sec.unwrap_or(0).max(0);

        // 1) Same provider row already imported?
        if let Some(pid) = ev.provider_id {
            let calls = self.calls.lock().unwrap();
            if let Some(c) = calls
                .iter()
                .find(|c| c.provider_id == Some(pid) && c.direction == direction && c.peer == peer)
            {
                return Some(c.id.clone());
            }
        }

        // 2) Overlap with a live-recorded call (which is authoritative).
        let live_match: Option<(String, bool)> = {
            let calls = self.calls.lock().unwrap();
            calls
                .iter()
                .rev()
                .find(|c| {
                    c.direction == direction
                        && c.source != "call_log"
                        && (c.timestamp_ms - ts).abs() <= 10_000
                        && (c.peer == peer || c.peer.is_empty() || peer.is_empty())
                })
                .map(|c| (c.id.clone(), c.duration_sec.is_none() || c.duration_sec == Some(0)))
        };
        if let Some((id, need_duration)) = live_match {
            if need_duration && duration > 0 {
                self.update_call(&id, |call| {
                    call.duration_sec = Some(duration);
                    if call.connected_at_ms.is_none() {
                        call.connected_at_ms = Some(ts);
                    }
                    if call.ended_at_ms.is_none() {
                        call.ended_at_ms = Some(ts.saturating_add(duration * 1000));
                    }
                });
            }
            return Some(id);
        }

        let ended_at = ts.saturating_add(duration * 1000);
        let default_cause = match state {
            CallState::Missed => "missed",
            CallState::Rejected => "rejected",
            CallState::Failed => "failed",
            _ => "",
        };
        let call = Call {
            id: random_id(),
            direction,
            peer,
            state,
            sim_slot: ev.sim_slot,
            subscription_id: ev.subscription_id,
            carrier: ev.carrier.clone().filter(|s| !s.is_empty()),
            timestamp_ms: ts,
            created_at_ms: now,
            updated_at_ms: now,
            connected_at_ms: if duration > 0 { Some(ts) } else { None },
            ended_at_ms: Some(ended_at),
            duration_sec: Some(duration),
            muted: false,
            source: "call_log".to_string(),
            provider_id: ev.provider_id,
            disconnect_cause: ev
                .disconnect_cause
                .clone()
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| default_cause.to_string()),
            error: ev.error.clone().unwrap_or_default(),
        };
        let id = call.id.clone();
        self.add_call(call);
        Some(id)
    }

    // ------------------------------------------------------- call commands

    pub fn enqueue_call_command(
        &self,
        call_id: &str,
        action: &str,
        arg: &str,
        sim_slot: Option<i64>,
        subscription_id: Option<i64>,
    ) -> CallCommand {
        let now = now_ms();
        let cmd = CallCommand {
            id: random_id(),
            call_id: call_id.to_string(),
            action: action.to_string(),
            arg: arg.to_string(),
            sim_slot,
            subscription_id,
            state: "pending".to_string(),
            created_at_ms: now,
            updated_at_ms: now,
            detail: String::new(),
        };
        {
            let mut cmds = self.call_commands.lock().unwrap();
            cmds.push_back(cmd.clone());
            // Prune oldest finished commands beyond the cap.
            while cmds.len() > MAX_CALL_COMMANDS {
                if let Some(pos) = cmds.iter().position(|c| c.state == "done" || c.state == "failed") {
                    cmds.remove(pos);
                } else {
                    break;
                }
            }
            self.persist_call_commands_locked(&cmds);
        }
        self.event(
            "call_command_queued",
            &format!("id={} call={} action={}", cmd.id, cmd.call_id, cmd.action),
            "",
            "system",
        );
        cmd
    }

    /// Returns commands that were `pending` and marks them `dispatched`
    /// (at-most-once: a dispatched command is never handed out again, so a
    /// crash can never result in a second dial/answer).
    pub fn take_call_commands(&self) -> Vec<CallCommand> {
        let now = now_ms();
        let mut cmds = self.call_commands.lock().unwrap();
        let mut out = Vec::new();
        for c in cmds.iter_mut() {
            if c.state == "pending" {
                c.state = "dispatched".to_string();
                c.updated_at_ms = now;
                out.push(c.clone());
            }
        }
        if !out.is_empty() {
            self.persist_call_commands_locked(&cmds);
        }
        out
    }

    /// Cancels a command that has not been dispatched yet. Returns it with
    /// state `done` and the supplied detail (used to cancel a queued call).
    pub fn cancel_pending_call_command(&self, call_id: &str, action: &str, detail: &str) -> Option<CallCommand> {
        let mut cmds = self.call_commands.lock().unwrap();
        let cmd = cmds
            .iter_mut()
            .rev()
            .find(|c| c.call_id == call_id && c.action == action && c.state == "pending")?;
        cmd.state = "done".to_string();
        cmd.detail = detail.to_string();
        cmd.updated_at_ms = now_ms();
        let out = cmd.clone();
        self.persist_call_commands_locked(&cmds);
        drop(cmds);
        self.event(
            "call_command_finished",
            &format!("id={} call={} action={} state=done detail=canceled", out.id, out.call_id, out.action),
            "",
            "system",
        );
        Some(out)
    }

    pub fn report_call_command(&self, cmd_id: &str, ok: bool, detail: &str) -> Option<CallCommand> {
        let mut cmds = self.call_commands.lock().unwrap();
        let cmd = cmds.iter_mut().find(|c| c.id == cmd_id)?;
        if cmd.state == "done" || cmd.state == "failed" {
            return Some(cmd.clone());
        }
        cmd.state = if ok { "done" } else { "failed" }.to_string();
        cmd.detail = detail.chars().take(240).collect();
        cmd.updated_at_ms = now_ms();
        let out = cmd.clone();
        self.persist_call_commands_locked(&cmds);
        drop(cmds);
        self.event(
            "call_command_finished",
            &format!(
                "id={} call={} action={} state={}",
                out.id, out.call_id, out.action, out.state
            ),
            "",
            "system",
        );
        Some(out)
    }

    pub fn get_call_command(&self, cmd_id: &str) -> Option<CallCommand> {
        self.call_commands.lock().unwrap().iter().find(|c| c.id == cmd_id).cloned()
    }

    pub fn list_call_commands(&self, limit: usize, offset: usize, call_id: Option<&str>) -> (Vec<CallCommand>, usize) {
        let cmds = self.call_commands.lock().unwrap();
        let filtered: Vec<CallCommand> = cmds
            .iter()
            .rev()
            .filter(|c| call_id.map(|id| c.call_id == id).unwrap_or(true))
            .cloned()
            .collect();
        let total = filtered.len();
        let page: Vec<CallCommand> = filtered.into_iter().skip(offset).take(limit.max(1).min(1000)).collect();
        (page, total)
    }

    pub fn pending_call_command_count(&self) -> usize {
        self.call_commands.lock().unwrap().iter().filter(|c| c.state == "pending").count()
    }

    pub fn data_dir(&self) -> Option<&Path> {
        self.data_dir.as_deref()
    }
}

/// Applies the optional fields of an event to a call record. Terminal calls
/// never leave their terminal state; only missing ended/duration fields are
/// filled in. `mapped_state` overrides `ev.state` when the merge rules say so.
fn apply_event_fields(c: &mut Call, ev: &CallEventIn, now: i64, existing_terminal: bool, mapped_state: Option<CallState>) {
    if let Some(peer) = ev.peer.as_deref() {
        if !peer.is_empty() || c.peer.is_empty() {
            c.peer = peer.to_string();
        }
    }
    if let Some(sim) = ev.sim_slot {
        c.sim_slot = Some(sim);
    }
    if let Some(sub) = ev.subscription_id {
        c.subscription_id = Some(sub);
    }
    if let Some(carrier) = ev.carrier.as_deref() {
        if !carrier.is_empty() {
            c.carrier = Some(carrier.to_string());
        }
    }
    if let Some(m) = ev.muted {
        c.muted = m;
    }
    if let Some(ts) = ev.timestamp_ms {
        if c.timestamp_ms <= 0 && ts > 0 {
            c.timestamp_ms = ts;
        }
    }
    if let Some(err) = ev.error.as_deref() {
        if !err.is_empty() {
            c.error = err.to_string();
        }
    }
    if let Some(dc) = ev.disconnect_cause.as_deref() {
        if !dc.is_empty() && c.disconnect_cause.is_empty() {
            c.disconnect_cause = dc.to_string();
        }
    }
    let new_state = mapped_state.or(ev.state);
    if existing_terminal {
        if c.ended_at_ms.is_none() {
            if let Some(e) = ev.ended_at_ms.filter(|t| *t > 0) {
                c.ended_at_ms = Some(e);
            }
        }
        if c.duration_sec.is_none() {
            if let Some(d) = ev.duration_sec {
                c.duration_sec = Some(d.max(0));
            }
        }
        return;
    }
    if let Some(state) = new_state {
        if state.is_terminal() {
            c.state = state;
            let ended = ev.ended_at_ms.filter(|t| *t > 0).unwrap_or(now).max(c.timestamp_ms);
            c.ended_at_ms = Some(ended);
            c.duration_sec = Some(match ev.duration_sec {
                Some(d) => d.max(0),
                None => match c.connected_at_ms {
                    Some(conn) => ((ended - conn) / 1000).max(0),
                    None => 0,
                },
            });
        } else {
            c.state = state;
            if state == CallState::Active && c.connected_at_ms.is_none() {
                c.connected_at_ms = Some(now.max(c.timestamp_ms));
            }
            if state == CallState::Dialing || state == CallState::Queued || state == CallState::Ringing {
                c.ended_at_ms = None;
            }
        }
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
