//! Checks of servers and sites, and downloads of subscriptions, over a chosen way.

use std::time::{Duration, Instant};

use futures_util::future::join_all;
use serde_json::{json, Value};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::timeout;
use xray_routing::Network;
use xray_transport::{BoxedTransportStream, TlsClientConfig, TlsConnector};

use crate::dpi::{self, Store};
use crate::engine::{target, Engine, Servers};
use crate::net::{describe, Resolver};

const REGION_BLOCKED: [&str; 10] = [
    "user location is not supported",
    "failed_precondition",
    "not available in your country",
    "not supported in your country",
    "unsupported region",
    "sorry/index",
    "country is not supported",
    "location is not supported",
    "gemini isn't currently supported",
    "this service is not available in your region",
];
const HEAD_MAX: usize = 64 * 1024;
const SPEED_GREETING: Duration = Duration::from_secs(4);
const SPEED_WARM: Duration = Duration::from_millis(300);
/// Less than this in all the time is not a speed but a server that does not work.
const SPEED_LEAST: usize = 32 * 1024;

pub async fn tls(tls: &TlsConnector, stream: BoxedTransportStream, host: &str) -> Result<BoxedTransportStream, String> {
    let config = TlsClientConfig {
        server_name: host.trim_matches(['[', ']']).to_owned(),
        allow_insecure: false,
        pinned_peer_cert_sha256: Vec::new(),
        verify_peer_cert_by_name: Vec::new(),
        alpn: vec!["http/1.1".to_owned()],
        fingerprint: None,
    };
    tls.connect_stream(stream, &config).await.map_err(|e| describe(&e))
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct Url {
    https: bool,
    host: String,
    port: u16,
    path: String,
}

impl Url {
    fn parse(text: &str) -> Option<Self> {
        let (scheme, rest) = text.trim().split_once("://")?;
        let https = match scheme.to_ascii_lowercase().as_str() {
            "https" => true,
            "http" => false,
            _ => return None,
        };
        let rest = rest.split('#').next()?;
        let (place, path) = rest.split_at(rest.find(['/', '?']).unwrap_or(rest.len()));
        let place = place.rsplit('@').next()?;
        let (host, port) = match place.rsplit_once(':') {
            Some((host, port)) if !port.contains(']') => (host, port.parse().ok()?),
            _ => (place, if https { 443 } else { 80 }),
        };
        if host.is_empty() {
            return None;
        }
        let path = if path.starts_with('/') { path.to_owned() } else { format!("/{path}") };
        Some(Self { https, host: host.to_owned(), port, path })
    }

    /// Where a redirect leads.
    fn join(&self, location: &str) -> Option<Self> {
        if location.contains("://") {
            return Self::parse(location);
        }
        if let Some(rest) = location.strip_prefix("//") {
            return Self::parse(&format!("{}://{rest}", if self.https { "https" } else { "http" }));
        }
        let location = location.split('#').next()?;
        let mut next = self.clone();
        next.path = if location.starts_with('/') {
            location.to_owned()
        } else {
            let path = self.path.split('?').next()?;
            if location.starts_with('?') {
                format!("{path}{location}")
            } else {
                format!("{}{location}", &path[..=path.rfind('/')?])
            }
        };
        Some(next)
    }

    fn place(&self) -> String {
        if self.port == if self.https { 443 } else { 80 } {
            self.host.clone()
        } else {
            format!("{}:{}", self.host, self.port)
        }
    }

    fn text(&self) -> String {
        format!("{}://{}{}", if self.https { "https" } else { "http" }, self.place(), self.path)
    }
}

struct Head {
    status: u16,
    headers: Vec<(String, String)>,
}

impl Head {
    fn parse(text: &str) -> Option<Self> {
        let mut lines = text.split("\r\n").flat_map(|l| l.split('\n'));
        let mut first = lines.next()?.split_ascii_whitespace();
        if !first.next()?.starts_with("HTTP/") {
            return None;
        }
        let status = first.next()?.parse().ok()?;
        let headers = lines
            .filter_map(|line| line.split_once(':'))
            .map(|(name, value)| (name.trim().to_ascii_lowercase(), value.trim().to_owned()))
            .collect();
        Some(Self { status, headers })
    }

    fn get(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(known, _)| known == name).map(|(_, value)| value.as_str())
    }
}

