//! Life of connections with servers that answer, fall silent, refuse and come back.

use std::collections::HashMap;
use std::ffi::{c_char, c_int, CStr, CString};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, Once};
use std::time::{Duration, Instant};

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::Mutex as AsyncMutex;
use tokio::time::{sleep, timeout, Instant as Tick};
use xray_core_rs::{FlowAddresses, FlowHost, HostTcp, HostUdpFlow, UdpServed};
use xray_routing::{Target, TargetAddr};
use xray_transport::BoxedTransportStream;

use crate::dpi::Store;
use crate::engine::{Datagrams, Engine, Servers};
use crate::hooks::{self, Hooks};
use crate::net::{Pipe, Resolver};
use crate::share::{Guest, Proxy};
use crate::sniff::{self, tests::hello};
use crate::stack::{Config, Host, Stack};

// ---- The application: routes are written in the names of sites ----

/// "v-KEY.x" - through a server, "w-KEY.x" - the same, but directly when no server helps, "p-KEY.x" - through this one only, "d.x" - directly, "o.x" - only directly,
/// "s.x" - past inspection. Without a name the port tells.
extern "C" fn select_route(
    _: *const c_char,
    domain: *const c_char,
    _: *const c_char,
    port: c_int,
    _: *const c_char,
) -> *mut c_char {
    let domain = unsafe { CStr::from_ptr(domain) }.to_str().unwrap();
    let label = domain.split('.').next().unwrap();
    let route = match (label.split_once('-'), label) {
        (Some(("v", key)), _) => format!("VPN|{key}||"),
        (Some(("w", key)), _) => format!("VPN|{key}||d"),
        (Some(("p", key)), _) => format!("VPN|{key}||p"),
        (_, "d") => "DIRECT|||".to_owned(),
        (_, "o") => "DIRECT|||p".to_owned(),
        (_, "s") => "DPI_BYPASS||split-1|".to_owned(),
        _ if port == 7000 || port == 22 => "VPN|a||".to_owned(),
        _ => "BLOCK|||".to_owned(),
    };
    unsafe { libc::strdup(CString::new(route).unwrap().as_ptr()) }
}

static REPORTS: Mutex<Vec<serde_json::Value>> = Mutex::new(Vec::new());

extern "C" fn telemetry(batch: *const c_char) {
    let batch = unsafe { CStr::from_ptr(batch) }.to_str().unwrap();
    REPORTS.lock().unwrap().extend(serde_json::from_str::<Vec<_>>(batch).unwrap());
}

/// Outcomes reported for a site.
async fn reports(domain: &str) -> Vec<(String, String)> {
    sleep(Duration::from_secs(4)).await;
    let all = REPORTS.lock().unwrap();
    let field = |report: &serde_json::Value, name: &str| report[name].as_str().unwrap().to_owned();
    all.iter().filter(|r| r["domain"] == domain).map(|r| (field(r, "route"), field(r, "outcome"))).collect()
}

fn install() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        hooks::set(Hooks {
            protect: None,
            resolve_app: None,
            select_route: Some(select_route),
            telemetry: Some(telemetry),
        });
    });
}

// ---- Servers ----

#[derive(Clone, Copy, PartialEq)]
enum Mood {
    /// Answers with its own name and then sends everything back.
    Good,
    Slow(u64),
    /// Takes everything and never answers.
    Silent,
    /// Takes the first bytes and closes the connection.
    Closes,
    Refuses,
    /// Loses the first datagram of every question.
    Lossy,
}

#[derive(Default)]
struct Fake {
    moods: Arc<Mutex<HashMap<String, Mood>>>,
    dials: AtomicUsize,
    links: AtomicUsize,
    questions: AtomicUsize,
    targets: Mutex<Vec<Target>>,
}

impl Fake {
    fn new(moods: &[(&str, Mood)]) -> Arc<Self> {
        install();
        let fake = Self::default();
        for (key, mood) in moods {
            fake.set(key, *mood);
        }
        Arc::new(fake)
    }
    fn set(&self, key: &str, mood: Mood) {
        self.moods.lock().unwrap().insert(key.to_owned(), mood);
    }
    fn mood(&self, key: &str) -> Mood {
        self.moods.lock().unwrap().get(key).copied().unwrap_or(Mood::Refuses)
    }
}

#[async_trait::async_trait]
impl Servers for Fake {
    fn stays(&self, key: &str) -> bool {
        key.starts_with("steady")
    }

    fn has(&self, key: &str) -> bool {
        self.moods.lock().unwrap().contains_key(key)
    }

    async fn dial_tcp(&self, key: &str, target: &Target, _: bool) -> Result<BoxedTransportStream, String> {
        self.dials.fetch_add(1, Ordering::SeqCst);
        self.targets.lock().unwrap().push(target.clone());
        let mood = self.mood(key);
        if mood == Mood::Refuses {
            return Err("connection refused".to_owned());
        }
        let (near, mut far) = tokio::io::duplex(64 * 1024);
        let (key, moods) = (key.to_owned(), self.moods.clone());
        tokio::spawn(async move {
            let mut buf = vec![0; 32 * 1024];
            let mut greeted = false;
            while let Ok(n @ 1..) = far.read(&mut buf).await {
                // It may fall silent under connections that are already open.
                let pause = match moods.lock().unwrap().get(&key).copied().unwrap_or(mood) {
                    Mood::Silent => continue,
                    Mood::Closes => return,
                    Mood::Slow(ms) if !greeted => Some(ms),
                    _ => None,
                };
                if let Some(ms) = pause {
                    sleep(Duration::from_millis(ms)).await;
                }
                if !greeted {
                    greeted = true;
                    if far.write_all(format!("{key}:").as_bytes()).await.is_err() {
                        return;
                    }
                }
                if far.write_all(&buf[..n]).await.is_err() {
                    return;
                }
            }
        });
        Ok(Box::new(Pipe(near)))
    }

    async fn open_udp(&self, key: &str, target: &Target) -> Result<Arc<dyn Datagrams>, String> {
        self.links.fetch_add(1, Ordering::SeqCst);
        let mood = self.mood(key);
        if mood == Mood::Refuses {
            return Err("connection refused".to_owned());
        }
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        let (key, moods) = (key.to_owned(), self.moods.clone());
        Ok(Arc::new(FakeLink { key, moods, dns: target.port == 53, tx, rx: AsyncMutex::new(rx), seen: AtomicUsize::new(0) }))
    }
}

struct FakeLink {
    key: String,
    moods: Arc<Mutex<HashMap<String, Mood>>>,
    dns: bool,
    tx: tokio::sync::mpsc::UnboundedSender<Vec<u8>>,
    rx: AsyncMutex<tokio::sync::mpsc::UnboundedReceiver<Vec<u8>>>,
    seen: AtomicUsize,
}

/// 5.6.7.8 for any name, for a minute.
fn dns_answer(query: &[u8]) -> Vec<u8> {
    let mut out = sniff::dns_empty_reply(query).unwrap();
    out[7] = 1;
    out.extend([0xC0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 5, 6, 7, 8]);
    out
}

#[async_trait::async_trait]
impl Datagrams for FakeLink {
    async fn send(&self, payload: &[u8]) -> bool {
        let seen = self.seen.fetch_add(1, Ordering::SeqCst);
        let mood = self.moods.lock().unwrap().get(&self.key).copied().unwrap_or(Mood::Silent);
        if mood == Mood::Silent || mood == Mood::Lossy && seen % 2 == 0 {
            return true;
        }
        if payload.get(1..5) == Some(&[0x1A, 0x2A, 0x3A, 0x4A]) {
            let mut versions = payload[..30].to_vec();
            versions[1..5].fill(0);
            return self.tx.send(versions).is_ok();
        }
        self.tx.send(if self.dns { dns_answer(payload) } else { payload.to_vec() }).is_ok()
    }
    async fn recv(&self) -> Option<Vec<u8>> {
        self.rx.lock().await.recv().await
    }
}

// ---- Shorthand ----

fn config(server: &str, standby: &[&str]) -> Config {
    Config {
        local_dns: "127.0.0.1".into(),
        remote_dns: "1.1.1.1".into(),
        network: "home".into(),
        server: server.into(),
        standby: standby.iter().map(|s| s.to_string()).collect(),
        root: true,
        ..Config::default()
    }
}

