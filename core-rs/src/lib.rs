//! The core of "Shield AI": three C functions, the same ones the Go core had, so the application does not notice
//! which of the two it works with.

mod dns;
mod dpi;
mod engine;
mod failover;
mod hooks;
mod net;
mod probe;
mod quic;
mod relay;
mod share;
mod sniff;
mod stack;
#[cfg(test)]
mod tests;
mod tunnel;
mod ways;

use std::ffi::{c_char, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use base64::prelude::{Engine as _, BASE64_STANDARD as BASE64};
use serde_json::{json, Value};
use tokio::sync::Mutex;
use xray_transport::TlsConnector;

use engine::{Engine, Servers};
use hooks::{Hooks, ProtectCb, ResolveAppCb, SelectRouteCb, TelemetryCb};
use net::{LocalDns, Resolver};
use share::{Guest, Proxy};
use stack::{Config, Stack};
use tunnel::Tunnel;

const VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Default)]
struct State {
    engine: Option<Arc<Engine>>,
    tunnel: Option<Tunnel>,
    proxy: Option<Proxy>,
    guests: Vec<Guest>,
    network: String,
}

impl State {
    async fn unshare(&mut self) {
        self.proxy = None;
        for guest in self.guests.drain(..) {
            guest.close().await;
        }
    }

    fn servers(&self) -> Option<Arc<dyn Servers>> {
        self.engine.clone().map(|engine| engine as Arc<dyn Servers>)
    }
}

struct Runtime {
    state: Mutex<State>,
    store: Arc<dpi::Store>,
    resolver: Arc<Resolver>,
    tls: TlsConnector,
}

fn text(value: &Value, name: &str) -> String {
    value[name].as_str().unwrap_or_default().to_owned()
}

fn list(value: &Value) -> Vec<String> {
    value.as_array().into_iter().flatten().filter_map(|v| v.as_str().map(str::to_owned)).collect()
}

fn flag(value: &Value, name: &str) -> bool {
    value[name].as_bool().unwrap_or(false)
}

fn or(text: String, default: &str) -> String {
    if text.is_empty() { default.to_owned() } else { text }
}

impl Runtime {
    fn new() -> Result<Self, String> {
        xray_core_rs::set_burst_spares(true);
        Ok(Self {
            state: Mutex::new(State { network: "default".to_owned(), ..State::default() }),
            store: Arc::default(),
            resolver: Arc::default(),
            tls: TlsConnector::system().map_err(|e| e.to_string())?,
        })
    }

    fn use_local_dns(&self, cfg: Option<&Config>) {
        self.resolver.set_local(cfg.and_then(|cfg| {
            Some(LocalDns { server: net::dns_server(&cfg.local_dns)?, ipv6: cfg.ipv6, root: cfg.root })
        }));
    }

    async fn engine(&self) -> Result<Arc<Engine>, String> {
        self.state.lock().await.engine.clone().ok_or_else(|| "engine not started".to_owned())
    }

    async fn stack(&self) -> Option<Arc<Stack>> {
        self.state.lock().await.tunnel.as_ref().map(|tunnel| tunnel.stack.clone())
    }

