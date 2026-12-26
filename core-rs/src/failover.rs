//! Choosing a server that answers, and noticing one that has gone silent.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Weak};
use std::time::{Duration, Instant};

use futures_util::future::BoxFuture;
use futures_util::stream::{FuturesUnordered, StreamExt};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::{sleep, sleep_until, timeout, Instant as Tick};
use xray_routing::Target;
use xray_transport::BoxedTransportStream;

use crate::net::{self, describe};
use crate::quic;
use crate::stack::{Config, Event, Stack};

const RACE_TIMEOUT: Duration = Duration::from_secs(12);
const FAIL_WINDOW: Duration = Duration::from_secs(20);
const DEMOTE_FOR: Duration = Duration::from_secs(30);
const DEMOTE_MOVING_FOR: Duration = Duration::from_secs(8);
const DEMOTE_AFTER: u32 = 2;
const MAX_RACERS: usize = 3;
const HEDGE_UNKNOWN: Duration = Duration::from_secs(2);
/// Before the speed of a server is known.
const SILENCE_AFTER: Duration = Duration::from_millis(1500);
const SILENCE_PAUSE: Duration = Duration::from_secs(8);
/// Something this large that stops halfway is suspicious; small answers end by themselves all the time.
const BULK: u64 = 64 * 1024;
/// If nobody answers for that long, it is the network that is silent, not the server.
const JUDGE_TIMEOUT: Duration = Duration::from_secs(3);
/// A spare that answers proves that the network is fine; the silent server gets at least that much more.
const JUDGE_GRACE: Duration = Duration::from_millis(300);
const MOVING: Duration = Duration::from_millis(2500);
pub const QUIC_ASK_AGAIN: Duration = Duration::from_secs(600);
/// The question about a server may have been lost together with the way to it.
const QUIC_ASK_SERVER_AGAIN: Duration = Duration::from_secs(90);
const JUDGE_SITE: &str = "connectivitycheck.gstatic.com";
const JUDGE_QUESTION: &[u8] =
    b"GET /generate_204 HTTP/1.1\r\nHost: connectivitycheck.gstatic.com\r\nConnection: close\r\n\r\n";
/// A site silent for that long without a server is asked through one too.
const DIRECT_HEDGE: Duration = Duration::from_millis(2500);
/// Then it goes through a server at once.
const DIRECT_DEAD: Duration = Duration::from_secs(600);

// ---- Health of servers as seen by real traffic ----

#[derive(Default)]
pub struct Path {
    /// Smoothed time to the first byte of an answer.
    first_byte: Duration,
    fails: u32,
    last_fail: Option<Instant>,
    demoted_until: Option<Instant>,
    /// Since when spares have been faster than this one.
    losing_since: Option<Tick>,
    last_ok: Option<Instant>,
    quic: Quic,
    quic_failures: u32,
    pulse: Option<Arc<Pulse>>,
}

pub type Paths = HashMap<String, Path>;

#[derive(Default)]
enum Quic {
    #[default]
    Unknown,
    Passes,
    Silent(Instant),
}

/// Notices a server that went silent under connections that are already open: something was sent, or a large answer
/// was coming, and for `after` nothing has come back through this server in any connection. One timer serves all.
pub struct Pulse {
    start: Tick,
    /// When the oldest unanswered data was sent; 0 when all is answered. All times are in milliseconds.
    waiting: AtomicU64,
    /// When something came last, and how much has come since the last silence.
    last: AtomicU64,
    burst: AtomicU64,
    armed: AtomicBool,
    after: AtomicU64,
    pause: Duration,
    silent: Box<dyn Fn() + Send + Sync>,
}

impl Pulse {
    fn new(after: Duration, pause: Duration, silent: impl Fn() + Send + Sync + 'static) -> Arc<Self> {
        Arc::new(Self {
            start: Tick::now(),
            waiting: AtomicU64::new(0),
            last: AtomicU64::new(0),
            burst: AtomicU64::new(0),
            armed: AtomicBool::new(false),
            after: AtomicU64::new(after.as_millis() as u64),
            pause,
            silent: Box::new(silent),
        })
    }

