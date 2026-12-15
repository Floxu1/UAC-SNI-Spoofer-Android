// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

use std::net::IpAddr;
use std::net::Ipv4Addr;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use boring::pkey::PKey;
use boring::ssl::{SslConnector, SslMethod, SslVersion};
use boring::x509::X509;
use bytes::Bytes;
use http::Method;
use tokio::net::{TcpSocket, TcpStream};
use tokio::sync::{mpsc, oneshot};

use crate::consts;
use crate::error::{AetherError, Result};
use crate::fragment::{FragmentConfig, FragmentingStream};
use crate::masque::{self, Capsule, CapsuleParser};
use crate::quic::{AssignedAddr, Control, Internals};
use crate::tls;

const H2_ALPN: &[u8] = b"\x02h2";
const CHROME_GROUPS: &str = "P-256:X25519:P-384";
static H2_FALLBACK: AtomicBool = AtomicBool::new(false);
static H2_PREFERRED: AtomicBool = AtomicBool::new(false);
static H2_EXTENDED: AtomicBool = AtomicBool::new(false);

#[derive(Clone, Copy)]
#[repr(u8)]
pub enum CarrierStartupStage {
    CertificatePrecheck,
    TlsSetup,
    TcpConnect,
    TlsHandshake,
    Http2Handshake,
    MasqueConnectIp,
    MasqueDataValidation,
    WireGuardRelay,
    WireGuardValidation,
    Ready,
}

#[derive(Default)]
pub struct CarrierStartupTrace {
    verify_hostname: bool,
    stage: AtomicU8,
    http_status: AtomicU16,
    h2_failure: Mutex<Option<(&'static str, Option<u32>)>>,
    #[cfg(feature = "pow-diagnostics")]
    diagnostic: Option<crate::pow_diagnostics::Timings>,
}

impl CarrierStartupTrace {
    pub(crate) fn for_sni_scan() -> Self {
        Self { verify_hostname: true, ..Self::default() }
    }

    pub fn h2_failure(&self) -> Option<(&'static str, Option<u32>)> {
        *self.h2_failure.lock().ok()?
    }

    fn record_h2_failure(&self, error: &h2::Error) {
        let kind = if error.is_reset() {
            "stream_reset"
        } else if error.is_go_away() {
            "goaway"
        } else if error.is_io() {
            "io"
        } else {
            "protocol"
        };
        if let Ok(mut failure) = self.h2_failure.lock() {
            *failure = Some((kind, error.reason().map(u32::from)));
        }
    }

    pub fn advance(&self, stage: CarrierStartupStage) {
        // Both TLS variants can run at once. A later poll must never move the trace backwards.
        self.stage.fetch_max(stage as u8, Ordering::Relaxed);
        #[cfg(feature = "pow-diagnostics")]
        if let Some(timing) = &self.diagnostic {
            timing.stage_started(stage);
        }
    }

    pub fn stage(&self) -> &'static str {
        use CarrierStartupStage::*;
        match self.stage.load(Ordering::Relaxed) {
            x if x == CertificatePrecheck as u8 => "certificate_precheck",
            x if x == TlsSetup as u8 => "tls_setup",
            x if x == TcpConnect as u8 => "tcp_connect",
            x if x == TlsHandshake as u8 => "tls_handshake",
            x if x == Http2Handshake as u8 => "http2_handshake",
            x if x == MasqueConnectIp as u8 => "masque_connect_ip",
            x if x == MasqueDataValidation as u8 => "masque_data_validation",
            x if x == WireGuardRelay as u8 => "wireguard_relay",
            x if x == WireGuardValidation as u8 => "wireguard_validation",
            _ => "ready",
        }
    }

    pub fn http_status(&self) -> u16 {
        self.http_status.load(Ordering::Relaxed)
    }

    #[cfg(feature = "pow-diagnostics")]
    pub(crate) fn for_diagnostic() -> Self {
        Self { diagnostic: Some(crate::pow_diagnostics::Timings::new()), ..Self::default() }
    }

    #[cfg(feature = "pow-diagnostics")]
    pub(crate) fn diagnostic_timings(&self) -> &crate::pow_diagnostics::Timings {
        self.diagnostic.as_ref().expect("diagnostic trace")
    }
}

fn advance_startup(trace: Option<&CarrierStartupTrace>, stage: CarrierStartupStage) {
    if let Some(trace) = trace {
        trace.advance(stage);
    }
}

// ---- TLS ClientHello fingerprint for MASQUE over HTTP/2 -----------------
//
// App setting. `Default` is the hello this core always sent and runs the
// exact old code path in `build_tls`. The other profiles only change the
// ClientHello shape; every one keeps ALPN h2 and the MASQUE client cert.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum TlsFingerprint {
    Default = 0,
    Chrome = 1,
    Firefox = 2,
    Safari = 3,
    Android = 4,
    Random = 5,
}

impl TlsFingerprint {
    pub fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "chrome" => Self::Chrome,
            "firefox" => Self::Firefox,
            "safari" | "ios" | "iphone" => Self::Safari,
            "android" | "okhttp" => Self::Android,
            "random" => Self::Random,
            _ => Self::Default,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::Default => "default",
            Self::Chrome => "chrome",
            Self::Firefox => "firefox",
            Self::Safari => "safari",
            Self::Android => "android",
            Self::Random => "random",
        }
    }

    fn from_index(index: u8) -> Self {
        match index {
            1 => Self::Chrome,
            2 => Self::Firefox,
            3 => Self::Safari,
            4 => Self::Android,
            5 => Self::Random,
            _ => Self::Default,
        }
    }
}

const RANDOM_FINGERPRINTS: [TlsFingerprint; 4] = [
    TlsFingerprint::Chrome,
    TlsFingerprint::Firefox,
    TlsFingerprint::Safari,
    TlsFingerprint::Android,
];
static TLS_FINGERPRINT: AtomicU8 = AtomicU8::new(0);
/// Profile named in the last fingerprint log line (255 = none yet).
static TLS_FINGERPRINT_LOGGED: AtomicU8 = AtomicU8::new(255);

pub fn set_tls_fingerprint(raw: &str) {
    TLS_FINGERPRINT.store(TlsFingerprint::parse(raw) as u8, Ordering::Release);
    TLS_FINGERPRINT_LOGGED.store(255, Ordering::Release);
}

pub fn tls_fingerprint() -> TlsFingerprint {
    TlsFingerprint::from_index(TLS_FINGERPRINT.load(Ordering::Acquire))
}

fn pick_fingerprint(setting: TlsFingerprint) -> TlsFingerprint {
    match setting {
        TlsFingerprint::Random => {
            use rand::Rng;
            RANDOM_FINGERPRINTS[rand::thread_rng().gen_range(0..RANDOM_FINGERPRINTS.len())]
        }
        other => other,
    }
}

/// One line per dial session: logged when the profile changes, and on every
/// pick when the setting is random.
fn note_fingerprint(setting: TlsFingerprint, used: TlsFingerprint, detail: &str) {
    let random = setting == TlsFingerprint::Random;
    let previous = TLS_FINGERPRINT_LOGGED.swap(used as u8, Ordering::AcqRel);
    if random || previous != used as u8 {
        let mut line = format!("MASQUE H2: TLS fingerprint {}", used.name());
        if random {
            line.push_str(" (random pick)");
        }
        if !detail.is_empty() {
            line.push_str(" [");
            line.push_str(detail);
            line.push(']');
        }
        crate::ffi::record_log(line);
    }
}

const CHROME_CIPHERS: &str = "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:\
ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-CHACHA20-POLY1305:\
ECDHE-RSA-CHACHA20-POLY1305:ECDHE-RSA-AES128-SHA:ECDHE-RSA-AES256-SHA:AES128-GCM-SHA256:\
AES256-GCM-SHA384:AES128-SHA:AES256-SHA";
const FIREFOX_CIPHERS: &str = "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:\
ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES256-GCM-SHA384:\
ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-AES256-SHA:ECDHE-ECDSA-AES128-SHA:ECDHE-RSA-AES128-SHA:\
ECDHE-RSA-AES256-SHA:AES128-GCM-SHA256:AES256-GCM-SHA384:AES128-SHA:AES256-SHA";
const SAFARI_CIPHERS: &str = "ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-ECDSA-AES128-GCM-SHA256:\
ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-RSA-AES128-GCM-SHA256:\
ECDHE-RSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES256-SHA:ECDHE-ECDSA-AES128-SHA:ECDHE-RSA-AES256-SHA:\
ECDHE-RSA-AES128-SHA:AES256-GCM-SHA384:AES128-GCM-SHA256:AES256-SHA:AES128-SHA";
/// OkHttp MODERN_TLS order (Conscrypt / BoringSSL on Android).
const ANDROID_CIPHERS: &str = CHROME_CIPHERS;

