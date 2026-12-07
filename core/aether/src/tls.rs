use std::ffi::c_void;
use std::os::raw::c_int;
use std::ptr;

use boring::pkey::PKey;
use boring::ssl::{SslContextBuilder, SslMethod, SslVerifyError, SslVerifyMode, SslVersion};
use boring::x509::X509;
use foreign_types_shared::ForeignTypeRef;
use ring::digest;

use crate::consts;
use crate::error::{AetherError, Result};

extern "C" {
    fn SSL_set1_ech_config_list(
        ssl: *mut c_void,
        ech_config_list: *const u8,
        ech_config_list_len: usize,
    ) -> c_int;

    fn SSL_get0_ech_retry_configs(
        ssl: *const c_void,
        out_retry_configs: *mut *const u8,
        out_retry_configs_len: *mut usize,
    );
}

const CHROME_GROUPS: &str = "P-256:X25519:P-384";
const COMPATIBILITY_GROUPS: &str = "X25519:P-256:P-384";

pub struct TlsParams<'a> {
    pub cert_pem: &'a [u8],
    pub key_pem: &'a [u8],
    pub curve_preset: crate::TlsCurvePreset,
    pub pin_endpoint: bool,
    /// SHA-256 SPKI hashes of expected server certificates for pin-based verification.
    /// When non-empty and `pin_endpoint` is true, the server cert's SPKI hash is checked
    /// against these pins instead of relying on standard CA chain validation.
    /// This allows the TLS handshake to succeed even when SNI is spoofed for DPI bypass,
    /// while still preventing MITM attacks.
    pub expected_pins: &'a [&'a [u8]],
}

/// Compute the SHA-256 hash of a certificate's SubjectPublicKeyInfo (SPKI).
/// This is the standard format for certificate pinning (e.g., HPKP, CT logs).
fn spki_sha256(cert: &boring::x509::X509Ref) -> Option<[u8; 32]> {
    let pubkey = cert.public_key().ok()?;
    let der = pubkey.public_key_to_der().ok()?;
    let hash = digest::digest(&digest::SHA256, &der);
    let mut out = [0u8; 32];
    out.copy_from_slice(hash.as_ref());
    Some(out)
}

pub type CarrierVerifier = std::sync::OnceLock<std::result::Result<boring::ssl::SslConnector, String>>;

pub(crate) fn install_web_pki(builder: &mut SslContextBuilder) -> Result<()> {
    let tls_error = |error: boring::error::ErrorStack| AetherError::Tls(error.to_string());
    builder.set_verify(SslVerifyMode::PEER);
    #[cfg(target_os = "android")]
    {
        let apex = std::path::Path::new("/apex/com.android.conscrypt/cacerts");
        let roots = if apex.is_dir() {
            apex
        } else {
            std::path::Path::new("/system/etc/security/cacerts")
        };
        for entry in std::fs::read_dir(roots)? {
            let pem = std::fs::read(entry?.path())?;
            let root = X509::from_pem(&pem).map_err(tls_error)?;
            builder.cert_store_mut().add_cert(root).map_err(tls_error)?;
        }
    }
    #[cfg(not(target_os = "android"))]
    builder.set_default_verify_paths().map_err(tls_error)?;
    Ok(())
}

fn build_carrier_connector(cert: &[u8], key: &[u8]) -> Result<boring::ssl::SslConnector> {
    use boring::ssl::SslConnector;
    let tls_error = |error: boring::error::ErrorStack| AetherError::Tls(error.to_string());
    let mut builder = SslConnector::builder(SslMethod::tls()).map_err(tls_error)?;
    builder.set_min_proto_version(Some(SslVersion::TLS1_2)).map_err(tls_error)?;
    builder.set_alpn_protos(b"\x02h2").map_err(tls_error)?;
    install_web_pki(&mut builder)?;

    let cert = X509::from_pem(cert).map_err(tls_error)?;
    let key = PKey::private_key_from_pem(key).map_err(tls_error)?;
    builder.set_certificate(&cert).map_err(tls_error)?;
    builder.set_private_key(&key).map_err(tls_error)?;
    Ok(builder.build())
}

