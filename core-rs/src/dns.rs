//! DNS of applications: a cache, one stream per server for many questions, and a spare server for a silent one.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use futures_util::stream::{FuturesUnordered, StreamExt};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::{mpsc, oneshot, watch, Notify};
use tokio::time::{sleep, timeout, timeout_at, Instant as Tick};
use xray_core_rs::HostUdpFlow;
use xray_routing::Network;

use crate::engine::{target, Servers};
use crate::net;
use crate::sniff::{self, skip_name};
use crate::stack::{Config, Stack};

const TIMEOUT: Duration = Duration::from_secs(4);
/// A lost packet is sent again without waiting for a timeout.
const REPEAT: Duration = Duration::from_millis(400);
/// Then a spare server is asked, or an expired record is given.
const HEDGE: Duration = Duration::from_millis(1000);
const SESSION_IDLE: Duration = Duration::from_secs(30);
pub const MIN_TTL: Duration = Duration::from_secs(30);
pub const MAX_TTL: Duration = Duration::from_secs(3600);
const STALE_FOR: Duration = Duration::from_secs(6 * 3600);
const CACHE_SIZE: usize = 2048;
/// An answer of the network's own server given in place of a silent server: operators forge those, so it is not kept.
const DOUBTFUL_TTL: u32 = 5;

fn be16(b: &[u8], at: usize) -> Option<usize> {
    Some(usize::from(u16::from_be_bytes([*b.get(at)?, *b.get(at + 1)?])))
}

// ---- Cache ----

struct Entry {
    msg: Vec<u8>,
    /// Where the lifetimes are: they are rewritten in every answer.
    ttls: Vec<usize>,
    stored: Instant,
    ttl: Duration,
}

type Answer = Option<Arc<Vec<u8>>>;

#[derive(Default)]
pub struct Cache {
    items: Mutex<HashMap<Vec<u8>, Entry>>,
    calls: Mutex<HashMap<Vec<u8>, watch::Receiver<Option<Answer>>>>,
}

impl Cache {
    /// An answer for the query and whether it has not expired yet.
    fn get(&self, key: &[u8], query: &[u8], now: Instant) -> Option<(Vec<u8>, bool)> {
        let items = self.items.lock().unwrap();
        let entry = items.get(key)?;
        let age = now.duration_since(entry.stored);
        if age > entry.ttl + STALE_FOR {
            return None;
        }
        let fresh = age < entry.ttl;
        let left = if fresh { ((entry.ttl - age).as_secs() as u32).max(1) } else { 5 };
        let mut msg = entry.msg.clone();
        msg[..2].copy_from_slice(&query[..2]);
        for &at in &entry.ttls {
            let ttl = u32::from_be_bytes(msg[at..at + 4].try_into().unwrap());
            msg[at..at + 4].copy_from_slice(&ttl.min(left).to_be_bytes());
        }
        Some((msg, fresh))
    }

    fn put(&self, key: Vec<u8>, msg: &[u8], now: Instant) {
        let Some((ttl, ttls)) = lifetime(msg) else {
            return;
        };
        let mut items = self.items.lock().unwrap();
        if items.len() >= CACHE_SIZE {
            let some: Vec<Vec<u8>> = items.keys().take(CACHE_SIZE / 8).cloned().collect();
            for key in some {
                items.remove(&key);
            }
        }
        items.insert(key, Entry { msg: msg.to_vec(), ttls, stored: now, ttl });
    }

    pub fn clear(&self) {
        self.items.lock().unwrap().clear();
    }
}

