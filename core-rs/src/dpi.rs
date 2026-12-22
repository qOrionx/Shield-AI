//! Ways to send the beginning of a TLS connection so that inspection on the way does not recognise the site.

use std::collections::{BTreeMap, HashMap};
use std::io;
use std::os::fd::AsRawFd;
use std::sync::RwLock;
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::time::{sleep, timeout};
use xray_transport::{BoxedTransportStream, TlsConnector};

use crate::net::{describe, Pipe, Resolver};
use crate::probe;
use crate::sniff;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Way {
    Plain,
    /// Two segments.
    Split,
    /// Two TLS records in two segments.
    Records,
    /// A byte of urgent data between two segments: inspection counts it, the site does not.
    Urgent,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum At {
    Byte(usize),
    Name,
    MidName,
}

#[derive(Debug, Clone, Copy)]
pub struct Strategy {
    pub name: &'static str,
    way: Way,
    at: At,
    delay_ms: u64,
}

const fn way(name: &'static str, way: Way, at: At, delay_ms: u64) -> Strategy {
    Strategy { name, way, at, delay_ms }
}

/// Best first, as seen in networks with strict inspection.
pub const STRATEGIES: [Strategy; 12] = [
    way("oob-midsld", Way::Urgent, At::MidName, 2),
    way("oob-sni", Way::Urgent, At::Name, 2),
    way("oob-1", Way::Urgent, At::Byte(1), 2),
    way("combo-tlsrec-split-sni", Way::Records, At::MidName, 3),
    way("tlsrec-sni", Way::Records, At::Name, 2),
    way("tlsrec-1", Way::Records, At::Byte(1), 2),
    way("tlsrec-5", Way::Records, At::Byte(5), 2),
    way("split-midsld", Way::Split, At::MidName, 3),
    way("split-sni", Way::Split, At::Name, 3),
    way("split-1", Way::Split, At::Byte(1), 3),
    way("split-2", Way::Split, At::Byte(2), 3),
    way("direct-plain", Way::Plain, At::Byte(1), 0),
];

pub fn find(name: &str) -> Strategy {
    STRATEGIES.into_iter().find(|s| s.name == name).unwrap_or(STRATEGIES[0])
}

/// Strategies that worked, by network and site.
#[derive(Default)]
pub struct Store(RwLock<HashMap<(String, String), String>>);

fn site(domain: &str) -> String {
    domain.trim().trim_end_matches('.').to_ascii_lowercase()
}

impl Store {
    pub fn set(&self, network: &str, domain: &str, strategy: &str) {
        self.0
            .write()
            .unwrap()
            .insert((network.trim().to_ascii_lowercase(), site(domain)), strategy.to_owned());
    }

    /// The strategy of the site or of a domain above it.
    pub fn get(&self, network: &str, domain: &str) -> Option<String> {
        let entries = self.0.read().unwrap();
        let network = network.trim().to_ascii_lowercase();
        let mut domain = site(domain);
        loop {
            if let Some(found) = entries.get(&(network.clone(), domain.clone())) {
                return Some(found.clone());
            }
            let (_, parent) = domain.split_once('.')?;
            if !parent.contains('.') {
                return None;
            }
            domain = parent.to_owned();
        }
    }

    pub fn snapshot(&self) -> BTreeMap<String, String> {
        let entries = self.0.read().unwrap();
        entries.iter().map(|((network, domain), s)| (format!("{network}|{domain}"), s.clone())).collect()
    }
}

/// Cuts one TLS record into two valid ones at `at`, counted from the end of the header.
fn split_record(raw: &[u8], at: usize) -> Option<(Vec<u8>, usize)> {
    if raw.len() < 7 || raw[0] != 0x16 || raw[1] != 3 {
        return None;
    }
    let len = usize::from(u16::from_be_bytes([raw[3], raw[4]]));
    if 5 + len > raw.len() || len < 2 {
        return None;
    }
    let at = if at >= len { len / 2 } else { at.max(1) };
    let mut out = Vec::with_capacity(raw.len() + 5);
    for part in [&raw[5..5 + at], &raw[5 + at..5 + len]] {
        out.extend_from_slice(&raw[..3]);
        out.extend_from_slice(&(part.len() as u16).to_be_bytes());
        out.extend_from_slice(part);
    }
    out.extend_from_slice(&raw[5 + len..]);
    Some((out, 5 + at))
}

fn split_offset(raw: &[u8], at: At) -> usize {
    if let Some(hello) = sniff::client_hello(raw) {
        return match at {
            At::Byte(n) => 5 + n,
            At::Name => hello.start + 1,
            At::MidName => hello.mid_sld,
        };
    }
    match at {
        At::Byte(n) => n.min(raw.len() - 1),
        At::Name | At::MidName => raw.len() / 2,
    }
}

/// Sends the first bytes of a connection the chosen way.
pub async fn send_first(stream: &mut TcpStream, raw: &[u8], strategy: Strategy) -> io::Result<()> {
    if raw.len() < 6 || strategy.way == Way::Plain {
        return stream.write_all(raw).await;
    }
    let at = split_offset(raw, strategy.at);
    let split;
    let (data, at) = match strategy.way {
        Way::Records => match split_record(raw, at.saturating_sub(5)) {
            Some((records, at)) => {
                split = records;
                (&split[..], at)
            }
            None => (raw, at),
        },
        _ => (raw, at),
    };
    if at == 0 || at >= data.len() {
        return stream.write_all(data).await;
    }
    stream.write_all(&data[..at]).await?;
    if strategy.way == Way::Urgent {
        // SAFETY: the descriptor belongs to the stream, the buffer is one byte long.
        unsafe { libc::send(stream.as_raw_fd(), [0u8].as_ptr().cast(), 1, libc::MSG_OOB) };
    }
    sleep(Duration::from_millis(strategy.delay_ms)).await;
    stream.write_all(&data[at..]).await
}

/// Wraps a connection whose first bytes are not known yet.
pub fn wrap(mut stream: TcpStream, strategy: Strategy) -> BoxedTransportStream {
    let (near, mut far) = tokio::io::duplex(32 * 1024);
    tokio::spawn(async move {
        let mut first = Vec::new();
        loop {
            match far.read_buf(&mut first).await {
                Ok(n) if n > 0 => {}
                _ => return,
            }
            let whole = first[0] != 0x16
                || first.len() >= 5
                    && first.len()
                        >= (5 + usize::from(u16::from_be_bytes([first[3], first[4]]))).min(4096);
            if whole {
                break;
            }
        }
        if send_first(&mut stream, &first, strategy).await.is_ok() {
            let _ = tokio::io::copy_bidirectional(&mut far, &mut stream).await;
        }
    });
    Box::new(Pipe(near))
}

/// Tries the strategies on a real handshake and remembers the fastest that works.
pub async fn autotune(
    store: &Store,
    resolver: &Resolver,
    tls: &TlsConnector,
    network: &str,
    domain: &str,
    port: u16,
    limit: Duration,
) -> Value {
    let mut candidates = Vec::new();
    let mut best: Option<(&str, u64)> = None;
    let until = Instant::now() + Duration::from_secs(40);
    for strategy in STRATEGIES {
        if Instant::now() > until {
            break;
        }
        let start = Instant::now();
        let result = timeout(limit, async {
            let stream = resolver.dial(domain, port, limit).await.map_err(|e| describe(&e))?;
            let stream = wrap(stream, strategy);
            let mut stream = probe::tls(tls, stream, domain).await?;
            let ask = format!("HEAD / HTTP/1.1\r\nHost: {domain}\r\nConnection: close\r\n\r\n");
            stream.write_all(ask.as_bytes()).await.map_err(|e| describe(&e))?;
            stream.flush().await.map_err(|e| describe(&e))?;
            let mut answer = [0; 5];
            stream.read_exact(&mut answer).await.map_err(|e| describe(&e))?;
            if &answer == b"HTTP/" { Ok(()) } else { Err("not an HTTP answer".to_owned()) }
        })
        .await
        .unwrap_or_else(|_| Err("timeout".to_owned()));
        let took = start.elapsed().as_millis() as u64;
        let error = result.as_ref().err().cloned().unwrap_or_default();
        candidates.push(json!({"strategy": strategy.name, "ok": result.is_ok(), "latencyMs": took, "error": error}));
        if result.is_ok() && best.is_none_or(|(_, latency)| took < latency) {
            best = Some((strategy.name, took));
            if took < 600 && strategy.way != Way::Plain {
                break;
            }
        }
    }
    if let Some((name, _)) = best {
        store.set(network, domain, name);
    }
    let (name, latency) = best.unwrap_or_default();
    json!({"domain": domain, "bestStrategy": name, "bestLatencyMs": latency, "ok": best.is_some(), "candidates": candidates})
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sniff::tests::hello;

    /// Joins the bodies of consecutive TLS records.
    fn unrecord(mut raw: &[u8]) -> (Vec<u8>, usize) {
        let (mut body, mut records) = (Vec::new(), 0);
        while raw.len() >= 5 {
            let len = usize::from(u16::from_be_bytes([raw[3], raw[4]]));
            body.extend_from_slice(&raw[5..5 + len]);
            raw = &raw[5 + len..];
            records += 1;
        }
        (body, records)
    }

    #[test]
    fn a_split_record_keeps_its_contents() {
        let raw = hello("www.youtube.com");
        for at in [0, 1, 5, 60, 5000] {
            let (split, _) = split_record(&raw, at).unwrap();
            assert_eq!(unrecord(&split), (raw[5..].to_vec(), 2));
        }
        assert!(split_record(b"GET / HTTP/1.1", 3).is_none());
    }

    #[test]
    fn a_site_takes_the_strategy_of_its_parent() {
        let store = Store::default();
        store.set("LTE", "googlevideo.com", "split-1");
        assert_eq!(store.get("lte", "rr1---sn.googlevideo.com.").as_deref(), Some("split-1"));
        assert_eq!(store.get("wifi", "googlevideo.com"), None);
        assert_eq!(store.get("lte", "com"), None);
    }

    #[tokio::test]
    async fn every_strategy_delivers_the_hello() {
        let raw = hello("www.youtube.com");
        for strategy in STRATEGIES {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            let stream = TcpStream::connect(addr).await.unwrap();
            stream.set_nodelay(true).unwrap();
            let (mut far, _) = listener.accept().await.unwrap();
            let mut near = wrap(stream, strategy);
            // The header comes apart from the body, as some libraries send it.
            near.write_all(&raw[..5]).await.unwrap();
            near.write_all(&raw[5..]).await.unwrap();
            near.shutdown().await.unwrap();
            let mut got = Vec::new();
            timeout(Duration::from_secs(5), far.read_to_end(&mut got)).await.unwrap().unwrap();
            assert_eq!(unrecord(&got).0, raw[5..], "{}", strategy.name);
        }
    }
}