    async fn handle(&self, cmd: &str, p: &Value) -> Result<Value, String> {
        Ok(match cmd {
            "version" => json!({"version": VERSION, "engines": ["xray"]}),
            "start_engine" => {
                let engine = Arc::new(Engine::new(self.resolver.clone())?);
                if let Some(old) = self.state.lock().await.engine.replace(engine) {
                    old.clear();
                }
                json!({"engine": "xray"})
            }
            "stop_engine" => {
                self.stop_tunnel().await;
                if let Some(engine) = self.state.lock().await.engine.take() {
                    engine.clear();
                }
                json!({"stopped": true})
            }
            "upsert_server" => {
                let key = text(p, "key");
                self.engine().await?.upsert(&key, &p["outbound"])?;
                json!({"key": key})
            }
            "lead_server" => {
                let led = self.engine().await?.lead(&text(p, "key"), &p["outbound"])?;
                json!({"led": led})
            }
            "quic_passes" => json!({"passes": quic::passes(&*self.engine().await?, &text(p, "key")).await}),
            "way" => json!({"way": self.engine().await?.way(&text(p, "key"))}),
            "remove_server" => {
                let key = text(p, "key");
                self.engine().await?.remove(&key);
                json!({"removed": key})
            }
            "loaded_servers" => match &self.state.lock().await.engine {
                Some(engine) => json!(engine.loaded()),
                None => json!([]),
            },
            "start_tun" => self.start_tunnel(p).await?,
            "update_tun" => {
                self.update_tunnel(p).await;
                json!({"updated": true})
            }
            "stop_tun" => {
                self.stop_tunnel().await;
                json!({"stopped": true})
            }
            "open_ports" => {
                let hosts = list(&p["hosts"]);
                let ports: Vec<u16> =
                    p["ports"].as_array().into_iter().flatten().filter_map(|v| v.as_u64()?.try_into().ok()).collect();
                if hosts.len() != ports.len() {
                    return Err("invalid addresses".to_owned());
                }
                let limit = Duration::from_millis(p["timeoutMs"].as_u64().unwrap_or(0));
                json!(probe::open_ports(&self.resolver, hosts.into_iter().zip(ports).collect(), limit).await)
            }
            "last_answer" => match self.stack().await {
                Some(stack) => json!(stack.last_answer_ms(&text(p, "key"))),
                None => json!(-1),
            },
            "traffic" => match self.stack().await {
                Some(stack) => {
                    let (tx, rx) = stack.traffic();
                    json!({"tx": tx, "rx": rx})
                }
                None => Value::Null,
            },
            "guest_stats" => {
                let state = self.state.lock().await;
                let stats = |i: usize| state.guests.get(i).map(|guest| {
                    let (tx, rx) = guest.traffic();
                    json!({"tx": tx, "rx": rx})
                });
                json!([stats(0), stats(1)])
            }
            "gateway" => self.open_guests(p).await?,
            "share" | "unshare" => {
                let mut state = self.state.lock().await;
                state.unshare().await;
                if cmd == "share" {
                    let servers = state.servers().filter(|_| state.tunnel.is_some()).ok_or("VPN is offline")?;
                    let (address, password, key) = (text(p, "address"), text(p, "password"), text(p, "key"));
                    state.proxy = Some(Proxy::open(&address, &password, &key, servers).await?);
                }
                Value::Null
            }
            "speed" => {
                // Beside a download of the user the result would be wrong, and the download slower. Checked before, and
                // after too: one may have begun meanwhile.
                let stack = self.stack().await;
                let used = || stack.as_ref().map_or(0, |stack| stack.traffic().0 + stack.traffic().1);
                let before = used();
                if stack.is_some() {
                    tokio::time::sleep(Duration::from_millis(500)).await;
                }
                if used() - before > 150_000 {
                    return Ok(json!({"busy": true}));
                }
                let engine = self.engine().await?;
                let ways = probe::Ways {
                    engine: Some(&engine),
                    store: &self.store,
                    resolver: &self.resolver,
                    tls: &self.tls,
                    network: "",
                };
                let max = p["maxBytes"].as_u64().unwrap_or(2_000_000) as usize;
                let limit = Duration::from_millis(p["millis"].as_u64().unwrap_or(2000));
                let before = used();
                let kbps = ways.speed(&text(p, "key"), &list(&p["urls"]), max, limit).await;
                if used() - before > max as u64 / 8 {
                    return Ok(json!({"busy": true}));
                }
                json!({"kbps": kbps})
            }
            "probe_url" => {
                let (engine, network) = {
                    let state = self.state.lock().await;
                    (state.engine.clone(), state.network.clone())
                };
                let ways = probe::Ways {
                    engine: engine.as_deref(),
                    store: &self.store,
                    resolver: &self.resolver,
                    tls: &self.tls,
                    network: &network,
                };
                ways.probe(p).await
            }
            "autotune_dpi" => {
                let network = or(text(p, "networkId"), &self.state.lock().await.network);
                let port = p["port"].as_u64().and_then(|n| n.try_into().ok()).filter(|n| *n > 0).unwrap_or(443);
                let limit = p["timeoutMs"].as_u64().filter(|n| *n > 0).unwrap_or(3500);
                let limit = Duration::from_millis(limit);
                dpi::autotune(&self.store, &self.resolver, &self.tls, &network, &text(p, "domain"), port, limit).await
            }
            "set_dpi_strategy" => {
                self.store.set(&text(p, "networkId"), &text(p, "domain"), &text(p, "strategy"));
                json!({"saved": true})
            }
            "get_dpi_strategies" => json!(self.store.snapshot()),
            "list_dpi_presets" => json!(dpi::STRATEGIES.map(|strategy| strategy.name)),
            _ => return Err(format!("unknown cmd: {cmd}")),
        })
    }