fn stack(cfg: Config, servers: &Arc<Fake>) -> Arc<Stack> {
    Stack::new(cfg, Some(servers.clone()), Arc::new(Store::default()))
}

fn flow(to: SocketAddr) -> FlowAddresses {
    FlowAddresses { source: ([10, 111, 0, 1], 40000).into(), destination: to }
}

fn https() -> SocketAddr {
    ([203, 0, 113, 5], 443).into()
}

async fn open(stack: &Arc<Stack>, to: SocketAddr, first: &[u8]) -> Option<HostTcp> {
    Host(stack.clone()).open_tcp(flow(to), first.to_vec()).await
}

/// The name of the server that answered.
async fn who(opened: &mut Option<HostTcp>) -> String {
    let stream = &mut opened.as_mut().expect("the connection opens").stream;
    let mut name = String::new();
    loop {
        match stream.read_u8().await.unwrap() {
            b':' => return name,
            c => name.push(c.into()),
        }
    }
}

// ---- Servers fall off ----

#[tokio::test(start_paused = true)]
async fn a_silent_server_is_replaced_before_the_application_notices() {
    let servers = Fake::new(&[("a", Mood::Silent), ("b", Mood::Good)]);
    let stack = stack(config("a", &["b"]), &servers);
    let start = Tick::now();
    let raw = hello("v-a.silent");
    let mut opened = open(&stack, https(), &raw).await;
    assert_eq!(who(&mut opened).await, "b");
    assert!(start.elapsed() < Duration::from_secs(3), "{:?}", start.elapsed());
    // The hello comes back whole: the application sees one connection.
    let mut echo = vec![0; raw.len()];
    opened.as_mut().unwrap().stream.read_exact(&mut echo).await.unwrap();
    assert_eq!(echo, raw);
    assert_eq!(stack.last_answer_ms("a"), -1);
    assert!(stack.last_answer_ms("b") >= 0);

    // After the second failure in a row new connections do not wait for it at all.
    who(&mut open(&stack, https(), &raw).await).await;
    let start = Tick::now();
    assert_eq!(who(&mut open(&stack, https(), &raw).await).await, "b");
    assert!(start.elapsed() < Duration::from_millis(100));
    drop(opened);
    assert!(reports("v-a.silent").await.contains(&("VPN:b".into(), "ok".into())));
}

#[tokio::test(start_paused = true)]
async fn a_server_that_changes_its_way_is_not_set_aside() {
    let servers = Fake::new(&[("steady", Mood::Silent), ("b", Mood::Good)]);
    let stack = stack(config("steady", &["b"]), &servers);
    let raw = hello("v-steady.moving");
    let mut opened = tokio::join!(open(&stack, https(), &raw), open(&stack, https(), &raw), open(&stack, https(), &raw));
    for opened in [&mut opened.0, &mut opened.1, &mut opened.2] {
        assert_eq!(who(opened).await, "b", "nobody waits for the change");
    }
    servers.set("steady", Mood::Good);
    assert_eq!(who(&mut open(&stack, https(), &raw).await).await, "steady");

    // One that is silent for long is avoided like any other.
    servers.set("steady", Mood::Silent);
    for _ in 0..5 {
        assert_eq!(who(&mut open(&stack, https(), &raw).await).await, "b");
    }
    let start = Tick::now();
    assert_eq!(who(&mut open(&stack, https(), &raw).await).await, "b");
    assert!(start.elapsed() < Duration::from_millis(100), "{:?}", start.elapsed());
}

#[tokio::test(start_paused = true)]
async fn a_server_that_refuses_is_replaced_at_once() {
    let servers = Fake::new(&[("a", Mood::Refuses), ("c", Mood::Refuses), ("b", Mood::Good)]);
    let stack = stack(config("a", &["c", "b"]), &servers);
    let start = Tick::now();
    assert_eq!(who(&mut open(&stack, https(), &hello("v-a.refused")).await).await, "b");
    assert!(start.elapsed() < Duration::from_millis(50));
    // The same for protocols where the hello cannot be repeated.
    let mut opened = open(&stack, ([203, 0, 113, 5], 22).into(), b"SSH-2.0-test\r\n").await;
    assert_eq!(who(&mut opened).await, "b");
}

#[tokio::test(start_paused = true)]
async fn a_healthy_server_is_not_replaced_and_a_pinned_one_never() {
    let servers = Fake::new(&[("a", Mood::Slow(700)), ("b", Mood::Good), ("x", Mood::Silent)]);
    let stack = stack(config("a", &["b"]), &servers);
    assert_eq!(who(&mut open(&stack, https(), &hello("v-a.slow")).await).await, "a");
    assert_eq!(servers.dials.load(Ordering::SeqCst), 1);
    assert!(open(&stack, https(), &hello("p-x.pinned")).await.is_none());
    assert_eq!(servers.dials.load(Ordering::SeqCst), 2);
    assert_eq!(reports("p-x.pinned").await, [("VPN:x".to_owned(), "timeout".to_owned())]);
}

#[tokio::test(start_paused = true)]
async fn when_all_servers_die_connections_fail_and_come_back_with_the_servers() {
    let servers = Fake::new(&[("a", Mood::Silent), ("b", Mood::Refuses), ("c", Mood::Silent)]);
    let stack = stack(config("a", &["b", "c"]), &servers);
    let raw = hello("v-a.alldead");
    let start = Tick::now();
    assert!(open(&stack, https(), &raw).await.is_none());
    assert!(start.elapsed() <= Duration::from_secs(13));
    servers.set("c", Mood::Good);
    assert_eq!(who(&mut open(&stack, https(), &raw).await).await, "c");
    servers.set("c", Mood::Refuses);
    servers.set("a", Mood::Good);
    assert_eq!(who(&mut open(&stack, https(), &raw).await).await, "a");
}

#[tokio::test(start_paused = true)]
async fn many_connections_survive_servers_that_come_and_go() {
    let servers = Fake::new(&[("a", Mood::Good), ("b", Mood::Good), ("c", Mood::Good)]);
    let stack = stack(config("a", &["b", "c"]), &servers);
    let raw = hello("v-a.storm");
    for round in 0..30 {
        // Two of three are broken in a different way every time.
        let keys = ["a", "b", "c"];
        servers.set(keys[round % 3], if round % 2 == 0 { Mood::Silent } else { Mood::Refuses });
        servers.set(keys[(round + 1) % 3], if round % 4 < 2 { Mood::Refuses } else { Mood::Silent });
        servers.set(keys[(round + 2) % 3], Mood::Good);
        let opened = futures_util::future::join_all((0..20).map(|_| open(&stack, https(), &raw))).await;
        assert!(opened.iter().all(Option::is_some), "round {round}");
        sleep(Duration::from_secs(1)).await;
    }
}

#[tokio::test(start_paused = true)]
async fn connections_of_a_dead_server_are_closed_and_others_are_not() {
    let servers = Fake::new(&[("a", Mood::Good), ("b", Mood::Good)]);
    let stack = stack(config("a", &[]), &servers);
    let a = open(&stack, https(), &hello("v-a.drop")).await.unwrap();
    let b = open(&stack, https(), &hello("v-b.drop")).await.unwrap();
    stack.update(|_| {}, &["a".to_owned()]);
    assert!(*a.close.borrow() && !*b.close.borrow());
    stack.update(|cfg| cfg.network = "lte".into(), &[]);
    assert!(*b.close.borrow(), "sockets of the previous network are dead");
    let c = open(&stack, https(), &hello("v-a.drop")).await.unwrap();
    assert!(!*c.close.borrow());
    stack.stop();
    assert!(*c.close.borrow());
}

// ---- Without a server ----

/// A site that greets as "site" when it is alive.
async fn site(alive: bool) -> SocketAddr {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut stream, _)) = listener.accept().await {
            tokio::spawn(async move {
                let mut buf = [0; 4096];
                while let Ok(1..) = stream.read(&mut buf).await {
                    if alive {
                        let _ = stream.write_all(b"site:").await;
                    }
                }
            });
        }
    });
    addr
}

