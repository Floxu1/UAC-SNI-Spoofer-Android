// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import com.uacspoofer.mobile.mci.DomesticDirect
import com.uacspoofer.mobile.settings.NetworkGuardStore
import com.uacspoofer.mobile.settings.AdvancedSettingsData
import com.uacspoofer.mobile.vpn.SocksDnsProbe
import com.uacspoofer.mobile.vpn.TunPacketFilter
import com.uacspoofer.mobile.vpn.TunStats
import com.uacspoofer.mobile.vpn.VpnPauseStore
import go.Seq
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

/**
 * Runs engine 4 on the same bundled Xray core engine 1 uses (libv2ray for the TUN, libxray.so
 * for proxy mode), with a config that has no server at all.
 */
class DirectConnectionCoordinator(private val context: VpnService) {
    private var controller: CoreController? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var process: Process? = null
    private val maskProcesses = mutableListOf<Process>()
    private val dnsProbe = SocksDnsProbe()
    private val dnsSelector = DirectDnsSelector(dnsProbe)
    private var selectedDns: DirectDnsSelection? = null
    private val memory = DirectPathMemory(context)
    private var sessionSettings = DirectEngineSettings.DEFAULT
    private var sessionNetwork: String? = null
    private var broker: OpenRungBroker? = null
    private var relayLink: OpenRungNetwork? = null
    private var relay: OpenRungRelay? = null
    private var leasedRelay: OpenRungRelay? = null
    private var lease: OpenRungLease? = null
    private var nextRenewal = 0L
    internal val usingOpenRung get() = sessionSettings.openRung
    private var nativePort: Int? = null
    private var learnedRoute: String? = null
    private var rememberTraffic = false
    private var savedTag: String? = null
    private var statsReadAt = -1_000L
    private var foreignRx = 0L
    private var foreignTx = 0L
    private val routeBytes = mutableMapOf<String, Long>()
    private val dnsKey get() = "dns/${sessionSettings.wireGuardOverDirect}/${sessionSettings.exitProvider.id}/${sessionSettings.requestedCountry}"
    private var up = 0L
    private var down = 0L
    @Volatile private var port = 0
    private val wireGuard = DirectWireGuard(context)
    private val countryExit = DirectCountryExit(context)
    private var gate: GateExit? = null
    private fun exitRunning() = when (sessionSettings.exitProvider) {
        DirectExitProvider.VPN_GATE, DirectExitProvider.RISEUP -> gate?.isRunning() == true
        DirectExitProvider.PSIPHON -> countryExit.isRunning()
        DirectExitProvider.AUTOMATIC -> true
    }

    private suspend fun startExit(base: Int, port: Int, country: String = sessionSettings.requestedCountry, previous: String? = null): String = when (sessionSettings.exitProvider) {
        DirectExitProvider.VPN_GATE, DirectExitProvider.RISEUP -> GateExit(context, sessionSettings.exitProvider).also { gate = it }
            .let { exit ->
                val key = "relay/${sessionSettings.exitProvider.id}/$country"
                val preferred = if (sessionSettings.learnRoutes) memory.recall(sessionNetwork, key) else null
                val observed = exit.start(base, port, country, sessionSettings.gateCacheHours, previous, preferred)
                if (sessionSettings.learnRoutes && sessionNetwork == memory.network()) {
                    exit.activeRelay?.let { memory.remember(sessionNetwork, key, it) }
                }
                observed
            }
        DirectExitProvider.PSIPHON -> countryExit.start(base, sessionSettings.exitCountryCode.uppercase(java.util.Locale.US), port)
        DirectExitProvider.AUTOMATIC -> error("Automatic has no secondary exit")
    }

    private suspend fun stopExit() {
        gate?.stop()
        gate = null
        countryExit.stop()
    }
    private var exitSocksPort: Int? = null
    private var exitCountryCode = ""