/// How long a reply may be kept, and where its lifetimes are. Errors and cut replies are not kept.
pub fn lifetime(msg: &[u8]) -> Option<(Duration, Vec<usize>)> {
    if msg.len() < 12 || msg[2] & 0x80 == 0 || msg[2] & 0x02 != 0 || !matches!(msg[3] & 0x0F, 0 | 3) {
        return None;
    }
    let mut pos = 12;
    for _ in 0..be16(msg, 4)? {
        pos = skip_name(msg, pos)? + 4;
    }
    let answers = be16(msg, 6)?;
    let total = answers + be16(msg, 8)? + be16(msg, 10)?;
    let (mut ttl, mut at) = (MAX_TTL, Vec::new());
    for i in 0..total {
        pos = skip_name(msg, pos)?;
        let (kind, len) = (be16(msg, pos)?, be16(msg, pos + 8)?);
        // OPT keeps flags in place of a lifetime.
        if kind != 41 {
            at.push(pos + 4);
            if i < answers {
                let seconds = u32::from_be_bytes(msg.get(pos + 4..pos + 8)?.try_into().unwrap());
                ttl = ttl.min(Duration::from_secs(seconds.into()));
            }
        }
        pos += 10 + len;
        if pos > msg.len() {
            return None;
        }
    }
    Some((if answers == 0 { MIN_TTL } else { ttl.max(MIN_TTL) }, at))
}

/// Operators close a site by naming this very device as its address.
fn is_forged(domain: &str, answer: &[u8]) -> bool {
    domain != "localhost"
        && !domain.ends_with(".localhost")
        && sniff::dns_addresses(answer).iter().any(|ip| ip.is_loopback() || ip.is_unspecified())
}

/// Applications and the system must ask again soon.
fn shorten(answer: &mut [u8]) {
    for at in lifetime(answer).map(|(_, at)| at).unwrap_or_default() {
        let ttl = u32::from_be_bytes(answer[at..at + 4].try_into().unwrap());
        answer[at..at + 4].copy_from_slice(&ttl.min(DOUBTFUL_TTL).to_be_bytes());
    }
}

// ---- Sessions ----

type Pending = Arc<Mutex<HashMap<u16, oneshot::Sender<Vec<u8>>>>>;

/// Carries many questions over one stream: a stream of its own for each would cost a handshake every time.
pub struct Session {
    questions: mpsc::UnboundedSender<Vec<u8>>,
    pending: Pending,
    next: AtomicU16,
    stop: Arc<Notify>,
}

impl Session {
    fn open(servers: Arc<dyn Servers>, server: String, remote: String) -> Self {
        let (questions, mut asked) = mpsc::unbounded_channel::<Vec<u8>>();
        let pending = Pending::default();
        let stop = Arc::new(Notify::new());
        let (answers, stopped) = (pending.clone(), stop.clone());
        tokio::spawn(async move {
            let serve = async {
                let Ok(link) = servers.open_udp(&server, &target(&remote, 53, Network::Udp)).await
                else {
                    return;
                };
                let idle = sleep(SESSION_IDLE);
                tokio::pin!(idle);
                loop {
                    tokio::select! {
                        question = asked.recv() => {
                            let Some(question) = question else { return };
                            idle.as_mut().reset(Tick::now() + SESSION_IDLE);
                            if !link.send(&question).await {
                                return;
                            }
                        }
                        answer = link.recv() => {
                            let Some(answer) = answer else { return };
                            if answer.len() >= 12 {
                                let id = u16::from_be_bytes([answer[0], answer[1]]);
                                if let Some(asker) = answers.lock().unwrap().remove(&id) {
                                    let _ = asker.send(answer);
                                }
                            }
                        }
                        () = &mut idle => return,
                    }
                }
            };
            tokio::select! {
                () = serve => {}
                () = stopped.notified() => {}
            }
            asked.close();
            answers.lock().unwrap().clear();
        });
        Self { questions, pending, next: AtomicU16::new(0), stop }
    }

    fn close(&self) {
        self.stop.notify_one();
    }

    async fn exchange(&self, query: &[u8]) -> Option<Vec<u8>> {
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        let (reply, answer) = oneshot::channel();
        self.pending.lock().unwrap().insert(id, reply);
        let _forget = Forget(&self.pending, id);
        let mut question = query.to_vec();
        question[..2].copy_from_slice(&id.to_be_bytes());
        self.questions.send(question.clone()).ok()?;
        tokio::pin!(answer);
        let mut repeats = 0;
        loop {
            tokio::select! {
                got = &mut answer => {
                    let mut got = got.ok()?;
                    got[..2].copy_from_slice(&query[..2]);
                    return Some(got);
                }
                () = sleep(REPEAT), if repeats < 3 => {
                    repeats += 1;
                    self.questions.send(question.clone()).ok()?;
                }
            }
        }
    }
}