#[tokio::test]
async fn an_unreachable_site_goes_through_a_server() {
    let servers = Fake::new(&[("a", Mood::Good)]);
    let stack = stack(config("a", &[]), &servers);
    let (good, dead) = (site(true).await, site(false).await);
    assert_eq!(who(&mut open(&stack, good, &hello("d.good")).await).await, "site");
    assert_eq!(servers.dials.load(Ordering::SeqCst), 0);

    let start = Instant::now();
    assert_eq!(who(&mut open(&stack, dead, &hello("d.dead")).await).await, "a");
    assert!(start.elapsed() < Duration::from_millis(3200));
    assert!(matches!(&servers.targets.lock().unwrap()[0].addr, TargetAddr::Domain(name) if name == "d.dead"));
    let start = Instant::now();
    assert_eq!(who(&mut open(&stack, dead, &hello("d.dead")).await).await, "a");
    assert!(start.elapsed() < Duration::from_millis(500), "the second time at once");

    // The rule of the user "only directly" is kept, and so is the way past inspection.
    let dials = servers.dials.load(Ordering::SeqCst);
    assert_eq!(who(&mut open(&stack, good, &hello("o.good")).await).await, "site");
    assert_eq!(who(&mut open(&stack, good, &hello("s.good")).await).await, "site");
    assert!(open(&stack, good, &hello("blocked.good")).await.is_none());
    assert_eq!(servers.dials.load(Ordering::SeqCst), dials);
}

#[tokio::test]
async fn an_open_page_is_told_before_it_is_closed() {
    let servers = Fake::new(&[("a", Mood::Good), ("b", Mood::Silent)]);
    let stack = stack(config("a", &[]), &servers);
    let told = |outcome: &str| ("VPN:a".to_owned(), outcome.to_owned());
    let mut page = open(&stack, https(), &hello("v-a.page")).await;
    assert_eq!(who(&mut page).await, "a");
    assert_eq!(reports("v-a.page").await, [told("open")], "while the page is open");
    let mut second = open(&stack, https(), &hello("v-a.page")).await;
    assert_eq!(who(&mut second).await, "a");
    drop((page, second));
    assert_eq!(reports("v-a.page").await, [told("open"), told("ok"), told("ok")], "news only once");

    // A tab closed at once is not a failure of the site, a long silence is.
    let ask = |site: &str| format!("GET / HTTP/1.1\r\nHost: {site}\r\n\r\n").into_bytes();
    drop(open(&stack, https(), &ask("p-b.left")).await);
    let waited = open(&stack, https(), &ask("p-b.waited")).await;
    assert_eq!(reports("p-b.left").await, [("VPN:b".to_owned(), "ok".to_owned())]);
    drop(waited);
    assert_eq!(reports("p-b.waited").await, [("VPN:b".to_owned(), "blackhole".to_owned())]);
}

/// What is opened past inspection has a way back too: no such address here, or silence in answer.
#[tokio::test]
async fn a_bypass_that_does_not_work_goes_through_a_server() {
    let servers = Fake::new(&[("a", Mood::Good)]);
    let stack = stack(config("a", &[]), &servers);
    let nowhere = SocketAddr::from(([0x2001, 0xdb8, 0, 0, 0, 0, 0, 1], 443));
    let start = Instant::now();
    assert_eq!(who(&mut open(&stack, nowhere, &hello("s.nowhere")).await).await, "a");
    let silent = site(false).await;
    assert_eq!(who(&mut open(&stack, silent, &hello("s.silent")).await).await, "a");
    assert!(start.elapsed() < Duration::from_millis(6500), "{:?}", start.elapsed());
    let start = Instant::now();
    assert_eq!(who(&mut open(&stack, silent, &hello("s.silent")).await).await, "a");
    assert!(start.elapsed() < Duration::from_millis(500), "the second time at once");
    assert_eq!(who(&mut open(&stack, site(true).await, &hello("s.open")).await).await, "site");
    let told = reports("s.silent").await;
    assert_eq!(told.iter().filter(|(route, _)| route == "DPI_BYPASS").count(), 1, "{told:?}");
}

/// Sends something large and takes the whole answer.
async fn exchange(opened: &mut Option<HostTcp>) {
    let stream = &mut opened.as_mut().unwrap().stream;
    let mut answer = vec![0; 32 * 1024];
    for _ in 0..4 {
        stream.write_all(&answer.clone()).await.unwrap();
        stream.read_exact(&mut answer).await.unwrap();
    }
}

async fn closed(opened: &Option<HostTcp>, within: Duration) -> Option<Duration> {
    let (start, mut close) = (Tick::now(), opened.as_ref().unwrap().close.clone());
    let closed = timeout(within, close.wait_for(|closed| *closed)).await.is_ok_and(|closed| closed.is_ok());
    closed.then(|| start.elapsed())
}

#[tokio::test(start_paused = true)]
async fn a_server_that_dies_halfway_does_not_hold_its_connections() {
    let servers = Fake::new(&[("a", Mood::Good), ("b", Mood::Good)]);
    let stack = stack(config("a", &["b"]), &servers);
    let mut opened = open(&stack, https(), &hello("v-a.halfway")).await;
    assert_eq!(who(&mut opened).await, "a");
    exchange(&mut opened).await;
    // Nothing was sent after the last answer: only the download itself has stopped.
    servers.set("a", Mood::Silent);
    let took = closed(&opened, Duration::from_secs(10)).await.expect("the application is told");
    assert!(took < Duration::from_millis(2600), "{took:?}");
    assert_eq!(stack.config().server, "b");
    // Rules still name the old server, but nobody waits for it.
    let start = Tick::now();
    assert_eq!(who(&mut open(&stack, https(), &hello("v-a.halfway")).await).await, "b");
    assert!(start.elapsed() < Duration::from_millis(50));
    sleep(Duration::from_secs(4)).await;
    let told = |r: &serde_json::Value| r["route"] == "VPN:a" && r["outcome"] == "dead" && r["error"] == "b";
    assert!(REPORTS.lock().unwrap().iter().any(told));
}

#[tokio::test(start_paused = true)]
async fn a_finished_download_and_a_silent_network_are_not_blamed_on_the_server() {
    let servers = Fake::new(&[("a", Mood::Good), ("b", Mood::Good)]);
    let stack = stack(config("a", &["b"]), &servers);
    let mut opened = open(&stack, https(), &hello("v-a.finished")).await;
    who(&mut opened).await;
    exchange(&mut opened).await;
    assert_eq!(closed(&opened, Duration::from_secs(30)).await, None);
    let questions = servers.dials.load(Ordering::SeqCst);
    assert!(questions <= 4, "one check for one download, not {questions}");

    exchange(&mut opened).await;
    for key in ["a", "b"] {
        servers.set(key, Mood::Silent);
    }
    assert_eq!(closed(&opened, Duration::from_secs(20)).await, None);
    assert_eq!(stack.config().server, "a");
}

#[tokio::test]
async fn a_site_refused_directly_and_silent_servers() {
    let servers = Fake::new(&[("a", Mood::Refuses)]);
    let stack = stack(config("a", &[]), &servers);
    let closed = { TcpListener::bind("127.0.0.1:0").await.unwrap().local_addr().unwrap() };
    let start = Instant::now();
    assert!(open(&stack, closed, &hello("d.closed")).await.is_none());
    assert!(start.elapsed() < Duration::from_secs(1), "the application learns at once");
    servers.set("a", Mood::Good);
    assert_eq!(who(&mut open(&stack, closed, &hello("d.closed")).await).await, "a");
}

// ---- DNS ----

fn question(name: &str) -> Vec<u8> {
    sniff::dns_query(name, 1).unwrap()
}

fn address(answer: Option<Vec<u8>>) -> String {
    sniff::dns_addresses(&answer.unwrap()).first().map(|ip| ip.to_string()).unwrap_or_default()
}

#[tokio::test(start_paused = true)]
async fn questions_share_one_stream_and_are_remembered() {
    let servers = Fake::new(&[("a", Mood::Good)]);
    let stack = stack(config("a", &[]), &servers);
    let names: Vec<_> = (0..20).map(|i| question(&format!("v-a.n{i}.com"))).collect();
    let answers = futures_util::future::join_all(names.iter().map(|q| stack.resolve(q))).await;
    assert!(answers.into_iter().all(|answer| address(answer) == "5.6.7.8"));
    assert_eq!(servers.links.load(Ordering::SeqCst), 1);
    // Remembered, with the number of the new question.
    let mut again = names[0].clone();
    again[0] = 0x77;
    assert_eq!(stack.resolve(&again).await.unwrap()[0], 0x77);
    servers.set("a", Mood::Silent);
    assert_eq!(address(stack.resolve(&names[1]).await), "5.6.7.8");
    // The name of an address is known for connections without a name of their own.
    let mut opened = open(&stack, ([5, 6, 7, 8], 443).into(), b"\x01\x02\x03").await;
    assert!(opened.take().is_some());
}