    suspend fun connect(
        advanced: AdvancedSettingsData,
        proxyMode: Boolean,
        establishTun: () -> ParcelFileDescriptor?,
    ) {
        val settings = DirectEngineStore.get(context).snapshot()
        val s = advanced.validated()
        stop()
        sessionSettings = settings
        if (settings.openRung) {
            check((com.uacspoofer.mobile.BuildConfig.OPENRUNG_TEST || com.uacspoofer.mobile.BuildConfig.DEBUG))
            connectOpenRung(s, proxyMode, establishTun)
            return
        }
        AppLogRepository.info(
            LogSource.XRAY,
            "Direct session: scan=${settings.scanMode.id} auto_dns=${settings.autoSelectDns} " +
                "mode=${if (proxyMode) "proxy" else "vpn"} mtu=${s.tunMtu} cloud_transport=${settings.wireGuardOverDirect}",
        )
        probeTimeoutMs = PROBE_TIMEOUT_MS
        sessionNetwork = memory.network()
        learnedRoute = if (!settings.wireGuardOverDirect && settings.learnRoutes)
            memory.recall(sessionNetwork, "route") else null
        verifyDirectStartup(
            start = { skipIp -> startAndVerify(settings, s, proxyMode, establishTun, skipIp) },
            selectedCarrier = { if (settings.wireGuardOverDirect) wireGuard.selectedCarrierIp() else null },
            prepareRetry = { failedCarrier, detail ->
                AppLogRepository.warning(
                    LogSource.XRAY,
                    "UAC Direct startup verification failed via $failedCarrier; trying another route: $detail",
                )
                // Keep capturing VPN traffic while the replacement carrier starts.
                stopConnection(keepTun = true)
            },
        )
    }

