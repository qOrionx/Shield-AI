//! Loaded servers.

use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::{Arc, Mutex, OnceLock, RwLock, Weak};
use std::time::Duration;

use async_trait::async_trait;
use serde_json::{json, Value};
use xray_config::{CoreConfig, DiagnosticSeverity, StreamSecurity};
use xray_core_rs::{Core, TunRuntimeOptions, TunRuntimeProfile, UdpLink};
use xray_routing::{Network, Target, TargetAddr};
use xray_transport::{BoxedTransportStream, DnsResolver, TransportDialer};

use crate::net::{self, describe, Protector, Resolver};
use crate::relay::{Owner, Path, Relay, Way};
use crate::stack::{Direct, Event};
use crate::{hooks, sniff};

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
    /// Connections through this server outlive a change of the way to it.
    fn stays(&self, _key: &str) -> bool {
        false
    }
    /// Says something through such a server, so that its session is not closed for silence.
    fn nudge(&self, _key: &str) {}
}

pub struct Engine {
    servers: RwLock<HashMap<String, Loaded>>,
    dialer: Arc<TransportDialer>,
    resolver: Arc<Resolver>,
}

struct Loaded {
    core: Arc<Core>,
    exit: Option<Arc<Exit>>,
    relay: Option<Relay>,
    ways: Mutex<Vec<Way>>,
}

/// A server that is reached through a relay, as the relay sees it.
struct Exit {
    key: String,
    core: OnceLock<Weak<Core>>,
}

impl Owner for Exit {
    fn nudge(&self) {
        let Some(core) = self.core.get().and_then(Weak::upgrade) else { return };
        tokio::spawn(async move {
            let question = sniff::dns_query("www.google.com", 1);
            let asked = async {
                let link = open_udp(&core, &target("8.8.8.8", 53, Network::Udp)).await.ok()?;
                link.send(&question?).await;
                link.recv().await
            };
            let _ = tokio::time::timeout(Duration::from_secs(3), asked).await;
        });
    }

    fn replaced(&self, old: &str, new: &str) {
        if old.is_empty() {
            return;
        }
        let mut event = Event::about_server("udp", format!("VPN:{old}"), "way");
        event.error = new.to_owned();
        event.domain.clone_from(&self.key);
        if let Ok(json) = serde_json::to_string(&[event]) {
            tokio::task::spawn_blocking(move || hooks::telemetry(&json));
        }
    }
}

/// Past every server.
struct Straight {
    resolver: Arc<Resolver>,
    host: String,
    port: u16,
}

#[async_trait]
impl Path for Straight {
    async fn open(&self) -> Result<Arc<dyn Datagrams>, String> {
        let addr = self.resolver.resolve(&self.host, self.port).await.map_err(|e| describe(&e))?;
        let socket = net::dial_udp(addr).await.map_err(|e| describe(&e))?;
        Ok(Arc::new(Direct(socket)))
    }
}

struct Through {
    core: Arc<Core>,
    target: Target,
}

#[async_trait]
impl Path for Through {
    async fn open(&self) -> Result<Arc<dyn Datagrams>, String> {
        open_udp(&self.core, &self.target).await
    }
    fn network_changed(&self) {
        self.core.network_changed();
    }
}

