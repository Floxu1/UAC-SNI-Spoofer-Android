# Native WARP HTTP/3 validation

## Android on MCI

1. Connect the emulator to an MCI-only uplink, or use an Android test device with MCI selected for mobile data and Wi-Fi turned off. Check the upstream egress before testing so a host VPN or proxy cannot supply the result.
2. Rebuild Aether for the test device's ABI with `.\core\build-android.ps1 -Abi arm64-v8a` from the project root. Use `-Abi x86_64` for an x86-64 emulator. Then run `.\gradlew.bat :app:assembleDebug` and install the corresponding ABI APK from `app/build/outputs/apk/debug`.
3. In the **UAC PoW** settings, select **MASQUE · HTTP/3 experimental** and **WARP only**. Connect in VPN mode. Save the PoW log. Look for **A** with `alpn=h3`, **B** with `status=200`, then **C validated** and the selected IP and port. A failed C sample is a DNS/TCP/HTTP exchange failure. `quic_lost` and `datagram_lost` are separate, cumulative transmit-side QUIC counters.
4. With the same session active, run several HTTPS downloads and uploads for five minutes. The Cloudflare speed test is one way to exercise both directions. Record completed transfers, failures, and the QUIC counters before and after. Open `https://www.cloudflare.com/cdn-cgi/trace` and record `warp=on`. Repeat over three fresh connections.
5. Disconnect, select the **WARP → Psiphon** exit, and repeat on the same MCI link. Look for **D Psiphon connected** after native H3 validation. If D times out, compare the selected peer and live QUIC counters with the WARP-only run before attributing the failure to Psiphon.

## Isolated Aether test

With an enrolled WARP identity, run Aether without Psiphon or an existing VPN carrying its outer UDP socket:

```text
aether --masque --h3-experimental --scan balanced -4 --config aether.toml --bind 127.0.0.1:1819 --peer 162.159.198.2:1701
curl --noproxy "" --socks5-hostname 127.0.0.1:1819 https://www.cloudflare.com/cdn-cgi/trace
```

Omit `--peer` to let Aether test its candidate list. The winning tunnel remains open on the same session that passed the checks.

## Observations

The attached emulator's Wi-Fi uplink returned Hetzner AS24940 when reached through its physical interface. Its results are a transport control.

| Test | Observation |
| --- | --- |
| `162.159.198.2`, UDP/1701 and UDP/8095 | Pinned TLS, ALPN `h3`, and CONNECT-IP 200. Some trials returned one HTTP 204 in 311–400 ms. Subsequent samples timed out. |
| Same endpoint, BBRv2 and pacing | One of three HTTP samples completed. A QUIC trace showed the peer's ACK ranges stop advancing while outbound DATAGRAMs and PINGs continued. |
| Alternate DNS and HTTPS | A trial through 8.8.8.8 failed all payload samples. A separate HTTPS connection to the literal IP 1.1.1.1 also timed out. |
| Bounded gateway and port sweep | Some peers completed QUIC and timed out waiting for CONNECT-IP. Others returned CONNECT-IP 200 and missed the payload gate. |
| Peer-connected UDP socket on UDP/1701 | Authenticated H3 and CONNECT-IP 200, then one HTTP 204 in 389 ms. The next two samples timed out. |

## Direct MCI phone test

The physical Android phone used Wi-Fi through the MCI modem. A direct check with the previous VPN disconnected reported AS197207 (Mobile Communication Company of Iran). The Aether CLI and the Android app's **WARP only** run reproduced the payload stall independently.

| Test | Observation |
| --- | --- |
| Android PoW over `VpnService` | 12 of 12 QUIC handshakes negotiated `h3`. CONNECT-IP returned HTTP 200 in 10 trials. Three trials completed one HTTP exchange each and the other seven completed zero. |
| Isolated pinned H3 on `162.159.198.2:1701` | The first HTTP 204 completed in 401 ms. The next two exchanges timed out. |
| UDP/500, UDP/4500, UDP/8443 | All three accepted CONNECT-IP. They completed 1/3, 0/3, and 1/3 HTTP samples respectively. |
| Prelude disabled on UDP/1701 | The QUIC handshake timed out. |
| Padded ack-eliciting 1-RTT packets and a separate trial discarding received packets over 1,350 bytes | Each trial completed 1/3 HTTP samples. |
| Peer connection ID rotation after the first returned IP datagram | QUIC accepted the rotation. The HTTP result stayed at 1/3. |
| HTTP/3 stream capsules | The peer omitted Capsule Protocol negotiation. The test stopped before sending payload capsules. |
| IPv6 gateway | The modem's Wi-Fi had no usable IPv6 route. |

No tested native H3 path passed payload validation on this MCI link. Sustained traffic and the Psiphon stage remain unverified.

## Encapsulated H3 over H2 on MCI

The carrier terminates an authenticated WARP H2 tunnel and maps bound UDP endpoints directly onto its CONNECT-IP packet stream. QUIC then authenticates an independent WARP H3 session end to end. The inner session can transmit only to its configured peer. Android sends TCP to the H2 edge and the edge forwards the inner QUIC packets. No additional server or account was required for the tested path. Throughput measurements are in [H3-PERFORMANCE.md](H3-PERFORMANCE.md).

The saved H2 edge presented a public TLS certificate with a different key from the built-in pins. The prototype validates the certificate chain and hostname first, then pins the authenticated key for the H2 session. The inner H3 layer uses Aether's existing Cloudflare pins. The standalone H2 recipe uses its existing transport and readiness policy.

### Android

Select **H3 New Method** in UAC PoW and choose **WARP only**. On the MCI modem, connect in VPN mode and look for `C validated on encapsulated H3 over H2`. The scan tests paths built from saved addresses, enrollment and the existing MASQUE candidate ranges. A path qualifies after at least two of three HTTP round trips through the inner tunnel. Among the qualified live paths, the most replies win, with median round-trip latency breaking ties.

For a source build, rebuild `libaether.so` for the test ABI before assembling the APK. The app checks that the packaged native core supports this recipe.

### CLI

```text
aether --masque --h3-over-h2 162.159.199.2:443 --peer 162.159.198.2:1701 --scan balanced -4 --config aether.toml
curl --noproxy "" --socks5-hostname 127.0.0.1:1819 https://www.cloudflare.com/cdn-cgi/trace
```

The CLI reuses the configured WARP enrollment by default. An already configured second enrollment can be selected with `--carrier-config`. On non-Android systems, the H2 certificate preflight uses BoringSSL's default CA paths.

### Verified on the physical MCI phone

| Run | Result |
| --- | --- |
| Direct native H3 baseline | First probe sometimes passed. It did not sustain traffic. |
| Encapsulated H3, isolated CLI | Pinned inner ALPN `h3`, CONNECT-IP 200, and 3/3 payload probes at 422–472 ms. One session completed 28 downloads of 512 KiB and 28 uploads of 256 KiB during a five-minute test window, all HTTP 200. WARP trace returned `warp=on`. |
| Encapsulated H3, Android VPN | A fresh session used the same carrier and inner peer and passed 3/3 payload probes. A device socket routed through `tun0` returned HTTP 204. The app's SOCKS endpoint returned `warp=on` and completed another 512 KiB HTTPS download and 256 KiB upload. |

The paired result establishes that changing the carrier restores payload delivery on this link. It does not locate the exact network or ingress component responsible for the direct UDP stall. The Psiphon chain and longer-term reliability were outside these field runs.
