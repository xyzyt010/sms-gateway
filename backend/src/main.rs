//! Desktop/host binary: runs the exact same gateway core that ships inside
//! the Android app (via JNI), so Linux/macOS/Windows clients and integration
//! tests can be developed against it without a phone. On a phone there is no
//! telephony here — use the Kotlin app; `--simulate` fakes the SIM for tests.

use smsgateway_core::model::*;
use smsgateway_core::store;
use smsgateway_core::Gateway;
use std::path::PathBuf;

fn print_help() {
    println!(
        "smsgateway — fully local SMS gateway (host mode)\n\n\
USAGE:\n  smsgateway [OPTIONS]\n\n\
OPTIONS:\n  --data-dir <DIR>     Data directory (creds, messages, TLS cert). Default: ./smsgateway-data\n  --port <N>           API port. Default: 8080\n  --bind <IP[,IP..]>   Interface addresses to bind (repeatable/comma-sep). Default: loopback + primary LAN IP\n  --device-name <NAME> mDNS/discovery name. Default: hostname or sms-gateway\n  --no-tls               Serve plain HTTP instead of HTTPS (self-signed cert auto-generated otherwise)\n  --simulate           Fake SIM: enables POST /api/v1/dev/inject-sms and auto-sends queued SMS\n  --rotate             Regenerate credentials (prints new password/token once, invalidates old ones)\n  -h, --help           This help\n\n\
First run generates credentials and prints them ONCE. Only salted hashes are\nstored in <data-dir>/creds.json afterwards. No network access is required or used."
    );
}

fn primary_lan_ip() -> Option<String> {
    // UDP "connect" only selects a route locally; no packets are sent.
    let sock = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("192.168.0.1:80").ok()?;
    match sock.local_addr() {
        Ok(sa) => {
            let ip = sa.ip();
            if ip.is_unspecified() {
                None
            } else {
                Some(ip.to_string())
            }
        }
        Err(_) => None,
    }
}

fn hostname() -> String {
    std::env::var("HOSTNAME")
        .ok()
        .filter(|s| !s.is_empty())
        .or_else(|| std::fs::read_to_string("/etc/hostname").ok().map(|s| s.trim().to_string()).filter(|s| !s.is_empty()))
        .unwrap_or_else(|| "sms-gateway".to_string())
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut data_dir = std::env::var("SMSGATEWAY_DATA_DIR").ok().map(PathBuf::from);
    let mut port: u16 = 8080;
    let mut binds: Vec<String> = Vec::new();
    let mut device_name: Option<String> = None;
    let mut tls_enabled = true;
    let mut simulate = false;
    let mut rotate = false;

    let mut i = 0;
    while i < args.len() {
        let a = &args[i];
        let pair = |i: &mut usize| -> String {
            *i += 1;
            args.get(*i).cloned().unwrap_or_default()
        };
        match a.as_str() {
            "-h" | "--help" => {
                print_help();
                return;
            }
            "--data-dir" => data_dir = Some(PathBuf::from(pair(&mut i))),
            "--port" => port = pair(&mut i).parse().unwrap_or(8080),
            "--bind" => {
                for ip in pair(&mut i).split(',') {
                    let t = ip.trim().to_string();
                    if !t.is_empty() {
                        binds.push(t);
                    }
                }
            }
            "--device-name" => device_name = Some(pair(&mut i)),
            "--no-tls" => tls_enabled = false,
            "--simulate" => simulate = true,
            "--rotate" => rotate = true,
            other => {
                eprintln!("unknown argument: {other} (try --help)");
                std::process::exit(2);
            }
        }
        i += 1;
    }

    let data_dir = data_dir.unwrap_or_else(|| PathBuf::from("./smsgateway-data"));
    std::fs::create_dir_all(&data_dir).expect("create data dir");

    // ---- credentials (hashes only on disk) ----
    let creds_path = data_dir.join("creds.json");
    let secrets: PersistedSecrets = if rotate || !creds_path.exists() {
        let (username, password, token) = store::generate_credentials();
        let salt = store::random_salt_hex();
        let persisted = PersistedSecrets {
            username: username.clone(),
            salt_hex: salt.clone(),
            password_sha256_hex: store::hash_secret(&salt, &password),
            token_sha256_hex: store::hash_secret(&salt, &token),
        };
        std::fs::write(&creds_path, serde_json::to_string_pretty(&persisted).unwrap()).expect("write creds");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&creds_path, std::fs::Permissions::from_mode(0o600));
        }
        println!("========================================================================");
        println!("  SMSGateway credentials (shown ONCE — store them now, then log in):");
        println!("    username : {username}");
        println!("    password : {password}");
        println!("    token    : {token}");
        println!("  Only salted hashes were saved to {}", creds_path.display());
        println!("========================================================================");
        persisted
    } else {
        let raw = std::fs::read_to_string(&creds_path).expect("read creds.json");
        serde_json::from_str(&raw).expect("parse creds.json (delete it or pass --rotate to regenerate)")
    };

    // ---- interfaces ----
    if binds.is_empty() {
        binds.push("127.0.0.1".to_string());
        if let Some(ip) = primary_lan_ip() {
            if ip != "127.0.0.1" {
                binds.push(ip);
            }
        }
    }
    let interfaces: Vec<NetInterface> = binds
        .iter()
        .enumerate()
        .map(|(idx, ip)| {
            let loopback = ip == "127.0.0.1" || ip == "::1";
            NetInterface {
                name: if loopback { "lo".to_string() } else { format!("lan{idx}") },
                kind: if loopback { "loopback".to_string() } else { "other".to_string() },
                addresses: vec![ip.clone()],
                is_active: true,
                is_vpn: false,
                api_enabled: true,
                discovery_enabled: !loopback,
            }
        })
        .collect();

    let cfg = CoreConfig {
        device_name: device_name.unwrap_or_else(hostname),
        port,
        username: secrets.username.clone(),
        interfaces,
        tls_enabled,
        simulate,
        data_dir: data_dir.to_string_lossy().into_owned(),
        ..Default::default()
    };

    let gw = Gateway::with_hashed_auth(cfg, data_dir.clone(), secrets);
    if simulate {
        gw.set_sims(vec![SimInfo {
            slot: 0,
            subscription_id: 1,
            carrier: "simulated".to_string(),
            state: "ready".to_string(),
            phone_number: None,
        }]);
    }

    gw.start().unwrap_or_else(|e| {
        eprintln!("failed to start: {e}");
        std::process::exit(1);
    });

    let status = gw.status_json();
    println!("\nSMSGateway host mode listening (fully local, no internet needed):");
    if let Some(listeners) = status["listeners"].as_array() {
        for l in listeners {
            println!("  {}", l.as_str().unwrap_or(""));
        }
    }
    if let Some(fp) = status["tls_fingerprint_sha256"].as_str() {
        println!("  TLS SHA-256 fingerprint: {fp}");
    }
    if simulate {
        println!("  SIMULATE mode: POST /api/v1/dev/inject-sms is enabled (dev only).");
    }
    println!("  Press Ctrl-C to stop.\n");

    loop {
        std::thread::sleep(std::time::Duration::from_secs(3600));
    }
}