    /// Never zero.
    fn now(&self) -> u64 {
        self.start.elapsed().as_millis() as u64 + 1
    }

    pub fn sent(self: &Arc<Self>) {
        if self.waiting.load(Ordering::Relaxed) == 0 {
            let _ = self.waiting.compare_exchange(0, self.now(), Ordering::SeqCst, Ordering::SeqCst);
        }
        self.arm();
    }

    pub fn got(self: &Arc<Self>, bytes: u64) {
        self.last.store(self.now(), Ordering::Relaxed);
        if self.waiting.load(Ordering::Relaxed) != 0 {
            self.waiting.store(0, Ordering::SeqCst);
        }
        if self.burst.fetch_add(bytes, Ordering::Relaxed) + bytes >= BULK {
            self.arm();
        }
    }

    /// Since the last answer.
    pub fn idle(&self) -> Duration {
        Duration::from_millis(self.now().saturating_sub(self.last.load(Ordering::Relaxed)))
    }

    fn arm(self: &Arc<Self>) {
        if !self.armed.load(Ordering::Relaxed) && !self.armed.swap(true, Ordering::SeqCst) {
            tokio::spawn(self.clone().watch());
        }
    }

    /// Since when an answer is expected.
    fn since(&self) -> Option<u64> {
        match self.waiting.load(Ordering::SeqCst) {
            0 => (self.burst.load(Ordering::SeqCst) >= BULK).then(|| self.last.load(Ordering::SeqCst)),
            sent => Some(sent),
        }
    }

    async fn watch(self: Arc<Self>) {
        loop {
            let after = self.after.load(Ordering::Relaxed);
            let Some(since) = self.since() else {
                self.armed.store(false, Ordering::SeqCst);
                if self.since().is_some() && !self.armed.swap(true, Ordering::SeqCst) {
                    continue;
                }
                return;
            };
            let silent = self.now().saturating_sub(since);
            if silent < after {
                sleep(Duration::from_millis(after - silent)).await;
                continue;
            }
            let asked = self.waiting.load(Ordering::SeqCst);
            self.burst.store(0, Ordering::SeqCst);
            (self.silent)();
            sleep(self.pause).await;
            // A connection may wait for news for hours: it is not asked about again.
            let _ = self.waiting.compare_exchange(asked, 0, Ordering::SeqCst, Ordering::SeqCst);
        }
    }
}

/// A connection that has been answered, or one that is ready for the first bytes.
pub struct Opened {
    /// The server; empty without one.
    pub key: String,
    pub stream: BoxedTransportStream,
    /// The beginning of the answer, already read.
    pub first: Vec<u8>,
}

/// Sends the hello and waits for the beginning of the answer: the only real proof that the way works.
async fn ask(stream: &mut BoxedTransportStream, hello: &[u8]) -> Result<Vec<u8>, String> {
    say(stream, hello).await?;
    listen(stream).await
}

pub async fn say(stream: &mut BoxedTransportStream, hello: &[u8]) -> Result<(), String> {
    stream.write_all(hello).await.map_err(|e| describe(&e))?;
    stream.flush().await.map_err(|e| describe(&e))
}

/// The beginning of the answer. Nothing is lost when it is not waited for to the end.
pub async fn listen(stream: &mut BoxedTransportStream) -> Result<Vec<u8>, String> {
    let mut first = Vec::with_capacity(16 * 1024);
    match stream.read_buf(&mut first).await {
        Ok(0) => Err("closed without an answer".to_owned()),
        Ok(_) => Ok(first),
        Err(e) => Err(describe(&e)),
    }
}

