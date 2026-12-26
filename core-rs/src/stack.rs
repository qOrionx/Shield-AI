//! Every connection of the applications passes here: whose it is, where it goes, and how it ended.

use std::collections::{HashMap, HashSet};
use std::io;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::task::{Context, Poll};
use std::time::{Duration, Instant, SystemTime};

use serde::Serialize;
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::sync::{mpsc, watch};
use tokio::time::{sleep, sleep_until, timeout, Instant as Tick};
use xray_core_rs::{FlowAddresses, FlowHost, HostTcp, HostUdpFlow, UdpServed};
use xray_routing::{Network, Target, TargetAddr};
use xray_transport::{BoxedTransportStream, TransportStream};

use crate::dns::{self, Cache, Sessions};
use crate::dpi;
use crate::engine::{target, Servers};
use crate::failover::{listen, say, Opened, Paths, Pulse, QUIC_ASK_AGAIN};
use crate::hooks::{self, Kind, Route};
use crate::net::{self, describe};
use crate::ways::{Place, Ways, DIRECT};
use crate::{quic, sniff};

/// The DNS server given to applications (see AvtoShieldVpnService).
const TUN_DNS: IpAddr = IpAddr::V4(Ipv4Addr::new(10, 111, 0, 2));
const STALL_AFTER: Duration = Duration::from_secs(8);
/// Several datagrams without an answer for that long go another way.
const UDP_SILENT: Duration = Duration::from_secs(4);
const UDP_SILENT_AFTER: u64 = 3;
/// A connection closed by the application sooner than this proves nothing by its silence.
const LEFT_EARLY: Duration = Duration::from_secs(2);
/// Connecting without a server when there is another way too.
const DIRECT_WAIT: Duration = Duration::from_secs(4);
/// How long the first answer to an application is waited for.
const FIRST_ANSWER: Duration = Duration::from_millis(1500);
const UDP_IDLE: Duration = Duration::from_secs(60);
const QUIC_REFUSED_FOR: Duration = Duration::from_secs(60);
/// A QUIC connection that came here from another server must be recognised by the site in that time.
const KEEP_AWAKE: Duration = Duration::from_secs(16);
/// The same for a new one.
const QUIC_WAIT: Duration = Duration::from_millis(3000);
const QUIC_MOVED_WAIT: Duration = Duration::from_millis(1500);

/// Notifications and mail: silent for hours, open for days.
fn rests(port: u16) -> bool {
    matches!(port, 110 | 143 | 993 | 995 | 1883 | 5222 | 5223 | 5228..=5230 | 8883)
}

#[derive(Debug, Clone, Default)]
pub struct Config {
    pub local_dns: String,
    pub remote_dns: String,
    pub network: String,
    pub whitelist: bool,
    pub ipv6: bool,
    pub split_dns: bool,
    /// The server for names and for sites that cannot be reached directly.
    pub server: String,
    /// Checked spare servers, best first.
    pub standby: Vec<String>,
    /// Sites of subscriptions: they must be found even when every server is silent.
    pub own_hosts: Vec<String>,
    /// The interface was made by the root helper, Android itself knows nothing about it.
    pub root: bool,
    /// QUIC may go through servers that pass datagrams.
    pub quic: bool,
    /// A server over TCP beside one over UDP. A session over UDP has to say something every half a minute, so what is
    /// silent for hours (notifications, mail) goes here, and so does everything new while the screen is off.
    pub quiet: String,
    pub awake: bool,
    /// Servers of a guest: no rules, no telemetry, nothing past a server.
    pub guests: Vec<String>,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Event {
    pub pkg: String,
    pub domain: String,
    pub dst_ip: String,
    pub dst_port: u16,
    pub proto: &'static str,
    pub route: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub strategy: String,
    pub outcome: &'static str,
    pub tx_bytes: u64,
    pub rx_bytes: u64,
    pub latency_ms: u64,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub error: String,
    pub ts: u64,
    #[serde(skip)]
    pub began: Option<Instant>,
}

impl Event {
    pub fn about_server(proto: &'static str, route: String, outcome: &'static str) -> Self {
        Self { proto, route, outcome, ..Self::default() }
    }
}

struct Flow {
    key: String,
    close: watch::Sender<bool>,
}

pub struct Stack {
    cfg: RwLock<Arc<Config>>,
    pub servers: Option<Arc<dyn Servers>>,
    store: Arc<dpi::Store>,
    names: Mutex<HashMap<IpAddr, Arc<str>>>,
    pub dead_direct: Mutex<HashMap<String, Instant>>,
    kept_awake: Mutex<HashSet<String>>,
    /// Sites that do not answer over QUIC.
    quic_dead: Mutex<HashMap<IpAddr, Instant>>,
    quic_refused: Mutex<HashMap<(SocketAddr, SocketAddr), Instant>>,
    /// Sites the application already knows to be open, and the way they went.
    told: Mutex<HashMap<(String, String), String>>,
    pub paths: Mutex<Paths>,
    ways: Mutex<Ways>,
    flows: Mutex<HashMap<u64, Flow>>,
    next_flow: AtomicU64,
    pub dns: Cache,
    pub sessions: Sessions,
    events: mpsc::Sender<Event>,
    guest_failures: Mutex<u32>,
    sent: AtomicU64,
    received: AtomicU64,
    stopped: AtomicBool,
}

impl Stack {
    pub fn new(cfg: Config, servers: Option<Arc<dyn Servers>>, store: Arc<dpi::Store>) -> Arc<Self> {
        let (events, queue) = mpsc::channel(512);
        tokio::spawn(report(queue));
        Arc::new(Self {
            cfg: RwLock::new(Arc::new(cfg)),
            servers,
            store,
            names: Mutex::default(),
            dead_direct: Mutex::default(),
            kept_awake: Mutex::default(),
            quic_dead: Mutex::default(),
            quic_refused: Mutex::default(),
            told: Mutex::default(),
            paths: Mutex::default(),
            ways: Mutex::default(),
            flows: Mutex::default(),
            next_flow: AtomicU64::new(0),
            dns: Cache::default(),
            sessions: Sessions::default(),
            events,
            guest_failures: Mutex::new(0),
            sent: AtomicU64::new(0),
            received: AtomicU64::new(0),
            stopped: AtomicBool::new(false),
        })
    }

