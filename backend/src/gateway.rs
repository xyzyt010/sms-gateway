//! Gateway core: lifecycle, authentication state, interface binding,
//! SMS operations, and status aggregation. Used identically by the Android
//! JNI bridge and the desktop host binary.

use crate::discovery;
use crate::model::*;
use crate::store::*;
use std::collections::HashSet;
use std::net::{IpAddr, SocketAddr, TcpListener};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CallActionError {
    NotFound,
    Conflict(&'static str),
    BadRequest(&'static str),
}

pub enum AuthState {
    Plain {
        username: String,
        password: String,
        token: String,
    },
    Hashed {
        username: String,
        salt_hex: String,
        password_sha256_hex: String,
        token_sha256_hex: String,
    },
}

impl AuthState {
    pub fn username(&self) -> &str {
        match self {
            AuthState::Plain { username, .. } => username,
            AuthState::Hashed { username, .. } => username,
        }
    }
    pub fn configured(&self) -> bool {
        match self {
            AuthState::Plain { password, token, .. } => !password.is_empty() || !token.is_empty(),
            AuthState::Hashed { password_sha256_hex, .. } => !password_sha256_hex.is_empty(),
        }
    }
    /// Verify Basic credentials (constant-time-ish).
    pub fn verify_basic(&self, user: &str, pass: &str) -> bool {
        match self {
            AuthState::Plain { username, password, .. } => {
                let u = constant_time_eq(user.as_bytes(), username.as_bytes());
                let p = constant_time_eq(pass.as_bytes(), password.as_bytes());
                u & p
            }
            AuthState::Hashed { username, salt_hex, password_sha256_hex, .. } => {
                let u = constant_time_eq(user.as_bytes(), username.as_bytes());
                let h = hash_secret(salt_hex, pass);
                let p = constant_time_eq(h.as_bytes(), password_sha256_hex.as_bytes());
                u & p
            }
        }
    }
    pub fn verify_token(&self, token: &str) -> bool {
        if token.is_empty() {
            return false;
        }
        match self {
            AuthState::Plain { token: t, .. } => !t.is_empty() && constant_time_eq(token.as_bytes(), t.as_bytes()),
            AuthState::Hashed { salt_hex, token_sha256_hex, .. } => {
                if token_sha256_hex.is_empty() {
                    return false;
                }
                let h = hash_secret(salt_hex, token);
                constant_time_eq(h.as_bytes(), token_sha256_hex.as_bytes())
            }
        }
    }
}

pub struct Inner {
    pub config: RwLock<CoreConfig>,
    pub auth: RwLock<AuthState>,
    pub store: Arc<Store>,
    pub rate: RwLock<RateLimiter>,
    pub running: AtomicBool,
    pub started_ms: AtomicI64,
    pub version: AtomicU64,
    pub sims: RwLock<Vec<SimInfo>>,
    pub phone: RwLock<PhoneState>,
    listeners: RwLock<Vec<String>>,
    tls_fingerprint: RwLock<String>,
    tls_config: RwLock<Option<crate::tls::ServerConfigHandle>>,
    pub(crate) server_stop: RwLock<Option<Arc<AtomicBool>>>,
    pub last_api_ms: AtomicI64,
    pub last_auth_ms: AtomicI64,
    pub last_network_ms: AtomicI64,
    pub auth_failures: AtomicU64,
    pub auth_successes: AtomicU64,
    pub api_requests: AtomicU64,
    pub active_connections: AtomicI64,
    pub data_dir: PathBuf,
}

pub struct Gateway {
    pub(crate) inner: Arc<Inner>,
}

impl Gateway {
    pub fn new(config: CoreConfig, data_dir: PathBuf) -> Gateway {
        let auth = AuthState::Plain {
            username: config.username.clone(),
            password: config.password.clone(),
            token: config.token.clone(),
        };
        let rate_per_min = config.rate_limit_per_min;
        let data_opt = if data_dir.as_os_str().is_empty() { None } else { Some(data_dir.clone()) };
        let store = Arc::new(Store::new(data_opt, config.log_bodies));
        Gateway {
            inner: Arc::new(Inner {
                config: RwLock::new(config),
                auth: RwLock::new(auth),
                store,
                rate: RwLock::new(RateLimiter::new(rate_per_min)),
                running: AtomicBool::new(false),
                started_ms: AtomicI64::new(0),
                version: AtomicU64::new(1),
                sims: RwLock::new(Vec::new()),
                phone: RwLock::new(PhoneState::default()),
                listeners: RwLock::new(Vec::new()),
                tls_fingerprint: RwLock::new(String::new()),
                tls_config: RwLock::new(None),
                server_stop: RwLock::new(None),
                last_api_ms: AtomicI64::new(0),
                last_auth_ms: AtomicI64::new(0),
                last_network_ms: AtomicI64::new(0),
                auth_failures: AtomicU64::new(0),
                auth_successes: AtomicU64::new(0),
                api_requests: AtomicU64::new(0),
                active_connections: AtomicI64::new(0),
                data_dir,
            }),
        }
    }

    /// Host/desktop mode: verify against salted hashes persisted on disk so
    /// plaintext secrets are never stored after first generation.
    pub fn with_hashed_auth(config: CoreConfig, data_dir: PathBuf, secrets: PersistedSecrets) -> Gateway {
        let gw = Gateway::new(config, data_dir);
        *gw.inner.auth.write().unwrap() = AuthState::Hashed {
            username: secrets.username,
            salt_hex: secrets.salt_hex,
            password_sha256_hex: secrets.password_sha256_hex,
            token_sha256_hex: secrets.token_sha256_hex,
        };
        gw
    }

    pub fn store(&self) -> &Arc<Store> {
        &self.inner.store
    }

    pub fn config(&self) -> CoreConfig {
        self.inner.config.read().unwrap().clone()
    }

    pub fn is_running(&self) -> bool {
        self.inner.running.load(Ordering::SeqCst)
    }

    pub fn bump(&self) {
        self.inner.version.fetch_add(1, Ordering::SeqCst);
    }

    pub fn version(&self) -> u64 {
        self.inner.version.load(Ordering::SeqCst)
    }

    fn scheme(&self) -> String {
        let cfg = self.config();
        if cfg.tls_enabled && self.inner.tls_config.read().unwrap().is_some() {
            "https".to_string()
        } else {
            "http".to_string()
        }
    }

    pub fn tls_config(&self) -> Option<crate::tls::ServerConfigHandle> {
        self.inner.tls_config.read().unwrap().clone()
    }

    pub fn start(&self) -> Result<(), String> {
        if self.inner.running.swap(true, Ordering::SeqCst) {
            return Err("already running".to_string());
        }
        self.start_server_locked()
    }

    /// Per-IP token-bucket check using the currently configured limit.
    pub fn check_rate(&self, ip: &str) -> bool {
        self.inner.rate.read().unwrap().allow(ip)
    }

    fn start_server_locked(&self) -> Result<(), String> {
        let cfg = self.config();
        *self.inner.rate.write().unwrap() = RateLimiter::new(cfg.rate_limit_per_min);
        let stop = Arc::new(AtomicBool::new(false));
        {
            let mut slot = self.inner.server_stop.write().unwrap();
            *slot = Some(stop.clone());
        }

        // TLS material (generated on device; SANs = bound addresses).
        let mut tls_cfg: Option<crate::tls::ServerConfigHandle> = None;
        if cfg.tls_enabled {
            if self.inner.data_dir.as_os_str().is_empty() {
                self.store().warn("tls", "tls_enabled but no data_dir; serving plain HTTP (set data_dir!)");
            } else {
                let addrs: Vec<String> = cfg
                    .interfaces
                    .iter()
                    .flat_map(|i| i.addresses.iter().cloned())
                    .collect();
                match crate::tls::ensure_material(&self.inner.data_dir, &cfg.device_name, &addrs) {
                    Ok(mat) => {
                        *self.inner.tls_fingerprint.write().unwrap() = mat.fingerprint_sha256.clone();
                        #[cfg(feature = "tls")]
                        {
                            tls_cfg = Some(mat.server_config);
                        }
                        self.store().info("tls", &format!("self-signed cert ready sha256={}", mat.fingerprint_sha256));
                    }
                    Err(e) => {
                        self.store().error("tls", &format!("TLS setup failed ({e}); falling back to HTTP — set tls_enabled=false to silence"));
                    }
                }
            }
        }
        *self.inner.tls_config.write().unwrap() = tls_cfg;

        // Explicit per-address listeners (never blind 0.0.0.0).
        let mut bound: Vec<String> = Vec::new();
        let mut seen: HashSet<SocketAddr> = HashSet::new();
        let scheme = self.scheme();
        for iface in cfg.interfaces.iter().filter(|i| i.api_enabled && i.is_active) {
            for a in &iface.addresses {
                if let Ok(ip) = a.parse::<IpAddr>() {
                    let sa = SocketAddr::new(ip, cfg.port);
                    if !seen.insert(sa) {
                        continue;
                    }
                    match TcpListener::bind(sa) {
                        Ok(listener) => {
                            let _ = listener.set_nonblocking(true);
                            let url = if ip.is_ipv6() {
                                format!("{scheme}://[{ip}]:{}", cfg.port)
                            } else {
                                format!("{scheme}://{ip}:{}", cfg.port)
                            };
                            bound.push(url.clone());
                            let gw = Gateway { inner: self.inner.clone() };
                            let stop_c = stop.clone();
                            std::thread::spawn(move || crate::server::accept_loop(listener, gw, stop_c));
                            self.store().info("server", &format!("listening on {url} (interface {})", iface.name));
                        }
                        Err(e) => {
                            self.store().warn("server", &format!("cannot bind {sa} (interface {}): {e}", iface.name));
                            self.store().event("network_error", &format!("bind failed {sa}: {e}"), "", "system");
                        }
                    }
                }
            }
        }
        *self.inner.listeners.write().unwrap() = bound.clone();

        // Discovery: unicast per enabled interface + mDNS if any enabled.
        let listeners_snapshot: Vec<(String, Vec<String>)> = cfg
            .interfaces
            .iter()
            .filter(|i| i.api_enabled && i.is_active)
            .map(|i| (i.name.clone(), i.addresses.clone()))
            .collect();
        let advert = discovery::Advert {
            device_name: cfg.device_name.clone(),
            port: cfg.port,
            scheme: scheme.clone(),
            listeners: listeners_snapshot,
        };
        let logger: Arc<dyn Fn(&str) + Send + Sync> = {
            let store = self.store().clone();
            Arc::new(move |m: &str| store.info("discovery", m))
        };
        let mut any_discovery = false;
        for iface in cfg.interfaces.iter().filter(|i| i.discovery_enabled && i.is_active) {
            any_discovery = true;
            for a in &iface.addresses {
                if let Ok(ip) = a.parse::<IpAddr>() {
                    if ip.is_loopback() {
                        continue; // loopback discovery is pointless/noisy
                    }
                    discovery::spawn_unicast_discovery(ip, advert.clone(), stop.clone(), logger.clone());
                }
            }
        }
        if any_discovery {
            let v4: Vec<std::net::Ipv4Addr> = cfg
                .interfaces
                .iter()
                .filter(|i| i.discovery_enabled && i.is_active)
                .flat_map(|i| i.addresses.iter().filter_map(|a| a.parse::<std::net::Ipv4Addr>().ok()))
                .collect();
            discovery::spawn_mdns(advert, v4, stop.clone(), logger.clone());
        }

        self.inner.started_ms.store(now_ms(), Ordering::SeqCst);
        self.store().event(
            "server_started",
            &format!("port={} scheme={} listeners={:?}", cfg.port, scheme, bound),
            "",
            "system",
        );
        Ok(())
    }

    pub fn stop(&self) {
        if let Some(s) = self.inner.server_stop.read().unwrap().clone() {
            s.store(true, Ordering::SeqCst);
        }
        self.inner.running.store(false, Ordering::SeqCst);
        *self.inner.listeners.write().unwrap() = Vec::new();
        self.store().event("server_stopped", "gateway stopped", "", "system");
    }

    /// Stop + start server threads with the current config (interface or
    /// credential/runtime changes). Connections drop; clients reconnect.
    pub fn restart_server(&self) {
        if !self.is_running() {
            return;
        }
        if let Some(s) = self.inner.server_stop.read().unwrap().clone() {
            s.store(true, Ordering::SeqCst);
        }
        std::thread::sleep(std::time::Duration::from_millis(150));
        if let Err(e) = self.start_server_locked() {
            self.store().error("server", &format!("restart failed: {e}"));
        }
    }

    pub fn set_interfaces(&self, ifaces: Vec<NetInterface>) {
        {
            let mut cfg = self.inner.config.write().unwrap();
            cfg.interfaces = ifaces;
        }
        self.inner.last_network_ms.store(now_ms(), Ordering::SeqCst);
        let n = self.config().interfaces.len();
        self.store().event("interfaces_changed", &format!("{n} interfaces reported by Android frontend"), "", "android");
        if self.is_running() {
            self.restart_server();
        }
    }

    pub fn set_sims(&self, sims: Vec<SimInfo>) {
        {
            let mut s = self.inner.sims.write().unwrap();
            *s = sims;
        }
        self.bump();
    }

    pub fn sims(&self) -> Vec<SimInfo> {
        self.inner.sims.read().unwrap().clone()
    }

    pub fn update_credentials(&self, username: String, password: String, token: String) {
        *self.inner.auth.write().unwrap() = AuthState::Plain { username: username.clone(), password: password.clone(), token: token.clone() };
        {
            let mut cfg = self.inner.config.write().unwrap();
            cfg.username = username;
            cfg.password = password;
            cfg.token = token;
        }
        self.store().event("credentials_updated", "credentials rotated via device UI (values not logged)", "", "device-ui");
        self.bump();
    }

    /// Partial runtime options from the device UI.
    pub fn apply_runtime_options(&self, port: Option<u16>, tls_enabled: Option<bool>) {
        {
            let mut cfg = self.inner.config.write().unwrap();
            if let Some(p) = port {
                cfg.port = p;
            }
            if let Some(t) = tls_enabled {
                cfg.tls_enabled = t;
            }
        }
        self.store().event("config_updated", "runtime options updated via device UI", "", "device-ui");
        if self.is_running() {
            self.restart_server();
        }
    }

    pub fn check_auth(&self, authorization: Option<&str>) -> Option<String> {
        let header = authorization?;
        let auth = self.inner.auth.read().unwrap();
        let result: Option<String> = if let Some(b64) = header.strip_prefix("Basic ") {
            let decoded = crate::util::b64_decode(b64.trim())?;
            let s = String::from_utf8_lossy(&decoded).into_owned();
            let mut parts = s.splitn(2, ':');
            let user = parts.next().unwrap_or("");
            let pass = parts.next().unwrap_or("");
            if auth.verify_basic(user, pass) {
                Some(format!("basic:{user}"))
            } else {
                None
            }
        } else if let Some(tok) = header.strip_prefix("Bearer ") {
            if auth.verify_token(tok.trim()) {
                Some("bearer-token".to_string())
            } else {
                None
            }
        } else {
            None
        };
        result
    }

    pub fn record_auth_attempt(&self, success: bool, ip: &str, actor: &str) {
        self.inner.last_auth_ms.store(now_ms(), Ordering::SeqCst);
        if success {
            self.inner.auth_successes.fetch_add(1, Ordering::SeqCst);
        } else {
            self.inner.auth_failures.fetch_add(1, Ordering::SeqCst);
            self.store().event("auth_failed", "authentication failed", ip, actor);
        }
    }

    /// Resolve + validate requested SIM slot against known SIMs.
    /// Returns (slot, subscription_id). Errors are user-facing strings.
    pub fn resolve_sim(&self, requested: Option<i64>) -> Result<(Option<i64>, Option<i64>), String> {
        let sims = self.sims();
        if sims.is_empty() {
            return match requested {
                None => Ok((None, None)),
                Some(slot) => Ok((Some(slot), None)),
            };
        }
        match requested {
            None => {
                let first = &sims[0];
                Ok((Some(first.slot), Some(first.subscription_id)))
            }
            Some(slot) => match sims.iter().find(|s| s.slot == slot) {
                Some(sim) => Ok((Some(sim.slot), Some(sim.subscription_id))),
                None => Err(format!("unknown sim slot {slot}")),
            },
        }
    }

    pub fn queue_outbound(&self, to: &str, body: &str, sim_slot: Option<i64>) -> Result<Message, String> {
        let (slot, sub_id) = self.resolve_sim(sim_slot)?;
        let now = now_ms();
        let msg = Message {
            id: random_id(),
            direction: Direction::Out,
            peer: to.to_string(),
            body: body.to_string(),
            status: MessageStatus::Queued,
            sim_slot: slot,
            subscription_id: sub_id,
            carrier: None,
            timestamp_ms: now,
            created_at_ms: now,
            updated_at_ms: now,
            sent_result_code: None,
            delivery_result_code: None,
            error: String::new(),
            segments: estimate_segments(body),
        };
        self.store().add_message(msg.clone());
        self.bump();
        if self.config().simulate {
            let gw_store = self.store().clone();
            let id = msg.id.clone();
            std::thread::spawn(move || {
                std::thread::sleep(std::time::Duration::from_millis(400));
                gw_store.update_message(&id, |m| {
                    m.status = MessageStatus::Sent;
                    m.sent_result_code = Some(0);
                });
                std::thread::sleep(std::time::Duration::from_millis(600));
                gw_store.update_message(&id, |m| {
                    m.status = MessageStatus::Delivered;
                    m.delivery_result_code = Some(0);
                });
            });
        }
        Ok(msg)
    }

    pub fn on_sms_inbound(
        &self,
        peer: &str,
        body: &str,
        sim_slot: Option<i64>,
        subscription_id: Option<i64>,
        carrier: Option<String>,
        timestamp_ms: i64,
    ) -> String {
        let ts = if timestamp_ms > 0 { timestamp_ms } else { now_ms() };
        if let Some(existing) = self.store().find_inbound_duplicate(peer, body, ts) {
            self.store().info("sms", &format!("duplicate inbound suppressed -> {existing}"));
            return existing;
        }
        let now = now_ms();
        let msg = Message {
            id: random_id(),
            direction: Direction::In,
            peer: peer.to_string(),
            body: body.to_string(),
            status: MessageStatus::Received,
            sim_slot,
            subscription_id,
            carrier,
            timestamp_ms: ts,
            created_at_ms: now,
            updated_at_ms: now,
            sent_result_code: None,
            delivery_result_code: None,
            error: String::new(),
            segments: estimate_segments(body),
        };
        let id = msg.id.clone();
        self.store().add_message(msg);
        self.bump();
        id
    }

    pub fn take_outbound(&self) -> Vec<Message> {
        self.store().queued_outbound()
    }

    /// Android telephony result codes: RESULT_OK = -1.
    pub fn report_outbound(&self, id: &str, status: &str, result_code: i64, detail: &str) {
        let updated = self.store().update_message(id, |m| {
            match status {
                "sending" => {
                    if m.status == MessageStatus::Queued {
                        m.status = MessageStatus::Sending;
                    }
                }
                "sent" => {
                    m.sent_result_code = Some(result_code);
                    if result_code == -1 || result_code == 0 {
                        if m.status != MessageStatus::Delivered {
                            m.status = MessageStatus::Sent;
                        }
                    } else {
                        m.status = MessageStatus::Failed;
                        m.error = if detail.is_empty() { crate::server::sms_error_text(result_code).to_string() } else { detail.to_string() };
                    }
                }
                "delivered" => {
                    m.delivery_result_code = Some(result_code);
                    if result_code == -1 || result_code == 0 {
                        m.status = MessageStatus::Delivered;
                    }
                    // Non-OK delivery codes keep status "sent" with the code
                    // recorded (Android reports delivery failure ambiguously).
                }
                "failed" => {
                    m.status = MessageStatus::Failed;
                    m.sent_result_code = Some(result_code);
                    m.error = if detail.is_empty() { crate::server::sms_error_text(result_code).to_string() } else { detail.to_string() };
                }
                _ => {}
            }
        });
        if updated.is_some() {
            self.bump();
        } else {
            self.store().warn("sms", &format!("report_outbound for unknown id {id}"));
        }
    }

    // ---------------------------------------------------------------- calls

    pub fn set_phone_state(&self, state: PhoneState) {
        let changed = {
            let mut cur = self.inner.phone.write().unwrap();
            if *cur == state {
                false
            } else {
                *cur = state.clone();
                true
            }
        };
        if changed {
            self.store().event(
                "phone_state_changed",
                &format!(
                    "default_dialer={} can_place_calls={} can_answer_calls={} can_read_call_log={}",
                    state.default_dialer, state.can_place_calls, state.can_answer_calls, state.can_read_call_log
                ),
                "",
                "android",
            );
            self.bump();
        }
    }

    pub fn phone_state(&self) -> PhoneState {
        self.inner.phone.read().unwrap().clone()
    }

    fn spawn_delayed(&self, delay_ms: u64, f: impl FnOnce(Gateway) + Send + 'static) {
        let gw = Gateway { inner: self.inner.clone() };
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(delay_ms));
            f(gw);
        });
    }

    /// Sets a call state with consistent connected/ended/duration timestamps.
    /// Terminal calls never change state again (late duplicate events from
    /// multiple Android sources are harmless no-ops).
    fn set_call_state(&self, id: &str, state: CallState, cause: &str, duration_override: Option<i64>) -> Option<Call> {
        let now = now_ms();
        self.store().update_call(id, |c| {
            if c.state.is_terminal() {
                return;
            }
            if state.is_terminal() {
                c.state = state;
                let ended = now.max(c.timestamp_ms);
                c.ended_at_ms = Some(ended);
                c.duration_sec = Some(match duration_override {
                    Some(d) => d.max(0),
                    None => match c.connected_at_ms {
                        Some(conn) => ((ended - conn) / 1000).max(0),
                        None => 0,
                    },
                });
                if !cause.is_empty() {
                    c.disconnect_cause = cause.to_string();
                }
            } else {
                c.state = state;
                if state == CallState::Active && c.connected_at_ms.is_none() {
                    c.connected_at_ms = Some(now.max(c.timestamp_ms));
                }
                c.ended_at_ms = None;
            }
        })
    }

    /// Live call event / partial update from Android. Returns the Rust call id.
    pub fn on_call_event(&self, ev: &CallEventIn) -> Option<String> {
        let id = self.store().apply_call_event(ev);
        if id.is_some() {
            self.bump();
        } else {
            self.store().warn("calls", "ignored call event without id and without state");
        }
        id
    }

    pub fn take_call_commands(&self) -> Vec<CallCommand> {
        self.store().take_call_commands()
    }

    /// Queue an outbound call. Emergency numbers are re-checked on-device by
    /// Kotlin (Android owns the per-country list); the core rejects invalid
    /// destinations, all MMI / service codes ('*', '#') and the most common
    /// emergency numbers.
    pub fn queue_call(&self, to: &str, sim_slot: Option<i64>) -> Result<Call, String> {
        let to = to.trim();
        if !crate::util::validate_call_destination(to) {
            return Err("invalid_destination".to_string());
        }
        if crate::util::is_probable_emergency_number(to) {
            return Err("emergency_number_forbidden".to_string());
        }
        let (slot, sub_id) = self.resolve_sim(sim_slot)?;
        let now = now_ms();
        let call = Call {
            id: random_id(),
            direction: CallDirection::Out,
            peer: to.to_string(),
            state: CallState::Queued,
            sim_slot: slot,
            subscription_id: sub_id,
            carrier: None,
            timestamp_ms: now,
            created_at_ms: now,
            updated_at_ms: now,
            connected_at_ms: None,
            ended_at_ms: None,
            duration_sec: None,
            muted: false,
            source: "api".to_string(),
            provider_id: None,
            disconnect_cause: String::new(),
            error: String::new(),
        };
        self.store().add_call(call.clone());
        let cmd = self.store().enqueue_call_command(&call.id, "place", to, slot, sub_id);
        self.bump();
        if self.config().simulate {
            let cid = call.id.clone();
            let cmd_id = cmd.id.clone();
            self.spawn_delayed(150, move |gw| {
                gw.store().report_call_command(&cmd_id, true, "simulated");
                gw.set_call_state(&cid, CallState::Dialing, "", None);
            });
            let cid = call.id.clone();
            self.spawn_delayed(450, move |gw| {
                gw.set_call_state(&cid, CallState::Active, "", None);
            });
            let cid = call.id.clone();
            self.spawn_delayed(1800, move |gw| {
                gw.set_call_state(&cid, CallState::Ended, "local_hangup", None);
            });
        }
        Ok(call)
    }

    /// Developer simulation: create a ringing inbound call (only exposed via
    /// the dev endpoint when `simulate` is on).
    pub fn dev_inject_call(&self, from: &str, sim_slot: Option<i64>) -> Call {
        let (slot, sub_id) = self.resolve_sim(sim_slot).unwrap_or((sim_slot, None));
        let now = now_ms();
        let call = Call {
            id: random_id(),
            direction: CallDirection::In,
            peer: from.to_string(),
            state: CallState::Ringing,
            sim_slot: slot,
            subscription_id: sub_id,
            carrier: None,
            timestamp_ms: now,
            created_at_ms: now,
            updated_at_ms: now,
            connected_at_ms: None,
            ended_at_ms: None,
            duration_sec: None,
            muted: false,
            source: "simulate".to_string(),
            provider_id: None,
            disconnect_cause: String::new(),
            error: String::new(),
        };
        self.store().add_call(call.clone());
        self.bump();
        call
    }

    /// Validate + enqueue a call control action. `arg` carries the route name
    /// for `route` and digits for `dtmf` (validated by the HTTP layer).
    pub fn call_action(&self, id: &str, action: &str, arg: &str) -> Result<CallCommand, CallActionError> {
        let call = self.store().get_call(id).ok_or(CallActionError::NotFound)?;
        let default_dialer = self.phone_state().default_dialer;
        let live = !call.state.is_terminal();
        match action {
            "answer" | "reject" => {
                if call.direction != CallDirection::In || call.state != CallState::Ringing {
                    return Err(CallActionError::Conflict("call_not_ringing"));
                }
            }
            "hangup" => {
                if !live {
                    return Err(CallActionError::Conflict("call_not_live"));
                }
                if call.state == CallState::Queued {
                    // Never placed on the radio yet: cancel before dispatch
                    // when possible; otherwise let Android hang up once it is.
                    if let Some(cmd) = self.store().cancel_pending_call_command(id, "place", "canceled before dispatch") {
                        self.set_call_state(id, CallState::Ended, "cancelled", Some(0));
                        self.bump();
                        return Ok(cmd);
                    }
                }
            }
            "hold" | "unhold" | "mute" | "unmute" | "route" | "dtmf" => {
                if !default_dialer {
                    return Err(CallActionError::Conflict("default_dialer_required"));
                }
                match action {
                    "hold" => {
                        if call.state != CallState::Active {
                            return Err(CallActionError::Conflict("call_not_active"));
                        }
                    }
                    "unhold" => {
                        if call.state != CallState::Held {
                            return Err(CallActionError::Conflict("call_not_held"));
                        }
                    }
                    "dtmf" => {
                        if call.state != CallState::Active {
                            return Err(CallActionError::Conflict("call_not_active"));
                        }
                    }
                    _ => {
                        if !matches!(call.state, CallState::Active | CallState::Held) {
                            return Err(CallActionError::Conflict("call_not_active"));
                        }
                    }
                }
            }
            _ => return Err(CallActionError::BadRequest("unknown_action")),
        }
        let (sim_slot, subscription_id) = if action == "place" {
            (call.sim_slot, call.subscription_id)
        } else {
            (None, None)
        };
        let cmd = self.store().enqueue_call_command(id, action, arg, sim_slot, subscription_id);
        self.bump();
        if self.config().simulate {
            let cmd_id = cmd.id.clone();
            let cid = call.id.clone();
            let action_owned = action.to_string();
            let arg_owned = arg.to_string();
            self.spawn_delayed(120, move |gw| {
                gw.simulate_finish_command(&cmd_id, &cid, &action_owned, &arg_owned);
            });
        }
        Ok(cmd)
    }

    fn simulate_finish_command(&self, cmd_id: &str, call_id: &str, action: &str, arg: &str) {
        match action {
            "answer" => {
                self.store().report_call_command(cmd_id, true, "simulated");
                self.set_call_state(call_id, CallState::Active, "", None);
            }
            "reject" => {
                // report_call_command transitions Ringing -> Rejected.
                self.store().report_call_command(cmd_id, true, "simulated");
            }
            "hangup" => {
                self.store().report_call_command(cmd_id, true, "simulated");
                let cur = self.store().get_call(call_id);
                match cur.map(|c| c.state) {
                    Some(CallState::Ringing) => {
                        self.set_call_state(call_id, CallState::Rejected, "local_reject", Some(0));
                    }
                    _ => {
                        self.set_call_state(call_id, CallState::Ended, "local_hangup", None);
                    }
                }
            }
            "hold" => {
                self.store().report_call_command(cmd_id, true, "simulated");
                let cur = self.store().get_call(call_id);
                if cur.map(|c| c.state == CallState::Active).unwrap_or(false) {
                    self.set_call_state(call_id, CallState::Held, "", None);
                }
            }
            "unhold" => {
                self.store().report_call_command(cmd_id, true, "simulated");
                let cur = self.store().get_call(call_id);
                if cur.map(|c| c.state == CallState::Held).unwrap_or(false) {
                    self.set_call_state(call_id, CallState::Active, "", None);
                }
            }
            "mute" | "unmute" | "route" | "dtmf" => {
                let detail = if action == "dtmf" {
                    format!("simulated dtmf {arg}")
                } else if action == "route" {
                    format!("simulated route {arg}")
                } else {
                    "simulated".to_string()
                };
                self.store().report_call_command(cmd_id, true, &detail);
            }
            _ => {
                self.store().report_call_command(cmd_id, true, "simulated");
            }
        }
        self.bump();
    }

    /// Result report from the Android command poller (JNI or simulate).
    pub fn report_call_command(&self, cmd_id: &str, ok: bool, detail: &str) {
        let Some(cmd) = self.store().report_call_command(cmd_id, ok, detail) else {
            self.store().warn("calls", &format!("report_call_command for unknown id {cmd_id}"));
            return;
        };
        if cmd.state == "failed" {
            if cmd.action == "place" {
                let msg = if detail.is_empty() { "call placement failed".to_string() } else { detail.to_string() };
                self.set_call_state(&cmd.call_id, CallState::Failed, "command_failed", Some(0));
                self.store().update_call(&cmd.call_id, |c| {
                    if c.state == CallState::Failed {
                        c.error = msg;
                    }
                });
            }
            self.bump();
            return;
        }
        if cmd.state == "done" {
            match cmd.action.as_str() {
                "place" => {
                    self.store().update_call(&cmd.call_id, |c| {
                        if c.state == CallState::Queued {
                            c.state = CallState::Dialing;
                        }
                    });
                }
                "reject" => {
                    let cur = self.store().get_call(&cmd.call_id);
                    if cur.map(|c| c.state == CallState::Ringing).unwrap_or(false) {
                        self.set_call_state(&cmd.call_id, CallState::Rejected, "local_reject", Some(0));
                    }
                }
                "hangup" => {
                    let cur = self.store().get_call(&cmd.call_id);
                    match cur.map(|c| c.state) {
                        Some(CallState::Ringing) => {
                            self.set_call_state(&cmd.call_id, CallState::Rejected, "local_reject", Some(0));
                        }
                        Some(CallState::Queued) => {
                            self.set_call_state(&cmd.call_id, CallState::Ended, "cancelled", Some(0));
                        }
                        Some(CallState::Dialing) => {
                            // Device confirmed the call was ended before it connected.
                            self.set_call_state(&cmd.call_id, CallState::Ended, "local_hangup", Some(0));
                        }
                        _ => {}
                    }
                }
                "hold" => {
                    let cur = self.store().get_call(&cmd.call_id);
                    if cur.map(|c| c.state == CallState::Active).unwrap_or(false) {
                        self.set_call_state(&cmd.call_id, CallState::Held, "", None);
                    }
                }
                "unhold" => {
                    let cur = self.store().get_call(&cmd.call_id);
                    if cur.map(|c| c.state == CallState::Held).unwrap_or(false) {
                        self.set_call_state(&cmd.call_id, CallState::Active, "", None);
                    }
                }
                "mute" => {
                    self.store().update_call(&cmd.call_id, |c| c.muted = true);
                }
                "unmute" => {
                    self.store().update_call(&cmd.call_id, |c| c.muted = false);
                }
                _ => {}
            }
        }
        self.bump();
    }

    pub fn status_json(&self) -> serde_json::Value {
        let cfg = self.config();
        let (inbound, outbound) = self.store().counts();
        let queued = self.store().queued_outbound().len();
        let (calls_in, calls_out, calls_live) = self.store().call_counts();
        let call_commands_pending = self.store().pending_call_command_count();
        let phone = self.phone_state();
        let sims = self.sims();
        let started = self.inner.started_ms.load(Ordering::SeqCst);
        let uptime = if self.is_running() && started > 0 { (now_ms() - started) / 1000 } else { 0 };
        let listeners = self.inner.listeners.read().unwrap().clone();
        let fingerprint = self.inner.tls_fingerprint.read().unwrap().clone();
        let (recent_events, _) = self.store().list_events(20, 0, None, None);
        serde_json::json!({
            "service": "smsgateway",
            "version": API_VERSION,
            "device_name": cfg.device_name,
            "running": self.is_running(),
            "uptime_sec": uptime,
            "started_at_ms": if started == 0 { serde_json::Value::Null } else { serde_json::json!(started) },
            "port": cfg.port,
            "scheme": self.scheme(),
            "tls_enabled": cfg.tls_enabled,
            "tls_fingerprint_sha256": if fingerprint.is_empty() { serde_json::Value::Null } else { serde_json::json!(fingerprint) },
            "auth_configured": self.inner.auth.read().unwrap().configured(),
            "auth_username": self.inner.auth.read().unwrap().username(),
            "listeners": listeners,
            "interfaces": cfg.interfaces,
            "sims": sims,
            "counts": {
                "inbound": inbound,
                "outbound": outbound,
                "queued": queued,
                "calls_inbound": calls_in,
                "calls_outbound": calls_out,
                "calls_live": calls_live,
                "call_commands_pending": call_commands_pending,
            },
            "telephony": {
                "default_dialer": phone.default_dialer,
                "can_place_calls": phone.can_place_calls,
                "can_answer_calls": phone.can_answer_calls,
                "can_read_call_log": phone.can_read_call_log,
            },
            "last_received_sms_ms": self.store().last_message_ts(),
            "last_api_request_ms": self.inner.last_api_ms.load(Ordering::SeqCst),
            "last_auth_attempt_ms": self.inner.last_auth_ms.load(Ordering::SeqCst),
            "last_network_change_ms": self.inner.last_network_ms.load(Ordering::SeqCst),
            "auth": {
                "successes": self.inner.auth_successes.load(Ordering::SeqCst),
                "failures": self.inner.auth_failures.load(Ordering::SeqCst),
            },
            "api_requests_total": self.inner.api_requests.load(Ordering::SeqCst),
            "active_connections": self.inner.active_connections.load(Ordering::SeqCst),
            "simulate_mode": cfg.simulate,
            "log_bodies": cfg.log_bodies,
            "recent_events": recent_events,
            "offline_mode": true,
            "note": "All processing is local to this device. No cloud, relay, analytics or telemetry is used.",
        })
    }

    pub fn config_json_redacted(&self) -> serde_json::Value {
        let cfg = self.config();
        let auth = self.inner.auth.read().unwrap();
        serde_json::json!({
            "device_name": cfg.device_name,
            "port": cfg.port,
            "tls_enabled": cfg.tls_enabled,
            "scheme": self.scheme(),
            "file_logging": cfg.file_logging,
            "log_bodies": cfg.log_bodies,
            "rate_limit_per_min": cfg.rate_limit_per_min,
            "simulate_mode": cfg.simulate,
            "auth": {
                "configured": auth.configured(),
                "username": auth.username(),
                "password_set": match &*auth { AuthState::Plain { password, .. } => !password.is_empty(), AuthState::Hashed { password_sha256_hex, .. } => !password_sha256_hex.is_empty() },
                "token_set": match &*auth { AuthState::Plain { token, .. } => !token.is_empty(), AuthState::Hashed { token_sha256_hex, .. } => !token_sha256_hex.is_empty() },
                "methods": ["basic", "bearer"],
            },
            "interfaces": cfg.interfaces,
        })
    }
}
