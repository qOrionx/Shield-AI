//! A local UDP port in front of a server over UDP (Hysteria, WireGuard). Datagrams reach the server by one of several
//! ways: directly or through other servers. The session inside does not depend on the address it comes from, so a way
//! that has gone silent is replaced under open connections and applications notice nothing but a short pause.

use std::collections::{HashMap, VecDeque};
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use bytes::Bytes;
use tokio::net::UdpSocket;
use tokio::sync::{mpsc, Notify};
use tokio::task::{AbortHandle, JoinHandle};
use tokio::time::{sleep_until, timeout, Instant as Tick};

use crate::engine::Datagrams;

/// The client opens a new socket for a new session, old ones are not needed any more.
const CLIENTS: usize = 3;
/// Datagrams sent last: repeated on a new way, they get an answer at once.
const REPEATED: usize = 3;
const QUEUE: usize = 512;
/// Confirmations leave right after what they confirm. Anything later is a question that has to be answered.
const CONFIRMATION: u64 = 60;
/// Something this large that stops is suspicious: whoever only receives has nothing to ask.
const BULK: u64 = 64 * 1024;
const OPENING: u64 = 1500;
/// A race without a winner is started again after a rest.
const RACE: u64 = 3000;
const OPEN_TIMEOUT: Duration = Duration::from_secs(6);
/// A way that answers that late after it was left is slow, not dead.
const LEAVING: u64 = 3000;
const WARM_EVERY: u64 = 25_000;
const FAILED_FOR: u64 = 60_000;
/// How often the first way is tried again while another one is in use.
const RETURN_EVERY: u64 = if cfg!(test) { 1500 } else { 60_000 };

#[async_trait]
pub trait Path: Send + Sync {
    async fn open(&self) -> Result<Arc<dyn Datagrams>, String>;
    fn network_changed(&self) {}
}

#[derive(Clone)]
pub struct Way {
    /// The server it goes through, empty - directly.
    pub key: String,
    /// What the path was made from: the same one is not made again.
    pub made_from: String,
    pub path: Arc<dyn Path>,
}

/// What the relay needs from outside.
pub trait Owner: Send + Sync + 'static {
    /// Makes the server say something through the session, so that silence can be told from rest.
    fn nudge(&self);
    /// `old` has not said a word, `new` answers.
    fn replaced(&self, old: &str, new: &str);
}

enum Order {
    Ways(Vec<Way>),
    NetworkChanged,
}

pub struct Relay {
    pub port: u16,
    now: Arc<Mutex<String>>,
    orders: mpsc::UnboundedSender<Order>,
    task: JoinHandle<()>,
}

impl Relay {
    /// Must be called inside the runtime.
    pub fn start(ways: Vec<Way>, owner: Arc<dyn Owner>) -> std::io::Result<Self> {
        let socket = std::net::UdpSocket::bind((Ipv4Addr::LOCALHOST, 0))?;
        socket.set_nonblocking(true)?;
        let port = socket.local_addr()?.port();
        let (orders, inbox) = mpsc::unbounded_channel();
        let relay = Serving::new(Arc::new(UdpSocket::from_std(socket)?), ways, owner);
        Ok(Self { port, now: relay.shown.clone(), orders, task: tokio::spawn(relay.run(inbox)) })
    }

    /// The way in use, empty - directly.
    pub fn way(&self) -> String {
        self.now.lock().unwrap().clone()
    }

    pub fn set_ways(&self, ways: Vec<Way>) {
        let _ = self.orders.send(Order::Ways(ways));
    }

    pub fn network_changed(&self) {
        let _ = self.orders.send(Order::NetworkChanged);
    }
}

impl Drop for Relay {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// Shared with the tasks that receive, so that a datagram costs no message. Times are milliseconds since the start.
struct Meter {
    start: Tick,
    heard: AtomicU64,
    /// Received since the last silence.
    burst: AtomicU64,
    /// When the oldest unanswered question was asked, 0 - none.
    question: AtomicU64,
    /// The usual time to an answer.
    rtt: AtomicU64,
    /// Every answer is to be told about.
    listening: AtomicBool,
    bell: Notify,
}

impl Meter {
    /// Never zero.
    fn now(&self) -> u64 {
        self.start.elapsed().as_millis() as u64 + 1
    }

