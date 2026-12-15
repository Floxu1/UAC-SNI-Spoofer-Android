use std::ffi::{c_char, c_void, CStr, CString};
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::{Duration, Instant};

use futures::StreamExt;
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, oneshot};
use tokio::time::{sleep, timeout};

use super::{
    apply_runtime_options, masque_config_path, pow_h2_snis, saved_h2_config, start_scan_tunnel,
    MasqueTransport, Protocol, ScanTunnel, TUNNEL_MTU,
};
use crate::account::Identity;
use crate::error::{AetherError, Result};
use crate::masque_h2::{self, CarrierStartupTrace, H2TunnelConfig};
use crate::{config, consts, ffi, netstack, quic, tunnelping};

use crate::tls::{authenticate_h2_carrier, CarrierVerifier};

#[derive(Clone, Copy, Default, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
enum ProbeMode {
    #[default]
    Stability,
    PowWindows,
}

impl ProbeMode {
    fn web_timeout(self) -> Duration {
        match self {
            Self::PowWindows => Duration::from_secs(6),
            Self::Stability => Duration::from_secs(4),
        }
    }

    fn rounds(self) -> u8 {
        match self {
            Self::PowWindows => 1,
            Self::Stability => 2,
        }
    }
}

const CHECKS: usize = 4;
const POW_PARALLELISM: usize = 3;
const POW_START: Duration = Duration::from_secs(14);
const SAVED_START: Duration = Duration::from_secs(5);
const START_LIMIT: Duration = Duration::from_secs(9);
const INTERVAL: Duration = Duration::from_millis(900);

#[derive(Deserialize)]
struct Request {
    #[serde(default)]
    mode: ProbeMode,
    peer: SocketAddr,
    alternate: Option<SocketAddr>,
    config: serde_json::Value,
    names: Vec<String>,
    #[serde(default)]
    parallelism: usize,
}

#[derive(Serialize)]
struct Report {
    name: String,
    round: u8,
    peer: Option<SocketAddr>,
    reopened: bool,
    status: Option<u16>,
    stage: &'static str,
    timeout: bool,
    checks: usize,
    attempted: usize,
    passed: usize,
    ms: u128,
    web_ms: Option<u128>,
}

impl Report {
    fn new(name: String) -> Self {
        Self {
            name,
            round: 1,
            peer: None,
            reopened: false,
            status: None,
            stage: "certificate_precheck",
            timeout: false,
            checks: CHECKS,
            attempted: 0,
            passed: 0,
            ms: 0,
            web_ms: None,
        }
    }

    fn passed_round(&self) -> bool {
        matches!(self.status, Some(200..=299))
            && self.stage == "ready"
            && !self.timeout
            && self.attempted == self.checks
            && self.passed == self.checks
            && self.checks == CHECKS
    }

    fn may_retry_setup(&self) -> bool {
        self.attempted == 0
            && self.passed == 0
            && self.ms < 3500
            && matches!(self.status, None | Some(400 | 408 | 500 | 502..=504))
            && matches!(
                self.stage,
                "tcp_connect" | "tls_handshake" | "http2_handshake" | "masque_connect_ip"
            )
    }

    fn should_try_alternate(&self) -> bool {
        self.passed == 0 && !matches!(self.status, Some(401 | 403 | 407 | 429))
    }

    async fn check_web<F, Fut>(&mut self, mode: ProbeMode, request: F)
    where
        F: FnMut() -> Fut,
        Fut: std::future::Future<Output = Result<()>>,
    {
        self.measure_web(mode, request, |_| true).await;
    }

    async fn measure_web<F, Fut>(&mut self, mode: ProbeMode, mut request: F, progress: impl Fn(&Self) -> bool)
    where
        F: FnMut() -> Fut,
        Fut: std::future::Future<Output = Result<()>>,
    {
        self.stage = "web";
        let mut total = Duration::ZERO;
        let mut next = tokio::time::Instant::now();
        for index in 0..self.checks {
            if mode == ProbeMode::PowWindows {
                if index > 0 {
                    sleep(INTERVAL).await;
                }
            } else {
                tokio::time::sleep_until(next).await;
                next = tokio::time::Instant::now() + INTERVAL;
            }
            self.attempted += 1;
            let started = Instant::now();
            match timeout(mode.web_timeout(), request()).await {
                Ok(Ok(())) => {
                    total += started.elapsed();
                    self.passed += 1;
                    self.web_ms = Some(total.as_millis() / self.passed as u128);
                }
                Err(_) => {
                    self.timeout = true;
                    if mode == ProbeMode::Stability {
                        break;
                    }
                }
                Ok(Err(_)) if mode == ProbeMode::Stability => break,
                Ok(Err(_)) => {}
            }
            if !progress(self) {
                break;
            }
        }
        if self.passed == self.checks {
            self.stage = "ready";
        }
    }
}