    pub fn config(&self) -> Arc<Config> {
        self.cfg.read().unwrap().clone()
    }

    /// Applies new settings; `dropped` are servers whose connections are to be closed.
    pub fn update(&self, change: impl FnOnce(&mut Config), dropped: &[String]) {
        let moved = {
            let mut cfg = self.cfg.write().unwrap();
            let mut new = (**cfg).clone();
            change(&mut new);
            let moved = new.network != cfg.network;
            *cfg = Arc::new(new);
            moved
        };
        if moved {
            // Sockets of the previous network are dead, but nobody will tell the applications.
            self.names.lock().unwrap().clear();
            self.dead_direct.lock().unwrap().clear();
            self.dns.clear();
            self.paths.lock().unwrap().clear();
            self.ways.lock().unwrap().clear();
            if let Some(servers) = &self.servers {
                servers.network_changed();
            }
            self.close_dns_sessions();
            let servers = self.servers.as_ref();
            self.drop_flows(|key| key.is_empty() || !servers.is_some_and(|servers| servers.stays(key)));
        } else if !dropped.is_empty() {
            self.drop_flows(|key| !key.is_empty() && dropped.iter().any(|dropped| dropped == key));
        }
    }

    pub fn stop(&self) {
        self.stopped.store(true, Ordering::SeqCst);
        self.close_dns_sessions();
        self.drop_flows(|_| true);
    }

    pub fn stopped(&self) -> bool {
        self.stopped.load(Ordering::SeqCst)
    }

    pub fn traffic(&self) -> (u64, u64) {
        (self.sent.load(Ordering::Relaxed), self.received.load(Ordering::Relaxed))
    }

    // ---- Connections that are open ----

    fn track(self: &Arc<Self>, key: &str) -> (u64, watch::Receiver<bool>) {
        if !key.is_empty() && self.servers.as_ref().is_some_and(|servers| servers.stays(key)) {
            let mut kept = self.kept_awake.lock().unwrap();
            if kept.insert(key.to_owned()) {
                tokio::spawn(self.clone().keep_awake(key.to_owned()));
            }
        }
        let id = self.next_flow.fetch_add(1, Ordering::Relaxed);
        let (close, closed) = watch::channel(self.stopped());
        self.flows.lock().unwrap().insert(id, Flow { key: key.to_owned(), close });
        (id, closed)
    }

    /// Connections inside a session over UDP die when it is silent for half a minute. While the phone is in use it is
    /// kept alive, otherwise it may go: the radio must sleep.
    async fn keep_awake(self: Arc<Self>, key: String) {
        let mut nudged = Tick::now();
        loop {
            sleep(KEEP_AWAKE / 2).await;
            let used = self.flows.lock().unwrap().values().any(|flow| flow.key == key);
            if !used || self.stopped() {
                self.kept_awake.lock().unwrap().remove(&key);
                return;
            }
            if self.config().awake && self.pulse_of(&key).idle().min(nudged.elapsed()) > KEEP_AWAKE {
                nudged = Tick::now();
                if let Some(servers) = &self.servers {
                    servers.nudge(&key);
                }
            }
        }
    }

    /// Closes connections so that applications connect again now instead of waiting for a timeout.
    fn drop_flows(&self, matches: impl Fn(&str) -> bool) {
        for flow in self.flows.lock().unwrap().values() {
            if matches(&flow.key) {
                let _ = flow.close.send(true);
            }
        }
    }

    // ---- Telemetry ----

    pub fn emit(&self, mut event: Event) {
        let cfg = self.config();
        if !cfg.guests.is_empty() {
            self.guest_event(&cfg, &event);
            return;
        }
        if !matches!(event.outcome, "ok" | "open") && !event.domain.is_empty() {
            self.told.lock().unwrap().remove(&(event.pkg.clone(), event.domain.clone()));
        }
        event.ts = SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default().as_millis() as u64;
        let _ = self.events.try_send(event);
    }

    /// A connection is reported when it ends, and a page may stay open for hours. So the first answer of a site is told
    /// at once, but only when that is news: the site is new, has just failed or goes another way.
    fn answered(&self, event: &Event) {
        if event.domain.is_empty() || !self.config().guests.is_empty() {
            return;
        }
        {
            let mut told = self.told.lock().unwrap();
            let site = (event.pkg.clone(), event.domain.clone());
            if told.get(&site) == Some(&event.route) {
                return;
            }
            if told.len() >= 4096 {
                told.clear();
            }
            told.insert(site, event.route.clone());
        }
        self.emit(Event { outcome: "open", ..event.clone() });
    }

