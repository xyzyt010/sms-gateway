//! Locally generated self-signed TLS material (rcgen + rustls/ring).
//! The certificate is generated on-device, stored only in the app-private
//! data dir, and its SHA-256 fingerprint is shown in status/diagnostics so
//! clients can pin it. No CA, no external service involved.

#[cfg(feature = "tls")]
pub mod imp {
    use sha2::{Digest, Sha256};
    use std::path::{Path, PathBuf};
    use std::sync::Arc;

    pub struct TlsMaterial {
        pub cert_pem_path: PathBuf,
        pub key_pem_path: PathBuf,
        pub fingerprint_sha256: String,
        pub server_config: Arc<rustls::ServerConfig>,
    }

    pub fn ensure_material(data_dir: &Path, device_name: &str, addresses: &[String]) -> Result<TlsMaterial, String> {
        let dir = data_dir.join("tls");
        std::fs::create_dir_all(&dir).map_err(|e| format!("tls dir: {e}"))?;
        let cert_path = dir.join("cert.pem");
        let key_path = dir.join("key.pem");

        if !cert_path.exists() || !key_path.exists() {
            let mut san: Vec<String> = vec![
                "localhost".to_string(),
                "127.0.0.1".to_string(),
                format!("{}.local", crate::util::dns_label(device_name)),
            ];
            for a in addresses {
                san.push(a.clone());
            }
            san.sort();
            san.dedup();
            let mut params = rcgen::CertificateParams::new(san).map_err(|e| format!("cert params: {e}"))?;
            params
                .distinguished_name
                .push(rcgen::DnType::CommonName, device_name.to_string());
            let key_pair = rcgen::KeyPair::generate().map_err(|e| format!("keygen: {e}"))?;
            let cert = params.self_signed(&key_pair).map_err(|e| format!("self-sign: {e}"))?;
            std::fs::write(&cert_path, cert.pem()).map_err(|e| format!("cert write: {e}"))?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = std::fs::set_permissions(&key_path, std::fs::Permissions::from_mode(0o600));
            }
            std::fs::write(&key_path, key_pair.serialize_pem()).map_err(|e| format!("key write: {e}"))?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = std::fs::set_permissions(&key_path, std::fs::Permissions::from_mode(0o600));
            }
        }

        let cert_pem = std::fs::read_to_string(&cert_path).map_err(|e| format!("cert read: {e}"))?;
        let key_pem = std::fs::read_to_string(&key_path).map_err(|e| format!("key read: {e}"))?;

        // Fingerprint over DER bytes (pinning).
        let fingerprint = {
            let mut cur = std::io::Cursor::new(cert_pem.as_bytes());
            let mut fp = String::new();
            for c in rustls_pemfile::certs(&mut cur) {
                if let Ok(first) = c {
                    let mut h = Sha256::new();
                    h.update(first.as_ref());
                    fp = hex::encode(h.finalize());
                    break;
                }
            }
            fp
        };

        let mut cert_cur = std::io::Cursor::new(cert_pem.as_bytes());
        let certs: Vec<rustls::pki_types::CertificateDer<'static>> = rustls_pemfile::certs(&mut cert_cur)
            .collect::<Result<Vec<_>, _>>()
            .map_err(|e| format!("cert parse: {e}"))?
            .into_iter()
            .map(|c| c.into_owned())
            .collect();
        let mut key_cur = std::io::Cursor::new(key_pem.as_bytes());
        let key = rustls_pemfile::private_key(&mut key_cur)
            .map_err(|e| format!("key parse: {e}"))?
            .ok_or_else(|| "no private key in key.pem".to_string())?;

        let provider = std::sync::Arc::new(rustls::crypto::ring::default_provider());
        let cfg = rustls::ServerConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .map_err(|e| format!("tls versions: {e}"))?
            .with_no_client_auth()
            .with_single_cert(certs, key)
            .map_err(|e| format!("server config: {e}"))?;

        Ok(TlsMaterial {
            cert_pem_path: cert_path,
            key_pem_path: key_path,
            fingerprint_sha256: fingerprint,
            server_config: Arc::new(cfg),
        })
    }
}

#[cfg(feature = "tls")]
pub use imp::{ensure_material, TlsMaterial};

/// Handle type stored by the gateway. `Arc<()>` placeholder when the tls
/// feature is disabled so the rest of the crate compiles unchanged.
#[cfg(feature = "tls")]
pub type ServerConfigHandle = std::sync::Arc<rustls::ServerConfig>;
#[cfg(not(feature = "tls"))]
pub type ServerConfigHandle = std::sync::Arc<()>;

#[cfg(not(feature = "tls"))]
pub struct TlsMaterial {
    pub fingerprint_sha256: String,
}

#[cfg(not(feature = "tls"))]
pub fn ensure_material(_dir: &std::path::Path, _name: &str, _addrs: &[String]) -> Result<TlsMaterial, String> {
    Err("tls feature disabled at build time".to_string())
}