    fn got(&self, bytes: usize) -> u64 {
        let now = self.now();
        self.heard.store(now, Ordering::Relaxed);
        self.burst.fetch_add(bytes as u64, Ordering::Relaxed);
        if self.question.load(Ordering::Relaxed) != 0 {
            let asked = self.question.swap(0, Ordering::SeqCst);
            if asked != 0 {
                let rtt = self.rtt.load(Ordering::Relaxed);
                self.rtt.store((rtt * 7 + (now - asked).min(2000)) / 8, Ordering::Relaxed);
            }
        }
        if self.listening.load(Ordering::Relaxed) {
            self.bell.notify_one();
        }
        now
    }

    /// How long an answer may take.
    fn patience(&self) -> u64 {
        (self.rtt.load(Ordering::Relaxed) * 5 / 4 + 100).clamp(250, 1500)
    }

    /// How long a stream of data may stop for.
    fn quiet(&self) -> u64 {
        (self.rtt.load(Ordering::Relaxed) + 50).clamp(250, 600)
    }
}

#[derive(Default)]
struct Marks {
    opened: AtomicU64,
    heard: AtomicU64,
    failed: AtomicBool,
}

/// One client on one way.
struct Link {
    way: String,
    since: u64,
    queue: mpsc::Sender<Bytes>,
    marks: Arc<Marks>,
    task: AbortHandle,
}

impl Link {
    fn open(way: &Way, client: SocketAddr, socket: &Arc<UdpSocket>, meter: &Arc<Meter>) -> Self {
        let (queue, mut asked) = mpsc::channel::<Bytes>(QUEUE);
        let marks = Arc::new(Marks::default());
        let (path, socket, meter, seen) = (way.path.clone(), socket.clone(), meter.clone(), marks.clone());
        let since = meter.now();
        let task = tokio::spawn(async move {
            if let Ok(Ok(link)) = timeout(OPEN_TIMEOUT, path.open()).await {
                seen.opened.store(meter.now(), Ordering::SeqCst);
                meter.bell.notify_one();
                let up = async {
                    while let Some(datagram) = asked.recv().await {
                        if !link.send(&datagram).await {
                            return;
                        }
                    }
                };
                let down = async {
                    while let Some(datagram) = link.recv().await {
                        let _ = socket.send_to(&datagram, client).await;
                        seen.heard.store(meter.got(datagram.len()), Ordering::SeqCst);
                    }
                };
                tokio::select! {
                    () = up => {}
                    () = down => {}
                }
            }
            seen.failed.store(true, Ordering::SeqCst);
            meter.bell.notify_one();
        })
        .abort_handle();
        Self { way: way.key.clone(), since, queue, marks, task }
    }