    /// A guest has no application to pick a server, so three failures in a row take the next one.
    fn guest_event(&self, cfg: &Config, event: &Event) {
        if event.route.strip_prefix("VPN:") != Some(&cfg.server) {
            return;
        }
        let mut failures = self.guest_failures.lock().unwrap();
        match event.outcome {
            "ok" if event.rx_bytes > 0 => *failures = 0,
            "connect_fail" | "timeout" => *failures += 1,
            "blackhole" if event.proto == "tcp" => *failures += 1,
            _ => {}
        }
        if *failures >= 3 {
            *failures = 0;
            if let Some(at) = cfg.guests.iter().position(|key| *key == cfg.server) {
                let next = cfg.guests[(at + 1) % cfg.guests.len()].clone();
                self.update(|cfg| cfg.server = next, &[]);
            }
        }
    }

    // ---- Names ----

    pub fn remember(&self, ip: IpAddr, domain: &str) {
        let mut names = self.names.lock().unwrap();
        if names.get(&ip).is_some_and(|known| **known == *domain) {
            return;
        }
        if names.len() >= 8192 {
            names.clear();
        }
        names.insert(ip, domain.into());
    }

    fn name_of(&self, ip: IpAddr) -> String {
        self.names.lock().unwrap().get(&ip).map(|name| name.to_string()).unwrap_or_default()
    }

    async fn route(&self, udp: bool, flow: FlowAddresses, domain: &str, cfg: &Config) -> (String, Route) {
        if cfg.guests.is_empty() {
            return hooks::route(udp, flow.source, flow.destination, domain.to_owned()).await;
        }
        let kind = if matches!(cfg.server.as_str(), "" | "direct" | "block") { Kind::Block } else { Kind::Vpn };
        ("guest".to_owned(), Route::to(kind, &cfg.server))
    }

    // ---- TCP ----

