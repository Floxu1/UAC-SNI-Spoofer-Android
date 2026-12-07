# H3 New Method performance on MCI

## Android, November 18, 2026

The physical ARM64 phone used the same MCI modem and TLS test destination throughout. The probe bound directly to `wlan0` for the physical comparison. VPN tests bound to `tun0` and selected WARP Only. Each case ran three 24 MiB downloads and three 8 MiB uploads against Cloudflare's speed service, with a one-byte HTTPS request every second during transfers. `warp=off` confirmed direct routing and `warp=on` confirmed all VPN runs. All 24 bulk transfers completed with their full byte count and HTTP 200.

| Path | Download Mbps | Upload Mbps | Idle HTTPS ms | Loaded download ms | Loaded upload ms | App CPU | App PSS / RSS MiB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Physical Wi-Fi | 73.34 | 5.64 | 70 | 209 | 2,910 | — | — |
| WARP H2 | 27.69 | 5.04 | 139 | 236 | 733 | 79% | 311 / 404 |
| WARP H3 over H2, previous carrier | 18.48 | 3.67 | 185 | 227 | 1,019 | 86% | 248 / 370 |
| WARP H3 over H2, direct UDP-to-capsule carrier | 18.36 | 4.46 | 169 | 197 | 871 | 84% | 250 / 379 |

Transfer rates are medians. Loaded latency uses the median of the successful per-transfer medians. Two physical upload probes timed out after four seconds. The VPN probe runs had no loaded timeouts. Android CPU is sampled process CPU where 100% is one logical core and includes app rendering and tun2socks. Memory is a post-run `dumpsys meminfo` snapshot.

The optimized Android run delivered 21.5% more upload throughput with comparable download throughput. Both H3 runs used the same UDP/1701 inner gateway and returned FRA. Their outer gateways differed, so the Android result combines the code change with route variation.

### Fixed gateway control

The CLI repeated two 24 MiB downloads and two 8 MiB uploads per version on the phone, using the same enrolled identity, outer TCP gateway, inner QUIC gateway, TLS destination and FRA egress. All eight transfers completed. Download medians were 11.99 and 15.17 Mbps with the previous and direct carriers respectively. Upload medians were 5.65 and 5.07 Mbps. Download runs varied from 7.39 to 22.95 Mbps. The fixed gateway control did not reproduce the Android upload gain and reached close to the measured direct Wi-Fi uplink in both versions.

A separate upload through the same live Android connection measured 5.26 Mbps through `tun0` and 6.32 Mbps through Aether's local SOCKS listener. These are single samples. The latter takes tun2socks out of the test path and both share the same remote session.

## Measured packet path

- The old carrier sent at least 41,857 QUIC UDP packets with zero local UDP send-queue drops. Peak queued payload was 23,261 bytes against a 131,072-byte buffer. The H2 sender recorded zero flow-control waits and the receiver recorded zero queue waits during the bulk runs. Increasing these buffers had no measured justification.
- The old carrier used a general IP interface, UDP socket buffers and a separate QUIC relay task. The new carrier emits checked IPv4/IPv6 UDP packets directly to the existing bounded H2 packet queue and demultiplexes replies to the bound QUIC peer. Receive forwarding reuses the packet allocation. QUIC header parsing and cloning for trace logs now run only when trace logging is enabled.
- At comparable load, the old carrier used 40,504 H2 sends for 34.26 MB of outbound capsules. The new carrier used 24,513 sends for 30.09 MB. That is about 31% fewer H2 send calls per outbound byte. Both H3 runs held the same initial QUIC loss count of five during bulk traffic and reported zero lost QUIC DATAGRAMs. Android shell returned permission errors for full kernel TCP retransmission statistics.
- The H3 connection still runs over one ordered TCP carrier. Carrier retransmission can delay later packets, and the inner QUIC and application TCP senders still respond to their own acknowledgments and measured RTT. H2 receive windows and remote upload credit are directional. The measured 5.64 Mbps physical upload and the 73.34 Mbps physical download describe this test destination and route. [RFC 9113 §5.2](https://www.rfc-editor.org/rfc/rfc9113.html#section-5.2), [RFC 9221 §5.4](https://www.rfc-editor.org/rfc/rfc9221.html#section-5.4)

IPv4 peer filtering and IPv6 checksum, destination and bounded send behavior were verified in Rust tests. The experimental carrier retains the existing H2 certificate validation and pinned H3 authentication. The Android benchmark did not measure performance through a Psiphon exit.

A separate receive-parser build reused the QUIC and capsule allocations and deferred parser compaction. On a fresh Android path it reached 14.70 Mbps download and 4.53 Mbps upload, with all six transfers complete. That build was rolled back. The release retains the direct UDP-to-capsule carrier.