pub(super) async fn validate_active(stack: &netstack::StackHandle, name: &str) -> Result<()> {
    let mut report = Report::new(name.to_owned());
    report.measure_web(ProbeMode::PowWindows, || tunnelping::http_probe(stack), |row| {
        if row.passed != row.attempted {
            return false;
        }
        let stage = if row.passed == CHECKS { "sni_ready" } else { "sni_check" };
        ffi::emit_status(stage, Some(format!("{name} · {}/{CHECKS} · {} ms", row.passed, row.web_ms.unwrap_or_default())));
        true
    }).await;
    if report.passed != CHECKS {
        return Err(AetherError::Other(format!("SNI web check failed ({}/{CHECKS})", report.passed)));
    }
    Ok(())
}

async fn start(
    identity: &Identity,
    mut cfg: H2TunnelConfig,
    trace: Arc<CarrierStartupTrace>,
    verifier: Option<&CarrierVerifier>,
) -> Result<ScanTunnel<netstack::StackHandle>> {
    cfg.pin_endpoint = true;
    cfg.expected_pins = consts::MASQUE_PINS.iter().map(|pin| pin.to_vec()).collect();
    if let Some(verifier) = verifier {
        if let Ok(pin) =
            authenticate_h2_carrier(cfg.peer, &cfg.sni, &cfg.cert_pem, &cfg.key_pem, verifier).await
        {
            cfg.expected_pins.push(pin.to_vec());
        }
    }
    let (channels, internals) = quic::channels();
    let stack = netstack::spawn(
        &identity.ipv4,
        &identity.ipv6,
        TUNNEL_MTU,
        channels.inbound_rx,
        channels.outbound_tx,
    )?;
    let (ready_tx, ready_rx) = oneshot::channel();
    let (addr_tx, mut addr_rx) = mpsc::channel::<quic::AssignedAddr>(8);
    let mut v4 = identity
        .ipv4
        .split('/')
        .next()
        .and_then(|s| s.parse().ok())
        .map(|ip| (ip, 32));
    let mut v6 = identity
        .ipv6
        .split('/')
        .next()
        .and_then(|s| s.parse().ok())
        .map(|ip| (ip, 128));
    let address_stack = stack.clone();
    let addresses = async move {
        while let Some(address) = addr_rx.recv().await {
            match address.ip {
                IpAddr::V4(ip) => v4 = Some((ip, address.prefix)),
                IpAddr::V6(ip) => v6 = Some((ip, address.prefix)),
            }
            address_stack.set_addrs(v4, v6).await?;
        }
        Ok(())
    };
    let run = async move {
        tokio::select! {
            biased;
            result = masque_h2::run_with_readiness(
                cfg, internals, Some(addr_tx), Some(ready_tx), false, Some(&trace),
            ) => result,
            result = addresses => result,
        }
    };
    start_scan_tunnel(stack, channels.ctrl_tx, ready_rx, run).await
}