    private suspend fun connectOpenRung(s: AdvancedSettingsData, proxyMode: Boolean, establishTun: () -> ParcelFileDescriptor?) {
        val deadline = SystemClock.elapsedRealtime() + 90_000L
        DirectStatusStore.setOpenDirectStep(OpenDirectStep.NETWORK)
        port = s.socksPort
        probeTimeoutMs = OPENRUNG_COLD_TIMEOUT_MS
        sessionNetwork = if (sessionSettings.learnRoutes) memory.network() else null
        val country = sessionSettings.openRungCountry
        val memoryKey = "openrung-relay/$country"
        val preferred = memory.recall(sessionNetwork, memoryKey)
        val preferredId = preferred?.substringBefore('|')
        val link = OpenRungNetwork.select(context)
        if (!proxyMode) descriptor = checkNotNull(establishTun()) { "OpenDirect TUN unavailable" }
        relayLink = link
        val client = OpenRungBroker(link.network, context)
        broker = client
        val grant = withContext(Dispatchers.IO) {
            client.access(country = country, progress = { DirectStatusStore.setOpenDirectStep(it) })
        }
        lease = grant
        nextRenewal = grant.renewAt
        AppLogRepository.info(LogSource.XRAY, "OpenDirect: verified Azure broker signature, candidates=${grant.relays.size}")
        var failure = "OpenDirect relay unavailable"
        for ((index, issued) in grant.relays.sortedBy { it.id != preferredId }.withIndex()) {
            leasedRelay = issued
            val publicFirst = preferred == "${issued.id}|public"
            for (viaPublic in listOf(publicFirst, !publicFirst)) {
                currentCoroutineContext().ensureActive()
                check(SystemClock.elapsedRealtime() < deadline) { "OpenDirect connection time budget exhausted" }
                check(SystemClock.elapsedRealtime() < grant.expiresAt) { "OpenDirect relay credential expired" }
                val candidate = if (viaPublic) {
                    try {
                        withContext(Dispatchers.IO) { client.publicAddress(issued) } ?: continue
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogRepository.warning(LogSource.XRAY, "OpenDirect alternate address unavailable: ${e.javaClass.simpleName}")
                        continue
                    }
                } else issued
                if (viaPublic && !publicFirst && openDirectTcpState(link, candidate) != "reachable") {
                    AppLogRepository.warning(LogSource.XRAY, "OpenDirect alternate address TCP unavailable country=${candidate.country}")
                    continue
                }
                relay = candidate
                val endpoint = if (viaPublic) "public" else "access"
                AppLogRepository.info(LogSource.XRAY,
                    "OpenDirect relay attempt country=${candidate.country} server=${index + 1}/${grant.relays.size} endpoint=$endpoint")
                DirectStatusStore.setOpenDirectStep(OpenDirectStep.CONNECTING, index + 1, grant.relays.size)
                try {
                    synchronized(this) { start(sessionSettings, s, proxyMode, false, establishTun) }
                    DirectStatusStore.setOpenDirectStep(OpenDirectStep.VERIFYING)
                    val probe = kotlinx.coroutines.withTimeoutOrNull((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) {
                        verify(s)
                    } ?: throw java.io.IOException("OpenDirect connection time budget exhausted")
                    if (probe.ok) {
                        memory.remember(sessionNetwork, memoryKey, if (viaPublic) "${candidate.id}|public" else candidate.id)
                        OpenRungIdentity.selected(context, client.identityGeneration, candidate)
                        AppLogRepository.success(LogSource.XRAY, "OpenDirect payload verified endpoint=$endpoint: ${probe.detail}")
                        return
                    }
                    val tcp = openDirectTcpState(link, candidate)
                    failure = "country=${candidate.country} endpoint=$endpoint relay_tcp=$tcp; ${probe.detail}"
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = "Xray startup failed: ${e.javaClass.simpleName}"
                }
                AppLogRepository.warning(LogSource.XRAY, "OpenDirect relay failed: $failure")
                synchronized(this) { stopLocked(keepTun = true) }
            }
        }
        throw java.io.IOException("OpenDirect: $failure")
    }

    private suspend fun openDirectTcpState(link: OpenRungNetwork, candidate: OpenRungRelay): String = withContext(Dispatchers.IO) {
        try {
            link.network.socketFactory.createSocket().use {
                it.connect(InetSocketAddress(candidate.address, candidate.port), 2_000)
            }
            "reachable"
        } catch (e: java.io.IOException) { e.javaClass.simpleName }
    }

    internal suspend fun maintainOpenRungLease(): Boolean {
        val grant = lease ?: return true
        val now = SystemClock.elapsedRealtime()
        if (now < nextRenewal) return now < grant.expiresAt
        val client = broker ?: return false
        val active = relay ?: return false
        val issued = leasedRelay ?: return false
        return try {
            val renewed = withContext(Dispatchers.IO) { client.access(active.id) }
            if (broker !== client || relay !== active) return true
            val peer = renewed.relays.single()
            if (peer.credential != issued.credential || peer.address != issued.address || peer.publicKey != issued.publicKey ||
                peer.shortId != issued.shortId || peer.serverName != issued.serverName || peer.port != issued.port) return false
            leasedRelay = peer
            lease = renewed
            nextRenewal = renewed.renewAt
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            if (e is OpenRungBroker.Status && e.code in 400..499 && e.code != 429) return false
            nextRenewal = minOf(now + 60_000, grant.expiresAt)
            SystemClock.elapsedRealtime() < grant.expiresAt
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun startAndVerify(
        settings: DirectEngineSettings,
        s: AdvancedSettingsData,
        proxyMode: Boolean,
        establishTun: () -> ParcelFileDescriptor?,
        excludedCarrierIp: String?,
    ): ProbeResult = coroutineScope {
        DirectStatusStore.setDnsSelection(null)
        val chainedPort = if (settings.wireGuardOverDirect) {
            val detail = if (excludedCarrierIp == null) "Preparing WireGuard over Direct" else "Trying another route"
            DirectStatusStore.update(DirectPhase.BUILDING, 10, detail)
            wireGuard.start(settings, excludedCarrierIp)
        } else null
        nativePort = chainedPort
        val extraExit = chainedPort != null && settings.exitProvider != DirectExitProvider.AUTOMATIC
        val selectedExitPort = if (extraExit) countryExit.allocatePort() else chainedPort
        val region = if (extraExit) {
            DirectStatusStore.update(DirectPhase.STARTING, 35, "Connecting " + settings.exitProvider.id)
            startExit(checkNotNull(chainedPort), checkNotNull(selectedExitPort))
        } else null
        val dns = if (settings.autoSelectDns) {
            DirectStatusStore.update(DirectPhase.STARTING, 45, "Testing secure DNS")
            val resolverProxy = selectedExitPort?.let { Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", it)) }
                ?: Proxy.NO_PROXY
            dnsSelector.select(resolverProxy, if (settings.learnRoutes) memory.recall(sessionNetwork, dnsKey) else null).also {
                DirectStatusStore.setDnsSelection(it)
                AppLogRepository.info(
                    LogSource.XRAY,
                    it?.let { "UAC Direct DNS selected: ${it.resolver.id} ${it.latencyMs}ms" }
                        ?: "UAC Direct DNS selection: no resolver passed, using configured DNS",
                )
            }
        } else null
        synchronized(this@DirectConnectionCoordinator) {
            selectedDns = dns
            exitSocksPort = selectedExitPort
            exitCountryCode = region.orEmpty()
            port = s.socksPort
            if (chainedPort == null) DirectStatusStore.update(DirectPhase.BUILDING, 20, "Building direct TLS routes")
            AppLogRepository.info(
                LogSource.XRAY,
                "UAC Direct: adaptive=${settings.adaptiveClientHello} manual=${settings.fragmentEnabled}",
            )
            val detail = when {
                chainedPort != null -> "WireGuard handshake and data verified via Direct"
                else -> "Starting Xray with direct outbounds"
            }
            DirectStatusStore.update(DirectPhase.STARTING, 50, detail)
            val attempt = runCatching { start(settings, s, proxyMode, noise = true, establishTun) }
            if (attempt.isFailure && settings.udpNoise) {
                AppLogRepository.warning(LogSource.XRAY, "UAC Direct: retrying startup without UDP noise", attempt.exceptionOrNull())
                stopLocked(keepTun = true)
                start(settings, s, proxyMode, noise = false, establishTun)
            } else {
                attempt.getOrThrow()
            }
        }

        DirectStatusStore.update(DirectPhase.CHECKING, 75, "Checking DNS and HTTPS payload")
        val rounds = when {
            region != null -> 8
            settings.adaptiveClientHello -> 3
            else -> 2
        }
        suspend fun verifyRound(round: Int): ProbeResult {
            val started = SystemClock.elapsedRealtime()
            val result = verify(s)
            if (!result.ok) {
                AppLogRepository.debug(
                    LogSource.XRAY,
                    "Direct DNS/HTTPS startup check $round/$rounds failed after " +
                        "${SystemClock.elapsedRealtime() - started} ms: ${result.detail}",
                )
            }
            return result
        }
        var result = verifyRound(1)
        for (round in 1 until rounds) {
            if (result.ok) break
            delay(if (region != null) 1_000 else 300)
            result = verifyRound(round + 1)
        }
        if (!result.ok) {
            val repaired = try {
                repair(s, proxyMode, result)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogRepository.warning(LogSource.XRAY, "Direct startup layer repair failed", e)
                null
            }
            if (repaired != null) result = repaired
        }
        if (result.ok) {
            if (settings.learnRoutes && sessionNetwork != null && sessionNetwork == memory.network()) {
                selectedDns?.let { memory.remember(sessionNetwork, dnsKey, it.resolver.id) }
            }
            if (chainedPort != null && settings.learnRoutes) wireGuard.rememberVerifiedCompatibilityRoute()
            AppLogRepository.success(LogSource.XRAY, "UAC Direct DNS and HTTPS verified: ${result.detail}")
        }
        result
    }

    data class ProbeResult(val ok: Boolean, val detail: String, val dnsOk: Boolean? = null, val latencyMs: Long? = null)

    private suspend fun probeLayer(label: String, port: Int, host: String = "127.0.0.1"): ProbeResult {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
        val quick = probe(PAYLOAD_DIAGNOSTIC_URL, proxy, timeoutMs = DIAGNOSTIC_TIMEOUT_MS)
        val result = if (quick.ok) quick else probe(PROBE_URLS.first(), proxy, timeoutMs = probeTimeoutMs)
        AppLogRepository.debug(LogSource.XRAY, "Direct payload layer=$label ok=${result.ok} ${result.detail}")
        return result
    }

    @Volatile private var probeTimeoutMs = PROBE_TIMEOUT_MS

    private suspend fun diagnosePayloadFailure(
        nativePort: Int,
        exitPort: Int?,
        settings: AdvancedSettingsData,
        dnsOk: Boolean?,
    ) = coroutineScope {
        val native = async(Dispatchers.IO) { probeLayer("native_after_xray", nativePort) }
        val xray = async(Dispatchers.IO) { probeLayer("xray", settings.socksPort, settings.socksAddress) }
        val exit = exitPort?.takeIf { it != nativePort }?.let {
            async(Dispatchers.IO) { probeLayer("country_exit", it) }
        }
        val nativeOk = native.await().ok
        val xrayOk = xray.await().ok
        val exitOk = exit?.await()?.ok
        val stage = failedDirectLayer(nativeOk, exitOk, xrayOk, dnsOk)
        AppLogRepository.warning(LogSource.XRAY, "Direct payload check: layer=$stage native=$nativeOk xray=$xrayOk exit=$exitOk")
        stage
    }

    /** The service serializes runtime repair with pause, recovery and disconnect. */
    suspend fun repair(settings: AdvancedSettingsData, proxyMode: Boolean, failure: ProbeResult): ProbeResult? {
        if (VpnPauseStore.isPaused() || usingOpenRung) return null
        val native = nativePort
        val exit = exitSocksPort
        val stage = when {
            native != null && !wireGuard.isRunning() -> return null
            native != null && exitCountryCode.isNotEmpty() && !exitRunning() -> FailedLayer.EXIT
            native != null -> diagnosePayloadFailure(native, exit, settings, failure.dnsOk)
            failure.dnsOk == false -> FailedLayer.DNS
            else -> FailedLayer.XRAY
        }
        when (stage) {
            FailedLayer.HEALTHY -> return ProbeResult(true, "Direct HTTPS payload recovered; DNS verified", true)
            FailedLayer.CARRIER -> return null
            FailedLayer.EXIT -> {
                if (native == null || exit == null || exitCountryCode.isEmpty()) return null
                val previous = gate?.activeRelay
                val country = if (gate != null) exitCountryCode else sessionSettings.requestedCountry
                stopExit()
                exitCountryCode = startExit(native, exit, country, previous)
            }
            FailedLayer.DNS, FailedLayer.XRAY -> {
                if (stage == FailedLayer.DNS && sessionSettings.autoSelectDns) {
                    val proxy = exit?.let { Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", it)) }
                        ?: Proxy(Proxy.Type.SOCKS, InetSocketAddress(settings.socksAddress, settings.socksPort))
                    val alternate = dnsSelector.select(proxy, excluded = selectedDns?.resolver?.id)
                    if (alternate == null) return null
                    selectedDns = alternate
                    DirectStatusStore.setDnsSelection(selectedDns)
                }
                if (stage == FailedLayer.XRAY) synchronized(this) {
                    if (learnedRoute != null) {
                        memory.forget(sessionNetwork, "route")
                        learnedRoute = null
                        routeBytes.clear()
                        savedTag = null
                    }
                }
                reloadForPause(settings, proxyMode)
            }
        }
        currentCoroutineContext().ensureActive()
        return verify(settings)
    }

    suspend fun verify(settings: AdvancedSettingsData, tryLightCheck: Boolean = false): ProbeResult = coroutineScope {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(settings.socksAddress, settings.socksPort))
        val targets = if (usingOpenRung) OPENRUNG_PROBE_URLS else PROBE_URLS
        if (tryLightCheck) {
            val light = withContext(Dispatchers.IO) { probe(targets.last(), proxy, timeoutMs = 2_000) }
            if (light.ok) return@coroutineScope light
        }
        val timeout = probeTimeoutMs
        val dns = async {
            if (usingOpenRung) dnsProbe.verify(settings, totalTimeoutMs = timeout + 1_000L, socketTimeoutMs = timeout)
            else dnsProbe.verify(settings, socketTimeoutMs = PROBE_TIMEOUT_MS)
        }
        val https = firstVerified(targets, if (usingOpenRung) 1_200 else 200, ProbeResult::ok) { url -> probe(url, proxy, timeoutMs = timeout) }
        https.latencyMs?.let { probeTimeoutMs = (it * 3).coerceIn(PROBE_TIMEOUT_MS.toLong(), 12_000L).toInt() }
        val dnsResult = dns.await()
        ProbeResult(
            dnsResult.success && https.ok,
            "DNS=${if (dnsResult.success) "OK" else dnsResult.detail} " +
                "dns_elapsed_ms=${dnsResult.latencyMs ?: "unknown"} dns_rcode=${dnsResult.rcode} " +
                "dns_answers=${dnsResult.answerCount}; ${https.detail}",
            dnsOk = dnsResult.success,
        )
    }

    private suspend fun probe(url: String, proxy: Proxy, timeoutMs: Int = PROBE_TIMEOUT_MS): ProbeResult {
        val target = URL(url)
        val started = android.os.SystemClock.elapsedRealtime()
        var stage = "connect_or_response"
        return runCatching {
            withDirectHttps(target, proxy) { conn ->
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("Connection", "close")
                val status = conn.responseCode
                stage = "payload_read"
                val payload = if (status in 200..299) conn.inputStream.use { it.read(ByteArray(256)) } else 0
                val ms = android.os.SystemClock.elapsedRealtime() - started
                ProbeResult(payload > 0, "${target.host}=$status/${payload.coerceAtLeast(0)}B/${ms}ms", latencyMs = ms.takeIf { payload > 0 })
            }
        }.getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            val failure = it.cause?.message ?: it.message
            val elapsed = SystemClock.elapsedRealtime() - started
            ProbeResult(
                false,
                "${target.host}=${it.javaClass.simpleName} stage=$stage elapsed_ms=$elapsed " +
                    failure.orEmpty().lineSequence().firstOrNull().orEmpty().take(120),
            )
        }
    }

    private fun start(
        settings: DirectEngineSettings,
        s: AdvancedSettingsData,
        proxyMode: Boolean,
        noise: Boolean,
        establishTun: () -> ParcelFileDescriptor?,
    ) {
        val config = writeConfig(settings, s, proxyMode, noise)
        if (proxyMode) {
            startProcess(config.takeIf { usingOpenRung })
            return
        }
        val tun = descriptor ?: checkNotNull(establishTun()) { "VpnService.Builder.establish returned null" }
        descriptor = tun
        startController(config, tun)
        AppLogRepository.info(LogSource.TUN, "UAC Direct TUN started (MTU ${s.tunMtu}, noise=$noise)")
    }

    private fun writeConfig(
        settings: DirectEngineSettings,
        s: AdvancedSettingsData,
        proxyMode: Boolean,
        noise: Boolean,
    ): String {
        if (usingOpenRung) {
            return DirectXrayConfig.openRung(checkNotNull(relay), checkNotNull(relayLink), s.socksAddress, s.socksPort,
                s.tunMtu, nativeTun = !proxyMode, paused = VpnPauseStore.isPaused())
        }
        DomesticDirect.ensure(context)
        DomesticDirect.applyEnabled(NetworkGuardStore.get(context).snapshot().iranDirect)
        stopMasks()
        val masks = if (exitSocksPort == null && settings.adaptiveClientHello && !VpnPauseStore.isPaused()) {
            startMasks(settings.ipv6)
        } else emptyMap()
        return DirectXrayConfig.build(
            settings, s.socksAddress, s.socksPort, s.tunMtu,
            nativeTun = !proxyMode, noiseAllowed = noise, maskPorts = masks,
            wireGuardSocksPort = exitSocksPort,
            countryExit = exitCountryCode.isNotEmpty(),
            sessionDns = selectedDns?.resolver,
            learnedRoute = learnedRoute,
        ).also { File(context.filesDir, "xray-direct.json").writeText(it) }
    }

    private fun startMasks(ipv6: Boolean): Map<String, Int> {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libbyedpi.so")
        if (!binary.isFile) return emptyMap()
        val loopback = InetAddress.getByName("127.0.0.1")
        val ports = mutableMapOf<String, Int>()
        for ((name, options) in DirectXrayConfig.localMasks) {
            runCatching {
                val port = ServerSocket(0, 1, loopback).use { it.localPort }
                val command = listOf(
                    binary.absolutePath, "--ip", loopback.hostAddress, "--port", port.toString(),
                    "--no-udp", "--no-domain",
                ) + (if (ipv6) emptyList() else listOf("--no-ipv6")) + options
                val child = ProcessBuilder(command).redirectErrorStream(true).start()
                Thread {
                    runCatching { child.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { AppLogRepository.debug(LogSource.XRAY, "Direct $name: $it") }
                    } }
                }.apply { isDaemon = true }.start()
                if (awaitMaskReady(child, loopback, port)) {
                    maskProcesses += child
                    ports[name] = port
                } else {
                    stopProcess(child)
                    AppLogRepository.warning(LogSource.XRAY, "Direct $name skipped: helper did not answer SOCKS5")
                }
            }.onFailure { AppLogRepository.warning(LogSource.XRAY, "Direct could not start $name", it) }
        }
        return ports
    }

    private fun awaitMaskReady(child: Process, address: InetAddress, port: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 400L
        while (isAliveCompat(child) && SystemClock.elapsedRealtime() < deadline) {
            val ready = runCatching {
                Socket().use { socket ->
                    socket.soTimeout = 80
                    socket.connect(InetSocketAddress(address, port), 80)
                    socket.getOutputStream().write(byteArrayOf(5, 1, 0))
                    val input = socket.getInputStream()
                    input.read() == 5 && input.read() == 0
                }
            }.getOrDefault(false)
            if (ready) return true
            Thread.sleep(20)
        }
        return false
    }

    private fun stopMasks() {
        for (child in maskProcesses) stopProcess(child)
        maskProcesses.clear()
    }

    private fun startController(config: String, tun: ParcelFileDescriptor) {
        initRuntime(context)
        val core = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0L
            override fun shutdown(): Long = 0L
            override fun onEmitStatus(code: Long, message: String?): Long {
                if (!message.isNullOrBlank()) AppLogRepository.debug(LogSource.XRAY, "Direct status=$code: $message")
                return 0L
            }
        })
        controller = core
        core.startLoop(config, tun.fd)
        check(core.isRunning) { "Native Xray core did not enter running state" }
    }