    async fn tcp(self: &Arc<Self>, flow: FlowAddresses, first: Vec<u8>) -> Option<HostTcp> {
        let cfg = self.config();
        let (ip, port) = (flow.destination.ip().to_canonical(), flow.destination.port());
        if port == 53 && (ip == TUN_DNS || cfg.root) {
            let (near, far) = tokio::io::duplex(8 * 1024);
            tokio::spawn(self.clone().serve_dns_over_tcp(Prefixed { first, inner: far }));
            let (id, close) = self.track("");
            let stream = Relay::new(self.clone(), id, Box::new(net::Pipe(near)), Vec::new(), None, None);
            return Some(HostTcp { stream: Box::new(stream), close });
        }
        if port == 853 && ip == TUN_DNS {
            return None;
        }
        let seen = sniff::client_hello(&first).map(|hello| hello.name).or_else(|| sniff::http_host(&first));
        let domain = match seen {
            Some(name) => {
                self.remember(ip, &name);
                name
            }
            None => self.name_of(ip),
        };
        let (pkg, mut route) = self.route(false, flow, &domain, &cfg).await;
        let preferred = route.server.clone();
        if route.kind == Kind::Vpn && !route.pinned && !cfg.quiet.is_empty() && (rests(port) || !cfg.awake) {
            if let Some(servers) = self.servers.as_ref().filter(|servers| servers.stays(&route.server)) {
                if servers.has(&cfg.quiet) {
                    route.server.clone_from(&cfg.quiet);
                }
            }
        }

        // While only the allowed sites open, inspection is not what stands in the way.
        if cfg.whitelist && route.kind == Kind::Bypass {
            route.kind = if route.server.is_empty() { Kind::Direct } else { Kind::Vpn };
        }
        if route.kind == Kind::Block {
            return None;
        }

        // A server resolves the name itself: it sees the site from its own side.
        let target = if domain.is_empty() || !cfg.guests.is_empty() {
            Target::new(TargetAddr::Ip(ip), port, Network::Tcp)
        } else {
            target(&domain, port, Network::Tcp)
        };
        let start = Instant::now();
        let mut strategy = String::new();
        let mut key = String::new();
        let hello = sniff::hello_complete(&first).then_some(&first[..]);
        let place = hello.is_none().then(|| place(&pkg, ip, port, &domain, false));
        let ways = place.as_ref().map(|place| self.ways_for(place, &route, &preferred, &cfg)).unwrap_or_default();
        let mut delivered = false;
        let opened = match route.kind {
            _ if ways.len() > 1 => {
                let addr = self.direct_addr(flow.destination, &domain, &cfg).await;
                let bypass = (route.kind == Kind::Bypass).then(|| {
                    strategy = self.strategy(&route, &domain, &cfg);
                    dpi::find(&strategy)
                });
                let place = place.as_ref().expect("ways belong to a place");
                self.open_known(place, ways.clone(), addr, &target, bypass, &first).await.map(|(opened, sent)| {
                    delivered = sent;
                    opened
                })
            }
            Kind::Vpn if route.server.is_empty() => Err("no vpn server selected".to_owned()),
            Kind::Vpn => {
                let keys = self.candidates(&route.server, route.pinned);
                key.clone_from(&keys[0]);
                self.open_raced(&keys, &target, hello).await
            }
            _ => {
                let bypass = route.kind == Kind::Bypass;
                if bypass {
                    strategy = self.strategy(&route, &domain, &cfg);
                }
                let way = bypass.then(|| dpi::find(&strategy));
                let addr = self.direct_addr(flow.destination, &domain, &cfg).await;
                let hedge = !route.pinned
                    && cfg.guests.is_empty()
                    && self.servers.is_some()
                    && !matches!(cfg.server.as_str(), "" | "direct" | "block");
                match (hello.filter(|_| hedge), way) {
                    (Some(hello), _) => {
                        let host = if domain.is_empty() { ip.to_string() } else { domain.clone() };
                        let keys = self.candidates(&cfg.server, false);
                        let tried = self.direct_ok(&host);
                        let opened = self.open_direct(addr, &host, &target, hello, way, &keys).await;
                        if bypass && tried && opened.as_ref().is_ok_and(|opened| !opened.key.is_empty()) {
                            // The site has opened through a server, but the application must know that the way past
                            // inspection did not work: it looks for another one.
                            self.emit(Event {
                                pkg: pkg.clone(),
                                domain: domain.clone(),
                                dst_ip: ip.to_string(),
                                dst_port: port,
                                proto: "tcp",
                                route: route.kind.label().to_owned(),
                                strategy: strategy.clone(),
                                outcome: "timeout",
                                error: "opened through a server".to_owned(),
                                ..Event::default()
                            });
                        }
                        opened
                    }
                    (None, Some(way)) => self.bypass(addr, way, &first).await,
                    (None, None) => net::dial_tcp(addr, Duration::from_secs(8))
                        .await
                        .map(|stream| Opened { key: String::new(), stream: Box::new(stream), first: Vec::new() })
                        .map_err(|e| describe(&e)),
                }
            }
        };
        let latency = start.elapsed().as_millis() as u64;
        if let Ok(opened) = &opened {
            key.clone_from(&opened.key);
        }
        let label = match (key.is_empty(), route.kind) {
            (false, _) => format!("VPN:{key}"),
            (true, Kind::Vpn) if ways.len() > 1 => Kind::Direct.label().to_owned(),
            (true, kind) => kind.label().to_owned(),
        };
        let mut event = Event {
            pkg,
            domain,
            dst_ip: ip.to_string(),
            dst_port: port,
            proto: "tcp",
            route: label,
            strategy,
            latency_ms: latency,
            began: Some(start),
            ..Event::default()
        };
        let Opened { mut stream, first: answer, .. } = match opened {
            Ok(opened) => opened,
            Err(error) => {
                let lower = error.to_ascii_lowercase();
                event.outcome = if lower.contains("timeout") {
                    "timeout"
                } else if lower.contains("reset") {
                    "rst"
                } else {
                    "connect_fail"
                };
                event.error = error;
                self.emit(event);
                return None;
            }
        };
        event.error = format!("init={}", first.len());
        let (id, close) = self.track(&key);
        let pulse = (!key.is_empty()).then(|| self.pulse_of(&key));
        let answered = !answer.is_empty();
        let sent = answered || delivered || route.kind == Kind::Bypass && key.is_empty();
        if !sent && !first.is_empty() {
            let written = async {
                stream.write_all(&first).await?;
                stream.flush().await
            };
            if let Err(error) = written.await {
                self.flows.lock().unwrap().remove(&id);
                event.outcome = "rst";
                event.error = describe(&error);
                self.emit(event);
                if let Some(place) = &place {
                    self.ways.lock().unwrap().silent(place, &key, true);
                }
                return None;
            }
            if let Some(pulse) = &pulse {
                pulse.sent();
            }
        }
        let mut relay = Relay::new(self.clone(), id, stream, answer, pulse, Some(event));
        relay.trial = place.clone().filter(|_| ways.len() > 1).map(|place| (place, key.clone()));
        relay.seen.tx.store(first.len() as u64, Ordering::Relaxed);
        self.sent.fetch_add(first.len() as u64, Ordering::Relaxed);
        if (!key.is_empty() || ways.len() > 1) && !answered && !first.is_empty() {
            // Protocols that cannot be safely repeated still tell that the server is silent.
            let (seen, stack) = (Arc::downgrade(&relay.seen), Arc::downgrade(self));
            tokio::spawn(async move {
                sleep(STALL_AFTER).await;
                if let (Some(seen), Some(stack)) = (seen.upgrade(), stack.upgrade()) {
                    let silent = seen.rx.load(Ordering::Relaxed) == 0;
                    if let Some(place) = place.filter(|_| silent) {
                        stack.ways.lock().unwrap().silent(&place, &key, true);
                    }
                    // A server that answers everybody else is not to blame for one silent site.
                    let others = (0..STALL_AFTER.as_millis() as i64).contains(&stack.last_answer_ms(&key));
                    if !key.is_empty() && !silent {
                        stack.note_ok(&key, Duration::ZERO);
                    } else if !key.is_empty() && !others {
                        stack.note_fail(&key, "tcp");
                    }
                }
            });
        }
        Some(HostTcp { stream: Box::new(relay), close })
    }