use boring::ssl::SslSignatureAlgorithm as Sig;
const CHROME_SIGALGS: [Sig; 8] = [
    Sig::ECDSA_SECP256R1_SHA256,
    Sig::RSA_PSS_RSAE_SHA256,
    Sig::RSA_PKCS1_SHA256,
    Sig::ECDSA_SECP384R1_SHA384,
    Sig::RSA_PSS_RSAE_SHA384,
    Sig::RSA_PKCS1_SHA384,
    Sig::RSA_PSS_RSAE_SHA512,
    Sig::RSA_PKCS1_SHA512,
];
const FIREFOX_SIGALGS: [Sig; 11] = [
    Sig::ECDSA_SECP256R1_SHA256,
    Sig::ECDSA_SECP384R1_SHA384,
    Sig::ECDSA_SECP521R1_SHA512,
    Sig::RSA_PSS_RSAE_SHA256,
    Sig::RSA_PSS_RSAE_SHA384,
    Sig::RSA_PSS_RSAE_SHA512,
    Sig::RSA_PKCS1_SHA256,
    Sig::RSA_PKCS1_SHA384,
    Sig::RSA_PKCS1_SHA512,
    Sig::ECDSA_SHA1,
    Sig::RSA_PKCS1_SHA1,
];
const SAFARI_SIGALGS: [Sig; 10] = [
    Sig::ECDSA_SECP256R1_SHA256,
    Sig::RSA_PSS_RSAE_SHA256,
    Sig::RSA_PKCS1_SHA256,
    Sig::ECDSA_SECP384R1_SHA384,
    Sig::ECDSA_SHA1,
    Sig::RSA_PSS_RSAE_SHA384,
    Sig::RSA_PKCS1_SHA384,
    Sig::RSA_PSS_RSAE_SHA512,
    Sig::RSA_PKCS1_SHA512,
    Sig::RSA_PKCS1_SHA1,
];

fn tls_err(error: boring::error::ErrorStack) -> AetherError {
    AetherError::Tls(error.to_string())
}

/// First group list this BoringSSL accepts (PQ lists are refused when the
/// build has no ML-KEM).
fn set_first_groups(
    builder: &mut boring::ssl::SslContextBuilder,
    lists: &[&'static str],
) -> Result<&'static str> {
    let mut last = String::new();
    for list in lists {
        match builder.set_curves_list(list) {
            Ok(()) => return Ok(list),
            Err(error) => last = error.to_string(),
        }
    }
    Err(AetherError::Tls(format!("no TLS group list accepted: {last}")))
}

/// Non-default ClientHello profiles. Returns a short note for the log line.
fn apply_fingerprint(
    builder: &mut boring::ssl::SslContextBuilder,
    profile: TlsFingerprint,
) -> Result<String> {
    match profile {
        TlsFingerprint::Chrome => {
            builder.set_grease_enabled(true);
            builder.set_permute_extensions(true);
            builder.set_cipher_list(CHROME_CIPHERS).map_err(tls_err)?;
            let groups = set_first_groups(
                builder,
                &["X25519MLKEM768:X25519:P-256:P-384", "X25519:P-256:P-384"],
            )?;
            builder.set_verify_algorithm_prefs(&CHROME_SIGALGS).map_err(tls_err)?;
            builder.enable_ocsp_stapling();
            builder.enable_signed_cert_timestamps();
            let pq = if groups.starts_with("X25519MLKEM768") {
                ""
            } else {
                ", no ML-KEM in this build"
            };
            Ok(format!("groups {groups}{pq}"))
        }
        TlsFingerprint::Firefox => {
            builder.set_grease_enabled(false);
            builder.set_permute_extensions(false);
            builder.set_cipher_list(FIREFOX_CIPHERS).map_err(tls_err)?;
            let groups = set_first_groups(builder, &["X25519:P-256:P-384:P-521"])?;
            builder.set_verify_algorithm_prefs(&FIREFOX_SIGALGS).map_err(tls_err)?;
            builder.enable_ocsp_stapling();
            Ok(format!("groups {groups}"))
        }
        TlsFingerprint::Safari => {
            builder.set_grease_enabled(true);
            builder.set_permute_extensions(false);
            builder.set_cipher_list(SAFARI_CIPHERS).map_err(tls_err)?;
            let groups = set_first_groups(builder, &["X25519:P-256:P-384:P-521"])?;
            builder.set_verify_algorithm_prefs(&SAFARI_SIGALGS).map_err(tls_err)?;
            builder.enable_ocsp_stapling();
            builder.enable_signed_cert_timestamps();
            Ok(format!("groups {groups}"))
        }
        TlsFingerprint::Android => {
            builder.set_grease_enabled(false);
            builder.set_permute_extensions(false);
            builder.set_cipher_list(ANDROID_CIPHERS).map_err(tls_err)?;
            let groups = set_first_groups(builder, &["X25519:P-256:P-384"])?;
            Ok(format!("groups {groups}"))
        }
        TlsFingerprint::Default | TlsFingerprint::Random => Ok(String::new()),
    }
}

// HTTP/2 flow-control windows for the single CONNECT-IP stream. The h2 crate
// defaults to 65,535 bytes for both the stream and the connection, which caps
// the whole tunnel's download at ~64 KB per round trip (~5 Mbps at 100 ms).
const H2_STREAM_WINDOW: u32 = 8 * 1024 * 1024;
const H2_CONNECTION_WINDOW: u32 = 16 * 1024 * 1024;
const H2_MAX_SEND_BUFFER: usize = 1024 * 1024;

// Smaller windows when the app turns "large HTTP/2 windows" off (less memory).
const H2_STREAM_WINDOW_SMALL: u32 = 1024 * 1024;
const H2_CONNECTION_WINDOW_SMALL: u32 = 4 * 1024 * 1024;
/// SO_SNDBUF / SO_RCVBUF asked for on the outer TCP socket when socket tuning is on.
const H2_SOCKET_BUFFER: u32 = 1024 * 1024;

