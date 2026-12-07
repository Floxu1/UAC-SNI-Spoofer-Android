// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only

//! Bounded HTTP/2 transport control shared by the PoW carrier and its tests.
use std::future::Future;
use std::time::Duration;

use bytes::Bytes;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::watch;

/// The connection stays polled while stream windows or application queues block.
pub(crate) async fn drive<T>(
    mut connection: h2::client::Connection<T, Bytes>,
    mut windows: watch::Receiver<Option<u32>>,
) -> Result<(), h2::Error>
where
    T: AsyncRead + AsyncWrite + Unpin,
{
    let mut updates_open = true;
    let mut pending = None;
    loop {
        tokio::select! {
            result = std::future::poll_fn(|cx| {
                if let Some(size) = pending {
                    // A previous SETTINGS may still await its ACK. Retry on I/O progress.
                    if connection.set_initial_window_size(size).is_ok() {
                        connection.set_target_window_size(size.saturating_mul(2));
                        pending = None;
                    }
                }
                std::pin::Pin::new(&mut connection).poll(cx)
            }) => return result,
            changed = windows.changed(), if updates_open => {
                if changed.is_ok() { pending = *windows.borrow_and_update(); }
                else { updates_open = false; }
            }
        }
    }
}

/// Traffic can replace one scheduled health ping. Keep regular RTT samples
/// during bulk transfer and retain the original cadence when data is absent.
pub(crate) fn pow_needs_ping(received_since_tick: u64, already_deferred: bool) -> bool {
    already_deferred || received_since_tick == 0 || received_since_tick >= 64 * 1024
}

/// Uses existing keepalive samples, never a new probe or periodic background task.
pub(crate) struct WindowTuner {
    current: u32,
    maximum: u32,
    low_samples: u8,
}

impl WindowTuner {
    pub(crate) fn new(initial: u32, maximum: u32) -> Self {
        Self { current: initial, maximum: maximum.max(initial), low_samples: 0 }
    }

    pub(crate) fn sample(
        &mut self, received: u64, elapsed: Duration, rtt: Duration, queue_waited: bool,
    ) -> Option<u32> {
        if received < 64 * 1024 || elapsed.is_zero() || rtt.is_zero() {
            self.low_samples = 0;
            return None;
        }
        let bdp = (received as u128).saturating_mul(rtt.as_micros()) / elapsed.as_micros().max(1);
        let desired = bdp.saturating_mul(3).clamp(256 * 1024, self.maximum as u128) as u32;
        let rounded = desired.saturating_add(65535) / 65536 * 65536;
        let next = rounded.clamp((self.current / 2).max(256 * 1024), self.current.saturating_mul(2).min(self.maximum));
        let difference = self.current.abs_diff(next);
        if difference < self.current / 4 || (queue_waited && next > self.current) {
            self.low_samples = 0;
            return None;
        }
        if next < self.current && !queue_waited {
            // Page loads are bursty. Require repeated substantial samples before
            // reducing throughput headroom when the receive queue is healthy.
            if received < (self.current / 2) as u64 {
                self.low_samples = 0;
                return None;
            }
            self.low_samples += 1;
            if self.low_samples < 3 {
                return None;
            }
        }
        self.low_samples = 0;
        self.current = next;
        Some(next)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bdp_windows_are_bounded_and_do_not_oscillate_or_grow_on_queue_pressure() {
        let mut tuner = WindowTuner::new(1024 * 1024, 4 * 1024 * 1024);
        assert_eq!(tuner.sample(0, Duration::from_secs(15), Duration::from_millis(100), false), None);
        assert_eq!(tuner.sample(1 << 30, Duration::from_secs(15), Duration::from_secs(1), true), None);
        assert_eq!(tuner.sample(1 << 30, Duration::from_secs(15), Duration::from_secs(1), false), Some(2 * 1024 * 1024));
        assert_eq!(tuner.sample(1 << 30, Duration::from_secs(15), Duration::from_secs(1), false), Some(4 * 1024 * 1024));
        assert_eq!(tuner.sample(1 << 30, Duration::from_secs(15), Duration::from_secs(1), false), None);
        for _ in 0..8 {
            tuner.sample(64 * 1024, Duration::from_secs(15), Duration::from_millis(50), true);
        }
        assert_eq!(tuner.current, 256 * 1024);
        assert_eq!(tuner.sample(16 * 1024 * 1024, Duration::from_secs(15), Duration::from_millis(100), false), Some(384 * 1024));
    }

    #[test]
    fn only_one_tick_can_be_replaced_by_a_recent_light_delivery() {
        assert!(!pow_needs_ping(2048, false));
        assert!(pow_needs_ping(0, false));
        assert!(pow_needs_ping(1024 * 1024, false));
        assert!(pow_needs_ping(2048, true));
    }

    #[test]
    fn short_browsing_bursts_do_not_shrink_the_next_download_window() {
        let start = 4 * 1024 * 1024;
        let mut tuner = WindowTuner::new(start, start);
        let sample = Duration::from_secs(15);
        let rtt = Duration::from_millis(100);
        for _ in 0..4 {
            assert_eq!(tuner.sample(96 * 1024, sample, rtt, false), None);
        }
        assert_eq!(tuner.sample(14 * 1024 * 1024, sample, rtt, false), None);
        assert_eq!(tuner.current, start);
    }

    #[tokio::test]
    async fn window_updates_do_not_stop_the_connection_driver() {
        let (client_io, server_io) = tokio::io::duplex(64 * 1024);
        let server = tokio::spawn(async move {
            let mut connection = h2::server::handshake(server_io).await.unwrap();
            let (_request, mut response) = connection.accept().await.unwrap().unwrap();
            let mut send = response.send_response(http::Response::new(()), false).unwrap();
            send.send_data(Bytes::from(vec![7; 512 * 1024]), true).unwrap();
            drop(send); drop(response);
            while let Some(request) = connection.accept().await { request.unwrap(); }
        });
        let mut builder = h2::client::Builder::new(); builder.initial_window_size(4096);
        let (client, connection) = builder.handshake::<_, Bytes>(client_io).await.unwrap();
        let (windows, rx) = watch::channel(None);
        let driver = tokio::spawn(drive(connection, rx));
        let mut client = client.ready().await.unwrap();
        let (response, send) = client.send_request(http::Request::builder().uri("https://test.invalid/").body(()).unwrap(), true).unwrap();
        let mut body = response.await.unwrap().into_body();
        windows.send_replace(Some(128 * 1024));
        let received = tokio::time::timeout(Duration::from_secs(2), async {
            let mut total = 0;
            while let Some(chunk) = body.data().await {
                let chunk = chunk.unwrap(); assert!(chunk.iter().all(|v| *v == 7)); total += chunk.len();
                body.flow_control().release_capacity(chunk.len()).unwrap();
                windows.send_replace(Some(if total % 2 == 0 { 64 * 1024 } else { 128 * 1024 }));
            }
            total
        }).await.unwrap();
        assert_eq!(received, 512 * 1024);
        drop(body); drop(send); drop(client);
        tokio::time::timeout(Duration::from_secs(2), driver).await.unwrap().unwrap().unwrap();
        server.await.unwrap();
    }

}