impl Drop for Through {
    fn drop(&mut self) {
        self.core.close_outbound_sessions();
    }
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
        let new = match udp_only(outbound)? {
            Some((mut outbound, ways, at)) => {
                let ways = self.ways(&ways, &at, &[])?;
                let exit = Arc::new(Exit { key: key.to_owned(), core: OnceLock::new() });
                let relay = Relay::start(ways.clone(), exit.clone()).map_err(|e| e.to_string())?;
                lead_to(&mut outbound, relay.port);
                let core = Arc::new(self.core(tolerant(&outbound)?, true)?);
                let _ = exit.core.set(Arc::downgrade(&core));
                Loaded { core, exit: Some(exit), relay: Some(relay), ways: Mutex::new(ways) }
            }
            None => Loaded {
                core: Arc::new(self.core(tolerant(outbound)?, false)?),
                exit: None,
                relay: None,
                ways: Mutex::default(),
            },
        };
        let old = self.servers.write().unwrap().insert(key.to_owned(), new);
        if let Some(old) = old {
            old.core.close_outbound_sessions();
        }
        Ok(())
    }

    /// Changes the ways to a server without breaking what goes through it. False when it has to be loaded again.
    pub fn lead(&self, key: &str, outbound: &Value) -> Result<bool, String> {
        let Some((_, ways, at)) = udp_only(outbound)? else { return Ok(false) };
        let servers = self.servers.read().unwrap();
        let Some((relay, known)) = servers.get(key).and_then(|s| Some((s.relay.as_ref()?, &s.ways))) else {
            return Ok(false);
        };
        let mut known = known.lock().unwrap();
        let ways = self.ways(&ways, &at, &known)?;
        known.clone_from(&ways);
        relay.set_ways(ways);
        Ok(true)
    }

    /// The way a server is reached by now: the key of another server, empty - directly. None - it has no choice of ways.
    pub fn way(&self, key: &str) -> Option<String> {
        self.servers.read().unwrap().get(key)?.relay.as_ref().map(Relay::way)
    }

    fn ways(&self, ways: &[Value], at: &Target, known: &[Way]) -> Result<Vec<Way>, String> {
        let mut made: Vec<Way> = Vec::new();
        let mut refused = None;
        for way in ways {
            let key = way["key"].as_str().unwrap_or_default().to_owned();
            let made_from = way["outbound"].to_string();
            if made.iter().any(|other| other.key == key) {
                continue;
            }
            if let Some(same) = known.iter().find(|other| other.key == key && other.made_from == made_from) {
                made.push(same.clone());
                continue;
            }
            let path: Arc<dyn Path> = if way["outbound"].is_object() {
                match tolerant(&way["outbound"]).and_then(|config| self.core(config, false)) {
                    Ok(core) => Arc::new(Through { core: Arc::new(core), target: at.clone() }),
                    Err(error) => {
                        refused = Some(error);
                        continue;
                    }
                }
            } else {
                let host = match &at.addr {
                    TargetAddr::Ip(ip) => ip.to_string(),
                    TargetAddr::Domain(name) => name.clone(),
                };
                Arc::new(Straight { resolver: self.resolver.clone(), host, port: at.port })
            };
            made.push(Way { key, made_from, path });
        }
        match refused {
            Some(error) if made.is_empty() => Err(error),
            _ => Ok(made),
        }
    }

    /// `inside` - the server is led to a port of this device. On macOS a protected socket is tied to the network card
    /// and cannot get there.
    fn core(&self, config: CoreConfig, inside: bool) -> Result<Core, String> {
        let dialer = if cfg!(target_os = "macos") && inside {
            Arc::new(TransportDialer::system().map_err(|e| describe(&e))?)
        } else {
            self.dialer.clone()
        };
        Core::with_runtime_dependencies_and_tun_options(
            config,
            self.resolver.clone(),
            dialer,
            TunRuntimeOptions::with_profile(TunRuntimeProfile::LowMemory),
        )
        .map_err(|e| describe(&e))
    }

    pub fn remove(&self, key: &str) {
        let old = self.servers.write().unwrap().remove(key);
        if let Some(old) = old {
            old.core.close_outbound_sessions();
        }
    }

    pub fn loaded(&self) -> Vec<String> {
        self.servers.read().unwrap().keys().cloned().collect()
    }

    pub fn clear(&self) {
        for (_, server) in self.servers.write().unwrap().drain() {
            server.core.close_outbound_sessions();
        }
    }

    fn server(&self, key: &str) -> Result<Arc<Core>, String> {
        self.servers.read().unwrap().get(key).map(|s| s.core.clone()).ok_or_else(|| "outbound unavailable".to_owned())
    }
}

/// A server over UDP that has ways of its own to it: its settings, the ways and its address. A way is
/// `{"key", "outbound"}`, without an outbound it leads directly.
fn udp_only(outbound: &Value) -> Result<Option<(Value, Vec<Value>, Target)>, String> {
    let mut outbound = outbound.clone();
    if !matches!(outbound["protocol"].as_str(), Some("hysteria" | "hysteria2" | "wireguard")) {
        return Ok(None);
    }
    let ways = match outbound.as_object_mut().and_then(|o| o.remove("ways")) {
        Some(Value::Array(ways)) if !ways.is_empty() => ways,
        _ => return Ok(None),
    };
    hysteria(&mut outbound)?;
    let settings = &outbound["settings"];
    let at = match outbound["protocol"].as_str() {
        Some("hysteria") => settings["address"].as_str().zip(settings["port"].as_u64()),
        Some("wireguard") => settings["peers"][0]["endpoint"]
            .as_str()
            .and_then(|at| at.rsplit_once(':'))
            .and_then(|(host, port)| Some((host, port.parse().ok()?))),
        _ => return Ok(None),
    };
    let (host, port) = at.ok_or("no address")?;
    let target = target(host, u16::try_from(port).map_err(|_| "wrong port")?, Network::Udp);
    Ok(Some((outbound, ways, target)))
}