impl Stack {
    /// The shared pulse of a server.
    pub fn pulse_of(self: &Arc<Self>, key: &str) -> Arc<Pulse> {
        let mut paths = self.paths.lock().unwrap();
        let path = paths.entry(key.to_owned()).or_default();
        path.pulse
            .get_or_insert_with(|| {
                let (stack, key) = (Arc::downgrade(self), key.to_owned());
                Pulse::new(SILENCE_AFTER, SILENCE_PAUSE, move || {
                    if let Some(stack) = Weak::upgrade(&stack) {
                        tokio::spawn(stack.judge(key.clone()));
                    }
                })
            })
            .clone()
    }

    /// Silence is only a suspicion. The server and its spares are asked at the same moment; when a spare answers and
    /// the server does not, its connections are closed and applications connect again through the spare.
    async fn judge(self: Arc<Self>, key: String) {
        let Some(servers) = self.servers.clone() else { return };
        let spares: Vec<String> = self.candidates(&key, false).into_iter().filter(|k| *k != key).collect();
        let target = crate::engine::target(JUDGE_SITE, 80, xray_routing::Network::Tcp);
        let (start, pulse) = (Tick::now(), self.pulse_of(&key));
        let heard = pulse.last.load(Ordering::SeqCst);
        let question = |key: String| {
            let (servers, target) = (&servers, &target);
            async move {
                let mut stream = servers.dial_tcp(&key, target, false).await?;
                ask(&mut stream, JUDGE_QUESTION).await?;
                Ok::<_, String>(key)
            }
        };
        let own = question(key.clone());
        let mut others: FuturesUnordered<_> = spares.into_iter().map(question).collect();
        // A server with several ways changes them by itself first, and that breaks nothing.
        let moving = if servers.stays(&key) { MOVING } else { Duration::ZERO };
        let mut verdict = start + self.hedge_delay(&key) + moving;
        let (late, end) = (sleep_until(verdict), sleep(JUDGE_TIMEOUT + moving));
        tokio::pin!(own, late, end);
        let (mut refused, mut spare) = (false, None);
        while spare.is_none() || !refused && Tick::now() < verdict {
            tokio::select! {
                biased;
                answer = &mut own, if !refused => match answer {
                    Ok(_) => return self.note_ok(&key, start.elapsed()),
                    Err(_) => refused = true,
                },
                Some(answer) = others.next(), if spare.is_none() => if let Ok(other) = answer {
                    self.note_ok(&other, start.elapsed());
                    spare = Some(other);
                    verdict = verdict.max(Tick::now() + JUDGE_GRACE);
                    late.as_mut().reset(verdict);
                },
                () = &mut late, if spare.is_some() => {}
                () = &mut end => break,
            }
        }
        if pulse.last.load(Ordering::SeqCst) != heard || self.stopped() {
            return;
        }
        let route = format!("VPN:{key}");
        let Some(spare) = spare else {
            // Nobody answers: the application looks into it.
            return self.emit(Event::about_server("tcp", route, "stall"));
        };
        {
            let mut paths = self.paths.lock().unwrap();
            let path = paths.entry(key.clone()).or_default();
            path.last_fail = Some(Instant::now());
            // One that is only late with a change of its way comes back soon.
            let rest = if moving.is_zero() { DEMOTE_FOR } else { DEMOTE_MOVING_FOR };
            path.demoted_until = path.last_fail.map(|now| now + rest);
        }
        let change = |cfg: &mut Config| {
            if cfg.server == key {
                cfg.server.clone_from(&spare);
            }
        };
        self.update(change, std::slice::from_ref(&key));
        let mut event = Event::about_server("tcp", route, "dead");
        event.error = spare;
        self.emit(event);
    }

    /// Whether QUIC passes through the server. Many of them drop it without a word, so it is asked about first; until
    /// then applications are told to take TCP.
    pub fn passes_quic(self: &Arc<Self>, key: &str) -> bool {
        let mut paths = self.paths.lock().unwrap();
        let path = paths.entry(key.to_owned()).or_default();
        match path.quic {
            Quic::Passes => return true,
            Quic::Silent(at) if at.elapsed() < QUIC_ASK_SERVER_AGAIN => return false,
            _ => path.quic = Quic::Silent(Instant::now()),
        }
        drop(paths);
        let (stack, key) = (self.clone(), key.to_owned());
        tokio::spawn(async move {
            let Some(servers) = stack.servers.clone() else { return };
            if quic::passes(&*servers, &key).await {
                stack.note_quic(&key, true);
            }
        });
        false
    }