    fn send(&self, datagram: Bytes) {
        let _ = self.queue.try_send(datagram);
    }
    fn failed(&self) -> bool {
        self.marks.failed.load(Ordering::SeqCst)
    }
    fn heard(&self) -> u64 {
        self.marks.heard.load(Ordering::SeqCst)
    }
    fn opened(&self) -> u64 {
        self.marks.opened.load(Ordering::SeqCst)
    }
}

impl Drop for Link {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// All the other ways at once: the first to answer wins.
struct Race {
    links: Vec<Link>,
    since: u64,
    /// The way in use is fine, but the first one is better. Both carry everything for a while, and the server answers
    /// the copy that comes earlier: the first way is taken back only when it is really faster.
    returning: bool,
}

struct Serving {
    socket: Arc<UdpSocket>,
    meter: Arc<Meter>,
    owner: Arc<dyn Owner>,
    ways: Vec<Way>,
    /// The way in use.
    now: String,
    shown: Arc<Mutex<String>>,
    /// The newest is the last, only its silence matters.
    clients: Vec<(SocketAddr, Option<Link>)>,
    recent: VecDeque<Bytes>,
    race: Option<Race>,
    rounds: u32,
    rest_until: u64,
    failed: HashMap<String, u64>,
    returned: u64,
    /// Opened ahead, so that a change does not wait for handshakes.
    warm: Option<Link>,
    warmed: u64,
    leaving: Option<(Link, String, u64)>,
}

impl Serving {
    fn new(socket: Arc<UdpSocket>, ways: Vec<Way>, owner: Arc<dyn Owner>) -> Self {
        let meter = Arc::new(Meter {
            start: Tick::now(),
            heard: AtomicU64::new(0),
            burst: AtomicU64::new(0),
            question: AtomicU64::new(0),
            rtt: AtomicU64::new(300),
            listening: AtomicBool::new(false),
            bell: Notify::new(),
        });
        let now = ways.first().map(|way| way.key.clone()).unwrap_or_default();
        Self {
            socket,
            meter,
            owner,
            ways,
            shown: Arc::new(Mutex::new(now.clone())),
            now,
            clients: Vec::new(),
            recent: VecDeque::new(),
            race: None,
            rounds: 0,
            rest_until: 0,
            failed: HashMap::new(),
            returned: 0,
            warm: None,
            warmed: 0,
            leaving: None,
        }
    }

    async fn run(mut self, mut inbox: mpsc::UnboundedReceiver<Order>) {
        let mut buffer = vec![0u8; 65536];
        let (socket, meter) = (self.socket.clone(), self.meter.clone());
        let mut deadline: Option<u64> = None;
        loop {
            let alarm = deadline.map(|at| meter.start + Duration::from_millis(at));
            tokio::select! {
                received = socket.recv_from(&mut buffer) => {
                    let Ok((size, client)) = received else {
                        tokio::time::sleep(Duration::from_millis(50)).await;
                        continue;
                    };
                    // A stream of confirmations does not move the alarm: it looks at the marks when it rings.
                    if !self.from_client(Bytes::copy_from_slice(&buffer[..size]), client) && deadline.is_some() {
                        continue;
                    }
                }
                order = inbox.recv() => match order {
                    Some(order) => self.obey(order),
                    None => return,
                },
                () = meter.bell.notified() => {}
                () = sleep_until(alarm.unwrap_or(meter.start)), if alarm.is_some() => {}
            }
            deadline = self.look();
            let mut shown = self.shown.lock().unwrap();
            if *shown != self.now {
                shown.clone_from(&self.now);
            }
        }
    }

    fn way(&self, key: &str) -> Option<&Way> {
        self.ways.iter().find(|way| way.key == key)
    }

    /// True when it is a new question.
    fn from_client(&mut self, datagram: Bytes, client: SocketAddr) -> bool {
        let at = match self.clients.iter().position(|(addr, _)| *addr == client) {
            Some(at) => at,
            None => {
                if self.clients.len() >= CLIENTS {
                    self.clients.remove(0);
                }
                self.clients.push((client, None));
                self.recent.clear();
                self.race = None;
                self.warm = None;
                self.meter.question.store(0, Ordering::SeqCst);
                self.meter.heard.store(0, Ordering::SeqCst);
                self.clients.len() - 1
            }
        };
        let main = at + 1 == self.clients.len();
        let mut news = false;
        if main {
            let now = self.meter.now();
            let heard = self.meter.heard.load(Ordering::Relaxed);
            if heard == 0 || now > heard + CONFIRMATION {
                news = self.meter.question.compare_exchange(0, now, Ordering::SeqCst, Ordering::SeqCst).is_ok();
            }
            if let Some(race) = &self.race {
                for link in &race.links {
                    link.send(datagram.clone());
                }
            }
            if self.recent.len() == REPEATED {
                self.recent.pop_front();
            }
            self.recent.push_back(datagram.clone());
        }
        if self.clients[at].1.as_ref().is_none_or(Link::failed) {
            let Some(way) = self.way(&self.now) else { return news };
            self.clients[at].1 = Some(Link::open(way, client, &self.socket, &self.meter));
            news = true;
        }
        if let (_, Some(link)) = &self.clients[at] {
            link.send(datagram);
        }
        news
    }