#[tokio::test(start_paused = true)]
async fn dns_goes_to_a_spare_server_and_repeats_lost_packets() {
    let servers = Fake::new(&[("a", Mood::Silent), ("b", Mood::Good), ("l", Mood::Lossy)]);
    let first = stack(config("a", &["b"]), &servers);
    let start = Tick::now();
    assert_eq!(address(first.resolve(&question("x.com")).await), "5.6.7.8");
    assert!(start.elapsed() < Duration::from_millis(1200));

    let second = stack(config("l", &[]), &servers);
    let start = Tick::now();
    assert_eq!(address(second.resolve(&question("x.com")).await), "5.6.7.8");
    assert!(start.elapsed() < Duration::from_millis(500));

    // Nobody answers: an error in time, so that the application does not hang.
    let third = stack(config("a", &[]), &servers);
    let start = Tick::now();
    assert_eq!(third.resolve(&question("x.com")).await.unwrap()[3], 2);
    assert!(start.elapsed() < Duration::from_secs(9));
}

#[tokio::test]
async fn dns_over_tcp_and_udp_flows() {
    let servers = Fake::new(&[("a", Mood::Good)]);
    let stack = stack(config("a", &[]), &servers);
    let dns: SocketAddr = ([10, 111, 0, 2], 53).into();
    let query = question("y.com");
    let mut framed = (query.len() as u16).to_be_bytes().to_vec();
    framed.extend_from_slice(&query);
    let mut opened = open(&stack, dns, &framed).await.unwrap();
    for _ in 0..2 {
        let size = opened.stream.read_u16().await.unwrap();
        let mut answer = vec![0; size.into()];
        opened.stream.read_exact(&mut answer).await.unwrap();
        assert_eq!(address(Some(answer)), "5.6.7.8");
        opened.stream.write_all(&framed).await.unwrap();
    }
    assert!(open(&stack, ([10, 111, 0, 2], 853).into(), &hello("dns")).await.is_none());

    let (up, flow_in, mut down, _stop) = HostUdpFlow::detached(flow(dns));
    let serving = tokio::spawn({
        let host = Host(stack.clone());
        async move { host.serve_udp(flow_in).await }
    });
    up.send(query.into()).await.unwrap();
    let answer = timeout(Duration::from_secs(2), down.recv()).await.unwrap().unwrap();
    assert_eq!(address(Some(answer.to_vec())), "5.6.7.8");
    drop(up);
    assert_eq!(serving.await.unwrap(), UdpServed::Done);
}

// ---- UDP ----

#[tokio::test(start_paused = true)]
async fn calls_go_through_a_server_and_quic_moves_to_tcp() {
    let servers = Fake::new(&[("a", Mood::Good)]);
    let stack = stack(config("a", &[]), &servers);
    let (up, call, mut down, _stop) = HostUdpFlow::detached(flow(([203, 0, 113, 9], 7000).into()));
    let serving = tokio::spawn({
        let host = Host(stack.clone());
        async move { host.serve_udp(call).await }
    });
    for i in 0..50u8 {
        up.send(vec![i; 100].into()).await.unwrap();
        assert_eq!(down.recv().await.unwrap(), vec![i; 100]);
    }
    assert_eq!(stack.traffic(), (5000, 5000));
    let start = Tick::now();
    assert_eq!(serving.await.unwrap(), UdpServed::Done);
    assert!(start.elapsed() >= Duration::from_secs(59) && start.elapsed() < Duration::from_secs(65));

    stack.remember([203, 0, 113, 7].into(), "v-a.quic");
    for _ in 0..2 {
        let (_up, quic, _down, _stop) = HostUdpFlow::detached(flow(([203, 0, 113, 7], 443).into()));
        assert_eq!(Host(stack.clone()).serve_udp(quic).await, UdpServed::Unreachable);
    }
}

#[tokio::test(start_paused = true)]
async fn quic_goes_on_through_another_server() {
    let servers = Fake::new(&[("a", Mood::Good), ("b", Mood::Good)]);
    let mut cfg = config("a", &["b"]);
    cfg.quic = true;
    let stack = stack(cfg, &servers);
    let site: SocketAddr = ([203, 0, 113, 8], 443).into();
    stack.remember(site.ip(), "v-a.video");
    let from = |port: u16| FlowAddresses { source: ([10, 111, 0, 1], port).into(), destination: site };
    let serve = |port: u16, first: u8| {
        let (up, quic, down, stop) = HostUdpFlow::detached(from(port));
        up.try_send(vec![first; 1200].into()).unwrap();
        let host = Host(stack.clone());
        (up, down, stop, tokio::spawn(async move { host.serve_udp(quic).await }))
    };
    // Nobody knows yet whether it passes here: while the server is asked, the application takes TCP.
    assert_eq!(serve(1, 0xC0).3.await.unwrap(), UdpServed::Unreachable);
    sleep(Duration::from_millis(100)).await;
    stack.note_quic("b", true);
    // The speed of the server is known from sites opened before.
    who(&mut open(&stack, https(), &hello("v-a.known")).await).await;
    let (up, mut down, _stop, serving) = serve(2, 0xC0);
    for _ in 0..100 {
        assert_eq!(down.recv().await.unwrap().len(), 1200);
        up.send(vec![0x40; 1200].into()).await.unwrap();
    }
    servers.set("a", Mood::Silent);
    let start = Tick::now();
    while !serving.is_finished() {
        let _ = up.send(vec![0x40; 1200].into()).await;
        sleep(Duration::from_millis(100)).await;
    }
    assert_eq!(serving.await.unwrap(), UdpServed::Done);
    assert!(start.elapsed() < Duration::from_millis(2600), "{:?}", start.elapsed());
    // The next packet of the same connection comes to the site from the spare.
    let (_up, mut down, _stop, _serving) = serve(2, 0x40);
    assert_eq!(down.recv().await.unwrap().len(), 1200);
    // A site that does not recognise it: the application is told instead of waiting.
    servers.set("b", Mood::Silent);
    let start = Tick::now();
    assert_eq!(serve(3, 0x40).3.await.unwrap(), UdpServed::Unreachable);
    assert!(start.elapsed() < Duration::from_secs(2));
    // And one that never answered a new connection is not offered QUIC again.
    for port in 4..7 {
        assert_eq!(serve(port, 0xC0).3.await.unwrap(), UdpServed::Unreachable);
    }
    assert!(stack.passes_quic("b"), "one site is not a reason to give up on the server");
}

// ---- Protocols that cannot be read ----

fn game(site: &str) -> Vec<u8> {
    format!("GET / HTTP/1.1\r\nHost: {site}\r\n\r\n").into_bytes()
}

fn port(port: u16) -> SocketAddr {
    ([203, 0, 113, 5], port).into()
}

/// What the application sees when nobody answers: the connection is closed, or it gives up itself.
async fn unanswered(opened: &mut Option<HostTcp>) {
    let stream = &mut opened.as_mut().expect("the connection opens").stream;
    let answer = timeout(Duration::from_secs(3), stream.read_u8()).await;
    assert!(!matches!(answer, Ok(Ok(_))), "{answer:?}");
    *opened = None;
}

#[tokio::test(start_paused = true)]
async fn a_game_that_gets_no_answer_goes_another_way() {
    {
        let servers = Fake::new(&[("a", Mood::Silent), ("b", Mood::Silent), ("c", Mood::Good)]);
        let stack = stack(config("a", &["b", "c"]), &servers);
        // Every new attempt of the application goes through the next server.
        unanswered(&mut open(&stack, port(5999), &game("v-a.one")).await).await;
        unanswered(&mut open(&stack, port(5999), &game("v-a.one")).await).await;
        assert_eq!(who(&mut open(&stack, port(5999), &game("v-a.one")).await).await, "c");
        // Other addresses of the game begin with what works, and other protocols are left alone.
        assert_eq!(who(&mut open(&stack, port(5999), &game("v-a.two")).await).await, "c");
        unanswered(&mut open(&stack, port(6000), &game("v-a.two")).await).await;
        // On another network everything is found out again.
        stack.update(|cfg| cfg.network = "street".into(), &[]);
        unanswered(&mut open(&stack, port(5999), &game("v-a.two")).await).await;
    }
}