/// Authenticate the public H2 hostname before using its key with the H2 engine.
/// The pin is scoped to this run and is never learned from an unverified peer.
pub(crate) async fn authenticate_h2_carrier(
    peer: std::net::SocketAddr,
    host: &str,
    cert: &[u8],
    key: &[u8],
    verifier: &CarrierVerifier,
) -> Result<[u8; 32]> {
    use tokio::net::TcpSocket;

    let connector = verifier.get_or_init(|| build_carrier_connector(cert, key).map_err(|e| e.to_string()))
        .as_ref().map_err(|e| AetherError::Tls(e.clone()))?;
    let config = connector.configure().map_err(|e| AetherError::Tls(e.to_string()))?;
    let verify = async {
        let socket = if peer.is_ipv4() { TcpSocket::new_v4()? } else { TcpSocket::new_v6()? };
        crate::platform::protect_socket(&socket)?;
        let tcp = socket.connect(peer).await?;
        let stream = crate::fragment::FragmentingStream::new(tcp, crate::fragment::FragmentConfig::from_env());
        let stream = tokio_boring::connect(config, host, stream)
            .await
            .map_err(|error| AetherError::Tls(format!("H2 carrier Web PKI: {error}")))?;
        if stream.ssl().selected_alpn_protocol() != Some(b"h2") {
            return Err(AetherError::Tls("carrier did not negotiate h2".into()));
        }
        stream.ssl().peer_certificate().as_deref().and_then(spki_sha256)
            .ok_or_else(|| AetherError::Tls("verified H2 carrier had no usable server key".into()))
    };
    tokio::time::timeout(std::time::Duration::from_secs(8), verify)
        .await
        .map_err(|_| AetherError::Tls("H2 carrier Web PKI handshake timed out".into()))?
}

/// Install TLS verification on an `SslContextBuilder`.
///
/// When `pin_endpoint` is true and `expected_pins` is non-empty:
///   Pin-only verification: leaf cert SPKI hash is checked against pins.
///   No CA chain verification is performed (Cloudflare MASQUE edges use
///   self-signed certs that would fail chain validation).
///
/// When `pin_endpoint` is false (or no pins provided):
///   SslVerifyMode::NONE — no server cert verification.
///   Required because Cloudflare edges serve different certs per SNI
///   and some are self-signed. Security relies on the pin-based path
///   being used in production.
pub fn install_verification(
    builder: &mut SslContextBuilder,
    pin_endpoint: bool,
    expected_pins: &[&[u8]],
) -> Result<()> {
    if pin_endpoint && !expected_pins.is_empty() {
        let pins: Vec<Vec<u8>> = expected_pins.iter().map(|p| p.to_vec()).collect();
        builder.set_custom_verify_callback(SslVerifyMode::PEER, move |ssl| {
            // Pin-only verification: check leaf cert SPKI hash against known pins.
            // No CA chain verification — Cloudflare MASQUE edges use self-signed certs.
            let leaf_cert = ssl.peer_certificate().ok_or_else(|| {
                log::warn!("tls pin: no peer certificate presented");
                SslVerifyError::Invalid(boring::ssl::SslAlert::BAD_CERTIFICATE)
            })?;

            let hash = spki_sha256(&leaf_cert).ok_or_else(|| {
                log::warn!("tls pin: failed to compute SPKI hash");
                SslVerifyError::Invalid(boring::ssl::SslAlert::INTERNAL_ERROR)
            })?;

            let matched = pins.iter().any(|pin| pin.as_slice() == hash.as_slice());
            if !matched {
                log::debug!(
                    "tls pin: server cert SPKI hash {:02x?} does not match any pinned hash",
                    hash
                );
                return Err(SslVerifyError::Invalid(
                    boring::ssl::SslAlert::CERTIFICATE_UNKNOWN,
                ));
            }
            log::debug!("tls pin: SPKI hash match OK");
            Ok(())
        });
        announce_once(format!(
            "tls verification: pin-based ({} pins loaded)",
            expected_pins.len()
        ));
    } else {
        // No pin-based verification configured — disable server cert verification.
        // This is required because Aether connects to Cloudflare edge IPs with
        // SNI=www.cloudflare.com so the ClientHello looks like a normal Cloudflare
        // page. The MASQUE host stays inside the encrypted request. Standard CA
        // validation is skipped because the edge certificate is for that public
        // name, not for the tunnel hostname.
        builder.set_verify(SslVerifyMode::NONE);
        announce_once("tls verification: disabled (no pin configured)".to_string());
    }
    Ok(())
}

fn announce_once(message: String) {
    use std::sync::OnceLock;
    static ANNOUNCED: OnceLock<()> = OnceLock::new();
    if ANNOUNCED.set(()).is_ok() {
        log::info!("{message}");
    } else {
        log::debug!("{message}");
    }
}

