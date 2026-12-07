# Android TUN throughput

Measurements were taken on November 20, 2026 on the same USB-connected arm64 Android phone and Wi-Fi. The benchmark ran from the Android shell UID, which was included in UAC's VPN routing. For each direction, the test checked the HTTP response and requested byte count, then checked that the Android TUN counter increased by at least the verified payload. Upload speed includes waiting for the server's success response. Each sample used one TLS connection to the Cloudflare speed test. The endpoint, MTU, split routing and engine settings were held constant within each comparison. The Xray runs used the same VLESS route. Tor rebuilt circuits and UAC PoW could adapt its Psiphon path between sessions.

## Download stall

The original Zeptun build accepted connections but failed to finish an 8 MiB download with all three engines. The Android borrowed FD advertised jumbo TCP output. Zeptun could send a larger record as the download window grew, and Android's packet-size read buffer could truncate that record. The patch disables jumbo output for that FD so Zeptun emits MTU-sized records. It does not change the user's MTU, worker count, TCP windows or SOCKS forwarding policy.

With only the native patch applied, Xray with Zeptun finished three 8 MiB downloads at 18.80, 19.13 and 21.02 Mbps. Upload measured 18.65 and 21.16 Mbps at 8 MiB. In the original stable Xray build, download measured 17.83 and 19.06 Mbps and upload measured 17.17 and 18.78 Mbps. The sample medians were 19.13 versus 18.45 Mbps for download (+3.7%) and 19.90 versus 17.98 Mbps for upload (+10.7%). A separate upload on the retained build delivered 16 MiB at 23.32 Mbps. The original Zeptun upload completed at 18.74 Mbps. Its download did not complete, so a percentage improvement against that failed transfer is undefined.

The retained build also finished an 8 MiB Tor download at 10.05 Mbps. The stable Tor samples at that size were 8.00 Mbps on the original build and 11.04 Mbps in a later run. A Tor circuit restart prevents interpreting those samples as a fixed backend speedup.

The retained PoW build completed an 8 MiB download at 3.26 Mbps in 20.57 seconds, comparable to the original HEV result of 3.27 Mbps. Its 4 MiB upload reached 2.94 Mbps versus 2.71 Mbps for HEV (+8.4%) on the same release. The 4 MiB Tor upload ended without an HTTP response even though the payload was written. DNS over UDP returned 25/25 responses on all three Zeptun release paths.

CPU was sampled by thread and PSS by process. In the retained build, the two Android packet-filter threads spent about 0.61 CPU seconds during the 8 MiB download samples for Xray and Tor, and 0.64 CPU seconds during the 8 MiB PoW download sample. Post-download PSS was about 207 MiB for Xray, 343 MiB for Tor and 324 MiB for PoW. These are observations from the individual sessions and include the running app and its engine processes. They establish neither an isolated CPU improvement nor a fixed memory saving.

## What the measurements cover

- The TUN interface distinguishes app-to-engine packets from engine-to-app packets. A reproduced packet drop in this interface does not measure end-to-end internet packet loss.
- Linux retransmissions and resets came from device-wide kernel counters. Android denied per-socket TCP telemetry to the shell, and the Linux counters do not see retransmissions inside Zeptun's userspace TCP stack.
- Read and write buffers are reused per packet-filter thread. Socket backpressure waits for readiness. Zeptun's mobile TCP stack uses CUBIC, a 64 KiB receive window, a 128 KiB send-buffer ceiling and a shared 4 MiB transmit budget. Upload can pass vectors of retained packet buffers to the SOCKS stream. Download reads into a pooled buffer and emits either a packet or a scatter/gather write. Those limits govern the local TCP stack and do not measure the upstream peer's congestion window.
- Tor and PoW also copy through their per-stream SOCKS relay buffers. Their route measurements include that relay, the tunnel above it and the public endpoint. The experiments kept the configured buffer limits and worker counts fixed.
- UDP checks use ordinary DNS queries. Tor and PoW with Psiphon handle DNS locally and their upstream SOCKS paths carry TCP. DNS results do not represent QUIC or arbitrary UDP throughput.

## Shared packet-filter experiment