    fn obey(&mut self, order: Order) {
        match order {
            Order::Ways(ways) => {
                self.ways = ways;
                let known = |key: &str| self.ways.iter().any(|way| way.key == key);
                self.warm = self.warm.take().filter(|link| known(&link.way));
                self.failed.retain(|key, _| self.ways.iter().any(|way| way.key == *key));
                self.rest_until = 0;
                if !known(&self.now) {
                    // The old one still serves until the new one answers.
                    if self.clients.iter().any(|(_, link)| link.is_some()) {
                        self.start_race();
                    } else if let Some(way) = self.ways.first() {
                        self.now = way.key.clone();
                    }
                }
            }
            Order::NetworkChanged => {
                for way in &self.ways {
                    way.path.network_changed();
                }
                (self.race, self.warm, self.leaving) = (None, None, None);
                self.failed.clear();
                (self.rounds, self.rest_until) = (0, 0);
                if let Some(way) = self.ways.first() {
                    self.now = way.key.clone();
                }
                let last = self.clients.len().saturating_sub(1);
                self.clients.drain(..last);
                if let (Some((client, link)), Some(way)) = (self.clients.last_mut(), self.ways.first()) {
                    // Nobody knows what the new network lets through: all the ways at once, the first to answer stays.
                    let fresh = Link::open(way, *client, &self.socket, &self.meter);
                    for datagram in &self.recent {
                        fresh.send(datagram.clone());
                    }
                    *link = Some(fresh);
                    self.meter.question.store(self.meter.now(), Ordering::SeqCst);
                    self.start_race();
                    self.owner.nudge();
                }
            }
        }
    }

    /// Decides what to do now and when to look again.
    fn look(&mut self) -> Option<u64> {
        let now = self.meter.now();
        let mut again = self.look_back(now);
        let mut at = |time: u64| again = Some(again.map_or(time, |other: u64| other.min(time)));

        if let Some(mut race) = self.race.take() {
            let current = self.clients.last().and_then(|(_, link)| link.as_ref()).map_or(0, Link::heard);
            if let Some(first) = race.links.iter().position(|link| link.heard() >= race.since) {
                let winner = race.links.swap_remove(first);
                self.win(winner, race.since, now);
                if race.returning {
                    self.leaving = None;
                }
                at(now + LEAVING);
            } else if !race.returning && current >= race.since && self.way(&self.now).is_some() {
                self.calm();
            } else {
                race.links.retain(|link| !link.failed());
                if race.returning && (race.links.is_empty() || now >= race.since + RACE) {
                    self.calm();
                    at(now + 1);
                } else if race.links.is_empty() || now >= race.since + RACE {
                    // Nothing answers: it is the network that is silent.
                    self.rounds += 1;
                    self.rest_until = now + (250 << self.rounds.min(5));
                    at(self.rest_until);
                } else {
                    at(race.since + RACE);
                    self.race = Some(race);
                }
            }
            return again;
        }

        let question = self.meter.question.load(Ordering::SeqCst);
        if question != 0 {
            let Some((_, link)) = self.clients.last() else { return again };
            let (opened, failed) = link.as_ref().map_or((0, true), |link| (link.opened(), link.failed()));
            let since = link.as_ref().map_or(question, |link| link.since.max(question));
            let until = if opened == 0 { since + OPENING } else { opened.max(question) + self.meter.patience() };
            if (failed || now >= until) && now >= self.rest_until {
                self.start_race();
                at(now + 50);
            } else {
                at(until.max(self.rest_until).max(now + 1));
            }
        } else if self.meter.burst.load(Ordering::SeqCst) >= BULK {
            self.keep_warm(now);
            let until = self.meter.heard.load(Ordering::SeqCst) + self.meter.quiet();
            if now >= until {
                self.meter.burst.store(0, Ordering::SeqCst);
                self.owner.nudge();
            } else if self.start_return(now) {
                at(now + RACE);
            } else {
                at(until);
            }
        } else {
            self.rounds = 0;
        }
        again
    }