pub fn build_config(params: &TlsParams) -> Result<quiche::Config> {
    let mut builder =
        SslContextBuilder::new(SslMethod::tls()).map_err(|e| AetherError::Tls(e.to_string()))?;

    builder
        .set_min_proto_version(Some(SslVersion::TLS1_3))
        .map_err(|e| AetherError::Tls(e.to_string()))?;
    builder
        .set_max_proto_version(Some(SslVersion::TLS1_3))
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    builder.set_grease_enabled(true);
    let default_groups = match params.curve_preset {
        crate::TlsCurvePreset::Chrome => CHROME_GROUPS,
        crate::TlsCurvePreset::Compatibility => COMPATIBILITY_GROUPS,
    };
    let groups = std::env::var("AETHER_TLS_GROUPS").ok();
    let groups = groups
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(default_groups);
    builder
        .set_curves_list(groups)
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    let mut alpn = Vec::with_capacity(consts::ALPN_H3.len() + 1);
    alpn.push(consts::ALPN_H3.len() as u8);
    alpn.extend_from_slice(consts::ALPN_H3);
    builder
        .set_alpn_protos(&alpn)
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    let cert = X509::from_pem(params.cert_pem).map_err(|e| AetherError::Tls(e.to_string()))?;
    let key =
        PKey::private_key_from_pem(params.key_pem).map_err(|e| AetherError::Tls(e.to_string()))?;
    builder
        .set_certificate(&cert)
        .map_err(|e| AetherError::Tls(e.to_string()))?;
    builder
        .set_private_key(&key)
        .map_err(|e| AetherError::Tls(e.to_string()))?;

    // Install TLS verification (pin-based or standard CA chain)
    install_verification(&mut builder, params.pin_endpoint, params.expected_pins)?;

    let mut config = quiche::Config::with_boring_ssl_ctx_builder(quiche::PROTOCOL_VERSION, builder)
        .map_err(AetherError::Quic)?;

    config
        .set_application_protos(&[consts::ALPN_H3])
        .map_err(AetherError::Quic)?;

    config.set_max_idle_timeout(120_000);
    config.set_max_recv_udp_payload_size(1350);
    config.set_max_send_udp_payload_size(1350);
    config.set_initial_max_data(10_000_000);
    config.set_initial_max_stream_data_bidi_local(2_000_000);
    config.set_initial_max_stream_data_bidi_remote(2_000_000);
    config.set_initial_max_stream_data_uni(2_000_000);
    config.set_initial_max_streams_bidi(100);
    config.set_initial_max_streams_uni(100);
    config.set_disable_active_migration(true);
    config.enable_dgram(true, 65536, 65536);

    Ok(config)
}

/// DATAGRAM queue length used by the optional HTTP/3 tuning (default is 65536).
pub const TUNED_DGRAM_QUEUE: usize = 2048;

/// Optional HTTP/3 tuning (`AETHER_QUIC_TUNED=1`): BBRv2 congestion control and
/// short DATAGRAM queues, so a burst waits in the device's TCP instead of
/// sitting seconds deep inside QUIC. Off leaves `build_config` untouched.
pub fn apply_quic_tuning(config: &mut quiche::Config) {
    config.set_cc_algorithm(quiche::CongestionControlAlgorithm::Bbr2Gcongestion);
    config.enable_pacing(true);
    config.enable_dgram(true, TUNED_DGRAM_QUEUE, TUNED_DGRAM_QUEUE);
}

pub fn inject_ech(conn: &mut quiche::Connection, ech_config_list: &[u8]) -> Result<()> {
    if ech_config_list.is_empty() {
        return Err(AetherError::Ech("empty ech config list".into()));
    }

    let ssl: &mut boring::ssl::SslRef = conn.as_mut();
    let ssl_ptr = ssl.as_ptr() as *mut c_void;

    let rc = unsafe {
        SSL_set1_ech_config_list(ssl_ptr, ech_config_list.as_ptr(), ech_config_list.len())
    };

    if rc != 1 {
        return Err(AetherError::Ech(format!(
            "SSL_set1_ech_config_list failed (rc={rc})"
        )));
    }

    Ok(())
}

pub fn extract_ech_retry_configs(conn: &mut quiche::Connection) -> Option<Vec<u8>> {
    let ssl: &mut boring::ssl::SslRef = conn.as_mut();
    let ssl_ptr = ssl.as_ptr() as *const c_void;

    let mut out: *const u8 = ptr::null();
    let mut out_len: usize = 0;

    unsafe {
        SSL_get0_ech_retry_configs(ssl_ptr, &mut out, &mut out_len);
    }

    if out.is_null() || out_len == 0 {
        return None;
    }

    let slice = unsafe { std::slice::from_raw_parts(out, out_len) };
    Some(slice.to_vec())
}

pub fn decode_ech_config_list(b64: &str) -> Result<Vec<u8>> {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD
        .decode(b64.trim())
        .map_err(|e| AetherError::Ech(e.to_string()))
}
