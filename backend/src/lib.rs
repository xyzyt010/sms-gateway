//! smsgateway-core — fully local SMS gateway core.
//!
//! Rust owns: HTTP(S) server, auth, per-interface binding, discovery,
//! message store/queue, audit log, credential generation/verification.
//! Android telephony stays in Kotlin and talks to this crate over JNI
//! (see `jni.rs`, Android only). Desktop hosts run the same core via
//! `main.rs`. No cloud, relay, analytics or telemetry anywhere.

pub mod discovery;
pub mod gateway;
pub mod model;
pub mod server;
pub mod store;
pub mod tls;
pub mod util;

#[cfg(target_os = "android")]
pub mod jni;

pub use gateway::Gateway;
pub use model::{CoreConfig, NetInterface, SimInfo, API_VERSION};
