// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

use std::collections::HashMap;
use std::collections::VecDeque;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

#[cfg(feature = "pow")]
use futures::{
    future::{abortable, AbortHandle, Abortable, BoxFuture},
    stream::{FuturesUnordered, StreamExt},
    FutureExt,
};
use smoltcp::iface::{Config, Interface, SocketHandle, SocketSet};
use smoltcp::phy::{Checksum, Device, DeviceCapabilities, Medium, RxToken, TxToken};
use smoltcp::socket::{tcp, udp};
use smoltcp::time::Instant;
use smoltcp::wire::{HardwareAddress, IpAddress, IpCidr, IpEndpoint, Ipv4Address, Ipv6Address};
use tokio::sync::{mpsc, oneshot, OwnedSemaphorePermit, Semaphore};
use std::sync::Arc;

use crate::error::{AetherError, Result};
use crate::ffi;

fn tcp_buf() -> usize {
    crate::sysprofile::netstack_tcp_buf_bytes()
}

fn udp_buf() -> usize {
    crate::sysprofile::netstack_udp_buf_bytes()
}

fn udp_meta() -> usize {
    match crate::sysprofile::tuning().tier {
        crate::sysprofile::Tier::Low => 32,
        crate::sysprofile::Tier::Medium => 64,
        crate::sysprofile::Tier::High => 128,
    }
}

fn app_queue() -> usize {
    crate::sysprofile::channel_capacity()
}

/// Packets smoltcp produced that are waiting for room in the outbound
/// channel. Past this they are dropped (TCP retransmits them).
fn tx_hold_cap() -> usize {
    (app_queue() * 2).max(256)
}

/// New TCP socket with congestion control on. Without it smoltcp sends a full
/// peer window at once, overruns the tunnel queue and loses packets.
///
/// Reno, not Cubic: smoltcp 0.12's Cubic recomputes cwnd in `pre_transmit`
/// every 100 ms from a curve in *bytes* (C = 0.4, w_max starting at 2 KB), so
/// cwnd sits near one MSS for ~11 s after start or after any loss and then
/// grows by a few hundred bytes per second. Reno does slow start, halves on
/// retransmit timeout and grows by an MSS per ACK, which suits this path.
fn new_tcp_socket(rx: usize, tx: usize) -> tcp::Socket<'static> {
    let rx_buf = tcp::SocketBuffer::new(vec![0u8; rx]);
    let tx_buf = tcp::SocketBuffer::new(vec![0u8; tx]);
    let mut socket = tcp::Socket::new(rx_buf, tx_buf);
    socket.set_nagle_enabled(false);
    socket.set_congestion_control(tcp::CongestionControl::Reno);
    socket
}

const MAX_INGEST_PER_TICK: usize = 512;
const MAX_RECV_CHUNKS: usize = 128;
#[cfg(feature = "pow")]
const MAX_COMMANDS_PER_TICK: usize = 8;
#[cfg(feature = "pow")]
const MAX_APP_MESSAGES_PER_TICK: usize = 64;
const BACKPRESSURE_RETRY: std::time::Duration = std::time::Duration::from_millis(2);
const DROP_REPORT_STEP: usize = 512;
const HOLD_REPORT_EVERY: std::time::Duration = std::time::Duration::from_secs(10);
const MAX_IDLE_TICK: std::time::Duration = std::time::Duration::from_millis(250);

type OpenTcpResp = oneshot::Sender<std::result::Result<TcpConn, String>>;
type OpenUdpResp = oneshot::Sender<std::result::Result<UdpConn, String>>;

pub struct StackDevice {
    rx: VecDeque<Vec<u8>>,
    tx: VecDeque<Vec<u8>>,
    mtu: usize,
    ipv4_tcp_mtu: Option<usize>,
}

impl StackDevice {
    fn new(mtu: usize) -> Self {
        Self {
            rx: VecDeque::new(),
            tx: VecDeque::new(),
            mtu,
            ipv4_tcp_mtu: None,
        }
    }
}

pub struct StackRxToken(Vec<u8>);
pub struct StackTxToken<'a>(&'a mut VecDeque<Vec<u8>>, Option<usize>);

impl RxToken for StackRxToken {
    fn consume<R, F: FnOnce(&[u8]) -> R>(self, f: F) -> R {
        f(&self.0)
    }
}

impl<'a> TxToken for StackTxToken<'a> {
    fn consume<R, F: FnOnce(&mut [u8]) -> R>(self, len: usize, f: F) -> R {
        let mut buf = vec![0u8; len];
        let r = f(&mut buf);
        clamp_session_mss(&mut buf, self.1);
        self.0.push_back(buf);
        r
    }
}

fn clamp_session_mss(packet: &mut [u8], mtu: Option<usize>) {
    if let Some(mtu) = mtu {
        if packet.first().is_some_and(|b| b >> 4 == 4) { crate::tun::clamp_tcp_mss(packet, mtu); }
    }
}

impl Device for StackDevice {
    type RxToken<'a> = StackRxToken;
    type TxToken<'a> = StackTxToken<'a>;

    fn receive(&mut self, _t: Instant) -> Option<(Self::RxToken<'_>, Self::TxToken<'_>)> {
        let mut pkt = self.rx.pop_front()?;
        clamp_session_mss(&mut pkt, self.ipv4_tcp_mtu);
        Some((StackRxToken(pkt), StackTxToken(&mut self.tx, self.ipv4_tcp_mtu)))
    }

    fn transmit(&mut self, _t: Instant) -> Option<Self::TxToken<'_>> {
        Some(StackTxToken(&mut self.tx, self.ipv4_tcp_mtu))
    }

    fn capabilities(&self) -> DeviceCapabilities {
        let mut caps = DeviceCapabilities::default();
        caps.medium = Medium::Ip;
        caps.max_transmission_unit = self.mtu;
        caps.checksum.ipv4 = Checksum::Tx;
        caps.checksum.tcp = Checksum::Tx;
        caps.checksum.udp = Checksum::Tx;
        caps
    }
}

pub enum Cmd {
    OpenTcp {
        dst: SocketAddr,
        resp: OpenTcpResp,
    },
    OpenUdp {
        resp: OpenUdpResp,
    },
    SetAddrs {
        v4: Option<(Ipv4Addr, u8)>,
        v6: Option<(Ipv6Addr, u8)>,
    },
    /// Enable transparent TCP accept mode.
    /// When set, any incoming SYN to any destination is accepted,
    /// and the accepted connection is sent via the channel.
    EnableAccept {
        accept_tx: mpsc::Sender<AcceptedTcp>,
    },
}

/// An accepted TCP connection in transparent mode.
pub struct AcceptedTcp {
    /// The remote address that connected (the app's source).
    pub remote: SocketAddr,
    /// The local address (the destination the app was trying to reach).
    pub local: SocketAddr,
    /// The netstack TCP connection — use into_split() to get sender/receiver.
    pub conn: TcpConn,
}

struct UploadBudget {
    flow: Arc<Semaphore>,
    session: Arc<Semaphore>,
}

pub struct UploadChunk {
    bytes: bytes::Bytes,
    offset: usize,
    _flow: OwnedSemaphorePermit,
    _session: OwnedSemaphorePermit,
}

impl UploadBudget {
    async fn send(&self, id: usize, data: Vec<u8>, channel: &mpsc::Sender<DataIn>) -> Result<()> {
        // SOCKS normally supplies 16 KiB. Other callers can submit a longer HTTP head.
        let mut data = bytes::Bytes::from(data);
        while !data.is_empty() {
            let bytes = data.split_to(data.len().min(64 * 1024));
            let n = bytes.len() as u32;
            let flow = self.flow.clone().acquire_many_owned(n).await.map_err(|_| AetherError::Cancelled)?;
            let session = self.session.clone().acquire_many_owned(n).await.map_err(|_| AetherError::Cancelled)?;
            channel.send(DataIn::Budgeted(id, UploadChunk {
                bytes, offset: 0, _flow: flow, _session: session,
            })).await.map_err(|_| AetherError::Cancelled)?;
        }
        Ok(())
    }
}