fn head_end(data: &[u8]) -> Option<usize> {
    data.windows(4).position(|w| w == b"\r\n\r\n").map(|at| at + 4)
}

/// Joins the pieces of a chunked body that have come so far; true once the last one is here.
fn unchunk(mut raw: &[u8]) -> (Vec<u8>, bool) {
    let mut body = Vec::new();
    loop {
        let Some(end) = raw.windows(2).position(|w| w == b"\r\n") else { return (body, false) };
        let size = std::str::from_utf8(&raw[..end])
            .ok()
            .and_then(|line| usize::from_str_radix(line.split(';').next()?.trim(), 16).ok());
        let Some(size) = size else { return (body, true) };
        if size == 0 {
            return (body, true);
        }
        raw = &raw[end + 2..];
        body.extend_from_slice(&raw[..size.min(raw.len())]);
        if raw.len() < size + 2 {
            return (body, false);
        }
        raw = &raw[size + 2..];
    }
}

/// A connection gathers speed at first; that part is counted apart.
#[derive(Default)]
struct Meter {
    total: usize,
    start: Option<Instant>,
    warm: Option<(usize, Instant)>,
    last: Option<Instant>,
}

impl Meter {
    fn add(&mut self, n: usize, now: Instant) {
        let start = *self.start.get_or_insert(now);
        self.total += n;
        self.last = Some(now);
        if self.warm.is_none() && now - start >= SPEED_WARM {
            self.warm = Some((self.total, now));
        }
    }

    fn speed(&self) -> Option<u64> {
        let (start, last) = (self.start?, self.last?);
        if self.total < SPEED_LEAST {
            return None;
        }
        // Without a good stretch after the warm-up the whole is counted.
        let (bytes, took) = match self.warm {
            Some((before, at)) if last - at >= SPEED_WARM => (self.total - before, last - at),
            _ => (self.total, last - start),
        };
        Some((bytes as f64 * 8.0 / 1000.0 / took.as_secs_f64().max(0.01)) as u64)
    }
}

pub struct Ways<'a> {
    pub engine: Option<&'a Engine>,
    pub store: &'a Store,
    pub resolver: &'a Resolver,
    pub tls: &'a TlsConnector,
    pub network: &'a str,
}

