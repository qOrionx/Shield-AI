//! The VPN for other devices in the hotspot: a password-protected web proxy, or WireGuard for up to two guests.

use std::io;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use base64::prelude::{Engine as _, BASE64_STANDARD as BASE64};
use bytes::{Bytes, BytesMut};
use gotatun::device::{Device, DeviceBuilder, DeviceLimits, Peer};
use gotatun::packet::{Ip, Packet, PacketBufPool};
use gotatun::tun::{IpRecv, IpSend, MtuWatcher};
use gotatun::udp::{UdpRecv, UdpSend, UdpTransportFactory, UdpTransportFactoryParams};
use tokio::io::{copy_bidirectional, AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::Semaphore;
use tokio::task::JoinSet;
use tokio::time::timeout;
use x25519_dalek::{PublicKey, StaticSecret};
use xray_routing::Network;

use crate::dpi::Store;
use crate::engine::{target, Servers};
use crate::net::Resolver;
use crate::stack::{Config, Stack};
use crate::tunnel::Tunnel;

fn same_network(a: Ipv4Addr, b: IpAddr) -> bool {
    matches!(b.to_canonical(), IpAddr::V4(b) if a.octets()[..3] == b.octets()[..3])
}

// ---- Web proxy ----

pub struct Proxy(tokio::task::JoinHandle<()>);

impl Drop for Proxy {
    fn drop(&mut self) {
        self.0.abort();
    }
}

struct Access {
    address: Ipv4Addr,
    token: String,
    key: String,
    servers: Arc<dyn Servers>,
    slots: Semaphore,
}

impl Proxy {
    pub async fn open(address: &str, password: &str, key: &str, servers: Arc<dyn Servers>) -> Result<Self, String> {
        let address = address.parse::<Ipv4Addr>().ok().filter(Ipv4Addr::is_private);
        let Some(address) = address.filter(|_| password.len() >= 12 && !matches!(key, "" | "direct") && servers.has(key))
        else {
            return Err("invalid sharing configuration".to_owned());
        };
        let listener = TcpListener::bind((address, 8181)).await.map_err(|e| e.to_string())?;
        Ok(Self::serve(listener, address, password, key, servers))
    }

    #[cfg(test)]
    pub fn serve_for_tests(listener: TcpListener, password: &str, key: &str, servers: Arc<dyn Servers>) -> Self {
        Self::serve(listener, Ipv4Addr::LOCALHOST, password, key, servers)
    }

    fn serve(listener: TcpListener, address: Ipv4Addr, password: &str, key: &str, servers: Arc<dyn Servers>) -> Self {
        let access = Arc::new(Access {
            address,
            token: format!("Basic {}", BASE64.encode(format!("shield:{password}"))),
            key: key.to_owned(),
            servers,
            slots: Semaphore::new(64),
        });
        Self(tokio::spawn(async move {
            let mut clients = JoinSet::new();
            loop {
                tokio::select! {
                    client = listener.accept() => match client {
                        Ok((client, from)) => {
                            let access = access.clone();
                            clients.spawn(async move { let _ = access.serve(client, from).await; });
                        }
                        Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
                    },
                    Some(_) = clients.join_next() => {}
                }
            }
        }))
    }
}

/// Compares without telling by the time where the difference is.
fn same(a: &str, b: &str) -> bool {
    a.len() == b.len() && a.bytes().zip(b.bytes()).fold(0, |diff, (a, b)| diff | (a ^ b)) == 0
}

impl Access {
    async fn serve(&self, mut client: TcpStream, from: SocketAddr) -> io::Result<()> {
        let mut data = Vec::with_capacity(4096);
        let read = async {
            loop {
                if client.read_buf(&mut data).await? == 0 || data.len() > 32 * 1024 {
                    return Err(io::ErrorKind::InvalidData.into());
                }
                if let Some(end) = data.windows(4).position(|w| w == b"\r\n\r\n") {
                    return Ok::<_, io::Error>(end + 4);
                }
            }
        };
        let end = timeout(Duration::from_secs(8), read).await??;
        let rest = data.split_off(end);
        match self.request(from, &String::from_utf8_lossy(&data)).await {
            Err(refusal) => {
                let login = if refusal.starts_with("407") { "Proxy-Authenticate: Basic realm=\"AvtoShield\"\r\n" } else { "" };
                let answer = format!("HTTP/1.1 {refusal}\r\n{login}Content-Length: 0\r\nConnection: close\r\n\r\n");
                client.write_all(answer.as_bytes()).await?;
                client.shutdown().await
            }
            Ok((mut remote, ask, _slot)) => {
                if ask.is_empty() {
                    client.write_all(b"HTTP/1.1 200 Connection Established\r\n\r\n").await?;
                } else {
                    remote.write_all(ask.as_bytes()).await?;
                }
                remote.write_all(&rest).await?;
                remote.flush().await?;
                copy_bidirectional(&mut client, &mut remote).await.map(|_| ())
            }
        }
    }

    async fn request(
        &self,
        from: SocketAddr,
        head: &str,
    ) -> Result<(xray_transport::BoxedTransportStream, String, tokio::sync::SemaphorePermit<'_>), &'static str> {
        if !same_network(self.address, from.ip()) {
            return Err("403 Forbidden");
        }
        let mut lines = head.split("\r\n").filter(|line| !line.is_empty());
        let mut first = lines.next().unwrap_or_default().split(' ');
        let (method, place) = (first.next().unwrap_or_default(), first.next().unwrap_or_default());
        let header = |line: &str, name: &str| {
            line.split_once(':').filter(|(known, _)| known.eq_ignore_ascii_case(name)).map(|(_, v)| v.trim().to_owned())
        };
        let token = lines.clone().find_map(|line| header(line, "Proxy-Authorization")).unwrap_or_default();
        if !same(&token, &self.token) {
            return Err("407 Proxy Authentication Required");
        }
        let slot = self.slots.try_acquire().map_err(|_| "503 Service Unavailable")?;
        let connect = method == "CONNECT";
        let (place, path) = if connect {
            (place, "")
        } else {
            let rest = place.strip_prefix("http://").ok_or("400 Bad Request")?;
            rest.split_at(rest.find(['/', '?']).unwrap_or(rest.len()))
        };
        let (host, port) = match place.rsplit_once(':') {
            Some((host, port)) if !port.contains(']') => (host, port),
            _ => (place, if connect { "" } else { "80" }),
        };
        let host = host.trim_matches(['[', ']']);
        let local = match host.parse::<IpAddr>().map(|ip| ip.to_canonical()) {
            Ok(IpAddr::V4(ip)) => {
                ip.is_private() || ip.is_loopback() || ip.is_link_local() || ip.is_multicast() || ip.is_unspecified() || ip.is_broadcast()
            }
            Ok(IpAddr::V6(ip)) => {
                ip.is_loopback() || ip.is_multicast() || ip.is_unspecified() || matches!(ip.segments()[0] >> 6, 0x3FA | 0x3F0..=0x3F7)
            }
            Err(_) => host.is_empty() || host.eq_ignore_ascii_case("localhost"),
        };
        if local || !matches!(port, "80" | "443") {
            return Err("403 Forbidden");
        }
        if !self.servers.has(&self.key) {
            return Err("503 Service Unavailable");
        }
        let target = target(host, port.parse().unwrap_or(443), Network::Tcp);
        let remote = timeout(Duration::from_secs(20), self.servers.dial_tcp(&self.key, &target, false))
            .await
            .ok()
            .and_then(Result::ok)
            .ok_or("502 Bad Gateway")?;
        let mut ask = String::new();
        if !connect {
            let slash = if path.starts_with('/') { "" } else { "/" };
            ask = format!("{method} {slash}{path} HTTP/1.1\r\n");
            for line in lines {
                let name = line.split(':').next().unwrap_or_default().to_ascii_lowercase();
                if !matches!(name.as_str(), "proxy-authorization" | "proxy-connection" | "connection" | "keep-alive") {
                    ask.push_str(line);
                    ask.push_str("\r\n");
                }
            }
            ask.push_str("Connection: close\r\n\r\n");
        }
        Ok((remote, ask, slot))
    }
}

// ---- WireGuard ----

const GUEST_MTU: u16 = 1280;

/// Listens only on the address of the hotspot, and only to its network.
struct Local(SocketAddr);

#[derive(Clone)]
struct LocalSocket {
    socket: Arc<UdpSocket>,
    address: Ipv4Addr,
}

impl UdpTransportFactory for Local {
    type Send = LocalSocket;
    type Recv = LocalSocket;
    async fn bind(&mut self, _: &UdpTransportFactoryParams) -> io::Result<(LocalSocket, LocalSocket)> {
        let IpAddr::V4(address) = self.0.ip() else { return Err(io::ErrorKind::InvalidInput.into()) };
        let socket = LocalSocket { socket: Arc::new(UdpSocket::bind(self.0).await?), address };
        Ok((socket.clone(), socket))
    }
}

impl UdpRecv for LocalSocket {
    type RecvManyBuf = ();
    async fn recv_from(&mut self, pool: &mut PacketBufPool) -> io::Result<(Packet, SocketAddr)> {
        loop {
            let mut packet = pool.get();
            let (n, from) = self.socket.recv_from(&mut packet).await?;
            if same_network(self.address, from.ip()) {
                packet.truncate(n);
                return Ok((packet, from));
            }
        }
    }
}

impl UdpSend for LocalSocket {
    type SendManyBuf = ();
    async fn send_to(&self, packet: Packet, to: SocketAddr) -> io::Result<()> {
        self.socket.send_to(&packet, to).await.map(|_| ())
    }
}

type TunHandle = Arc<xray_tun::TunEndpoint>;

struct Up(TunHandle);
struct Down(TunHandle);

impl IpSend for Up {
    async fn send(&mut self, packet: Packet<Ip>) -> io::Result<()> {
        let packet = Bytes::copy_from_slice(&packet.into_bytes());
        self.0.push_inbound_waiting(packet).await.map_err(io::Error::other)
    }
}

impl IpRecv for Down {
    async fn recv<'a>(&'a mut self, _: &mut PacketBufPool) -> io::Result<impl Iterator<Item = Packet<Ip>> + Send + 'a> {
        let packet = self.0.poll_outbound().await.map_err(io::Error::other)?;
        Ok(Packet::from_bytes(BytesMut::from(&packet[..])).try_into_ip().ok().into_iter())
    }
    fn mtu(&self) -> MtuWatcher {
        MtuWatcher::new(GUEST_MTU)
    }
}