async fn measure(
    identity: &Identity,
    peer: SocketAddr,
    name: String,
    limit: Duration,
    verifier: Option<&CarrierVerifier>,
) -> Report {
    let started = Instant::now();
    let mut cfg = saved_h2_config(identity, peer);
    cfg.sni.clone_from(&name);
    let mut report = Report::new(name);
    report.peer = Some(peer);
    let mode = if verifier.is_some() {
        ProbeMode::PowWindows
    } else {
        ProbeMode::Stability
    };
    let mut trace = Arc::new(match mode {
        ProbeMode::PowWindows => CarrierStartupTrace::default(),
        ProbeMode::Stability => CarrierStartupTrace::for_sni_scan(),
    });
    let outcome = timeout(limit, async {
        let result = start(identity, cfg, trace.clone(), verifier).await;
        if mode == ProbeMode::Stability {
            if let Err(AetherError::Tls(message)) = &result {
                let message = message.to_ascii_lowercase();
                if message.contains("certificate_verify_failed")
                    || message.contains("certificate verify failed")
                {
                    trace = Arc::new(CarrierStartupTrace::default());
                    let mut pinned = saved_h2_config(identity, peer);
                    pinned.sni.clone_from(&report.name);
                    return start(identity, pinned, trace.clone(), None).await;
                }
            }
        }
        result
    })
    .await;
    report.status = Some(trace.http_status()).filter(|status| *status > 0);
    report.stage = trace.stage();
    match outcome {
        Ok(Ok(mut tunnel)) => {
            tokio::select! {
                biased;
                _ = &mut tunnel.task => report.stage = "closed",
                _ = report.check_web(mode, || tunnelping::http_probe(&tunnel.stack)) => {}
            }
        }
        Ok(Err(error)) => {
            let message = error.to_string();
            report.timeout = message.contains("timed out") || message.contains("timeout");
        }
        Err(_) => report.timeout = true,
    }
    report.ms = started.elapsed().as_millis();
    report
}

async fn measure_route(
    identity: &Identity,
    primary: SocketAddr,
    alternate: Option<SocketAddr>,
    name: String,
    confirmed_peer: Option<SocketAddr>,
) -> Report {
    if let Some(peer) = confirmed_peer {
        return measure(identity, peer, name, START_LIMIT, None).await;
    }
    let Some(other) = alternate.filter(|addr| *addr != primary) else {
        return measure(identity, primary, name, START_LIMIT, None).await;
    };
    let first = measure(identity, primary, name.clone(), SAVED_START, None).await;
    if !first.should_try_alternate() {
        return first;
    }
    let mut second = measure(identity, other, name, START_LIMIT, None).await;
    second.ms += first.ms;
    if second.passed == 0 && second.attempted == 0 && first.attempted > 0 {
        return first;
    }
    second
}

const COMPLETE: i32 = 0;
const CANCELLED: i32 = 1;
const INVALID_IDENTITY: i32 = 2;
const FAILED: i32 = -1;

fn normalize_name(name: &str) -> Result<String> {
    let mut names = pow_h2_snis(name)?;
    if names.len() != 1 {
        return Err(AetherError::Other("Expected a single SNI".into()));
    }
    Ok(names.remove(0))
}

fn run(raw: &str, emit: impl Fn(Option<&str>) -> bool) -> Result<i32> {
    if raw.len() > 262_144 {
        return Err(AetherError::Other("Oversized scan request".into()));
    }
    let request: Request =
        serde_json::from_str(raw).map_err(|e| AetherError::Other(e.to_string()))?;
    if request.names.is_empty()
        || request.names.len() > 512
        || request.peer.port() != 443
        || request
            .alternate
            .is_some_and(|p| p.port() != 443 || request.mode == ProbeMode::PowWindows)
    {
        return Err(AetherError::Other("Invalid SNI probe request".into()));
    }
    let names = request
        .names
        .iter()
        .map(|name| normalize_name(name))
        .collect::<Result<Vec<_>>>()?;
    let options = ffi::decode_options(&request.config.to_string()).map_err(AetherError::Other)?;
    if options.protocol != Protocol::Masque || options.masque_transport != MasqueTransport::H2 {
        return Err(AetherError::Other("The probe requires MASQUE H2".into()));
    }
    let Ok(identity) = config::load_verified_masque_read_only(&masque_config_path(&options)) else {
        return Ok(INVALID_IDENTITY);
    };
    apply_runtime_options(&options);
    ffi::set_log_path(None);
    masque_h2::use_extended_connect(false);
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let parallelism = if request.parallelism == 0 {
        6
    } else {
        request.parallelism.clamp(1, 24)
    };
    Ok(runtime.block_on(async {
        match request.mode {
            ProbeMode::PowWindows => {
                let verifier = CarrierVerifier::new();
                scan(
                    names,
                    POW_PARALLELISM,
                    request.mode,
                    |name, _| measure(&identity, request.peer, name, POW_START, Some(&verifier)),
                    emit,
                )
                .await
            }
            ProbeMode::Stability => {
                let primary = request.peer;
                scan(
                    names,
                    parallelism,
                    request.mode,
                    |name, peer| measure_route(&identity, primary, request.alternate, name, peer),
                    emit,
                )
                .await
            }
        }
    }))
}