pub enum DataIn {
    Budgeted(usize, UploadChunk),
    Tcp(usize, Vec<u8>),
    TcpClose(usize),
    Udp(usize, SocketAddr, Vec<u8>),
    UdpClose(usize),
}

pub struct TcpConn {
    budget: Option<UploadBudget>,
    pub id: usize,
    pub from_stack: mpsc::Receiver<Vec<u8>>,
    data_in: mpsc::Sender<DataIn>,
}

impl TcpConn {
    pub async fn send(&self, data: Vec<u8>) -> Result<()> {
        if let Some(budget) = &self.budget { return budget.send(self.id, data, &self.data_in).await; }
        self.data_in
            .send(DataIn::Tcp(self.id, data))
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::TcpClose(self.id)).await;
    }

    pub fn into_split(self) -> (TcpSender, mpsc::Receiver<Vec<u8>>) {
        (
            TcpSender {
                budget: self.budget,
                id: self.id,
                data_in: self.data_in,
            },
            self.from_stack,
        )
    }
}

pub struct TcpSender {
    budget: Option<UploadBudget>,
    id: usize,
    data_in: mpsc::Sender<DataIn>,
}

impl TcpSender {
    pub async fn send(&self, data: Vec<u8>) -> Result<()> {
        if let Some(budget) = &self.budget { return budget.send(self.id, data, &self.data_in).await; }
        self.data_in
            .send(DataIn::Tcp(self.id, data))
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::TcpClose(self.id)).await;
    }
}

pub struct UdpConn {
    pub id: usize,
    pub from_stack: mpsc::Receiver<(SocketAddr, Vec<u8>)>,
    data_in: mpsc::Sender<DataIn>,
}

impl UdpConn {
    pub async fn send_to(&self, dst: SocketAddr, data: Vec<u8>) -> Result<()> {
        self.data_in
            .send(DataIn::Udp(self.id, dst, data))
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::UdpClose(self.id)).await;
    }

    pub fn into_split(self) -> (UdpSender, mpsc::Receiver<(SocketAddr, Vec<u8>)>) {
        (
            UdpSender {
                id: self.id,
                data_in: self.data_in,
            },
            self.from_stack,
        )
    }
}

pub struct UdpSender {
    id: usize,
    data_in: mpsc::Sender<DataIn>,
}

impl UdpSender {
    pub async fn send_to(&self, dst: SocketAddr, data: Vec<u8>) -> Result<()> {
        self.data_in
            .send(DataIn::Udp(self.id, dst, data))
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::UdpClose(self.id)).await;
    }
}

#[derive(Clone)]
pub struct StackHandle {
    cmd_tx: mpsc::Sender<Cmd>,
}

impl StackHandle {
    pub async fn open_tcp(&self, dst: SocketAddr) -> Result<TcpConn> {
        let (resp_tx, resp_rx) = oneshot::channel();
        self.cmd_tx
            .send(Cmd::OpenTcp { dst, resp: resp_tx })
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))?;
        resp_rx
            .await
            .map_err(|_| AetherError::Other("netstack dropped".into()))?
            .map_err(AetherError::Other)
    }

    pub async fn open_udp(&self) -> Result<UdpConn> {
        let (resp_tx, resp_rx) = oneshot::channel();
        self.cmd_tx
            .send(Cmd::OpenUdp { resp: resp_tx })
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))?;
        resp_rx
            .await
            .map_err(|_| AetherError::Other("netstack dropped".into()))?
            .map_err(AetherError::Other)
    }

    pub async fn set_addrs(
        &self,
        v4: Option<(Ipv4Addr, u8)>,
        v6: Option<(Ipv6Addr, u8)>,
    ) -> Result<()> {
        self.cmd_tx
            .send(Cmd::SetAddrs { v4, v6 })
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))
    }

    /// Enable transparent TCP accept mode.
    /// Returns a receiver that yields accepted TCP connections.
    pub async fn enable_accept(&self) -> Result<mpsc::Receiver<AcceptedTcp>> {
        let (accept_tx, accept_rx) = mpsc::channel(app_queue());
        self.cmd_tx
            .send(Cmd::EnableAccept { accept_tx })
            .await
            .map_err(|_| AetherError::Other("netstack closed".into()))?;
        Ok(accept_rx)
    }
}

struct TcpState {
    queued: VecDeque<UploadChunk>,
    handle: SocketHandle,
    to_app: mpsc::Sender<Vec<u8>>,
    from_stack_rx: Option<mpsc::Receiver<Vec<u8>>>,
    connect_resp: Option<OpenTcpResp>,
    pending: Vec<u8>,
    established: bool,
    half_closed: bool,
}

struct UdpState {
    handle: SocketHandle,
    to_app: mpsc::Sender<(SocketAddr, Vec<u8>)>,
}

#[cfg(feature = "pow")]
#[derive(Default)]
struct DownloadWait {
    pending: FuturesUnordered<Abortable<BoxFuture<'static, usize>>>,
    waiting: HashMap<usize, AbortHandle>,
}

#[cfg(feature = "pow")]
impl DownloadWait {
    fn watch<T: Send + 'static>(&mut self, id: usize, sender: &mpsc::Sender<T>) {
        self.waiting.entry(id).or_insert_with(|| {
            let sender = sender.clone();
            let (wait, abort) = abortable(async move {
                // The stack is the only sender. Return capacity before it drains the socket.
                drop(sender.reserve_owned().await);
                id
            }.boxed());
            self.pending.push(wait);
            abort
        });
    }

    fn cancel(&mut self, id: usize) {
        if let Some(abort) = self.waiting.remove(&id) {
            abort.abort();
        }
    }

    async fn ready(&mut self) {
        while let Some(ready) = self.pending.next().await {
            if let Ok(id) = ready {
                self.waiting.remove(&id);
                return;
            }
        }
        std::future::pending::<()>().await;
    }
}

pub struct NetStack {
    upload_budget: Option<Arc<Semaphore>>,
    #[cfg(feature = "pow")]
    download_wait: DownloadWait,
    iface: Interface,
    device: StackDevice,
    sockets: SocketSet<'static>,
    tcp_conns: HashMap<usize, TcpState>,
    udp_conns: HashMap<usize, UdpState>,
    next_id: usize,
    next_port: u16,
    data_in_tx: mpsc::Sender<DataIn>,
    /// When set, incoming TCP SYNs are auto-accepted and yielded here.
    accept_tx: Option<mpsc::Sender<AcceptedTcp>>,
}

fn strip_cidr(s: &str) -> &str {
    match s.split_once('/') {
        Some((ip, _)) => ip,
        None => s,
    }
}

fn to_ip_address(ip: IpAddr) -> IpAddress {
    match ip {
        IpAddr::V4(v4) => IpAddress::Ipv4(Ipv4Address::from(v4)),
        IpAddr::V6(v6) => IpAddress::Ipv6(Ipv6Address::from(v6)),
    }
}

fn to_ip_endpoint(addr: SocketAddr) -> IpEndpoint {
    IpEndpoint::new(to_ip_address(addr.ip()), addr.port())
}

fn cidr_prefix(s: &str) -> Option<u8> {
    s.split_once('/').and_then(|(_, p)| p.parse().ok())
}

fn parse_v4(s: &str) -> Result<Option<(Ipv4Addr, u8)>> {
    if s.is_empty() {
        return Ok(None);
    }
    let ip: Ipv4Addr = strip_cidr(s)
        .parse()
        .map_err(|_| AetherError::Other(format!("bad ipv4 {s}")))?;
    Ok(Some((ip, cidr_prefix(s).unwrap_or(32))))
}

fn parse_v6(s: &str) -> Result<Option<(Ipv6Addr, u8)>> {
    if s.is_empty() {
        return Ok(None);
    }
    let ip: Ipv6Addr = strip_cidr(s)
        .parse()
        .map_err(|_| AetherError::Other(format!("bad ipv6 {s}")))?;
    Ok(Some((ip, cidr_prefix(s).unwrap_or(128))))
}

