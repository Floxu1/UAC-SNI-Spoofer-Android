# Zeptun on Android

UAC uses Zeptun 1.1.3 at commit `32f5dde141b125ec0aea732b1c55937e7993b189`. The [upstream Android guide](https://github.com/Noisemux/zeptun/wiki/Android) describes the mobile preset and C ABI. UAC packages the engine statically linked into `libzeptun-jni.so` for each ABI in `app/src/main/jniLibs`. The [MIT notice](../../third_party/zeptun-LICENSE.txt) covers the engine and the adapted Android JNI bridge.

From the repository root on Windows, run this with official Zig 0.17.1 and Android NDK 26.3.11579264.

```powershell
pwsh -File core/zeptun/build-android.ps1 -Zig C:/tools/zig/zig.exe -Ndk C:/AndroidSdk/ndk/26.3.11579264
```

The script checks out the pinned source in `build/zeptun-upstream`, applies the Android patches, builds the upstream mobile archives and links the JNI libraries for API 24 with 16 KB ELF load alignment. The patches expose worker readiness, use the page allocator on Android to avoid the pre-API-29 ELF TLS dependency, and disable jumbo TCP output on the borrowed Android packet FD. Android's TUN splice reads MTU-sized packet records and has no offload metadata. On packet sockets, the epoll worker defers writes in order when the socket is full, using the existing 128-slot bound. The build disables native route configuration and offload paths. Gradle packages the resulting JNI libraries using its existing ABI splits and Universal APK.

| ABI | SHA-256 |
| --- | --- |
| arm64-v8a | `769c7d83ffba8c1e6dfa5791266d952e51390d768f07bc7f824a26d9a1cd5cf4` |
| armeabi-v7a | `12641d9e4330c696170406c90cf59f817e735cb66e24fdde9cf9ad0102bbfc19` |
| x86 | `a59940bb0cf3c45b9c8725e0dc6d50b53f5d18c00f1dbc13ecb4021d886cd85e` |
| x86_64 | `9d6f213a76ce63eb060fc4291dbd78ec8118fc6d857d7b5f97511b16bca85f86` |

The saved setting is read when an explicit VPN connection starts. Recovery and routing reloads within that session use its original selection. The existing service owns the VPN interface and packet filters, and each engine's Kotlin caller closes its descriptor after its native relay stops. The relay verifies the local SOCKS greeting before starting Zeptun. Zeptun protects its sockets through the running Android VPN service.

| Connection engine | Stable | Zeptun |
| --- | --- | --- |
| Xray | Existing built-in TUN | Private loopback SOCKS with the same routing, DNS rules and statistics |
| Tor | HEV | Tor split-routing SOCKS, with local fake DNS and TCP upstream |
| UAC PoW with Psiphon | HEV | PoW split-routing SOCKS, with local fake DNS and TCP upstream |
| UAC PoW with WARP only | HEV | Aether SOCKS, with local fake DNS and standard SOCKS5 UDP association |

Tor and the PoW Psiphon relay expose SOCKS CONNECT only. Zeptun serves their synthetic DNS locally and rejects other UDP within the tunnel. SOCKS-only mode starts no TUN backend. UAC Direct uses its existing TUN path.

See [Android throughput measurements](PERFORMANCE.md) for real VPN transfers, the download stall diagnosis and the benchmark limits.

The native smoke test runs 500 fake-DNS exchanges over the same datagram FD interface as the Android packet filter. It checks ordered packet retries on a full socket, overflow at the 128-slot bound, duplicate start, stop with pending packets and descriptor ownership over 20 cycles. After building the libraries, compile and run it on an attached ARM64 phone.

```powershell
$clang = 'C:/AndroidSdk/ndk/26.3.11579264/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe'
& $clang --target=aarch64-linux-android24 -O2 -I build/zeptun-upstream/include core/zeptun/mobile-smoke.c build/zeptun-upstream/zig-out/android/prebuilt/arm64-v8a/libzeptun.a -lm -o build/zeptun-mobile-smoke
adb push build/zeptun-mobile-smoke /data/local/tmp/uac-zeptun-smoke
adb shell chmod 755 /data/local/tmp/uac-zeptun-smoke
adb shell /data/local/tmp/uac-zeptun-smoke
```

For the isolated Android throughput comparison, use the HEV and lwIP headers from the existing vendoring checkout in `build/hev-socks5-ndk/jni` and the installed-revision HEV library. The fixture uses an ephemeral loopback SOCKS listener and does not require VPN permission.

```powershell
$vendor = 'build/hev-socks5-ndk/jni'
$lwip = "$vendor/third-part/lwip/src"
$hev = 'app/src/main/jniLibs/arm64-v8a/libhev-socks5-tunnel.so'
$archive = 'build/zeptun-upstream/zig-out/android/prebuilt/arm64-v8a/libzeptun.a'
& $clang --target=aarch64-linux-android24 -O2 -DFD_SET_DEFINED -DSOCKLEN_T_DEFINED -I "$vendor/include" -I "$lwip/include" -I "$lwip/ports/include" -I "$lwip/ports/unix/include" -I build/zeptun-upstream/include core/zeptun/mobile-throughput.c $archive $hev -lm -o build/zeptun-mobile-throughput
adb shell mkdir -p /data/local/tmp/uac-local-bench
adb push build/zeptun-mobile-throughput $hev /data/local/tmp/uac-local-bench/
adb shell chmod 755 /data/local/tmp/uac-local-bench/zeptun-mobile-throughput
foreach ($backend in @('hev', 'zeptun')) {
    foreach ($direction in @('download', 'upload')) {
        adb shell "LD_LIBRARY_PATH=/data/local/tmp/uac-local-bench /data/local/tmp/uac-local-bench/zeptun-mobile-throughput $backend $direction 134217728"
    }
}
```

For the backpressure comparison, pass a pause in microseconds after the transfer byte count, for example `4194304 2000`. This requests a 16 KiB send buffer on the engine socket and pauses the peer before it drains readable packets. Append `app-buffers` to request the application's 256 KiB send and receive buffers on both ends of the packet socket. The fixture reports the effective engine send buffer in that mode.

For simultaneous transfers, append a flow count from 1 to 16 after `app-buffers`. With `download 4194304 0 app-buffers 8`, eight flows share one packet socket and verify 4 MiB each. Use `mixed` with an even count to split the flows equally between download and upload. The SOCKS fixture accepts one connection per transfer and disables Zeptun's speculative socket pool.

Append a SOCKS delay in microseconds, for example `upload 4194304 0 app-buffers 8 5000`, to pace each 16 KiB chunk at the SOCKS endpoint while the packet peer reads without an artificial pause. Each flow verifies its own deterministic byte pattern, including offsets within a chunk.

The UDP fixture sends 1,200-byte payloads through a real SOCKS5 UDP association on loopback. The arguments are backend, `up` or `down`, packet count, and packets per second. Its receiver verifies the payload, counts missing or misordered packets and reports p95 delivery latency.

```powershell
& $clang --target=aarch64-linux-android24 -O2 -Wall -Wextra -Werror -I "$vendor/include" -I build/zeptun-upstream/include core/zeptun/mobile-udp-throughput.c $archive $hev -lm -o build/zeptun-mobile-udp
adb push build/zeptun-mobile-udp /data/local/tmp/uac-local-bench/
adb shell chmod 755 /data/local/tmp/uac-local-bench/zeptun-mobile-udp
adb shell 'LD_LIBRARY_PATH=/data/local/tmp/uac-local-bench /data/local/tmp/uac-local-bench/zeptun-mobile-udp zeptun down 24000 12000'
```