impl Ways<'_> {
    async fn dial(&self, ask: &Value, url: &Url, limit: Duration) -> Result<BoxedTransportStream, String> {
        let text = |name: &str| ask[name].as_str().unwrap_or_default();
        let key = text("serverKey");
        match text("mode") {
            "VPN" if key != "direct" => {
                let engine = self.engine.ok_or("proxy engine unavailable")?;
                engine.dial_tcp(key, &target(&url.host, url.port, Network::Tcp), true).await
            }
            mode => {
                let stream =
                    self.resolver.dial(&url.host, url.port, limit).await.map_err(|e| describe(&e))?;
                if mode != "DPI_BYPASS" {
                    return Ok(Box::new(stream));
                }
                let strategy = Some(text("strategy").to_owned())
                    .filter(|s| !s.is_empty())
                    .or_else(|| self.store.get(self.network, &url.host))
                    .unwrap_or_default();
                Ok(dpi::wrap(stream, dpi::find(&strategy)))
            }
        }
    }

    /// One request; the time is from the request to the first byte of the answer.
    async fn request(
        &self,
        ask: &Value,
        url: &Url,
        limit: Duration,
        body: Option<usize>,
    ) -> Result<(Head, Vec<u8>, Duration), String> {
        let mut stream = self.dial(ask, url, limit).await?;
        if url.https {
            stream = tls(self.tls, stream, &url.host).await?;
        }
        let mut headers = vec![
            ("Host", url.place()),
            ("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36".into()),
            ("Accept-Language", "en-US,en;q=0.9".into()),
            ("Connection", "close".into()),
        ];
        for (name, value) in ask["headers"].as_object().into_iter().flatten() {
            let value = value.as_str().unwrap_or_default();
            if name.contains(['\r', '\n', ':']) || value.contains(['\r', '\n']) {
                return Err("invalid header".to_owned());
            }
            headers.retain(|(known, _)| !known.eq_ignore_ascii_case(name));
            headers.push((name, value.to_owned()));
        }
        let method = if body.is_some() { "GET" } else { "HEAD" };
        let mut out = format!("{method} {} HTTP/1.1\r\n", url.path);
        for (name, value) in headers {
            out.push_str(&format!("{name}: {value}\r\n"));
        }
        out.push_str("\r\n");
        stream.write_all(out.as_bytes()).await.map_err(|e| describe(&e))?;
        stream.flush().await.map_err(|e| describe(&e))?;
        let asked = Instant::now();
        let mut rtt = Duration::ZERO;
        let mut data = Vec::with_capacity(4096);
        let (head, end) = loop {
            match stream.read_buf(&mut data).await {
                Ok(0) => return Err("EOF".to_owned()),
                Ok(_) => {}
                Err(e) => return Err(describe(&e)),
            }
            if rtt.is_zero() {
                rtt = asked.elapsed();
            }
            if let Some(end) = head_end(&data) {
                let head = Head::parse(&String::from_utf8_lossy(&data[..end])).ok_or("malformed HTTP response")?;
                if !(100..200).contains(&head.status) {
                    break (head, end);
                }
                data.drain(..end);
            } else if data.len() > HEAD_MAX {
                return Err("malformed HTTP response".to_owned());
            }
        };
        let mut raw = data.split_off(end);
        let max = body.unwrap_or(0);
        let chunked = head.get("transfer-encoding").is_some_and(|v| v.to_ascii_lowercase().contains("chunked"));
        let length: usize = head.get("content-length").and_then(|v| v.parse().ok()).unwrap_or(usize::MAX);
        let mut whole;
        loop {
            let done;
            (whole, done) = if chunked { unchunk(&raw) } else { (Vec::new(), raw.len() >= length) };
            let have = if chunked { whole.len() } else { raw.len() };
            // A connection cut in the middle still gives what has come, as before.
            if done || have >= max || !matches!(stream.read_buf(&mut raw).await, Ok(n) if n > 0) {
                break;
            }
        }
        let mut body = if chunked { whole } else { raw };
        body.truncate(max.min(length));
        Ok((head, body, rtt))
    }

    /// How fast a server gives what is downloaded, in kilobits per second; None - nothing could be downloaded. Stops at
    /// `max` bytes or after `limit`: the traffic of the user costs money.
    pub async fn speed(&self, key: &str, urls: &[String], max: usize, limit: Duration) -> Option<u64> {
        let ask = json!({"mode": "VPN", "serverKey": key});
        for url in urls.iter().filter_map(|url| Url::parse(url)) {
            let mut got = Meter::default();
            let _ = timeout(limit + SPEED_GREETING, self.download(&ask, &url, max, limit, &mut got)).await;
            if let Some(speed) = got.speed() {
                return Some(speed);
            }
        }
        None
    }

    async fn download(&self, ask: &Value, url: &Url, max: usize, limit: Duration, got: &mut Meter) -> Result<(), String> {
        let mut stream = self.dial(ask, url, SPEED_GREETING).await?;
        if url.https {
            stream = tls(self.tls, stream, &url.host).await?;
        }
        let request = format!(
            "GET {} HTTP/1.1\r\nHost: {}\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n",
            url.path,
            url.place()
        );
        stream.write_all(request.as_bytes()).await.map_err(|e| describe(&e))?;
        stream.flush().await.map_err(|e| describe(&e))?;
        let mut head = Vec::with_capacity(4096);
        let end = loop {
            if !matches!(stream.read_buf(&mut head).await, Ok(1..)) || head.len() > HEAD_MAX {
                return Err("malformed HTTP response".to_owned());
            }
            if let Some(end) = head_end(&head) {
                break end;
            }
        };
        // "Too many requests" is an answer too, but its few bytes measure nothing.
        if Head::parse(&String::from_utf8_lossy(&head[..end])).is_none_or(|head| head.status != 200) {
            return Err("refused".to_owned());
        }
        let start = Instant::now();
        got.add(head.len() - end, start);
        let mut buf = vec![0; 64 * 1024];
        while got.total < max && start.elapsed() < limit {
            let left = limit.saturating_sub(start.elapsed());
            match timeout(left, stream.read(&mut buf)).await {
                Ok(Ok(n @ 1..)) => got.add(n, Instant::now()),
                Ok(_) => break,
                Err(_) => {
                    got.last = Some(Instant::now());
                    break;
                }
            }
        }
        Ok(())
    }

    /// An HTTP(S) probe: whether the site opens, how fast, and whether it refuses the country.
    pub async fn probe(&self, ask: &Value) -> Value {
        let limit = match ask["timeoutMs"].as_u64() {
            Some(ms) if ms > 0 => Duration::from_millis(ms),
            _ => Duration::from_secs(6),
        };
        let max = ask["maxBytes"].as_u64().filter(|n| *n > 0).unwrap_or(16384) as usize;
        let read = ask["readBody"].as_bool().unwrap_or(false);
        let start = Instant::now();
        let failed = |error: String| json!({"ok": false, "latencyMs": start.elapsed().as_millis() as u64, "error": error});
        let Some(mut url) = Url::parse(ask["url"].as_str().unwrap_or_default()) else {
            return failed("invalid address".to_owned());
        };
        let fetch = async {
            let mut followed = 0;
            loop {
                let (head, body, rtt) = self.request(ask, &url, limit, read.then_some(max)).await?;
                let next = match head.status {
                    301 | 302 | 303 | 307 | 308 if followed < 5 => head.get("location").and_then(|to| url.join(to)),
                    _ => None,
                };
                match next {
                    Some(next) => url = next,
                    None => return Ok::<_, String>((head, body, rtt, url.text())),
                }
                followed += 1;
            }
        };
        let (head, body, rtt, address) = match timeout(limit, fetch).await {
            Ok(Ok(got)) => got,
            Ok(Err(error)) => return failed(error),
            Err(_) => return failed("timeout: no answer".to_owned()),
        };
        let took = start.elapsed().as_millis() as u64;
        let text = String::from_utf8_lossy(&body);
        let (lower, lower_address) = (text.to_lowercase(), address.to_lowercase());
        let refused = REGION_BLOCKED.iter().any(|mark| lower.contains(mark) || lower_address.contains(mark));
        // Ordinary probes stay short; a subscription asks for more explicitly.
        let snippet =
            if max <= 16384 && body.len() > 512 { String::from_utf8_lossy(&body[..512]) } else { text };
        json!({
            "ok": head.status > 0 && head.status < 500 && !refused,
            "statusCode": head.status,
            "latencyMs": took,
            "rttMs": (rtt.as_millis() as u64).max(1),
            "finalUrl": address,
            "bodySnippet": snippet,
            "regionBlocked": refused,
            "userInfo": head.get("subscription-userinfo").unwrap_or_default(),
        })
    }
}