struct Forget<'a>(&'a Pending, u16);

impl Drop for Forget<'_> {
    fn drop(&mut self) {
        self.0.lock().unwrap().remove(&self.1);
    }
}

pub type Sessions = Mutex<HashMap<(String, String), Arc<Session>>>;

// ---- Resolver ----

/// Whether to ask through a server, and whether the DNS server of the network may be asked.
fn policy(cfg: &Config, domain: &str) -> (bool, bool) {
    if !cfg.guests.is_empty() {
        return (!cfg.server.is_empty(), false);
    }
    if cfg.own_hosts.iter().any(|host| host == domain) {
        return (false, true);
    }
    let local = cfg.split_dns && sniff::is_russian(domain);
    let has = !cfg.server.is_empty();
    (has && !local, local || !cfg.whitelist && (cfg.split_dns || !has))
}

impl Stack {
    fn dns_session(&self, server: &str, remote: &str) -> Option<(Arc<Session>, bool)> {
        let servers = self.servers.clone()?;
        let mut sessions = self.sessions.lock().unwrap();
        let key = (server.to_owned(), remote.to_owned());
        if let Some(session) = sessions.get(&key).filter(|s| !s.questions.is_closed()) {
            return Some((session.clone(), true));
        }
        let session = Arc::new(Session::open(servers, server.to_owned(), remote.to_owned()));
        sessions.insert(key, session.clone());
        Some((session, false))
    }

    pub fn close_dns_sessions(&self) {
        for (_, session) in self.sessions.lock().unwrap().drain() {
            session.close();
        }
    }

    async fn ask_server(&self, server: &str, remote: &str, query: &[u8], until: Tick) -> Option<Vec<u8>> {
        let start = Instant::now();
        for _ in 0..2 {
            let (session, reused) = self.dns_session(server, remote)?;
            match timeout_at(until, session.exchange(query)).await {
                Ok(Some(answer)) => {
                    self.note_ok(server, if reused { Duration::ZERO } else { start.elapsed() });
                    return Some(answer);
                }
                Ok(None) if reused => {}
                Ok(None) => return None,
                Err(_) => {
                    // A stream that has gone silent is not used any more.
                    session.close();
                    return None;
                }
            }
        }
        None
    }

    /// The answer and whether it may be kept.
    async fn look_up(&self, query: &[u8], cfg: &Config, remote: bool, local: bool) -> Option<(Vec<u8>, bool)> {
        if remote {
            let servers = self.candidates(&cfg.server, false);
            let until = Tick::now() + TIMEOUT;
            let ask = |i: usize| {
                let server = &servers[i];
                async move { (i, self.ask_server(server, &cfg.remote_dns, query, until).await) }
            };
            let mut asked = FuturesUnordered::new();
            asked.push(ask(0));
            let mut launched = 1;
            let hedge = sleep(HEDGE);
            tokio::pin!(hedge);
            loop {
                tokio::select! {
                    done = asked.next() => match done {
                        Some((i, Some(answer))) => {
                            for silent in &servers[..i] {
                                self.note_fail(silent, "dns");
                            }
                            return Some((answer, true));
                        }
                        _ if launched < servers.len() => {
                            asked.push(ask(launched));
                            launched += 1;
                        }
                        _ if asked.is_empty() => break,
                        _ => {}
                    },
                    () = &mut hedge, if launched < servers.len() => {
                        asked.push(ask(launched));
                        launched += 1;
                        hedge.as_mut().reset(Tick::now() + HEDGE);
                    }
                }
            }
            if !self.stopped() {
                self.note_fail(&servers[0], "dns");
            }
        }
        if !local || self.stopped() {
            return None;
        }
        let mut answer = net::ask_local_dns(net::dns_server(&cfg.local_dns)?, query).await?;
        let (domain, _) = sniff::dns_question(query).unwrap_or_default();
        if remote && is_forged(&domain, &answer) {
            return None;
        }
        if remote {
            shorten(&mut answer);
        }
        Some((answer, !remote))
    }