    async fn start_tunnel(&self, p: &Value) -> Result<Value, String> {
        let fd = p["tunFd"].as_i64().filter(|fd| *fd >= 0).ok_or("invalid tun fd")? as i32;
        let mut state = self.state.lock().await;
        if let Some(old) = state.tunnel.take() {
            old.close().await;
        }
        let network = text(p, "networkId");
        if !network.is_empty() {
            state.network = network;
        }
        let cfg = Config {
            local_dns: or(text(p, "localDns"), "77.88.8.8"),
            remote_dns: or(text(p, "remoteDns"), "1.1.1.1"),
            network: state.network.clone(),
            whitelist: p["mode"] == "WHITELIST",
            ipv6: flag(p, "hasIpv6"),
            split_dns: flag(p, "splitDns"),
            server: text(p, "defaultVpnKey"),
            standby: Vec::new(),
            own_hosts: list(&p["ownHosts"]),
            root: flag(p, "rootMode"),
            quic: p["quic"] != false,
            quiet: text(p, "quiet"),
            awake: p["awake"] != false,
            guests: Vec::new(),
        };
        self.use_local_dns(Some(&cfg));
        let stack = Stack::new(cfg, state.servers(), self.store.clone());
        let mtu = p["mtu"].as_u64().unwrap_or(0);
        state.tunnel = Some(Tunnel::open(stack, Some(fd), mtu, self.resolver.clone()).await?);
        Ok(json!({"started": true}))
    }

    async fn update_tunnel(&self, p: &Value) {
        let network = text(p, "networkId");
        let stack = {
            let mut state = self.state.lock().await;
            if !network.is_empty() {
                state.network.clone_from(&network);
            }
            state.tunnel.as_ref().map(|tunnel| tunnel.stack.clone())
        };
        let Some(stack) = stack else {
            return;
        };
        if !network.is_empty() && network != stack.config().network {
            self.resolver.network_changed();
        }
        // The new DNS server must be known before anything of the new network is looked up.
        let change = |cfg: &mut Config| {
            for (field, value) in [
                (&mut cfg.network, network.clone()),
                (&mut cfg.local_dns, text(p, "localDns")),
                (&mut cfg.remote_dns, text(p, "remoteDns")),
            ] {
                if !value.is_empty() {
                    *field = value;
                }
            }
            match p["mode"].as_str() {
                Some("WHITELIST") => cfg.whitelist = true,
                Some("NORMAL") => cfg.whitelist = false,
                _ => {}
            }
            if let Some(ipv6) = p["hasIpv6"].as_bool() {
                cfg.ipv6 = ipv6;
            }
            cfg.split_dns = flag(p, "splitDns");
            cfg.server = text(p, "defaultVpnKey");
            cfg.standby = list(&p["standby"]);
            cfg.own_hosts = list(&p["ownHosts"]);
            cfg.quic = p["quic"] != false;
            cfg.quiet = text(p, "quiet");
            cfg.awake = p["awake"] != false;
        };
        let mut next = (*stack.config()).clone();
        change(&mut next);
        self.use_local_dns(Some(&next));
        stack.update(change, &list(&p["dropped"]));
        // Asked ahead, so that the first video does not have to be told to take TCP.
        if next.quic && !next.server.is_empty() {
            stack.passes_quic(&next.server);
        }
    }