fn routable_prefix_v4(p: u8) -> u8 {
    if p >= 31 {
        24
    } else {
        p
    }
}

fn routable_prefix_v6(p: u8) -> u8 {
    if p >= 127 {
        64
    } else {
        p
    }
}

fn apply_addrs(iface: &mut Interface, v4: Option<(Ipv4Addr, u8)>, v6: Option<(Ipv6Addr, u8)>) {
    iface.update_ip_addrs(|addrs| {
        addrs.clear();
        if let Some((ip, p)) = v4 {
            let _ = addrs.push(IpCidr::new(
                IpAddress::Ipv4(Ipv4Address::from(ip)),
                routable_prefix_v4(p),
            ));
        }
        if let Some((ip, p)) = v6 {
            let _ = addrs.push(IpCidr::new(
                IpAddress::Ipv6(Ipv6Address::from(ip)),
                routable_prefix_v6(p),
            ));
        }
    });

    if let Some((ip, _)) = v4 {
        let o = ip.octets();
        let host = if o[3] == 1 { 2 } else { 1 };
        let gw = Ipv4Address::new(o[0], o[1], o[2], host);
        let _ = iface.routes_mut().add_default_ipv4_route(gw);
    }
    if let Some((ip, _)) = v6 {
        let mut o = ip.octets();
        o[15] = if o[15] == 1 { 2 } else { 1 };
        let _ = iface
            .routes_mut()
            .add_default_ipv6_route(Ipv6Address::from(o));
    }
}

fn endpoint_to_socketaddr(ep: IpEndpoint) -> SocketAddr {
    let ip = match ep.addr {
        IpAddress::Ipv4(v4) => IpAddr::V4(v4.into()),
        IpAddress::Ipv6(v6) => IpAddr::V6(v6.into()),
    };
    SocketAddr::new(ip, ep.port)
}

pub fn spawn(
    ipv4: &str,
    ipv6: &str,
    mtu: usize,
    inbound_rx: mpsc::Receiver<Vec<u8>>,
    outbound_tx: mpsc::Sender<Vec<u8>>,
) -> Result<StackHandle> {
    spawn_with_ipv4_mtu(ipv4, ipv6, mtu, inbound_rx, outbound_tx, None)
}

pub fn spawn_with_ipv4_mtu(
    ipv4: &str,
    ipv6: &str,
    mtu: usize,
    inbound_rx: mpsc::Receiver<Vec<u8>>,
    outbound_tx: mpsc::Sender<Vec<u8>>,
    verified_mtu: Option<usize>,
) -> Result<StackHandle> {
    let mut device = StackDevice::new(mtu);
    device.ipv4_tcp_mtu = verified_mtu.filter(|size| *size < mtu);

    let config = Config::new(HardwareAddress::Ip);
    let mut iface = Interface::new(config, &mut device, Instant::now());

    let v4 = parse_v4(ipv4)?;
    let v6 = parse_v6(ipv6)?;
    apply_addrs(&mut iface, v4, v6);

    let (cmd_tx, cmd_rx) = mpsc::channel(256);
    let (data_in_tx, data_in_rx) = mpsc::channel(app_queue());

    let stack = NetStack {
        upload_budget: Some(Arc::new(Semaphore::new(2 * 1024 * 1024))),
        #[cfg(feature = "pow")]
        download_wait: DownloadWait::default(),
        iface,
        device,
        sockets: SocketSet::new(Vec::new()),
        tcp_conns: HashMap::new(),
        udp_conns: HashMap::new(),
        next_id: 1,
        next_port: 49152,
        data_in_tx: data_in_tx.clone(),
        accept_tx: None,
    };

    tokio::spawn(run(stack, cmd_rx, data_in_rx, inbound_rx, outbound_tx));

    Ok(StackHandle { cmd_tx })
}

fn alloc_port(p: &mut u16) -> u16 {
    let port = *p;
    *p = if port >= 65000 { 49152 } else { port + 1 };
    port
}