#[tokio::test(start_paused = true)]
async fn a_server_that_hangs_up_on_a_game_is_replaced_before_it_notices() {
    let servers = Fake::new(&[("a", Mood::Closes), ("b", Mood::Closes), ("c", Mood::Good)]);
    let stack = stack(config("a", &["b", "c"]), &servers);
    let start = Tick::now();
    let raw = game("v-a.hung");
    let mut opened = open(&stack, port(5999), &raw).await;
    assert_eq!(who(&mut opened).await, "c");
    assert!(start.elapsed() < Duration::from_millis(100), "{:?}", start.elapsed());
    let mut echo = vec![0; raw.len()];
    opened.as_mut().unwrap().stream.read_exact(&mut echo).await.unwrap();
    assert_eq!(echo, raw, "the first bytes come once");
    let dials = servers.dials.load(Ordering::SeqCst);
    assert_eq!(who(&mut open(&stack, port(5999), &game("v-a.next")).await).await, "c");
    assert_eq!(servers.dials.load(Ordering::SeqCst), dials + 1, "the next one goes there at once");
    // A form is not sent twice.
    let form = b"POST / HTTP/1.1\r\nHost: v-a.form\r\n\r\n";
    unanswered(&mut open(&stack, port(80), form).await).await;
}

#[tokio::test(start_paused = true)]
async fn one_silent_game_does_not_set_the_server_aside() {
    let servers = Fake::new(&[("a", Mood::Good), ("b", Mood::Good)]);
    let stack = stack(config("a", &["b"]), &servers);
    who(&mut open(&stack, https(), &hello("v-a.works")).await).await;
    servers.set("a", Mood::Silent);
    let games = [open(&stack, port(5999), &game("v-a.x")).await, open(&stack, port(5998), &game("v-a.y")).await];
    servers.set("a", Mood::Good);
    sleep(Duration::from_secs(6)).await;
    who(&mut open(&stack, https(), &hello("v-a.works")).await).await;
    sleep(Duration::from_secs(4)).await;
    assert_eq!(who(&mut open(&stack, https(), &hello("v-a.works")).await).await, "a");
    drop(games);
}

#[tokio::test]
async fn a_game_goes_past_the_servers_only_where_it_may_and_back() {
    let servers = Fake::new(&[("a", Mood::Closes), ("b", Mood::Good), ("x", Mood::Closes)]);
    let stack = stack(config("a", &[]), &servers);
    let answers = site(true).await;
    assert_eq!(who(&mut open(&stack, answers, &game("w-a.may")).await).await, "site");
    for _ in 0..3 {
        unanswered(&mut open(&stack, answers, &game("v-a.may-not")).await).await;
        unanswered(&mut open(&stack, answers, &game("p-x.game")).await).await;
    }
    assert!(reports("v-a.may-not").await.iter().all(|(route, outcome)| route == "VPN:a" && outcome == "blackhole"));
    assert!(reports("w-a.may").await.iter().any(|(route, outcome)| route == "DIRECT" && outcome == "ok"));

    // What is silent directly opens through a server.
    stack.update(|cfg| cfg.server = "b".into(), &[]);
    let silent = site(false).await;
    unanswered(&mut open(&stack, silent, &game("d.silent")).await).await;
    assert_eq!(who(&mut open(&stack, silent, &game("d.silent")).await).await, "b");
    unanswered(&mut open(&stack, silent, &game("o.silent")).await).await;
    unanswered(&mut open(&stack, silent, &game("o.silent")).await).await;
}

#[tokio::test(start_paused = true)]
async fn only_what_rests_for_hours_takes_the_quiet_server() {
    let servers = Fake::new(&[("steady", Mood::Good), ("tcp", Mood::Good)]);
    let mut cfg = config("steady", &["tcp"]);
    (cfg.quiet, cfg.awake) = ("tcp".into(), true);
    let stack = stack(cfg, &servers);
    assert_eq!(who(&mut open(&stack, port(5999), &game("v-steady.game")).await).await, "steady");
    assert_eq!(who(&mut open(&stack, port(5228), &game("v-steady.push")).await).await, "tcp");
    stack.update(|cfg| cfg.awake = false, &[]);
    assert_eq!(who(&mut open(&stack, port(5999), &game("v-steady.night")).await).await, "tcp");
}

#[tokio::test(start_paused = true)]
async fn datagrams_without_an_answer_go_another_way() {
    let servers = Fake::new(&[("a", Mood::Silent), ("b", Mood::Good)]);
    let stack = stack(config("a", &["b"]), &servers);
    let (up, call, _down, _stop) = HostUdpFlow::detached(flow(([203, 0, 113, 9], 7000).into()));
    let first = tokio::spawn({ let stack = stack.clone(); async move { Host(stack).serve_udp(call).await } });
    let start = Tick::now();
    for _ in 0..3 {
        up.send(b"move".to_vec().into()).await.unwrap();
    }
    assert_eq!(first.await.unwrap(), UdpServed::Done);
    assert!(start.elapsed() < Duration::from_secs(5), "{:?}", start.elapsed());
    let (up, call, mut down, _stop) = HostUdpFlow::detached(flow(([203, 0, 113, 9], 7000).into()));
    tokio::spawn(async move { Host(stack).serve_udp(call).await });
    up.send(b"move".to_vec().into()).await.unwrap();
    assert_eq!(down.recv().await.unwrap().to_vec(), b"move");
}

// ---- Other devices ----

#[tokio::test(start_paused = true)]
async fn a_guest_moves_to_the_next_server_alone() {
    let servers = Fake::new(&[("a", Mood::Refuses), ("b", Mood::Good)]);
    let mut cfg = config("a", &["b"]);
    cfg.guests = vec!["a".into(), "b".into()];
    let (guest, other) = (stack(cfg.clone(), &servers), stack(cfg, &servers));
    for _ in 0..3 {
        assert!(open(&guest, https(), &hello("site.guest")).await.is_none());
    }
    assert_eq!(who(&mut open(&guest, https(), &hello("site.guest")).await).await, "b");
    assert_eq!((guest.config().server.as_str(), other.config().server.as_str()), ("b", "a"));
}

#[tokio::test]
async fn the_web_proxy_lets_in_only_with_a_password() {
    let servers = Fake::new(&[("a", Mood::Good)]);
    assert!(Proxy::open("8.8.8.8", "long-password-1", "a", servers.clone()).await.is_err());
    assert!(Proxy::open("192.168.0.1", "short", "a", servers.clone()).await.is_err());
    assert!(Proxy::open("192.168.0.1", "long-password-1", "zz", servers.clone()).await.is_err());

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let _proxy = Proxy::serve_for_tests(listener, "long-password-1", "a", servers.clone());
    let token = {
        use base64::prelude::{Engine as _, BASE64_STANDARD};
        BASE64_STANDARD.encode("shield:long-password-1")
    };
    let ask = |line: &str, token: &str| {
        let ask = format!("{line} HTTP/1.1\r\nHost: x\r\nProxy-Authorization: Basic {token}\r\n\r\n");
        async move {
            let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
            stream.write_all(ask.as_bytes()).await.unwrap();
            let mut answer = vec![0; 12];
            stream.read_exact(&mut answer).await.unwrap();
            (String::from_utf8(answer).unwrap(), stream)
        }
    };
    assert_eq!(ask("CONNECT site.com:443", "wrong").await.0, "HTTP/1.1 407");
    for (line, status) in [
        ("CONNECT 192.168.1.1:443", 403),
        ("CONNECT localhost:443", 403),
        ("CONNECT [fd00::1]:443", 403),
        ("CONNECT [::ffff:10.0.0.1]:443", 403),
        ("CONNECT site.com:22", 403),
        ("GET /relative", 400),
    ] {
        assert_eq!(ask(line, &token).await.0, format!("HTTP/1.1 {status}"), "{line}");
    }
    let (status, mut stream) = ask("CONNECT site.com:443", &token).await;
    assert_eq!(status, "HTTP/1.1 200");
    let mut rest = vec![0; " Connection Established\r\n\r\n".len()];
    stream.read_exact(&mut rest).await.unwrap();
    stream.write_all(b"ping").await.unwrap();
    let mut echo = [0; 6];
    stream.read_exact(&mut echo).await.unwrap();
    assert_eq!(&echo, b"a:ping");
    assert_eq!(ask("GET http://site.com/page", &token).await.0, "a:GET /page ");
}