/// Connects to all addresses at once and gives for each the milliseconds it took, or -1 without an answer: a cheap
/// filter before a real check through the tunnel.
pub async fn open_ports(resolver: &Resolver, addresses: Vec<(String, u16)>, limit: Duration) -> Vec<i64> {
    let limit = if limit.is_zero() { Duration::from_millis(2500) } else { limit };
    join_all(addresses.iter().map(|(host, port)| async move {
        let start = Instant::now();
        match resolver.dial(host, *port, limit).await {
            Ok(_) => (start.elapsed().as_millis() as i64).max(1),
            Err(_) => -1,
        }
    }))
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn addresses_and_redirects() {
        let url = Url::parse("https://user@Example.com/a/b?c=d#e").unwrap();
        assert_eq!((url.host.as_str(), url.port, url.path.as_str()), ("Example.com", 443, "/a/b?c=d"));
        assert_eq!(url.join("x?y").unwrap().text(), "https://Example.com/a/x?y");
        assert_eq!(url.join("/z").unwrap().text(), "https://Example.com/z");
        assert_eq!(url.join("//other:8443/q").unwrap().text(), "https://other:8443/q");
        assert_eq!(url.join("http://h").unwrap().text(), "http://h/");
        assert_eq!(Url::parse("http://[::1]:81/x").unwrap().port, 81);
        assert!(Url::parse("ftp://x").is_none());
    }

    #[test]
    fn a_chunked_body_is_joined() {
        assert_eq!(unchunk(b"4\r\nwiki\r\n5;x=y\r\npedia\r\n0\r\n\r\n"), (b"wikipedia".to_vec(), true));
        assert_eq!(unchunk(b"4\r\nwi"), (b"wi".to_vec(), false));
    }

    #[tokio::test]
    async fn a_probe_follows_redirects_and_reads_the_answer() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            for answer in [
                "HTTP/1.1 302 Found\r\nLocation: /next\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nSubscription-Userinfo: total=1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
            ] {
                let (mut stream, _) = listener.accept().await.unwrap();
                let mut asked = vec![0; 2048];
                let _ = stream.read(&mut asked).await.unwrap();
                stream.write_all(answer.as_bytes()).await.unwrap();
            }
        });
        let (store, resolver) = (Store::default(), Resolver::default());
        let tls = TlsConnector::system().unwrap();
        let ways = Ways { engine: None, store: &store, resolver: &resolver, tls: &tls, network: "" };
        let got = ways
            .probe(&json!({"mode": "DIRECT", "url": format!("http://127.0.0.1:{port}/"), "readBody": true, "timeoutMs": 3000}))
            .await;
        assert_eq!(got["ok"], true, "{got}");
        assert_eq!(got["bodySnippet"], "hello");
        assert_eq!(got["userInfo"], "total=1");
        assert!(got["finalUrl"].as_str().unwrap().ends_with("/next"));
        let none = ways.probe(&json!({"mode": "VPN", "serverKey": "x", "url": "https://a/"})).await;
        assert_eq!(none["ok"], false);
        assert_eq!(open_ports(&resolver, vec![("127.0.0.1".into(), 1)], Duration::from_secs(1)).await, [-1]);
    }

    #[tokio::test]
    async fn the_speed_of_a_download() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            while let Ok((mut stream, _)) = listener.accept().await {
                tokio::spawn(async move {
                    let mut asked = vec![0; 2048];
                    let n = stream.read(&mut asked).await.unwrap();
                    if asked[..n].starts_with(b"GET /busy") {
                        let _ = stream.write_all(b"HTTP/1.1 429 Too Many Requests\r\n\r\nwait").await;
                        return;
                    }
                    let slow = asked[..n].starts_with(b"GET /slow");
                    let _ = stream.write_all(b"HTTP/1.1 200 OK\r\n\r\n").await;
                    let mut tick = tokio::time::interval(Duration::from_millis(20));
                    loop {
                        tick.tick().await;
                        if stream.write_all(&vec![1; if slow { 100 } else { 20_000 }]).await.is_err() {
                            return;
                        }
                    }
                });
            }
        });
        let (store, resolver) = (Store::default(), Resolver::default());
        let tls = TlsConnector::system().unwrap();
        let ways = Ways { engine: None, store: &store, resolver: &resolver, tls: &tls, network: "" };
        let urls = |paths: &[&str]| paths.iter().map(|path| format!("http://127.0.0.1:{port}/{path}")).collect::<Vec<_>>();
        let second = Duration::from_secs(1);
        let speed = ways.speed("direct", &urls(&["busy", "file"]), 5_000_000, second).await.unwrap();
        assert!((6000..10_000).contains(&speed), "a megabyte in a second: {speed}");
        let start = Instant::now();
        ways.speed("direct", &urls(&["file"]), 200_000, second).await.unwrap();
        assert!(start.elapsed() < Duration::from_millis(600), "no more is taken than allowed");
        assert_eq!(ways.speed("direct", &urls(&["slow", "busy"]), 5_000_000, second).await, None);
    }
}