    /// One site without QUIC says nothing about the server, several in a row do.
    pub fn note_quic(&self, key: &str, passes: bool) {
        let mut paths = self.paths.lock().unwrap();
        let path = paths.entry(key.to_owned()).or_default();
        if passes {
            (path.quic, path.quic_failures) = (Quic::Passes, 0);
            return;
        }
        path.quic_failures += 1;
        if path.quic_failures >= 3 {
            (path.quic, path.quic_failures) = (Quic::Silent(Instant::now()), 0);
        }
    }

    /// Records an answer from the server; `took` is zero when only the fact matters.
    pub fn note_ok(&self, key: &str, took: Duration) {
        let mut paths = self.paths.lock().unwrap();
        let path = paths.entry(key.to_owned()).or_default();
        path.fails = 0;
        path.demoted_until = None;
        path.losing_since = None;
        path.last_ok = Some(Instant::now());
        if !took.is_zero() {
            path.first_byte =
                if path.first_byte.is_zero() { took } else { (path.first_byte * 7 + took) / 8 };
            if let Some(pulse) = &path.pulse {
                let after = path.first_byte * 2 + Duration::from_millis(500);
                pulse.after.store(after.as_millis().clamp(1000, 2500) as u64, Ordering::Relaxed);
            }
        }
    }

    /// How long ago real traffic came back through the server; -1 when it never did or something failed since.
    pub fn last_answer_ms(&self, key: &str) -> i64 {
        let paths = self.paths.lock().unwrap();
        match paths.get(key) {
            Some(Path { last_ok: Some(ok), last_fail, .. }) if last_fail.is_none_or(|fail| *ok > fail) => {
                ok.elapsed().as_millis() as i64
            }
            _ => -1,
        }
    }

    /// Records silence of a server. New connections avoid it after two failures in a row, long before applications
    /// give up, and the application is told so that it checks the server and picks another.
    pub fn note_fail(&self, key: &str, what: &'static str) {
        let now = Instant::now();
        {
            let mut paths = self.paths.lock().unwrap();
            let path = paths.entry(key.to_owned()).or_default();
            if path.last_fail.is_none_or(|last| now - last > FAIL_WINDOW) {
                path.fails = 0;
            }
            path.fails += 1;
            path.last_fail = Some(now);
            if path.fails >= DEMOTE_AFTER {
                path.demoted_until = Some(now + DEMOTE_FOR);
            }
        }
        self.emit(Event::about_server(what, format!("VPN:{key}"), "timeout"));
    }

    /// A server with several ways is late for a moment while it changes them. That is not a failure yet.
    fn is_moving(&self, key: &str) -> bool {
        if !self.servers.as_ref().is_some_and(|servers| servers.stays(key)) {
            return false;
        }
        let mut paths = self.paths.lock().unwrap();
        let path = paths.entry(key.to_owned()).or_default();
        path.losing_since.get_or_insert_with(Tick::now).elapsed() < MOVING
    }

    fn hedge_delay(&self, key: &str) -> Duration {
        match self.paths.lock().unwrap().get(key) {
            Some(path) if !path.first_byte.is_zero() => (path.first_byte * 5 / 2 + Duration::from_millis(300))
                .clamp(Duration::from_millis(900), Duration::from_millis(2500)),
            _ => HEDGE_UNKNOWN,
        }
    }