/// One guest per device: nothing in common with the owner of the phone or with the other guest.
pub struct Guest {
    device: Device<(Local, Up, Down)>,
    tunnel: Tunnel,
    pub profile: String,
}

impl Guest {
    pub async fn open(
        address: &str,
        index: u8,
        host_seed: [u8; 32],
        guest_seed: [u8; 32],
        keys: &[String],
        servers: Option<Arc<dyn Servers>>,
    ) -> Result<Self, String> {
        let unavailable = || "guest unavailable".to_owned();
        let ip = address.parse::<Ipv4Addr>().ok().filter(|ip| ip.is_private() || ip.is_loopback()).ok_or_else(unavailable)?;
        let key = keys.first().ok_or_else(unavailable)?;
        let servers = servers.filter(|servers| servers.has(key)).ok_or_else(unavailable)?;
        let (host, guest) = (StaticSecret::from(host_seed), StaticSecret::from(guest_seed));
        let cfg = Config {
            ipv6: true,
            remote_dns: "1.1.1.1".to_owned(),
            server: key.clone(),
            guests: keys.to_vec(),
            ..Config::default()
        };
        let stack = Stack::new(cfg, Some(servers), Arc::new(Store::default()));
        let tunnel = Tunnel::open(stack, None, GUEST_MTU.into(), Arc::new(Resolver::default())).await?;
        let port = 51820 + u16::from(index);
        let n = index + 1;
        let (v4, v6) = (format!("10.231.{n}.2/32"), format!("fd72:ab:{n}::2/128"));
        let peer = Peer::new(PublicKey::from(&guest))
            .with_allowed_ips([&v4, &v6].map(|net| net.parse().expect("a valid network")));
        let device = DeviceBuilder::new()
            .with_limits(DeviceLimits::mobile())
            .with_private_key(host.clone())
            .with_peers([peer])
            .with_udp(Local(SocketAddr::from((ip, port))))
            .with_ip_pair(Up(tunnel.core.tun_handle()), Down(tunnel.core.tun_handle()))
            .build()
            .await;
        let device = match device {
            Ok(device) => device,
            Err(e) => {
                tunnel.close().await;
                return Err(e.to_string());
            }
        };
        let profile = format!(
            "[Interface]\nPrivateKey = {}\nAddress = {v4}, {v6}\nDNS = 1.1.1.1\nMTU = {GUEST_MTU}\n\n[Peer]\nPublicKey = {}\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = {ip}:{port}\nPersistentKeepalive = 25\n",
            BASE64.encode(guest.to_bytes()),
            BASE64.encode(PublicKey::from(&host).as_bytes()),
        );
        Ok(Self { device, tunnel, profile })
    }

    pub fn traffic(&self) -> (u64, u64) {
        self.tunnel.stack.traffic()
    }

    pub async fn close(self) {
        self.device.stop().await;
        self.tunnel.close().await;
    }
}