    fn strategy(&self, route: &Route, domain: &str, cfg: &Config) -> String {
        Some(route.strategy.clone())
            .filter(|s| !s.is_empty())
            .or_else(|| self.store.get(&cfg.network, domain))
            .unwrap_or_else(|| "oob-midsld".to_owned())
    }

    /// All ways open to a connection whose first bytes cannot be repeated, the most promising first. Empty when the
    /// way is not ours to change.
    fn ways_for(&self, place: &Place, route: &Route, preferred: &str, cfg: &Config) -> Vec<String> {
        if route.pinned || !cfg.guests.is_empty() || self.servers.is_none() {
            return Vec::new();
        }
        let past_server = matches!(route.kind, Kind::Direct | Kind::Bypass);
        let server = if past_server { &cfg.server } else { &route.server };
        let mut ways = if matches!(server.as_str(), "" | "direct" | "block") {
            Vec::new()
        } else {
            self.candidates(server, false)
        };
        if !past_server && !preferred.is_empty() && !ways.iter().any(|way| way == preferred) {
            ways.push(preferred.to_owned());
        }
        if past_server {
            ways.insert(0, DIRECT.to_owned());
        } else if route.direct && !cfg.whitelist {
            ways.push(DIRECT.to_owned());
        }
        self.ways.lock().unwrap().order(place, ways)
    }

    /// Opens a connection the first way that lets it. The true beside it means that `first` has been delivered.
    ///
    /// When the application comes to this port for the first time, the answer is waited for: a way that closes the
    /// connection without a word is replaced before the application notices. Mere silence is not repeated elsewhere,
    /// the application may have more to say; its next connection goes another way.
    async fn open_known(
        &self,
        place: &Place,
        mut ways: Vec<String>,
        addr: SocketAddr,
        target: &Target,
        bypass: Option<dpi::Strategy>,
        first: &[u8],
    ) -> Result<(Opened, bool), String> {
        let meeting = sniff::may_repeat(first) && self.ways.lock().unwrap().meet(place);
        let mut error = String::new();
        while let Some(way) = ways.first() {
            let past_server = way.is_empty();
            let group: Vec<String> = ways.iter().take_while(|way| way.is_empty() == past_server).cloned().collect();
            let opened = if !past_server {
                self.open_raced(&group, target, None).await
            } else if let Some(strategy) = bypass {
                self.bypass(addr, strategy, first).await
            } else {
                net::dial_tcp(addr, DIRECT_WAIT)
                    .await
                    .map(|stream| Opened { key: String::new(), stream: Box::new(stream), first: Vec::new() })
                    .map_err(|e| describe(&e))
            };
            let mut opened = match opened {
                Ok(opened) => opened,
                Err(e) => {
                    if error.is_empty() {
                        error = e;
                    }
                    ways.drain(..group.len());
                    continue;
                }
            };
            let delivered = past_server && bypass.is_some();
            if !meeting {
                return Ok((opened, delivered));
            }
            let written = if delivered { Ok(()) } else { say(&mut opened.stream, first).await };
            let answer = match written {
                Ok(()) => timeout(FIRST_ANSWER, listen(&mut opened.stream)).await.unwrap_or(Ok(Vec::new())),
                Err(e) => Err(e),
            };
            match answer {
                Ok(answer) => {
                    opened.first = answer;
                    return Ok((opened, true));
                }
                Err(e) => {
                    self.ways.lock().unwrap().silent(place, &opened.key, true);
                    if error.is_empty() {
                        error = e;
                    }
                    ways.retain(|way| *way != opened.key);
                }
            }
        }
        Err(error)
    }

    async fn bypass(&self, addr: SocketAddr, strategy: dpi::Strategy, first: &[u8]) -> Result<Opened, String> {
        let mut stream = net::dial_tcp(addr, Duration::from_secs(8)).await.map_err(|e| describe(&e))?;
        let stream: BoxedTransportStream = if first.is_empty() {
            dpi::wrap(stream, strategy)
        } else {
            dpi::send_first(&mut stream, first, strategy).await.map_err(|e| describe(&e))?;
            Box::new(stream)
        };
        Ok(Opened { key: String::new(), stream, first: Vec::new() })
    }

    /// Replaces an IPv6 address on a network without IPv6: such addresses stay in the memory of applications after
    /// a change of network.
    async fn direct_addr(self: &Arc<Self>, addr: SocketAddr, domain: &str, cfg: &Config) -> SocketAddr {
        let ip = addr.ip().to_canonical();
        if ip.is_ipv6() && !cfg.ipv6 && !domain.is_empty() {
            if let Some(v4) = dns::first_v4(self, domain).await {
                return SocketAddr::new(v4, addr.port());
            }
        }
        SocketAddr::new(ip, addr.port())
    }

    // ---- UDP ----

