use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use crate::account::Identity;
use crate::error::{AetherError, Result};
use crate::masque_h2::{self, CarrierStartupStage as Stage, CarrierStartupTrace};
use crate::{IpScan, MasqueTransport, Protocol, StartOptions, netstack, quic};

const NAMES: [&str; 3] = ["chatgpt.com", "www.cloudflare.com", crate::app::POW_H2_SERVICE_SNI];
const ATTEMPT_LIMIT: Duration = Duration::from_secs(8);

pub(crate) struct Timings {
    start: Instant,
    stages: [AtomicU64; Stage::Ready as usize + 1],
    verified: AtomicU64,
    connect: AtomicU64,
    https: AtomicU64,
}

impl Timings {
    pub(crate) fn new() -> Self {
        Self {
            start: Instant::now(),
            stages: std::array::from_fn(|_| AtomicU64::new(0)),
            verified: AtomicU64::new(0),
            connect: AtomicU64::new(0),
            https: AtomicU64::new(0),
        }
    }

    fn stamp(&self, slot: &AtomicU64) {
        let ms = self.start.elapsed().as_millis() as u64 + 1;
        let _ = slot.compare_exchange(0, ms, Relaxed, Relaxed);
    }

    pub(crate) fn stage_started(&self, stage: Stage) { self.stamp(&self.stages[stage as usize]); }
    pub(crate) fn tls_verified(&self) { self.stamp(&self.verified); }
    pub(crate) fn connect_response(&self) { self.stamp(&self.connect); }

    fn report(&self) -> Value {
        let timestamp = |slot: &AtomicU64| slot.load(Relaxed).checked_sub(1);
        let stage = |stage: Stage| timestamp(&self.stages[stage as usize]);
        let duration = |end: Option<u64>, start: Option<u64>| end?.checked_sub(start?);
        json!({
            "tcp_ms": duration(stage(Stage::TlsHandshake), stage(Stage::TcpConnect)),
            "tls_ms": duration(timestamp(&self.verified), stage(Stage::TlsHandshake)),
            "certificate_verified": timestamp(&self.verified).is_some(),
            "alpn": stage(Stage::Http2Handshake).map(|_| "h2"),
            "h2_ms": duration(stage(Stage::MasqueConnectIp), stage(Stage::Http2Handshake)),
            "connect_ip_ms": duration(timestamp(&self.connect), stage(Stage::MasqueConnectIp)),
            "https_total_ms": timestamp(&self.https),
        })
    }
}

fn gateways(family: IpScan) -> Result<[SocketAddr; 2]> {
    let names = match family {
        IpScan::V4 => ["162.159.198.183", "162.159.198.245"],
        IpScan::V6 => [crate::prober::MASQUE_SEEDS_V6[0], crate::prober::MASQUE_SEEDS_V6[1]],
        IpScan::Both => return Err(AetherError::Other("diagnostic IP family must be explicit".into())),
    };
    Ok(names.map(|name| SocketAddr::new(name.parse::<IpAddr>().expect("fixed MASQUE address"), 443)))
}

fn names_for_round(round: u8) -> [&'static str; 3] {
    let mut names = NAMES;
    names.rotate_left(usize::from(round));
    names
}

pub(crate) async fn run(options: &StartOptions, round: u8) -> Result<()> {
    if round >= 3 || options.protocol != Protocol::Masque || options.masque_transport != MasqueTransport::H2
        || options.tun_fd.is_some() || !options.ip_scan_strict || options.team.is_some()
    {
        return Err(AetherError::Other("invalid personal MASQUE H2 diagnostic configuration".into()));
    }
    let peers = gateways(options.ip_scan)?;
    let identity = crate::config::load_verified_masque_read_only(&crate::app::masque_config_path(options))?;
    masque_h2::use_extended_connect(false);
    let mut rows = Vec::with_capacity(6);
    for peer in peers {
        for sni in names_for_round(round) {
            rows.push(attempt(&identity, peer, sni, round).await);
        }
    }
    crate::ffi::set_last_result(json!({"round": round + 1, "rows": rows}));
    Ok(())
}

async fn attempt(identity: &Identity, peer: SocketAddr, sni: &str, round: u8) -> Value {
    let trace = CarrierStartupTrace::for_diagnostic();
    let mut stage = None;
    let result = tokio::time::timeout(ATTEMPT_LIMIT, async {
        let (channels, internals) = quic::channels();
        let _control = channels.ctrl_tx;
        let stack = netstack::spawn(&identity.ipv4, &identity.ipv6, 1280, channels.inbound_rx, channels.outbound_tx)?;
        let (addresses, mut assigned) = tokio::sync::mpsc::channel::<quic::AssignedAddr>(8);
        let (ready, validated) = tokio::sync::oneshot::channel();
        let cfg = masque_h2::H2TunnelConfig {
            peer,
            sni: sni.into(),
            authority: quic::default_authority().into(),
            path: quic::default_path().into(),
            cert_pem: identity.cert_pem.clone(),
            key_pem: identity.key_pem.clone(),
            local_ipv4: crate::app::parse_local_v4(&identity.ipv4),
            quiet: true,
            pin_endpoint: false,
            expected_pins: Vec::new(),
        };
        let tunnel = masque_h2::run_with_readiness(cfg, internals, Some(addresses), Some(ready), false, Some(&trace));
        let update_addresses = async {
            while let Some(address) = assigned.recv().await {
                match address.ip {
                    IpAddr::V4(ip) => stack.set_addrs(Some((ip, address.prefix)), None).await?,
                    IpAddr::V6(ip) => stack.set_addrs(None, Some((ip, address.prefix))).await?,
                }
            }
            std::future::pending::<Result<()>>().await
        };
        let proof = async {
            validated.await.map_err(|_| AetherError::Masque("tunnel stopped before payload validation".into()))?;
            stage = Some("https");
            crate::tunnelping::diagnostic_https_probe(&stack).await?;
            trace.diagnostic_timings().stamp(&trace.diagnostic_timings().https);
            Ok(())
        };
        tokio::select! {
            biased;
            result = tunnel => result.and(Err(AetherError::Masque("tunnel closed before HTTPS completed".into()))),
            result = update_addresses => result,
            result = proof => result,
        }
    }).await;
    let result = result.unwrap_or_else(|_| Err(AetherError::Masque("diagnostic attempt timed out".into())));
    json!({
        "round": round + 1,
        "family": if peer.is_ipv4() { "IPv4" } else { "IPv6" },
        "peer": peer.to_string(),
        "sni": sni,
        "stage": if result.is_ok() { "complete" } else { stage.unwrap_or_else(|| trace.stage()) },
        "complete": result.is_ok(),
        "connect_ip_status": (trace.http_status() != 0).then(|| trace.http_status()),
        "error": result.err().map(|error| error.to_string()),
        "timings": trace.diagnostic_timings().report(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fixed_gateways_and_rotating_controls() {
        assert!(gateways(IpScan::Both).is_err());
        assert!(gateways(IpScan::V4).unwrap().iter().all(SocketAddr::is_ipv4));
        assert!(gateways(IpScan::V6).unwrap().iter().all(SocketAddr::is_ipv6));
        assert_eq!([0, 1, 2].map(|round| names_for_round(round)[0]), NAMES);
    }

    #[test]
    fn missing_stages_never_look_like_a_success() {
        let timings = Timings::new();
        timings.stage_started(Stage::TcpConnect);
        let report = timings.report();
        assert!(report["tcp_ms"].is_null());
        assert_eq!(report["certificate_verified"], false);
        assert!(report["https_total_ms"].is_null());
    }
}