async fn run(
    mut s: NetStack,
    mut cmd_rx: mpsc::Receiver<Cmd>,
    mut data_in_rx: mpsc::Receiver<DataIn>,
    mut inbound_rx: mpsc::Receiver<Vec<u8>>,
    outbound_tx: mpsc::Sender<Vec<u8>>,
) -> Result<()> {
    let mut rx_total = 0u64;
    let mut tx_total = 0u64;
    let mut last_report = std::time::Instant::now();
    let mut tx_dropped: usize = 0;
    let mut next_drop_report: usize = DROP_REPORT_STEP;
    let mut outbound_closed = false;
    let mut held_events: u64 = 0;
    let mut held_peak: usize = 0;
    let mut last_hold_report = std::time::Instant::now();
    let mut socket_ids = Vec::new();

    loop {
        #[cfg(feature = "pow")]
        {
            // The ingress arm is biased for packet throughput. Give app work a bounded
            // turn before each ingress batch even when that arm is always ready.
            for _ in 0..MAX_COMMANDS_PER_TICK {
                match cmd_rx.try_recv() {
                    Ok(cmd) => handle_cmd(&mut s, cmd),
                    Err(mpsc::error::TryRecvError::Disconnected) => return Ok(()),
                    Err(mpsc::error::TryRecvError::Empty) => break,
                }
            }
            for _ in 0..MAX_APP_MESSAGES_PER_TICK {
                let Ok(data) = data_in_rx.try_recv() else { break };
                handle_data(&mut s, data);
            }
        }

        let now = Instant::now();
        let poll_outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            s.iface.poll(now, &mut s.device, &mut s.sockets);
        }));
        if poll_outcome.is_err() {
            s.device.rx.clear();
            s.device.tx.clear();
        }
        let tcp_busy = service_tcp(&mut s, &mut socket_ids);
        let udp_busy = service_udp(&mut s, &mut socket_ids);
        let flush = flush_tx(&mut s, &outbound_tx, tx_hold_cap());
        tx_total = tx_total.saturating_add(flush.sent);
        let dropped = flush.dropped;
        if flush.closed {
            outbound_closed = true;
        }
        if flush.held > 0 {
            held_events += 1;
            held_peak = held_peak.max(flush.held);
        }
        if held_events > 0 && last_hold_report.elapsed() >= HOLD_REPORT_EVERY {
            log::debug!(
                "[netstack] outbound backpressure: waited {held_events} times, peak {held_peak} packets queued"
            );
            held_events = 0;
            held_peak = 0;
            last_hold_report = std::time::Instant::now();
        }

        if last_report.elapsed() >= std::time::Duration::from_millis(1000) {
            ffi::emit_traffic(tx_total, rx_total);
            if rx_total == 0 && tx_total == 0 {
                // Diagnostic: log when no traffic flows (helps debug "Degraded" status)
                let conns = s.tcp_conns.len() + s.udp_conns.len();
                log::debug!("[netstack] no traffic: tcp+udp conns={conns}");
            }
            last_report = std::time::Instant::now();
        }

        if dropped > 0 {
            tx_dropped = tx_dropped.saturating_add(dropped);
            if tx_dropped >= next_drop_report || tx_dropped == dropped {
                next_drop_report = tx_dropped + DROP_REPORT_STEP;
                let message = format!(
                    "[netstack] dropped {tx_dropped} outbound packets (tunnel queue full past {} held)",
                    tx_hold_cap()
                );
                log::info!("{message}");
                ffi::record_log(message);
            }
        }

        let delay = if !cfg!(feature = "pow") && (tcp_busy || udp_busy) {
            Some(BACKPRESSURE_RETRY)
        } else {
            let polled = s
                .iface
                .poll_delay(Instant::now(), &s.sockets)
                .map(|d| std::time::Duration::from_micros(d.total_micros()));

            if s.tcp_conns.is_empty() && s.udp_conns.is_empty() {
                polled
            } else {
                Some(polled.map_or(MAX_IDLE_TICK, |d| d.min(MAX_IDLE_TICK)))
            }
        };

        #[cfg(feature = "pow")]
        let download_ready = s.download_wait.ready();
        #[cfg(not(feature = "pow"))]
        let download_ready = std::future::pending::<()>();

        tokio::select! {
            biased;

            _ = download_ready => {}

            maybe = inbound_rx.recv() => {
                match maybe {
                    Some(pkt) => {
                        rx_total += pkt.len() as u64;

                        // Diagnostic: prove the TUN bridge is delivering packets.
                        //
                        // Goes to log::debug!, not ffi::record_log. record_log crosses
                        // the JNI boundary, appends to a file and pushes onto the
                        // in-app ring buffer, and this arm fires on *every* inbound
                        // packet until 5KB has flowed — in the field log that was
                        // ~25 lines in a single second at connect time, each one
                        // waking the app process to write to storage while the
                        // handshake is the only thing that should be running. The
                        // information is worth keeping for a logcat session; it is
                        // not worth a file write per packet on a phone battery.
                        if rx_total < 5000 {
                            let pkt_len = pkt.len();
                            let proto_str = if pkt_len > 9 {
                                match pkt[9] { 6 => "TCP", 17 => "UDP", _ => "other" }
                            } else { "?" };
                            log::debug!("[netstack] RX {pkt_len}B {proto_str} (total={rx_total})");
                        }

                        // Transparent accept: intercept TCP SYN before feeding to netstack.
                        // When accept mode is on, create a listening socket for the SYN's
                        // destination, then feed the packet so smoltcp can accept it.
                        if s.accept_tx.is_some() && is_tcp_syn(&pkt) {
                            if let Some((dst_ip, dst_port, src_ip, src_port)) = parse_tcp_syn(&pkt) {
                                // Create a listening socket for this destination
                                // Transparent accept serves many short app
                                // connections: normal buffers.
                                let mut socket = new_tcp_socket(tcp_buf(), tcp_buf());

                                let local_ep = IpEndpoint::new(to_ip_address(dst_ip), dst_port);
                                if socket.listen(local_ep).is_ok() {
                                    let handle = s.sockets.add(socket);
                                    let id = s.next_id;
                                    s.next_id += 1;
                                    let (to_app_tx, to_app_rx) = mpsc::channel(app_queue());
                                    s.tcp_conns.insert(
                                        id,
                                        TcpState {
                                            handle,
                                            to_app: to_app_tx,
                                            from_stack_rx: Some(to_app_rx),
                                            connect_resp: None, // not from open_tcp
                                            queued: VecDeque::new(),
                                            pending: Vec::new(),
                                            established: false,
                                            half_closed: false,
                                        },
                                    );
                                    log::debug!(
                                        "[netstack] listening for SYN to {dst_ip}:{dst_port} (id={id})"
                                    );
                                }
                                // Feed the packet so smoltcp can accept it
                                s.device.rx.push_back(pkt);
                            } else {
                                s.device.rx.push_back(pkt);
                            }
                        } else {
                            s.device.rx.push_back(pkt);
                        }

                        let mut n = 0;
                        while n < MAX_INGEST_PER_TICK {
                            match inbound_rx.try_recv() {
                                Ok(p) => {
                                    rx_total += p.len() as u64;
                                    s.device.rx.push_back(p);
                                    n += 1;
                                }
                                Err(_) => break,
                            }
                        }
                    }
                    None => return Ok(()),
                }
            }

            // Packets are waiting for the tunnel: wake as soon as it has room
            // instead of dropping them. Never blocks the other arms.
            permit = outbound_tx.reserve(), if !outbound_closed && !s.device.tx.is_empty() => {
                match permit {
                    Ok(permit) => {
                        if let Some(pkt) = s.device.tx.pop_front() {
                            tx_total = tx_total.saturating_add(pkt.len() as u64);
                            permit.send(pkt);
                        }
                    }
                    Err(_) => {
                        outbound_closed = true;
                        s.device.tx.clear();
                    }
                }
            }

            maybe = cmd_rx.recv() => {
                match maybe {
                    Some(cmd) => handle_cmd(&mut s, cmd),
                    None => return Ok(()),
                }
            }

            maybe = data_in_rx.recv() => {
                if let Some(d) = maybe {
                    handle_data(&mut s, d);
                    #[cfg(not(feature = "pow"))]
                    while let Ok(d2) = data_in_rx.try_recv() {
                        handle_data(&mut s, d2);
                    }
                }
            }

            _ = sleep_opt(delay) => {}
        }
    }
}

async fn sleep_opt(delay: Option<std::time::Duration>) {
    match delay {
        Some(d) => tokio::time::sleep(d).await,
        None => std::future::pending::<()>().await,
    }
}

fn handle_cmd(s: &mut NetStack, cmd: Cmd) {
    match cmd {
        Cmd::OpenTcp { dst, resp } => {
            let (rx, tx) = crate::sysprofile::netstack_tcp_outbound_buffers();
            let mut socket = new_tcp_socket(rx, tx);

            let local_port = alloc_port(&mut s.next_port);
            let remote = to_ip_endpoint(dst);

            if let Err(e) = socket.connect(s.iface.context(), remote, local_port) {
                let _ = resp.send(Err(format!("connect: {e:?}")));
                return;
            }

            let handle = s.sockets.add(socket);
            let id = s.next_id;
            s.next_id += 1;

            let (to_app_tx, to_app_rx) = mpsc::channel(app_queue());

            s.tcp_conns.insert(
                id,
                TcpState {
                    handle,
                    to_app: to_app_tx,
                    from_stack_rx: Some(to_app_rx),
                    connect_resp: Some(resp),
                    queued: VecDeque::new(),
                    pending: Vec::new(),
                    established: false,
                    half_closed: false,
                },
            );
            log::debug!(
                "[netstack] tcp id={id} to {dst}: outbound buffers rx={}KB tx={}KB",
                rx / 1024,
                tx / 1024,
            );
        }
        Cmd::OpenUdp { resp } => {
            let rx_meta = vec![udp::PacketMetadata::EMPTY; udp_meta()];
            let tx_meta = vec![udp::PacketMetadata::EMPTY; udp_meta()];
            let rx_buf = udp::PacketBuffer::new(rx_meta, vec![0u8; udp_buf()]);
            let tx_buf = udp::PacketBuffer::new(tx_meta, vec![0u8; udp_buf()]);
            let mut socket = udp::Socket::new(rx_buf, tx_buf);

            let local_port = alloc_port(&mut s.next_port);
            if let Err(e) = socket.bind(local_port) {
                let _ = resp.send(Err(format!("bind: {e:?}")));
                return;
            }

            let handle = s.sockets.add(socket);
            let id = s.next_id;
            s.next_id += 1;

            let (to_app_tx, to_app_rx) = mpsc::channel(app_queue());
            s.udp_conns.insert(
                id,
                UdpState {
                    handle,
                    to_app: to_app_tx,
                },
            );

            let conn = UdpConn {
                id,
                from_stack: to_app_rx,
                data_in: s.data_in_tx.clone(),
            };
            let _ = resp.send(Ok(conn));
        }
        Cmd::SetAddrs { v4, v6 } => {
            apply_addrs(&mut s.iface, v4, v6);
            log::info!("netstack addresses synchronized from edge capsule");
        }
        Cmd::EnableAccept { accept_tx } => {
            s.accept_tx = Some(accept_tx);
            log::info!("netstack transparent TCP accept mode enabled");
        }
    }
}

fn handle_data(s: &mut NetStack, d: DataIn) {
    match d {
        DataIn::Budgeted(id, chunk) => {
            if let Some(st) = s.tcp_conns.get_mut(&id) { st.queued.push_back(chunk); }
        }
        DataIn::Tcp(id, data) => {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                st.pending.extend_from_slice(&data);
            }
        }
        DataIn::TcpClose(id) => {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                st.half_closed = true;
            }
        }
        DataIn::Udp(id, dst, data) => {
            if let Some(st) = s.udp_conns.get(&id) {
                let sock = s.sockets.get_mut::<udp::Socket>(st.handle);
                let _ = sock.send_slice(&data, to_ip_endpoint(dst));
            }
        }
        DataIn::UdpClose(id) => {
            if let Some(st) = s.udp_conns.remove(&id) {
                #[cfg(feature = "pow")]
                s.download_wait.cancel(id);
                s.sockets.remove(st.handle);
            }
        }
    }
}