/// The whole way: our WireGuard client, the guest's device, its own TUN and a server.
#[tokio::test(flavor = "multi_thread")]
async fn a_wireguard_guest_opens_sites() {
    use base64::prelude::{Engine as _, BASE64_STANDARD};
    let servers = Fake::new(&[("a", Mood::Good)]);
    let (host, client) = ([11u8; 32], [22u8; 32]);
    let guest = Guest::open("127.0.0.1", 0, host, client, &["a".to_owned()], Some(servers.clone())).await.unwrap();
    assert!(guest.profile.contains("Endpoint = 127.0.0.1:51820") && guest.profile.contains("10.231.1.2/32"));
    let public = x25519_dalek::PublicKey::from(&x25519_dalek::StaticSecret::from(host));

    let engine = Engine::new(Arc::new(Resolver::default())).unwrap();
    engine
        .upsert(
            "guest",
            &serde_json::json!({"protocol": "wireguard", "settings": {
                "secretKey": BASE64_STANDARD.encode(client),
                "address": ["10.231.1.2/32"],
                "mtu": 1280,
                "peers": [{"publicKey": BASE64_STANDARD.encode(public.as_bytes()), "endpoint": "127.0.0.1:51820"}],
            }}),
        )
        .unwrap();
    let target = crate::engine::target("192.0.2.1", 443, xray_routing::Network::Tcp);
    let work = async {
        let mut stream = engine.dial_tcp("guest", &target, true).await.unwrap();
        let raw = hello("any.site");
        stream.write_all(&raw).await.unwrap();
        stream.flush().await.unwrap();
        let mut echo = vec![0; raw.len() + 2];
        stream.read_exact(&mut echo).await.unwrap();
        assert_eq!(echo[..2], *b"a:");
        assert_eq!(echo[2..], raw);
        // A megabyte there and back.
        let big: Vec<u8> = (0..1 << 20).map(|i| (i * 7 >> 3) as u8).collect();
        let (mut read, mut write) = tokio::io::split(stream);
        let sent = big.clone();
        let writing = tokio::spawn(async move {
            write.write_all(&sent).await.unwrap();
            write.flush().await.unwrap();
            write
        });
        let mut back = vec![0; big.len()];
        read.read_exact(&mut back).await.unwrap();
        assert!(back == big);
        writing.await.unwrap();
        let link = engine
            .open_udp("guest", &crate::engine::target("192.0.2.2", 2345, xray_routing::Network::Udp))
            .await
            .unwrap();
        assert!(link.send(b"world").await);
        assert_eq!(link.recv().await.unwrap(), b"world");
    };
    timeout(Duration::from_secs(20), work).await.expect("the guest works");
    let (tx, rx) = guest.traffic();
    assert!(tx > 1 << 20 && rx > 1 << 20);
    guest.close().await;
}

#[tokio::test]
async fn servers_are_loaded_replaced_and_removed() {
    let engine = Engine::new(Arc::new(Resolver::default())).unwrap();
    let vless = serde_json::json!({"protocol": "vless", "settings": {"vnext": [{"address": "127.0.0.1", "port": 1,
        "users": [{"id": "b831381d-6324-4d53-ad4f-8cda48b30811", "encryption": "none"}]}]},
        "streamSettings": {"network": "tcp", "security": "none"}});
    engine.upsert("k", &vless).unwrap();
    engine.upsert("k", &vless).unwrap();
    assert!(engine.has("k") && engine.loaded() == ["k"]);
    assert!(engine.upsert("bad", &serde_json::json!({"protocol": "nonsense"})).is_err());
    assert!(!engine.has("bad"));
    let target = crate::engine::target("example.com", 443, xray_routing::Network::Tcp);
    assert!(engine.dial_tcp("k", &target, false).await.is_err());
    // Fields of other clients do not make a server unusable.
    let mut foreign = vless.clone();
    foreign["sendThrough"] = "0.0.0.0".into();
    foreign["proxySettings"] = serde_json::json!({"tag": "x"});
    foreign["settings"]["vnext"][0]["users"][0]["alterId"] = 0.into();
    foreign["settings"]["vnext"][0]["address"] = "example.com".into();
    foreign["streamSettings"]["sockopt"] = serde_json::json!({"dialerProxy": "fragment", "tcpcongestion": "bbr"});
    engine.upsert("foreign", &foreign).unwrap();
    engine.remove("foreign");
    engine.remove("k");
    assert_eq!(engine.dial_tcp("k", &target, false).await.err().unwrap(), "outbound unavailable");
}

/// Compares with the Go core: `CASES=file cargo test cases_json`.
#[tokio::test]
async fn cases_json() {
    let Ok(path) = std::env::var("CASES") else { return };
    let all: serde_json::Map<String, serde_json::Value> =
        serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
    let mut out = serde_json::Map::new();
    for (name, outbound) in all {
        let engine = Engine::new(Arc::new(Resolver::default())).unwrap();
        out.insert(name, engine.upsert("k", &outbound).err().unwrap_or_default().into());
    }
    std::fs::write(path + ".rs", serde_json::Value::from(out).to_string()).unwrap();
}

/// Every kind of server for real: `E2E=file` lists outbounds of a running Xray that leads 203.0.113.0/24 to a web
/// server and 127.0.0.1:9999 to an UDP echo.
#[tokio::test(flavor = "multi_thread")]
async fn e2e() {
    let Ok(path) = std::env::var("E2E") else { return };
    let all: serde_json::Map<String, serde_json::Value> =
        serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
    let engine = Arc::new(Engine::new(Arc::new(Resolver::default())).unwrap());
    let checks = all.into_iter().map(|(name, outbound)| {
        let engine = engine.clone();
        async move {
            if let Err(error) = engine.upsert(&name, &outbound) {
                return format!("{name}: not loaded: {error}");
            }
            let tcp = async {
                let target = crate::engine::target("203.0.113.9", 80, xray_routing::Network::Tcp);
                let mut stream = engine.dial_tcp(&name, &target, true).await?;
                let ask = b"GET /5m.bin HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n";
                stream.write_all(ask).await.map_err(|e| e.to_string())?;
                stream.flush().await.map_err(|e| e.to_string())?;
                let mut all = Vec::new();
                let read = stream.read_to_end(&mut all).await;
                match all.len() > 5 << 20 {
                    true => Ok("ok".to_owned()),
                    false => Err(format!("only {} bytes, {read:?}", all.len())),
                }
            };
            let tcp = timeout(Duration::from_secs(15), tcp).await.unwrap_or(Err("timeout".into()));
            let udp = async {
                let target = crate::engine::target("127.0.0.1", 9999, xray_routing::Network::Udp);
                let link = engine.open_udp(&name, &target).await?;
                for size in [1usize, 1200] {
                    link.send(&vec![7; size]).await;
                    if link.recv().await.ok_or("closed")? != vec![7; size] {
                        return Err::<String, String>("wrong answer".into());
                    }
                }
                Ok("ok".to_owned())
            };
            let udp = timeout(Duration::from_secs(8), udp).await.unwrap_or(Err("timeout".into()));
            format!("{name}: tcp {} udp {}", tcp.unwrap_or_else(|e| e), udp.unwrap_or_else(|e| e))
        }
    });
    let mut lines = futures_util::future::join_all(checks).await;
    lines.sort();
    println!("{}", lines.join("\n"));
}