    private fun startProcess(inMemory: String? = null) {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libxray.so")
        check(binary.isFile) { "Xray binary missing" }
        val config = File(context.filesDir, "xray-direct.json")
        val p = ProcessBuilder(binary.absolutePath, "run", "-config", if (inMemory == null) config.absolutePath else "stdin:")
            .directory(context.filesDir).redirectErrorStream(true).start()
        process = p
        if (inMemory != null) p.outputStream.bufferedWriter().use { it.write(inMemory) }
        Thread {
            runCatching { p.inputStream.bufferedReader().useLines { it.forEach { line -> AppLogRepository.info(LogSource.XRAY, line) } } }
        }.apply { isDaemon = true }.start()
        Thread.sleep(350)
        check(isAliveCompat(p)) { "Xray exited during startup" }
    }

    /**
     * Rebuild Direct routing on the existing TUN fd (Pause/Resume). Does not call establishTun.
     */
    @Synchronized
    fun reloadKeepingTun(advanced: AdvancedSettingsData) {
        val tun = checkNotNull(descriptor) { "Direct TUN is not established" }
        val settings = sessionSettings
        val s = advanced.validated()
        val config = writeConfig(settings, s, proxyMode = false, noise = settings.udpNoise)
        val paused = VpnPauseStore.isPaused()
        val pauseOk = !paused || usingOpenRung || (config.contains("\"network\":\"tcp,udp\"") && config.contains("direct-plain"))
        AppLogRepository.info(
            LogSource.TUN,
            "Direct reloadKeepingTun pause=$paused pauseRulePresent=$pauseOk",
        )
        val old = controller
        controller = null
        runCatching { old?.stopLoop() }
            .onFailure { AppLogRepository.warning(LogSource.XRAY, "Direct stop before reload failed", it) }
        startController(config, tun)
        TunPacketFilter.setEngineQuicRejection(!usingOpenRung && settings.blockQuic && !paused)
    }

