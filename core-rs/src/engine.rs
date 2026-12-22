//! Loaded servers.

use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::{Arc, RwLock};

use async_trait::async_trait;
use serde_json::{json, Value};
use xray_config::{CoreConfig, DiagnosticSeverity};
use xray_core_rs::{Core, TunRuntimeOptions, TunRuntimeProfile, UdpLink};
use xray_routing::{Network, Target, TargetAddr};
use xray_transport::{BoxedTransportStream, TransportDialer};

use crate::net::{describe, Protector, Resolver};

pub fn target(host: &str, port: u16, network: Network) -> Target {
    let host = host.trim_matches(['[', ']']);
    let addr = host
        .parse::<IpAddr>()
        .map_or_else(|_| TargetAddr::Domain(host.to_owned()), TargetAddr::Ip);
    Target::new(addr, port, network)
}

/// Datagrams to one address through a server.
#[async_trait]
pub trait Datagrams: Send + Sync {
    async fn send(&self, payload: &[u8]) -> bool;
    async fn recv(&self) -> Option<Vec<u8>>;
}

#[async_trait]
pub trait Servers: Send + Sync {
    fn has(&self, key: &str) -> bool;
    /// Opens a connection through a server. `cold` means from nothing, so that servers can be compared.
    async fn dial_tcp(
        &self,
        key: &str,
        target: &Target,
        cold: bool,
    ) -> Result<BoxedTransportStream, String>;
    async fn open_udp(&self, key: &str, target: &Target) -> Result<Arc<dyn Datagrams>, String>;
    fn network_changed(&self) {}
}

pub struct Engine {
    servers: RwLock<HashMap<String, Arc<Core>>>,
    dialer: Arc<TransportDialer>,
    resolver: Arc<Resolver>,
}

impl Engine {
    pub fn new(resolver: Arc<Resolver>) -> Result<Self, String> {
        let dialer = TransportDialer::system_with_socket_protector(Some(Arc::new(Protector)))
            .map_err(|e| describe(&e))?;
        Ok(Self { servers: RwLock::default(), dialer: Arc::new(dialer), resolver })
    }

    pub fn upsert(&self, key: &str, outbound: &Value) -> Result<(), String> {
        if key.is_empty() {
            return Err("empty server key".to_owned());
        }
        let config = tolerant(outbound)?;
        let core = Core::with_runtime_dependencies_and_tun_options(
            config,
            self.resolver.clone(),
            self.dialer.clone(),
            TunRuntimeOptions::with_profile(TunRuntimeProfile::LowMemory),
        )
        .map_err(|e| describe(&e))?;
        let old = self.servers.write().unwrap().insert(key.to_owned(), Arc::new(core));
        if let Some(old) = old {
            old.close_outbound_sessions();
        }
        Ok(())
    }

    pub fn remove(&self, key: &str) {
        if let Some(old) = self.servers.write().unwrap().remove(key) {
            old.close_outbound_sessions();
        }
    }

    pub fn loaded(&self) -> Vec<String> {
        self.servers.read().unwrap().keys().cloned().collect()
    }

    pub fn clear(&self) {
        for (_, core) in self.servers.write().unwrap().drain() {
            core.close_outbound_sessions();
        }
    }

    fn server(&self, key: &str) -> Result<Arc<Core>, String> {
        self.servers.read().unwrap().get(key).cloned().ok_or_else(|| "outbound unavailable".to_owned())
    }
}

/// Reads the settings of a server the way Xray does: what it does not know is skipped, not refused. Subscriptions are
/// full of fields of other clients, and a server must not be lost because of them.
fn tolerant(outbound: &Value) -> Result<CoreConfig, String> {
    let mut outbound = outbound.as_object().cloned().ok_or("invalid outbound json")?;
    outbound.insert("tag".to_owned(), "server".into());
    let mut config = json!({"log": {"loglevel": "none"}, "outbounds": [outbound]});
    for _ in 0..16 {
        let refused = match xray_config::parse_xray_json(&config.to_string()) {
            Ok(parsed) => return Ok(parsed.config),
            Err(refused) => refused,
        };
        let errors = refused.diagnostics.iter().filter(|d| d.severity == DiagnosticSeverity::Error);
        let mut mended = false;
        for error in errors.clone() {
            mended |= mend(&mut config, error.path.as_deref().unwrap_or_default(), &error.message);
        }
        if !mended {
            let what: Vec<&str> = errors.map(|d| d.message.as_str()).collect();
            return Err(format!("outbound: {}", what.join("; ")));
        }
    }
    Err("outbound: too many unknown fields".to_owned())
}

/// Removes or replaces what is refused, if the server can do without it.
fn mend(config: &mut Value, path: &str, message: &str) -> bool {
    let mut steps: Vec<&str> = path.split(['.', '[', ']']).filter(|step| !step.is_empty() && *step != "$").collect();
    if let Some(name) = message.strip_prefix("unsupported field `").and_then(|rest| rest.split('`').next()) {
        if steps.last() != Some(&name) {
            steps.push(name);
        }
    } else if message.starts_with("VLESS Vision requires") {
        steps = vec!["outbounds", "0", "mux"];
    } else if let Some(at) = steps.iter().position(|step| matches!(*step, "sockopt" | "proxySettings" | "sendThrough")) {
        // How to reach the server is for this phone to decide.
        let whole = if steps[at] == "sockopt" { 2 } else { 1 };
        steps.truncate((at + whole).min(steps.len()));
    } else if steps.last() != Some(&"fingerprint") {
        return false;
    }
    let Some(name) = steps.pop() else { return false };
    let mut place = config;
    for step in steps {
        let next = match step.parse::<usize>() {
            Ok(index) => place.get_mut(index),
            Err(_) => place.get_mut(step),
        };
        let Some(next) = next else { return false };
        place = next;
    }
    let Some(object) = place.as_object_mut() else { return false };
    if name == "fingerprint" {
        // One that cannot be imitated any more: the most common one is the least noticeable.
        return object.insert(name.to_owned(), "chrome".into()).is_some_and(|old| old != "chrome");
    }
    object.remove(name).is_some()
}

#[async_trait]
impl Servers for Engine {
    fn has(&self, key: &str) -> bool {
        self.servers.read().unwrap().contains_key(key)
    }

    async fn dial_tcp(
        &self,
        key: &str,
        target: &Target,
        cold: bool,
    ) -> Result<BoxedTransportStream, String> {
        let server = self.server(key)?;
        let open = server.open_tcp(target);
        if cold { xray_core_rs::outside_burst(open).await } else { open.await }
            .map_err(|e| describe(&e))
    }

    async fn open_udp(&self, key: &str, target: &Target) -> Result<Arc<dyn Datagrams>, String> {
        let server = self.server(key)?;
        let link = Box::pin(server.open_udp(target)).await.map_err(|e| describe(&e))?;
        Ok(Arc::new(Link { link, _server: server }))
    }

    fn network_changed(&self) {
        for core in self.servers.read().unwrap().values() {
            core.network_changed();
        }
    }
}

struct Link {
    link: UdpLink,
    /// A server that is removed keeps serving the flows it has.
    _server: Arc<Core>,
}

#[async_trait]
impl Datagrams for Link {
    async fn send(&self, payload: &[u8]) -> bool {
        self.link.send(payload).await.is_ok()
    }
    async fn recv(&self) -> Option<Vec<u8>> {
        self.link.recv().await.ok()
    }
}