/// Servers of subscriptions: every address with Hysteria is an exit, the first working others are entries.
async fn exits_and_entries(servers: &[serde_json::Value]) -> (Vec<serde_json::Value>, Vec<serde_json::Value>) {
    let mut seen = std::collections::HashSet::new();
    let (mut exits, mut ways) = (Vec::new(), Vec::new());
    for server in servers {
        let outbound: serde_json::Value = serde_json::from_str(server["outboundJson"].as_str().unwrap()).unwrap();
        let settings = &outbound["settings"];
        let host = settings["address"].as_str().or(settings["vnext"][0]["address"].as_str()).unwrap_or_default().to_owned();
        if host.is_empty() || !seen.insert(host) {
            continue;
        }
        match outbound["protocol"].as_str().unwrap() {
            "hysteria" | "hysteria2" => exits.push(outbound),
            "vless" | "trojan" => ways.push(outbound),
            _ => {}
        }
    }
    println!("exits {}, possible entries {}", exits.len(), ways.len());
    let engine = Arc::new(Engine::new(Arc::new(Resolver::default())).unwrap());
    let mut checks: futures_util::stream::FuturesUnordered<_> = ways.into_iter().enumerate().map(|(n, way)| {
        let engine = engine.clone();
        async move {
            sleep(Duration::from_millis(60 * n as u64)).await;
            let key = format!("w{n}");
            engine.upsert(&key, &way).ok()?;
            let target = crate::engine::target("8.8.8.8", 53, xray_routing::Network::Udp);
            let asked = async {
                let link = engine.open_udp(&key, &target).await.ok()?;
                link.send(&sniff::dns_query("example.com", 1)?).await;
                link.recv().await
            };
            let works = timeout(Duration::from_secs(5), asked).await.ok().flatten().is_some();
            engine.remove(&key);
            works.then_some(way)
        }
    }).collect();
    let mut entries = Vec::new();
    while let Some(way) = futures_util::StreamExt::next(&mut checks).await {
        entries.extend(way);
        if entries.len() == 3 {
            break;
        }
    }
    println!("entries that work: {}", entries.len());
    (exits, entries)
}

/// `ANCHOR=-` or a file with {"exits": [..], "entries": [..], "host", "path"}: a download through each exit goes on while
/// the entry in front of it is replaced. Prints numbers only.
#[tokio::test(flavor = "multi_thread")]
async fn anchor() {
    let Ok(path) = std::env::var("ANCHOR") else { return };
    let text = if path == "-" { std::io::read_to_string(std::io::stdin()).unwrap() } else { std::fs::read_to_string(&path).unwrap() };
    let mut all: serde_json::Value = serde_json::from_str(&text).unwrap();
    if let Some(servers) = all.as_array() {
        let (mut exits, entries) = exits_and_entries(servers).await;
        exits.truncate(std::env::var("EXITS").ok().and_then(|v| v.parse().ok()).unwrap_or(40));
        all = serde_json::json!({"exits": exits, "entries": entries, "host": "speed.cloudflare.com", "path": "/__down?bytes=90000000"});
    }
    let entries = Arc::new(all["entries"].as_array().unwrap().clone());
    let (host, path) = (all["host"].as_str().unwrap().to_owned(), all["path"].as_str().unwrap().to_owned());
    let mut jobs = tokio::task::JoinSet::new();
    let turns = Arc::new(tokio::sync::Semaphore::new(6));
    for (n, exit) in all["exits"].as_array().unwrap().iter().cloned().enumerate() {
        let (entries, host, path, turns) = (entries.clone(), host.clone(), path.clone(), turns.clone());
        jobs.spawn(async move {
            let _turn = turns.acquire().await;
            let engine = Arc::new(Engine::new(Arc::new(Resolver::default())).unwrap());
            // Every entry is a way, and the one in use is taken away again and again.
            let ways = |from: usize| -> serde_json::Value {
                let ways = entries.iter().enumerate().skip(from);
                ways.map(|(n, entry)| serde_json::json!({"key": format!("e{n}"), "outbound": entry})).collect()
            };
            let mut outbound = exit;
            outbound["ways"] = ways(0);
            if let Err(error) = engine.upsert("k", &outbound) {
                return format!("{n}: not loaded {error}");
            }
            let target = crate::engine::target(&host, 80, xray_routing::Network::Tcp);
            let run = async {
                let start = Instant::now();
                let mut stream = engine.dial_tcp("k", &target, false).await.map_err(|_| "no dial".to_owned())?;
                let ask = format!("GET {path} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n");
                stream.write_all(ask.as_bytes()).await.map_err(|e| e.to_string())?;
                stream.flush().await.map_err(|e| e.to_string())?;
                let mut buf = vec![0; 65536];
                let (mut bytes, mut at_switch, mut switched, mut gap, mut last) = (0, 0, 0, Duration::ZERO, Instant::now());
                let first = stream.read(&mut buf).await.map_err(|e| e.to_string())?;
                let first_ms = start.elapsed().as_millis();
                bytes += first;
                while start.elapsed() < Duration::from_secs(14) {
                    if switched < entries.len() - 1 && start.elapsed() > Duration::from_secs(4 + 4 * switched as u64) {
                        switched += 1;
                        at_switch = bytes;
                        let mut outbound = outbound.clone();
                        outbound["ways"] = ways(switched);
                        assert!(engine.lead("k", &outbound)?);
                        last = Instant::now();
                    }
                    match timeout(Duration::from_secs(6), stream.read(&mut buf)).await {
                        Ok(Ok(0)) => return Ok(format!("ended early, {bytes} bytes, switches {switched}")),
                        Ok(Ok(more)) => {
                            if switched > 0 {
                                gap = gap.max(last.elapsed());
                            }
                            last = Instant::now();
                            bytes += more;
                        }
                        Ok(Err(error)) => return Err(format!("broken after {bytes}: {}", error.kind())),
                        Err(_) => return Err(format!("STOPPED after switch {switched}: {} bytes before it, {} after", at_switch, bytes - at_switch)),
                    }
                }
                Ok::<_, String>(format!("SURVIVED switches {switched}, first byte {first_ms} ms, {} KB before the last, {} KB after, longest pause {} ms", at_switch / 1024, (bytes - at_switch) / 1024, gap.as_millis()))
            };
            format!("{n}: {}", timeout(Duration::from_secs(25), run).await.unwrap_or(Err("timeout".into())).unwrap_or_else(|e| e))
        });
    }
    while let Some(line) = jobs.join_next().await {
        println!("{}", line.unwrap());
    }
}