    /** Proxy-mode Pause/Resume: rewrite config and restart the libxray process (no TUN). */
    @Synchronized
    fun reloadForPause(advanced: AdvancedSettingsData, proxyMode: Boolean) {
        if (!proxyMode) {
            reloadKeepingTun(advanced)
            return
        }
        val settings = sessionSettings
        val s = advanced.validated()
        val config = writeConfig(settings, s, proxyMode = true, noise = settings.udpNoise)
        stopProcess()
        startProcess(config.takeIf { usingOpenRung })
        AppLogRepository.info(
            LogSource.XRAY,
            "Direct proxy reloaded pause=${VpnPauseStore.isPaused()}",
        )
    }

    @Synchronized
    fun markConnected() {
        // Drain startup diagnostics before using outbound counters for learning.
        tunStats()
        rememberTraffic = true
        DirectStatusStore.update(
            DirectPhase.CONNECTED, 100,
            when {
                usingOpenRung -> "OpenDirect · DNS / HTTPS verified"
                exitCountryCode.isNotEmpty() -> "WireGuard over Direct · verified exit $exitCountryCode"
                exitSocksPort != null -> "WireGuard over Direct · data verified"
                else -> "Direct · HTTPS reachability verified"
            },
            openRung = usingOpenRung,
            usingWireGuard = exitSocksPort != null,
            exitCountryCode = if (usingOpenRung) relay?.country.orEmpty() else exitCountryCode,
        )
    }

