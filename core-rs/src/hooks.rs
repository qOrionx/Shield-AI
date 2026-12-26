//! Questions the core asks the application.

use std::ffi::{c_char, c_int, CStr, CString};
use std::net::SocketAddr;
use std::sync::RwLock;

pub type ProtectCb = extern "C" fn(c_int) -> c_int;
pub type ResolveAppCb =
    extern "C" fn(c_int, *const c_char, c_int, *const c_char, c_int) -> *mut c_char;
pub type SelectRouteCb = extern "C" fn(
    *const c_char,
    *const c_char,
    *const c_char,
    c_int,
    *const c_char,
) -> *mut c_char;
pub type TelemetryCb = extern "C" fn(*const c_char);

#[derive(Clone, Copy, Default)]
pub struct Hooks {
    pub protect: Option<ProtectCb>,
    pub resolve_app: Option<ResolveAppCb>,
    pub select_route: Option<SelectRouteCb>,
    pub telemetry: Option<TelemetryCb>,
}

static HOOKS: RwLock<Hooks> = RwLock::new(Hooks {
    protect: None,
    resolve_app: None,
    select_route: None,
    telemetry: None,
});

pub fn set(hooks: Hooks) {
    *HOOKS.write().unwrap_or_else(|e| e.into_inner()) = hooks;
}

fn get() -> Hooks {
    *HOOKS.read().unwrap_or_else(|e| e.into_inner())
}

fn c(text: &str) -> CString {
    CString::new(text.replace('\0', "")).unwrap_or_default()
}

/// Takes over a string made by `strdup` on the application's side.
fn take(raw: *mut c_char) -> Option<String> {
    if raw.is_null() {
        return None;
    }
    // SAFETY: the callbacks return a NUL-terminated string from malloc and give it away.
    unsafe {
        let text = CStr::from_ptr(raw).to_string_lossy().into_owned();
        libc::free(raw.cast());
        Some(text)
    }
}

/// Lets a socket of the core past the VPN.
pub fn protect(fd: c_int) -> bool {
    get().protect.is_none_or(|f| f(fd) != 0)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Direct,
    Bypass,
    Vpn,
    Block,
}

impl Kind {
    pub fn label(self) -> &'static str {
        match self {
            Self::Direct => "DIRECT",
            Self::Bypass => "DPI_BYPASS",
            Self::Vpn => "VPN",
            Self::Block => "BLOCK",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Route {
    pub kind: Kind,
    pub server: String,
    pub strategy: String,
    pub drop_quic: bool,
    /// Chosen by the user: never replace the server.
    pub pinned: bool,
    /// When no server gets an answer, the connection may go without one.
    pub direct: bool,
}

impl Route {
    pub fn to(kind: Kind, server: &str) -> Self {
        Self {
            kind,
            server: server.to_owned(),
            strategy: String::new(),
            drop_quic: false,
            pinned: false,
            direct: false,
        }
    }

    /// Reads "KIND|server|strategy|flags"; flags are q (drop QUIC), p (pinned) and d (may go directly). Anything
    /// unexpected blocks the connection instead of leaking it past the rules.
    fn parse(raw: &str) -> Self {
        let fields: Vec<&str> = raw.split('|').collect();
        let [kind, server, strategy, flags] = fields[..] else {
            return Self::to(Kind::Block, "");
        };
        let kind = match kind {
            "DIRECT" => Kind::Direct,
            "DPI_BYPASS" => Kind::Bypass,
            "VPN" => Kind::Vpn,
            _ => return Self::to(Kind::Block, ""),
        };
        Self {
            kind,
            server: server.to_owned(),
            strategy: strategy.to_owned(),
            drop_quic: flags.contains('q'),
            pinned: flags.contains('p'),
            direct: flags.contains('d'),
        }
    }
}

/// The application that owns a connection and the way chosen for it. Both questions go to Java, so they run on a
/// thread that may wait.
pub async fn route(
    udp: bool,
    source: SocketAddr,
    destination: SocketAddr,
    domain: String,
) -> (String, Route) {
    let hooks = get();
    tokio::task::spawn_blocking(move || {
        let (src, dst) = (c(&source.ip().to_string()), c(&destination.ip().to_string()));
        let app = hooks
            .resolve_app
            .and_then(|f| {
                take(f(
                    if udp { 17 } else { 6 },
                    src.as_ptr(),
                    source.port().into(),
                    dst.as_ptr(),
                    destination.port().into(),
                ))
            })
            .unwrap_or_default();
        let (c_app, c_domain, proto) = (c(&app), c(&domain), c(if udp { "udp" } else { "tcp" }));
        let route = hooks
            .select_route
            .and_then(|f| {
                take(f(
                    c_app.as_ptr(),
                    c_domain.as_ptr(),
                    dst.as_ptr(),
                    destination.port().into(),
                    proto.as_ptr(),
                ))
            })
            .map_or_else(|| Route::to(Kind::Block, ""), |raw| Route::parse(&raw));
        (app, route)
    })
    .await
    .unwrap_or_else(|_| (String::new(), Route::to(Kind::Block, "")))
}

pub fn telemetry(batch: &str) {
    if let Some(f) = get().telemetry {
        f(c(batch).as_ptr());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_unknown_route_blocks() {
        for raw in ["", "VPN|a|b", "WHAT|a||", "VPN|a|b|c|d"] {
            assert_eq!(Route::parse(raw).kind, Kind::Block, "{raw}");
        }
        let route = Route::parse("VPN|key||qp");
        assert!(route.kind == Kind::Vpn && route.server == "key" && route.drop_quic && route.pinned && !route.direct);
        assert!(Route::parse("VPN|key||d").direct);
    }
}
