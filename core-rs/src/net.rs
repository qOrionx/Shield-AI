//! Sockets that go past the VPN, and names looked up for the core itself.

use std::collections::HashMap;
use std::io;
use std::net::{IpAddr, SocketAddr, SocketAddrV6};
use std::os::fd::AsRawFd;
use std::pin::Pin;
use std::sync::{Mutex, RwLock};
use std::task::{Context, Poll};
use std::time::{Duration, Instant};

use tokio::io::{AsyncRead, AsyncWrite, DuplexStream, ReadBuf};
use tokio::net::{TcpSocket, TcpStream, UdpSocket};
use tokio::time::timeout;
use xray_transport::{
    DnsLookup, DnsResolver, SocketHandle, SocketProtector, TransportError, TransportStream,
};

use crate::{dns, hooks, sniff};

pub struct Protector;

impl SocketProtector for Protector {
    fn protect(&self, socket: SocketHandle) -> io::Result<()> {
        protect(socket.raw() as i32)
    }
}

fn protect(fd: i32) -> io::Result<()> {
    if hooks::protect(fd) {
        Ok(())
    } else {
        Err(io::Error::new(io::ErrorKind::PermissionDenied, "socket is not let past the VPN"))
    }
}

/// How the application names failures: "timeout" and "reset" are told from the rest by these words.
pub fn describe(error: &dyn std::error::Error) -> String {
    let mut text = error.to_string();
    let mut source = error.source();
    while let Some(cause) = source {
        let cause_text = cause.to_string();
        if !text.contains(&cause_text) {
            text = format!("{text}: {cause_text}");
        }
        source = cause.source();
    }
    if text.contains("timed out") && !text.contains("timeout") {
        text = format!("timeout: {text}");
    }
    text
}

fn timed_out(what: &str) -> io::Error {
    io::Error::new(io::ErrorKind::TimedOut, format!("timeout: {what}"))
}

/// A TCP connection past the VPN. Without keepalive, as if there were no VPN at all: an application that needs its
/// idle connections alive sends its own, and probes of ours would only wake the modem up.
pub async fn dial_tcp(addr: SocketAddr, limit: Duration) -> io::Result<TcpStream> {
    let socket = if addr.is_ipv4() { TcpSocket::new_v4()? } else { TcpSocket::new_v6()? };
    protect(socket.as_raw_fd())?;
    socket.set_nodelay(true)?;
    timeout(limit, socket.connect(addr)).await.map_err(|_| timed_out("no connection"))?
}

pub async fn dial_udp(addr: SocketAddr) -> io::Result<UdpSocket> {
    let any: SocketAddr =
        if addr.is_ipv4() { ([0, 0, 0, 0], 0).into() } else { ([0u16; 8], 0).into() };
    let socket = std::net::UdpSocket::bind(any)?;
    protect(socket.as_raw_fd())?;
    socket.set_nonblocking(true)?;
    let socket = UdpSocket::from_std(socket)?;
    socket.connect(addr).await?;
    Ok(socket)
}

/// Address of a DNS server given by Android, a zone of a link-local one included.
pub fn dns_server(text: &str) -> Option<SocketAddr> {
    if let Some((ip, zone)) = text.split_once('%') {
        let ip = ip.parse().ok()?;
        let scope = zone.parse().unwrap_or_else(|_| {
            let name = std::ffi::CString::new(zone).unwrap_or_default();
            // SAFETY: the name is a NUL-terminated string that outlives the call.
            unsafe { libc::if_nametoindex(name.as_ptr()) }
        });
        return Some(SocketAddrV6::new(ip, 53, 0, scope).into());
    }
    text.parse::<IpAddr>().ok().map(|ip| SocketAddr::new(ip, 53))
}