async fn scan<F, Fut>(
    names: Vec<String>,
    parallelism: usize,
    mode: ProbeMode,
    measure: F,
    emit: impl Fn(Option<&str>) -> bool,
) -> i32
where
    F: Fn(String, Option<SocketAddr>) -> Fut,
    Fut: std::future::Future<Output = Report>,
{
    let start = tokio::time::Instant::now();
    let measure = &measure;
    let emit = &emit;
    let probes = futures::stream::iter(names.into_iter().enumerate())
        .map(|(index, name)| async move {
            if mode == ProbeMode::Stability && index > 0 && index < parallelism {
                tokio::time::sleep_until(start + Duration::from_millis(index as u64 * 40)).await;
            }
            let mut peer = None;
            for round in 1..=mode.rounds() {
                let event = serde_json::json!({"started": name, "round": round});
                if !emit(Some(&event.to_string())) {
                    return false;
                }
                let mut row = measure(name.clone(), peer).await;
                if round == 2 && row.may_retry_setup() {
                    let elapsed = row.ms;
                    sleep(Duration::from_millis(180)).await;
                    if !emit(None) {
                        return false;
                    }
                    row = measure(name.clone(), peer).await;
                    row.ms += elapsed + 180;
                    row.reopened = true;
                }
                peer = row.peer;
                row.round = round;
                if !emit(Some(&serde_json::json!(row).to_string())) {
                    return false;
                }
                if !row.passed_round() {
                    break;
                }
            }
            true
        })
        .buffer_unordered(parallelism);
    futures::pin_mut!(probes);
    let mut tick = tokio::time::interval(Duration::from_millis(150));
    loop {
        tokio::select! {
            _ = tick.tick() => if !emit(None) { return CANCELLED; },
            result = probes.next() => match result {
                None => return COMPLETE,
                Some(false) => return CANCELLED,
                Some(true) => {}
            }
        }
    }
}

type Callback = extern "C" fn(*mut c_void, *const c_char) -> i32;