fn env_flag(key: &str, default: bool) -> bool {
    match std::env::var(key) {
        Ok(v) => matches!(v.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes" | "on"),
        Err(_) => default,
    }
}

/// `AETHER_MASQUE_H2_LARGE_WINDOWS` (default on): 16 MB connection / 8 MB stream.
pub(crate) fn large_windows() -> bool {
    env_flag("AETHER_MASQUE_H2_LARGE_WINDOWS", true)
}

/// `AETHER_MASQUE_H2_SOCKET_TUNING` (default on): TCP_NODELAY + 1 MB socket buffers.
pub(crate) fn socket_tuning() -> bool {
    env_flag("AETHER_MASQUE_H2_SOCKET_TUNING", true)
}

/// `AETHER_MASQUE_H2_SPEED_PICK` (default on): race the top saved clean
/// addresses and keep the quickest instead of the first that answers.
pub(crate) fn speed_pick() -> bool {
    env_flag("AETHER_MASQUE_H2_SPEED_PICK", true)
}

fn pow_h2_window_limit() -> u32 {
    if !large_windows() { return H2_STREAM_WINDOW_SMALL; }
    match crate::sysprofile::tuning().mem_mb {
        Some(0..=1024) => 2 * 1024 * 1024,
        Some(1025..=3072) => 4 * 1024 * 1024,
        _ => H2_STREAM_WINDOW,
    }
}

fn h2_builder() -> h2::client::Builder {
    let (stream, connection) = if cfg!(feature = "pow") {
        let stream = pow_h2_window_limit();
        (stream, stream * 2)
    } else if large_windows() {
        (H2_STREAM_WINDOW, H2_CONNECTION_WINDOW)
    } else {
        (H2_STREAM_WINDOW_SMALL, H2_CONNECTION_WINDOW_SMALL)
    };
    let mut builder = h2::client::Builder::new();
    builder
        .initial_window_size(stream)
        .initial_connection_window_size(connection)
        .max_send_buffer_size(H2_MAX_SEND_BUFFER);
    if cfg!(feature = "pow") {
        builder.enable_push(false).max_header_list_size(64 * 1024);
    }
    builder
}

fn probe_builder() -> h2::client::Builder {
    let mut builder = h2_builder();
    if cfg!(feature = "pow") {
        builder.initial_window_size(64 * 1024).initial_connection_window_size(128 * 1024).max_send_buffer_size(64 * 1024);
    }
    builder
}

fn require_h2_alpn(selected: Option<&[u8]>) -> Result<()> {
    if selected == Some(b"h2".as_slice()) { Ok(()) }
    else { Err(AetherError::Tls("MASQUE requires negotiated ALPN h2".into())) }
}

struct AbortOnDrop<T = ()>(tokio::task::JoinHandle<T>);

impl<T> Drop for AbortOnDrop<T> {
    fn drop(&mut self) {
        self.0.abort();
    }
}

fn h2_keepalive_interval() -> Duration {
    let secs = std::env::var("AETHER_MASQUE_H2_KEEPALIVE_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|&v| v > 0)
        .unwrap_or(15);
    Duration::from_secs(secs)
}

fn h2_keepalive_timeout() -> Duration {
    let secs = std::env::var("AETHER_MASQUE_H2_KEEPALIVE_TIMEOUT_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|&v| v > 0)
        .unwrap_or(20);
    Duration::from_secs(secs)
}

pub async fn connect_tcp(peer: SocketAddr) -> Result<TcpStream> {
    let socket = if peer.is_ipv4() {
        TcpSocket::new_v4()
    } else {
        TcpSocket::new_v6()
    }
    .map_err(AetherError::Io)?;
    crate::platform::protect_socket(&socket).map_err(AetherError::Io)?;
    if socket_tuning() {
        // Best effort: the kernel may clamp these; failure is not fatal.
        let _ = socket.set_send_buffer_size(H2_SOCKET_BUFFER);
        let _ = socket.set_recv_buffer_size(H2_SOCKET_BUFFER);
        let _ = socket.set_nodelay(true);
        let _ = socket.set_keepalive(true);
    }
    // Bind unspecified so Android does not pick the VPN address (172.16.0.2)
    // as the source after the TUN interface is already up.
    let bind = if peer.is_ipv4() {
        "0.0.0.0:0".parse().unwrap()
    } else {
        "[::]:0".parse().unwrap()
    };
    socket.bind(bind).map_err(AetherError::Io)?;
    socket.connect(peer).await.map_err(AetherError::Io)
}

pub struct H2TunnelConfig {
    pub peer: SocketAddr,
    pub sni: String,
    pub authority: String,
    pub path: String,
    pub cert_pem: Vec<u8>,
    pub key_pem: Vec<u8>,
    pub local_ipv4: Ipv4Addr,
    pub quiet: bool,
    pub pin_endpoint: bool,
    pub expected_pins: Vec<Vec<u8>>,
}

pub fn enabled() -> bool {
    if H2_PREFERRED.load(Ordering::Acquire) || H2_FALLBACK.load(Ordering::Acquire) {
        return true;
    }
    match std::env::var("AETHER_MASQUE_HTTP2") {
        Ok(v) => {
            let v = v.trim().to_lowercase();
            v == "1" || v == "true" || v == "h2" || v == "yes" || v == "on"
        }
        Err(_) => false,
    }
}

pub fn set_preferred(enabled: bool) {
    H2_PREFERRED.store(enabled, Ordering::Release);
    H2_FALLBACK.store(false, Ordering::Release);
}

pub fn use_extended_connect(enabled: bool) {
    H2_EXTENDED.store(enabled, Ordering::Release);
}

fn extended_connect() -> bool {
    H2_EXTENDED.load(Ordering::Acquire)
}

pub fn enable_fallback() {
    H2_FALLBACK.store(true, Ordering::Release);
}

/// Undo [enable_fallback], leaving an explicit user choice alone.
///
/// The fallback used to be a one-way door: once an HTTP/3 scan came up empty the
/// flag stayed set for the life of the process, so every later reconnect went
/// straight to HTTP/2 and never asked UDP again. On a carrier that drops UDP/443
/// but leaves other UDP ports open that is the difference between connecting and
/// never connecting — the field log from Irancell showed nine minutes of HTTP/2
/// scanning after a single failed HTTP/3 pass, while plain WireGuard on the same
/// network worked immediately.
///
/// `H2_PREFERRED` is deliberately untouched: that is the user pinning HTTP/2 in
/// settings, not a fallback we chose for them.
pub fn clear_fallback() {
    H2_FALLBACK.store(false, Ordering::Release);
}

pub fn h2_peer_override() -> Option<SocketAddr> {
    std::env::var("AETHER_MASQUE_H2_PEER")
        .ok()
        .and_then(|value| value.trim().parse().ok())
}

pub fn h2_peer(quic_peer: SocketAddr) -> SocketAddr {
    h2_peer_override().unwrap_or(quic_peer)
}

fn log_or_debug(quiet: bool, msg: String) {
    if quiet {
        log::debug!("{msg}");
    } else {
        log::info!("{msg}");
    }
}

fn data_check_enabled_for(no_data_check: Option<&str>) -> bool {
    no_data_check.is_none()
}

fn data_check_enabled() -> bool {
    data_check_enabled_for(std::env::var("AETHER_MASQUE_NO_DATA_CHECK").ok().as_deref())
}

fn validation_timeout() -> Duration {
    let secs = std::env::var("AETHER_MASQUE_VALIDATE_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|&v| v > 0)
        .unwrap_or(10);
    Duration::from_secs(secs)
}

const DATA_PROBE_REQUIRED_SUCCESSES: u32 = 2;
/// The scan check (verify_h2) re-sends its DNS probe this often while no answer
/// came, so one lost probe does not hold a gateway for the whole verify timeout.
const DATA_PROBE_RESEND: Duration = Duration::from_millis(700);

fn build_tls(cfg: &H2TunnelConfig, web_pki: bool) -> Result<boring::ssl::ConnectConfiguration> {
    let setting = tls_fingerprint();
    let profile = pick_fingerprint(setting);
    let mut builder =
        SslConnector::builder(SslMethod::tls()).map_err(|e| AetherError::Tls(e.to_string()))?;

    builder
        .set_min_proto_version(Some(SslVersion::TLS1_2))
        .map_err(|e| AetherError::Tls(e.to_string()))?;
    builder
        .set_max_proto_version(Some(SslVersion::TLS1_3))
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    let fingerprint_detail = if profile == TlsFingerprint::Default {
        // Unchanged default hello (the one this core always sent).
        builder.set_grease_enabled(true);
        // Chrome's TLS 1.2 selection, the fingerprint PattNG sends on MASQUE.
        builder
            .set_cipher_list("ALL:!aPSK:!ECDSA+SHA1:!3DES")
            .map_err(|e| AetherError::Tls(e.to_string()))?;

        let groups = std::env::var("AETHER_TLS_GROUPS").ok();
        let groups = groups
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(CHROME_GROUPS);
        builder
            .set_curves_list(groups)
            .map_err(|e| AetherError::Tls(e.to_string()))?;
        format!("groups {groups}")
    } else {
        apply_fingerprint(&mut builder, profile)?
    };

    builder
        .set_alpn_protos(H2_ALPN)
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    let cert = X509::from_pem(&cfg.cert_pem).map_err(|e| AetherError::Tls(e.to_string()))?;
    let key =
        PKey::private_key_from_pem(&cfg.key_pem).map_err(|e| AetherError::Tls(e.to_string()))?;
    builder
        .set_certificate(&cert)
        .map_err(|e| AetherError::Tls(e.to_string()))?;
    builder
        .set_private_key(&key)
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    let pin_refs: Vec<&[u8]> = cfg.expected_pins.iter().map(|p| p.as_slice()).collect();
    if web_pki {
        tls::install_web_pki(&mut builder)?;
    } else {
        tls::install_verification(&mut builder, cfg.pin_endpoint, &pin_refs)?;
    }

    let connector = builder.build();
    let mut config = connector
        .configure()
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    let use_pin_verification = !web_pki && cfg.pin_endpoint && !cfg.expected_pins.is_empty();
    config.set_verify_hostname(!use_pin_verification);
    config.set_use_server_name_indication(true);

    note_fingerprint(setting, profile, &fingerprint_detail);
    Ok(config)
}

/// PattNG's HTTP/2 carrier: a plain CONNECT to `authority:443` with
/// `cf-connect-proto`, not an extended CONNECT. Extended CONNECT (`:protocol`)
/// is what the public edge answers 400 to. The h2 crate omits `:scheme` and
/// `:path` for this shape, which is what that carrier sends.
fn authority_host(cfg: &H2TunnelConfig) -> String {
    let host = cfg.authority.trim();
    if host.contains(':') {
        host.to_string()
    } else {
        format!("{host}:443")
    }
}

fn build_connect_request(cfg: &H2TunnelConfig) -> Result<http::Request<()>> {
    build_connect_request_shape(cfg, extended_connect())
}

fn build_connect_request_shape(cfg: &H2TunnelConfig, extended: bool) -> Result<http::Request<()>> {
    let authority = authority_host(cfg);
    if !extended {
        let uri = format!("https://{authority}");
        return http::Request::builder()
            .method(Method::CONNECT)
            .uri(uri)
            .header("cf-connect-proto", consts::CF_CONNECT_PROTOCOL)
            .header("pq-enabled", "false")
            .header("user-agent", "")
            .body(())
            .map_err(|e| AetherError::Masque(format!("build request: {e}")));
    }
    let host = cfg.authority.trim().trim_end_matches(":443");
    let path = if cfg.path.starts_with('/') {
        cfg.path.clone()
    } else {
        format!("/{}", cfg.path)
    };
    let uri = format!("https://{host}{path}");
    let mut request = http::Request::builder()
        .method(Method::CONNECT)
        .uri(uri)
        .header("capsule-protocol", "?1")
        .header("user-agent", "")
        .body(())
        .map_err(|e| AetherError::Masque(format!("build request: {e}")))?;
    request
        .extensions_mut()
        .insert(h2::ext::Protocol::from_static(consts::CF_CONNECT_PROTOCOL));
    Ok(request)
}

/// Test-only accessor for [`build_connect_request`].
///
/// The header shape is the entire fix for the `status 400` failures, so it is
/// asserted from `main.rs`'s test module rather than left uncovered.
#[doc(hidden)]
pub fn connect_request_for_test(cfg: &H2TunnelConfig) -> Result<http::Request<()>> {
    build_connect_request(cfg)
}

/// Irancell completes a fragmented ClientHello and rejects ECH. MCI completes a
/// whole ClientHello for www.cloudflare.com and drops the fragmented one. Race
/// both, and do not require ECH.
async fn connect_tls(
    cfg: &H2TunnelConfig,
    trace: Option<&CarrierStartupTrace>,
) -> Result<tokio_boring::SslStream<FragmentingStream<TcpStream>>> {
    #[cfg(feature = "pow-diagnostics")]
    if trace.is_some_and(|trace| trace.diagnostic.is_some()) {
        return connect_tls_once(cfg, FragmentConfig::disabled(), trace).await;
    }
    let fragmented = FragmentConfig::from_env();
    if !fragmented.enabled {
        return connect_tls_once(cfg, FragmentConfig::disabled(), trace).await;
    }
    let plain = connect_tls_once(cfg, FragmentConfig::disabled(), trace);
    let split = connect_tls_once(cfg, fragmented, trace);
    tokio::pin!(plain);
    tokio::pin!(split);
    let mut plain_err: Option<AetherError> = None;
    let mut split_err: Option<AetherError> = None;
    loop {
        tokio::select! {
            biased;
            result = &mut plain, if plain_err.is_none() => match result {
                Ok(tls) => return Ok(tls),
                Err(error) => plain_err = Some(error),
            },
            result = &mut split, if split_err.is_none() => match result {
                Ok(tls) => return Ok(tls),
                Err(error) => split_err = Some(error),
            },
            else => break,
        }
    }
    Err(plain_err.or(split_err).unwrap_or_else(|| {
        AetherError::Tls("h2 tls handshake: no attempt".into())
    }))
}

async fn connect_tls_once(
    cfg: &H2TunnelConfig,
    fragment: FragmentConfig,
    trace: Option<&CarrierStartupTrace>,
) -> Result<tokio_boring::SslStream<FragmentingStream<TcpStream>>> {
    advance_startup(trace, CarrierStartupStage::TlsSetup);
    #[cfg(feature = "pow-diagnostics")]
    let web_pki = trace.is_some_and(|trace| trace.diagnostic.is_some());
    #[cfg(not(feature = "pow-diagnostics"))]
    let web_pki = false;
    let tls_config = build_tls(cfg, web_pki || trace.is_some_and(|t| t.verify_hostname))?;
    advance_startup(trace, CarrierStartupStage::TcpConnect);
    let tcp = connect_tcp(cfg.peer).await?;
    let _ = tcp.set_nodelay(socket_tuning());
    let stream = FragmentingStream::new(tcp, fragment);
    advance_startup(trace, CarrierStartupStage::TlsHandshake);
    match tokio::time::timeout(
        Duration::from_secs(8),
        tokio_boring::connect(tls_config, &cfg.sni, stream),
    )
    .await
    {
        Ok(Ok(tls)) => {
            #[cfg(feature = "pow-diagnostics")]
            if let Some(timing) = trace.and_then(|trace| trace.diagnostic.as_ref()) {
                timing.tls_verified();
            }
            if cfg!(feature = "pow") { require_h2_alpn(tls.ssl().selected_alpn_protocol())?; }
            Ok(tls)
        },
        Ok(Err(error)) => Err(AetherError::Tls(format!("h2 tls handshake: {error}"))),
        Err(_) => Err(AetherError::Tls(format!(
            "h2 tls handshake with {} timed out{}",
            cfg.peer,
            if fragment.enabled { " (fragmented)" } else { "" }
        ))),
    }
}

async fn response_snippet(response: &mut http::Response<h2::RecvStream>) -> String {
    let body = response.body_mut();
    let chunk = match tokio::time::timeout(Duration::from_millis(700), body.data()).await {
        Ok(Some(Ok(bytes))) => bytes,
        _ => return String::new(),
    };
    let text: String = chunk
        .iter()
        .take(96)
        .map(|byte| {
            let c = *byte as char;
            if c.is_ascii_graphic() || c == ' ' {
                c
            } else {
                ' '
            }
        })
        .collect();
    let _ = body.flow_control().release_capacity(chunk.len());
    text.trim().to_string()
}

pub async fn verify_h2(cfg: &H2TunnelConfig, timeout: Duration) -> Result<Duration> {
    verify_h2_shape(cfg, timeout, false).await
}

pub async fn verify_h2_extended(cfg: &H2TunnelConfig, timeout: Duration) -> Result<Duration> {
    verify_h2_shape(cfg, timeout, true).await
}

async fn verify_h2_shape(
    cfg: &H2TunnelConfig,
    timeout: Duration,
    extended: bool,
) -> Result<Duration> {
    let start = Instant::now();
    let data_check = data_check_enabled();

    let attempt = async {
        let tls = connect_tls(cfg, None).await?;
        #[cfg(feature = "pow")]
        let tls = tokio::io::BufWriter::with_capacity(32 * 1024, tls);
        let builder = probe_builder();
        let (h2, connection) = builder.handshake(tls)
            .await
            .map_err(|e| AetherError::Masque(format!("h2 handshake: {e}")))?;
        let driver = AbortOnDrop(tokio::spawn(async move {
            let _ = connection.await;
        }));
        let mut h2 = h2
            .ready()
            .await
            .map_err(|e| AetherError::Masque(format!("h2 ready: {e}")))?;
        let req = build_connect_request_shape(cfg, extended)?;
        let (resp_fut, mut send_stream) = h2
            .send_request(req, false)
            .map_err(|e| AetherError::Masque(format!("send_request: {e}")))?;
        let mut response = resp_fut
            .await
            .map_err(|e| AetherError::Masque(format!("await response: {e}")))?;
        let status = response.status();
        if !status.is_success() {
            let detail = response_snippet(&mut response).await;
            driver.0.abort();
            return Err(AetherError::Masque(format!(
                "h2 connect-ip status {} {detail}",
                status.as_u16()
            )));
        }

        if !data_check {
            driver.0.abort();
            return Ok(());
        }

        let mut recv_body = response.into_body();
        let mut capsules = CapsuleParser::new();
        let probe = masque::build_dns_probe_packet(cfg.local_ipv4);
        let framed = masque::encode_datagram_capsule(&probe);
        if let Err(e) = send_capsule(&mut send_stream, Bytes::from(framed)).await {
            driver.0.abort();
            return Err(e);
        }

        let mut probe_successes: u32 = 0;
        let mut resend = tokio::time::interval(DATA_PROBE_RESEND);
        resend.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        resend.tick().await;

        loop {
            tokio::select! {
                biased;

                data = futures::future::poll_fn(|cx| recv_body.poll_data(cx)) => {
                    match data {
                        Some(Ok(chunk)) => {
                            let _ = recv_body.flow_control().release_capacity(chunk.len());
                            capsules.push(&chunk);
                            loop {
                                match capsules.next() {
                                    Ok(Some(Capsule::Datagram(payload))) if masque::strip_datagram_context_ref(&payload).is_some() => {
                                        probe_successes += 1;
                                        if probe_successes >= DATA_PROBE_REQUIRED_SUCCESSES {
                                            driver.0.abort();
                                            return Ok(());
                                        }
                                        let framed = masque::encode_datagram_capsule(&probe);
                                        if let Err(e) =
                                            send_capsule(&mut send_stream, Bytes::from(framed)).await
                                        {
                                            driver.0.abort();
                                            return Err(e);
                                        }
                                        resend.reset();
                                    }
                                    Ok(Some(_)) => continue,
                                    Ok(None) => break,
                                    Err(e) => return Err(e),
                                }
                            }
                        }
                        Some(Err(e)) => {
                            driver.0.abort();
                            return Err(AetherError::Masque(format!("h2 body: {e}")));
                        }
                        None => {
                            driver.0.abort();
                            return Err(AetherError::Masque("h2 stream closed before data".into()));
                        }
                    }
                }

                _ = resend.tick() => {
                    let framed = masque::encode_datagram_capsule(&probe);
                    if let Err(e) = send_capsule(&mut send_stream, Bytes::from(framed)).await {
                        driver.0.abort();
                        return Err(e);
                    }
                }
            }
        }
    };

    match tokio::time::timeout(timeout, attempt).await {
        Ok(Ok(())) => Ok(start.elapsed()),
        Ok(Err(e)) => Err(e),
        Err(_) => Err(AetherError::Other("h2 verify timeout".into())),
    }
}

pub async fn run(
    cfg: H2TunnelConfig,
    internals: Internals,
    addr_tx: Option<mpsc::Sender<AssignedAddr>>,
    ready_tx: Option<oneshot::Sender<()>>,
) -> Result<()> {
    run_with_readiness(cfg, internals, addr_tx, ready_tx, true, None).await
}

pub(crate) async fn run_with_readiness(
    cfg: H2TunnelConfig,
    internals: Internals,
    addr_tx: Option<mpsc::Sender<AssignedAddr>>,
    ready_tx: Option<oneshot::Sender<()>>,
    publish_ready: bool,
    trace: Option<&CarrierStartupTrace>,
) -> Result<()> {
    let (outbound_rx, inbound_tx, mut ctrl_rx) = internals.into_parts();
    let quiet = cfg.quiet;
    let data_check = data_check_enabled();
    let probe_packet = masque::build_dns_probe_packet(cfg.local_ipv4);
    let mut ready_tx = ready_tx;
    let mut ready_fired = false;
    let mut validate_successes: u32 = 0;

    log_or_debug(quiet, format!("[h2] connecting tcp to {}", cfg.peer));
    let tls = connect_tls(&cfg, trace).await?;
    log_or_debug(
        quiet,
        format!(
            "[h2] tls established; alpn={}",
            String::from_utf8_lossy(tls.ssl().selected_alpn_protocol().unwrap_or(b""))
        ),
    );

    advance_startup(trace, CarrierStartupStage::Http2Handshake);
    #[cfg(feature = "pow")]
    let tls = tokio::io::BufWriter::with_capacity(32 * 1024, tls);
    let builder = h2_builder();
    let (h2, mut connection) = builder.handshake(tls)
        .await
        .map_err(|e| AetherError::Masque(format!("h2 handshake: {e}")))?;

    let mut ping_pong = connection
        .ping_pong()
        .ok_or_else(|| AetherError::Masque("h2 connection does not support ping".into()))?;

    let (window_tx, window_rx) = tokio::sync::watch::channel(None);
    let (driver_done_tx, mut driver_done) = oneshot::channel();
    let driver_handle = tokio::spawn(async move {
        let result = crate::h2_transport::drive(connection, window_rx).await;
        let _ = driver_done_tx.send(result);
    });
    let _driver_guard = AbortOnDrop(driver_handle);

    let mut h2 = h2
        .ready()
        .await
        .map_err(|e| AetherError::Masque(format!("h2 ready: {e}")))?;

    advance_startup(trace, CarrierStartupStage::MasqueConnectIp);
    let req = build_connect_request(&cfg)?;

    let (resp_fut, mut send_stream) = h2.send_request(req, false).map_err(|error| {
        if let Some(trace) = trace {
            trace.record_h2_failure(&error);
        }
        AetherError::Masque(format!("send_request: {error}"))
    })?;
    log_or_debug(
        quiet,
        format!("[h2] connect-ip request sent to {}", cfg.authority),
    );

    let response = resp_fut.await.map_err(|error| {
        if let Some(trace) = trace {
            trace.record_h2_failure(&error);
        }
        AetherError::Masque(format!("await response: {error}"))
    })?;
    let status = response.status();
    if let Some(trace) = trace {
        trace.http_status.store(status.as_u16(), Ordering::Relaxed);
        #[cfg(feature = "pow-diagnostics")]
        if let Some(timing) = &trace.diagnostic {
            timing.connect_response();
        }
    }
    log_or_debug(
        quiet,
        format!("[h2] connect-ip status: {}", status.as_u16()),
    );
    if !status.is_success() {
        return Err(AetherError::H2ConnectRejected(status.as_u16()));
    }
    if cfg!(feature = "pow") && response.headers().get("capsule-protocol").is_some_and(|v| v.as_bytes() == b"?0") {
        return Err(AetherError::Masque("edge rejected Capsule protocol".into()));
    }
    advance_startup(trace, CarrierStartupStage::MasqueDataValidation);
    let recv_body = response.into_body();

    let mut validate_deadline: Option<Instant> = None;
    if data_check {
        let framed = masque::encode_datagram_capsule(&probe_packet);
        if let Err(e) = send_capsule(&mut send_stream, Bytes::from(framed)).await {
            log::debug!("[h2] initial data-plane probe: {e}");
        }
        validate_deadline = Some(Instant::now() + validation_timeout());
        log_or_debug(
            quiet,
            "[h2] validating data-plane (end-to-end probe) before exposing socks5".to_string(),
        );
    } else if !ready_fired {
        ready_fired = true;
        if publish_ready {
            crate::ffi::mark_ready();
        }
        if let Some(tx) = ready_tx.take() {
            let _ = tx.send(());
        }
    }

    let mut probe_interval = tokio::time::interval(Duration::from_millis(700));
    probe_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    let keepalive_period = h2_keepalive_interval();
    let first_ping = if cfg!(feature = "pow") { tokio::time::Instant::now() + keepalive_period } else { tokio::time::Instant::now() };
    let mut keepalive_interval = tokio::time::interval_at(first_ping, keepalive_period);
    keepalive_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut awaiting_pong = false;
    let mut pong_deadline: Option<Instant> = None;
    let keepalive_timeout = h2_keepalive_timeout();

    // Sending lives in its own task. Waiting for HTTP/2 send window used to
    // happen inside a select arm, which froze the receive side for as long as
    // the upload was window-limited, so an upload stalled the download.
    let (send_cmd_tx, send_cmd_rx) = mpsc::channel::<SendCmd>(SEND_CMD_QUEUE);
    let (sender_done_tx, mut sender_done) = oneshot::channel::<Result<()>>();
    let collect_stats = !publish_ready && (cfg.pin_endpoint || trace.is_some());
    let send_stats = collect_stats.then(|| Arc::new(CarrierSendStats::default()));
    let sender_stats = send_stats.clone();
    let sender_handle = tokio::spawn(async move {
        let result = sender_loop(send_stream, outbound_rx, send_cmd_rx, sender_stats.as_deref()).await;
        let _ = sender_done_tx.send(result);
    });
    let _sender_guard = AbortOnDrop(sender_handle);

    // The receive worker may await the bounded netstack queue without holding
    // the controller or upload path hostage. All workers are aborted on exit.
    let receive_stats = std::sync::Arc::new(crate::h2_receive::ReceiveStats::default());
    let worker_stats = receive_stats.clone();
    let (validation_tx, mut validation_rx) = tokio::sync::watch::channel(0u32);
    let mut validation_open = true;
    let (receiver_done_tx, mut receiver_done) = oneshot::channel::<Result<()>>();
    let receiver_handle = tokio::spawn(async move {
        let mut capsules = CapsuleParser::new();
        let result = crate::h2_receive::forward(
            recv_body,
            inbound_tx,
            move |chunk| {
                capsules.push(chunk);
                decode_capsules(&mut capsules, &addr_tx)
            },
            validation_tx,
            DATA_PROBE_REQUIRED_SUCCESSES,
            worker_stats,
        ).await.map_err(AetherError::Masque);
        let _ = receiver_done_tx.send(result);
    });
    let _receiver_guard = AbortOnDrop(receiver_handle);
    let mut stats_interval = tokio::time::interval(Duration::from_secs(5));
    stats_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut reported_bytes = 0;
    let mut last_ping = Instant::now();
    let mut last_received = 0;
    let mut last_delivered = 0;
    let mut pow_ping_deferred = false;
    let max_window = pow_h2_window_limit();
    // Keep the existing fast-start window; shrink only after a real traffic/RTT sample.
    let mut window_tuner = crate::h2_transport::WindowTuner::new(max_window, max_window);
    let mut sample_started = Instant::now();
    let mut sample_received = 0;
    let mut sample_waits = 0;
    let mut ping_started = Instant::now();

    loop {
        if data_check && !ready_fired {
            if let Some(dl) = validate_deadline {
                if Instant::now() >= dl {
                    log::warn!(
                        "[h2] data-plane validation timed out; edge accepts control but drops traffic"
                    );
                    close_sender(&send_cmd_tx, &mut sender_done).await;
                    return Err(AetherError::Masque(
                        "h2 data-plane validation timeout (handshake ok, no traffic)".into(),
                    ));
                }
            }
        }

        if let Some(dl) = pong_deadline {
            if Instant::now() >= dl {
                let message = format!(
                    "HTTP/2 keepalive PONG missed after {keepalive_timeout:?}"
                );
                log::warn!("[h2] {message}");
                crate::ffi::record_log(&message);
                // This edge accepted the session and then stopped answering.
                // Drop it so the caller scans another outer leg.
                close_sender(&send_cmd_tx, &mut sender_done).await;
                return Err(AetherError::Masque(format!(
                    "h2 keepalive PONG missed after {keepalive_timeout:?}"
                )));
            }
        }

        // Not `biased`: every arm gets a fair turn, so a steady stream of
        // outbound packets (or ACKs) can no longer starve the receive arm.
        tokio::select! {
            _ = stats_interval.tick(), if collect_stats => {
                let stats = send_stats.as_ref().expect("carrier counter");
                let bytes = stats.bytes.load(Ordering::Relaxed);
                let received = receive_stats.released_bytes.load(Ordering::Relaxed);
                let transferred = bytes.saturating_add(received);
                if transferred.saturating_sub(reported_bytes) >= 64 * 1024 {
                    reported_bytes = transferred;
                    crate::app::h3_diagnostic(format!(
                        "{} carrier H2 tx_bytes={} writes={} capacity_waits={} capacity_wait_ms={} rx_bytes={} rx_queue_waits={}",
                        cfg.peer, bytes, stats.writes.load(Ordering::Relaxed),
                        stats.waits.load(Ordering::Relaxed), stats.wait_micros.load(Ordering::Relaxed) / 1000,
                        received, receive_stats.queue_waits.load(Ordering::Relaxed),
                    ));
                }
            }

            _ = keepalive_interval.tick(), if ready_fired && !awaiting_pong => {
                if cfg!(feature = "pow") {
                    let delivered = receive_stats.delivered_packets.load(Ordering::Relaxed);
                    let received = receive_stats.released_bytes.load(Ordering::Relaxed);
                    let payload = if delivered != last_delivered {
                        received.saturating_sub(last_received).max(1)
                    } else {
                        0
                    };
                    last_delivered = delivered;
                    last_received = received;
                    if !crate::h2_transport::pow_needs_ping(payload, pow_ping_deferred) {
                        pow_ping_deferred = true;
                        continue;
                    }
                    pow_ping_deferred = false;
                } else if crate::wireguard::DIRECT_CORE {
                    let received = receive_stats.released_bytes.load(Ordering::Relaxed);
                    let idle = crate::wireguard::DIRECT_IDLE.load(Ordering::Relaxed);
                    let recently_active = received != last_received;
                    last_received = received;
                    if recently_active || (idle && last_ping.elapsed() < Duration::from_secs(60)) {
                        continue;
                    }
                    last_ping = Instant::now();
                }
                match ping_pong.send_ping(h2::Ping::opaque()) {
                    Ok(()) => {
                        ping_started = Instant::now();
                        awaiting_pong = true;
                        pong_deadline = Some(Instant::now() + keepalive_timeout);
                        log::debug!("[h2] keepalive ping sent");
                    }
                    Err(e) => {
                        if cfg!(feature = "pow") { return Err(AetherError::Masque(format!("h2 keepalive ping send failed: {e}"))); }
                        log::debug!("[h2] keepalive ping send failed: {e}");
                    },
                }
            }

            pong = tokio::time::timeout_at(
                tokio::time::Instant::from_std(pong_deadline.unwrap_or_else(Instant::now)),
                std::future::poll_fn(|cx| ping_pong.poll_pong(cx)),
            ), if awaiting_pong => {
                match pong {
                    Err(_) => continue, // Re-enter the deadline/error handling even on an otherwise idle link.
                    Ok(Ok(_)) => {
                        awaiting_pong = false;
                        pong_deadline = None;
                        if cfg!(feature = "pow") {
                            let received = receive_stats.released_bytes.load(Ordering::Relaxed);
                            let waits = receive_stats.queue_waits.load(Ordering::Relaxed);
                            if let Some(window) = window_tuner.sample(received.saturating_sub(sample_received), sample_started.elapsed(), ping_started.elapsed(), waits != sample_waits) {
                                window_tx.send_replace(Some(window));
                            }
                            sample_started = Instant::now();
                            sample_received = received;
                            sample_waits = waits;
                        }
                        log::debug!("[h2] keepalive pong received");
                    }
                    Ok(Err(e)) => {
                        let message = format!("HTTP/2 keepalive PONG failed: {e}");
                        log::warn!("[h2] {message}");
                        crate::ffi::record_log(&message);
                        close_sender(&send_cmd_tx, &mut sender_done).await;
                        return Err(AetherError::Masque(format!(
                            "h2 keepalive PONG failed: {e}"
                        )));
                    }
                }
            }

            _ = probe_interval.tick(), if data_check && !ready_fired => {
                let framed = masque::encode_datagram_capsule(&probe_packet);
                if let Err(e) = send_cmd_tx.try_send(SendCmd::Capsule(Bytes::from(framed))) {
                    log::trace!("[h2] data-plane probe resend: {e}");
                }
            }

            ctrl = ctrl_rx.recv() => {
                match ctrl {
                    Some(Control::Close) | None => {
                        close_sender(&send_cmd_tx, &mut sender_done).await;
                        // Let h2 flush the queued END_STREAM/RST and close its transport.
                        drop(h2);
                        drop(ping_pong);
                        _sender_guard.0.abort();
                        _receiver_guard.0.abort();
                        let _ = tokio::time::timeout(Duration::from_millis(300), &mut driver_done).await;
                        log_or_debug(quiet, "[h2] closing tunnel".to_string());
                        return Ok(());
                    }
                    Some(Control::Migrate) => {}
                }
            }

            done = &mut driver_done => {
                return Err(AetherError::Masque(match done {
                    Ok(Err(e)) => format!("h2 connection ended: {e}"),
                    Ok(Ok(())) => "h2 connection closed".into(),
                    Err(_) => "h2 connection driver stopped".into(),
                }));
            }

            done = &mut sender_done => {
                return match done {
                    Ok(Ok(())) => Ok(()),
                    Ok(Err(e)) => {
                        log::debug!("[h2] send: {e}");
                        Err(e)
                    }
                    Err(_) => Err(AetherError::Masque("h2 sender stopped".into())),
                };
            }

            done = &mut receiver_done => {
                return match done {
                    Ok(result) => result,
                    Err(_) => Err(AetherError::Masque("h2 receiver stopped".into())),
                };
            }

            changed = validation_rx.changed(), if data_check && !ready_fired && validation_open => {
                if changed.is_err() {
                    validation_open = false;
                    continue;
                }
                if !ready_fired {
                    validate_successes = *validation_rx.borrow_and_update();
                    log::debug!(
                        "[h2] data-plane round-trip {}/{} confirmed",
                        validate_successes, DATA_PROBE_REQUIRED_SUCCESSES
                    );
                    if validate_successes >= DATA_PROBE_REQUIRED_SUCCESSES {
                        ready_fired = true;
                        validate_deadline = None;
                        if cfg!(feature = "pow") {
                            last_delivered = receive_stats.delivered_packets.load(Ordering::Relaxed);
                            last_received = receive_stats.released_bytes.load(Ordering::Relaxed);
                            keepalive_interval.reset_after(keepalive_period);
                        }
                        if publish_ready {
                            crate::ffi::mark_ready();
                        }
                        if let Some(tx) = ready_tx.take() {
                            let _ = tx.send(());
                        }
                        log_or_debug(quiet, "[h2] tunnel validated (end-to-end data confirmed); exposing socks5".to_string());
                    } else {
                        let framed = masque::encode_datagram_capsule(&probe_packet);
                        if let Err(e) = send_cmd_tx.try_send(SendCmd::Capsule(Bytes::from(framed))) {
                            log::trace!("[h2] follow-up data-plane probe: {e}");
                        }
                    }
                }
            }
        }
    }
}

/// Packets/chunks handled per wake-up in each direction (same as quic.rs).
const PACKET_BATCH: usize = 32;
/// Upper bound for one coalesced DATA write. Capsules are a byte stream, so
/// several datagram capsules can share one send; staying at one default frame
/// keeps the capacity wait bounded even if the peer's window is small.
const SEND_COALESCE_BYTES: usize = 16 * 1024;
const SEND_CMD_QUEUE: usize = 64;

enum SendCmd {
    Capsule(Bytes),
    Close,
}

#[derive(Default)]
struct CarrierSendStats {
    bytes: AtomicU64,
    writes: AtomicU64,
    waits: AtomicU64,
    wait_micros: AtomicU64,
}

/// Owns the HTTP/2 send half: device packets (batched) and control capsules.
/// Ends the stream on Close or when the device side goes away.
async fn sender_loop(
    mut send_stream: h2::SendStream<Bytes>,
    mut outbound_rx: mpsc::Receiver<Vec<u8>>,
    mut cmd_rx: mpsc::Receiver<SendCmd>,
    stats: Option<&CarrierSendStats>,
) -> Result<()> {
    let mut cmd_open = true;
    loop {
        tokio::select! {
            cmd = cmd_rx.recv(), if cmd_open => {
                match cmd {
                    Some(SendCmd::Capsule(data)) => {
                        if let Err(e) = send_capsule_profiled(&mut send_stream, data, stats).await {
                            log::trace!("[h2] control capsule: {e}");
                        }
                    }
                    Some(SendCmd::Close) => {
                        let _ = send_stream.send_data(Bytes::new(), true);
                        return Ok(());
                    }
                    None => cmd_open = false,
                }
            }

            pkt = outbound_rx.recv() => {
                let first = match pkt {
                    Some(p) => p,
                    None => {
                        let _ = send_stream.send_data(Bytes::new(), true);
                        return Ok(());
                    }
                };
                let mut group: Vec<u8> = masque::encode_datagram_capsule(&first);
                for _ in 1..PACKET_BATCH {
                    let more = match outbound_rx.try_recv() {
                        Ok(p) => p,
                        Err(_) => break,
                    };
                    let framed = masque::encode_datagram_capsule(&more);
                    if group.len() + framed.len() > SEND_COALESCE_BYTES {
                        send_capsule_profiled(&mut send_stream, Bytes::from(std::mem::take(&mut group)), stats).await?;
                    }
                    group.extend_from_slice(&framed);
                }
                send_capsule_profiled(&mut send_stream, Bytes::from(group), stats).await?;
            }
        }
    }
}

/// Ask the sender to end the stream and give it a moment to do so.
async fn close_sender(
    send_cmd_tx: &mpsc::Sender<SendCmd>,
    sender_done: &mut oneshot::Receiver<Result<()>>,
) {
    if send_cmd_tx.try_send(SendCmd::Close).is_ok() {
        let _ = tokio::time::timeout(Duration::from_millis(300), sender_done).await;
    }
}

async fn send_capsule(send: &mut h2::SendStream<Bytes>, data: Bytes) -> Result<()> {
    send_capsule_profiled(send, data, None).await
}

async fn send_capsule_profiled(
    send: &mut h2::SendStream<Bytes>,
    mut data: Bytes,
    stats: Option<&CarrierSendStats>,
) -> Result<()> {
    let len = data.len();
    if len == 0 {
        return Ok(());
    }

    send.reserve_capacity(len);
    while !data.is_empty() {
        if send.capacity() == 0 {
            let wait_started = stats.map(|_| Instant::now());
            loop {
                match futures::future::poll_fn(|cx| send.poll_capacity(cx)).await {
                    Some(Ok(cap)) if cap > 0 => break,
                    Some(Ok(_)) => continue,
                    Some(Err(e)) => return Err(AetherError::Masque(format!("h2 capacity: {e}"))),
                    None => return Err(AetherError::Masque("h2 stream closed".into())),
                }
            }
            if let (Some(stats), Some(started)) = (stats, wait_started) {
                stats.waits.fetch_add(1, Ordering::Relaxed);
                stats.wait_micros.fetch_add(started.elapsed().as_micros() as u64, Ordering::Relaxed);
            }
        }
        // Capsules span DATA frames: consume every usable byte of the peer window.
        let n = send.capacity().min(data.len());
        send.send_data(data.split_to(n), false)
            .map_err(|e| AetherError::Masque(format!("h2 send_data: {e}")))?;
        if let Some(stats) = stats {
            stats.bytes.fetch_add(n as u64, Ordering::Relaxed);
            stats.writes.fetch_add(1, Ordering::Relaxed);
        }
    }
    Ok(())
}

fn decode_capsules(
    capsules: &mut CapsuleParser,
    addr_tx: &Option<mpsc::Sender<AssignedAddr>>,
) -> std::result::Result<Vec<Vec<u8>>, String> {
    let mut packets = Vec::new();
    loop {
        match capsules.next() {
            Ok(Some(Capsule::Datagram(payload))) => {
                let pkt = match masque::strip_datagram_context_ref(&payload) {
                    Some(inner) => inner,
                    None => {
                        log::trace!("[h2] discarding a datagram that is not an ip packet");
                        continue;
                    }
                };
                packets.push(pkt.to_vec());
            }
            Ok(Some(Capsule::AddressAssign(addrs))) => {
                for a in addrs {
                    if let Some(ip) = bytes_to_ip(a.ip_version, &a.address) {
                        log::info!("[h2] edge assigned {}/{}", ip, a.prefix_len);
                        if let Some(tx) = addr_tx {
                            let _ = tx.try_send(AssignedAddr {
                                ip,
                                prefix: a.prefix_len,
                            });
                        }
                    }
                }
            }
            Ok(Some(Capsule::RouteAdvertisement(routes))) => {
                log::info!("[h2] received {} route advertisements", routes.len());
            }
            Ok(Some(_)) => {}
            Ok(None) => break,
            Err(e) => {
                return Err(format!("h2 capsule parse: {e}"));
            }
        }
    }
    Ok(packets)
}

fn bytes_to_ip(version: u8, bytes: &[u8]) -> Option<IpAddr> {
    match version {
        4 if bytes.len() == 4 => Some(IpAddr::V4([bytes[0], bytes[1], bytes[2], bytes[3]].into())),
        6 if bytes.len() == 16 => {
            let mut b = [0u8; 16];
            b.copy_from_slice(bytes);
            Some(IpAddr::V6(b.into()))
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::{clear_fallback, enable_fallback, enabled, set_preferred};

    #[test]
    fn h2_data_validation_is_on_by_default() {
        assert!(data_check_enabled_for(None));
        assert!(!data_check_enabled_for(Some("1")));
    }

    #[test]
    fn a_fallback_can_be_undone_but_the_users_own_choice_survives() {
        // One test, not two: these flags are process-globals and the test
        // harness runs threads in parallel, so splitting them would let the two
        // halves interleave.
        set_preferred(false);
        assert!(!enabled(), "no fallback and no preference means HTTP/3");
        enable_fallback();
        assert!(enabled());
        clear_fallback();
        assert!(!enabled(), "clearing the fallback must return us to HTTP/3");

        set_preferred(true);
        clear_fallback();
        assert!(enabled(), "a user who pinned HTTP/2 keeps HTTP/2");
        set_preferred(false);
    }
    #[test]
    fn alpn_must_be_h2_before_sending_the_connection_preface() {
        assert!(require_h2_alpn(Some(b"h2")).is_ok());
        assert!(require_h2_alpn(None).is_err());
        assert!(require_h2_alpn(Some(b"http/1.1")).is_err());
    }

    trait TestIo: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send {}
    impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> TestIo for T {}

    struct CountWrites<T> { inner: T, writes: Arc<AtomicU64> }
    impl<T: tokio::io::AsyncRead + Unpin> tokio::io::AsyncRead for CountWrites<T> {
        fn poll_read(self: std::pin::Pin<&mut Self>, cx: &mut std::task::Context<'_>, buf: &mut tokio::io::ReadBuf<'_>) -> std::task::Poll<std::io::Result<()>> {
            std::pin::Pin::new(&mut self.get_mut().inner).poll_read(cx, buf)
        }
    }
    impl<T: tokio::io::AsyncWrite + Unpin> tokio::io::AsyncWrite for CountWrites<T> {
        fn poll_write(self: std::pin::Pin<&mut Self>, cx: &mut std::task::Context<'_>, buf: &[u8]) -> std::task::Poll<std::io::Result<usize>> {
            let this = self.get_mut();
            let result = std::pin::Pin::new(&mut this.inner).poll_write(cx, buf);
            if matches!(result, std::task::Poll::Ready(Ok(n)) if n > 0) { this.writes.fetch_add(1, Ordering::Relaxed); }
            result
        }
        fn poll_flush(self: std::pin::Pin<&mut Self>, cx: &mut std::task::Context<'_>) -> std::task::Poll<std::io::Result<()>> {
            std::pin::Pin::new(&mut self.get_mut().inner).poll_flush(cx)
        }
        fn poll_shutdown(self: std::pin::Pin<&mut Self>, cx: &mut std::task::Context<'_>) -> std::task::Poll<std::io::Result<()>> {
            std::pin::Pin::new(&mut self.get_mut().inner).poll_shutdown(cx)
        }
    }

    async fn test_upload(window: u32, buffered: bool, old_full_window_wait: bool) -> (usize, u64) {
        let (client_io, server_io) = tokio::io::duplex(128 * 1024);
        let writes = Arc::new(AtomicU64::new(0));
        let counted = CountWrites { inner: client_io, writes: writes.clone() };
        let io: Box<dyn TestIo> = if buffered {
            Box::new(tokio::io::BufWriter::with_capacity(32 * 1024, counted))
        } else { Box::new(counted) };
        let server = tokio::spawn(async move {
            let mut builder = h2::server::Builder::new(); builder.initial_window_size(window);
            let mut connection = builder.handshake::<_, Bytes>(server_io).await.unwrap();
            let (request, mut response) = connection.accept().await.unwrap().unwrap();
            response.send_response(http::Response::new(()), true).unwrap();
            drop(response);
            let reader = tokio::spawn(async move {
                let mut body = request.into_body(); let mut total = 0;
                while let Some(chunk) = body.data().await {
                    let chunk = chunk.unwrap();
                    for byte in &chunk { assert_eq!(*byte, (total % 251) as u8); total += 1; }
                    body.flow_control().release_capacity(chunk.len()).unwrap();
                }
                total
            });
            while let Some(result) = connection.accept().await { result.unwrap(); }
            reader.await.unwrap()
        });
        let mut server_guard = AbortOnDrop(server);
        let (client, connection) = h2::client::handshake(io).await.unwrap();
        let (_windows, window_rx) = tokio::sync::watch::channel(None);
        let driver = tokio::spawn(crate::h2_transport::drive(connection, window_rx));
        let mut client = client.ready().await.unwrap();
        let (response, mut send) = client.send_request(http::Request::builder().uri("https://test.invalid/").body(()).unwrap(), false).unwrap();
        drop(response.await.unwrap());
        let count = 1024 * 1024;
        let data = Bytes::from((0..count).map(|i| (i % 251) as u8).collect::<Vec<_>>());
        if old_full_window_wait {
            send.reserve_capacity(data.len());
            let result = tokio::time::timeout(Duration::from_millis(50), async {
                while send.capacity() < data.len() { std::future::poll_fn(|cx| send.poll_capacity(cx)).await.unwrap().unwrap(); }
            }).await;
            assert!(result.is_err(), "old sender should stall when the batch exceeds the peer window");
        }
        tokio::time::timeout(Duration::from_secs(5), send_capsule(&mut send, data)).await.unwrap().unwrap();
        send.send_data(Bytes::new(), true).unwrap();
        drop(send); drop(client);
        tokio::time::timeout(Duration::from_secs(2), driver).await.unwrap().unwrap().unwrap();
        let total = tokio::time::timeout(Duration::from_secs(2), &mut server_guard.0).await.unwrap().unwrap();
        (total, writes.load(Ordering::Relaxed))
    }

    #[tokio::test]
    async fn a_batch_larger_than_the_peer_window_makes_progress_and_flushes_end_stream() {
        let (received, _) = test_upload(4096, true, true).await;
        assert_eq!(received, 1024 * 1024);
    }

    #[tokio::test]
    async fn post_handshake_buffering_reduces_io_writes_without_losing_data() {
        let (plain_bytes, plain_writes) = test_upload(65535, false, false).await;
        let (buffered_bytes, buffered_writes) = test_upload(65535, true, false).await;
        assert_eq!(plain_bytes, buffered_bytes);
        assert!(buffered_writes < plain_writes, "plain={plain_writes}, buffered={buffered_writes}");
        eprintln!("H2 coalescing: bytes={plain_bytes}, unbuffered writes={plain_writes}, buffered writes={buffered_writes}");
    }

    #[tokio::test]
    async fn driver_observes_server_goaway_without_a_keepalive_timeout() {
        let (client_io, server_io) = tokio::io::duplex(4096);
        let server = tokio::spawn(async move {
            let mut connection = h2::server::handshake(server_io).await.unwrap();
            let (_request, _response) = connection.accept().await.unwrap().unwrap();
            connection.abrupt_shutdown(h2::Reason::ENHANCE_YOUR_CALM);
            while let Some(result) = connection.accept().await { if result.is_err() { break; } }
        });
        let (client, connection) = h2::client::handshake(client_io).await.unwrap();
        let (_windows, rx) = tokio::sync::watch::channel(None);
        let driver = tokio::spawn(crate::h2_transport::drive(connection, rx));
        let mut client = client.ready().await.unwrap();
        let (_response, _send) = client.send_request(http::Request::builder().uri("https://test.invalid/").body(()).unwrap(), false).unwrap();
        let result = tokio::time::timeout(Duration::from_secs(2), driver).await.unwrap().unwrap();
        assert!(result.is_err());
        server.await.unwrap();
    }

}