    async fn udp(self: &Arc<Self>, mut flow: HostUdpFlow) -> UdpServed {
        let addresses = flow.addresses();
        let (ip, port) = (addresses.destination.ip().to_canonical(), addresses.destination.port());
        if port == 53 {
            self.serve_dns(flow).await;
            return UdpServed::Done;
        }
        let pair = (addresses.source, addresses.destination);
        if port == 443 {
            let mut refused = self.quic_refused.lock().unwrap();
            match refused.get(&pair) {
                Some(at) if at.elapsed() < QUIC_REFUSED_FOR => return UdpServed::Unreachable,
                Some(_) => drop(refused.remove(&pair)),
                None => {}
            }
        }
        let cfg = self.config();
        let domain = self.name_of(ip);
        let (pkg, route) = self.route(true, addresses, &domain, &cfg).await;
        let mut kind = route.kind;
        if port == 443 {
            // Many servers refuse QUIC. Told that nobody listens, the application takes TCP at once.
            let host = if domain.is_empty() { ip.to_string() } else { domain.clone() };
            let refuse = route.drop_quic && kind != Kind::Vpn
                || self.quic_dead.lock().unwrap().get(&ip).is_some_and(|at| at.elapsed() < QUIC_ASK_AGAIN)
                || kind == Kind::Vpn && !(cfg.quic && self.passes_quic(&self.candidates(&route.server, route.pinned)[0]))
                || !cfg.whitelist && kind == Kind::Bypass
                || kind == Kind::Direct
                    && !route.pinned
                    && (!self.direct_ok(&host) || !cfg.ipv6 && ip.is_ipv6());
            if refuse {
                self.refuse_quic(pair);
                return UdpServed::Unreachable;
            }
        }
        if kind == Kind::Bypass {
            kind = if cfg.whitelist && !route.server.is_empty() { Kind::Vpn } else { Kind::Direct };
        }
        // QUIC tells us itself whether it is answered, everything else is remembered.
        let place = (port != 443).then(|| place(&pkg, ip, port, &domain, true));
        let ways = match &place {
            Some(place) => self.ways_for(place, &Route { kind, ..route.clone() }, &route.server, &cfg),
            None => Vec::new(),
        };
        if let Some(way) = ways.first().filter(|_| ways.len() > 1) {
            kind = if way.is_empty() { Kind::Direct } else { Kind::Vpn };
        }
        let mut event = Event {
            pkg,
            domain,
            dst_ip: ip.to_string(),
            dst_port: port,
            proto: "udp",
            route: kind.label().to_owned(),
            began: Some(Instant::now()),
            ..Event::default()
        };
        let mut key = String::new();
        let remote = match (kind, &self.servers) {
            (Kind::Direct, _) => net::dial_udp(SocketAddr::new(ip, port))
                .await
                .map(|socket| Arc::new(Direct(socket)) as Arc<dyn crate::engine::Datagrams>)
                .map_err(|e| describe(&e)),
            (Kind::Vpn, Some(servers)) if !route.server.is_empty() || ways.len() > 1 => {
                key = match ways.first() {
                    Some(way) => way.clone(),
                    None => self.candidates(&route.server, route.pinned).swap_remove(0),
                };
                event.route = format!("VPN:{key}");
                let target = Target::new(TargetAddr::Ip(ip), port, Network::Udp);
                timeout(Duration::from_secs(8), servers.open_udp(&key, &target))
                    .await
                    .unwrap_or_else(|_| Err("timeout: no answer from the server".to_owned()))
            }
            _ => return UdpServed::Done,
        };
        let remote = match remote {
            Ok(remote) => remote,
            Err(error) => {
                if let Some(place) = &place {
                    self.ways.lock().unwrap().silent(place, &key, true);
                }
                event.outcome = "connect_fail";
                event.error = error;
                self.emit(event);
                return UdpServed::Done;
            }
        };

        let (id, mut close) = self.track(&key);
        let seen = Seen::default();
        let last = Mutex::new(Tick::now());
        let replies = flow.replies();
        let pulse = (!key.is_empty()).then(|| self.pulse_of(&key));
        // QUIC survives a change of the server: its next packet simply opens a new flow here. But only if the site
        // recognises the connection, otherwise the application has to be told.
        let moved = AtomicBool::new(false);
        let asked = AtomicU64::new(0);
        let up = async {
            let mut begun = false;
            while let Some(datagram) = flow.recv().await {
                if !begun {
                    begun = true;
                    moved.store(port == 443 && !quic::begins(&datagram), Ordering::Relaxed);
                }
                if !remote.send(&datagram).await {
                    return;
                }
                if let Some(pulse) = pulse.as_ref().filter(|_| seen.rx.load(Ordering::Relaxed) > 0) {
                    pulse.sent();
                }
                *last.lock().unwrap() = Tick::now();
                seen.tx.fetch_add(datagram.len() as u64, Ordering::Relaxed);
                asked.fetch_add(1, Ordering::Relaxed);
                self.sent.fetch_add(datagram.len() as u64, Ordering::Relaxed);
            }
        };
        let down = async {
            while let Some(datagram) = remote.recv().await {
                let len = datagram.len() as u64;
                let greeted = port == 443 && quic::is_answer(&datagram);
                if !replies.send(datagram.into()).await {
                    return;
                }
                *last.lock().unwrap() = Tick::now();
                if let Some(pulse) = &pulse {
                    pulse.got(len);
                    if greeted {
                        self.note_quic(&key, true);
                    }
                }
                if seen.rx.fetch_add(len, Ordering::Relaxed) == 0 {
                    self.answered(&event);
                    if let Some(place) = &place {
                        self.ways.lock().unwrap().answered(place, &key);
                    }
                }
                self.received.fetch_add(len, Ordering::Relaxed);
            }
        };
        let unknown = async {
            if port == 443 && !key.is_empty() {
                sleep(QUIC_MOVED_WAIT).await;
                if !moved.load(Ordering::Relaxed) {
                    sleep(QUIC_WAIT - QUIC_MOVED_WAIT).await;
                }
                if seen.rx.load(Ordering::Relaxed) == 0 && seen.tx.load(Ordering::Relaxed) > 0 {
                    return;
                }
            }
            std::future::pending::<()>().await;
        };
        let idle = async {
            loop {
                let until = *last.lock().unwrap() + UDP_IDLE;
                if Tick::now() >= until {
                    return;
                }
                sleep_until(until).await;
            }
        };
        // Datagrams are lost on every way, so the next ones may simply go another one: a new flow opens for them.
        let elsewhere = async {
            let Some(place) = place.as_ref().filter(|_| ways.len() > 1) else {
                return std::future::pending::<()>().await;
            };
            loop {
                sleep(UDP_SILENT).await;
                if seen.rx.load(Ordering::Relaxed) > 0 {
                    return std::future::pending::<()>().await;
                }
                if asked.load(Ordering::Relaxed) >= UDP_SILENT_AFTER {
                    let mut known = self.ways.lock().unwrap();
                    known.silent(place, &key, true);
                    if known.untried(place, &ways) {
                        return;
                    }
                }
            }
        };
        let served = tokio::select! {
            () = elsewhere => UdpServed::Done,
            () = up => UdpServed::Done,
            () = down => UdpServed::Done,
            () = idle => UdpServed::Done,
            () = unknown => {
                if !moved.load(Ordering::Relaxed) {
                    self.note_quic(&key, false);
                    let mut dead = self.quic_dead.lock().unwrap();
                    if dead.len() >= 512 {
                        dead.clear();
                    }
                    dead.insert(ip, Instant::now());
                }
                self.refuse_quic(pair);
                UdpServed::Unreachable
            }
            _ = close.wait_for(|closed| *closed) => UdpServed::Done,
        };
        self.flows.lock().unwrap().remove(&id);
        self.finish(event, &seen);
        served
    }