/// Sends a server over UDP to a local port.
fn lead_to(outbound: &mut Value, port: u16) {
    if outbound["protocol"] == "wireguard" {
        outbound["settings"]["peers"][0]["endpoint"] = format!("127.0.0.1:{port}").into();
        return;
    }
    outbound["settings"]["address"] = "127.0.0.1".into();
    outbound["settings"]["port"] = port.into();
    // Jumping over ports hides from the network, and here the network does not see them.
    if let Some(params) = outbound.pointer_mut("/streamSettings/finalmask/quicParams").and_then(Value::as_object_mut) {
        params.remove("udpHop");
    }
    if let Some(masks) = outbound.pointer_mut("/streamSettings/finalmask/udp").and_then(Value::as_array_mut) {
        masks.retain(|mask| mask["type"] != "udphop");
    }
}

/// Reads the settings of a server the way Xray does: what it does not know is skipped, not refused. Subscriptions are
/// full of fields of other clients, and a server must not be lost because of them.
fn tolerant(outbound: &Value) -> Result<CoreConfig, String> {
    let mut outbound = outbound.clone();
    if !outbound.is_object() {
        return Err("invalid outbound json".to_owned());
    }
    hysteria(&mut outbound)?;
    outbound["tag"] = "server".into();
    let insecure = trusts_anyone(&mut outbound);
    let via = outbound.as_object_mut().and_then(|o| o.remove("via")).filter(Value::is_object);
    let mut config = json!({"log": {"loglevel": "none"}, "outbounds": [outbound]});
    if let Some(mut via) = via {
        // Through another server: the only way to one that is closed on this network.
        via["tag"] = "via".into();
        config["outbounds"][0]["streamSettings"]["sockopt"] = json!({"dialerProxy": "via"});
        config["outbounds"].as_array_mut().unwrap().push(via);
    }
    for _ in 0..16 {
        let refused = match xray_config::parse_xray_json(&config.to_string()) {
            Ok(mut parsed) => {
                if let (true, StreamSecurity::Tls(tls)) = (insecure, &mut parsed.config.outbounds[0].stream.security) {
                    tls.allow_insecure = true;
                }
                return Ok(parsed.config);
            }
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

/// Takes out "do not check the certificate", which the parser refuses, for the owner of such a server has no other way.
fn trusts_anyone(outbound: &mut Value) -> bool {
    let tls = outbound.pointer_mut("/streamSettings/tlsSettings").and_then(Value::as_object_mut);
    let asked = tls.and_then(|tls| tls.remove("allowInsecure"));
    asked.is_some_and(|v| v == true || v == 1 || v == "true" || v == "1")
}

/// Hysteria 2 is written down in many ways: a link, as Xray writes it now and wrote it before, as a list of servers.
/// All become the one the parser reads.
fn hysteria(outbound: &mut Value) -> Result<(), String> {
    if !matches!(outbound["protocol"].as_str(), Some("hysteria" | "hysteria2" | "hy2")) {
        return Ok(());
    }
    if let Some(link) = outbound["uri"].as_str() {
        *outbound = hysteria_link(link).ok_or("invalid hysteria link")?;
    }
    let text = |value: &Value| value.as_str().map(str::to_owned).filter(|s| !s.is_empty());
    let settings = match outbound["settings"]["servers"].get(0) {
        Some(server) => server.clone(),
        None => outbound["settings"].take(),
    };
    let mut stream = outbound["streamSettings"].take();
    if !stream.is_object() {
        stream = json!({});
    }
    let old = stream["hysteriaSettings"].take();
    let auth = [&old["auth"], &old["password"], &settings["auth"], &settings["password"], &settings["users"][0]["auth"]]
        .into_iter()
        .find_map(text)
        .ok_or("hysteria: no password")?;
    let mut mask = stream["finalmask"].take();
    if !mask.is_object() {
        mask = json!({});
    }
    if let (true, Some(masks)) = (mask["udp"].is_null(), stream["udpmasks"].as_array().filter(|m| !m.is_empty())) {
        mask["udp"] = json!(masks);
    }
    let hop = &old["udphop"];
    let ports = text(&hop["port"]).or_else(|| text(&hop["ports"])).or_else(|| hop["port"].as_u64().map(|p| p.to_string()));
    if let (true, Some(ports)) = (mask["quicParams"]["udpHop"].is_null(), ports) {
        mask["quicParams"]["udpHop"] = json!({"ports": ports, "interval": hop["interval"]});
    }
    if mask["quicParams"].is_null() {
        mask.as_object_mut().unwrap().remove("quicParams");
    }
    let mut tls = stream["tlsSettings"].take();
    if !tls.is_object() {
        tls = json!({});
    }
    if text(&tls["serverName"]).is_none() {
        tls["serverName"] = settings["address"].clone();
    }
    tls["alpn"] = json!(["h3"]);
    let port = settings["port"].as_u64().or_else(|| settings["port"].as_str()?.parse().ok());
    *outbound = json!({
        "protocol": "hysteria",
        "settings": {"version": 2, "address": settings["address"], "port": port},
        "streamSettings": {
            "network": "hysteria",
            "security": "tls",
            "tlsSettings": tls,
            "hysteriaSettings": {"version": 2, "auth": auth},
            "finalmask": mask,
            "sockopt": stream["sockopt"],
        },
    });
    let stream = outbound["streamSettings"].as_object_mut().unwrap();
    stream.retain(|_, value| !value.is_null() && value.as_object().is_none_or(|o| !o.is_empty()));
    Ok(())
}

/// `hysteria2://password@host:port,from-to/?sni=&obfs=salamander&obfs-password=&insecure=1&pinSHA256=&mport=#name`
fn hysteria_link(link: &str) -> Option<Value> {
    let decode = |s: &str| {
        let mut out = Vec::with_capacity(s.len());
        let mut rest = s.as_bytes();
        while let [first, tail @ ..] = rest {
            let code = (*first == b'%').then(|| tail.get(..2)).flatten();
            let code = code.and_then(|hex| u8::from_str_radix(std::str::from_utf8(hex).ok()?, 16).ok());
            out.push(code.unwrap_or(*first));
            rest = if code.is_some() { &tail[2..] } else { tail };
        }
        String::from_utf8_lossy(&out).into_owned()
    };
    let (_, body) = link.trim().split_once("://")?;
    let body = body.split('#').next()?;
    let (place, query) = body.split_once('?').unwrap_or((body, ""));
    let (auth, place) = place.trim_end_matches('/').rsplit_once('@')?;
    let (host, ports) = match place.rsplit_once(':') {
        Some((host, ports)) if !ports.contains(']') => (host, ports),
        _ => (place, "443"),
    };
    let host = host.trim_matches(['[', ']']);
    let given: HashMap<&str, String> =
        query.split('&').filter_map(|pair| pair.split_once('=')).map(|(k, v)| (k, decode(v))).collect();
    let get = |name: &str| given.get(name).filter(|v| !v.is_empty());
    let hop = get("mport").cloned().or_else(|| ports.contains(['-', ',']).then(|| ports.to_owned()));
    let port: u16 = ports.split(['-', ',']).next()?.parse().ok()?;
    let mut mask: Value = get("fm").and_then(|fm| serde_json::from_str(fm).ok()).filter(Value::is_object).unwrap_or(json!({}));
    if let (true, Some(password)) = (mask["udp"].is_null(), get("obfs-password")) {
        let size = get("obfs").is_some_and(|kind| kind.eq_ignore_ascii_case("gecko")).then_some("512-1200");
        mask["udp"] = json!([{"type": "salamander", "settings": {"password": password, "packetSize": size}}]);
    }
    let mut tls = json!({"serverName": get("sni").map_or(host, String::as_str)});
    if let Some(pin) = get("pinSHA256") {
        tls["pinnedPeerCertSha256"] = pin.replace(['-', ':'], "").to_lowercase().into();
    } else if get("insecure").is_some_and(|v| v == "1" || v.eq_ignore_ascii_case("true")) {
        tls["allowInsecure"] = true.into();
    }
    Some(json!({
        "protocol": "hysteria",
        "settings": {"address": host, "port": port},
        "streamSettings": {
            "tlsSettings": tls,
            "hysteriaSettings": {"auth": decode(auth), "udphop": {"port": hop}},
            "finalmask": mask,
        },
    }))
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
        open_udp(&self.server(key)?, target).await
    }

    fn nudge(&self, key: &str) {
        let exit = self.servers.read().unwrap().get(key).and_then(|server| server.exit.clone());
        if let Some(exit) = exit {
            exit.nudge();
        }
    }

    fn stays(&self, key: &str) -> bool {
        self.servers.read().unwrap().get(key).is_some_and(|server| server.relay.is_some())
    }

    fn network_changed(&self) {
        for server in self.servers.read().unwrap().values() {
            match &server.relay {
                // The session itself does not notice.
                Some(relay) => relay.network_changed(),
                None => drop(server.core.network_changed()),
            }
        }
    }
}

pub async fn open_udp(server: &Arc<Core>, target: &Target) -> Result<Arc<dyn Datagrams>, String> {
    let link = Box::pin(server.open_udp(target)).await.map_err(|e| describe(&e))?;
    Ok(Arc::new(Link { link, _server: server.clone() }))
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

#[cfg(test)]
mod tests {
    use super::*;

    fn stream(outbound: Value) -> String {
        format!("{:?}", tolerant(&outbound).unwrap().outbounds[0].stream)
    }

    #[test]
    fn every_way_to_write_hysteria_is_read() {
        let mask = json!([{"type": "salamander", "settings": {"password": "mask"}}]);
        let now = json!({"protocol": "hysteria", "settings": {"version": 2, "address": "a.example", "port": 443},
            "streamSettings": {"network": "hysteria", "security": "tls", "tlsSettings": {"serverName": "a.example", "enableSessionResumption": false},
                "hysteriaSettings": {"version": 2, "auth": "pw"},
                "finalmask": {"udp": mask, "quicParams": {"congestion": "bbr", "debug": false}}}});
        let before = json!({"protocol": "hysteria", "settings": {"address": "a.example", "port": "443"},
            "streamSettings": {"network": "hysteria", "udpmasks": mask,
                "hysteriaSettings": {"version": 2, "auth": "pw", "up": "50 mbps", "down": "100 mbps", "udphop": {"port": "2000-2005", "interval": 30}}}});
        let list = json!({"protocol": "hysteria2", "settings": {"servers": [{"address": "a.example", "port": 443, "password": "pw"}]}});
        for outbound in [now, before, list] {
            let config = tolerant(&outbound).unwrap_or_else(|e| panic!("{e}: {outbound}"));
            assert!(matches!(&config.outbounds[0].settings, xray_config::OutboundSettings::Hysteria(h) if h.port == 443));
        }
        assert!(tolerant(&json!({"protocol": "hysteria2", "settings": {"address": "a.example", "port": 443}})).is_err());
    }

    #[test]
    fn hysteria_links() {
        let link = |text: &str| json!({"protocol": "hysteria2", "uri": text});
        for text in [
            "hy2://p%40ss@a.example",
            "hysteria2://u:pw@a.example:8443,9000-9010/?sni=b.example&obfs=salamander&obfs-password=mask#Name",
            "hysteria2://pw@[2001:db8::1]:443?insecure=1&alpn=h3&up=10&unknown=x#%D0%98",
            "hysteria2://pw@1.2.3.4:443/?mport=2000-3000&pinSHA256=00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF",
        ] {
            tolerant(&link(text)).unwrap_or_else(|e| panic!("{e}: {text}"));
        }
        assert!(stream(link("hy2://pw@a.example?insecure=1")).contains("allow_insecure: true"));
        assert!(stream(link("hy2://pw@a.example?insecure=0")).contains("allow_insecure: false"));
        assert!(tolerant(&link("hy2://a.example")).is_err());
    }

    #[test]
    fn a_server_without_a_real_certificate_is_kept() {
        let server = |insecure: Value| json!({"protocol": "trojan", "settings": {"servers": [{"address": "a.example", "port": 443, "password": "pw"}]},
            "streamSettings": {"network": "tcp", "security": "tls", "tlsSettings": {"serverName": "a.example", "allowInsecure": insecure}}});
        assert!(stream(server(true.into())).contains("allow_insecure: true"));
        assert!(stream(server(false.into())).contains("allow_insecure: false"));
    }

    #[test]
    fn a_server_over_udp_is_led_to_a_local_port() {
        let via = json!({"protocol": "socks", "settings": {"servers": [{"address": "b.example", "port": 1080}]}});
        let link = json!({"protocol": "hysteria2", "ways": [{"key": "v", "outbound": via}, {"key": ""}], "uri": "hy2://pw@a.example:2000-3000?obfs=salamander&obfs-password=mask"});
        let (mut server, _, target) = udp_only(&link).unwrap().unwrap();
        assert_eq!(target.port, 2000);
        lead_to(&mut server, 5555);
        let text = server.to_string();
        assert!(text.contains("127.0.0.1") && text.contains("5555") && !text.contains("udpHop"), "{text}");
        // The certificate is still checked by the real name.
        assert_eq!(server["streamSettings"]["tlsSettings"]["serverName"], "a.example");
        tolerant(&server).unwrap();
        let tcp = json!({"protocol": "socks", "via": via, "settings": {"servers": [{"address": "a.example", "port": 1080}]}});
        assert!(udp_only(&tcp).unwrap().is_none());
        assert_eq!(tolerant(&tcp).unwrap().outbounds.len(), 2);
    }
}