    /// Whether the way that was left is dead or only slow.
    fn look_back(&mut self, now: u64) -> Option<u64> {
        let (link, new, since) = self.leaving.as_ref()?;
        if link.heard() >= *since {
            self.failed.remove(&link.way);
            self.leaving = None;
            return None;
        }
        if now < since + LEAVING {
            return Some(since + LEAVING);
        }
        if link.way != *new {
            self.owner.replaced(&link.way, new);
        }
        self.leaving = None;
        None
    }

    fn calm(&mut self) {
        self.meter.listening.store(false, Ordering::SeqCst);
        self.rounds = 0;
    }

    fn win(&mut self, winner: Link, since: u64, now: u64) {
        self.calm();
        let old = std::mem::replace(&mut self.now, winner.way.clone());
        self.failed.remove(&self.now);
        let Some((_, link)) = self.clients.last_mut() else { return };
        if let Some(left) = link.replace(winner) {
            self.failed.insert(old, now);
            self.leaving = Some((left, self.now.clone(), since));
        }
        let last = self.clients.len() - 1;
        self.clients.drain(..last);
    }

    /// The way in use takes part as well, from the beginning: only its connection may be stuck.
    fn start_race(&mut self) {
        let Some((client, _)) = self.clients.last() else { return };
        let now = self.meter.now();
        let mut warm = self.warm.take().filter(|link| !link.failed());
        let mut links = Vec::new();
        for way in &self.ways {
            let link = match warm.take_if(|link| link.way == way.key) {
                Some(link) => link,
                None => Link::open(way, *client, &self.socket, &self.meter),
            };
            for datagram in &self.recent {
                link.send(datagram.clone());
            }
            links.push(link);
        }
        self.meter.listening.store(true, Ordering::SeqCst);
        self.race = Some(Race { links, since: now, returning: false });
    }

    /// Back to the first way, which is the best one, without waiting for the present one to fail.
    fn start_return(&mut self, now: u64) -> bool {
        let (Some((client, _)), Some(way)) = (self.clients.last(), self.ways.first()) else { return false };
        let last = self.failed.get(&way.key).copied().unwrap_or(0).max(self.returned);
        if way.key == self.now || last != 0 && now < last + RETURN_EVERY {
            return false;
        }
        let link = match self.warm.take_if(|link| link.way == way.key && !link.failed()) {
            Some(link) => link,
            None => Link::open(way, *client, &self.socket, &self.meter),
        };
        self.returned = now;
        self.meter.listening.store(true, Ordering::SeqCst);
        self.race = Some(Race { links: vec![link], since: now, returning: true });
        true
    }