    fn refuse_quic(&self, pair: (SocketAddr, SocketAddr)) {
        let mut refused = self.quic_refused.lock().unwrap();
        if refused.len() >= 2048 {
            refused.clear();
        }
        refused.insert(pair, Instant::now());
    }

    fn finish(&self, mut event: Event, seen: &Seen) {
        event.tx_bytes = seen.tx.load(Ordering::Relaxed);
        event.rx_bytes = seen.rx.load(Ordering::Relaxed);
        // A page closed before the site had time to answer says nothing about the site.
        let left = event.began.is_some_and(|began| began.elapsed() < LEFT_EARLY);
        event.outcome = if event.tx_bytes > 0 && event.rx_bytes == 0 && !left { "blackhole" } else { "ok" };
        self.emit(event);
    }
}

fn place(app: &str, ip: IpAddr, port: u16, domain: &str, udp: bool) -> Place {
    let host = if domain.is_empty() { ip.to_string() } else { domain.to_owned() };
    Place { app: app.to_owned(), host, port, udp }
}

pub struct Direct(pub tokio::net::UdpSocket);

#[async_trait::async_trait]
impl crate::engine::Datagrams for Direct {
    async fn send(&self, payload: &[u8]) -> bool {
        // A datagram too large for the way is lost, as it would be without us; a dead socket ends the flow.
        match self.0.send(payload).await {
            Ok(_) => true,
            Err(e) => e.raw_os_error() == Some(libc::EMSGSIZE),
        }
    }
    async fn recv(&self) -> Option<Vec<u8>> {
        let mut buf = Vec::new();
        loop {
            self.0.readable().await.ok()?;
            buf.reserve(2048);
            // One datagram may be up to 64 KB; most are small, so the buffer grows only when needed.
            let mut len: libc::c_int = 0;
            // SAFETY: FIONREAD writes one int.
            unsafe { libc::ioctl(std::os::fd::AsRawFd::as_raw_fd(&self.0), libc::FIONREAD as _, &mut len) };
            buf.reserve((len.max(0) as usize).max(2048));
            match self.0.try_recv_buf(&mut buf) {
                Ok(_) => return Some(buf),
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
                Err(_) => return None,
            }
        }
    }
}

/// Gives the applications' connections to the stack.
pub struct Host(pub Arc<Stack>);

#[async_trait::async_trait]
impl FlowHost for Host {
    async fn open_tcp(&self, flow: FlowAddresses, first: Vec<u8>) -> Option<HostTcp> {
        self.0.tcp(flow, first).await
    }
    async fn serve_udp(&self, flow: HostUdpFlow) -> UdpServed {
        self.0.udp(flow).await
    }
}

async fn report(mut queue: mpsc::Receiver<Event>) {
    let mut batch: Vec<Event> = Vec::new();
    let mut urgent = false;
    // The timer runs only while something is waiting to be sent: an idle phone must not be woken up.
    let timer = sleep(Duration::ZERO);
    tokio::pin!(timer);
    loop {
        let flush = tokio::select! {
            event = queue.recv() => match event {
                Some(event) => {
                    let bad = !matches!(event.outcome, "ok" | "open");
                    batch.push(event);
                    if bad && !urgent {
                        urgent = true;
                        timer.as_mut().reset(Tick::now() + Duration::from_millis(150));
                    } else if batch.len() == 1 {
                        timer.as_mut().reset(Tick::now() + Duration::from_secs(3));
                    }
                    batch.len() >= 64
                }
                None => {
                    send(&mut batch).await;
                    return;
                }
            },
            () = &mut timer, if !batch.is_empty() => true,
        };
        if flush {
            urgent = false;
            send(&mut batch).await;
        }
    }
}

async fn send(batch: &mut Vec<Event>) {
    if let Ok(json) = serde_json::to_string(&batch) {
        if !batch.is_empty() {
            let _ = tokio::task::spawn_blocking(move || hooks::telemetry(&json)).await;
        }
    }
    batch.clear();
}

// ---- Streams ----

#[derive(Default)]
pub struct Seen {
    tx: AtomicU64,
    rx: AtomicU64,
}

/// The far end of a connection: counts bytes, listens to the pulse of the server and reports how it ended.
struct Relay {
    stack: Arc<Stack>,
    id: u64,
    inner: BoxedTransportStream,
    /// The beginning of the answer, already read.
    first: io::Cursor<Vec<u8>>,
    seen: Arc<Seen>,
    pulse: Option<Arc<Pulse>>,
    event: Option<Event>,
    /// The way is being tried: whether it works is to be remembered.
    trial: Option<(Place, String)>,
    /// Closed from the other side.
    ended: bool,
    since: Tick,
}

impl Relay {
    fn new(
        stack: Arc<Stack>,
        id: u64,
        inner: BoxedTransportStream,
        first: Vec<u8>,
        pulse: Option<Arc<Pulse>>,
        event: Option<Event>,
    ) -> Self {
        Self { stack, id, inner, first: io::Cursor::new(first), seen: Arc::default(), pulse, event, trial: None, ended: false, since: Tick::now() }
    }

