//! Small dependency-free helpers: base64, percent-decoding, phone validation.

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

pub fn b64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity((data.len() + 2) / 3 * 4);
    for chunk in data.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(B64[(n >> 18) as usize & 63] as char);
        out.push(B64[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 { B64[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if chunk.len() > 2 { B64[n as usize & 63] as char } else { '=' });
    }
    out
}

pub fn b64_decode(s: &str) -> Option<Vec<u8>> {
    let mut vals = Vec::with_capacity(s.len());
    for c in s.bytes() {
        if c == b'=' {
            break;
        }
        if c.is_ascii_whitespace() {
            continue;
        }
        vals.push(match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            _ => return None,
        });
    }
    let mut out = Vec::with_capacity(vals.len() * 3 / 4);
    for chunk in vals.chunks(4) {
        let mut n: u32 = 0;
        for (i, v) in chunk.iter().enumerate() {
            n |= (*v as u32) << (18 - 6 * i);
        }
        out.push((n >> 16) as u8);
        if chunk.len() > 2 {
            out.push((n >> 8) as u8);
        }
        if chunk.len() > 3 {
            out.push(n as u8);
        }
    }
    Some(out)
}

pub fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
            if let Ok(v) = u8::from_str_radix(hex, 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(if bytes[i] == b'+' { b' ' } else { bytes[i] });
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Validates an SMS destination: optional leading '+', digits, spaces, '-',
/// '.', parentheses; 3..=32 chars, at least 3 digits. Short codes allowed.
pub fn validate_phone_number(to: &str) -> bool {
    let t = to.trim();
    if t.len() < 3 || t.len() > 32 {
        return false;
    }
    let mut digits = 0usize;
    for (i, c) in t.chars().enumerate() {
        match c {
            '0'..='9' => digits += 1,
            '+' => {
                if i != 0 {
                    return false;
                }
            }
            ' ' | '-' | '.' | '(' | ')' => {}
            '*' | '#' => {}
            _ => return false,
        }
    }
    digits >= 3 || t.contains('*') || t.contains('#')
}

/// Validates an API call destination: like an SMS destination (optional
/// leading '+', digits, spaces, '-', '.', parentheses; 3..=32 chars, at least
/// 3 digits) but MMI / service codes ('*', '#') are rejected. The API is not
/// a dialer and must never trigger carrier service codes; emergency numbers
/// are additionally rejected on-device (Android knows the local list).
pub fn validate_call_destination(to: &str) -> bool {
    let t = to.trim();
    if t.len() < 3 || t.len() > 32 {
        return false;
    }
    if t.contains('*') || t.contains('#') {
        return false;
    }
    let mut digits = 0usize;
    for (i, c) in t.chars().enumerate() {
        match c {
            '0'..='9' => digits += 1,
            '+' => {
                if i != 0 {
                    return false;
                }
            }
            ' ' | '-' | '.' | '(' | ')' => {}
            _ => return false,
        }
    }
    digits >= 3
}

/// Conservative emergency-number check for API-originated calls. Android owns
/// the authoritative per-country list (`TelephonyManager.isEmergencyNumber` /
/// `isPotentialEmergencyNumber`); the Android frontend re-checks before it
/// dispatches a call. This catches the most common emergency numbers so the
/// HTTP API refuses them early. Numbers in international `+` format are never
/// treated as emergencies.
pub fn is_probable_emergency_number(to: &str) -> bool {
    let t = to.trim();
    if t.starts_with('+') {
        return false;
    }
    let digits: String = t.chars().filter(|c| c.is_ascii_digit()).collect();
    if t.chars().any(|c| !matches!(c, '0'..='9' | ' ' | '-' | '.' | '(' | ')')) {
        return false;
    }
    matches!(
        digits.as_str(),
        "112" | "911" | "999" | "000" | "08" | "110" | "119" | "120" | "122" | "100" | "101" | "102" | "108" | "118" | "113" | "115"
    )
}

pub fn parse_query(qs: &str) -> std::collections::HashMap<String, String> {
    let mut m = std::collections::HashMap::new();
    for pair in qs.split('&') {
        if pair.is_empty() {
            continue;
        }
        let mut it = pair.splitn(2, '=');
        let k = percent_decode(it.next().unwrap_or(""));
        let v = percent_decode(it.next().unwrap_or(""));
        m.insert(k, v);
    }
    m
}

/// Sanitises a device name for DNS-SD hostnames: [a-z0-9-], max 32 chars.
pub fn dns_label(s: &str) -> String {
    let mut out: String = s
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() {
                c.to_ascii_lowercase()
            } else {
                '-'
            }
        })
        .collect();
    while out.contains("--") {
        out = out.replace("--", "-");
    }
    let out = out.trim_matches('-').to_string();
    if out.is_empty() {
        "sms-gateway".to_string()
    } else {
        out.chars().take(32).collect()
    }
}
