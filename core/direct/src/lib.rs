// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

#![allow(non_snake_case)]

mod route;

use std::ffi::c_char;

use route_support::{direct_support, set_socket_protector, SocketProtector};

/// # Safety
/// The configuration must be a valid NUL-terminated string for the duration of this call.
#[no_mangle]
pub unsafe extern "C" fn direct_start(json: *const c_char) -> i32 {
    unsafe { direct_support::run_session(json, None, "UAC Direct", route::run) }
}

#[no_mangle]
pub extern "C" fn direct_stop() -> i32 {
    direct_support::stop()
}

#[no_mangle]
pub extern "C" fn direct_is_running() -> i32 {
    direct_support::is_running()
}

#[no_mangle]
pub extern "C" fn direct_is_ready() -> i32 {
    direct_support::is_ready()
}

#[no_mangle]
pub extern "C" fn direct_last_error() -> *const c_char {
    direct_support::last_error()
}

#[no_mangle]
pub extern "C" fn direct_last_log() -> *const c_char {
    direct_support::last_log()
}

#[no_mangle]
pub extern "C" fn direct_set_socket_protector(protector: Option<SocketProtector>) {
    set_socket_protector(protector);
}

#[no_mangle]
pub extern "C" fn direct_set_idle(idle: i32) {
    direct_support::DIRECT_IDLE.store(idle != 0, std::sync::atomic::Ordering::Relaxed);
}

/// Takes ownership of a private SOCK_SEQPACKET endpoint. Peer closure stops
/// both the runtime and all its connections without opening a system TUN.
#[cfg(unix)]
#[no_mangle]
pub unsafe extern "C" fn direct_gate_stack(fd: i32, addr: u32, mtu: i32, port: i32) -> i32 {
    use std::net::{Ipv4Addr, SocketAddr};
    use std::os::fd::FromRawFd;
    use std::os::unix::net::UnixDatagram;
    use tokio::sync::mpsc;
    if fd < 0 {
        return -1;
    }
    let pair = unsafe { UnixDatagram::from_raw_fd(fd) };
    if !(576..=9000).contains(&mtu)
        || !(1..=65535).contains(&port)
        || pair.set_nonblocking(true).is_err()
    {
        return -1;
    }
    let Ok(rt) = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    else {
        return -1;
    };
    let result: route_support::error::Result<()> = rt.block_on(async move {
        let socket = tokio::net::UnixDatagram::from_std(pair)?;
        let (incoming, rx) = mpsc::channel(64);
        let (tx, mut outgoing) = mpsc::channel(64);
        let stack = direct_support::spawn_exit_stack(
            &Ipv4Addr::from(addr).to_string(),
            "",
            mtu as usize,
            rx,
            tx,
        )?;
        let listen = SocketAddr::from((Ipv4Addr::LOCALHOST, port as u16));
        let receive = async {
            let mut packet = vec![0u8; 65535];
            loop {
                let n = socket.recv(&mut packet).await?;
                if n == 0 || incoming.send(packet[..n].to_vec()).await.is_err() {
                    return Ok(());
                }
            }
        };
        let transmit = async {
            while let Some(packet) = outgoing.recv().await {
                socket.send(&packet).await?;
            }
            Ok(())
        };
        tokio::select! {
            r = receive => r,
            r = transmit => r,
            r = direct_support::serve_with_policy(listen, stack, true) => r,
        }
    });
    if result.is_ok() {
        0
    } else {
        -1
    }
}