    pub async fn resolve(self: &Arc<Self>, query: &[u8]) -> Option<Vec<u8>> {
        if query.len() < 12 {
            return None;
        }
        let (domain, kind) = sniff::dns_question(query).unwrap_or_default();
        let cfg = self.config();
        let (remote, local) = policy(&cfg, &domain);
        let remote = remote && self.servers.is_some();
        if kind == 28 && !cfg.ipv6 && !remote {
            return sniff::dns_empty_reply(query);
        }
        let mut key = vec![u8::from(remote)];
        key.extend_from_slice(&query[2..]);
        let cached = self.dns.get(&key, query, Instant::now());
        if let Some((answer, true)) = cached {
            return Some(answer);
        }

        // The same question of several applications is asked once.
        let mut call = {
            let mut calls = self.dns.calls.lock().unwrap();
            if let Some(call) = calls.get(&key) {
                call.clone()
            } else {
                let (done, call) = watch::channel(None);
                calls.insert(key.clone(), call.clone());
                let (stack, query, key) = (self.clone(), query.to_vec(), key.clone());
                tokio::spawn(async move {
                    let found = stack.look_up(&query, &cfg, remote, local).await;
                    let keep = found.as_ref().is_some_and(|(_, keep)| *keep);
                    let answer = found.map(|(answer, _)| Arc::new(answer));
                    if let Some(answer) = &answer {
                        if keep {
                            stack.dns.put(key.clone(), answer, Instant::now());
                        }
                        if !domain.is_empty() {
                            for ip in sniff::dns_addresses(answer) {
                                stack.remember(ip, &domain);
                            }
                        }
                    }
                    stack.dns.calls.lock().unwrap().remove(&key);
                    let _ = done.send(Some(answer));
                });
                call
            }
        };
        let answered = async { call.wait_for(Option::is_some).await.ok().and_then(|a| a.clone()).flatten() };
        let answer = match &cached {
            Some(_) => timeout(HEDGE, answered).await.unwrap_or(None),
            None => answered.await,
        };
        if let Some(answer) = answer {
            let mut answer = (*answer).clone();
            answer[..2].copy_from_slice(&query[..2]);
            return Some(answer);
        }
        if let Some((answer, _)) = cached {
            return Some(answer);
        }
        let mut failed = query.to_vec();
        failed[2] |= 0x80;
        failed[3] = 2;
        Some(failed)
    }

    pub async fn serve_dns(self: &Arc<Self>, mut flow: HostUdpFlow) {
        let replies = flow.replies();
        while let Ok(Some(query)) = timeout(Duration::from_secs(5), flow.recv()).await {
            let (stack, replies) = (self.clone(), replies.clone());
            tokio::spawn(async move {
                if let Some(answer) = stack.resolve(&query).await {
                    replies.send(answer.into()).await;
                }
            });
        }
    }

    pub async fn serve_dns_over_tcp(self: Arc<Self>, mut client: impl AsyncRead + AsyncWrite + Unpin) {
        let until = || Tick::now() + Duration::from_secs(10);
        loop {
            let Ok(Ok(size)) = timeout_at(until(), client.read_u16()).await else { return };
            let mut query = vec![0; size.into()];
            let Ok(Ok(_)) = timeout_at(until(), client.read_exact(&mut query)).await else { return };
            let Some(answer) = self.resolve(&query).await else { return };
            let mut out = (answer.len() as u16).to_be_bytes().to_vec();
            out.extend_from_slice(&answer);
            if client.write_all(&out).await.is_err() {
                return;
            }
        }
    }
}

/// The IPv4 address of a site, asked the same way as applications ask.
pub async fn first_v4(stack: &Arc<Stack>, domain: &str) -> Option<std::net::IpAddr> {
    let answer = stack.resolve(&sniff::dns_query(domain, 1)?).await?;
    sniff::dns_addresses(&answer).into_iter().find(|ip| ip.is_ipv4())
}