/// Asks a DNS server directly. UDP may lose a packet, so the question is sent twice.
pub async fn ask_dns(server: SocketAddr, query: &[u8]) -> Option<Vec<u8>> {
    let socket = dial_udp(server).await.ok()?;
    let mut answer = vec![0; 4096];
    for _ in 0..2 {
        socket.send(query).await.ok()?;
        let until = tokio::time::Instant::now() + Duration::from_millis(1500);
        while let Ok(got) = tokio::time::timeout_at(until, socket.recv(&mut answer)).await {
            let n = got.ok()?;
            if n >= 12 && answer[..2] == query[..2] {
                answer.truncate(n);
                return Some(answer);
            }
        }
    }
    None
}

/// A spare for the DNS server of the network: a hotspot may name itself as one and never answer.
const SPARE_DNS: [[u8; 4]; 2] = [[77, 88, 8, 8], [77, 88, 8, 1]];
/// How long the network's own server is asked alone. Only it knows the names of an internal network.
const SPARE_AFTER: Duration = Duration::from_millis(400);
/// A server that kept silent is not waited for during this time, but it is still asked.
const SILENT_FOR: Duration = Duration::from_secs(60);

/// The server that kept silent last, and until when it is remembered.
type Silent = Mutex<Option<(SocketAddr, Instant)>>;

/// Asks the DNS server of the network, and a public one when that one keeps silent.
pub async fn ask_local_dns(server: SocketAddr, query: &[u8]) -> Option<Vec<u8>> {
    static SILENT: Silent = Mutex::new(None);
    if server.ip().is_loopback() {
        return ask_dns(server, query).await;
    }
    let spare = SPARE_DNS.map(|ip| SocketAddr::from((ip, 53))).into_iter().find(|spare| *spare != server)?;
    ask_with_spare(&SILENT, server, spare, query).await
}

async fn ask_with_spare(silent: &Silent, server: SocketAddr, spare: SocketAddr, query: &[u8]) -> Option<Vec<u8>> {
    let known = silent.lock().unwrap().is_some_and(|(who, until)| who == server && Instant::now() < until);
    let mark = |is_silent: bool| {
        *silent.lock().unwrap() = is_silent.then(|| (server, Instant::now() + SILENT_FOR));
    };
    let own = ask_dns(server, query);
    tokio::pin!(own);
    let mut own_failed = false;
    if !known {
        match timeout(SPARE_AFTER, &mut own).await {
            Ok(Some(answer)) => return Some(answer),
            Ok(None) => own_failed = true,
            Err(_) => {}
        }
    }
    let other = ask_dns(spare, query);
    tokio::pin!(other);
    let mut second = None;
    let mut other_done = false;
    while !(own_failed && other_done) {
        tokio::select! {
            answer = &mut own, if !own_failed => match answer {
                Some(answer) => {
                    mark(false);
                    return Some(answer);
                }
                None => own_failed = true,
            },
            answer = &mut other, if !other_done => {
                other_done = true;
                // "No such name" may be wrong about an internal network, so its own server gets time to object.
                if answer.as_ref().is_some_and(|a| known || a[3] & 15 == 0) {
                    mark(true);
                    return answer;
                }
                second = answer;
            }
        }
    }
    if second.is_some() {
        mark(true);
    }
    second
}

#[derive(Clone, Copy)]
pub struct LocalDns {
    pub server: SocketAddr,
    pub ipv6: bool,
    /// Android knows nothing about our interface: its own resolver would bring our questions back into the tunnel.
    pub root: bool,
}

struct Known {
    ips: Vec<IpAddr>,
    until: Instant,
}

/// Looks names up for the core itself: a server must be found without asking through that very server.
#[derive(Default)]
pub struct Resolver {
    local: RwLock<Option<LocalDns>>,
    known: Mutex<HashMap<String, Known>>,
}

const STALE_FOR: Duration = Duration::from_secs(6 * 3600);

impl Resolver {
    pub fn set_local(&self, local: Option<LocalDns>) {
        *self.local.write().unwrap() = local;
    }