fn service_tcp(s: &mut NetStack, ids: &mut Vec<usize>) -> bool {
    let mut backpressured = false;
    ids.clear();
    ids.extend(s.tcp_conns.keys().copied());

    for &id in &*ids {
        let handle = match s.tcp_conns.get(&id) {
            Some(st) => st.handle,
            None => continue,
        };

        let state = s.sockets.get_mut::<tcp::Socket>(handle).state();
        if !s.tcp_conns[&id].established && state == tcp::State::Established {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                st.established = true;
                if let (Some(resp), Some(rx)) = (st.connect_resp.take(), st.from_stack_rx.take()) {
                    // This is from open_tcp() — send via oneshot
                    let conn = TcpConn {
                        budget: s.upload_budget.as_ref().map(|session| UploadBudget {
                            flow: Arc::new(Semaphore::new(256 * 1024)), session: session.clone(),
                        }),
                        id,
                        from_stack: rx,
                        data_in: s.data_in_tx.clone(),
                    };
                    let _ = resp.send(Ok(conn));
                } else if let Some(rx) = st.from_stack_rx.take() {
                    // This is from transparent accept — send via accept channel
                    let conn = TcpConn {
                        budget: s.upload_budget.as_ref().map(|session| UploadBudget {
                            flow: Arc::new(Semaphore::new(256 * 1024)), session: session.clone(),
                        }),
                        id,
                        from_stack: rx,
                        data_in: s.data_in_tx.clone(),
                    };

                    // Get the remote/local endpoint from the socket
                    let socket = s.sockets.get_mut::<tcp::Socket>(handle);
                    let remote = socket.remote_endpoint()
                        .map(endpoint_to_socketaddr)
                        .unwrap_or_else(|| "0.0.0.0:0".parse().unwrap());
                    let local = socket.local_endpoint()
                        .map(endpoint_to_socketaddr)
                        .unwrap_or_else(|| "0.0.0.0:0".parse().unwrap());

                    if let Some(accept_tx) = &s.accept_tx {
                        let accepted = AcceptedTcp {
                            remote,
                            local,
                            conn,
                        };
                        // Use try_send to avoid blocking the poll loop
                        let _ = accept_tx.try_send(accepted);
                    }
                }
            }
        }

        if !s.tcp_conns[&id].established
            && matches!(state, tcp::State::Closed | tcp::State::TimeWait)
        {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                if let Some(resp) = st.connect_resp.take() {
                    let _ = resp.send(Err("connection refused".into()));
                }
            }
            s.sockets.remove(handle);
            s.tcp_conns.remove(&id);
            #[cfg(feature = "pow")]
            s.download_wait.cancel(id);
            continue;
        }

        {
            let socket = s.sockets.get_mut::<tcp::Socket>(handle);
            if socket.can_send() {
                let st = s.tcp_conns.get_mut(&id).unwrap();
                while let Some(chunk) = st.queued.front_mut() {
                    let sent = socket.send_slice(&chunk.bytes[chunk.offset..]).unwrap_or(0);
                    chunk.offset += sent;
                    if chunk.offset < chunk.bytes.len() { break; }
                    st.queued.pop_front();
                }
                if !st.pending.is_empty() {
                    let sent = socket.send_slice(&st.pending).unwrap_or(0);
                    if sent > 0 {
                        st.pending.drain(0..sent);
                    }
                }
            }
        }

        {
            let st = &s.tcp_conns[&id];
            let pending_empty = st.pending.is_empty() && st.queued.is_empty();
            let half = s.tcp_conns[&id].half_closed;
            if half && pending_empty {
                s.sockets.get_mut::<tcp::Socket>(handle).close();
            }
        }

        let to_app = &s.tcp_conns[&id].to_app;
        let mut app_gone = cfg!(feature = "pow") && to_app.is_closed();
        let mut delivered = 0;

        while !app_gone && delivered < MAX_RECV_CHUNKS {
            let socket = s.sockets.get_mut::<tcp::Socket>(handle);
            if cfg!(feature = "pow") && !socket.can_recv() {
                break;
            }
            let permit = match to_app.try_reserve() {
                Ok(permit) => permit,
                Err(mpsc::error::TrySendError::Full(())) => {
                    #[cfg(feature = "pow")]
                    s.download_wait.watch(id, to_app);
                    backpressured = true;
                    break;
                }
                Err(mpsc::error::TrySendError::Closed(())) => {
                    app_gone = true;
                    break;
                }
            };

            if !socket.can_recv() {
                break;
            }
            let chunk = match socket.recv(|buf| {
                let v = buf.to_vec();
                (v.len(), v)
            }) {
                Ok(v) if !v.is_empty() => v,
                _ => break,
            };
            permit.send(chunk);
            delivered += 1;
        }

        if app_gone {
            s.sockets.get_mut::<tcp::Socket>(handle).close();
        }

        let socket = s.sockets.get_mut::<tcp::Socket>(handle);
        let st_state = socket.state();
        if matches!(st_state, tcp::State::CloseWait) && s.tcp_conns[&id].queued.is_empty() {
            socket.close();
        }
        if matches!(st_state, tcp::State::Closed) && s.tcp_conns[&id].established {
            #[cfg(feature = "pow")]
            if !app_gone && socket.can_recv() {
                // Acknowledging our FIN can close TCP while the app still has bytes to read.
                let state = s.tcp_conns.get_mut(&id).unwrap();
                state.queued.clear();
                state.pending.clear();
                continue;
            }
            s.sockets.remove(handle);
            s.tcp_conns.remove(&id);
            #[cfg(feature = "pow")]
            s.download_wait.cancel(id);
        }
    }

    backpressured
}

// ─── Helpers for transparent TCP accept ──────────────────────────

/// Check if a raw IP packet is a TCP SYN (not ACK).
fn is_tcp_syn(pkt: &[u8]) -> bool {
    if pkt.len() < 40 { return false; }
    let version = pkt[0] >> 4;
    if version != 4 { return false; }
    let proto = pkt[9];
    if proto != 6 { return false; }
    let ihl = ((pkt[0] & 0x0f) as usize) * 4;
    if pkt.len() < ihl + 20 { return false; }
    let tcp = &pkt[ihl..];
    let flags = tcp[13];
    // SYN only (bit 1 set, bit 4 not set)
    (flags & 0x02) != 0 && (flags & 0x10) == 0
}

/// Parse a TCP SYN packet and return (dst_ip, dst_port, src_ip, src_port).
fn parse_tcp_syn(pkt: &[u8]) -> Option<(IpAddr, u16, IpAddr, u16)> {
    if pkt.len() < 40 { return None; }
    let version = pkt[0] >> 4;
    if version != 4 { return None; }
    let ihl = ((pkt[0] & 0x0f) as usize) * 4;
    if pkt.len() < ihl + 20 { return None; }
    let src_ip = IpAddr::V4(Ipv4Addr::new(pkt[12], pkt[13], pkt[14], pkt[15]));
    let dst_ip = IpAddr::V4(Ipv4Addr::new(pkt[16], pkt[17], pkt[18], pkt[19]));
    let tcp = &pkt[ihl..];
    let src_port = u16::from_be_bytes([tcp[0], tcp[1]]);
    let dst_port = u16::from_be_bytes([tcp[2], tcp[3]]);
    Some((dst_ip, dst_port, src_ip, src_port))
}