    async fn stop_tunnel(&self) {
        let mut state = self.state.lock().await;
        state.unshare().await;
        if let Some(tunnel) = state.tunnel.take() {
            tunnel.close().await;
        }
        self.use_local_dns(None);
    }

    async fn open_guests(&self, p: &Value) -> Result<Value, String> {
        let seeds: Vec<[u8; 32]> =
            list(&p["seeds"]).iter().filter_map(|seed| BASE64.decode(seed).ok()?.try_into().ok()).collect();
        let [host0, guest0, host1, guest1] = seeds[..] else {
            return Err("invalid guest settings".to_owned());
        };
        let mut state = self.state.lock().await;
        if state.tunnel.is_none() {
            return Err("VPN is offline".to_owned());
        }
        state.unshare().await;
        let (address, keys) = (text(p, "address"), list(&p["keys"]));
        for (index, host, guest) in [(0, host0, guest0), (1, host1, guest1)] {
            match Guest::open(&address, index, host, guest, &keys, state.servers()).await {
                Ok(guest) => state.guests.push(guest),
                Err(error) => {
                    state.unshare().await;
                    return Err(error);
                }
            }
        }
        Ok(json!(state.guests.iter().map(|guest| &guest.profile).collect::<Vec<_>>()))
    }
}

fn runtime() -> Result<&'static (tokio::runtime::Runtime, Runtime), String> {
    static RUNTIME: OnceLock<Result<(tokio::runtime::Runtime, Runtime), String>> = OnceLock::new();
    RUNTIME
        .get_or_init(|| {
            let tokio = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .max_blocking_threads(24)
                .thread_name("avto-core")
                .enable_all()
                .build()
                .map_err(|e| e.to_string())?;
            Ok((tokio, Runtime::new()?))
        })
        .as_ref()
        .map_err(Clone::clone)
}

fn command(raw: &str) -> Value {
    let answer = serde_json::from_str::<Value>(raw).map_err(|e| format!("invalid command json: {e}")).and_then(|ask| {
        let (tokio, runtime) = runtime()?;
        tokio.block_on(runtime.handle(ask["cmd"].as_str().unwrap_or_default(), &ask["payload"]))
    });
    match answer {
        Ok(data) => json!({"ok": true, "data": data}),
        Err(error) => json!({"ok": false, "error": error}),
    }
}

#[no_mangle]
pub extern "C" fn AvtoShieldRegisterCallbacks(
    protect: Option<ProtectCb>,
    resolve_app: Option<ResolveAppCb>,
    select_route: Option<SelectRouteCb>,
    telemetry: Option<TelemetryCb>,
) {
    hooks::set(Hooks { protect, resolve_app, select_route, telemetry });
}

/// # Safety
/// `raw` is a NUL-terminated string. The answer is to be given back to [`AvtoShieldFreeString`].
#[no_mangle]
pub unsafe extern "C" fn AvtoShieldCommand(raw: *const c_char) -> *mut c_char {
    let raw = if raw.is_null() { Default::default() } else { unsafe { CStr::from_ptr(raw) }.to_string_lossy() };
    let answer = catch_unwind(AssertUnwindSafe(|| command(&raw)))
        .unwrap_or_else(|_| json!({"ok": false, "error": "internal error of the core"}));
    CString::new(answer.to_string()).unwrap_or_default().into_raw()
}

/// # Safety
/// `text` comes from [`AvtoShieldCommand`] and is not used afterwards.
#[no_mangle]
pub unsafe extern "C" fn AvtoShieldFreeString(text: *mut c_char) {
    if !text.is_null() {
        drop(unsafe { CString::from_raw(text) });
    }
}