/// `WAYS=-`: which servers of the subscriptions open directly, and whether they pass datagrams. Prints numbers only.
#[tokio::test(flavor = "multi_thread")]
async fn ways() {
    if std::env::var("WAYS").is_err() {
        return;
    }
    let all: Vec<serde_json::Value> = serde_json::from_str(&std::io::read_to_string(std::io::stdin()).unwrap()).unwrap();
    let engine = Arc::new(Engine::new(Arc::new(Resolver::default())).unwrap());
    async fn check(engine: &Arc<Engine>, key: &str, outbound: &serde_json::Value) -> (i64, i64) {
        if engine.upsert(key, outbound).is_err() {
            return (-2, -2);
        }
        let start = Instant::now();
        let tcp = async {
            let target = crate::engine::target("www.google.com", 80, xray_routing::Network::Tcp);
            let mut stream = engine.dial_tcp(key, &target, true).await.ok()?;
            stream.write_all(b"GET /generate_204 HTTP/1.1\r\nHost: www.google.com\r\nConnection: close\r\n\r\n").await.ok()?;
            stream.flush().await.ok()?;
            let mut buf = [0; 64];
            stream.read(&mut buf).await.ok().filter(|n| *n > 0)?;
            Some(start.elapsed().as_millis() as i64)
        };
        let tcp = timeout(Duration::from_secs(6), tcp).await.ok().flatten().unwrap_or(-1);
        let start = Instant::now();
        let udp = async {
            let link = engine.open_udp(key, &crate::engine::target("8.8.8.8", 53, xray_routing::Network::Udp)).await.ok()?;
            link.send(&sniff::dns_query("example.com", 1)?).await;
            link.recv().await?;
            Some(start.elapsed().as_millis() as i64)
        };
        let udp = if tcp < 0 { -1 } else { timeout(Duration::from_secs(4), udp).await.ok().flatten().unwrap_or(-1) };
        engine.remove(key);
        (tcp, udp)
    }
    let mut hosts: Vec<String> = Vec::new();
    let mut points: Vec<(usize, usize, serde_json::Value, bool)> = Vec::new();
    let mut taken: HashMap<(usize, u64, String), usize> = HashMap::new();
    for (n, server) in all.iter().enumerate() {
        let outbound: serde_json::Value = serde_json::from_str(server["outboundJson"].as_str().unwrap()).unwrap();
        if !matches!(outbound["protocol"].as_str(), Some("vless" | "trojan" | "vmess")) {
            continue;
        }
        let at = if outbound["settings"]["address"].is_string() { &outbound["settings"] } else { &outbound["settings"]["vnext"][0] };
        let host = at["address"].as_str().unwrap_or_default().to_owned();
        let number = hosts.iter().position(|h| *h == host).unwrap_or_else(|| {
            hosts.push(host);
            hosts.len() - 1
        });
        let stream = &outbound["streamSettings"];
        let kind = format!("{} {} {}", at["port"], stream["network"].as_str().unwrap_or(""), stream["security"].as_str().unwrap_or(""));
        let times = taken.entry((number, at["port"].as_u64().unwrap_or(0), kind.clone())).or_default();
        *times += 1;
        if *times > 2 {
            continue;
        }
        let label = server["label"].as_str().unwrap_or_default();
        let russian = label.contains("\u{1F1F7}\u{1F1FA}") || label.contains("\u{1F1E7}\u{1F1FE}");
        points.push((n, number, outbound, russian));
    }
    println!("points {}", points.len());
    let turns = Arc::new(tokio::sync::Semaphore::new(24));
    let mut jobs = tokio::task::JoinSet::new();
    for (n, host, outbound, russian) in points.clone() {
        let (engine, turns) = (engine.clone(), turns.clone());
        jobs.spawn(async move {
            let _turn = turns.acquire().await;
            let (tcp, udp) = check(&engine, &format!("k{n}"), &outbound).await;
            (n, host, tcp, udp, russian, outbound)
        });
    }
    let mut open = Vec::new();
    while let Some(done) = jobs.join_next().await {
        let (n, host, tcp, udp, russian, outbound) = done.unwrap();
        if tcp > 0 {
            println!("open server {n} host {host} russian {russian} tcp {tcp} ms udp {udp} ms");
            open.push((host, udp, outbound));
        }
    }
    let mut seen = std::collections::HashSet::new();
    for (host, udp, entry) in open {
        if udp > 0 || !seen.insert(host) {
            continue;
        }
        let mut jobs = tokio::task::JoinSet::new();
        let mut from = std::collections::HashSet::new();
        for (n, other, outbound, russian) in points.clone() {
            if russian || other == host || !from.insert(other) || from.len() > 24 {
                continue;
            }
            let (engine, mut outbound, entry) = (engine.clone(), outbound, entry.clone());
            jobs.spawn(async move {
                outbound["via"] = entry;
                check(&engine, &format!("v{n}"), &outbound).await
            });
        }
        let results = jobs.join_all().await;
        let good: Vec<_> = results.iter().filter(|(tcp, udp)| *tcp > 0 && *udp > 0).collect();
        println!("behind host {host}: tried {}, tcp {}, tcp and udp {}, best {:?}", results.len(), results.iter().filter(|r| r.0 > 0).count(), good.len(), good.iter().min());
    }
}

/// `QUIC=-`: through which exits of the subscriptions QUIC works. Prints numbers only.
#[tokio::test(flavor = "multi_thread")]
async fn quic_exits() {
    if std::env::var("QUIC").is_err() {
        return;
    }
    let all: Vec<serde_json::Value> = serde_json::from_str(&std::io::read_to_string(std::io::stdin()).unwrap()).unwrap();
    let (exits, entries) = exits_and_entries(&all).await;
    let engine = Arc::new(Engine::new(Arc::new(Resolver::default())).unwrap());
    let ways: serde_json::Value =
        entries.iter().enumerate().map(|(n, entry)| serde_json::json!({"key": format!("e{n}"), "outbound": entry})).collect();
    let turns = Arc::new(tokio::sync::Semaphore::new(8));
    let mut jobs = tokio::task::JoinSet::new();
    for (n, mut outbound) in exits.into_iter().enumerate() {
        outbound["ways"] = ways.clone();
        let (engine, turns) = (engine.clone(), turns.clone());
        jobs.spawn(async move {
            let _turn = turns.acquire().await;
            let key = format!("x{n}");
            if engine.upsert(&key, &outbound).is_err() {
                return format!("{n}: not loaded");
            }
            let mut line = format!("{n}:");
            let start = Instant::now();
            for site in ["www.google.com", "www.instagram.com"] {
                // By name the exit looks the address up itself, by address it is the one an application would use.
                let address = async {
                    let link = engine.open_udp(&key, &crate::engine::target("8.8.8.8", 53, xray_routing::Network::Udp)).await.ok()?;
                    link.send(&sniff::dns_query(site, 1)?).await;
                    let reply = link.recv().await?;
                    sniff::dns_addresses(&reply).into_iter().next()
                };
                let address = timeout(Duration::from_secs(6), address).await.ok().flatten();
                let by_address = address.map(|ip| Target::new(xray_routing::TargetAddr::Ip(ip), 443, xray_routing::Network::Udp));
                for target in [Some(crate::engine::target(site, 443, xray_routing::Network::Udp)), by_address] {
                    let sizes = async {
                        let link = engine.open_udp(&key, &target?).await.ok()?;
                        link.send(&crate::quic::greeting(site)?).await;
                        let mut sizes = Vec::new();
                        while let Ok(Some(answer)) = timeout(Duration::from_millis(1200), link.recv()).await {
                            sizes.push(answer.len());
                        }
                        Some(sizes.len())
                    };
                    line += &format!(" {:?}", timeout(Duration::from_secs(8), sizes).await.ok().flatten().unwrap_or_default());
                }
                line += " |";
            }
            engine.remove(&key);
            format!("{line} {} ms", start.elapsed().as_millis())
        });
    }
    while let Some(line) = jobs.join_next().await {
        println!("{}", line.unwrap());
    }
}

/// `SPEEDS=-`: how fast the exits of the subscriptions are behind every kind of way. Prints numbers only.
#[tokio::test(flavor = "multi_thread")]
async fn speeds() {
    if std::env::var("SPEEDS").is_err() {
        return;
    }
    let all: Vec<serde_json::Value> = serde_json::from_str(&std::io::read_to_string(std::io::stdin()).unwrap()).unwrap();
    let (exits, entries) = exits_and_entries(&all).await;
    let engine = Arc::new(Engine::new(Arc::new(Resolver::default())).unwrap());
    async fn speed(engine: &Engine, key: &str, outbound: &serde_json::Value) -> String {
        if engine.upsert(key, outbound).is_err() {
            return "-".into();
        }
        let start = Instant::now();
        let mut bytes = 0;
        let run = async {
            let target = crate::engine::target("speed.cloudflare.com", 80, xray_routing::Network::Tcp);
            let mut stream = engine.dial_tcp(key, &target, false).await.ok()?;
            stream.write_all(b"GET /__down?bytes=90000000 HTTP/1.1\r\nHost: speed.cloudflare.com\r\n\r\n").await.ok()?;
            stream.flush().await.ok()?;
            let mut buf = vec![0; 65536];
            while let Ok(n @ 1..) = stream.read(&mut buf).await {
                bytes += n;
            }
            Some(())
        };
        let _ = timeout(Duration::from_millis(3500), run).await;
        engine.remove(key);
        format!("{:.2}", bytes as f64 / 1e6 / start.elapsed().as_secs_f64())
    }
    let looks = exits.iter().enumerate().map(|(n, exit)| {
        let engine = &engine;
        async move { (speed(engine, &format!("d{n}"), exit).await != "0.00").then(|| exit.clone()) }
    });
    let direct: Vec<_> = futures_util::future::join_all(looks).await.into_iter().flatten().take(2).collect();
    for (n, way) in entries.iter().chain(&direct).enumerate() {
        println!("way {n} {} alone: {} MB/s", way["protocol"], speed(&engine, &format!("a{n}"), way).await);
    }
    for (n, exit) in exits.iter().take(7).enumerate() {
        let mut line = format!("exit {n}:");
        for way in entries.iter().take(1).chain(&direct) {
            let mut outbound = exit.clone();
            outbound["ways"] = serde_json::json!([{"key": "w", "outbound": way}]);
            line += &format!(" {}", speed(&engine, &format!("s{n}"), &outbound).await);
        }
        println!("{line}");
    }
}