A second build also tested direct buffers in the shared Android packet filter. It reduced managed buffer copies on the IPv4 TCP path. The change was removed from the release after a controlled CPU comparison could not complete and two late Xray attempts timed out during route verification. The retained build has only the Zeptun Android packet-size correction. The results in this section and the next two sections came from the experimental shared-filter build.

| 24 MiB Xray transfer | Stable Xray TUN | Zeptun | Difference |
| --- | ---: | ---: | ---: |
| Download | 10.63 Mbps | 21.32 Mbps | +100.5% |
| Upload | 18.44 Mbps | 23.47 Mbps | +27.3% |

The Xray stable choice uses Xray's internal TUN. Both samples used the same imported VLESS profile. The shorter tests showed a smaller difference, so the 24 MiB result is a measured run and does not establish a guaranteed speedup. Upload over Xray's local SOCKS listener without traversing the TUN reached 24.56 Mbps in the same Zeptun session, close to the 23.47 Mbps observed through TUN. The endpoint denied the corresponding SOCKS download request with HTTP 403. The stable 24 MiB upload recorded 278 drops in the Android TUN transmit queue. Zeptun recorded zero in that run.

## PoW download and health

The original Zeptun PoW download did not complete. In the 8 MiB comparison after the fix, Zeptun delivered 3.27 Mbps and HEV delivered 3.25 Mbps, a difference of about +0.8%. Neither 8 MiB upload returned a successful HTTP response despite the Android TUN sending the payload. Two 4 MiB uploads with a longer response deadline completed at 3.05 Mbps for Zeptun and 2.72 Mbps for HEV, a difference of about +11.8%. A repeat through the same Zeptun session's local PoW SOCKS listener, without traversing TUN, reached 2.94 Mbps. These similar rates give no evidence of a large bottleneck in TUN for this path.

The median HTTPS setup-and-response time from three zero-body requests was 661 ms for Zeptun and 994 ms for HEV. PSS sampled after the download was about 298 MiB and 326 MiB respectively for the monitored UAC processes. PSS includes the VPN app and its engines, and varies with process state.

All six sessions in the shared-filter comparison returned 25/25 DNS responses over UDP. The Tor 12 MiB downloads returned HTTP 403 for both backends. Both of those uploads ended without an HTTP response after the client wrote its payload. These attempts do not yield throughput figures.

## Tor repeat

Repeating at 8 MiB produced a completed download on both backends. HEV measured 11.04 Mbps and Zeptun measured 5.54 Mbps, about 49.8% lower in that run. The HEV upload reached 9.49 Mbps. The endpoint closed the Zeptun upload after the client wrote 8 MiB, so it has no validated rate. The original Zeptun build did complete a separate 8 MiB upload at 8.99 Mbps. Tor circuit and endpoint variability limit what can be attributed to the TUN backend.

## Isolated Android ARM64 comparison

`mobile-throughput.c` runs on the USB phone with the HEV release library and the same Zeptun archive used to build the Android release library. Both backends receive IPv4 TCP through a `SOCK_SEQPACKET` descriptor at MTU 1280, with an identical lwIP peer and loopback SOCKS5 server. The peer verifies download data. The SOCKS server verifies upload data and sends a confirmation byte. The reported engine CPU time excludes the peer and SOCKS server. This fixture removes the Wi-Fi, remote relay and Android Java packet-filter thread from the measured path.

| Median of three trials | HEV download | Zeptun download | HEV upload | Zeptun upload |
| --- | ---: | ---: | ---: | ---: |
| 32 MiB | 660 Mbps | 1,449 Mbps | 545 Mbps | 1,226 Mbps |
| 128 MiB | 1,392 Mbps | 1,752 Mbps | 889 Mbps | 1,507 Mbps |

At 128 MiB the isolated advantage was 1.26× on download and 1.69× on upload. An extra 128 MiB run in each direction reported zero Zeptun TUN drops, pool exhaustion or userspace TCP retransmissions. Wall-clock rate varied across rounds. The shorter samples also give proportionally more weight to initial TCP setup and scheduling.

Two optimizations were evaluated without replacing the release. Zig's `fast` build raised the median of the 128 MiB download samples but slightly reduced the upload median. Using `recvmmsg` for borrowed packet sockets raised median upload by about 4% and reduced median download by about 7% against the interleaved control. The `safe` benchmark executable was rejected by Android's loader for insufficient ARM64 TLS alignment. These experiments did not establish a gain in both directions with the existing compatibility requirements.