    /// Answers of the previous network may be wrong here; they stay only for the case when nobody answers.
    pub fn network_changed(&self) {
        let now = Instant::now();
        for known in self.known.lock().unwrap().values_mut() {
            known.until = known.until.min(now);
        }
    }

    pub async fn lookup(&self, host: &str) -> io::Result<Vec<IpAddr>> {
        let host = host.trim_matches(['[', ']']).trim_end_matches('.').to_ascii_lowercase();
        if let Ok(ip) = host.parse() {
            return Ok(vec![ip]);
        }
        let now = Instant::now();
        if let Some(known) = self.known.lock().unwrap().get(&host) {
            if now < known.until {
                return Ok(known.ips.clone());
            }
        }
        let local = *self.local.read().unwrap();
        let mut found = match local {
            Some(local) => ask_all(local, &host).await,
            None => None,
        };
        if found.is_none() && local.is_none_or(|local| !local.root) {
            if let Ok(Ok(ips)) =
                timeout(Duration::from_secs(5), tokio::net::lookup_host((host.as_str(), 0))).await
            {
                let ips: Vec<IpAddr> = ips.map(|addr| addr.ip()).collect();
                found = (!ips.is_empty()).then_some((ips, dns::MIN_TTL));
            }
        }
        let mut cache = self.known.lock().unwrap();
        if let Some((ips, ttl)) = found {
            if cache.len() >= 512 {
                cache.clear();
            }
            cache.insert(host, Known { ips: ips.clone(), until: now + ttl });
            return Ok(ips);
        }
        match cache.get(&host) {
            Some(known) if now < known.until + STALE_FOR => Ok(known.ips.clone()),
            _ => Err(io::Error::new(io::ErrorKind::NotFound, format!("no address for {host}"))),
        }
    }

    /// Connects to the first address that answers.
    pub async fn dial(&self, host: &str, port: u16, limit: Duration) -> io::Result<TcpStream> {
        let all = async {
            let ips = self.lookup(host).await?;
            let mut last = timed_out("no connection");
            for (i, ip) in ips.iter().enumerate() {
                let each = if i + 1 < ips.len() { limit.min(Duration::from_secs(2)) } else { limit };
                match dial_tcp(SocketAddr::new(*ip, port), each).await {
                    Ok(stream) => return Ok(stream),
                    Err(e) => last = e,
                }
            }
            Err(last)
        };
        timeout(limit, all).await.map_err(|_| timed_out("no connection"))?
    }
}

async fn ask_all(local: LocalDns, host: &str) -> Option<(Vec<IpAddr>, Duration)> {
    let ask = |kind| async move {
        let answer = ask_local_dns(local.server, &sniff::dns_query(host, kind)?).await?;
        let (ttl, _) = dns::lifetime(&answer)?;
        Some((sniff::dns_addresses(&answer), ttl))
    };
    let (v4, v6) = tokio::join!(ask(1), async { if local.ipv6 { ask(28).await } else { None } });
    let (mut ips, mut ttl) = v4.unwrap_or((Vec::new(), dns::MAX_TTL));
    if let Some((more, other)) = v6 {
        ips.extend(more);
        ttl = ttl.min(other);
    }
    (!ips.is_empty()).then_some((ips, ttl))
}

#[async_trait::async_trait]
impl DnsResolver for Resolver {
    async fn resolve(&self, domain: &str, port: u16) -> Result<SocketAddr, TransportError> {
        let ips = self.lookup(domain).await.map_err(TransportError::Tcp)?;
        Ok(SocketAddr::new(ips[0], port))
    }

    async fn resolve_all(&self, domain: &str, port: u16) -> Result<DnsLookup, TransportError> {
        let ips = self.lookup(domain).await.map_err(TransportError::Tcp)?;
        Ok(DnsLookup::new(ips.into_iter().map(|ip| SocketAddr::new(ip, port)), None))
    }
}

