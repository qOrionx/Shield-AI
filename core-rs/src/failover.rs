//! Choosing a server that answers, and noticing one that has gone silent.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock, Weak};
use std::time::{Duration, Instant};

use futures_util::future::BoxFuture;
use futures_util::stream::{FuturesUnordered, StreamExt};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::{sleep, timeout, Instant as Tick};
use xray_routing::Target;
use xray_transport::BoxedTransportStream;

use crate::net::{self, describe};
use crate::stack::{Event, Stack};

const RACE_TIMEOUT: Duration = Duration::from_secs(12);
const FAIL_WINDOW: Duration = Duration::from_secs(20);
const DEMOTE_FOR: Duration = Duration::from_secs(30);
const DEMOTE_AFTER: u32 = 2;
const MAX_RACERS: usize = 3;
const HEDGE_UNKNOWN: Duration = Duration::from_secs(2);
const SILENCE_AFTER: Duration = Duration::from_secs(3);
const SILENCE_PAUSE: Duration = Duration::from_secs(20);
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
    last_ok: Option<Instant>,
    pulse: Option<Arc<Pulse>>,
}

pub type Paths = HashMap<String, Path>;

/// Milliseconds since the core started, never zero.
fn now_ms() -> u64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as u64 + 1
}

/// Notices a server that went silent under connections that are already open: something was sent, and for
/// `after` nothing has come back through this server in any connection. One timer serves all of them.
pub struct Pulse {
    /// When the oldest unanswered data was sent; 0 when all is answered.
    waiting: AtomicU64,
    armed: AtomicBool,
    after: Duration,
    pause: Duration,
    silent: Box<dyn Fn() + Send + Sync>,
}

impl Pulse {
    fn new(after: Duration, pause: Duration, silent: impl Fn() + Send + Sync + 'static) -> Arc<Self> {
        Arc::new(Self {
            waiting: AtomicU64::new(0),
            armed: AtomicBool::new(false),
            after,
            pause,
            silent: Box::new(silent),
        })
    }

    pub fn sent(self: &Arc<Self>) {
        if self.waiting.load(Ordering::Relaxed) == 0 {
            let _ = self.waiting.compare_exchange(0, now_ms(), Ordering::SeqCst, Ordering::SeqCst);
        }
        if !self.armed.load(Ordering::Relaxed) && !self.armed.swap(true, Ordering::SeqCst) {
            tokio::spawn(self.clone().watch());
        }
    }

    pub fn got(&self) {
        if self.waiting.load(Ordering::Relaxed) != 0 {
            self.waiting.store(0, Ordering::SeqCst);
        }
    }

    async fn watch(self: Arc<Self>) {
        let mut wait = self.after;
        loop {
            sleep(wait).await;
            wait = self.after;
            let since = self.waiting.load(Ordering::SeqCst);
            if since == 0 {
                self.armed.store(false, Ordering::SeqCst);
                if self.waiting.load(Ordering::SeqCst) != 0 && !self.armed.swap(true, Ordering::SeqCst) {
                    continue;
                }
                return;
            }
            let silent = Duration::from_millis(now_ms().saturating_sub(since));
            if silent < self.after {
                wait = self.after - silent;
                continue;
            }
            (self.silent)();
            // A connection may wait for news for hours: the next check is asked for only after a pause.
            sleep(self.pause).await;
            self.waiting.store(0, Ordering::SeqCst);
            self.armed.store(false, Ordering::SeqCst);
            return;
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
    stream.write_all(hello).await.map_err(|e| describe(&e))?;
    stream.flush().await.map_err(|e| describe(&e))?;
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
                let (stack, route) = (Arc::downgrade(self), format!("VPN:{key}"));
                Pulse::new(SILENCE_AFTER, SILENCE_PAUSE, move || {
                    // Only a suspicion: the application checks the server and closes its connections if it is dead.
                    if let Some(stack) = Weak::upgrade(&stack) {
                        stack.emit(Event::about_server("tcp", route.clone(), "stall"));
                    }
                })
            })
            .clone()
    }

    /// Records an answer from the server; `took` is zero when only the fact matters.
    pub fn note_ok(&self, key: &str, took: Duration) {
        let mut paths = self.paths.lock().unwrap();
        let path = paths.entry(key.to_owned()).or_default();
        path.fails = 0;
        path.demoted_until = None;
        path.last_ok = Some(Instant::now());
        if !took.is_zero() {
            path.first_byte =
                if path.first_byte.is_zero() { took } else { (path.first_byte * 7 + took) / 8 };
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
                            if hello.is_some() || failed[j] {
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
                    let stream = net::dial_tcp(addr, Duration::from_secs(8)).await.map_err(|e| describe(&e))?;
                    let mut stream: BoxedTransportStream = Box::new(stream);
                    let first = ask(&mut stream, hello).await?;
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
        // Real time drives the marks, paused time only the timers, hence the short intervals.
        let count = Arc::new(AtomicUsize::new(0));
        let seen = count.clone();
        let pulse = Pulse::new(Duration::from_millis(1), Duration::from_millis(50), move || {
            seen.fetch_add(1, Ordering::SeqCst);
        });
        pulse.sent();
        pulse.got();
        sleep(Duration::from_millis(20)).await;
        assert_eq!(count.load(Ordering::SeqCst), 0);
        pulse.sent();
        std::thread::sleep(Duration::from_millis(5));
        pulse.sent();
        sleep(Duration::from_millis(20)).await;
        assert_eq!(count.load(Ordering::SeqCst), 1, "one report for all connections");
        sleep(Duration::from_millis(60)).await;
        assert!(!pulse.armed.load(Ordering::SeqCst), "an idle phone is not woken up");
    }
}
