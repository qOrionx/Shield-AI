//! The interface of the VPN tied to a stack.

use std::sync::Arc;

use serde_json::json;
use xray_core_rs::{
    Core, TunFdClosePolicy, TunFdConfig, TunFdPacketFormat, TunFdRuntime, TunRuntimeOptions,
    TunRuntimeProfile,
};
use xray_transport::TransportDialer;

use crate::net::{describe, Resolver};
use crate::stack::{Host, Stack};

/// macOS puts the protocol family before every packet.
#[cfg(target_os = "macos")]
const PACKETS: TunFdPacketFormat = TunFdPacketFormat::DarwinUtun;
#[cfg(not(target_os = "macos"))]
const PACKETS: TunFdPacketFormat = TunFdPacketFormat::RawIp;

pub struct Tunnel {
    pub stack: Arc<Stack>,
    pub core: Core,
    fd: Option<TunFdRuntime>,
}

impl Tunnel {
    /// `fd` is the interface; without it packets go through `core.tun_handle()`.
    pub async fn open(stack: Arc<Stack>, fd: Option<i32>, mtu: u64, resolver: Arc<Resolver>) -> Result<Self, String> {
        // An idle connection may wait for news for hours: messengers rely on it.
        let config = json!({
            "log": {"loglevel": "none"},
            "policy": {"levels": {"0": {"handshake": 8, "connIdle": 7200, "uplinkOnly": 5, "downlinkOnly": 5}}},
            "inbounds": [{"tag": "tun-in", "protocol": "tun", "settings": {"mtu": if mtu == 0 { 1500 } else { mtu }}}],
            "outbounds": [{"protocol": "freedom", "tag": "direct"}],
        });
        let parsed = xray_config::parse_xray_json(&config.to_string()).map_err(|e| {
            e.diagnostics.iter().map(|d| d.message.clone()).collect::<Vec<_>>().join("; ")
        })?;
        let dialer = TransportDialer::system().map_err(|e| describe(&e))?;
        let mut core = Core::with_runtime_dependencies_and_tun_options(
            parsed.config,
            resolver,
            Arc::new(dialer),
            TunRuntimeOptions::with_profile(TunRuntimeProfile::Mobile),
        )
        .map_err(|e| describe(&e))?;
        core.set_flow_host(Arc::new(Host(stack.clone())));
        core.start().await.map_err(|e| describe(&e))?;
        let fd = match fd {
            Some(fd) => {
                let config = TunFdConfig::new(fd, PACKETS, TunFdClosePolicy::Borrowed);
                Some(TunFdRuntime::start(config, core.tun_handle()).map_err(|e| describe(&e))?)
            }
            None => None,
        };
        Ok(Self { stack, core, fd })
    }

    pub async fn close(mut self) {
        self.stack.stop();
        if let Some(fd) = self.fd.take() {
            fd.stop().await;
        }
        let _ = self.core.stop().await;
    }
}