fn service_udp(s: &mut NetStack, ids: &mut Vec<usize>) -> bool {
    let mut backpressured = false;
    ids.clear();
    ids.extend(s.udp_conns.keys().copied());

    for &id in &*ids {
        let handle = match s.udp_conns.get(&id) {
            Some(st) => st.handle,
            None => continue,
        };

        let to_app = &s.udp_conns[&id].to_app;
        if to_app.is_closed() {
            s.udp_conns.remove(&id);
            #[cfg(feature = "pow")]
            s.download_wait.cancel(id);
            s.sockets.remove(handle);
            continue;
        }
        let mut delivered = 0;

        while delivered < MAX_RECV_CHUNKS {
            let socket = s.sockets.get_mut::<udp::Socket>(handle);
            if cfg!(feature = "pow") && !socket.can_recv() {
                break;
            }
            let permit = match to_app.try_reserve() {
                Ok(permit) => permit,
                Err(mpsc::error::TrySendError::Full(())) => {
                    #[cfg(feature = "pow")]
                    s.download_wait.watch(id, to_app);
                    backpressured = true;
                    break;
                }
                Err(mpsc::error::TrySendError::Closed(())) => break,
            };

            if !socket.can_recv() {
                break;
            }
            match socket.recv() {
                Ok((data, meta)) => {
                    permit.send((endpoint_to_socketaddr(meta.endpoint), data.to_vec()));
                    delivered += 1;
                }
                Err(_) => break,
            }
        }
    }

    backpressured
}

struct Flush {
    sent: u64,
    /// Packets still queued because the outbound channel is full.
    held: usize,
    /// Packets dropped because the held queue went past its cap.
    dropped: usize,
    closed: bool,
}