/// One end of a pipe inside the core.
pub struct Pipe(pub DuplexStream);

impl AsyncRead for Pipe {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_read(cx, buf)
    }
}

impl AsyncWrite for Pipe {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.0).poll_write(cx, buf)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_shutdown(cx)
    }
}

impl TransportStream for Pipe {
    fn poll_read_direct(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        self.poll_read(cx, buf)
    }
    fn poll_write_direct(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        self.poll_write(cx, buf)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::dns::tests::answer;

    const OWN: [u8; 4] = [10, 0, 0, 1];
    const SPARE: [u8; 4] = [10, 0, 0, 2];

    /// A DNS server on this computer: answers with the address after a delay, says "no such name", or keeps silent.
    async fn server(delay: u64, reply: Option<Option<[u8; 4]>>) -> SocketAddr {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = socket.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0; 512];
            while let Ok((n, from)) = socket.recv_from(&mut buf).await {
                let Some(reply) = reply else { continue };
                tokio::time::sleep(Duration::from_millis(delay)).await;
                let out = if let Some(ip) = reply {
                    answer(&buf[..n], 60, ip)
                } else {
                    let mut out = sniff::dns_empty_reply(&buf[..n]).unwrap();
                    out[3] = out[3] & 0xf0 | 3;
                    out
                };
                let _ = socket.send_to(&out, from).await;
            }
        });
        addr
    }

    async fn ask(silent: &Silent, own: SocketAddr, spare: SocketAddr) -> (Vec<IpAddr>, u8, Duration) {
        let start = Instant::now();
        let got = ask_with_spare(silent, own, spare, &sniff::dns_query("ya.ru", 1).unwrap()).await.unwrap();
        (sniff::dns_addresses(&got), got[3] & 15, start.elapsed())
    }

    #[tokio::test]
    async fn a_silent_server_of_the_network_has_a_spare() {
        let silent = Silent::default();
        let (own, spare) = (server(0, None).await, server(0, Some(Some(SPARE))).await);
        let (ips, _, took) = ask(&silent, own, spare).await;
        assert_eq!(ips, [IpAddr::from(SPARE)]);
        assert!(took >= SPARE_AFTER && took < Duration::from_millis(1200), "{took:?}");
        let (ips, _, took) = ask(&silent, own, spare).await;
        assert_eq!(ips, [IpAddr::from(SPARE)]);
        assert!(took < Duration::from_millis(300), "a known silent server is not waited for: {took:?}");
    }

    #[tokio::test]
    async fn the_server_of_the_network_comes_first() {
        let silent = Silent::default();
        let (own, spare) = (server(100, Some(Some(OWN))).await, server(0, Some(Some(SPARE))).await);
        assert_eq!(ask(&silent, own, spare).await.0, [IpAddr::from(OWN)]);
        assert!(silent.lock().unwrap().is_none());
    }

    #[tokio::test]
    async fn an_internal_name_waits_for_its_own_server() {
        let (own, spare) = (server(700, Some(Some(OWN))).await, server(0, Some(None)).await);
        assert_eq!(ask(&Silent::default(), own, spare).await.0, [IpAddr::from(OWN)]);
    }

    #[tokio::test]
    async fn no_such_name_is_an_answer_when_nobody_objects() {
        let (own, spare) = (server(0, None).await, server(0, Some(None)).await);
        let (ips, code, _) = ask(&Silent::default(), own, spare).await;
        assert!(ips.is_empty() && code == 3);
    }

    #[tokio::test]
    async fn a_server_that_comes_back_is_remembered_no_longer() {
        let (own, spare) = (server(0, Some(Some(OWN))).await, server(300, Some(Some(SPARE))).await);
        let silent: Silent = Mutex::new(Some((own, Instant::now() + SILENT_FOR)));
        assert_eq!(ask(&silent, own, spare).await.0, [IpAddr::from(OWN)]);
        assert!(silent.lock().unwrap().is_none());
    }
}