#[no_mangle]
pub unsafe extern "C" fn aether_sni_round(
    json: *const c_char,
    context: *mut c_void,
    callback: Option<Callback>,
) -> i32 {
    let Some(callback) = callback else {
        return FAILED;
    };
    if json.is_null() || context.is_null() {
        return FAILED;
    }
    std::panic::catch_unwind(|| {
        let Ok(raw) = (unsafe { CStr::from_ptr(json) }).to_str() else {
            return FAILED;
        };
        run(raw, |event| {
            let message = event.map(CString::new).transpose();
            let Ok(message) = message else { return false };
            callback(
                context,
                message.as_ref().map_or(std::ptr::null(), |s| s.as_ptr()),
            ) != 0
        })
        .unwrap_or(FAILED)
    })
    .unwrap_or(FAILED)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn good(name: String) -> Report {
        let mut r = Report::new(name);
        r.status = Some(200);
        r.stage = "ready";
        r.attempted = 4;
        r.passed = 4;
        r
    }

    #[tokio::test]
    async fn pow_accepts_a_five_second_reply_and_reports_the_web_mean() {
        assert_eq!(ProbeMode::PowWindows.web_timeout(), Duration::from_secs(6));
        assert_eq!(ProbeMode::Stability.web_timeout(), Duration::from_secs(4));
        let mut row = Report::new("one.test".into());
        row.status = Some(200);
        let mut first = true;
        row.check_web(ProbeMode::PowWindows, || {
            let slow = std::mem::take(&mut first);
            async move {
                if slow {
                    sleep(Duration::from_secs(5)).await;
                }
                Ok(())
            }
        })
        .await;
        assert!(row.passed_round());
        assert_eq!(row.passed, 4);
        assert!(row.web_ms.is_some_and(|ms| (1250..1600).contains(&ms)));
    }

    #[tokio::test]
    async fn pow_uses_the_desktop_four_check_contract() {
        let mut row = Report::new("one.test".into());
        row.status = Some(200);
        let mut calls = 0;
        row.check_web(ProbeMode::PowWindows, || {
            calls += 1;
            std::future::ready(if calls == 1 {
                Err(AetherError::Other("no reply".into()))
            } else {
                Ok(())
            })
        })
        .await;
        assert_eq!((row.attempted, row.passed, row.checks), (4, 3, 4));
        assert!(!row.passed_round());
    }

    #[tokio::test]
    async fn pow_runs_one_batch_at_a_time_with_three_names_in_flight() {
        let live = std::cell::Cell::new(0);
        let peak = std::cell::Cell::new(0);
        let calls = std::cell::Cell::new(0);
        let code = scan(
            (0..7).map(|i| format!("host{i}.test")).collect(),
            POW_PARALLELISM,
            ProbeMode::PowWindows,
            |name, peer| {
                assert!(peer.is_none());
                let (live, peak, calls) = (&live, &peak, &calls);
                async move {
                    calls.set(calls.get() + 1);
                    live.set(live.get() + 1);
                    peak.set(peak.get().max(live.get()));
                    tokio::task::yield_now().await;
                    live.set(live.get() - 1);
                    good(name)
                }
            },
            |_| true,
        )
        .await;
        assert_eq!(code, COMPLETE);
        assert_eq!(calls.get(), 7);
        assert_eq!(peak.get(), 3);
    }

    #[test]
    fn pow_refuses_an_alternate_gateway() {
        let input = r#"{"mode":"pow_windows","config":{"protocol":"masque","masque_transport":"h2"},"peer":"192.0.2.1:443","alternate":"192.0.2.2:443","names":["example.org"]}"#;
        assert!(run(input, |_| panic!("unexpected web attempt")).is_err());
    }

    #[tokio::test]
    async fn second_tunnel_starts_before_slow_first_round_finishes() {
        let events = std::cell::RefCell::new(Vec::new());
        let released = std::cell::Cell::new(false);
        let delay = tokio::sync::Notify::new();
        let measure = |name: String, _| {
            let delay = &delay;
            async move {
                if name == "slow.test" {
                    delay.notified().await;
                    return Report::new(name);
                }
                good(name)
            }
        };
        let emit = |body: Option<&str>| {
            if let Some(raw) = body {
                let e: serde_json::Value = serde_json::from_str(raw).unwrap();
                if e["started"] == "fast.test" && e["round"] == 2 {
                    released.set(true);
                    delay.notify_one();
                }
                events.borrow_mut().push(e);
            }
            true
        };
        let names = vec!["slow.test".into(), "fast.test".into()];
        let result = timeout(
            Duration::from_secs(2),
            scan(names, 2, ProbeMode::Stability, measure, emit),
        )
        .await
        .unwrap();
        assert_eq!(result, COMPLETE);
        assert!(released.get());
        let events = events.into_inner();
        assert_eq!(
            events.iter().filter(|e| e["name"] == "fast.test").count(),
            2
        );
        assert_eq!(
            events.iter().filter(|e| e["name"] == "slow.test").count(),
            1
        );
    }

    #[tokio::test]
    async fn early_confirmation_rejection_can_reopen_once_before_any_web_check() {
        let calls = std::cell::Cell::new(0);
        let events = std::cell::RefCell::new(Vec::new());
        let result = scan(
            vec!["sample.test".into()],
            1,
            ProbeMode::Stability,
            |name, _| {
                calls.set(calls.get() + 1);
                let mut row = good(name);
                if calls.get() == 2 {
                    row.status = Some(400);
                    row.stage = "masque_connect_ip";
                    row.attempted = 0;
                    row.passed = 0;
                }
                std::future::ready(row)
            },
            |raw| {
                if let Some(raw) = raw {
                    events
                        .borrow_mut()
                        .push(serde_json::from_str::<serde_json::Value>(raw).unwrap());
                }
                true
            },
        )
        .await;
        assert_eq!(result, COMPLETE);
        assert_eq!(calls.get(), 3);
        let events = events.into_inner();
        assert_eq!(events.len(), 4);
        assert_eq!(events[3]["round"], 2);
        assert_eq!(events[3]["passed"], 4);
        assert_eq!(events[3]["reopened"], true);
    }

    #[tokio::test]
    async fn a_partial_second_web_round_is_never_replaced_or_merged() {
        let calls = std::cell::Cell::new(0);
        let result = scan(
            vec!["sample.test".into()],
            1,
            ProbeMode::Stability,
            |name, _| {
                calls.set(calls.get() + 1);
                let mut row = good(name);
                if calls.get() == 2 {
                    row.stage = "web";
                    row.passed = 3;
                }
                std::future::ready(row)
            },
            |_| true,
        )
        .await;
        assert_eq!(result, COMPLETE);
        assert_eq!(calls.get(), 2);
    }

    #[tokio::test]
    async fn confirmation_stays_on_the_working_gateway() {
        let address: SocketAddr = "192.0.2.4:443".parse().unwrap();
        let calls = std::cell::RefCell::new(Vec::new());
        let result = scan(
            vec!["sample.test".into()],
            1,
            ProbeMode::Stability,
            |name, peer| {
                calls.borrow_mut().push(peer);
                let mut row = good(name);
                row.peer = Some(address);
                std::future::ready(row)
            },
            |_| true,
        )
        .await;
        assert_eq!(result, COMPLETE);
        assert_eq!(calls.into_inner(), vec![None, Some(address)]);
    }

    #[test]
    fn alternate_is_bounded_to_no_data_and_skips_rate_and_auth_errors() {
        let mut row = Report::new("sample.test".into());
        row.stage = "tls_handshake";
        assert!(row.should_try_alternate());
        assert!(row.may_retry_setup());
        row.status = Some(429);
        assert!(!row.should_try_alternate());
        assert!(!row.may_retry_setup());
        row.status = Some(403);
        assert!(!row.should_try_alternate());
        row.status = Some(200);
        row.passed = 1;
        row.attempted = 2;
        assert!(!row.should_try_alternate());
        assert!(!row.may_retry_setup());
    }

    #[test]
    fn only_a_complete_round_can_start_confirmation() {
        let mut r = good("domain.test".into());
        assert!(r.passed_round());
        r.timeout = true;
        assert!(!r.passed_round());
        r.timeout = false;
        r.attempted = 3;
        assert!(!r.passed_round());
        r.attempted = 4;
        r.status = Some(400);
        assert!(!r.passed_round());
    }

    #[tokio::test]
    async fn cancellation_never_opens_a_follow_up_tunnel() {
        let calls = std::cell::Cell::new(0);
        let result = scan(
            vec!["example.org".into()],
            1,
            ProbeMode::Stability,
            |name, _| {
                calls.set(calls.get() + 1);
                std::future::ready(good(name))
            },
            |raw| raw.is_none_or(|event| !event.contains("passed")),
        )
        .await;
        assert_eq!(result, CANCELLED);
        assert_eq!(calls.get(), 1);
    }

    #[tokio::test]
    async fn successful_headers_do_not_turn_a_stall_into_a_pass() {
        let mut report = Report::new("example.com".into());
        report.status = Some(200);
        let mut first = true;
        report
            .check_web(ProbeMode::Stability, || {
                std::future::ready(if std::mem::take(&mut first) {
                    Ok(())
                } else {
                    Err(AetherError::Other("closed".into()))
                })
            })
            .await;
        assert_eq!((report.passed, report.attempted), (1, 2));
        assert_eq!(report.stage, "web");
    }

    #[tokio::test]
    async fn a_failed_first_request_stops_without_a_second_wait() {
        let mut report = Report::new("example.org".into());
        report
            .check_web(ProbeMode::Stability, || {
                std::future::ready(Err(AetherError::Other("no reply".into())))
            })
            .await;
        assert_eq!((report.passed, report.attempted), (0, 1));
        assert_eq!(report.checks, 4);
        assert_eq!(report.stage, "web");
    }

    #[tokio::test]
    async fn success_requires_four_spaced_web_responses() {
        let mut report = Report::new("example.com".into());
        report.status = Some(200);
        let started = Instant::now();
        report
            .check_web(ProbeMode::Stability, || std::future::ready(Ok(())))
            .await;
        assert!(started.elapsed() >= Duration::from_millis(2500));
        assert_eq!(report.passed, 4);
        assert_eq!(report.stage, "ready");
        assert!(report.web_ms.is_some());
    }

    #[test]
    fn scanner_rejects_non_hostnames_and_auto_selection() {
        for value in ["auto", "127.0.0.1", "bad...org", "https://example.org"] {
            assert!(normalize_name(value).is_err());
        }
        assert_eq!(normalize_name("ExAmPle.ORG.").unwrap(), "example.org");
    }

    #[test]
    fn invalid_identity_returns_before_starting_a_tunnel() {
        let input = r#"{"config":{"protocol":"masque","masque_transport":"h2","config_path":"not-a-real-identity.toml"},"peer":"192.0.2.1:443","names":["example.org"]}"#;
        assert_eq!(
            run(input, |_| panic!("unexpected web attempt")).unwrap(),
            INVALID_IDENTITY
        );
    }
}