#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub fn answer(query: &[u8], ttl: u32, ip: [u8; 4]) -> Vec<u8> {
        let mut out = sniff::dns_empty_reply(query).unwrap();
        out[7] = 1;
        out.extend([0xC0, 12, 0, 1, 0, 1]);
        out.extend(ttl.to_be_bytes());
        out.extend([0, 4]);
        out.extend(ip);
        out
    }

    #[test]
    fn an_answer_lives_as_long_as_it_says() {
        let query = sniff::dns_query("example.com", 1).unwrap();
        let msg = answer(&query, 300, [1, 2, 3, 4]);
        assert_eq!(lifetime(&msg).unwrap().0, Duration::from_secs(300));
        assert_eq!(lifetime(&answer(&query, 1, [1, 2, 3, 4])).unwrap().0, MIN_TTL);
        let mut failed = msg.clone();
        failed[3] = 0x82;
        assert!(lifetime(&failed).is_none(), "errors are not kept");
        assert!(lifetime(&msg[..msg.len() - 1]).is_none());

        let (cache, now) = (Cache::default(), Instant::now());
        cache.put(b"k".to_vec(), &msg, now);
        let (got, fresh) = cache.get(b"k", &[9, 9], now + Duration::from_secs(100)).unwrap();
        assert!(fresh && got[..2] == [9, 9]);
        let ttl_at = msg.len() - 10;
        assert_eq!(got[ttl_at..ttl_at + 4], 200u32.to_be_bytes());
        let (got, fresh) = cache.get(b"k", &[9, 9], now + Duration::from_secs(400)).unwrap();
        assert!(!fresh && got[ttl_at..ttl_at + 4] == 5u32.to_be_bytes());
        assert!(cache.get(b"k", &[9, 9], now + Duration::from_secs(7 * 3600)).is_none());
    }

    #[test]
    fn who_is_asked() {
        let mut cfg = Config { server: "a".into(), split_dns: true, ..Config::default() };
        cfg.own_hosts = vec!["sub.example".into()];
        assert_eq!(policy(&cfg, "youtube.com"), (true, true));
        assert_eq!(policy(&cfg, "ya.ru"), (false, true));
        assert_eq!(policy(&cfg, "sub.example"), (false, true));
        cfg.whitelist = true;
        assert_eq!(policy(&cfg, "youtube.com"), (true, false));
        assert_eq!(policy(&cfg, "ya.ru"), (false, true));
        cfg.whitelist = false;
        cfg.split_dns = false;
        assert_eq!(policy(&cfg, "ya.ru"), (true, false));
        cfg.server.clear();
        assert_eq!(policy(&cfg, "ya.ru"), (false, true));
        cfg.guests = vec!["a".into()];
        assert_eq!(policy(&cfg, "ya.ru"), (false, false));
    }

    #[test]
    fn forged_answers_are_noticed_and_doubtful_ones_do_not_live_long() {
        let query = sniff::dns_query("www.instagram.com", 1).unwrap();
        let answer = |ip: [u8; 4]| {
            let mut out = sniff::dns_empty_reply(&query).unwrap();
            out[7] = 1;
            out.extend([0xC0, 12, 0, 1, 0, 1, 0, 0, 14, 16, 0, 4]);
            out.extend(ip);
            out
        };
        assert!(is_forged("www.instagram.com", &answer([127, 0, 0, 1])));
        assert!(is_forged("www.instagram.com", &answer([0, 0, 0, 0])));
        assert!(!is_forged("www.instagram.com", &answer([57, 144, 1, 1])));
        assert!(!is_forged("printer.lan", &answer([192, 168, 1, 5])));
        assert!(!is_forged("localhost", &answer([127, 0, 0, 1])));
        let mut kept = answer([57, 144, 1, 1]);
        shorten(&mut kept);
        let at = lifetime(&kept).unwrap().1[0];
        assert_eq!(kept[at..at + 4], 5u32.to_be_bytes());
    }
}
