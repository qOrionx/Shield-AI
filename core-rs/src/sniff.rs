//! Names of sites in the first bytes of a connection and in DNS messages.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

fn be16(b: &[u8], at: usize) -> Option<usize> {
    Some(usize::from(u16::from_be_bytes([*b.get(at)?, *b.get(at + 1)?])))
}

/// Where the site name lies inside a ClientHello.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClientHello {
    pub name: String,
    pub start: usize,
    /// The middle of the second-level domain.
    pub mid_sld: usize,
}

pub fn client_hello(buf: &[u8]) -> Option<ClientHello> {
    if buf.len() < 43 || buf[0] != 0x16 || buf[1] != 3 || buf[5] != 1 {
        return None;
    }
    let end = (5 + be16(buf, 3)?).min(buf.len());
    let buf = &buf[..end];
    let mut pos = 9 + 34;
    pos += 1 + usize::from(*buf.get(pos)?);
    pos += 2 + be16(buf, pos)?;
    pos += 1 + usize::from(*buf.get(pos)?);
    let extensions_end = (pos + 2 + be16(buf, pos)?).min(end);
    pos += 2;
    while pos + 4 <= extensions_end {
        let (kind, len) = (be16(buf, pos)?, be16(buf, pos + 2)?);
        pos += 4;
        if pos + len > extensions_end {
            return None;
        }
        if kind == 0 {
            let list_end = (pos + 2 + be16(buf, pos)?).min(pos + len);
            let mut at = pos + 2;
            while at + 3 <= list_end {
                let (kind, len) = (buf[at], be16(buf, at + 1)?);
                at += 3;
                if at + len > list_end {
                    return None;
                }
                if kind == 0 && len > 0 {
                    let name = String::from_utf8_lossy(&buf[at..at + len]).to_ascii_lowercase();
                    let mid_sld = at + mid_sld(&name);
                    return Some(ClientHello { name, start: at, mid_sld });
                }
                at += len;
            }
        }
        pos += len;
    }
    None
}

fn mid_sld(host: &str) -> usize {
    let parts: Vec<&str> = host.split('.').collect();
    if parts.len() < 2 {
        return host.len() / 2;
    }
    let sld = parts.len() - 2;
    let offset: usize = parts[..sld].iter().map(|p| p.len() + 1).sum();
    if parts[sld].len() <= 1 {
        offset
    } else {
        offset + parts[sld].len() / 2
    }
}

/// Whether the whole ClientHello is here, so that it can be sent again over another connection.
pub fn hello_complete(buf: &[u8]) -> bool {
    if buf.len() < 9 || buf[0] != 0x16 || buf[1] != 3 || buf[5] != 1 {
        return false;
    }
    let record = usize::from(u16::from_be_bytes([buf[3], buf[4]]));
    let body = usize::from(buf[6]) << 16 | usize::from(buf[7]) << 8 | usize::from(buf[8]);
    buf.len() >= 5 + record && record >= 4 + body
}

/// Whether the first bytes may be sent again when they got no answer. A form on a plain page must not be sent twice,
/// and without any bytes the site speaks first.
pub fn may_repeat(first: &[u8]) -> bool {
    !first.is_empty() && ![&b"POST "[..], b"PUT ", b"PATCH ", b"DELETE "].iter().any(|word| first.starts_with(word))
}

pub fn http_host(buf: &[u8]) -> Option<String> {
    const METHODS: [&[u8]; 8] = [
        b"GET ", b"POST ", b"HEAD ", b"PUT ", b"DELETE ", b"PATCH ", b"OPTIONS ", b"CONNECT ",
    ];
    if buf.len() < 16 || !METHODS.iter().any(|m| buf.starts_with(m)) {
        return None;
    }
    let text = String::from_utf8_lossy(buf);
    for line in text.split("\r\n").skip(1) {
        if line.is_empty() {
            return None;
        }
        if let Some((name, value)) = line.split_once(':') {
            if name.eq_ignore_ascii_case("host") {
                let mut host = value.trim();
                if !host.starts_with('[') {
                    host = host.split(':').next().unwrap_or(host);
                }
                let host = host.trim_end_matches('.').to_ascii_lowercase();
                return (!host.is_empty()).then_some(host);
            }
        }
    }
    None
}

// ---- DNS ----

/// The position after the name that starts at `pos`.
pub fn skip_name(msg: &[u8], mut pos: usize) -> Option<usize> {
    loop {
        let len = usize::from(*msg.get(pos)?);
        if len == 0 {
            return Some(pos + 1);
        }
        if len & 0xC0 == 0xC0 {
            return Some(pos + 2);
        }
        pos += 1 + len;
    }
}

/// The first question of a query: its name and type.
pub fn dns_question(msg: &[u8]) -> Option<(String, u16)> {
    if msg.len() < 12 || be16(msg, 4)? == 0 {
        return None;
    }
    let mut pos = 12;
    let mut name = String::new();
    loop {
        let len = usize::from(*msg.get(pos)?);
        pos += 1;
        if len == 0 {
            break;
        }
        if len & 0xC0 != 0 {
            return None;
        }
        if !name.is_empty() {
            name.push('.');
        }
        name.push_str(&String::from_utf8_lossy(msg.get(pos..pos + len)?).to_ascii_lowercase());
        pos += len;
    }
    let kind = be16(msg, pos)? as u16;
    be16(msg, pos + 2)?;
    (!name.is_empty()).then_some((name, kind))
}