    suspend fun stop() = stopConnection(keepTun = false)

    private suspend fun stopConnection(keepTun: Boolean) {
        synchronized(this) {
            stopLocked(keepTun)
            relay = null
            leasedRelay = null
            relayLink = null
            broker = null
            lease = null
            nativePort = null
            exitSocksPort = null
            exitCountryCode = ""
            selectedDns = null
        }
        try {
            stopExit()
        } finally {
            wireGuard.stop()
        }
    }

    private fun stopLocked(keepTun: Boolean) {
        runCatching { controller?.stopLoop() }
        controller = null
        if (!keepTun) {
            runCatching { descriptor?.close() }
            descriptor = null
        }
        stopProcess()
        stopMasks()
        statsReadAt = -1_000L
        foreignTx = 0L
        foreignRx = 0L
        savedTag = null
        routeBytes.clear()
        rememberTraffic = false
        up = 0L
        down = 0L
    }

    private fun stopProcess() {
        val proc = process ?: return
        process = null
        stopProcess(proc)
    }

    private fun stopProcess(proc: Process) {
        runCatching { proc.destroy() }
        runCatching { waitForProcess(proc, 1_500L) }
        if (isAliveCompat(proc)) {
            if (android.os.Build.VERSION.SDK_INT >= 26) runCatching { proc.destroyForcibly() }
            else runCatching { proc.destroy() }
            runCatching { waitForProcess(proc, 1_000L) }
        }
    }

