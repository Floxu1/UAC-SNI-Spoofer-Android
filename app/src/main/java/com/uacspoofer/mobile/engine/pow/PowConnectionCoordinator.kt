// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

package com.uacspoofer.mobile.engine.pow

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.telephony.SubscriptionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import com.uacspoofer.mobile.mci.DomesticDirect
import com.uacspoofer.mobile.settings.NetworkGuardStore
import com.uacspoofer.mobile.settings.AdvancedSettingsData
import com.uacspoofer.mobile.settings.CONNECTION_MODE_PROXY
import com.uacspoofer.mobile.settings.TunBackend
import com.uacspoofer.mobile.vpn.TunStats
import com.uacspoofer.mobile.vpn.VpnPauseStore
import com.uacspoofer.mobile.vpn.NetworkFingerprintResolver
import com.uacspoofer.mobile.engine.direct.DirectH2Profiles
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class PowConnectionCoordinator(
    private val service: VpnService,
) {
    private val appContext = service.applicationContext
    private val h2NetworkResolver by lazy { NetworkFingerprintResolver(appContext) }
    private var tunBackend = TunBackend.HEV
    private val store = PowEngineStore.get(appContext)
    private val lifecycle = Mutex()
    private val retuneMutex = Mutex()
    private val probeMutex = Mutex()
    private val networkVerificationMutex = Mutex()
    @Volatile private var qualityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopRequested = AtomicBoolean(false)
    private val retuning = AtomicBoolean(false)
    private val innerCallbacksArmed = AtomicBoolean(true)
    private val qualityRetunes = AtomicInteger(0)
    private val crashRecovers = AtomicInteger(0)
    private val sessionGeneration = AtomicInteger(0)
    private val psiphonGeneration = AtomicInteger(0)
    private val psiphonClientGeneration = AtomicInteger(0)
    private val masquePath = PowMasquePath()
    private val txBytes = AtomicLong(0L)
    private val rxBytes = AtomicLong(0L)
    private val txPackets = AtomicLong(0L)
    private val rxPackets = AtomicLong(0L)
    @Volatile private var psiphon: PowPsiphonClient? = null
    @Volatile private var lastPsiphonConfig = ""
    private val sidecar by lazy {
        PowPsiphonSidecar(service) { sent, received ->
            if (sent > 0) {
                txBytes.addAndGet(sent)
                txPackets.incrementAndGet()
            }
            if (received > 0) {
                rxBytes.addAndGet(received)
                rxPackets.incrementAndGet()
            }
        }
    }

    private val ghostInner by lazy {
        PowGhostInner(service) { sent, received ->
            if (sent > 0) {
                txBytes.addAndGet(sent)
                txPackets.incrementAndGet()
            }
            if (received > 0) {
                rxBytes.addAndGet(received)
                rxPackets.incrementAndGet()
            }
        }
    }
    /** True while the relay points at the ghost Psiphon instead of tunnel 1. */
    @Volatile private var ghostServing = false
    private val ghostFinishing = AtomicBoolean(false)

    @Volatile private var tunFd: ParcelFileDescriptor? = null
    @Volatile private var ownsTun = false
    @Volatile private var proxyMode = false
    @Volatile private var socksPort = PowCoreConfig.SOCKS_PORT
    @Volatile private var outerThread: Thread? = null
    @Volatile private var masquePeerSelectedAtMs: Long? = null
    @Volatile private var outerCommitted = false
    @Volatile private var directPsiphon = false
    @Volatile private var warpOnly = false
    /** User picked 'Psiphon only': no Aether/WARP leg at all, for connect and every retune. */
    @Volatile private var psiphonOnly = false
    @Volatile private var innerReady = false
    @Volatile private var routing = false
    @Volatile private var activeTunnelProtocol = ""
    @Volatile private var regionPhase = false
    @Volatile private var regionPhaseTried = ""
    @Volatile private var regionPhaseBias = false
    @Volatile private var ladderIndex = 0
    @Volatile private var ladderAttempts = 0
    @Volatile private var connectedSignal: CompletableDeferred<Unit>? = null
    @Volatile private var innerAttempt: InnerAttempt? = null
    @Volatile private var currentSettings = PowEngineSettings.DEFAULT
    @Volatile private var startupSelecting = false
    @Volatile private var sessionMtu = PowTunRelayConfig.DEFAULT_MTU
    @Volatile private var qualityJob: Job? = null
    @Volatile private var watchdogJob: Job? = null
    @Volatile private var passiveJob: Job? = null
    @Volatile private var retuneSignal: CompletableDeferred<Unit>? = null
    @Volatile private var lastOuterProtocol = ""
    @Volatile private var wonTransport = ""
    @Volatile private var wonIp = ""
    @Volatile private var lastRetuneAt = 0L
    @Volatile private var baselineRttMs = 0L
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile var notificationSink: ((Boolean) -> Unit)? = null
    @Volatile private var recentSamples: MutableList<Long> = mutableListOf()
    @Volatile private var ghostInFlight = AtomicBoolean(false)
    @Volatile private var lastStableAt = SystemClock.elapsedRealtime()
    @Volatile private var restoreJob: Job? = null
    private val restoreWaiting = AtomicBoolean(false)
    private val restoreAttempts = AtomicInteger(0)
    /** Ignore VPN-up / link callbacks as path-loss until first settle after ready. */
    @Volatile private var connectGraceUntilMs = 0L
    @Volatile private var lastRadioIdentity: PowRadioIdentity? = null
    @Volatile private var simSwitchJob: Job? = null
    private val simSwitchInFlight = AtomicBoolean(false)
    private var subscriptionsCallback: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var watchdogTx = -1L
    private var watchdogRx = -1L
    private var watchdogProcessMisses = 0
    private var watchdogStallStrikes = 0
    private val psiphonTunnelCount = AtomicInteger(0)
    @Volatile private var zeroTunnelJob: Job? = null

    val tunAddress: PowTun2Socks.PrivateAddress
        get() = PowTun2Socks.privateAddress

    fun isRetuning(): Boolean = retuning.get()

    fun isAwaitingNetworkRestore(): Boolean = restoreWaiting.get()

    fun isHealthyPath(): Boolean =
        !stopRequested.get() &&
            innerReady &&
            (warpOnly || psiphonTunnelCount.get() > 0) &&
            (proxyMode || PowTun2Socks.isRunning) &&
            (directPsiphon || (AetherNative.isRunning() && AetherNative.isReady()))

    fun isRunning(): Boolean {
        if (retuning.get()) {
            return !stopRequested.get() && (proxyMode || PowTun2Socks.isRunning)
        }
        return innerReady &&
            (proxyMode || PowTun2Socks.isRunning) &&
            (directPsiphon || AetherNative.isRunning())
    }

    fun isOuterRunning(): Boolean = AetherNative.isRunning()

    fun isRelayRunning(): Boolean = proxyMode || PowTun2Socks.isRunning

    fun socksPort(): Int = socksPort

    private fun tunByteTotal(): Long = runCatching {
        val stats = tunStats()
        stats.txBytes + stats.rxBytes
    }.getOrDefault(0L)

    fun tunStats(): TunStats {
        if (!proxyMode) {
            val tun = PowTun2Socks.stats()
            if (tun != TunStats.ZERO) return tun
        }
        return TunStats(
            txPackets = txPackets.get(),
            txBytes = txBytes.get(),
            rxPackets = rxPackets.get(),
            rxBytes = rxBytes.get(),
        )
    }

    suspend fun connect(
        settings: AdvancedSettingsData,
        backend: TunBackend,
        establishTun: (PowTun2Socks.PrivateAddress, Int) -> ParcelFileDescriptor?,
    ) {
        stop()
        coroutineContext.ensureActive()
        qualityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        tunBackend = backend
        DomesticDirect.ensure(appContext)
        val iranOn = NetworkGuardStore.get(appContext).snapshot().iranDirect
        DomesticDirect.applyEnabled(iranOn)
        PowSocksConnectOnly.setDomesticDirect(iranOn)
        PowDnsWarm.resetSchedule()
        stopRequested.set(false)
        sessionGeneration.incrementAndGet()
        txBytes.set(0L)
        rxBytes.set(0L)
        txPackets.set(0L)
        rxPackets.set(0L)
        innerReady = false
        psiphonTunnelCount.set(0)
        cancelZeroTunnelTimeout()
        routing = false
        outerCommitted = false
        warpOnly = false
        directPsiphon = false
        psiphonOnly = false
        sessionMtu = PowTunRelayConfig.DEFAULT_MTU
        activeTunnelProtocol = ""
        lastOuterProtocol = ""
        wonTransport = ""
        wonIp = ""
        baselineRttMs = 0L
        recentSamples = mutableListOf()
        lastStableAt = SystemClock.elapsedRealtime()
        lastRetuneAt = 0L
        qualityRetunes.set(0)
        crashRecovers.set(0)
        currentSettings = store.snapshot()
        startupSelecting = true
        proxyMode = settings.connectionMode == CONNECTION_MODE_PROXY
        socksPort = if (proxyMode) settings.socksPort else PowCoreConfig.SOCKS_PORT
        PowLiveExit.reset()
        armRegionPhase()
        ladderIndex = rememberedLadderStart()
        ladderAttempts = 0
        if (!AetherNative.available) {
            error(AetherNative.unavailableReason)
        }
        try {
            coroutineScope {
                val expired = PowCoreConfig.expireStalePathMemory(appContext)
                if (expired > 0) {
                    AppLogRepository.info(
                        LogSource.POW,
                        "Dropped $expired stale WARP endpoint cache(s) so the next hop can be measured again",
                    )
                }
                PowStatusStore.update(PowPhase.STARTING, 5, "Starting UAC PoW")
                if (!proxyMode) {
                    PowTun2Socks.selectPrivateAddress()
                    sessionMtu = PowTunRelayConfig.mtuForChain(
                        currentSettings.tunMtu,
                        underlyingLinkMtu(),
                        PowTunRelayConfig.MAX_CUSTOM_MTU,
                    )
                }
                psiphonOnly = currentSettings.exitMode == PowEngineSettings.EXIT_PSIPHON
                val outer = if (psiphonOnly) {
                    AppLogRepository.info(LogSource.POW, "Exit: Psiphon only - WARP leg skipped")
                    null
                } else {
                    AetherNative.attach(service)
                    raiseOuterLeg(
                        scanMode = PowCoreConfig.normalizeScanMode(currentSettings.scanMode),
                    )
                }
                val chain = currentSettings.chainPsiphon
                val carriedH3 = currentSettings.linkRecipe == PowCoreConfig.RECIPE_MASQUE_H3_OVER_H2
                val experimentalH3 = carriedH3 ||
                    currentSettings.linkRecipe == PowCoreConfig.RECIPE_MASQUE_H3_EXPERIMENTAL
                val h3Path = if (carriedH3) "encapsulated H3 over H2" else "native H3"
                if (outer == null && (!chain || (experimentalH3 && !psiphonOnly))) {
                    error("WARP did not come up")
                }
                val outerName: String
                if (!chain) {
                    outerName = outer ?: "WARP"
                    if (!proxyMode) openDeviceTun(establishTun)
                    finishWithoutPsiphon()
                } else {
                directPsiphon = outer == null
                outerName = outer ?: "Psiphon"
                if (directPsiphon && !psiphonOnly) {
                    AppLogRepository.warning(
                        LogSource.POW,
                        "No WARP transport came up; Psiphon will connect on its own",
                    )
                }
                // directPsiphon is only known now: pick the ladder, start
                // strategy and region for this leg.
                armRegionPhase()
                ladderIndex = rememberedLadderStart()
                ladderAttempts = 0
                logPsiphonPlan()
                ensureActive()
                PowStatusStore.update(
                    PowPhase.INNER,
                    55,
                    if (directPsiphon) "Starting Psiphon directly" else "Starting Psiphon through $outerName",
                    outerLabel = outerName,
                )
                if (!connectPsiphonThroughLadder()) {
                    if (experimentalH3 && !directPsiphon) {
                        AppLogRepository.warning(LogSource.POW, "H3 diagnostic: D Psiphon timed out after H3 payload validation")
                    }
                    error("Psiphon did not connect in time")
                }
                if (experimentalH3 && !directPsiphon) {
                    AppLogRepository.info(LogSource.POW, "H3 diagnostic: D Psiphon connected through $h3Path")
                }
                ensureActive()
                selectStartupDownloadPath()
                ensureActive()
                if (!proxyMode) {
                    openDeviceTun(establishTun)
                    val fd = tunFd ?: error("VPN interface missing")
                    PowStatusStore.update(PowPhase.BRIDGING, 90, "Routing device traffic through UAC PoW")
                    if (!PowSocksConnectOnly.start(PowCoreConfig.TUN_SOCKS_PORT, socksPort)) {
                        error("Could not start whole-device routing")
                    }
                    if (!PowTun2Socks.start(
                            service,
                            fd,
                            PowCoreConfig.TUN_SOCKS_PORT,
                            sessionMtu,
                            tunAddress,
                            tunBackend,
                            udp = false,
                        )
                    ) {
                        PowSocksConnectOnly.stop()
                        error("Could not start whole-device routing")
                    }
                    routing = true
                }
                }
                innerReady = true
                startupSelecting = false
                recordLadderWinner()
                maybeStartSidecar()
                rememberConnectedMode()
                val ready = when {
                    proxyMode -> "UAC PoW ready · Proxy SOCKS 127.0.0.1:$socksPort"
                    warpOnly -> "UAC PoW ready · Tunnel VPN through WARP"
                    directPsiphon -> "UAC PoW ready · Tunnel VPN through Psiphon"
                    else -> "UAC PoW ready · Tunnel VPN through Psiphon over WARP"
                }
                PowStatusStore.update(PowPhase.CONNECTED, 100, ready, outerLabel = outerName)
                AppLogRepository.success(LogSource.POW, ready)
                if (!warpOnly && currentSettings.psiphonStrategy != "auto") {
                    val port = socksPort
                    val client = psiphonClientGeneration.get()
                    qualityScope.launch {
                        val result = PowPathProbe.verifyManualHttps(port)
                        if (client == psiphonClientGeneration.get() && !stopRequested.get()) {
                            AppLogRepository.info(LogSource.POW, "Psiphon HTTPS test: $result")
                        }
                    }
                }
                // Arm before markConnected: VPN-up callbacks race the service's second
                // markConnected and must not treat TUN bring-up as path loss.
                connectGraceUntilMs = SystemClock.elapsedRealtime() + CONNECT_GRACE_MS
                ConnectionStateStore.markConnected()
            }
            startSessionWatch()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { stop() }
            throw cancelled
        } catch (error: Throwable) {
            PowStatusStore.update(
                PowPhase.FAILED,
                0,
                error.message.orEmpty().ifBlank { "UAC PoW connect failed" },
            )
            withContext(NonCancellable) { stop() }
            throw error
        }
    }

    suspend fun stop() {
        signalStop()
        sessionGeneration.incrementAndGet()
        cancelNetworkRestore()
        cancelQualityWork()
        connectedSignal?.cancel()
        unregisterNetworkCallback()
        qualityScope.coroutineContext[Job]?.cancelAndJoin()
        lifecycle.withLock { stopLocked() }
    }

    /**
     * Non-blocking stop signal. Safe from any thread and idempotent: marks the session as
     * stopping and asks the native core to abort an in-flight prepare (key race / cert
     * renewal) or outer tunnel right away, so loops and joins unwind instead of finishing
     * their current step first.
     */
    fun signalStop() {
        stopRequested.set(true)
        cancelZeroTunnelTimeout()
        psiphonTunnelCount.set(0)
        masquePath.reportUnavailable()
        innerAttempt?.connected?.cancel()
        connectedSignal?.cancel()
        retuneSignal?.cancel()
        runCatching { AetherNative.abortPrepare() }
        runCatching { AetherNative.stop() }
    }

    fun notifyPathLost(reason: String) {
        beginNetworkRestore(reason)
    }

    suspend fun recoverBehindTun(reason: String, force: Boolean = false): Boolean {
        if (stopRequested.get()) return false
        if (!proxyMode && !PowTun2Socks.isRunning) return false
        return retuneMutex.withLock {
            if (stopRequested.get()) return@withLock false
            if (!force && isHealthyPath()) return@withLock true
            if (
                !restoreWaiting.get() &&
                crashRecovers.incrementAndGet() > PowQualityPolicy.MAX_CRASH_RECOVERS
            ) {
                AppLogRepository.warning(LogSource.POW, "UAC PoW path refresh limit reached")
                return@withLock false
            }
            // Outer must accept SOCKS and actually forward traffic — isRunning alone can be a zombie.
            val outerAlive = !psiphonOnly &&
                AetherNative.isRunning() &&
                AetherNative.isReady() &&
                outerProxyResponsive()
            val recovered = if (outerAlive) {
                AppLogRepository.info(LogSource.POW, "Outer still healthy — inner-only rebuild")
                retuneInnerOnly(reason)
            } else {
                AppLogRepository.info(LogSource.POW, "Outer down or SOCKS dead — full outer then Psiphon rebuild")
                retuneLocked(reason, quality = false)
            }
            if (recovered && currentSettings.optimizedMode) resetWatchdogBaseline()
            recovered
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (
                    !PowNetworkRestore.shouldRetryOnAvailable(
                        waiting = restoreWaiting.get(),
                        stopRequested = stopRequested.get(),
                        pathReady = innerReady,
                    )
                ) {
                    return
                }
                AppLogRepository.info(LogSource.POW, "Network restored — retrying UAC PoW now")
                restoreAttempts.set(0)
                scheduleRestoreAttempt("network restored", immediate = true)
            }

            override fun onLost(network: Network) {
                if (PowNetworkRestore.shouldVerifyOnLost(
                        sessionLive = sessionSupposedUp(),
                        retuning = retuning.get(),
                        stopRequested = stopRequested.get(),
                        paused = VpnPauseStore.isPaused(),
                    )) {
                    qualityScope.launch { verifyPathAfterNetworkChange() }
                }
            }
        }
        runCatching { cm.registerNetworkCallback(req, cb) }
        networkCallback = cb
        registerSubscriptionListener()
    }

    private fun registerSubscriptionListener() {
        if (subscriptionsCallback != null) return
        // OnSubscriptionsChangedListener() constructs Handler(Looper.myLooper()).
        // connect()/startSessionWatch run on DefaultDispatcher — must build on main.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            registerSubscriptionListenerOnMain()
            return
        }
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        Handler(Looper.getMainLooper()).post {
            try {
                registerSubscriptionListenerOnMain()
            } catch (error: Throwable) {
                failure = error
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(5, TimeUnit.SECONDS)) {
            AppLogRepository.debug(LogSource.POW, "Subscription listener register timed out on main")
            return
        }
        failure?.let { throw it }
    }

    private fun registerSubscriptionListenerOnMain() {
        if (subscriptionsCallback != null) return
        val sm = appContext.getSystemService(SubscriptionManager::class.java) ?: return
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                if (stopRequested.get() || VpnPauseStore.isPaused() || retuning.get()) return
                val previous = lastRadioIdentity
                val current = PowCarrier.radioIdentity(appContext)
                // VPN bring-up fires this with no baseline — only learn identity, never wipe.
                if (previous == null) {
                    if (sessionSupposedUp()) {
                        lastRadioIdentity = current
                        AppLogRepository.debug(
                            LogSource.POW,
                            "Subscription event — baseline radio ${current.summary()}",
                        )
                    }
                    return
                }
                if (!current.isSimOrOperatorChange(previous)) return
                if (sessionSupposedUp() && !retuning.get() && !stopRequested.get()
                    && !VpnPauseStore.isPaused() && !restoreWaiting.get()
                ) {
                    scheduleSimSwitchReset("subscriptions changed")
                }
            }
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                sm.addOnSubscriptionsChangedListener(appContext.mainExecutor, listener)
            } else {
                @Suppress("DEPRECATION")
                sm.addOnSubscriptionsChangedListener(listener)
            }
        }
        if (registered.isFailure) {
            AppLogRepository.debug(
                LogSource.POW,
                "Subscription listener unavailable: ${registered.exceptionOrNull()?.message}",
            )
            return
        }
        subscriptionsCallback = listener
    }

    private fun unregisterSubscriptionListener() {
        val listener = subscriptionsCallback ?: return
        subscriptionsCallback = null
        val sm = appContext.getSystemService(SubscriptionManager::class.java) ?: return
        runCatching { sm.removeOnSubscriptionsChangedListener(listener) }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        cancelSimSwitchWork()
        unregisterSubscriptionListener()
        runCatching { appContext.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    private fun beginNetworkRestore(reason: String) {
        if (stopRequested.get()) return
        if (!restoreWaiting.compareAndSet(false, true)) return
        innerReady = false
        restoreAttempts.set(0)
        cancelQualityWork()
        publishReconnecting(reason)
        registerNetworkCallback()
        AppLogRepository.warning(LogSource.POW, "UAC PoW waiting to reconnect: $reason")
        scheduleRestoreAttempt(reason, immediate = false)
    }

    private fun scheduleRestoreAttempt(reason: String, immediate: Boolean) {
        restoreJob?.cancel()
        val delayMs = if (immediate) 0L else PowNetworkRestore.delayMs(restoreAttempts.getAndIncrement())
        val session = sessionGeneration.get()
        restoreJob = qualityScope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (stopRequested.get() || !restoreWaiting.get() || session != sessionGeneration.get()) return@launch
            val recovered = try {
                recoverBehindTun(reason, force = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            if (stopRequested.get() || session != sessionGeneration.get()) return@launch
            if (recovered) {
                finishNetworkRestore()
            } else {
                AppLogRepository.warning(
                    LogSource.POW,
                    "UAC PoW reconnect missed ($reason); waiting for the next attempt",
                )
                if (!stopRequested.get() && restoreWaiting.get()) {
                    scheduleRestoreAttempt(reason, immediate = false)
                }
            }
        }
    }

    private fun finishNetworkRestore() {
        restoreWaiting.set(false)
        restoreAttempts.set(0)
        crashRecovers.set(0)
        restoreJob = null
        publishConnected()
    }

    private fun cancelNetworkRestore() {
        restoreWaiting.set(false)
        restoreAttempts.set(0)
        restoreJob?.cancel()
        restoreJob = null
        cancelSimSwitchWork()
        // The network callback stays registered for the session — push-based, costs nothing.
    }

    private fun publishReconnecting(reason: String) {
        if (stopRequested.get()) return
        ConnectionStateStore.markConnecting()
        PowStatusStore.update(
            PowPhase.STARTING,
            8,
            PowNetworkRestore.statusDetail(reason),
        )
        notificationSink?.invoke(false)
    }

    private fun publishConnected() {
        if (stopRequested.get()) return
        lastRadioIdentity = PowCarrier.radioIdentity(appContext)
        ConnectionStateStore.markConnecting()
        ConnectionStateStore.markConnected()
        val outer = PowStatusStore.status.value.outerLabel.ifBlank {
            PowCoreConfig.outerLabel(lastOuterProtocol.ifBlank { store.rememberedOuterProtocol().orEmpty() })
        }
        val ready = when {
            proxyMode -> "UAC PoW ready · Proxy SOCKS 127.0.0.1:$socksPort"
            warpOnly -> "UAC PoW ready · Tunnel VPN through WARP"
            directPsiphon -> "UAC PoW ready · Tunnel VPN through Psiphon"
            else -> "UAC PoW ready · Tunnel VPN through Psiphon over WARP"
        }
        PowStatusStore.update(PowPhase.CONNECTED, 100, ready, outerLabel = outer)
        notificationSink?.invoke(true)
        startSessionWatch()
    }

    private suspend fun retuneInnerOnly(reason: String): Boolean {
        if (stopRequested.get() || warpOnly) return !stopRequested.get() && warpOnly
        setRetuning(true)
        PowSocksConnectOnly.setFailFast(true)
        AppLogRepository.info(LogSource.POW, "Inner-only rebuild ($reason)")
        dropGhost("inner rebuild")
        innerReady = false
        return try {
            discardPsiphonClient()
            if (stopRequested.get()) return false
            delay(400)
            armRegionPhase(retune = true); ladderIndex = rememberedLadderStart(); ladderAttempts = 0
            val keepExit = PowRegions.egressRegion(currentSettings.exitCountryCode) != null
            if (!connectPsiphonThroughLadder(keepExit, retune = true)) {
                if (psiphonOnly) {
                    AppLogRepository.warning(LogSource.POW, "Psiphon-only rebuild timed out")
                    return false
                }
                AppLogRepository.warning(LogSource.POW, "Inner-only rebuild timeout — escalating to full handover")
                return retuneLocked(reason, quality = false)
            }
            if (stopRequested.get()) return false
            lastRetuneAt = SystemClock.elapsedRealtime()
            val sample = PowPathProbe.measureMsLite(socksPort)
            if (sample > 0L) {
                baselineRttMs = sample
                recordStrategyRtt(sample)
            }
            AppLogRepository.success(
                LogSource.POW,
                "Inner-only path rebuilt" + if (sample > 0L) " ${sample}ms" else "",
            )
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            AppLogRepository.warning(LogSource.POW, "Inner-only failed: ${e.message}")
            false
        } finally {
            innerCallbacksArmed.set(true)
            PowSocksConnectOnly.setFailFast(false)
            setRetuning(false)
        }
    }

    private fun scanPulse(message: String): String {
        val scanning = message.startsWith("Scanning ")
        val body = if (scanning) {
            message.removePrefix("Scanning ").substringBefore(" via")
        } else {
            message.removePrefix("Rejected ").substringBefore(":")
        }
        val why = when {
            scanning -> "trying"
            message.contains("status 400") -> "400"
            message.contains("ACCESS_DENIED") -> "access-denied"
            message.contains("CERTIFICATE") -> "certificate"
            message.contains("timeout") -> "timeout"
            message.contains("reset") -> "reset"
            message.contains("unexpected EOF") -> "eof"
            else -> "other"
        }
        return "Scan $body $why"
    }

    private fun stageLine(message: String): String? = when {
        message.startsWith("Key:") -> message.removePrefix("Key:").trim().let { "Key $it" }
        message.startsWith("${PowCoreConfig.H3_NEW_METHOD_LABEL}: ") -> message
        message.startsWith("Clean HTTP/2 list:") -> message
        message.startsWith("Clean HTTP/2 list is empty. Starting") -> "Clean list empty. HTTP/2 scan is starting."
        message.startsWith("Trying saved clean address") -> message
        message.startsWith("Saved clean address accepted") -> message
        message.startsWith("Saved clean address rejected") -> message
        message.startsWith("Every saved address failed. Scan was not started") -> message
        message.startsWith("Every saved address failed. Starting") -> "Saved addresses failed. HTTP/2 scan is starting."
        message.startsWith("Scanning HTTP/2") -> message
        message.startsWith("Saved clean HTTP/2 address") -> message
        message.startsWith("Scanning ") -> scanPulse(message)
        message.startsWith("Rejected ") -> scanPulse(message)
        message.startsWith("HTTP/2 selected") -> "HTTP/2 started"
        message.startsWith("MASQUE accepted") -> message
        message.startsWith("MASQUE start") -> message
        message.startsWith("Tunnel did not stay up") -> message
        message.startsWith("MASQUE: dialing known gateways on UDP/1701") -> "Trying UDP/1701"
        message.startsWith("MASQUE: no known gateway accepted UDP/1701") -> "UDP/1701 did not answer"
        message.startsWith("MASQUE: UDP/1701 did not answer") -> "UDP/1701 did not answer, trying TCP"
        message.startsWith("No usable MASQUE") -> message
        message.startsWith("MASQUE identity refused") -> "Certificate refused. Requesting a new one."
        message.startsWith("Certificate ") -> message
        message.startsWith("Certificate refused during") -> message
        message.startsWith("This certificate was refused") -> message
        message.startsWith("New certificate saved") -> message
        message.startsWith("New MASQUE certificate issued") -> "New certificate issued. Retrying the gateways."
        message.startsWith("Could not refresh the MASQUE certificate") -> message
        else -> null
    }

    fun onNativeEvent(json: String) {
        val event = runCatching { JSONObject(json) }.getOrNull() ?: return
        when (event.optString("type")) {
            "status" -> when (event.optString("status")) {
                "sni_check", "sni_ready", "sni_retry", "sni_failed", "sni_manual" -> if (!stopRequested.get()) {
                    PowStatusStore.sni(event.optString("status"), event.optString("detail", ""))
                }
                "connected" -> if (!stopRequested.get()) masquePath.reportReady()
                "starting", "connecting" -> masquePath.reportUnavailable()
                "masque_peer_selected" -> masquePeerSelectedAtMs = SystemClock.elapsedRealtime()
                "masque_peer_released" -> {
                    masquePeerSelectedAtMs = null
                    masquePath.reportUnavailable()
                }
            }
            "log" -> {
                val message = event.optString("message")
                if (message.isNotBlank()) {
                    if (message.startsWith("Key:") ||
                        message.startsWith("MASQUE H2: TLS fingerprint") || message.startsWith("MASQUE: IP")
                    ) {
                        AppLogRepository.info(LogSource.POW, message.take(500))
                    } else {
                        AppLogRepository.debug(LogSource.POW, message.take(240))
                    }
                    stageLine(message)?.let { line ->
                        if (line.startsWith("Scan ")) {
                            PowStatusStore.scan(line, line.substringAfterLast(' '))
                        } else {
                            val h3Stage = line.startsWith("${PowCoreConfig.H3_NEW_METHOD_LABEL}: ")
                            val failed = line.startsWith("Every saved") ||
                                line.startsWith("Tunnel did not") ||
                                line.startsWith("UDP/1701 did not") ||
                                line.startsWith("No usable MASQUE") ||
                                (h3Stage && line.endsWith("No usable IP found"))
                            PowStatusStore.note(line, failed, outerStage = h3Stage)
                        }
                    }
                }
            }
        }
    }

    private suspend fun raiseOuterLeg(
        discovery: String = PowCoreConfig.DISCOVERY_CACHE,
        scanMode: String = PowCoreConfig.SCAN_BALANCED,
        silent: Boolean = false,
        retune: Boolean = false,
        chainPort: Int = PowCoreConfig.CHAIN_SOCKS_PORT,
        forcedPeer: String? = null,
        expectedNetwork: String? = null,
    ): String? {
        val mci = PowCoreConfig.usesMciFirewall(appContext, currentSettings)
        val plan = PowCoreConfig.outerPlan(currentSettings, mci)
        val ladder = plan.protocols
        val auto = ladder.size > 1 && !plan.fixedOrder
        val remembered = store.rememberedOuterProtocol()
        val ordered = when {
            retune -> PowQualityPolicy.outerOrder(ladder, lastOuterProtocol.ifBlank { remembered.orEmpty() })
            plan.fixedOrder -> ladder
            auto -> {
                val first = ladder.firstOrNull()
                buildList {
                    if (first != null) add(first)
                    if (remembered != null && remembered in ladder && remembered != first) add(remembered)
                    addAll(ladder.filter { it != first && it != remembered })
                }
            }
            else -> ladder
        }
        if (!silent) {
            val firewall = when (currentSettings.firewallProfile) {
                PowCoreConfig.FIREWALL_MCI -> "Hamrah Aval"
                PowCoreConfig.FIREWALL_IRANCELL -> "Irancell"
                else -> when (PowCarrier.carrierClass(appContext)) {
                    "mci" -> "Hamrah Aval from SIM"
                    "irancell" -> "Irancell from SIM"
                    else -> "unspecified network"
                }
            }
            AppLogRepository.info(
                LogSource.POW,
                "Firewall $firewall · ${plan.summary} · key ${currentSettings.keyFetch} · " +
                    when (currentSettings.exitMode) { PowEngineSettings.EXIT_WARP -> "WARP only"; PowEngineSettings.EXIT_PSIPHON -> "Psiphon only"; else -> "Psiphon chain" },
            )
        }
        for ((offset, protocol) in ordered.withIndex()) {
            coroutineContext.ensureActive()
            if (stopRequested.get()) return null
            val label = PowCoreConfig.outerLabel(protocol)
            val scansCarriedH3 = protocol == "masque" && plan.masqueTransport == PowCoreConfig.NATIVE_H3_OVER_H2
            val attemptScan = if (!scansCarriedH3 && !retune && offset == 0 && protocol == "masque") {
                PowCoreConfig.SCAN_THOROUGH
            } else {
                scanMode
            }
            val budget = if (forcedPeer != null && !scansCarriedH3) 12_000L else PowCoreConfig.outerBudgetMs(
                protocol,
                retune = retune && !scansCarriedH3,
                scanMode = attemptScan,
            )
            val peerStartupMs = if (retune && forcedPeer == null && protocol == "masque" && plan.masqueTransport == "h2") {
                MASQUE_H2_PEER_STARTUP_MS
            } else 0L
            val timeBudget = if (peerStartupMs > 0) {
                "${budget / 1000}s scan, up to ${peerStartupMs / 1000}s for selected peer"
            } else "${budget / 1000}s"
            if ((AetherNative.isRunning() || outerThread?.isAlive == true) && !stopOuterLeg()) return null
            if (!silent) {
                PowStatusStore.update(
                    PowPhase.OUTER,
                    20 + (offset * 10),
                    "Connecting $label",
                    outerLabel = label,
                )
            }
            AppLogRepository.info(
                LogSource.POW,
                "Outer attempt ${offset + 1}/${ordered.size}: $label ($timeBudget, $attemptScan)" +
                    if (retune) " fresh" else "",
            )
            val baseConfig = if (chainPort == PowCoreConfig.CHAIN_SOCKS_PORT) {
                PowCoreConfig.chainOuterJson(
                    appContext,
                    protocol,
                    currentSettings,
                    discovery = discovery,
                    scanMode = attemptScan,
                    mci = mci,
                )
            } else {
                PowGhostHandover.shadowChainJson(appContext, protocol, currentSettings, chainPort, mci)
            }
            val h2Network = if (protocol == "masque" && plan.masqueTransport == "h2") {
                runCatching { h2NetworkResolver.capture() }.getOrNull()?.takeIf { it.networkHandle >= 0 }
            } else null
            val networkKey = h2Network?.powStorageKey()
            if (expectedNetwork != null && networkKey != expectedNetwork) return null
            var config = if (forcedPeer == null && networkKey == null) baseConfig else JSONObject(baseConfig).apply {
                forcedPeer?.let { put("forced_peer", it) }
                networkKey?.let { put("pow_h2_network", it) }
            }.toString()
            val prepared = try {
                Result.success(AetherNative.prepareCancellable(config))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
            if (stopRequested.get()) return null
            if (prepared.isFailure) {
                AppLogRepository.warning(
                    LogSource.POW,
                    "$label could not be prepared: ${AetherNative.lastError()}",
                )
                if (!stopOuterLeg()) return null
                continue
            }
            if (protocol == "masque" && plan.masqueTransport == "h2") {
                val latestKey = runCatching { h2NetworkResolver.capture().powStorageKey() }.getOrNull()
                if (latestKey != networkKey) {
                    if (expectedNetwork != null) {
                        stopOuterLeg()
                        return null
                    }
                    config = JSONObject(baseConfig).apply {
                        latestKey?.let { put("pow_h2_network", it) }
                    }.toString()
                }
            }
            val generation = sessionGeneration.get()
            val thread = Thread({
                try {
                    if (stopRequested.get() || generation != sessionGeneration.get()) return@Thread
                    val result = AetherNative.startProxy(config)
                    if (result != 0 && !stopRequested.get() && generation == sessionGeneration.get()) {
                        AppLogRepository.warning(
                            LogSource.POW,
                            "$label ended: ${AetherNative.lastError().ifBlank { "exit $result" }}",
                        )
                        qualityScope.launch {
                            if (generation == sessionGeneration.get()) onOuterLegDied(label)
                        }
                    }
                } catch (error: Throwable) {
                    AppLogRepository.warning(LogSource.POW, "$label threw: ${error.message}")
                } finally {
                    if (outerThread === Thread.currentThread()) masquePath.reportUnavailable()
                }
            }, "uac-pow-outer-$protocol")
            thread.isDaemon = true
            outerThread = thread
            masquePath.reportUnavailable()
            masquePeerSelectedAtMs = null
            val scanStartedAtMs = SystemClock.elapsedRealtime()
            thread.start()
            if (awaitOuterProxy(scanStartedAtMs, budget, chainPort, peerStartupMs)) {
                if (h2Network != null) {
                    DirectH2Profiles.rememberPow(appContext, h2Network, config, AetherNative.lastLog())
                }
                store.saveOuterProtocol(protocol)
                lastOuterProtocol = protocol
                wonTransport = if (protocol == "masque") plan.masqueTransport else ""
                wonIp = PowCoreConfig.ipScanFor(currentSettings, plan, protocol)
                outerCommitted = true
                AppLogRepository.success(LogSource.POW, "$label is carrying the outer leg")
                return label
            }
            if (stopRequested.get()) return null
            val waitedMs = SystemClock.elapsedRealtime() - scanStartedAtMs
            AppLogRepository.warning(LogSource.POW, "$label did not come up after ${waitedMs}ms ($timeBudget)")
            if (!stopOuterLeg()) return null
            if (protocol == "masque") {
                AppLogRepository.warning(
                    LogSource.POW,
                    "$label address scan finished. Staying on this method.",
                )
                PowStatusStore.note("Scan finished. Staying on this method.", true)
                return null
            }
        }
        return null
    }

    private fun rememberConnectedMode() {
        val protocol = if (directPsiphon || lastOuterProtocol.isBlank()) "psiphon" else lastOuterProtocol
        PowLiveExit.updatePath {
            it.copy(
                mode = when {
                    warpOnly -> PowEngineSettings.EXIT_WARP
                    psiphonOnly -> PowEngineSettings.EXIT_PSIPHON
                    directPsiphon -> "direct"
                    else -> PowEngineSettings.EXIT_CHAIN
                },
                mtu = sessionMtu,
                outerProtocol = if (directPsiphon) "" else lastOuterProtocol,
                outerTransport = if (directPsiphon) "" else wonTransport,
            )
        }
        store.saveLastConnect(
            protocol = protocol,
            transport = if (protocol == "masque") wonTransport else "",
            ip = if (protocol == "psiphon") "" else wonIp,
            throughPsiphon = !warpOnly,
        )
    }

    private fun outerFailureMessage(): String =
        if (PowCoreConfig.candidates(currentSettings).size > 1) {
            "No WARP transport could carry Psiphon on this network"
        } else {
            "${PowCoreConfig.outerLabel(PowCoreConfig.candidates(currentSettings).first())} could not carry Psiphon"
        }

    private suspend fun awaitOuterProxy(
        startedAtMs: Long,
        budgetMs: Long,
        chainPort: Int,
        peerStartupMs: Long,
    ): Boolean {
        val scanDeadlineMs = startedAtMs + budgetMs
        while (true) {
            coroutineContext.ensureActive()
            if (stopRequested.get()) return false
            val nowMs = SystemClock.elapsedRealtime()
            val remainingMs = powOuterStartupRemainingMs(nowMs, scanDeadlineMs, masquePeerSelectedAtMs, peerStartupMs)
            if (remainingMs == 0L) return false
            if (nowMs - startedAtMs > OUTER_START_GRACE_MS && !AetherNative.isRunning()) return false
            if (AetherNative.isReady() && outerProxyAccepts(chainPort, minOf(1_000L, remainingMs).toInt())) return true
            delay(minOf(300L, remainingMs))
        }
    }

    private fun outerProxyAccepts(port: Int = PowCoreConfig.CHAIN_SOCKS_PORT, timeoutMs: Int = 1_000): Boolean = runCatching {
        Socket().use { probe ->
            probe.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
        }
    }.isSuccess

    private suspend fun outerProxyResponsive(port: Int = PowCoreConfig.CHAIN_SOCKS_PORT): Boolean {
        if (!outerProxyAccepts(port)) return false
        val sample = runCatching { PowPathProbe.measureMsLite(port, 2_000) }.getOrDefault(-1L)
        return sample > 0L
    }

    private suspend fun stopOuterLeg(waitForExit: Boolean = false): Boolean {
        outerCommitted = false
        masquePath.reportUnavailable()
        AetherNative.abortPrepare()
        AetherNative.stop()
        val thread = outerThread
        val deadline = SystemClock.elapsedRealtime() + OUTER_STOP_GRACE_MS
        var reportedBusy = false
        while (AetherNative.isRunning() || thread?.isAlive == true) {
            if (!reportedBusy && SystemClock.elapsedRealtime() >= deadline) {
                AppLogRepository.warning(LogSource.POW, "PoW native worker still stopping; keeping the route paused")
                if (!waitForExit) return false
                reportedBusy = true
            }
            // The outer thread may not have entered the native core yet when the first
            // stop was sent (aether_stop ignores a core that is not RUNNING), so repeat it.
            AetherNative.stop()
            delay(if (reportedBusy) 1_000L else 200L)
        }
        if (outerThread === thread) outerThread = null
        return true
    }

    private fun openDeviceTun(
        establishTun: (PowTun2Socks.PrivateAddress, Int) -> ParcelFileDescriptor?,
    ) {
        if (tunFd != null) return
        PowStatusStore.update(PowPhase.BRIDGING, 88, "Creating device VPN interface")
        tunFd = establishTun(tunAddress, sessionMtu) ?: error("Android could not establish the VPN interface")
        ownsTun = true
    }

    private suspend fun finishWithoutPsiphon() {
        warpOnly = true
        directPsiphon = false
        val warpSocks = PowCoreConfig.CHAIN_SOCKS_PORT
        if (proxyMode) {
            if (socksPort != warpSocks && !PowSocksConnectOnly.start(socksPort, warpSocks)) {
                error("Could not expose the WARP proxy")
            }
        } else {
            val fd = tunFd ?: error("VPN interface missing")
            PowStatusStore.update(PowPhase.BRIDGING, 90, "Routing device traffic through WARP")
            if (!PowTun2Socks.start(service, fd, warpSocks, sessionMtu, tunAddress, tunBackend, udp = true)) {
                error("Could not start whole-device routing")
            }
            routing = true
            socksPort = warpSocks
        }
        PowLiveExit.publish(socksPort, warp = true)
    }

    /** Bounded startup-only comparison of existing H2 peers and Psiphon strategies. */
    private suspend fun selectStartupDownloadPath() {
        if (!currentSettings.startupSpeedTest || currentSettings.psiphonStrategy != "auto") return
        if (directPsiphon || lastOuterProtocol != "masque" || wonTransport != "h2") return
        val peer = runCatching {
            PowPathMemory.parseTomlPeer(PowCoreConfig.lastconnPath(appContext).readText())
        }.getOrNull()?.takeIf(PowStartupSpeedPicker::validPeer) ?: return
        val initial = PowStartupSpeedPicker.Route(peer, activeLadder()[winnerIndex()].name)
        // Keep the actual connected country's scope identical for every trial.
        val country = JSONObject(lastPsiphonConfig).optString("EgressRegion").ifBlank { null }
        val memory = appContext.getSharedPreferences("pow_startup_download_v1", Context.MODE_PRIVATE)
        val network = runCatching { h2NetworkResolver.capture().powStorageKey() }.getOrNull() ?: return
        val key = "$network|${currentSettings.exitCountryCode}|${currentSettings.masqueIpVersion}|${currentSettings.h2Fingerprint}|${currentSettings.masqueH2Sni}"
        val remembered = runCatching {
            val entry = JSONObject(memory.getString(key, "")!!)
            if (System.currentTimeMillis() - entry.getLong("at") !in 0..PowStartupSpeedPicker.MEMORY_TTL_MS) null
            else PowStartupSpeedPicker.Route(entry.getString("peer"), entry.getString("strategy"))
        }.getOrNull()
        val candidates = PowStartupSpeedPicker.candidates(
            initial, PowCoreConfig.networkPeers(PowCoreConfig.historyFile(appContext.filesDir, network)),
            activeLadder().map { it.name }, remembered,
        )
        if (candidates.isEmpty()) return
        // Separate datastores retain each candidate's Psiphon server affinity.
        // In particular, testing an alternative must not overwrite the baseline's server cache.
        val configs = mutableMapOf(initial to lastPsiphonConfig)
        candidates.forEachIndexed { slot, route ->
            val strategy = activeLadder().first { it.name == route.strategy }
            configs[route] = PowPsiphonProtocols.buildConfig(
                socksPort = socksPort,
                dataDirectory = appContext.getDir("uac-pow-startup-$slot", 0).absolutePath,
                preferredRegion = country,
                strategy = strategy,
                optimizedMode = currentSettings.optimizedMode,
                direct = false,
                warpChain = true,
            )
        }
        AppLogRepository.info(LogSource.POW, "Startup download pick: ${candidates.size + 1} existing path recipes; no new scan")
        val choice = PowStartupSpeedPicker.select(
            initial = initial,
            candidates = candidates,
            now = SystemClock::elapsedRealtime,
            activate = { route, budget -> activateStartupRoute(route, configs.getValue(route), budget, network) },
            measure = {
                coroutineContext.ensureActive()
                if (stopRequested.get()) throw CancellationException("Session stopped")
                PowStatusStore.update(PowPhase.INNER, 75, "سنجش سرعت دانلود پیش از اتصال")
                PowStartupDownloadProbe.measure(socksPort, diagnostic = {
                    AppLogRepository.debug(LogSource.POW, "Startup download probe: $it")
                })
            },
            report = { AppLogRepository.info(LogSource.POW, "Startup download pick: $it") },
        )
        if (choice.sample != null && runCatching { h2NetworkResolver.capture().powStorageKey() }.getOrNull() == network) {
            memory.edit().putString(key, JSONObject().put("peer", choice.route.peer)
                .put("strategy", choice.route.strategy).put("at", System.currentTimeMillis())
                .put("bits_per_second", choice.sample.bitsPerSecond).toString()).apply()
        }
        AppLogRepository.success(LogSource.POW,
            "Startup download pick finished; ${choice.route.peer} ${choice.route.strategy}; no periodic speed tests")
    }

    private suspend fun activateStartupRoute(
        route: PowStartupSpeedPicker.Route,
        routeConfig: String,
        budgetMs: Long,
        network: String,
    ): Boolean {
        return withTimeoutOrNull(budgetMs) {
            coroutineContext.ensureActive()
            if (stopRequested.get()) throw CancellationException("Session stopped")
            val index = activeLadder().indexOfFirst { it.name == route.strategy }
            if (index < 0) return@withTimeoutOrNull false
            innerReady = false
            psiphonGeneration.set(-1)
            cancelZeroTunnelTimeout()
            discardPsiphonClient()
            // The old Android service destroys its process on unbind.
            delay(1_200)
            psiphonTunnelCount.set(0)
            val livePeer = runCatching {
                PowPathMemory.parseTomlPeer(PowCoreConfig.lastconnPath(appContext).readText())
            }.getOrNull()
            if (!AetherNative.isReady() || livePeer != route.peer) {
                if (raiseOuterLeg(silent = true, forcedPeer = route.peer, expectedNetwork = network) == null) return@withTimeoutOrNull false
                val actual = runCatching {
                    PowPathMemory.parseTomlPeer(PowCoreConfig.lastconnPath(appContext).readText())
                }.getOrNull()
                if (actual != route.peer) return@withTimeoutOrNull false
            }
            ladderIndex = index
            activeTunnelProtocol = ""
            regionPhase = false
            regionPhaseBias = false
            val config = JSONObject(routeConfig).put("LocalSocksProxyPort", socksPort).toString()
            val signal = CompletableDeferred<Unit>()
            connectedSignal = signal
            lastPsiphonConfig = config
            psiphonGeneration.set(sessionGeneration.get())
            innerCallbacksArmed.set(true)
            if (!innerClient().start(config) { !stopRequested.get() && AetherNative.isReady() }) {
                discardPsiphonClient()
                return@withTimeoutOrNull false
            }
            signal.await()
            psiphonTunnelCount.get() > 0 && AetherNative.isReady()
        } ?: false
    }

    private suspend fun startPsiphonTunnel(
        keepExit: Boolean = false,
        mayStart: () -> Boolean = { !stopRequested.get() },
    ): Boolean {
        val generation = sessionGeneration.get()
        val ladder = activeLadder()
        val strategy = ladder.getOrElse(ladderIndex) { ladder.first() }
        val bias = regionPhase && regionPhaseBias
        val preferred = when {
            bias -> PowRegions.egressRegion(regionPhaseTried)
            regionPhase || keepExit -> PowRegions.egressRegion(currentSettings.exitCountryCode)
            else -> null
        }
        val configJson = PowPsiphonProtocols.buildConfig(
            socksPort = socksPort,
            dataDirectory = innerDataDirectory(),
            preferredRegion = preferred,
            strategy = strategy,
            optimizedMode = currentSettings.optimizedMode,
            direct = directPsiphon,
            regionBias = bias,
            warpChain = !directPsiphon,
        )
        psiphonGeneration.set(generation)
        lastPsiphonConfig = configJson
        if (!innerClient().start(configJson, mayStart)) return false
        AppLogRepository.info(LogSource.POW, "Starting Psiphon inner hop in :uacpow")
        AppLogRepository.info(
            LogSource.POW,
            "Psiphon tunnels: " + if (sidecarWanted()) "2 (each service pinned to one tunnel)" else "1",
        )
        val protocolList = runCatching {
            JSONObject(configJson).optJSONArray("LimitTunnelProtocols")?.toString()
        }.getOrNull().orEmpty()
        AppLogRepository.info(
            LogSource.POW,
            "Psiphon starting strategy ${strategy.name} (${strategy.label})" +
                (
                    when {
                        preferred == null -> " region=any"
                        bias -> " region=$preferred (nearby, ${strategy.timeoutSeconds}s then any)"
                        else -> " region=$preferred"
                    }
                    ) +
                (if (protocolList.isNotBlank()) " protocols=$protocolList" else ""),
        )
        return true
    }

    private fun innerDataDirectory(): String {
        val dir = appContext.getDir("uac-pow-inner", 0)
        return dir.absolutePath
    }

    private class InnerAttempt(val path: PowMasquePath.Lease?) {
        val connected = CompletableDeferred<Boolean>()
    }

    private suspend fun connectPsiphonThroughLadder(keepExit: Boolean = false, retune: Boolean = false): Boolean {
        val usesMasque = !directPsiphon && lastOuterProtocol == "masque"
        if (retune && !usesMasque) return runPsiphonLadder(usesMasque, keepExit, retune)
        val retuneMs = PowQualityPolicy.INNER_RETUNE_TIMEOUT_MS
        val totalMs = if (retune) retuneMs * 2 + MASQUE_PATH_RECOVERY_MS else INNER_CONNECT_TIMEOUT_MS
        return withTimeoutOrNull(totalMs) { runPsiphonLadder(usesMasque, keepExit, retune) } ?: false
    }

    private suspend fun runPsiphonLadder(usesMasque: Boolean, keepExit: Boolean, retune: Boolean): Boolean {
        while (!stopRequested.get()) {
            val path = if (usesMasque) {
                masquePath.awaitRecovery(
                    scanMs = MASQUE_PATH_RECOVERY_MS,
                    peerStartupMs = if (wonTransport == "h2") MASQUE_H2_PEER_STARTUP_MS else 0L,
                    nowMs = SystemClock::elapsedRealtime,
                    peerSelectedAtMs = { masquePeerSelectedAtMs },
                    verify = { AetherNative.isReady() && outerProxyAccepts(timeoutMs = 250) },
                ) ?: run {
                    AppLogRepository.warning(LogSource.POW, "MASQUE did not validate within the recovery window; Psiphon remains stopped")
                    if (!retune) error("WARP MASQUE path did not recover in time")
                    return false
                }
            } else null
            val attemptStarted = SystemClock.elapsedRealtime()
            val attempt = InnerAttempt(path)
            val timeoutMs = if (retune) PowQualityPolicy.INNER_RETUNE_TIMEOUT_MS else psiphonStrategyTimeoutMs()
            innerAttempt = attempt
            innerCallbacksArmed.set(true)
            val connect: suspend () -> Boolean = {
                startPsiphonTunnel(keepExit) { canUseInnerPath(path) } &&
                    (withTimeoutOrNull(timeoutMs) { attempt.connected.await() } ?: false)
            }
            var accepted = false
            val result = try {
                val connected = if (path == null) connect() else masquePath.runWhileCurrent(path, connect)
                coroutineContext.ensureActive()
                if (connected == true && canUseInnerPath(path)) {
                    if (currentSettings.psiphonStrategy != "auto") {
                        AppLogRepository.info(LogSource.POW, "Manual method ${currentSettings.psiphonStrategy} established in ${SystemClock.elapsedRealtime() - attemptStarted}ms")
                    }
                    publishPsiphonConnected()
                    accepted = true
                    return true
                }
                connected
            } finally {
                if (!accepted) discardPsiphonClient()
                if (innerAttempt === attempt) innerAttempt = null
            }
            if (stopRequested.get()) return false
            if (path != null && (result == null || !canUseInnerPath(path))) {
                AppLogRepository.info(LogSource.POW, "MASQUE path interrupted; Psiphon will retry the same strategy after validation")
            } else {
                if (retune) return false
                advancePsiphonLadder()
            }
            // The previous Psiphon Android service tears down its process on unbind.
            delay(1_200)
        }
        return false
    }

    private fun canUseInnerPath(path: PowMasquePath.Lease?): Boolean =
        !stopRequested.get() && (path == null || masquePath.isCurrent(path) && AetherNative.isReady())

    private fun psiphonStrategyTimeoutMs(): Long {
        val strategy = activeLadder()[ladderIndex]
        val nearby = regionPhase && regionPhaseBias
        val seconds = when {
            nearby -> strategy.timeoutSeconds
            regionPhase && PowRegions.egressRegion(currentSettings.exitCountryCode) != null ->
                PowPsiphonProtocols.REGION_PHASE_TIMEOUT_SECONDS
            directPsiphon && strategy.preferredProtocols.all { it.startsWith("FRONTED-") } -> 90
            else -> strategy.timeoutSeconds
        }
        return (seconds.toLong() + if (nearby) 3L else 8L) * 1_000L
    }

    private fun advancePsiphonLadder() {
        val ladder = activeLadder()
        if (regionPhase) {
            regionPhase = false
            val nearby = regionPhaseBias
            regionPhaseBias = false
            AppLogRepository.info(
                LogSource.POW,
                (if (nearby) "Nearby country " else "Preferred country ") +
                    "${PowRegions.name(regionPhaseTried)} did not connect — trying all countries",
            )
            return
        }
        ladderAttempts += 1
        if (ladderAttempts >= ladder.size) {
            if (currentSettings.psiphonStrategy != "auto") {
                error("Psiphon method ${currentSettings.psiphonStrategy}: no tunnel established within its attempt budget")
            }
            error("Could not connect on this carrier. Try Wi-Fi or another SIM.")
        }
        ladderIndex = (ladderIndex + 1) % ladder.size
        val next = ladder[ladderIndex]
        AppLogRepository.info(LogSource.POW, "Trying strategy ${next.name} (${next.label})")
        if (!retuning.get()) {
            PowStatusStore.update(PowPhase.INNER, 60, "Trying ${next.label}")
        }
    }

    private suspend fun discardPsiphonClient() {
        innerCallbacksArmed.set(false)
        psiphonClientGeneration.incrementAndGet()
        val old = psiphon
        psiphon = null
        psiphonTunnelCount.set(0)
        withContext(Dispatchers.IO + NonCancellable) {
            try { runCatching { old?.stop() } } finally { old?.close() }
        }
    }

    /** Name warm-up for TUN mode only: proxy clients do their own lookups. */
    private fun kickDnsWarm(traffic: TrafficSnapshot) {
        if (proxyMode || networkVerificationMutex.isLocked) return
        val session = sessionGeneration.get()
        PowDnsWarm.kick(
            qualityScope,
            appContext,
            qualityProbePort(),
            optimized = currentSettings.optimizedMode,
            exitLabel = if (warpOnly) "WARP" else "Psiphon",
        ) {
            session == sessionGeneration.get() &&
                !networkVerificationMutex.isLocked &&
                !probeMutex.isLocked &&
                allowsOptionalQualityWork(traffic, trafficSnapshot())
        }
    }

    private fun winnerIndex(): Int {
        val protocol = activeTunnelProtocol
        val ladder = activeLadder()
        val matches = ladder.indices.filter { index ->
            ladder[index].preferredProtocols.contains(protocol)
        }
        return when {
            matches.size == 1 -> matches[0]
            matches.contains(ladderIndex) -> ladderIndex
            matches.isNotEmpty() -> matches[0]
            else -> ladderIndex
        }
    }

    private fun recordLadderWinner() {
        if (startupSelecting || warpOnly || currentSettings.psiphonStrategy != "auto") return
        if (activeLadder().size == 1) return
        val winner = winnerIndex()
        val shape = PowPsiphonProtocols.signature(directPsiphon)
        val rtt = baselineRttMs
        if (rtt > 0) store.saveStrategyWinnerWithRtt(winner, shape, rtt)
        else store.saveStrategyWinner(winner, shape)
    }

    private fun usesMasqueH2(): Boolean = !directPsiphon && lastOuterProtocol == "masque" && wonTransport == "h2"

    private fun activeLadder(): List<PowPsiphonStrategy> =
        PowPsiphonProtocols.selectedLadder(directPsiphon, currentSettings.psiphonStrategy, masqueH2 = usesMasqueH2())

    // RTTs are kept per leg: "c" behind WARP, "d" direct.
    private fun rttKey(strategy: String): String = (if (directPsiphon) "d" else "c") + strategy

    /** Remembered winner for this network, or the lower-RTT strategy when both were measured. */
    private fun rememberedLadderStart(): Int {
        if (currentSettings.psiphonStrategy != "auto") return 0
        val ladder = activeLadder()
        if (ladder.size == 1) return 0
        val remembered = store.rememberedStrategyIndex(PowPsiphonProtocols.signature(directPsiphon), ladder.size)
        val saved = store.strategyRtts(ladder.map { rttKey(it.name) })
        val rtts = ladder.mapNotNull { strategy -> saved[rttKey(strategy.name)]?.let { strategy.name to it } }.toMap()
        return PowPsiphonProtocols.startIndex(ladder, remembered, rtts)
    }

    private fun recordStrategyRtt(rttMs: Long) {
        if (currentSettings.psiphonStrategy != "auto" || rttMs <= 0L || warpOnly || !innerReady) return
        val strategy = activeLadder().getOrNull(winnerIndex()) ?: return
        store.saveStrategyRtt(rttKey(strategy.name), rttMs)
    }

    /**
     * Region for the next Psiphon start. A country the user picked keeps the
     * old strict phase (25s, then any country). Automatic behind WARP gets a
     * short head start in a nearby country: the one that worked on this
     * network, else the nearest Psiphon advertises. A retune only reuses a
     * remembered country. Direct Psiphon is left unbiased.
     */
    private fun armRegionPhase(retune: Boolean = false) {
        val explicit = PowRegions.egressRegion(currentSettings.exitCountryCode)
        if (explicit != null) {
            regionPhase = !retune
            regionPhaseBias = false
            regionPhaseTried = currentSettings.exitCountryCode
            return
        }
        val bias = if (directPsiphon || (usesMasqueH2() && currentSettings.psiphonStrategy == "auto")) {
            null
        } else {
            PowRegions.autoBiasRegion(
                store.rememberedRegion(),
                store.availableRegions(),
                rememberedOnly = retune,
            )
        }
        regionPhase = bias != null
        regionPhaseBias = bias != null
        regionPhaseTried = bias.orEmpty()
    }

    private fun logPsiphonPlan() {
        val ladder = activeLadder()
        val start = ladder.getOrNull(ladderIndex)?.name ?: "?"
        AppLogRepository.info(
            LogSource.POW,
            "Psiphon selection=${currentSettings.psiphonStrategy}; strategy order (" + (if (directPsiphon) "direct" else "behind WARP") + "): " +
                ladder.joinToString(" -> ") { "${it.name} ${it.label} ${it.timeoutSeconds}s" } +
                "; starting at $start",
        )
        AppLogRepository.info(
            LogSource.POW,
            when {
                directPsiphon && proxyMode -> "Split: Psiphon sends IR destinations direct (SplitTunnelRegions=IR)"
                directPsiphon -> "Split: Psiphon sends IR destinations direct; .ir names go direct from the TUN relay"
                proxyMode -> "Split: off in proxy mode behind WARP (Psiphon own-region split would exit via WARP)"
                else -> "Split: .ir names go direct over the phone network; Psiphon region split stays off behind WARP"
            },
        )
        AppLogRepository.info(
            LogSource.POW,
            when {
                regionPhase && regionPhaseBias -> {
                    val remembered = store.rememberedRegion()?.equals(regionPhaseTried, ignoreCase = true) == true
                    "Psiphon region: Automatic -> nearby ${PowRegions.name(regionPhaseTried)} ($regionPhaseTried" +
                        (if (remembered) ", remembered" else "") +
                        ") for ${ladder.getOrNull(ladderIndex)?.timeoutSeconds ?: PowPsiphonProtocols.CHAINED_LIGHT_TIMEOUT_SECONDS}s, then any country"
                }
                regionPhase -> "Psiphon region: user choice ${PowRegions.name(regionPhaseTried)}"
                else -> "Psiphon region: any country"
            },
        )
    }

    private suspend fun stopLocked() {
        stopRequested.set(true)
        startupSelecting = false
        cancelZeroTunnelTimeout()
        psiphonTunnelCount.set(0)
        cancelQualityWork()
        PowLiveExit.reset()
        runCatching { PowDnsWarm.persist(appContext) }
        unregisterNetworkCallback()
        ghostInFlight.set(false)
        innerAttempt?.connected?.cancel()
        innerAttempt = null
        connectedSignal?.cancel()
        connectedSignal = null
        innerReady = false
        setRetuning(false)
        innerCallbacksArmed.set(false)
        PowSocksConnectOnly.setFailFast(false)
        withContext(Dispatchers.IO + NonCancellable) {
            runCatching { sidecar.stop() }
            ghostServing = false
            runCatching { ghostInner.release("session stopped") }
            discardPsiphonClient()
            PowTun2Socks.stop()
            PowSocksConnectOnly.stop()
            stopOuterLeg(waitForExit = true)
            AetherNative.detach()
        }
        if (ownsTun) {
            runCatching { tunFd?.close() }
        }
        tunFd = null
        ownsTun = false
        routing = false
        regionPhase = PowRegions.egressRegion(store.snapshot().exitCountryCode) != null
        regionPhaseBias = false
        regionPhaseTried = currentSettings.exitCountryCode
        ladderIndex = rememberedLadderStart()
        ladderAttempts = 0
        recentSamples = mutableListOf()
        if (PowStatusStore.status.value.phase != PowPhase.FAILED) {
            PowStatusStore.reset()
        }
    }

    private fun sidecarWanted(): Boolean =
        currentSettings.psiphonTunnelPool && !proxyMode && !warpOnly && !stopRequested.get()

    /** Tunnel 2 follows tunnel 1: started (or re-routed) each time tunnel 1 connects. */
    private fun maybeStartSidecar() {
        if (startupSelecting || !sidecarWanted()) return
        val config = lastPsiphonConfig.ifBlank { return }
        sidecar.ensure(config, directPsiphon)
    }

    private fun innerClient(): PowPsiphonClient {
        return psiphon ?: PowPsiphonClient(service, PsiphonCallbacks(psiphonClientGeneration.incrementAndGet()))
            .also { psiphon = it }
    }

    private fun scheduleZeroTunnelTimeout(reason: String) {
        if (zeroTunnelJob?.isActive == true) return
        zeroTunnelJob = qualityScope.launch {
            delay(10_000L)
            if (stopRequested.get() || retuning.get() || !innerReady || restoreWaiting.get()) return@launch
            if (psiphonTunnelCount.get() <= 0) {
                AppLogRepository.warning(
                    LogSource.POW,
                    "Psiphon tunnel dropped and failed to recover in 10s ($reason); recovering path",
                )
                notifyPathLost("psiphon tunnel dropped ($reason)")
            }
        }
    }

    private fun cancelZeroTunnelTimeout() {
        zeroTunnelJob?.cancel()
        zeroTunnelJob = null
    }

    private fun publishPsiphonConnected() {
        cancelZeroTunnelTimeout()
        psiphonTunnelCount.set(1)
        if (regionPhase) {
            regionPhase = false
            AppLogRepository.info(
                LogSource.POW,
                (if (regionPhaseBias) "Connected in nearby country " else "Connected in preferred country ") +
                    PowRegions.name(regionPhaseTried),
            )
        }
        innerReady = true
        connectedSignal?.complete(Unit)
        retuneSignal?.complete(Unit)
        if (ghostServing) qualityScope.launch { finishGhost() }
        AppLogRepository.success(
            LogSource.POW,
            if (directPsiphon) "Psiphon connected" else "Psiphon connected through WARP",
        )
        maybeStartSidecar()
    }

    private inner class PsiphonCallbacks(private val clientGeneration: Int) : PowPsiphonClient.Callbacks {
        private fun current(): Boolean = clientGeneration == psiphonClientGeneration.get() &&
            psiphonGeneration.get() == sessionGeneration.get()

        override fun onConnecting() {
            if (!current()) return
            if (!innerCallbacksArmed.get()) return
            AppLogRepository.info(LogSource.POW, "Psiphon connecting")
            if (!startupSelecting && innerReady && !retuning.get() && !stopRequested.get() && !restoreWaiting.get()) {
                scheduleZeroTunnelTimeout("psiphon reconnecting")
            }
        }

        override fun onConnected() {
            if (!current() || !innerCallbacksArmed.get() || stopRequested.get()) return
            val attempt = innerAttempt
            if (attempt == null) publishPsiphonConnected()
            else if (canUseInnerPath(attempt.path)) attempt.connected.complete(true)
        }

        override fun onExiting() {
            if (!current()) return
            val attempt = innerAttempt
            if (attempt != null && innerCallbacksArmed.get() && !stopRequested.get()) {
                attempt.connected.complete(false)
                return
            }
            if (startupSelecting) return
            cancelZeroTunnelTimeout()
            psiphonTunnelCount.set(0)
            if (stopRequested.get() || retuning.get() || !innerCallbacksArmed.get()) return
            if (innerReady) {
                AppLogRepository.warning(LogSource.POW, "Psiphon tunnel stopped; waiting to reconnect")
                notifyPathLost("psiphon exited")
            }
        }

        override fun onListeningSocksProxyPort(port: Int) {
            if (!current()) return
            socksPort = port
            // While the ghost carries traffic, tunnel 1 must not take the relay back before it connects.
            if (!ghostServing) PowSocksConnectOnly.setUpstreamPort(port)
            AppLogRepository.info(LogSource.POW, "Psiphon SOCKS listening on $port")
        }

        override fun onDiagnosticMessage(message: String) {
            if (!current()) return
            val text = message.ifBlank { return }
            if (text.startsWith("Tunnels:")) {
                runCatching {
                    val count = JSONObject(text.substringAfter("Tunnels:").trim()).optInt("count", 0)
                    psiphonTunnelCount.set(count)
                    if (count > 0) {
                        cancelZeroTunnelTimeout()
                    } else if (!startupSelecting && innerReady && !retuning.get() && !stopRequested.get() && !restoreWaiting.get()) {
                        scheduleZeroTunnelTimeout("0 active tunnels")
                    }
                }
            }
            if (text.startsWith("ActiveTunnel:")) {
                runCatching {
                    activeTunnelProtocol = JSONObject(text.substringAfter("ActiveTunnel:").trim())
                        .optString("protocol")
                    PowLiveExit.updatePath { it.copy(psiphonProtocol = activeTunnelProtocol) }
                }
            }
            AppLogRepository.info(LogSource.POW, text.take(300))
            if (!text.contains("updated server")) {
                runCatching {
                    java.io.File(appContext.filesDir, "pow-diag.log").appendText(text.take(500) + "\n")
                }
            }
        }

        override fun onBytesTransferred(sent: Long, received: Long) {
            if (!current()) return
            if (sent > 0) {
                txBytes.addAndGet(sent)
                txPackets.incrementAndGet()
            }
            if (received > 0) {
                rxBytes.addAndGet(received)
                rxPackets.incrementAndGet()
            }
        }

        override fun onClientRegion(region: String) {
            AppLogRepository.debug(LogSource.POW, "Psiphon client region $region")
        }

        override fun onConnectedServerRegion(region: String) {
            if (!current() || !innerCallbacksArmed.get() || !canUseInnerPath(innerAttempt?.path)) return
            PowStatusStore.update(
                PowStatusStore.status.value.phase,
                PowStatusStore.status.value.progressPercent,
                PowStatusStore.status.value.detail,
                exitRegion = region.uppercase(),
            )
            AppLogRepository.info(LogSource.POW, "Exit country ${PowRegions.name(region)} ($region)")
            recordLadderWinner()
            val code = region.trim().uppercase()
            if (!directPsiphon &&
                PowRegions.egressRegion(currentSettings.exitCountryCode) == null &&
                code in PowRegions.NEARBY &&
                store.rememberedRegion() != code
            ) {
                store.saveRegion(code)
                AppLogRepository.info(
                    LogSource.POW,
                    "Remembered exit ${PowRegions.name(code)} ($code) for this network; next Automatic connect tries it first",
                )
            }
        }

        override fun onAvailableEgressRegions(regions: List<String>) {
            if (regions.isEmpty()) return
            PowRegions.remember(appContext, regions)
        }

        override fun onClientAddress(address: String) {
            AppLogRepository.info(LogSource.POW, "Psiphon exit IP $address")
        }

        override fun onStartFailed(message: String) {
            if (!current() || !innerCallbacksArmed.get() || stopRequested.get()) return
            val attempt = innerAttempt
            if (attempt != null) {
                if (canUseInnerPath(attempt.path)) attempt.connected.completeExceptionally(IllegalStateException(message))
                return
            }
            connectedSignal?.completeExceptionally(IllegalStateException(message))
            retuneSignal?.completeExceptionally(IllegalStateException(message))
        }
    }

    init {
        regionPhase = PowRegions.egressRegion(store.snapshot().exitCountryCode) != null
        regionPhaseTried = store.snapshot().exitCountryCode
        ladderIndex = rememberedLadderStart()
    }

    private fun underlyingLinkMtu(): Int = runCatching {
        val connectivity = service.getSystemService(ConnectivityManager::class.java) ?: return 0
        val network = connectivity.activeNetwork ?: return 0
        connectivity.getLinkProperties(network)?.mtu ?: 0
    }.getOrDefault(0)

    private fun isScreenOn(): Boolean = runCatching {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isInteractive ?: true
    }.getOrDefault(true)

    private fun isPowerSave(): Boolean = runCatching {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isPowerSaveMode ?: false
    }.getOrDefault(false)

    private fun processesAlive(): Boolean {
        if (stopRequested.get() || !innerReady) return false
        if (!proxyMode && !PowTun2Socks.isRunning) return false
        if (directPsiphon) return true
        return AetherNative.isRunning()
    }

    private fun resetWatchdogBaseline() {
        val stats = tunStats()
        watchdogTx = stats.txBytes
        watchdogRx = stats.rxBytes
        watchdogProcessMisses = 0
        watchdogStallStrikes = 0
    }

    private fun startSessionWatch() {
        // Push-based and free: keep the network callback for the whole session so a
        // Wi-Fi/cell handoff is verified in seconds instead of waiting on the poll.
        registerNetworkCallback()
        if (currentSettings.optimizedMode) {
            startWatchdog()
            startPassiveWatch()
        } else {
            startQualityWatch()
        }
    }

    private fun startWatchdog() {
        qualityJob?.cancel()
        qualityJob = null
        // Liveness poll reads local byte counters only — never touches the radio.
        watchdogJob?.cancel()
        watchdogTx = -1L
        watchdogRx = -1L
        watchdogProcessMisses = 0
        watchdogStallStrikes = 0
        watchdogJob = qualityScope.launch {
            try {
                watchLiveness()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppLogRepository.debug(LogSource.POW, "Watchdog ended: ${error.message}")
            }
        }
    }

    private fun startQualityWatch() {
        watchdogJob?.cancel()
        watchdogJob = null
        qualityJob?.cancel()
        qualityJob = qualityScope.launch {
            try {
                watchQuality()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppLogRepository.debug(LogSource.POW, "Quality watch ended: ${error.message}")
            }
        }
    }

    private fun cancelQualityWork() {
        PowDnsWarm.cancel()
        passiveJob?.cancel()
        passiveJob = null
        qualityJob?.cancel()
        qualityJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        innerAttempt?.connected?.cancel()
        retuneSignal?.cancel()
        retuneSignal = null
    }
    /** Optimized mode prefers first-payload timing from independent windows of user traffic. */
    private fun startPassiveWatch() {
        passiveJob?.cancel()
        passiveJob = qualityScope.launch {
            try {
                watchPassiveQuality()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppLogRepository.debug(LogSource.POW, "Passive watch ended: ${error.message}")
            }
        }
    }

    private data class TrafficSnapshot(val bytes: Long, val atMs: Long) {
        fun rateSince(before: TrafficSnapshot): Long =
            PowQualityPolicy.bytesPerSecond(bytes - before.bytes, atMs - before.atMs)
    }

    private fun hasRelayTelemetry(): Boolean =
        if (proxyMode) warpOnly && socksPort != PowCoreConfig.CHAIN_SOCKS_PORT else !warpOnly

    private fun trafficSnapshot(): TrafficSnapshot = TrafficSnapshot(
        if (hasRelayTelemetry()) PowSocksConnectOnly.relayedPayloadBytes() else tunByteTotal(),
        SystemClock.elapsedRealtime(),
    )

    private fun qualityProbePort(): Int = when {
        warpOnly -> PowCoreConfig.CHAIN_SOCKS_PORT
        ghostServing -> PowSocksConnectOnly.activeUpstreamPort()
        else -> socksPort
    }

    private fun allowsOptionalQualityWork(
        before: TrafficSnapshot,
        now: TrafficSnapshot,
        rate: Long = now.rateSince(before),
    ): Boolean {
        if (!innerReady || stopRequested.get() || retuning.get() ||
            restoreWaiting.get() || VpnPauseStore.isPaused()
        ) return false
        val recentlyActive = if (hasRelayTelemetry()) {
            PowSocksConnectOnly.msSinceLastActivity() <= PowQualityPolicy.RECENT_ACTIVITY_MS
        } else {
            now.bytes > before.bytes && now.atMs - before.atMs <= PowQualityPolicy.RECENT_ACTIVITY_MS
        }
        return PowQualityPolicy.allowsOptionalWork(
            isScreenOn(), isPowerSave(), recentlyActive, rate, PowSocksConnectOnly.activeStreamCount(),
        )
    }

    private suspend fun lightTrafficWindow(before: TrafficSnapshot, after: TrafficSnapshot): TrafficSnapshot? {
        val intervalRate = after.rateSince(before)
        if (!allowsOptionalQualityWork(before, after, intervalRate)) return null
        delay(PowQualityPolicy.BUSY_SPOT_WINDOW_MS)
        val now = trafficSnapshot()
        val rate = maxOf(intervalRate, now.rateSince(after))
        return now.takeIf { allowsOptionalQualityWork(before, it, rate) }
    }

    private suspend fun watchPassiveQuality() {
        var interval = PowQualityPolicy.SETTLE_MS
        var lastTraffic = trafficSnapshot()
        var badStreak = 0
        var lastSampleAt = 0L
        while (!stopRequested.get()) {
            val before = lastTraffic
            delay(interval)
            interval = if (isScreenOn() && !isPowerSave()) PowQualityPolicy.PASSIVE_INTERVAL_MS
            else PowQualityPolicy.PASSIVE_INTERVAL_IDLE_MS
            lastTraffic = trafficSnapshot()
            val traffic = lightTrafficWindow(before, lastTraffic)
            if (traffic == null) {
                badStreak = 0
                PowSocksConnectOnly.discardPassiveSamples()
                continue
            }
            lastTraffic = traffic
            val samples = PowSocksConnectOnly.takeRecentLatencies()
            val sample = when {
                samples.isNotEmpty() -> PowQualityPolicy.p25(samples)
                hasRelayTelemetry() -> null
                else -> measureOptionalQualityProbe(before, lite = true)
            }
            if (sample == null) {
                kickDnsWarm(traffic)
                continue
            }
            if (traffic.atMs - lastSampleAt > PowQualityPolicy.PASSIVE_SAMPLE_MAX_AGE_MS) badStreak = 0
            lastSampleAt = traffic.atMs
            val jitterHigh = PowQualityPolicy.isJitterHigh(samples)
            PowAdaptiveObfuscation.onProbe(sample > 0L, jitterHigh)
            if (jitterHigh && sample > 0L) {
                PowAdaptiveObfuscation.shouldEnableFragmentation(appContext, true)
            } else {
                PowAdaptiveObfuscation.shouldDisableFragmentation(
                    appContext,
                    SystemClock.elapsedRealtime() - lastStableAt,
                )
            }

            when {
                sample <= 0L -> badStreak += 1
                baselineRttMs <= 0L -> {
                    baselineRttMs = sample
                    badStreak = 0
                    lastStableAt = SystemClock.elapsedRealtime()
                }
                PowQualityPolicy.isDegraded(baselineRttMs, sample) -> badStreak += 1
                else -> {
                    badStreak = 0
                    lastStableAt = SystemClock.elapsedRealtime()
                    if (sample < baselineRttMs) {
                        baselineRttMs = (baselineRttMs * 3L + sample) / 4L
                    }
                }
            }

            if (badStreak < PowQualityPolicy.PASSIVE_BAD_STREAK) {
                if (badStreak == 0) kickDnsWarm(traffic)
                continue
            }
            val elapsed = SystemClock.elapsedRealtime() - lastRetuneAt
            if (lastRetuneAt > 0L && elapsed < PowQualityPolicy.RETUNE_COOLDOWN_MS) continue
            if (qualityRetunes.get() >= PowQualityPolicy.PASSIVE_MAX_RETUNES) continue
            badStreak = 0
            if (samples.isNotEmpty()) {
                // A slow origin can raise user TTFB while the tunnel is healthy.
                val verification = measureOptionalQualityProbe(before, lite = true) ?: continue
                if (!PowQualityPolicy.isDegraded(baselineRttMs, verification)) continue
            }
            if (!allowsOptionalQualityWork(before, trafficSnapshot())) continue
            requestQualityRetune(
                "quality sample ${sample}ms vs ${baselineRttMs}ms, ${PowQualityPolicy.PASSIVE_BAD_STREAK} strikes",
            )
        }
    }

    private suspend fun measureOptionalQualityProbe(before: TrafficSnapshot, lite: Boolean): Long? {
        if (networkVerificationMutex.isLocked || PowDnsWarm.isWarming() || !probeMutex.tryLock()) return null
        return try {
            if (networkVerificationMutex.isLocked || PowDnsWarm.isWarming() ||
                !allowsOptionalQualityWork(before, trafficSnapshot())
            ) return null
            measureQualityProbe(lite)
        } finally {
            probeMutex.unlock()
        }
    }

    private suspend fun measureQualityProbe(lite: Boolean): Long {
        PowUiProbeGate.beginEngineProbe()
        return try {
            val port = qualityProbePort()
            if (lite) PowPathProbe.measureMsLite(port) else PowPathProbe.measureMs(port)
        } finally {
            PowUiProbeGate.endEngineProbe()
        }
    }

    private suspend fun measureQualityProbeLite(): Long =
        probeMutex.withLock { measureQualityProbe(lite = true) }

    /** True while Engine-3 is supposed to be serving traffic (not paused / idle). */
    private fun sessionSupposedUp(): Boolean {
        if (stopRequested.get() || VpnPauseStore.isPaused()) return false
        if (restoreWaiting.get()) return false
        return innerReady || isRunning()
    }

    private fun scheduleSimSwitchReset(reason: String) {
        if (stopRequested.get() || VpnPauseStore.isPaused()) return
        if (!sessionSupposedUp() && !restoreWaiting.get()) return
        simSwitchJob?.cancel()
        simSwitchJob = qualityScope.launch {
            delay(PowNetworkRestore.SIM_SWITCH_DEBOUNCE_MS)
            if (stopRequested.get() || VpnPauseStore.isPaused()) return@launch
            runSimSwitchReset(reason)
        }
    }

    /**
     * Irancell ↔ MCI (or any default-data SIM change): ordered rebuild —
     * stop Psiphon → tear MASQUE → re-attach/protect on NEW radio → raise
     * outer successfully → only then start Psiphon. Never leave Psiphon
     * dialing a dead upstream SOCKS.
     */
    private suspend fun runSimSwitchReset(reason: String) {
        if (!simSwitchInFlight.compareAndSet(false, true)) return
        try {
            if (stopRequested.get() || VpnPauseStore.isPaused()) return

            val previous = lastRadioIdentity
            val current = PowCarrier.radioIdentity(appContext)
            if (previous == null) {
                lastRadioIdentity = current
                AppLogRepository.info(LogSource.POW, "SIM reset skipped - no radio baseline yet")
                return
            }
            if (!current.isSimOrOperatorChange(previous)) {
                AppLogRepository.info(
                    LogSource.POW,
                    "SIM reset skipped - same radio ${current.summary()}",
                )
                return
            }

            AppLogRepository.warning(
                LogSource.POW,
                "SIM/operator switch - ordered outer→Psiphon reset ($reason) " +
                    "${previous.summary()} → ${current.summary()}",
            )
            publishSimSwitchReconnecting()

            val carrierFlip = current.isConfirmedCarrierFlip(previous)

            PowSocksConnectOnly.setFailFast(true)
            PowSocksConnectOnly.dropRelays()
            dropGhost("sim switch")
            innerReady = false
            cancelQualityWork()

            // 1) Stop Psiphon first so it cannot hammer a dying outer SOCKS.
            discardPsiphonClient()
            // 2) Tear outer MASQUE/WARP.
            if (!stopOuterLeg()) {
                beginNetworkRestore("sim-switch:$reason")
                return
            }

            val forgotten = PowCoreConfig.forgetPathMemory(appContext)
            var keyDropped = false
            if (carrierFlip) {
                keyDropped = PowIdentityStatus.forget(appContext)
            }
            AppLogRepository.info(
                LogSource.POW,
                "SIM switch cleared path cache=$forgotten identityDropped=$keyDropped " +
                    "(carrierFlip=$carrierFlip)",
            )

            // 3) Re-bind VpnService.protect to the NEW active network.
            runCatching { AetherNative.attach(service) }
            delay(500)
            if (stopRequested.get() || VpnPauseStore.isPaused()) return

            // 4) Full rebuild: raise outer, then Psiphon (retuneLocked order).
            val recovered = try {
                retuneMutex.withLock {
                    if (stopRequested.get()) return@withLock false
                    retuneLocked("sim-switch:$reason", quality = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppLogRepository.warning(LogSource.POW, "SIM switch rebuild failed: ${error.message}")
                false
            } finally {
                PowSocksConnectOnly.setFailFast(false)
            }

            if (stopRequested.get() || VpnPauseStore.isPaused()) return
            if (recovered && outerProxyAccepts()) {
                val check = measureQualityProbeLite()
                if (check > 0L) {
                    lastRadioIdentity = PowCarrier.radioIdentity(appContext)
                    publishConnected()
                    AppLogRepository.success(LogSource.POW, "SIM switch reconnect ok (${check}ms)")
                    return
                }
            }

            if (!carrierFlip && !stopRequested.get() && !VpnPauseStore.isPaused()) {
                AppLogRepository.info(LogSource.POW, "SIM switch retry with fresh identity/key")
                PowIdentityStatus.forget(appContext)
                PowCoreConfig.forgetPathMemory(appContext)
                runCatching { AetherNative.attach(service) }
                val retry = try {
                    retuneMutex.withLock {
                        if (stopRequested.get()) return@withLock false
                        retuneLocked("sim-switch-retry:$reason", quality = false)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                if (retry && outerProxyAccepts()) {
                    val check = measureQualityProbeLite()
                    if (check > 0L) {
                        lastRadioIdentity = PowCarrier.radioIdentity(appContext)
                        publishConnected()
                        AppLogRepository.success(LogSource.POW, "SIM switch retry ok (${check}ms)")
                        return
                    }
                }
            }

            beginNetworkRestore("sim switch reconnect failed")
        } finally {
            simSwitchInFlight.set(false)
            PowSocksConnectOnly.setFailFast(false)
        }
    }

    /**
     * MASQUE/WARP died while the session should still be up. Cancel Psiphon
     * establish against the dead SOCKS and rebuild outer first, then Psiphon.
     */
    private suspend fun onOuterLegDied(label: String) {
        if (startupSelecting) return
        if (stopRequested.get() || VpnPauseStore.isPaused()) return
        if (retuning.get() || simSwitchInFlight.get() || restoreWaiting.get()) return
        if (!sessionSupposedUp() && !innerReady) return
        AppLogRepository.warning(
            LogSource.POW,
            "$label died mid-session - stopping Psiphon and rebuilding from outer",
        )
        publishReconnecting("$label ended")
        PowSocksConnectOnly.setFailFast(true)
        PowSocksConnectOnly.dropRelays()
        innerReady = false
        cancelQualityWork()
        discardPsiphonClient()
        if (!stopOuterLeg()) {
            beginNetworkRestore("outer-died:$label")
            return
        }
        runCatching { AetherNative.attach(service) }
        delay(500)
        if (stopRequested.get() || VpnPauseStore.isPaused()) return
        val ok = try {
            retuneMutex.withLock {
                if (stopRequested.get()) return@withLock false
                retuneLocked("outer-died:$label", quality = false)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLogRepository.warning(LogSource.POW, "Outer-died rebuild failed: ${error.message}")
            false
        } finally {
            PowSocksConnectOnly.setFailFast(false)
        }
        if (stopRequested.get() || VpnPauseStore.isPaused()) return
        if (ok && outerProxyAccepts()) {
            publishConnected()
        } else {
            beginNetworkRestore("$label ended")
        }
    }

    private fun publishSimSwitchReconnecting() {
        if (stopRequested.get()) return
        ConnectionStateStore.markConnecting()
        PowStatusStore.update(
            PowPhase.STARTING,
            20,
            PowNetworkRestore.simSwitchDetail(),
        )
        notificationSink?.invoke(false)
    }

    private fun cancelSimSwitchWork() {
        simSwitchJob?.cancel()
        simSwitchJob = null
        simSwitchInFlight.set(false)
    }

    /**
     * onLost is not proof the tunnel died — the default network may simply have
     * changed. Probe once; only enter the restore waiter if the path is dead.
     */
    private suspend fun verifyPathAfterNetworkChange() {
        if (SystemClock.elapsedRealtime() < connectGraceUntilMs) {
            AppLogRepository.debug(LogSource.POW, "Network change ignored during connect grace")
            return
        }
        if (!networkVerificationMutex.tryLock()) return
        try {
            val session = sessionGeneration.get()
            val sample = probeMutex.withLock {
                if (session != sessionGeneration.get() || !sessionSupposedUp() || retuning.get()) return
                if (!isHealthyPath()) {
                    beginNetworkRestore("network changed")
                    return
                }
                measureQualityProbe(lite = true)
            }
            if (sample <= 0L && session == sessionGeneration.get() &&
                sessionSupposedUp() && !retuning.get()
            ) {
                beginNetworkRestore("network lost")
            }
        } finally {
            networkVerificationMutex.unlock()
        }
    }


    private suspend fun watchLiveness() {
        delay(PowWatchdog.SETTLE_MS)
        if (stopRequested.get() || !innerReady) return
        while (!stopRequested.get()) {
            delay(PowWatchdog.intervalMs(isScreenOn(), PowSocksConnectOnly.activeStreamCount()))
            if (stopRequested.get() || retuning.get() || !innerReady) continue
            val stats = tunStats()
            when (
                val verdict = PowWatchdog.judge(
                    processesAlive = processesAlive(),
                    txBytes = stats.txBytes,
                    rxBytes = stats.rxBytes,
                    previousTx = watchdogTx,
                    previousRx = watchdogRx,
                    processMisses = watchdogProcessMisses,
                    stallStrikes = watchdogStallStrikes,
                )
            ) {
                is PowWatchdog.Verdict.Healthy -> {
                    watchdogProcessMisses = 0
                    watchdogStallStrikes = 0
                    watchdogTx = stats.txBytes
                    watchdogRx = stats.rxBytes
                }
                is PowWatchdog.Verdict.Strike -> {
                    if (verdict.reason == "engine process exited") {
                        watchdogProcessMisses = verdict.nextStrikes
                    } else {
                        watchdogProcessMisses = 0
                        watchdogStallStrikes = verdict.nextStrikes
                    }
                    watchdogTx = stats.txBytes
                    watchdogRx = stats.rxBytes
                    AppLogRepository.debug(
                        LogSource.POW,
                        "Watchdog strike ${verdict.nextStrikes}: ${verdict.reason}",
                    )
                }
                is PowWatchdog.Verdict.Dead -> {
                    watchdogProcessMisses = 0
                    watchdogStallStrikes = 0
                    watchdogTx = stats.txBytes
                    watchdogRx = stats.rxBytes
                    AppLogRepository.warning(LogSource.POW, "Watchdog: ${verdict.reason}")
                    notifyPathLost(verdict.reason)
                }
            }
        }
    }

    private fun setRetuning(active: Boolean) {
        retuning.set(active)
        PowSocksConnectOnly.discardPassiveSamples()
        if (active) PowDnsWarm.cancel()
        PowUiProbeGate.setRetuning(active)
        PowLiveExit.updatePath { it.copy(retuning = active) }
    }

    private suspend fun watchQuality() {
        var interval = PowQualityPolicy.SETTLE_MS
        var lastTraffic = trafficSnapshot()
        var badStreak = 0
        var lastSampleAt = 0L
        while (!stopRequested.get()) {
            val before = lastTraffic
            delay(interval)
            interval = PowQualityPolicy.adaptiveIntervalMs(isScreenOn(), isPowerSave())
            lastTraffic = trafficSnapshot()
            val traffic = lightTrafficWindow(before, lastTraffic)
            if (traffic == null) {
                badStreak = 0
                recentSamples = mutableListOf()
                continue
            }
            lastTraffic = traffic
            val sample = measureOptionalQualityProbe(before, lite = false) ?: continue
            if (!allowsOptionalQualityWork(before, trafficSnapshot())) continue
            if (traffic.atMs - lastSampleAt > PowQualityPolicy.PASSIVE_SAMPLE_MAX_AGE_MS) {
                badStreak = 0
                recentSamples = mutableListOf()
            }
            lastSampleAt = traffic.atMs
            // Adaptive obfuscation check
            val elapsedStable = SystemClock.elapsedRealtime() - lastStableAt
            PowAdaptiveObfuscation.shouldDisableFragmentation(appContext, elapsedStable)
            val jitterHigh = PowQualityPolicy.isJitterHigh(recentSamples + sample)
            PowAdaptiveObfuscation.onProbe(sample > 0L, jitterHigh)
            if (jitterHigh && sample > 0L) {
                PowAdaptiveObfuscation.shouldEnableFragmentation(appContext, true)
            }
            recentSamples.add(sample)
            if (recentSamples.size > 4) recentSamples.removeAt(0)
            val degraded = if (baselineRttMs > 0L) {
                PowQualityPolicy.isDegraded(baselineRttMs, sample)
            } else {
                sample <= 0L
            }
            if (!degraded && sample > 0L) {
                badStreak = 0
                lastStableAt = SystemClock.elapsedRealtime()
                if (baselineRttMs <= 0L) {
                    baselineRttMs = sample
                    AppLogRepository.info(LogSource.POW, "UAC PoW path baseline ${sample}ms")
                    recordStrategyRtt(sample)
                } else if (sample < baselineRttMs) {
                    baselineRttMs = (baselineRttMs * 3L + sample) / 4L
                }
                kickDnsWarm(traffic)
                continue
            }
            badStreak += 1
            val required = PowQualityPolicy.requiredBadStreak(recentSamples)
            if (badStreak < required) continue
            val elapsed = SystemClock.elapsedRealtime() - lastRetuneAt
            if (lastRetuneAt > 0L && elapsed < PowQualityPolicy.RETUNE_COOLDOWN_MS) continue
            if (qualityRetunes.get() >= PowQualityPolicy.MAX_QUALITY_RETUNES) continue
            badStreak = 0
            val detail = if (sample <= 0L) "probe failed streak=$required" else "rtt ${sample}ms vs ${baselineRttMs}ms jitter=$jitterHigh"
            requestQualityRetune(detail)
        }
    }

    private suspend fun requestQualityRetune(reason: String) {
        if (!retuneMutex.tryLock()) return
        try {
            if (stopRequested.get() || ghostServing || qualityRetunes.get() >= PowQualityPolicy.MAX_QUALITY_RETUNES) return
            qualityRetunes.incrementAndGet()
            // Make-before-break: a second Psiphon comes up beside the live one. If it
            // fails, the live tunnel is kept as is and the ladder is not restarted.
            if (ghostEligible() && ghostInFlight.compareAndSet(false, true)) {
                try {
                    ghostInnerHandover(reason)
                    return
                } finally {
                    ghostInFlight.set(false)
                }
            }
            // Level C: try ghost handover first for zero-downtime, fallback to hard retune.
            if (!proxyMode && PowTun2Socks.isRunning && ghostInFlight.compareAndSet(false, true)) {
                try {
                    val ghostOk = tryGhostHandover(reason)
                    if (ghostOk) return
                } finally {
                    ghostInFlight.set(false)
                }
            }
            retuneLocked(reason, quality = true)
        } finally {
            retuneMutex.unlock()
        }
    }

    private fun ghostEligible(): Boolean =
        currentSettings.ghostHandover &&
            !currentSettings.psiphonTunnelPool &&
            !proxyMode && !warpOnly && !stopRequested.get() &&
            PowTun2Socks.isRunning && innerReady &&
            lastPsiphonConfig.isNotBlank() &&
            isScreenOn()

    /** Returns true when traffic moved to a new tunnel; false keeps the old one untouched. */
    private suspend fun ghostInnerHandover(reason: String): Boolean {
        AppLogRepository.info(LogSource.POW, "Ghost handover ($reason)")
        setRetuning(true)
        try {
            val port = ghostInner.warm(lastPsiphonConfig, PowQualityPolicy.GHOST_HANDOVER_TIMEOUT_MS)
            if (port <= 0 || stopRequested.get()) {
                if (port > 0) ghostInner.release("session stopping")
                AppLogRepository.warning(LogSource.POW, "Ghost handover failed; keeping the current tunnel")
                return false
            }
            val ghostMs = PowPathProbe.measureMsLite(port)
            if (ghostMs <= 0L) {
                ghostInner.release("probe failed")
                AppLogRepository.warning(LogSource.POW, "Ghost tunnel did not answer a probe; keeping the current tunnel")
                return false
            }
            ghostServing = true
            PowSocksConnectOnly.setUpstreamPort(port)
            AppLogRepository.success(LogSource.POW, "Ghost handover: traffic moved to the new tunnel (${ghostMs}ms)")
            // Rebuild tunnel 1 while the ghost serves; when it connects, onConnected flips back.
            innerReady = false
            discardPsiphonClient()
            if (stopRequested.get()) return true
            delay(400)
            val keepExit = PowRegions.egressRegion(currentSettings.exitCountryCode) != null
            val connected = CompletableDeferred<Unit>()
            retuneSignal = connected
            innerCallbacksArmed.set(true)
            startPsiphonTunnel(keepExit = keepExit)
            val back = withTimeoutOrNull(PowQualityPolicy.INNER_RETUNE_TIMEOUT_MS) { connected.await(); true } ?: false
            if (back) {
                finishGhost()
            } else {
                // No ladder restart: the ghost keeps serving and tunnel 1 keeps trying;
                // its onConnected hands traffic back later.
                AppLogRepository.warning(LogSource.POW, "Tunnel 1 not back yet; the ghost tunnel keeps serving")
            }
            lastRetuneAt = SystemClock.elapsedRealtime()
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLogRepository.warning(LogSource.POW, "Ghost handover error: ${error.message}")
            return false
        } finally {
            retuneSignal = null
            setRetuning(false)
        }
    }

    /** Tunnel 1 is connected again: move the relay back and stop the ghost. */
    private suspend fun finishGhost() {
        if (!ghostServing || !ghostFinishing.compareAndSet(false, true)) return
        try {
            val session = sessionGeneration.get()
            val primaryPort = socksPort
            val switched = PowGhostHandover.verifiedHandback(
                primaryPort = primaryPort,
                isCurrent = {
                    ghostServing && innerReady && psiphonTunnelCount.get() > 0 && !stopRequested.get() &&
                        !VpnPauseStore.isPaused() && sessionGeneration.get() == session &&
                        socksPort == primaryPort
                },
                probe = { port -> PowPathProbe.measureMsLite(port) },
                switch = { port, sample ->
                    PowSocksConnectOnly.setUpstreamPort(port)
                    ghostServing = false
                    baselineRttMs = sample
                    recordStrategyRtt(sample)
                    AppLogRepository.success(
                        LogSource.POW, "Ghost handover done; tunnel 1 verified ($sample ms)",
                    )
                },
            )
            if (!switched) {
                if (ghostServing && sessionGeneration.get() == session) {
                    AppLogRepository.debug(LogSource.POW, "Tunnel 1 failed verification; keeping the working ghost")
                }
                return
            }
            // Give streams opened on the ghost a moment before it goes.
            delay(GHOST_DRAIN_MS)
            if (!ghostServing && sessionGeneration.get() == session) ghostInner.release("handover finished")
        } finally {
            ghostFinishing.set(false)
        }
    }

    /** Any other rebuild owns tunnel 1 again: drop the ghost and point the relay at tunnel 1. */
    private suspend fun dropGhost(reason: String) {
        if (!ghostServing && !ghostInner.active) return
        ghostServing = false
        PowSocksConnectOnly.setUpstreamPort(socksPort)
        ghostInner.release(reason)
    }

    private suspend fun tryGhostHandover(reason: String): Boolean {
        AppLogRepository.info(LogSource.POW, "Ghost handover attempt ($reason)")
        setRetuning(true)
        // Warm shadow outer on 1821 — does not disturb live 1820.
        val shadowOuter = runCatching {
            // We cannot truly run two AetherNative instances simultaneously (native singleton),
            // so ghost handover degrades to inner-only if outer is singleton-locked.
            // Attempt inner-only ghost: keep outer, rebuild inner on shadow port.
            null as String?
        }.getOrNull()
        // Fallback path: inner shadow handover (outer stays, inner flips port)
        return try {
            retuneInnerOnly("ghost:$reason")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) { false }
        finally { setRetuning(false) }
    }

    private suspend fun retuneLocked(reason: String, quality: Boolean): Boolean {
        if (stopRequested.get()) return false
        if (!proxyMode && !PowTun2Socks.isRunning) return false
        // Psiphon only: there is no WARP hop to refresh; rebuild Psiphon alone.
        if (psiphonOnly) return retuneInnerOnly("psiphon-only:$reason")
        dropGhost("full retune")
        val optimized = currentSettings.optimizedMode
        setRetuning(true)
        PowSocksConnectOnly.setFailFast(true)
        // A quality retune always lets open relays finish gracefully; only
        // recovery (hard failure) drops them at once.
        if (quality) PowSocksConnectOnly.drainRelaysGracefully(600)
        else PowSocksConnectOnly.dropRelays()
        AppLogRepository.info(
            LogSource.POW,
            "Refreshing UAC PoW path behind the VPN ($reason, ${if (quality) "quality" else "recovery"})",
        )
        innerReady = false
        return try {
            if (!optimized || !quality) {
                // The cached WARP endpoint may be why the path died — forget it so the
                // reconnect cannot land back on the same dead hop.
                val forgotten = PowCoreConfig.forgetPathMemory(appContext)
                if (forgotten > 0) {
                    AppLogRepository.info(LogSource.POW, "Cleared $forgotten cached WARP endpoint(s) for a fresh hop")
                }
            }
            discardPsiphonClient()
            delay(350)
            if (stopRequested.get()) return false
            if (!stopOuterLeg()) return false
            // Re-bind VpnService.protect to the active network after tearing
            // the outer leg (SIM switch / radio change / mid-session death).
            runCatching { AetherNative.attach(service) }
            if (stopRequested.get()) return false
            val outer = if (optimized && quality) {
                raiseOuterLeg(
                    discovery = PowCoreConfig.DISCOVERY_CACHE,
                    scanMode = PowCoreConfig.normalizeScanMode(currentSettings.scanMode),
                    silent = true,
                    retune = true,
                )
            } else {
                withRetuneHunt {
                    raiseOuterLeg(
                        discovery = if (reason.startsWith("sim-switch:")) PowCoreConfig.DISCOVERY_CACHE
                            else PowCoreConfig.DISCOVERY_FRESH,
                        scanMode = PowCoreConfig.SCAN_TURBO,
                        silent = true,
                        retune = true,
                    )
                }
            }
            if (outer == null) {
                AppLogRepository.warning(LogSource.POW, "Could not raise a fresh WARP hop")
                return false
            }
            if (stopRequested.get()) return false
            armRegionPhase(retune = true)
            ladderIndex = rememberedLadderStart()
            ladderAttempts = 0
            val keepExit = PowRegions.egressRegion(currentSettings.exitCountryCode) != null
            if (!connectPsiphonThroughLadder(keepExit, retune = true)) {
                AppLogRepository.warning(LogSource.POW, "Psiphon did not reconnect through the new hop in time")
                return false
            }
            if (stopRequested.get()) return false
            lastRetuneAt = SystemClock.elapsedRealtime()
            delay(400)
            val sample = PowPathProbe.measureMsLite(socksPort)
            if (sample > 0L) {
                baselineRttMs = sample
                recordStrategyRtt(sample)
                recentSamples = mutableListOf(sample)
                lastStableAt = SystemClock.elapsedRealtime()
            }
            AppLogRepository.success(
                LogSource.POW,
                "UAC PoW path refreshed via $outer" + if (sample > 0L) " (${sample}ms)" else "",
            )
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLogRepository.warning(LogSource.POW, "UAC PoW path refresh failed: ${error.message}")
            false
        } finally {
            innerCallbacksArmed.set(true)
            PowSocksConnectOnly.setFailFast(false)
            setRetuning(false)
        }
    }

    private suspend fun <T> withRetuneHunt(block: suspend () -> T): T {
        val previousScan = runCatching { Os.getenv("AETHER_SCAN") }.getOrNull()
        val previousQuick = runCatching { Os.getenv("AETHER_QUICK_RECONNECT") }.getOrNull()
        try {
            runCatching { Os.setenv("AETHER_SCAN", "turbo", true) }
            runCatching { Os.setenv("AETHER_QUICK_RECONNECT", "0", true) }
            return block()
        } finally {
            restoreEnv("AETHER_SCAN", previousScan)
            restoreEnv("AETHER_QUICK_RECONNECT", previousQuick)
        }
    }

    private fun restoreEnv(key: String, previous: String?) {
        runCatching {
            if (previous == null) {
                Os.unsetenv(key)
            } else {
                Os.setenv(key, previous, true)
            }
        }
    }

    companion object {
        private const val CONNECT_GRACE_MS = 8_000L
        private const val OUTER_START_GRACE_MS = 4_000L
        // The native H2 setup timeout is 10s; leave room for handing off to SOCKS.
        private const val MASQUE_H2_PEER_STARTUP_MS = 12_000L
        private const val MASQUE_PATH_RECOVERY_MS = 45_000L
        private const val OUTER_STOP_GRACE_MS = 4_000L
        private const val INNER_CONNECT_TIMEOUT_MS = 8 * 60_000L
        private const val GHOST_DRAIN_MS = 3_000L
    }
}

internal fun powOuterStartupRemainingMs(
    nowMs: Long,
    scanDeadlineMs: Long,
    peerSelectedAtMs: Long?,
    peerStartupMs: Long,
): Long {
    val deadlineMs = if (peerSelectedAtMs != null && peerSelectedAtMs <= scanDeadlineMs) {
        maxOf(scanDeadlineMs, peerSelectedAtMs + peerStartupMs)
    } else scanDeadlineMs
    return (deadlineMs - nowMs).coerceAtLeast(0L)
}