    fn got(&self, n: u64) {
        if self.seen.rx.fetch_add(n, Ordering::Relaxed) == 0 {
            if let Some(event) = &self.event {
                self.stack.answered(event);
            }
            if let Some((place, way)) = &self.trial {
                self.stack.ways.lock().unwrap().answered(place, way);
            }
        }
        self.stack.received.fetch_add(n, Ordering::Relaxed);
        if let Some(pulse) = &self.pulse {
            pulse.got(n);
        }
    }
}

impl Drop for Relay {
    fn drop(&mut self) {
        self.stack.flows.lock().unwrap().remove(&self.id);
        let asked = self.seen.tx.load(Ordering::Relaxed) > 0 && self.seen.rx.load(Ordering::Relaxed) == 0;
        if let Some((place, way)) = self.trial.take().filter(|_| asked) {
            let sure = self.ended || self.since.elapsed() > LEFT_EARLY;
            self.stack.ways.lock().unwrap().silent(&place, &way, sure);
        }
        if let Some(mut event) = self.event.take() {
            if self.ended {
                event.began = None; // it is the other side that has left
            }
            self.stack.finish(event, &self.seen);
        }
    }
}

impl AsyncRead for Relay {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        let before = buf.filled().len();
        if !self.first.get_ref().is_empty() {
            let at = self.first.position() as usize;
            let n = buf.remaining().min(self.first.get_ref().len() - at);
            buf.put_slice(&self.first.get_ref()[at..at + n]);
            self.first.set_position((at + n) as u64);
            if at + n == self.first.get_ref().len() {
                self.first = io::Cursor::default();
            }
        } else {
            match Pin::new(&mut self.inner).poll_read(cx, buf) {
                Poll::Pending => return Poll::Pending,
                Poll::Ready(Ok(())) => {}
                Poll::Ready(Err(error)) => {
                    self.ended = true;
                    return Poll::Ready(Err(error));
                }
            }
        }
        let n = (buf.filled().len() - before) as u64;
        if n > 0 {
            self.got(n);
        } else if buf.remaining() > 0 {
            self.ended = true;
        }
        Poll::Ready(Ok(()))
    }
}

impl AsyncWrite for Relay {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<io::Result<usize>> {
        let written = Pin::new(&mut self.inner).poll_write(cx, buf);
        if let Poll::Ready(Ok(n)) = written {
            self.seen.tx.fetch_add(n as u64, Ordering::Relaxed);
            self.stack.sent.fetch_add(n as u64, Ordering::Relaxed);
            if let Some(pulse) = &self.pulse {
                pulse.sent();
            }
        }
        written
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

impl TransportStream for Relay {
    fn poll_read_direct(self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        self.poll_read(cx, buf)
    }
    fn poll_write_direct(self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<io::Result<usize>> {
        self.poll_write(cx, buf)
    }
}

/// A stream whose first bytes have already been read.
struct Prefixed<S> {
    first: Vec<u8>,
    inner: S,
}

impl<S: AsyncRead + Unpin> AsyncRead for Prefixed<S> {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        if self.first.is_empty() {
            return Pin::new(&mut self.inner).poll_read(cx, buf);
        }
        let n = buf.remaining().min(self.first.len());
        buf.put_slice(&self.first[..n]);
        self.first.drain(..n);
        Poll::Ready(Ok(()))
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for Prefixed<S> {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.inner).poll_write(cx, buf)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}