    @Synchronized
    fun isRunning(): Boolean = (exitSocksPort == null || wireGuard.isRunning()) &&
        (exitCountryCode.isEmpty() || exitRunning()) &&
        (controller?.isRunning == true || process?.let { isAliveCompat(it) } == true)

    fun socksPort(): Int = port

    @Synchronized
    fun tunStats(): TunStats {
        val core = controller ?: return TunStats.ZERO
        for (tag in if (usingOpenRung) listOf(DirectXrayConfig.TAG_OPENRUNG) else DirectXrayConfig.trafficTags) {
            val tx = runCatching { core.queryStats(tag, "uplink") }.getOrDefault(0L).coerceAtLeast(0L)
            val rx = runCatching { core.queryStats(tag, "downlink") }.getOrDefault(0L).coerceAtLeast(0L)
            up += tx
            down += rx
            val adaptive = tag == DirectXrayConfig.TAG_WEB_PLAIN || tag.startsWith(DirectXrayConfig.ADAPTIVE_PREFIX)
            if (usingOpenRung || tag == DirectXrayConfig.TAG_WIREGUARD || adaptive || tag == DirectXrayConfig.TAG_TLS) {
                foreignTx += tx
                foreignRx += rx
            }
            if (rememberTraffic && sessionSettings.learnRoutes && nativePort == null && adaptive && rx > 0 &&
                !VpnPauseStore.isPaused() && savedTag == null) {
                val total = (routeBytes[tag] ?: 0L) + rx
                routeBytes[tag] = total
                if (total >= 256 * 1024 && sessionNetwork != null && sessionNetwork == memory.network()) {
                    memory.remember(sessionNetwork, "route", tag)
                    savedTag = tag
                }
            }
        }
        statsReadAt = SystemClock.elapsedRealtime()
        return TunStats(0L, up, 0L, down)
    }


