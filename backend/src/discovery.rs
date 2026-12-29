//! Local discovery: per-interface unicast UDP + mDNS/DNS-SD advertisement.
//!
//! Advertisements contain only: device name, service type, API port, scheme,
//! API version and interface addresses. Never credentials or SMS content.
//! Discovery can be disabled per interface (unicast) or entirely (no sockets).

use crate::model::*;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

#[derive(Clone)]
pub struct Advert {
    pub device_name: String,
    pub port: u16,
    pub scheme: String,
    /// (interface name, addresses) for API-enabled interfaces.
    pub listeners: Vec<(String, Vec<String>)>,
}

fn discovery_json(advert: &Advert) -> String {
    let ifaces: Vec<serde_json::Value> = advert
        .listeners
        .iter()
        .map(|(name, addrs)| serde_json::json!({"interface": name, "addresses": addrs}))
        .collect();
    serde_json::json!({
        "magic": DISCOVERY_MAGIC,
        "device": advert.device_name,
        "service": SERVICE_TYPE,
        "port": advert.port,
        "scheme": advert.scheme,
        "api_version": API_VERSION,
        "interfaces": ifaces,
    })
    .to_string()
}

fn bind_udp(addr: SocketAddr) -> Option<UdpSocket> {
    let domain = if addr.is_ipv6() {
        socket2::Domain::IPV6
    } else {
        socket2::Domain::IPV4
    };
    let sock = socket2::Socket::new(domain, socket2::Type::DGRAM, None).ok()?;
    sock.set_reuse_address(true).ok()?;
    sock.bind(&addr.into()).ok()?;
    let udp: UdpSocket = sock.into();
    udp.set_read_timeout(Some(Duration::from_millis(500))).ok()?;
    Some(udp)
}