/// Moves smoltcp's output into the tunnel channel. When the channel is full the
/// rest stays queued (in order) for the run loop to send once there is room;
/// only packets past `hold_cap` are dropped. Never awaits.
fn flush_tx(s: &mut NetStack, outbound_tx: &mpsc::Sender<Vec<u8>>, hold_cap: usize) -> Flush {
    let mut sent = 0u64;
    let mut closed = false;
    while let Some(pkt) = s.device.tx.pop_front() {
        let len = pkt.len() as u64;
        match outbound_tx.try_send(pkt) {
            Ok(()) => sent = sent.saturating_add(len),
            Err(mpsc::error::TrySendError::Full(pkt)) => {
                s.device.tx.push_front(pkt);
                break;
            }
            Err(mpsc::error::TrySendError::Closed(_)) => {
                closed = true;
                s.device.tx.clear();
                break;
            }
        }
    }
    let mut dropped = 0;
    while s.device.tx.len() > hold_cap {
        s.device.tx.pop_back();
        dropped += 1;
    }
    Flush {
        sent,
        held: s.device.tx.len(),
        dropped,
        closed,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration as StdDuration;

    #[tokio::test]
    async fn upload_waits_for_both_budgets_and_releases_on_cancel_or_drop() {
        let session = Arc::new(Semaphore::new(8));
        let flow = Arc::new(Semaphore::new(6));
        let budget = UploadBudget { flow: flow.clone(), session: session.clone() };
        let (tx, mut rx) = mpsc::channel(8);
        budget.send(1, vec![1; 6], &tx).await.unwrap();
        let first = rx.recv().await.unwrap();
        assert_eq!(flow.available_permits(), 0);
        let second = UploadBudget { flow: Arc::new(Semaphore::new(6)), session: session.clone() };
        {
            let blocked = second.send(2, vec![2; 3], &tx);
            tokio::pin!(blocked);
            assert!(tokio::time::timeout(StdDuration::from_millis(10), &mut blocked).await.is_err());
        }
        assert_eq!(second.flow.available_permits(), 6);
        assert_eq!(session.available_permits(), 2);
        drop(first);
        budget.send(1, vec![3; 4], &tx).await.unwrap();
        match rx.recv().await.unwrap() {
            DataIn::Budgeted(1, chunk) => assert_eq!(&chunk.bytes[..], &[3; 4]),
            _ => panic!("unexpected upload message"),
        }
        drop(rx);
        assert!(budget.send(1, vec![4; 6], &tx).await.is_err());
        assert_eq!(flow.available_permits(), 6);
        assert_eq!(session.available_permits(), 8);
    }

    fn udp_ip_packet(payload_len: usize) -> Vec<u8> {
        let total = 20 + 8 + payload_len;
        let mut pkt = vec![0u8; total];
        pkt[0] = 0x45;
        pkt[2] = (total >> 8) as u8;
        pkt[3] = (total & 0xff) as u8;
        pkt[8] = 64;
        pkt[9] = 17;
        pkt[12..16].copy_from_slice(&[10, 0, 0, 9]);
        pkt[16..20].copy_from_slice(&[198, 18, 0, 1]);
        pkt[20..22].copy_from_slice(&5555u16.to_be_bytes());
        pkt[22..24].copy_from_slice(&9999u16.to_be_bytes());
        let udp_len = (8 + payload_len) as u16;
        pkt[24..26].copy_from_slice(&udp_len.to_be_bytes());
        pkt
    }

    #[cfg(feature = "pow")]
    #[tokio::test]
    async fn a_queued_command_is_processed_before_the_inbound_batch() {
        let (inbound_tx, inbound_rx) = mpsc::channel(64);
        let (outbound_tx, _outbound_rx) = mpsc::channel(64);
        let stack = spawn("198.18.0.1", "", 1400, inbound_rx, outbound_tx).unwrap();
        let (resp, response) = oneshot::channel();
        stack.cmd_tx.try_send(Cmd::OpenUdp { resp }).unwrap();
        for _ in 0..64 {
            let mut packet = udp_ip_packet(8);
            packet[22..24].copy_from_slice(&49152u16.to_be_bytes());
            inbound_tx.try_send(packet).unwrap();
        }

        let mut connection = response.await.unwrap().unwrap();
        let (_, payload) = tokio::time::timeout(StdDuration::from_millis(100), connection.from_stack.recv())
            .await
            .expect("the pending command should open the socket before the inbound batch")
            .unwrap();
        assert_eq!(payload, [0; 8]);
    }

    #[cfg(feature = "pow")]
    #[tokio::test]
    async fn a_udp_consumer_freeing_space_wakes_the_stack() {
        use futures::task::{waker, ArcWake};
        use std::{future::Future, sync::atomic::{AtomicBool, Ordering}, task::Context};

        struct Wake(AtomicBool);
        impl ArcWake for Wake {
            fn wake_by_ref(wake: &Arc<Self>) {
                wake.0.store(true, Ordering::Relaxed);
            }
        }

        let mut device = StackDevice::new(1400);
        let mut iface = Interface::new(Config::new(HardwareAddress::Ip), &mut device, Instant::now());
        apply_addrs(&mut iface, Some((Ipv4Addr::new(198, 18, 0, 1), 24)), None);
        let (_cmd_tx, cmd_rx) = mpsc::channel(1);
        let (data_in_tx, data_in_rx) = mpsc::channel(1);
        let (_inbound_tx, inbound_rx) = mpsc::channel(1);
        let (outbound_tx, _outbound_rx) = mpsc::channel(1);
        let mut stack = NetStack {
            upload_budget: None,
            download_wait: DownloadWait::default(),
            iface,
            device,
            sockets: SocketSet::new(Vec::new()),
            tcp_conns: HashMap::new(),
            udp_conns: HashMap::new(),
            next_id: 0,
            next_port: 9999,
            data_in_tx,
            accept_tx: None,
        };
        let (resp, _response) = oneshot::channel();
        handle_cmd(&mut stack, Cmd::OpenUdp { resp });
        let (to_app, mut from_stack) = mpsc::channel(1);
        to_app.try_send(("10.0.0.9:5555".parse().unwrap(), vec![1])).unwrap();
        stack.udp_conns.get_mut(&0).unwrap().to_app = to_app;
        stack.device.rx.push_back(udp_ip_packet(8));

        let stack = run(stack, cmd_rx, data_in_rx, inbound_rx, outbound_tx);
        tokio::pin!(stack);
        let wake = Arc::new(Wake(AtomicBool::new(false)));
        let waker = waker(wake.clone());
        let mut cx = Context::from_waker(&waker);
        assert!(stack.as_mut().poll(&mut cx).is_pending());
        wake.0.store(false, Ordering::Relaxed);

        assert_eq!(from_stack.try_recv().unwrap().1, [1]);
        assert!(wake.0.load(Ordering::Relaxed), "queue capacity should wake the stack immediately");
        assert!(stack.as_mut().poll(&mut cx).is_pending());
        assert_eq!(from_stack.try_recv().unwrap().1, [0; 8]);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn netstack_keeps_draining_inbound_when_outbound_is_never_read() {
        let (inbound_tx, inbound_rx) = mpsc::channel::<Vec<u8>>(4);
        let (outbound_tx, _outbound_rx_never_read) = mpsc::channel::<Vec<u8>>(1);

        let stack = spawn("198.18.0.1", "fc00::1", 1400, inbound_rx, outbound_tx)
            .expect("netstack should start");

        let udp = stack.open_udp().await.expect("udp socket should open");
        let dst: SocketAddr = "1.1.1.1:53".parse().unwrap();

        for _ in 0..64 {
            let _ = udp.send_to(dst, vec![0u8; 64]).await;
        }

        tokio::time::sleep(StdDuration::from_millis(120)).await;

        for index in 0..64 {
            let send = inbound_tx.send(udp_ip_packet(32));
            tokio::time::timeout(StdDuration::from_secs(3), send)
                .await
                .unwrap_or_else(|_| {
                    panic!("netstack stopped draining inbound at packet {index}: deadlock")
                })
                .expect("inbound channel should stay open");
        }
    }

    fn checksum16(data: &[u8], initial: u32) -> u16 {
        let mut sum = initial;
        let mut chunks = data.chunks_exact(2);
        for chunk in chunks.by_ref() {
            sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
        }
        if let Some(&last) = chunks.remainder().first() {
            sum += (last as u32) << 8;
        }
        while sum >> 16 != 0 {
            sum = (sum & 0xffff) + (sum >> 16);
        }
        !(sum as u16)
    }

    struct Segment {
        src_port: u16,
        dst_port: u16,
        seq: u32,
        flags: u8,
    }

    fn parse_tcp(pkt: &[u8]) -> Option<Segment> {
        if pkt.len() < 20 || pkt[0] >> 4 != 4 {
            return None;
        }
        let ihl = ((pkt[0] & 0x0f) as usize) * 4;
        if pkt[9] != 6 || pkt.len() < ihl + 20 {
            return None;
        }
        let tcp = &pkt[ihl..];
        Some(Segment {
            src_port: u16::from_be_bytes([tcp[0], tcp[1]]),
            dst_port: u16::from_be_bytes([tcp[2], tcp[3]]),
            seq: u32::from_be_bytes([tcp[4], tcp[5], tcp[6], tcp[7]]),
            flags: tcp[13],
        })
    }

    fn build_tcp(
        src: (Ipv4Addr, u16),
        dst: (Ipv4Addr, u16),
        seq: u32,
        ack: u32,
        flags: u8,
    ) -> Vec<u8> {
        build_tcp_with_payload(src, dst, seq, ack, flags, &[])
    }

    fn build_tcp_with_payload(
        src: (Ipv4Addr, u16),
        dst: (Ipv4Addr, u16),
        seq: u32,
        ack: u32,
        flags: u8,
        payload: &[u8],
    ) -> Vec<u8> {
        let mut tcp = vec![0u8; 20];
        tcp[0..2].copy_from_slice(&src.1.to_be_bytes());
        tcp[2..4].copy_from_slice(&dst.1.to_be_bytes());
        tcp[4..8].copy_from_slice(&seq.to_be_bytes());
        tcp[8..12].copy_from_slice(&ack.to_be_bytes());
        tcp[12] = 5 << 4;
        tcp[13] = flags;
        tcp[14..16].copy_from_slice(&64240u16.to_be_bytes());
        tcp.extend_from_slice(payload);

        let mut pseudo = Vec::new();
        pseudo.extend_from_slice(&src.0.octets());
        pseudo.extend_from_slice(&dst.0.octets());
        pseudo.push(0);
        pseudo.push(6);
        pseudo.extend_from_slice(&(tcp.len() as u16).to_be_bytes());
        pseudo.extend_from_slice(&tcp);
        let tcp_sum = checksum16(&pseudo, 0);
        tcp[16..18].copy_from_slice(&tcp_sum.to_be_bytes());

        let total = 20 + tcp.len();
        let mut ip = vec![0u8; 20];
        ip[0] = 0x45;
        ip[2..4].copy_from_slice(&(total as u16).to_be_bytes());
        ip[8] = 64;
        ip[9] = 6;
        ip[12..16].copy_from_slice(&src.0.octets());
        ip[16..20].copy_from_slice(&dst.0.octets());
        let ip_sum = checksum16(&ip, 0);
        ip[10..12].copy_from_slice(&ip_sum.to_be_bytes());

        ip.extend_from_slice(&tcp);
        ip
    }

    #[cfg(feature = "pow")]
    #[tokio::test]
    async fn tcp_queues_final_payload_for_the_app_after_the_peer_acks_our_fin() {
        let local = Ipv4Addr::new(198, 18, 0, 1);
        let remote = (Ipv4Addr::new(198, 18, 0, 2), 80);
        let mut device = StackDevice::new(1400);
        let mut iface = Interface::new(Config::new(HardwareAddress::Ip), &mut device, Instant::now());
        apply_addrs(&mut iface, Some((local, 24)), None);
        let mut stack = NetStack {
            upload_budget: None,
            download_wait: DownloadWait::default(),
            iface,
            device,
            sockets: SocketSet::new(Vec::new()),
            tcp_conns: HashMap::new(),
            udp_conns: HashMap::new(),
            next_id: 0,
            next_port: 49152,
            data_in_tx: mpsc::channel(1).0,
            accept_tx: None,
        };
        let (resp, response) = oneshot::channel();
        handle_cmd(&mut stack, Cmd::OpenTcp { dst: remote.into(), resp });
        let (to_app, from_stack) = mpsc::channel(1);
        let state = stack.tcp_conns.get_mut(&0).unwrap();
        state.to_app = to_app;
        state.from_stack_rx = Some(from_stack);

        let mut ids = Vec::new();
        let mut tick = |stack: &mut NetStack| {
            stack.iface.poll(Instant::now(), &mut stack.device, &mut stack.sockets);
            service_tcp(stack, &mut ids);
        };
        tick(&mut stack);
        let syn = parse_tcp(&stack.device.tx.pop_front().unwrap()).unwrap();
        let client = (local, syn.src_port);
        let ack = syn.seq.wrapping_add(1);
        stack.device.rx.push_back(build_tcp(remote, client, 5000, ack, 0x12));
        tick(&mut stack);
        let mut connection = response.await.unwrap().unwrap();
        stack.device.tx.clear();

        stack.device.rx.push_back(build_tcp_with_payload(remote, client, 5001, ack, 0x18, b"first"));
        tick(&mut stack);
        assert_eq!(connection.from_stack.len(), 1);

        stack.device.rx.push_back(build_tcp_with_payload(remote, client, 5006, ack, 0x19, b"final"));
        tick(&mut stack);
        tick(&mut stack);
        let fin = stack.device.tx.iter().filter_map(|packet| parse_tcp(packet)).find(|seg| seg.flags & 1 != 0).unwrap();
        stack.device.rx.push_back(build_tcp(remote, client, 5012, fin.seq.wrapping_add(1), 0x10));
        tick(&mut stack);

        assert_eq!(connection.from_stack.try_recv().unwrap(), b"first");
        {
            let ready = stack.download_wait.ready();
            tokio::pin!(ready);
            let _ = futures::poll!(&mut ready);
        }
        tick(&mut stack);
        assert_eq!(connection.from_stack.try_recv().expect("TCP must deliver bytes buffered at close"), b"final");
        assert_eq!(connection.from_stack.try_recv(), Err(mpsc::error::TryRecvError::Disconnected));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_vanished_app_makes_the_netstack_tear_the_connection_down() {
        let local = Ipv4Addr::new(198, 18, 0, 1);
        let remote = Ipv4Addr::new(93, 184, 216, 34);
        let remote_port = 80u16;

        let (inbound_tx, inbound_rx) = mpsc::channel::<Vec<u8>>(64);
        let (outbound_tx, mut outbound_rx) = mpsc::channel::<Vec<u8>>(256);

        let stack = spawn("198.18.0.1", "fc00::1", 1400, inbound_rx, outbound_tx)
            .expect("netstack should start");

        let dst = SocketAddr::new(IpAddr::V4(remote), remote_port);
        let connect = {
            let stack = stack.clone();
            tokio::spawn(async move { stack.open_tcp(dst).await })
        };

        let deadline = tokio::time::Instant::now() + StdDuration::from_secs(5);

        let (client_port, client_seq) = loop {
            let pkt = tokio::time::timeout_at(deadline, outbound_rx.recv())
                .await
                .expect("the netstack should emit a syn")
                .expect("outbound channel stays open");

            if let Some(seg) = parse_tcp(&pkt) {
                if seg.dst_port == remote_port && seg.flags & 0x02 != 0 && seg.flags & 0x10 == 0 {
                    break (seg.src_port, seg.seq);
                }
            }
        };

        let syn_ack = build_tcp(
            (remote, remote_port),
            (local, client_port),
            5000,
            client_seq.wrapping_add(1),
            0x12,
        );
        inbound_tx
            .send(syn_ack)
            .await
            .expect("inbound accepts the syn-ack");

        let conn = tokio::time::timeout(StdDuration::from_secs(5), connect)
            .await
            .expect("the connect call should finish")
            .expect("the connect task should not panic")
            .expect("the connection should be established");

        drop(conn);

        let deadline = tokio::time::Instant::now() + StdDuration::from_secs(5);
        let mut saw_teardown = false;

        while let Ok(Some(pkt)) = tokio::time::timeout_at(deadline, outbound_rx.recv()).await {
            if let Some(seg) = parse_tcp(&pkt) {
                if seg.flags & 0x01 != 0 || seg.flags & 0x04 != 0 {
                    saw_teardown = true;
                    break;
                }
            }
        }

        assert!(
            saw_teardown,
            "the netstack never closed the socket after the app went away, so it leaks"
        );
    }

    #[tokio::test]
    async fn outbound_receive_windows_do_not_shrink_after_six_connections() {
        let mut device = StackDevice::new(1400);
        let mut iface = Interface::new(
            Config::new(HardwareAddress::Ip), &mut device, Instant::now(),
        );
        iface.update_ip_addrs(|addrs| {
            addrs.push(IpCidr::new(IpAddress::v4(198, 18, 0, 1), 24)).unwrap();
        });
        let mut stack = NetStack {
            upload_budget: None,
            #[cfg(feature = "pow")]
            download_wait: DownloadWait::default(),
            iface,
            device,
            sockets: SocketSet::new(Vec::new()),
            tcp_conns: HashMap::new(),
            udp_conns: HashMap::new(),
            next_id: 0,
            next_port: 40000,
            data_in_tx: mpsc::channel(1).0,
            accept_tx: None,
        };
        let (expected_rx, expected_tx) = crate::sysprofile::netstack_tcp_outbound_buffers();
        for index in 0..8 {
            let (resp, _response) = oneshot::channel();
            handle_cmd(&mut stack, Cmd::OpenTcp {
                dst: "198.18.0.2:443".parse().unwrap(),
                resp,
            });
            assert_eq!(stack.tcp_conns.len(), index + 1);
            let state = stack.tcp_conns.get(&index).unwrap();
            let socket = stack.sockets.get::<tcp::Socket>(state.handle);
            assert_eq!(socket.recv_capacity(), expected_rx, "RX for connection {}", index + 1);
            assert_eq!(socket.send_capacity(), expected_tx, "TX for connection {}", index + 1);
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn flush_tx_holds_then_drops_past_cap_instead_of_blocking() {
        let (outbound_tx, outbound_rx) = mpsc::channel::<Vec<u8>>(2);
        let mut stack = NetStack {
            upload_budget: None,
            #[cfg(feature = "pow")]
            download_wait: DownloadWait::default(),
            iface: {
                let mut device = StackDevice::new(1400);
                let config = Config::new(HardwareAddress::Ip);
                Interface::new(config, &mut device, Instant::now())
            },
            device: StackDevice::new(1400),
            sockets: SocketSet::new(Vec::new()),
            tcp_conns: HashMap::new(),
            udp_conns: HashMap::new(),
            next_id: 0,
            next_port: 40000,
            data_in_tx: mpsc::channel(1).0,
            // Accept mode is off in this test; the field was added to the struct
            // later and the initializer was never updated, which broke `cargo
            // test` compilation for the whole crate.
            accept_tx: None,
        };

        for _ in 0..10 {
            stack.device.tx.push_back(vec![1, 2, 3]);
        }

        let flush = flush_tx(&mut stack, &outbound_tx, 5);

        assert_eq!(flush.sent, 6, "sent bytes are counted");
        assert_eq!(flush.held, 5, "packets that do not fit wait, up to the cap");
        assert_eq!(flush.dropped, 3, "only packets past the hold cap are dropped");
        assert!(!flush.closed);
        assert_eq!(outbound_rx.len(), 2, "the channel keeps what fits");

        // Room appears: the held packets go out in order, nothing is lost.
        let mut outbound_rx = outbound_rx;
        outbound_rx.recv().await.unwrap();
        outbound_rx.recv().await.unwrap();
        let flush = flush_tx(&mut stack, &outbound_tx, 5);
        assert_eq!(flush.sent, 6);
        assert_eq!(flush.held, 3);
        assert_eq!(flush.dropped, 0);

        drop(outbound_rx);
        let flush = flush_tx(&mut stack, &outbound_tx, 5);
        assert!(flush.closed, "a closed tunnel is reported");
        assert!(stack.device.tx.is_empty(), "and its queue is released");
    }
    #[tokio::test]
    async fn a_blocked_upload_does_not_consume_another_flows_budget() {
        let session = Arc::new(Semaphore::new(128 * 1024));
        let first = Arc::new(UploadBudget { flow: Arc::new(Semaphore::new(64 * 1024)), session: session.clone() });
        let second = UploadBudget { flow: Arc::new(Semaphore::new(64 * 1024)), session: session.clone() };
        let (tx, mut rx) = mpsc::channel(8);
        first.send(1, vec![1; 64 * 1024], &tx).await.unwrap();
        let held = rx.recv().await.unwrap();
        let writer = {
            let budget = first.clone(); let tx = tx.clone();
            tokio::spawn(async move { budget.send(1, vec![2; 64 * 1024], &tx).await })
        };
        tokio::task::yield_now().await;
        assert!(!writer.is_finished());
        tokio::time::timeout(std::time::Duration::from_secs(1),
            second.send(2, vec![3; 32], &tx)).await.unwrap().unwrap();
        assert!(matches!(rx.recv().await, Some(DataIn::Budgeted(2, _))));
        drop(held);
        tokio::time::timeout(std::time::Duration::from_secs(1), writer).await.unwrap().unwrap().unwrap();
        drop(rx.recv().await);
        assert_eq!(session.available_permits(), 128 * 1024);
    }

    #[tokio::test]
    async fn cancelled_uploads_return_session_and_flow_permits() {
        let session = Arc::new(Semaphore::new(64 * 1024));
        let flow = Arc::new(Semaphore::new(64 * 1024));
        let budget = UploadBudget { flow: flow.clone(), session: session.clone() };
        let (tx, rx) = mpsc::channel(1);
        budget.send(1, vec![0; 64 * 1024], &tx).await.unwrap();
        let writer = tokio::spawn(async move { budget.send(1, vec![0; 64 * 1024], &tx).await });
        tokio::task::yield_now().await;
        writer.abort(); let _ = writer.await;
        drop(rx);
        assert_eq!(session.available_permits(), 64 * 1024);
        assert_eq!(flow.available_permits(), 64 * 1024);
    }

}