    @Synchronized
    fun foreignTraffic(afterProbe: Boolean = false): Pair<Long, Long>? {
        if (controller == null) return null
        if (afterProbe || SystemClock.elapsedRealtime() - statsReadAt >= 1_000L) tunStats()
        return foreignTx to foreignRx
    }

    fun setBackgroundIdle(idle: Boolean) {
        if (nativePort != null) DirectNative.setIdle(idle)
    }

    private fun waitForProcess(proc: Process, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (isAliveCompat(proc) && System.currentTimeMillis() < deadline) {
            Thread.sleep(40)
        }
    }

    private fun isAliveCompat(proc: Process): Boolean = try {
        proc.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    companion object {
        private const val PROBE_TIMEOUT_MS = 4_000
        private const val OPENRUNG_COLD_TIMEOUT_MS = 9_000
        // IP literals avoid a system DNS lookup during startup. The second origin is only
        // contacted when the first has not yet supplied a verified HTTPS payload.
        private val OPENRUNG_PROBE_URLS = listOf(
            "https://8.8.8.8/resolve?name=example.org&type=A",
            "https://208.67.222.222/dns-query?dns=AAABAAABAAAAAAAAB2V4YW1wbGUDb3JnAAABAAE",
        )
        private const val DIAGNOSTIC_TIMEOUT_MS = 1_500
        private const val PAYLOAD_DIAGNOSTIC_URL = "https://1.1.1.1/cdn-cgi/trace"
        private val PROBE_URLS = listOf(
            "https://m.youtube.com/robots.txt",
            "https://x.com/robots.txt",
            "https://www.google.com/robots.txt",
            "https://www.cloudflare.com/cdn-cgi/trace",
        )
        @Volatile private var runtimeReady = false
        private fun initRuntime(context: Context) {
            if (runtimeReady) return
            synchronized(this) {
                if (runtimeReady) return
                Seq.setContext(context.applicationContext)
                Libv2ray.initCoreEnv(context.filesDir.absolutePath, "dWFjLXNuaS1zcG9vZmVyLW5hdGl2ZS10dW4ta2V5ISE")
                runtimeReady = true
            }
        }
    }
}

internal enum class FailedLayer { CARRIER, EXIT, DNS, XRAY, HEALTHY }

internal fun failedDirectLayer(nativeOk: Boolean, exitOk: Boolean?, xrayOk: Boolean, dnsOk: Boolean?): FailedLayer =
    when {
        xrayOk && dnsOk == true -> FailedLayer.HEALTHY
        xrayOk && dnsOk == false -> FailedLayer.DNS
        !nativeOk && exitOk != true -> FailedLayer.CARRIER
        exitOk == false -> FailedLayer.EXIT
        else -> FailedLayer.XRAY
    }

internal suspend fun verifyDirectStartup(
    start: suspend (excludedCarrierIp: String?) -> DirectConnectionCoordinator.ProbeResult,
    selectedCarrier: () -> String?,
    prepareRetry: suspend (failedCarrierIp: String, failureDetail: String) -> Unit,
) {
    val first = start(null)
    if (first.ok) return

    val failedCarrier = selectedCarrier()
        ?: error("UAC Direct DNS or HTTPS check failed (${first.detail})")
    prepareRetry(failedCarrier, first.detail)
    currentCoroutineContext().ensureActive()
    val alternate = start(failedCarrier)
    check(alternate.ok) { "UAC Direct DNS or HTTPS check failed on the alternate route (${alternate.detail})" }
}