    fn keep_warm(&mut self, now: u64) {
        // Servers close what is silent, so an old one is not relied on.
        if self.warmed != 0 && now < self.warmed + WARM_EVERY {
            return;
        }
        let Some((client, _)) = self.clients.last() else { return };
        let fresh = |key: &str| self.failed.get(key).is_none_or(|at| now > at + FAILED_FOR);
        let next = self.ways.iter().find(|way| way.key != self.now && fresh(&way.key));
        self.warmed = now;
        self.warm = next.map(|way| Link::open(way, *client, &self.socket, &self.meter));
        // The server throws a repeated datagram away, but the way to it is open.
        if let (Some(link), Some(datagram)) = (&self.warm, self.recent.front()) {
            link.send(datagram.clone());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;
    use tokio::sync::Mutex as AsyncMutex;

    #[derive(Default)]
    struct FakePath {
        silent: AtomicBool,
        broken: AtomicBool,
        opened: AtomicUsize,
        passed: Arc<AtomicUsize>,
    }

    struct Echo {
        path: Arc<FakePath>,
        tx: mpsc::UnboundedSender<Vec<u8>>,
        rx: AsyncMutex<mpsc::UnboundedReceiver<Vec<u8>>>,
    }

    #[async_trait]
    impl Path for Arc<FakePath> {
        async fn open(&self) -> Result<Arc<dyn Datagrams>, String> {
            self.opened.fetch_add(1, Ordering::SeqCst);
            if self.broken.load(Ordering::SeqCst) {
                return Err("refused".into());
            }
            tokio::time::sleep(Duration::from_millis(30)).await;
            let (tx, rx) = mpsc::unbounded_channel();
            Ok(Arc::new(Echo { path: self.clone(), tx, rx: AsyncMutex::new(rx) }))
        }
    }

    #[async_trait]
    impl Datagrams for Echo {
        /// The first byte tells how many datagrams come back.
        async fn send(&self, payload: &[u8]) -> bool {
            if !self.path.silent.load(Ordering::SeqCst) {
                self.path.passed.fetch_add(1, Ordering::SeqCst);
                for _ in 0..payload[0] {
                    let _ = self.tx.send(payload.to_vec());
                }
            }
            true
        }
        async fn recv(&self) -> Option<Vec<u8>> {
            let datagram = self.rx.lock().await.recv().await;
            datagram.filter(|_| !self.path.silent.load(Ordering::SeqCst))
        }
    }

    #[derive(Default)]
    struct Notes {
        nudges: AtomicUsize,
        replaced: Mutex<Vec<(String, String)>>,
    }

    impl Owner for Notes {
        fn nudge(&self) {
            self.nudges.fetch_add(1, Ordering::SeqCst);
        }
        fn replaced(&self, old: &str, new: &str) {
            self.replaced.lock().unwrap().push((old.into(), new.into()));
        }
    }

    fn way(key: &str, path: &Arc<FakePath>) -> Way {
        Way { key: key.into(), made_from: key.into(), path: Arc::new(path.clone()) }
    }

    struct Bench {
        paths: [Arc<FakePath>; 3],
        notes: Arc<Notes>,
        relay: Relay,
        client: UdpSocket,
    }

    async fn bench() -> Bench {
        let paths: [Arc<FakePath>; 3] = Default::default();
        let notes = Arc::new(Notes::default());
        let ways = ["a", "b", "c"].iter().zip(&paths).map(|(key, path)| way(key, path)).collect();
        let relay = Relay::start(ways, notes.clone()).unwrap();
        let client = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        client.connect(("127.0.0.1", relay.port)).await.unwrap();
        Bench { paths, notes, relay, client }
    }

    impl Bench {
        async fn ask(&self, copies: u8, size: usize) -> bool {
            self.client.send(&vec![copies; size]).await.unwrap();
            self.answer(Duration::from_millis(200)).await
        }
        async fn answer(&self, within: Duration) -> bool {
            let mut buffer = [0; 2000];
            timeout(within, self.client.recv(&mut buffer)).await.is_ok()
        }
        /// Asks again and again, like a session with something to send, and tells how long nothing came back.
        async fn pause(&self) -> Duration {
            let start = Tick::now();
            while !self.ask(1, 50).await {
                assert!(start.elapsed() < Duration::from_secs(8), "no way was found");
            }
            start.elapsed()
        }
        fn opened(&self) -> [usize; 3] {
            [0, 1, 2].map(|i| self.paths[i].opened.load(Ordering::SeqCst))
        }
    }

    #[tokio::test]
    async fn a_silent_way_is_replaced_under_the_session() {
        let bench = bench().await;
        for _ in 0..30 {
            assert!(bench.ask(1, 100).await);
        }
        assert_eq!(bench.opened(), [1, 0, 0], "nothing else is opened while all is well");
        bench.paths[0].silent.store(true, Ordering::SeqCst);
        bench.paths[1].broken.store(true, Ordering::SeqCst);
        let pause = bench.pause().await;
        assert!(pause < Duration::from_millis(900), "{pause:?}");
        tokio::time::sleep(Duration::from_millis(3300)).await;
        assert_eq!(*bench.notes.replaced.lock().unwrap(), [("a".to_owned(), "c".to_owned())]);
        // Back again when the new one dies as well.
        bench.paths[0].silent.store(false, Ordering::SeqCst);
        bench.paths[2].silent.store(true, Ordering::SeqCst);
        assert!(bench.pause().await < Duration::from_millis(2500));
    }

    #[tokio::test]
    async fn a_download_that_stops_is_checked_and_a_quiet_session_is_left_alone() {
        let bench = bench().await;
        for _ in 0..4 {
            assert!(bench.ask(50, 1200).await);
            tokio::time::sleep(Duration::from_millis(10)).await;
            bench.client.send(&[0; 40]).await.unwrap();
        }
        while bench.answer(Duration::from_millis(50)).await {}
        tokio::time::sleep(Duration::from_millis(900)).await;
        // One question at the end of the download, one way opened ahead of time and nothing more.
        assert_eq!(bench.notes.nudges.load(Ordering::SeqCst), 1);
        assert_eq!(bench.opened(), [1, 1, 0]);
        // Confirmations of what has just come need no answer.
        assert!(bench.ask(1, 60).await);
        bench.client.send(&[0; 40]).await.unwrap();
        tokio::time::sleep(Duration::from_millis(1500)).await;
        assert_eq!(bench.opened(), [1, 1, 0]);
        // The way opened ahead takes over.
        bench.paths[0].silent.store(true, Ordering::SeqCst);
        assert!(bench.pause().await < Duration::from_millis(700));
        assert_eq!(bench.opened()[1], 1);
    }

    #[tokio::test]
    async fn the_best_way_is_taken_back_once_it_works_again() {
        let bench = bench().await;
        let best = bench.relay.way();
        assert!(bench.ask(1, 1200).await);
        bench.paths[0].silent.store(true, Ordering::SeqCst);
        bench.pause().await;
        assert_ne!(bench.relay.way(), best);
        tokio::time::sleep(Duration::from_millis(1700)).await;

        // Still silent: it is tried, and nobody notices.
        let mut lost = 0;
        for _ in 0..30 {
            lost += usize::from(!bench.ask(50, 1200).await);
            while bench.answer(Duration::from_millis(5)).await {}
        }
        assert_ne!(bench.relay.way(), best);
        bench.paths[0].silent.store(false, Ordering::SeqCst);
        for _ in 0..200 {
            lost += usize::from(!bench.ask(50, 1200).await);
            while bench.answer(Duration::from_millis(5)).await {}
            if bench.relay.way() == best {
                break;
            }
        }
        assert_eq!((bench.relay.way(), lost), (best, 0));
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert!(bench.notes.replaced.lock().unwrap().is_empty(), "a way that was left on purpose is not to blame");
    }

    #[tokio::test]
    async fn a_silent_network_and_a_change_of_ways() {
        let bench = bench().await;
        assert!(bench.ask(1, 100).await);
        for path in &bench.paths {
            path.silent.store(true, Ordering::SeqCst);
        }
        for _ in 0..20 {
            assert!(!bench.ask(1, 100).await);
        }
        assert!(bench.opened().iter().sum::<usize>() <= 7, "{:?}", bench.opened());
        for path in &bench.paths {
            path.silent.store(false, Ordering::SeqCst);
        }
        bench.pause().await;
        assert!(bench.notes.replaced.lock().unwrap().is_empty(), "nobody is to blame");

        // The way in use is taken away: the session moves without losing anything.
        let other = Arc::<FakePath>::default();
        bench.relay.set_ways(vec![way("d", &other)]);
        for _ in 0..20 {
            assert!(bench.ask(1, 100).await);
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(other.passed.load(Ordering::SeqCst) >= 8);
        while bench.answer(Duration::from_millis(50)).await {}
        bench.relay.network_changed();
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(bench.pause().await < Duration::from_millis(500));
        assert!(other.opened.load(Ordering::SeqCst) >= 2);
    }
}