/// Addresses of an answer.
pub fn dns_addresses(msg: &[u8]) -> Vec<IpAddr> {
    let mut out = Vec::new();
    let mut walk = || -> Option<()> {
        let mut pos = 12;
        for _ in 0..be16(msg, 4)? {
            pos = skip_name(msg, pos)? + 4;
        }
        for _ in 0..be16(msg, 6)? {
            pos = skip_name(msg, pos)?;
            let (kind, len) = (be16(msg, pos)?, be16(msg, pos + 8)?);
            let data = msg.get(pos + 10..pos + 10 + len)?;
            if let (1, Ok(ip)) = (kind, <[u8; 4]>::try_from(data)) {
                out.push(Ipv4Addr::from(ip).into());
            } else if let (28, Ok(ip)) = (kind, <[u8; 16]>::try_from(data)) {
                out.push(Ipv6Addr::from(ip).into());
            }
            pos += 10 + len;
        }
        Some(())
    };
    let _ = walk();
    out
}

pub fn dns_query(domain: &str, kind: u16) -> Option<Vec<u8>> {
    let mut q = vec![0x5a, 0x17, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0];
    for label in domain.trim_end_matches('.').split('.') {
        if label.is_empty() || label.len() > 63 {
            return None;
        }
        q.push(label.len() as u8);
        q.extend_from_slice(label.as_bytes());
    }
    q.push(0);
    q.extend_from_slice(&kind.to_be_bytes());
    q.extend_from_slice(&[0, 1]);
    Some(q)
}

/// "There is no such record", in reply to `query`.
pub fn dns_empty_reply(query: &[u8]) -> Option<Vec<u8>> {
    let end = skip_name(query, 12)? + 4;
    let mut out = query.get(..end)?.to_vec();
    out[2] = 0x81;
    out[3] = 0x80;
    out[6..12].fill(0);
    Some(out)
}

/// Sites that open inside the country, looked up at the operator's own DNS server.
pub fn is_russian(domain: &str) -> bool {
    const ZONES: [&str; 7] = [".ru", ".su", ".rf", ".xn--p1ai", ".moscow", ".tatar", ".xn--80adxhks"];
    const SITES: [&str; 9] = [
        "vk.com", "vk.me", "userapi.com", "vk-portal.net", "yandex.net", "yandex.com",
        "yastatic.net", "vkuseraudio.net", "vkuservideo.net",
    ];
    let d = domain.trim_end_matches('.').to_ascii_lowercase();
    ZONES.iter().any(|z| d.ends_with(z))
        || SITES
            .iter()
            .any(|s| d == *s || d.strip_suffix(s).is_some_and(|rest| rest.ends_with('.')))
}

#[cfg(test)]
pub mod tests {
    use super::*;

    pub fn hello(name: &str) -> Vec<u8> {
        let mut sni = vec![0, 0];
        let n = name.len() as u16;
        sni.extend((n + 5).to_be_bytes());
        sni.extend((n + 3).to_be_bytes());
        sni.push(0);
        sni.extend(n.to_be_bytes());
        sni.extend(name.as_bytes());
        let mut body = vec![3, 3];
        body.extend([7; 32]);
        body.push(0);
        body.extend([0, 2, 0x13, 1, 1, 0]);
        body.extend((sni.len() as u16).to_be_bytes());
        body.extend(sni);
        let mut out = vec![0x16, 3, 1];
        out.extend((body.len() as u16 + 4).to_be_bytes());
        out.extend([1, 0]);
        out.extend((body.len() as u16).to_be_bytes());
        out.extend(body);
        out
    }

    #[test]
    fn finds_the_site_in_a_client_hello() {
        let raw = hello("www.Example.com");
        let info = client_hello(&raw).unwrap();
        assert_eq!(info.name, "www.example.com");
        assert_eq!(&raw[info.start..info.start + 3], b"www");
        assert_eq!(info.mid_sld, info.start + 4 + 3);
        assert!(hello_complete(&raw));
        assert!(!hello_complete(&raw[..raw.len() - 1]));
        assert!(client_hello(&raw[..20]).is_none());
    }

    #[test]
    fn finds_the_host_of_a_plain_request() {
        assert_eq!(
            http_host(b"GET / HTTP/1.1\r\nA: b\r\nHOST: Ya.Ru:80\r\n\r\n").as_deref(),
            Some("ya.ru")
        );
        assert_eq!(http_host(b"HELLO WORLD, HOST: x\r\n\r\n"), None);
    }

    #[test]
    fn reads_dns() {
        let q = dns_query("Mail.Ru", 28).unwrap();
        assert_eq!(dns_question(&q), Some(("mail.ru".into(), 28)));
        let empty = dns_empty_reply(&q).unwrap();
        assert_eq!(empty.len(), q.len());
        assert!(dns_addresses(&empty).is_empty());
        let mut answer = empty.clone();
        answer[7] = 1;
        answer.extend([0xC0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4]);
        assert_eq!(dns_addresses(&answer), [IpAddr::from([1, 2, 3, 4])]);
        assert!(dns_question(&q[..15]).is_none());
        assert!(is_russian("lenta.ru.") && is_russian("m.vk.com") && !is_russian("notvk.com"));
    }
}
