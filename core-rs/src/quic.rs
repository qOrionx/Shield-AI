//! Just enough of QUIC to learn whether it passes through a server.

use std::sync::{Arc, OnceLock};

use rustls::crypto::ring;
use rustls::pki_types::ServerName;
use rustls::quic::{ClientConnection, Keys, Version};
use rustls::{ClientConfig, RootCertStore, Side, SupportedCipherSuite};
use tokio::time::{timeout, Duration};

use crate::engine::{target, Servers};

/// The least size of a datagram that opens a connection.
const FIRST: usize = 1200;
const NUMBER: usize = 4;
const TAG: usize = 16;

/// Whether a datagram may be the first one of a connection: only these have a long header.
pub fn begins(datagram: &[u8]) -> bool {
    datagram.first().is_some_and(|byte| byte & 0x80 != 0)
}

/// The beginning of a real connection. The site answers it with its certificate: several datagrams of full size, and
/// these are what does not pass through some servers, while small ones do.
pub fn greeting(site: &'static str) -> Option<Vec<u8>> {
    static CONFIG: OnceLock<Option<Arc<ClientConfig>>> = OnceLock::new();
    let config = CONFIG.get_or_init(|| {
        let roots = RootCertStore { roots: webpki_roots::TLS_SERVER_ROOTS.to_vec() };
        let builder = ClientConfig::builder_with_provider(Arc::new(ring::default_provider()));
        let versions = builder.with_protocol_versions(&[&rustls::version::TLS13]).ok()?;
        let mut config = versions.with_root_certificates(roots).with_no_client_auth();
        config.alpn_protocols = vec![b"h3".to_vec()];
        Some(Arc::new(config))
    });
    let mut seed = [0; 16];
    ring::default_provider().secure_random.fill(&mut seed).ok()?;
    let (to, from) = seed.split_at(8);

    // Transport parameters: our connection id and enough room for an answer.
    let mut params = vec![0x0F, 8];
    params.extend_from_slice(from);
    for (id, value) in [(0x04, 0x8010_0000u32), (0x05, 0x8004_0000), (0x06, 0x8004_0000), (0x07, 0x8004_0000)] {
        params.extend_from_slice(&[id, 4]);
        params.extend_from_slice(&value.to_be_bytes());
    }
    params.extend_from_slice(&[0x08, 1, 16, 0x09, 1, 16]);
    let name = ServerName::try_from(site).ok()?;
    let mut hello = Vec::new();
    ClientConnection::new(config.clone()?, Version::V1, name, params).ok()?.write_hs(&mut hello);

    let SupportedCipherSuite::Tls13(suite) = ring::cipher_suite::TLS13_AES_128_GCM_SHA256 else { return None };
    let keys = Keys::initial(Version::V1, suite, suite.quic?, to, Side::Client);
    let mut packet = vec![0xC0 | (NUMBER as u8 - 1), 0, 0, 0, 1, 8];
    packet.extend_from_slice(to);
    packet.push(8);
    packet.extend_from_slice(from);
    packet.push(0);
    let rest = FIRST.checked_sub(packet.len() + 2)?;
    packet.extend_from_slice(&(0x4000 | rest as u16).to_be_bytes());
    let number = packet.len();
    packet.extend_from_slice(&[0; NUMBER]);

    // One CRYPTO frame with the hello, the rest is padding.
    let mut frames = vec![0x06, 0];
    frames.extend_from_slice(&(0x4000 | u16::try_from(hello.len()).ok()?).to_be_bytes());
    frames.extend_from_slice(&hello);
    if frames.len() > rest - NUMBER - TAG {
        return None;
    }
    frames.resize(rest - NUMBER - TAG, 0);
    let tag = keys.local.packet.encrypt_in_place(0, &packet, &mut frames).ok()?;
    packet.extend_from_slice(&frames);
    packet.extend_from_slice(tag.as_ref());
    let (head, body) = packet.split_at_mut(number + NUMBER);
    let (first, head) = head.split_first_mut()?;
    keys.local.header.encrypt_in_place(&body[..TAG], first, &mut head[number - 1..]).ok()?;
    Some(packet)
}

/// An answer of full size, not a refusal or a list of versions.
pub fn is_answer(datagram: &[u8]) -> bool {
    datagram.len() >= FIRST && begins(datagram) && datagram[1..5] != [0; 4]
}

/// Whether a site answers over QUIC through the server.
pub async fn passes(servers: &dyn Servers, key: &str) -> bool {
    const SITE: &str = "www.google.com";
    let ask = async {
        let link = servers.open_udp(key, &target(SITE, 443, xray_routing::Network::Udp)).await.ok()?;
        for _ in 0..3 {
            link.send(&greeting(SITE)?).await;
            match timeout(Duration::from_millis(900), link.recv()).await {
                Ok(answer) => return Some(is_answer(&answer?)),
                Err(_) => continue,
            }
        }
        None
    };
    timeout(Duration::from_secs(6), ask).await.ok().flatten().unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_greeting_is_a_whole_datagram() {
        let greeting = greeting("www.google.com").unwrap();
        assert_eq!(greeting.len(), FIRST);
        assert!(begins(&greeting) && greeting[1..5] == [0, 0, 0, 1]);
        assert_ne!(greeting, super::greeting("www.google.com").unwrap());
        assert!(!is_answer(&[0xC0; 35]), "a refusal is small");
    }
}