/// Spawn one unicast discovery responder bound to a single interface address.
pub fn spawn_unicast_discovery(
    addr: IpAddr,
    advert: Advert,
    stop: Arc<AtomicBool>,
    log: Arc<dyn Fn(&str) + Send + Sync>,
) {
    let bind_addr = SocketAddr::new(addr, DISCOVERY_PORT);
    let sock = match bind_udp(bind_addr) {
        Some(s) => s,
        None => {
            log(&format!("discovery: cannot bind {bind_addr} (interface gone?)"));
            return;
        }
    };
    log(&format!("discovery: unicast responder on {bind_addr}"));
    std::thread::spawn(move || {
        let mut buf = [0u8; 2048];
        while !stop.load(Ordering::SeqCst) {
            match sock.recv_from(&mut buf) {
                Ok((n, src)) => {
                    let payload = String::from_utf8_lossy(&buf[..n]).into_owned();
                    if payload.contains(DISCOVERY_MAGIC) {
                        let resp = discovery_json(&advert);
                        let _ = sock.send_to(resp.as_bytes(), src);
                    }
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock || e.kind() == std::io::ErrorKind::TimedOut => {}
                Err(_) => {
                    if stop.load(Ordering::SeqCst) {
                        break;
                    }
                }
            }
        }
    });
}

// ---------------------------------------------------------------- mDNS

fn encode_name(name: &str) -> Vec<u8> {
    let mut out = Vec::new();
    for label in name.split('.') {
        if label.is_empty() {
            continue;
        }
        out.push(label.len() as u8);
        out.extend_from_slice(label.as_bytes());
    }
    out.push(0);
    out
}

fn rr(name: &[u8], rtype: u16, rdata: &[u8]) -> Vec<u8> {
    let mut v = Vec::new();
    v.extend_from_slice(name);
    v.extend_from_slice(&rtype.to_be_bytes());
    v.extend_from_slice(&0x8001u16.to_be_bytes()); // IN + cache-flush bit
    v.extend_from_slice(&120u32.to_be_bytes()); // TTL seconds
    v.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
    v.extend_from_slice(rdata);
    v
}

fn build_response(advert: &Advert) -> Vec<u8> {
    let host_label = crate::util::dns_label(&advert.device_name);
    let host = format!("{host_label}.local");
    let instance = format!("{}._smsgateway._tcp.local", advert.device_name.replace('.', "-"));
    let service = "_smsgateway._tcp.local";

    let host_enc = encode_name(&host);
    let inst_enc = encode_name(&instance);
    let svc_enc = encode_name(&service);

    let mut answers: Vec<Vec<u8>> = Vec::new();
    // PTR
    answers.push(rr(&svc_enc, 12, &inst_enc));
    // SRV
    let mut srv = Vec::new();
    srv.extend_from_slice(&0u16.to_be_bytes());
    srv.extend_from_slice(&0u16.to_be_bytes());
    srv.extend_from_slice(&advert.port.to_be_bytes());
    srv.extend_from_slice(&host_enc);
    answers.push(rr(&inst_enc, 33, &srv));
    // TXT
    let mut txt = Vec::new();
    for s in [
        format!("version={API_VERSION}"),
        format!("scheme={}", advert.scheme),
        format!("port={}", advert.port),
        "api=/api/v1".to_string(),
    ] {
        txt.push(s.len() as u8);
        txt.extend_from_slice(s.as_bytes());
    }
    answers.push(rr(&inst_enc, 16, &txt));
    // A / AAAA for every API-enabled address
    for (_, addrs) in &advert.listeners {
        for a in addrs {
            if let Ok(ip) = a.parse::<IpAddr>() {
                match ip {
                    IpAddr::V4(v4) => answers.push(rr(&host_enc, 1, &v4.octets())),
                    IpAddr::V6(v6) => answers.push(rr(&host_enc, 28, &v6.octets())),
                }
            }
        }
    }

    let mut pkt = Vec::new();
    pkt.extend_from_slice(&0u16.to_be_bytes()); // id
    pkt.extend_from_slice(&0x8400u16.to_be_bytes()); // flags: response, authoritative, no truncation
    pkt.extend_from_slice(&0u16.to_be_bytes()); // qd
    pkt.extend_from_slice(&(answers.len() as u16).to_be_bytes());
    pkt.extend_from_slice(&0u16.to_be_bytes()); // ns
    pkt.extend_from_slice(&0u16.to_be_bytes()); // ar
    for a in answers {
        pkt.extend_from_slice(&a);
    }
    pkt
}

fn query_matches(data: &[u8], advert: &Advert) -> bool {
    let service_enc = encode_name("_smsgateway._tcp.local");
    let host_label = crate::util::dns_label(&advert.device_name);
    let instance_enc = encode_name(&format!("{}._smsgateway._tcp.local", advert.device_name.replace('.', "-")));
    let host_enc = format!("{host_label}.local");
    // Heuristic (adequate for discovery): the full encoded QNAME appears.
    contains(data, &service_enc) || contains(data, &instance_enc) || contains(data, host_enc.as_bytes())
}

fn contains(hay: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() || needle.len() > hay.len() {
        return false;
    }
    hay.windows(needle.len()).any(|w| w == needle)
}

/// Spawn the mDNS responder/announcer (IPv4 multicast 224.0.0.251:5353).
/// On Android this requires a MulticastLock held by the Kotlin service;
/// unicast discovery remains available either way.
pub fn spawn_mdns(
    advert: Advert,
    iface_v4_addrs: Vec<Ipv4Addr>,
    stop: Arc<AtomicBool>,
    log: Arc<dyn Fn(&str) + Send + Sync>,
) {
    let bind_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), MDNS_PORT);
    let sock = match bind_udp(bind_addr) {
        Some(s) => s,
        None => {
            log(&format!("mdns: cannot bind udp/{MDNS_PORT}; unicast discovery still active"));
            return;
        }
    };
    let group: IpAddr = "224.0.0.251".parse().unwrap();
    let group4 = Ipv4Addr::new(224, 0, 0, 251);
    // Join the multicast group, preferring each enabled interface's address.
    // (std requires an explicit local interface address; 0.0.0.0 = default.)
    let mut joined = false;
    for ip in &iface_v4_addrs {
        if sock.join_multicast_v4(&group4, ip).is_ok() {
            joined = true;
        }
    }
    if !joined {
        let _ = sock.join_multicast_v4(&group4, &Ipv4Addr::UNSPECIFIED);
    }
    let _ = sock.set_multicast_loop_v4(true);
    log(&format!("mdns: announcing {} on udp/{MDNS_PORT}", advert.device_name));

    std::thread::spawn(move || {
        let group_sa = SocketAddr::new(group, MDNS_PORT);
        let packet = build_response(&advert);
        // Initial announcement burst.
        for _ in 0..3 {
            let _ = sock.send_to(&packet, group_sa);
            std::thread::sleep(Duration::from_millis(250));
        }
        let mut buf = [0u8; 2048];
        let mut last_announce = std::time::Instant::now();
        while !stop.load(Ordering::SeqCst) {
            match sock.recv_from(&mut buf) {
                Ok((n, src)) => {
                    if query_matches(&buf[..n], &advert) {
                        // Answer unicast back to the querier (works across
                        // networks that block multicast, e.g. some VPNs).
                        let _ = sock.send_to(&packet, src);
                    }
                }
                Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock || e.kind() == std::io::ErrorKind::TimedOut => {}
                Err(_) => {}
            }
            if last_announce.elapsed() >= Duration::from_secs(30) {
                let _ = sock.send_to(&packet, group_sa);
                last_announce = std::time::Instant::now();
            }
        }
        let _ = sock.leave_multicast_v4(&Ipv4Addr::new(224, 0, 0, 251), &Ipv4Addr::UNSPECIFIED);
    });
}
