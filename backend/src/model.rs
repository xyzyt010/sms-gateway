//! Data model shared by the HTTP API, the JSON store and the JNI bridge.

use serde::{Deserialize, Serialize};

pub const API_VERSION: &str = "1.0.0";
pub const SERVICE_TYPE: &str = "_smsgateway._tcp";
pub const DISCOVERY_PORT: u16 = 53531;
pub const MDNS_PORT: u16 = 5353;
/// Magic string for the unicast UDP discovery protocol. Carries no secrets.
pub const DISCOVERY_MAGIC: &str = "smsgateway-discovery-v1";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Direction {
    In,
    Out,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MessageStatus {
    Queued,
    Sending,
    Sent,
    Delivered,
    Failed,
    Received,
    Read,
}

impl MessageStatus {
    pub fn as_str(&self) -> &'static str {
        match self {
            MessageStatus::Queued => "queued",
            MessageStatus::Sending => "sending",
            MessageStatus::Sent => "sent",
            MessageStatus::Delivered => "delivered",
            MessageStatus::Failed => "failed",
            MessageStatus::Received => "received",
            MessageStatus::Read => "read",
        }
    }
    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "queued" => MessageStatus::Queued,
            "sending" => MessageStatus::Sending,
            "sent" => MessageStatus::Sent,
            "delivered" => MessageStatus::Delivered,
            "failed" => MessageStatus::Failed,
            "received" => MessageStatus::Received,
            "read" => MessageStatus::Read,
            _ => return None,
        })
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Message {
    pub id: String,
    pub direction: Direction,
    /// Sender for inbound, recipient for outbound.
    pub peer: String,
    pub body: String,
    pub status: MessageStatus,
    /// SIM slot index (0-based) or null when unknown/single-SIM.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sim_slot: Option<i64>,
    /// Android subscription id when known.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subscription_id: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub carrier: Option<String>,
    /// Epoch milliseconds supplied by Android telephony (inbound) or local clock.
    pub timestamp_ms: i64,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sent_result_code: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub delivery_result_code: Option<i64>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub error: String,
    /// Number of SMS segments the body was split into (estimate, GSM-7/UCS-2).
    #[serde(default)]
    pub segments: i64,
}

/// One network interface as reported by Android (or synthesised on host).
/// `api_enabled` / `discovery_enabled` are user-controlled per interface.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NetInterface {
    /// Stable-ish OS interface name, e.g. "wlan0", "eth0", "tun0", "lo".
    pub name: String,
    /// Human/type label: wifi | ethernet | vpn | cellular | loopback | other
    pub kind: String,
    pub addresses: Vec<String>,
    pub is_active: bool,
    pub is_vpn: bool,
    pub api_enabled: bool,
    pub discovery_enabled: bool,
}

/// SIM information supplied by the Android frontend.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct SimInfo {
    pub slot: i64,
    #[serde(default)]
    pub subscription_id: i64,
    #[serde(default)]
    pub carrier: String,
    #[serde(default)]
    pub state: String,
    #[serde(default)]
    pub phone_number: Option<String>,
}

/// Audit / event log entry. Never contains full SMS bodies by default.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Event {
    pub seq: u64,
    pub ts_ms: i64,
    #[serde(rename = "type")]
    pub event_type: String,
    pub detail: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub peer_ip: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub actor: String,
}

/// Configuration handed to the Rust core (by Kotlin over JNI, or CLI on host).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CoreConfig {
    pub device_name: String,
    pub port: u16,
    /// Username + password (Basic auth) and/or bearer token. Held in memory
    /// only on Android; on host `main.rs` persists salted hashes, not plaintext.
    pub username: String,
    #[serde(default)]
    pub password: String,
    #[serde(default)]
    pub token: String,
    pub interfaces: Vec<NetInterface>,
    #[serde(default = "default_true")]
    pub tls_enabled: bool,
    /// Persist structured logs to `<data_dir>/gateway.log`.
    #[serde(default = "default_true")]
    pub file_logging: bool,
    /// Only when explicitly enabled by the user in the app settings.
    #[serde(default)]
    pub log_bodies: bool,
    /// Request rate limit: requests per minute per peer IP (0 = unlimited).
    #[serde(default)]
    pub rate_limit_per_min: u32,
    /// Host-simulation mode (dev builds / desktop testing only).
    #[serde(default)]
    pub simulate: bool,
    /// App-private data directory (Android: filesDir; host: --data-dir).
    /// Supplied by the embedding app, never by API clients.
    #[serde(default, skip_serializing)]
    pub data_dir: String,
}

fn default_true() -> bool {
    true
}

impl Default for CoreConfig {
    fn default() -> Self {
        CoreConfig {
            device_name: "sms-gateway".to_string(),
            port: 8080,
            username: String::new(),
            password: String::new(),
            token: String::new(),
            interfaces: Vec::new(),
            tls_enabled: true,
            file_logging: true,
            log_bodies: false,
            rate_limit_per_min: 300,
            simulate: false,
            data_dir: String::new(),
        }
    }
}

/// Credential material persisted on host (hashes only). On Android the
/// Kotlin side owns encrypted storage via Android Keystore.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PersistedSecrets {
    pub username: String,
    pub salt_hex: String,
    pub password_sha256_hex: String,
    #[serde(default)]
    pub token_sha256_hex: String,
}

pub fn now_ms() -> i64 {
    use std::time::{SystemTime, UNIX_EPOCH};
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Estimate SMS segment count (GSM-7: 160/153, UCS-2: 70/67).
pub fn estimate_segments(body: &str) -> i64 {
    let gsm = body.chars().all(|c| {
        (' '..='\u{7e}').contains(&c) || matches!(c, '\n' | '\r' | '£' | '¥' | '€' | 'é' | 'è')
    });
    let len = if gsm { body.chars().count() as i64 } else { body.chars().count() as i64 };
    if gsm {
        if len <= 160 { 1 } else { (len + 152) / 153 }
    } else if len <= 70 {
        1
    } else {
        (len + 66) / 67
    }
    .max(1)
}