    /// Servers to try: the chosen one, then checked spares. Those that have just failed go last.
    pub fn candidates(&self, key: &str, pinned: bool) -> Vec<String> {
        let cfg = self.config();
        let Some(servers) = self.servers.as_ref().filter(|_| !pinned && cfg.guests.is_empty()) else {
            return vec![key.to_owned()];
        };
        let now = Instant::now();
        let paths = self.paths.lock().unwrap();
        let (mut good, mut bad) = (Vec::new(), Vec::new());
        for k in std::iter::once(key).chain(cfg.standby.iter().map(String::as_str)).chain([cfg.server.as_str()]) {
            if k.is_empty()
                || good.iter().chain(&bad).any(|known: &String| known == k)
                || k != key && !servers.has(k)
            {
                continue;
            }
            let demoted = paths.get(k).and_then(|path| path.demoted_until).is_some_and(|until| now < until);
            if demoted { &mut bad } else { &mut good }.push(k.to_owned());
        }
        good.append(&mut bad);
        good.truncate(MAX_RACERS);
        good
    }

    /// Opens a connection through the first server that proves to work.
    ///
    /// A server reports a connection as open before the site has answered, so with a complete ClientHello the proof
    /// is the first byte of the answer: the hello can safely be sent again over another connection, and a silent
    /// server is replaced before the application notices. Without one the proof is the connection to the server.
    pub async fn open_raced(&self, keys: &[String], target: &Target, hello: Option<&[u8]>) -> Result<Opened, String> {
        let servers = self.servers.as_ref().ok_or("no vpn server selected")?;
        let attempt = |i: usize| {
            let key = &keys[i];
            async move {
                let start = Instant::now();
                let opened = async {
                    let mut stream = servers.dial_tcp(key, target, false).await?;
                    let first = match hello {
                        Some(hello) => ask(&mut stream, hello).await?,
                        None => Vec::new(),
                    };
                    Ok::<_, String>(Opened { key: key.clone(), stream, first })
                };
                let opened = opened.await;
                (i, opened, start.elapsed())
            }
        };
        let mut running = FuturesUnordered::new();
        running.push(attempt(0));
        let mut launched = 1;
        let mut failed = vec![false; keys.len()];
        let hedge = sleep(self.hedge_delay(&keys[0]));
        let total = sleep(RACE_TIMEOUT);
        tokio::pin!(hedge, total);
        loop {
            tokio::select! {
                Some((i, opened, took)) = running.next() => match opened {
                    Ok(opened) => {
                        if hello.is_some() {
                            self.note_ok(&opened.key, took);
                        }
                        for (j, key) in keys[..i].iter().enumerate() {
                            if failed[j] || hello.is_some() && !self.is_moving(key) {
                                self.note_fail(key, "tcp");
                            }
                        }
                        return Ok(opened);
                    }
                    Err(error) => {
                        failed[i] = true;
                        if launched < keys.len() {
                            running.push(attempt(launched));
                            hedge.as_mut().reset(Tick::now() + self.hedge_delay(&keys[launched]));
                            launched += 1;
                        } else if running.is_empty() {
                            return Err(error);
                        }
                    }
                },
                () = &mut hedge, if launched < keys.len() => {
                    running.push(attempt(launched));
                    hedge.as_mut().reset(Tick::now() + self.hedge_delay(&keys[launched]));
                    launched += 1;
                }
                () = &mut total => return Err("timeout: no answer through the tunnel".to_owned()),
            }
        }
    }

    // ---- Without a server ----

    /// Whether the site is not known to be unreachable without a server.
    pub fn direct_ok(&self, host: &str) -> bool {
        let mut dead = self.dead_direct.lock().unwrap();
        match dead.get(host) {
            Some(until) if Instant::now() < *until => false,
            Some(_) => {
                dead.remove(host);
                true
            }
            None => true,
        }
    }