Android reported a 573 Mbps Wi-Fi link in both directions during this test session. The earlier stable Xray samples would require around 1.84 Gbps downstream and 1.80 Gbps upstream to reach 100×. Those targets exceed the reported PHY rate of this link even before Wi-Fi overhead or the WAN capacity.

## Android packet-socket backpressure

The engine previously counted a nonblocking `writev` that returned `EAGAIN` as a dropped packet. Android's filter uses a packet socket and can temporarily lag behind the engine. The fix uses epoll's writable events to retry queued packets in FIFO order. It keeps the existing 128-slot bound and drops the newest packet if all slots are occupied. The fast path still writes synchronously when the socket can accept the packet. A bare TUN descriptor uses the original path. See [epoll behavior](https://www.man7.org/linux/man-pages/man7/epoll.7.html).

| Median of five interleaved ARM64 runs | Previous Zeptun | With ordered retries |
| --- | ---: | ---: |
| Download, 8 MiB with a slow peer | 39.36 Mbps | 56.71 Mbps |
| Download, 128 MiB without artificial pressure | 1,442.42 Mbps | 1,458.62 Mbps |
| Upload, 8 MiB with a slow peer | 124.19 Mbps | 119.32 Mbps |
| Upload, 128 MiB without artificial pressure | 1,346.94 Mbps | 1,388.68 Mbps |

The slow peer used a 16 KiB requested socket send buffer and a 2 ms pause before each readable batch. Its download improved by 44.1%, while median engine CPU time fell from 0.216 s to 0.111 s. Median TUN output drops and TCP retransmissions both fell from 93 to zero. Upload already showed zero TUN output drops in this fixture. A seven-run repeat at 16 MiB again returned zero drops, with median upload of 130.07 Mbps before the patch and 126.55 Mbps after it. The ordinary upload fixture was slightly faster, so this change does not establish an upload speedup.

The revised smoke test passed ten consecutive runs on the ARM64 phone, including 5,000 ordinary DNS exchanges, ordered retries, overflow, and stopping while writes were pending. These are native local measurements. They do not establish an internet throughput improvement on the existing Wi-Fi and relays.

## Native CPU profile and follow-up experiments

Android Simpleperf sampled the Zeptun thread during three verified 256 MiB local transfers in each direction. About 20% of its user-mode samples in download landed in the SIMD checksum routine. During upload, flow-table lookup and hashing together accounted for about 20%, and `read` and `memcpy` together for about 19%. These shares use only the named Zeptun thread and exclude time spent in the kernel or waiting on I/O. See [Simpleperf recording and reporting](https://android.googlesource.com/platform/system/extras/+/refs/heads/main/simpleperf/doc/executable_commands_reference.md).

Three separate Android builds tested writing directly before allocating a transmit slot, reducing the SIMD checksum lanes with bounded 32-bit arithmetic, and checking the most recent TCP flow before using its hash table. Each build was compared against the ordered-retry build in ten interleaved 128 MiB transfers per direction. Median paired download and upload differences were −1.7% and +1.4% for the direct write, −0.9% and +0.2% for the checksum change, and −3.5% and +2.0% for recent-flow lookup. All three passed the Android DNS and queue smoke test. These builds were excluded from the release. The runs were local to the phone and kept the active VPN session in place.

In seven new interleaved 128 MiB transfers per direction, the ordered-retry release reached median download of 1,475.48 Mbps versus 1,140.10 Mbps for HEV (+29.4%). Median upload was 1,409.34 Mbps versus 867.65 Mbps (+62.4%). Median engine CPU time was 0.386 s versus 0.405 s on download and 0.399 s versus 0.478 s on upload. Zeptun recorded zero TUN drops, pool exhaustion, and TCP retransmissions in these runs. The test excludes internet routing and the Android packet-filter thread.

## PoW internet comparison on the phone

Before installing the ordered-retry release, the phone's active PoW session used Zeptun with the packet-size fix. Two 4 MiB downloads through the VPN measured 2.37 and 3.34 Mbps, and two uploads measured 3.07 and 3.13 Mbps. Equivalent requests through the PoW session's local device-facing SOCKS listener measured 2.44 and 3.63 Mbps on download, and 3.03 and 2.71 Mbps on upload. The VPN samples had successful HTTP responses and full-payload TUN counter deltas. The SOCKS samples used the same endpoint. Relay variation between requests limits this comparison, but the similar rates put the observed PoW internet bottleneck beyond TUN during this session.

The installed ARM64 release was verified by SHA-256. Comparing its archive entries with the previous APK found the updated Zeptun library and corresponding signing entries.

## Ordered-retry release over the full VPN

All six engine and backend combinations connected on the USB phone and completed HTTPS download and upload with the full payload confirmed by TUN counters. They used the same Wi-Fi, which reported 573 Mbps in each direction, and the same HTTPS endpoint. PoW used Psiphon over WARP for both sessions and the values below are medians of two 8 MiB transfers per direction. Xray used the retained VLESS profile for one 8 MiB transfer per direction. Tor used WebTunnel for one 4 MiB transfer per direction and could rebuild its circuits between sessions. Xray's stable choice uses its internal TUN. The stable choices for PoW and Tor use HEV.

| Engine | Stable download | Zeptun download | Stable upload | Zeptun upload |
| --- | ---: | ---: | ---: | ---: |
| PoW | 3.38 Mbps | 3.46 Mbps (+2.2%) | 2.96 Mbps | 2.99 Mbps (+1.0%) |
| Tor | 11.20 Mbps | 9.18 Mbps (−18.1%) | 5.74 Mbps | 6.97 Mbps (+21.5%) |
| Xray | 25.20 Mbps | 24.91 Mbps (−1.2%) | 23.49 Mbps | 24.75 Mbps (+5.4%) |

DNS over UDP returned 25/25 responses in each session. The stable Xray upload recorded 151 drops in the Android TUN transmit queue, versus zero in the Zeptun upload. During the PoW downloads, the two Android packet-filter threads used 123 CPU ticks with Zeptun and 148 with HEV. During PoW uploads they used 21 and 33 ticks, respectively. Combined PSS samples for the main and primary PoW processes ranged from 213 to 218 MiB. The measurements are per-session observations and include system and relay variation.

The phone was restored to its original PoW and Zeptun selection on the updated release. After reconnection, one 1 MiB transfer in each direction passed HTTP and TUN byte checks, and all 25 DNS queries completed.

## Tor repeat with a SOCKS control in each session

The repeat measured two verified 4 MiB HTTPS downloads through the VPN, followed by two downloads from the same endpoint through that session's device-facing Tor SOCKS listener. This bypasses TUN and leaves the Tor session running. Individual requests can still use different circuits because Tor assigns streams to compatible circuits. See [Tor stream isolation and circuit sharing](https://spec.torproject.org/path-spec/stream-isolation.html).

| Median download | HEV session | Zeptun session |
| --- | ---: | ---: |
| Full VPN | 9.29 Mbps | 9.59 Mbps |
| Same session's SOCKS listener | 9.08 Mbps | 9.05 Mbps |

The repeat did not reproduce the previous 18.1% Tor download deficit. Both VPN sessions delivered the full payload with zero Android TUN drops and returned 25/25 UDP DNS responses. Android denied direct interface queries, so this repeat could not independently confirm the Zeptun interface MTU. The phone was reconnected to its original PoW and Zeptun combination and passed a 1 MiB download and 25 DNS queries.

## HEV and Zeptun with a slow local packet reader

The ARM64 fixture verified 4 MiB per transfer, with three interleaved trials in each direction. With a 16 KiB requested socket send buffer, HEV reached the 20-second download deadline in all six trials after receiving roughly 81–82 KiB. Zeptun completed all six downloads. These failures have no comparable completed-download speed.

The repeat requested the same 256 KiB packet socket buffers as the Android app. Android reported an effective send buffer of 512 KiB. All transfers completed at this size.

| Pause before reading | HEV download | Zeptun download | HEV upload | Zeptun upload |
| --- | ---: | ---: | ---: | ---: |
| 2 ms | 72.30 Mbps | 163.78 Mbps | 68.61 Mbps | 114.21 Mbps |
| 8 ms | 37.59 Mbps | 52.57 Mbps | 36.67 Mbps | 41.89 Mbps |

Zeptun recorded no drops, pool exhaustion, or TCP retransmissions. The fixture uses loopback SOCKS and a delayed packet reader. It measures the TUN engines under controlled pressure and excludes internet relays and the app's Java packet filter.

## TCP output under concurrent load

When several TCP flows sent to the same Android packet socket, Zeptun could exhaust its 128 deferred-write slots and still advance TCP sequence numbers for packets that did not enter the queue. The fix limits each TCP send pass to available slots and resumes pending flows when the existing epoll writer frees space. Queue size, MTU and worker count stay fixed.

| Median of five verified pairs on the phone | Previous Zeptun | Queue-aware Zeptun |
| --- | ---: | ---: |
| Download, 8 flows and no artificial pause | 569.82 Mbps | 2,821.85 Mbps |
| Upload, 8 flows and no artificial pause | 2,754.17 Mbps | 2,721.26 Mbps |
| Download, 8 flows and 2 ms pause | 225.70 Mbps | 233.62 Mbps |
| Upload, 8 flows and 2 ms pause | 702.17 Mbps | 662.09 Mbps |
| Mixed upload and download, 8 flows and 2 ms pause | 373.29 Mbps | 380.82 Mbps |
| Download, 16 flows and 8 ms pause | 63.59 Mbps | 69.04 Mbps |
| Download, one 128 MiB flow | 1,850.74 Mbps | 1,977.59 Mbps |
| Upload, one 128 MiB flow | 1,377.44 Mbps | 1,410.22 Mbps |

Without a pause, median eight-flow download time in the Zeptun engine fell from 0.096 s of CPU time to 0.081 s. Median TUN output drops fell from 263 to zero, and TCP retransmissions from 154 to zero. The 16-flow test with a slow reader also eliminated the 726 median drops and 314 retransmissions. Upload dropped 1.2% without an artificial pause and 5.7% with the 2 ms pause. All figures in this table are local, without the VPN uplink or remote relay.

In a separate three-pair run with eight flows and no artificial pause, median upload was 709.05 Mbps for HEV and 2,925.96 Mbps for queue-aware Zeptun (4.13×). Zeptun completed all three downloads at a median of 1,716.58 Mbps with zero packet drops and retransmissions. HEV reached the fixture's 20-second deadline in all three downloads, having completed one to three flows out of eight. There is no measured HEV rate for the completed eight-flow download.

The signed ARM64 release was installed and verified by SHA-256. Compared with the previous ARM64 APK, its app payload changed only in `libzeptun-jni.so`. The phone completed both directions through Zeptun on PoW, Tor and Xray, with full HTTPS responses, matching TUN byte counts and 25/25 DNS replies per engine. This produced median download/upload rates of 2.71/2.50 Mbps for PoW (two 8 MiB transfers in each direction), 5.31/6.29 Mbps for Tor (one 4 MiB transfer per direction), and 8.59/13.48 Mbps for Xray (one 8 MiB transfer per direction). These were release connectivity checks. The earlier internet runs were separate sessions, so their different rates do not isolate the effect of this patch.

After restoring the original PoW and Zeptun selection, four concurrent 1 MiB HTTPS transfers in each direction completed with matching TUN byte counts. The aggregate rates, including request setup and wall-clock time for the group, were 6.07 Mbps download and 4.99 Mbps upload. This run covered the installed release and had no concurrent HEV control.

## Upload buffer and socket-write experiments

On Android, the first experiment temporarily held the existing packet buffer for a full-sized upload segment when the stream queue was empty, and used `send` for a single buffer. The second used `send` alone. Both retained the existing completion and partial-write handling. See [Linux socket send operations](https://man7.org/linux/man-pages/man2/send.2.html).

The combined change improved median paired single-flow upload by 3.7% in the first seven comparisons. The 5 ms delayed SOCKS reader also showed lower engine CPU time in each of the first five upload pairs. Neither result held when the three variants were interleaved with byte-offset verification and a different deterministic payload per flow.

| Median of six pairs with byte verification | Current release | Retain first buffer and use `send` | `send` only |
| --- | ---: | ---: | ---: |
| One 128 MiB upload | 1,350.36 Mbps | 1,271.18 Mbps | 1,335.93 Mbps |
| Eight uploads, 128 MiB total | 3,223.27 Mbps | 3,185.37 Mbps | 3,192.22 Mbps |
| Eight uploads with a SOCKS reader delay, 32 MiB total | 191.16 Mbps | 189.67 Mbps | 188.67 Mbps |
| Eight mixed transfers with a packet-reader delay, 32 MiB total | 353.15 Mbps | 355.36 Mbps | 354.26 Mbps |
| Eight downloads, 32 MiB total | 2,595.46 Mbps | 2,625.36 Mbps | 2,571.26 Mbps |

All 90 transfers completed with byte verification, zero TUN output drops, zero pool exhaustion events, and zero Zeptun TCP retransmissions. The repeat found no reliable gain across upload workloads, so the two engine changes were removed. The final fixture keeps SOCKS-side pacing and tests payload contents at their expected stream offsets.

## Android packet forwarding cost

Two Unix packet socket pairs on the phone reproduced the read/write loop used by the Android packet filter. Each run verified the sequence, length and contents of 90,000 packets. The mixed workload had one 60-byte packet for every three 1,400-byte packets. CPU time is for the forwarding thread. The fixture leaves out packet policy, the VPN TUN driver and the internet relay.

| Median local result | Array throughput | Candidate throughput | Array CPU | Candidate CPU |
| --- | ---: | ---: | ---: | ---: |
| Direct `ByteBuffer`, 1,400-byte packets | 2,469 Mbps | 2,193 Mbps | 0.334 s | 0.285 s |
| Direct `ByteBuffer`, mixed sizes | 2,087 Mbps | 2,122 Mbps | 0.327 s | 0.278 s |
| Native batch receive, 1,400-byte packets | 2,450 Mbps | 2,509 Mbps | 0.324 s | 0.195 s |
| Native batch receive, mixed sizes | 2,191 Mbps | 1,927 Mbps | 0.312 s | 0.193 s |

The direct-buffer comparison used eight pairs per workload. The native comparison rotated array, one-packet native reads and batches of up to 16 in nine repeats. One-packet native forwarding had lower CPU time and lower throughput than the array in both workloads. Native batching reduced forwarding-thread CPU time by about 38–40%, while mixed-packet throughput fell by 12%. The application still uses the existing Java forwarding loop. See [Android `ByteBuffer` I/O implementation](https://android.googlesource.com/platform/libcore/+/refs/heads/main/luni/src/main/java/libcore/io/Linux.java).

## Concurrent PoW internet comparison with SOCKS controls

On the installed queue-aware release, each group ran four 1 MiB HTTPS requests in parallel. All 64 requests completed. VPN transfers increased the TUN byte counter by at least the full payload. SOCKS groups used the same PoW session's device-facing listener, with less than 9 KiB of other traffic observed in the corresponding TUN direction during each group. Group rates include request setup and process launch.

| Run | VPN download | VPN upload | SOCKS download | SOCKS upload |
| --- | ---: | ---: | ---: | ---: |
| Zeptun before reconnect | 1.85 Mbps | 4.84 Mbps | 3.62 Mbps | 5.08 Mbps |
| HEV first | 4.61 Mbps | 4.75 Mbps | 4.34 Mbps | 5.59 Mbps |
| HEV repeat | 2.14 Mbps | 4.87 Mbps | 3.18 Mbps | 4.89 Mbps |
| Zeptun after reconnect | 3.81 Mbps | 5.28 Mbps | 3.79 Mbps | 4.99 Mbps |

Initial response time for the first Zeptun VPN download group had a median of 6.22 s, compared with 0.88 s after reconnecting. The two HEV VPN download groups varied from 1.66 s to 4.30 s. These timings include DNS, connection and TLS setup, and the server response. No phase timing was collected. The similar VPN and SOCKS rates after reconnect show little TUN headroom in that run. PoW remained connected with Zeptun and returned all 25 DNS responses after restoration.

## PoW connection phase timing

On the phone, a staged HTTP/1.1 client opened fresh TLS sessions with Android's default trust manager and HTTPS hostname verification. Twenty small requests through the active Zeptun VPN and twenty through its SOCKS listener completed. The VPN medians were 2.62 ms for DNS, 2.78 ms for local TCP, 461 ms for TLS and 290 ms from request write to first response byte. The SOCKS medians were 245 ms for SOCKS negotiation, 335 ms for TLS and 292 ms from request to first byte.

The loaded comparison used four parallel downloads per group and verified the full 1 MiB response body in each of 32 requests. Through the VPN, all requests used an Android fake-DNS address. The TLS clock starts after the client's TCP connection has opened, so it can include waiting for the internal SOCKS connection to finish.

| VPN run | DNS | Local TCP | TLS | Request to first byte | Read 1 MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| Zeptun before reconnect | 2.87 ms | 2.54 ms | 345 ms | 720 ms | 5.67 s |
| HEV first | 4.62 ms | 2.66 ms | 631 ms | 241 ms | 4.67 s |
| HEV repeat | 3.75 ms | 3.06 ms | 825 ms | 321 ms | 3.27 s |
| Zeptun after reconnect | 3.81 ms | 2.03 ms | 422 ms | 325 ms | 3.10 s |

Values are medians of four transfers per run. The largest measured DNS plus local TCP time was under 12 ms. The original 6-second initial delay did not recur in the staged experiment, and the earlier client's protocol and process layout differed. This result locates the measured delay beyond the local TCP handshake without attributing it to a specific relay or TLS step. PoW and Zeptun were restored, and the phone completed 25/25 DNS requests after the switch. See [Android TLS parameters and endpoint verification](https://developer.android.com/reference/javax/net/ssl/SSLParameters.html).

A local loopback fixture verified 60 short transfers while varying a delay before the SOCKS CONNECT response. With a 400 ms delay, the existing Zeptun configuration reported local TCP ready in a median of 1.0 ms, and the first download payload reached the peer at 405.6 ms. Disabling early TCP acceptance moved local TCP readiness to 404.8 ms and left the first-payload median at 405.6 ms. Upload confirmation arrived at 413.1 ms with early acceptance and 421.4 ms without it. These measurements explain how upstream setup can be included in the live TLS timing. The fixture does not reproduce the internet path or explain the earlier 6-second outlier. The release retains early acceptance.

## UDP payload throughput through SOCKS5

The ARM64 phone ran both engines through the same borrowed packet socket and a loopback SOCKS5 UDP association. The sender paced 1,200-byte payloads, and the receiver verified contents and sequence numbers. Five alternating runs per row and backend produced the following median p95 latency and engine CPU time. The requested payload rates were 19.2, 115.2 and 288 Mbps.

| Workload | HEV p95 | Zeptun p95 | HEV CPU | Zeptun CPU |
| --- | ---: | ---: | ---: | ---: |
| Upload, 2,000 packets/s | 1.707 ms | 1.433 ms | 0.271 s | 0.195 s |
| Download, 2,000 packets/s | 1.544 ms | 1.493 ms | 0.210 s | 0.210 s |
| Upload, 12,000 packets/s | 0.806 ms | 0.785 ms | 0.589 s | 0.479 s |
| Download, 12,000 packets/s | 0.652 ms | 0.593 ms | 0.478 s | 0.470 s |
| Upload, 30,000 packets/s | 1.256 ms | 0.674 ms | 0.789 s | 0.695 s |
| Download, 30,000 packets/s | 0.484 ms | 0.471 ms | 0.673 s | 0.703 s |

Both engines delivered every packet at the two lower rates. At 30,000 packets/s, out of 300,000 sent in each direction per engine, HEV missed 78 in upload and zero in download. Zeptun missed 13 in upload and five in download. No duplicate or reordered packets were recorded. Zeptun's TUN drop and pool-exhaustion counters stayed at zero, so those counters do not identify where the few packets were lost. The fixture tests ordinary UDP through the engines and excludes remote relays, the Android packet filter, and the bandwidth of the radio link. See [SOCKS5 UDP framing](https://www.rfc-editor.org/rfc/rfc1928#section-7).

An Android variant avoided asking the kernel for the outer sender address on SOCKS receive and requested ancillary control data only when UDP GRO was active. In seven paired Zeptun download runs at each rate, the median paired CPU change was +0.9% at 12,000 packets/s and −2.7% at 30,000 packets/s. At the higher rate the current code missed 155 out of 420,000 packets and the variant missed 126. The worst single trial missed 48 with the current code and 68 with the variant. The variant also had two out-of-order packets. This did not establish a consistent improvement, so it was removed. The fixture's throughput timer ends at the last payload arrival and excludes the timeout used to count losses.