    /// Sends the hello without a server and, when the site is silent or refuses, repeats it through one.
    pub async fn open_direct(
        &self,
        addr: std::net::SocketAddr,
        host: &str,
        target: &Target,
        hello: &[u8],
        past_inspection: Option<crate::dpi::Strategy>,
        keys: &[String],
    ) -> Result<Opened, String> {
        type Attempt<'a> = Option<BoxFuture<'a, Result<Opened, String>>>;
        async fn done(attempt: &mut Attempt<'_>) -> Result<Opened, String> {
            match attempt {
                Some(attempt) => attempt.await,
                None => std::future::pending().await,
            }
        }
        let past_server = || -> BoxFuture<'_, _> {
            Box::pin(async move {
                let opened = timeout(RACE_TIMEOUT, async {
                    let mut stream = net::dial_tcp(addr, Duration::from_secs(8)).await.map_err(|e| describe(&e))?;
                    if let Some(strategy) = past_inspection {
                        crate::dpi::send_first(&mut stream, hello, strategy).await.map_err(|e| describe(&e))?;
                    }
                    let mut stream: BoxedTransportStream = Box::new(stream);
                    let first = ask(&mut stream, if past_inspection.is_some() { &[] } else { hello }).await?;
                    Ok(Opened { key: String::new(), stream, first })
                });
                opened.await.unwrap_or_else(|_| Err("timeout: the site is silent".to_owned()))
            })
        };
        let through_server = || -> BoxFuture<'_, _> { Box::pin(self.open_raced(keys, target, Some(hello))) };

        let (mut direct, mut server): (Attempt, Attempt) =
            if self.direct_ok(host) { (Some(past_server()), None) } else { (None, Some(through_server())) };
        let (mut direct_error, mut server_error) = (None, None);
        let hedge = sleep(DIRECT_HEDGE);
        tokio::pin!(hedge);
        let mut hedged = false;
        while direct.is_some() || server.is_some() {
            tokio::select! {
                result = done(&mut direct) => {
                    direct = None;
                    match result {
                        Ok(opened) => return Ok(opened),
                        Err(error) => direct_error = Some(error),
                    }
                    if server.is_none() && server_error.is_none() {
                        server = Some(through_server());
                    }
                }
                result = done(&mut server) => {
                    server = None;
                    match result {
                        Ok(opened) => {
                            let until = Instant::now() + DIRECT_DEAD;
                            self.dead_direct.lock().unwrap().insert(host.to_owned(), until);
                            return Ok(opened);
                        }
                        Err(error) => server_error = Some(error),
                    }
                    if direct.is_none() && direct_error.is_none() {
                        // Servers are silent as well: the direct way may have come back.
                        self.dead_direct.lock().unwrap().remove(host);
                        direct = Some(past_server());
                    }
                }
                () = &mut hedge, if !hedged => {
                    hedged = true;
                    if server.is_none() && server_error.is_none() {
                        server = Some(through_server());
                    }
                }
            }
        }
        Err(direct_error.or(server_error).unwrap_or_default())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    #[tokio::test(start_paused = true)]
    async fn silence_is_reported_only_when_nothing_answers() {
        let count = Arc::new(AtomicUsize::new(0));
        let seen = count.clone();
        let reports = || count.load(Ordering::SeqCst);
        let pulse = Pulse::new(Duration::from_millis(1000), Duration::from_secs(5), move || {
            seen.fetch_add(1, Ordering::SeqCst);
        });
        pulse.sent();
        pulse.got(10);
        sleep(Duration::from_secs(3)).await;
        assert_eq!(reports(), 0);
        pulse.sent();
        sleep(Duration::from_millis(500)).await;
        pulse.sent();
        sleep(Duration::from_millis(550)).await;
        assert_eq!(reports(), 1, "one report for all connections, counted from the oldest question");
        sleep(Duration::from_secs(6)).await;
        assert!(!pulse.armed.load(Ordering::SeqCst), "an idle phone is not woken up");
        assert_eq!(reports(), 1);

        // A large answer that stops halfway, though nothing was sent.
        for _ in 0..20 {
            pulse.got(16 * 1024);
            sleep(Duration::from_millis(900)).await;
        }
        assert_eq!(reports(), 1);
        sleep(Duration::from_millis(200)).await;
        assert_eq!(reports(), 2);
        sleep(Duration::from_secs(6)).await;
        assert!(!pulse.armed.load(Ordering::SeqCst));
    }
}
