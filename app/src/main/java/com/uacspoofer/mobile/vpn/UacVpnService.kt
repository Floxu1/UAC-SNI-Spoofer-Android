package com.uacspoofer.mobile.vpn

import android.app.Notification
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.net.VpnService
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.uacspoofer.mobile.R
import com.uacspoofer.mobile.ui.CountryFlagResources
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.EngineModeStore
import com.uacspoofer.mobile.engine.direct.DirectConnectionCoordinator
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.direct.DirectPhase
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.foxy.FoxyConnectionCoordinator
import com.uacspoofer.mobile.engine.foxy.FoxyPhase
import com.uacspoofer.mobile.engine.foxy.FoxyStatusStore
import com.uacspoofer.mobile.engine.foxy.FoxyTunRelayConfig
import com.uacspoofer.mobile.engine.tor.TorConnectionCoordinator
import com.uacspoofer.mobile.engine.tor.TorDaemon
import com.uacspoofer.mobile.engine.tor.TorEngineStore
import com.uacspoofer.mobile.engine.tor.TorPhase
import com.uacspoofer.mobile.engine.tor.TorTunRelayConfig
import com.uacspoofer.mobile.engine.tor.TorStatusStore
import com.uacspoofer.mobile.engine.pow.PowConnectionCoordinator
import com.uacspoofer.mobile.engine.pow.PowLiveExit
import com.uacspoofer.mobile.engine.pow.PowSocksConnectOnly
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.engine.pow.PowPhase
import com.uacspoofer.mobile.engine.pow.PowStatusStore
import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import com.uacspoofer.mobile.engine.pow.PowTun2Socks
import com.uacspoofer.mobile.engine.pow.PowTunRelayConfig
import com.uacspoofer.mobile.location.GpsSpoofRuntime
import com.uacspoofer.mobile.location.GpsSpoofTarget
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import com.uacspoofer.mobile.mci.MciConfig
import com.uacspoofer.mobile.mci.DomesticSocksSplit
import com.uacspoofer.mobile.mci.MciEdge
import com.uacspoofer.mobile.mci.MciXrayCore
import com.uacspoofer.mobile.auto.AutoBootstrapStore
import com.uacspoofer.mobile.auto.AutoConfigBootstrapper
import com.uacspoofer.mobile.auto.AutoRankedEntry
import com.uacspoofer.mobile.auto.AutoStage
import com.uacspoofer.mobile.auto.AutoStageState
import com.uacspoofer.mobile.profiles.CountryMetadata
import com.uacspoofer.mobile.profiles.DirectCompatProfileParser
import com.uacspoofer.mobile.profiles.ProfileStore
import com.uacspoofer.mobile.profiles.ProxyProfile
import com.uacspoofer.mobile.profiles.RouteTransferMeasurementMode
import com.uacspoofer.mobile.profiles.RouteTransferProbe
import com.uacspoofer.mobile.settings.AdvancedSettingsData
import com.uacspoofer.mobile.settings.AdvancedSettingsStore
import com.uacspoofer.mobile.settings.BatterySettingsStore
import com.uacspoofer.mobile.settings.TunBackend
import com.uacspoofer.mobile.settings.TunBackendStore
import com.uacspoofer.mobile.settings.NetworkGuardStore
import com.uacspoofer.mobile.settings.CONNECTION_MODE_PROXY
import com.uacspoofer.mobile.settings.CONNECTION_MODE_TUNNEL
import com.uacspoofer.mobile.ui.MainActivity
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class UacVpnService : VpnService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val generation = AtomicLong(0L)
    private val runtimeHealthSuccesses = AtomicLong(0L)
    private val batterySettings by lazy { BatterySettingsStore.get(this) }
    private val autoBootstrapper by lazy { AutoConfigBootstrapper(applicationContext) }
    @Volatile private var activeAutoUri: String? = null
    @Volatile private var connectJob: Job? = null
    @Volatile private var healthJob: Job? = null
    @Volatile private var statsJob: Job? = null
    @Volatile private var lastNotifiedCountry: String? = null
    @Volatile private var notificationTrafficJob: Job? = null
    @Volatile private var notificationTrafficToken = -1L
    @Volatile private var notificationTrafficLive = false
    private val notificationTrafficLock = Any()
    private val notificationTrafficMeter = NotificationTrafficMeter()
    @Volatile private var latencyJob: Job? = null
    @Volatile private var adaptiveLearningJob: Job? = null
    @Volatile private var networkWatchJob: Job? = null
    @Volatile private var routeProbeJob: Job? = null
    @Volatile private var activeRouteProbeId: String? = null
    @Volatile private var activeRouteProbeStartId: Int? = null
    @Volatile private var resourcesActive = false
    @Volatile private var activeEdge: MciEdge? = null
    @Volatile private var activeCandidate: AdaptiveCandidate? = null
    @Volatile private var activeFingerprint: NetworkFingerprint? = null
    @Volatile private var activeSignature: String? = null
    @Volatile private var activeConnectionMode = CONNECTION_MODE_TUNNEL
    @Volatile private var sessionTunBackend = TunBackend.HEV
    @Volatile private var activeEngine = EngineMode.XRAY_CF
    @Volatile private var aiRoutePlan: com.uacspoofer.mobile.ai.AiRoutePlan? = null
    @Volatile private var aiRouteJob: Job? = null
    @Volatile private var killSwitchFd: ParcelFileDescriptor? = null
    @Volatile private var autoReconnectAttempts = 0
    @Volatile private var autoReconnectJob: Job? = null
    @Volatile private var disconnectJob: Job? = null
    @Volatile private var disconnectInFlight = false
    @Volatile private var reconnectAfterDisconnect = false
    @Volatile private var closeTasksAfterDisconnect = false
    private val finishedStopToken = AtomicLong(-1L)
    private val aiRouteController by lazy { com.uacspoofer.mobile.ai.AiRouteController(this) }

    private lateinit var nativeTunEngine: XrayNativeTunEngine
    private lateinit var proxyCore: MciXrayCore
    private lateinit var connectivityProbe: VpnConnectivityProbe
    private lateinit var tunConnectivityProbe: VpnConnectivityProbe
    private lateinit var dnsProbe: SocksDnsProbe
    private lateinit var adaptiveProbe: AdaptiveConnectionProbe
    private lateinit var adaptiveProfileStore: AdaptiveProfileStore
    private lateinit var connectEdgePoolStore: ConnectEdgePoolStore
    private lateinit var adaptivePlanner: AdaptiveCandidatePlanner
    private lateinit var fingerprintResolver: NetworkFingerprintResolver
    private lateinit var advancedSettingsStore: AdvancedSettingsStore
    private lateinit var profileStore: ProfileStore
    private lateinit var latencyTester: com.uacspoofer.mobile.profiles.ProfileLatencyTester
    private lateinit var engineModeStore: EngineModeStore
    private lateinit var torEngineStore: TorEngineStore
    private lateinit var torCoordinator: TorConnectionCoordinator
    private lateinit var powEngineStore: PowEngineStore
    private lateinit var powCoordinator: PowConnectionCoordinator
    private lateinit var foxyCoordinator: FoxyConnectionCoordinator
    private lateinit var directCoordinator: DirectConnectionCoordinator
    private lateinit var networkGuardStore: NetworkGuardStore

    override fun onCreate() {
        super.onCreate()
        AppLogRepository.info(LogSource.SERVICE, "Connection service created")
        GpsSpoofRuntime.attach(this)
        createNotificationChannel()
        nativeTunEngine = XrayNativeTunEngine(this)
        proxyCore = MciXrayCore(this)
        connectivityProbe = VpnConnectivityProbe(::activeProbeStats)
        tunConnectivityProbe = VpnConnectivityProbe(::activeStats)
        dnsProbe = SocksDnsProbe()
        adaptiveProbe = AdaptiveConnectionProbe(connectivityProbe, tunConnectivityProbe, dnsProbe)
        adaptiveProfileStore = AdaptiveProfileStore(this)
        connectEdgePoolStore = ConnectEdgePoolStore(this)
        adaptivePlanner = AdaptiveCandidatePlanner(adaptiveProfileStore, connectEdgePoolStore)
        fingerprintResolver = NetworkFingerprintResolver(this)
        advancedSettingsStore = AdvancedSettingsStore(this)
        profileStore = ProfileStore(this)
        latencyTester = com.uacspoofer.mobile.profiles.ProfileLatencyTester(this)
        engineModeStore = EngineModeStore.get(this)
        torEngineStore = TorEngineStore.get(this)
        torCoordinator = TorConnectionCoordinator(
            service = this,
            daemon = TorDaemon(this),
            engineStore = torEngineStore,
            fingerprintResolver = fingerprintResolver,
        )
        powEngineStore = PowEngineStore.get(this)
        powCoordinator = PowConnectionCoordinator(this)
        powCoordinator.notificationSink = { connected ->
            runCatching { updateNotification(connected) }
        }
        foxyCoordinator = FoxyConnectionCoordinator(this)
        directCoordinator = DirectConnectionCoordinator(this)
        networkGuardStore = NetworkGuardStore.get(this)
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            screenOnReceiver,
            android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        TunPacketFilter.applyFlags(networkGuardStore.snapshot())
        serviceScope.launch {
            networkGuardStore.settings.collect { flags ->
                TunPacketFilter.applyFlags(flags)
            }
        }
        MonthlyTrafficStore.get(this)
        AutoConnectCoordinator.ensureWatching(this)
        serviceScope.launch {
            combine(
                ExitIpInfoRepository.get(this@UacVpnService).state,
                PowStatusStore.status,
                ConnectionStateStore.state,
            ) { _, _, connection ->
                if (connection == ConnectionState.CONNECTED) connectedCountry()?.countryCode else null
            }
                .distinctUntilChanged()
                .collect { code ->
                    if (ConnectionStateStore.state.value != ConnectionState.CONNECTED) {
                        lastNotifiedCountry = null
                        return@collect
                    }
                    if (code == lastNotifiedCountry) return@collect
                    lastNotifiedCountry = code
                    updateNotification(true)
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_TOGGLE -> requestPauseToggle()
            ACTION_DISCONNECT -> requestDisconnect()
            ACTION_CLOSE -> requestDisconnect(closeAppTasks = true)
            ACTION_SWITCH_PROFILE -> requestSwitchProfile()
            ACTION_APPLY_TOR_EXIT -> requestApplyTorExit()
            ACTION_APPLY_POW_EXIT -> requestApplyPowExit()
            ACTION_APPLY_FOXY_EXIT -> requestApplyFoxyExit()
            ACTION_APPLY_DIRECT_EXIT -> requestApplyDirectExit()
            ACTION_REFRESH_LATENCY -> requestLatencyRefresh()
            ACTION_ROUTE_MTU_PROBE -> requestRouteMtuProbe(intent.getStringExtra(EXTRA_ROUTE_PROBE_ID), startId)
            ACTION_CANCEL_ROUTE_MTU_PROBE -> cancelRouteMtuProbe(intent.getStringExtra(EXTRA_ROUTE_PROBE_ID), startId)
            ACTION_APPLY_NETWORK_GUARD -> applyNetworkGuard()
            ACTION_APPLY_DIRECT_WHITELIST -> requestApplyDirectWhitelist()
            ACTION_CONNECT, null -> requestConnect()
        }
        val guard = networkGuardStore.snapshot()
        return if (
            NetworkGuardPolicy.stayAliveOnSwipe(ConnectionStateStore.state.value) ||
            guard.killSwitch ||
            guard.autoConnect
        ) {
            Service.START_STICKY
        } else {
            Service.START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onRevoke() {
        requestDisconnect()
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (NetworkGuardPolicy.stayAliveOnSwipe(ConnectionStateStore.state.value)) {
            AppLogRepository.info(LogSource.SERVICE, "App task removed; keeping the connection")
            super.onTaskRemoved(rootIntent)
            return
        }
        AppLogRepository.info(LogSource.SERVICE, "App task removed; closing because the connection is idle")
        requestDisconnect()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        AppLogRepository.info(LogSource.SERVICE, "Connection service stopping")
        ConnectRescueStore.hide()
        generation.incrementAndGet()
        connectJob?.cancel()
        healthJob?.cancel()
        statsJob?.cancel()
        latencyJob?.cancel()
        adaptiveLearningJob?.cancel()
        networkWatchJob?.cancel()
        autoReconnectJob?.cancel()
        val interruptedRouteProbeId = activeRouteProbeId
        routeProbeJob?.cancel()
        runCatching { unregisterReceiver(screenOnReceiver) }
        stopNotificationTraffic(resetCounters = true)
        serviceScope.cancel()
        if (ConnectionStateStore.state.value != ConnectionState.ERROR) {
            ConnectionStateStore.markDisconnected()
        }
        Thread({
            runBlocking {
                runCatching { cleanupRoute() }
            }
        }, "uac-vpn-teardown").start()
        interruptedRouteProbeId?.let {
            RouteMtuProbeCoordinator.unregisterCancellation(it)
            RouteMtuProbeCoordinator.fail(it, CancellationException("VPN service stopped"))
        }
        activeRouteProbeId = null
        activeRouteProbeStartId = null
        routeProbeJob = null
        super.onDestroy()
    }

    private fun requestRouteMtuProbe(requestId: String?, startId: Int) {
        val id = requestId?.takeIf(String::isNotBlank)
        val request = id?.let(RouteMtuProbeCoordinator::request)
        if (id == null || request == null) {
            if (routeProbeJob?.isActive == true) {
                activeRouteProbeStartId = startId
            } else if (!resourcesActive && connectJob?.isActive != true) {
                finishIdleForegroundStart(startId)
            }
            return
        }
        if (resourcesActive || connectJob?.isActive == true) {
            RouteMtuProbeCoordinator.fail(id, RouteProbeBusyException("VPN service is already busy"))
            return
        }
        if (routeProbeJob?.isActive == true) {
            activeRouteProbeStartId = startId
            RouteMtuProbeCoordinator.fail(id, RouteProbeBusyException("VPN service is already busy"))
            return
        }
        if (ConnectionStateStore.state.value !in setOf(ConnectionState.DISCONNECTED, ConnectionState.ERROR)) {
            finishIdleForegroundStart(startId)
            RouteMtuProbeCoordinator.fail(id, RouteProbeBusyException("Disconnect before native MTU validation"))
            return
        }
        activeConnectionMode = CONNECTION_MODE_TUNNEL
        try {
            startForegroundNotification(connected = false)
        } catch (error: Throwable) {
            RouteMtuProbeCoordinator.fail(id, error)
            stopSelfResult(startId)
            return
        }
        activeRouteProbeId = id
        activeRouteProbeStartId = startId
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            var completedResult: RouteNativeMtuProbeResult? = null
            var completionError: Throwable? = null
            try {
                completedResult = lifecycleMutex.withLock { performRouteMtuProbe(request) }
            } catch (cancelled: CancellationException) {
                completionError = cancelled
            } catch (error: Throwable) {
                AppLogRepository.warning(LogSource.TUN, "Native Route Speed MTU probe failed", error)
                completionError = error
            } finally {
                val runningJob = coroutineContext[Job]
                withContext(NonCancellable) {
                    lifecycleMutex.withLock {
                        if (activeRouteProbeId == id) runCatching { nativeTunEngine.stop() }
                    }
                    val stopStartId = activeRouteProbeStartId ?: startId
                    if (activeRouteProbeId == id) {
                        activeRouteProbeId = null
                        activeRouteProbeStartId = null
                    }
                    if (routeProbeJob === runningJob) routeProbeJob = null
                    RouteMtuProbeCoordinator.unregisterCancellation(id)
                    val stopped = stopSelfResult(stopStartId)
                    if (stopped && connectJob?.isActive != true && !resourcesActive) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                    when (val error = completionError) {
                        is CancellationException -> RouteMtuProbeCoordinator.cancel(id)
                        null -> RouteMtuProbeCoordinator.complete(id, checkNotNull(completedResult))
                        else -> RouteMtuProbeCoordinator.fail(id, error)
                    }
                }
            }
        }
        routeProbeJob = job
        RouteMtuProbeCoordinator.registerCancellation(id) { job.cancel() }
        job.start()
    }

    private suspend fun performRouteMtuProbe(
        request: RouteNativeMtuProbeRequest,
    ): RouteNativeMtuProbeResult {
        val underlyingNetwork = checkNotNull(request.underlyingNetwork) {
            "Native MTU validation has no underlying network"
        }
        val currentNetwork = fingerprintResolver.captureAdaptiveContext()
        check(
            currentNetwork.fingerprint.exactStorageKey() == request.expectedNetworkKey &&
                currentNetwork.network?.networkHandle == underlyingNetwork.networkHandle,
        ) {
            "Network changed before native MTU validation"
        }
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        check(connectivityManager.getNetworkCapabilities(underlyingNetwork) != null) {
            "Underlying network disappeared before native MTU validation"
        }
        val existingVpnNetworks = vpnNetworks(connectivityManager).toSet()
        val candidate = request.candidate
        val settings = candidate.settings.copy(connectionMode = CONNECTION_MODE_TUNNEL).validated()
        nativeTunEngine.start(
            edge = candidate.edge,
            settings = settings,
            profile = request.profile,
            runtimeOptions = candidate.runtimeOptions.copy(quietLogging = true),
            backend = TunBackendStore(this).selected(),
        ) { establishRouteProbeTun(settings, underlyingNetwork) }
        val vpnNetwork = awaitRouteProbeNetwork(connectivityManager, existingVpnNetworks)
        delay(ROUTE_MTU_PROBE_WARMUP_MS)
        val before = nativeTunEngine.stats()
        val dns = dnsProbe.verifyOnNetwork(settings, vpnNetwork)
        val http = tunConnectivityProbe.verifyTunCandidate(vpnNetwork)
        val transfer = RouteTransferProbe().measure(
            measurementMode = RouteTransferMeasurementMode.NATIVE_TUN,
            network = vpnNetwork,
            config = request.transferConfig,
        )
        var after = nativeTunEngine.stats()
        repeat(2) {
            if (after.txBytes <= before.txBytes || after.rxBytes <= before.rxBytes) {
                delay(ROUTE_STATS_SETTLE_MS)
                after = nativeTunEngine.stats()
            }
        }
        val txDelta = (after.txBytes - before.txBytes).coerceAtLeast(0L)
        val rxDelta = (after.rxBytes - before.rxBytes).coerceAtLeast(0L)
        val transferAccepted = transfer.success
        val networkAfterProbe = fingerprintResolver.captureAdaptiveContext()
        val networkStable = networkAfterProbe.fingerprint.exactStorageKey() == request.expectedNetworkKey &&
            networkAfterProbe.network?.networkHandle == underlyingNetwork.networkHandle &&
            connectivityManager.getNetworkCapabilities(underlyingNetwork) != null
        val accepted = http.success && dns.success && transferAccepted && txDelta > 0L && rxDelta > 0L && networkStable
        val detail = buildString {
            append("nativeMtu=${settings.tunMtu}")
            append(" http=${http.succeededTargets}/${http.attemptedTargets}")
            append(" dns=${dns.answerCount}@${dns.latencyMs ?: -1}ms")
            append(" upload=${transfer.uploadBytes}@${transfer.uploadKbps}Kbps")
            append(" download=${transfer.downloadBytes}@${transfer.downloadKbps}Kbps")
            append(" txDelta=$txDelta rxDelta=$rxDelta networkStable=$networkStable accepted=$accepted")
            transfer.endpointFailure?.let { append(" endpoint=${it.kind}:${it.statusCode}") }
            transfer.candidateFailure?.let { append(" failure=[$it]") }
        }
        AppLogRepository.info(LogSource.TUN, "Route Speed native result candidate=${candidate.id} $detail")
        return RouteNativeMtuProbeResult(
            accepted = accepted,
            transfer = transfer,
            httpSucceeded = http.succeededTargets,
            httpAttempted = http.attemptedTargets,
            httpDetail = http.detail,
            dnsSucceeded = dns.success,
            dnsLatencyMs = dns.latencyMs.takeIf { dns.success },
            dnsAnswers = dns.answerCount,
            txDelta = txDelta,
            rxDelta = rxDelta,
            detail = detail,
        )
    }

    private fun establishRouteProbeTun(
        settings: AdvancedSettingsData,
        underlyingNetwork: Network,
    ): android.os.ParcelFileDescriptor? {
        return Builder()
            .setSession("UAC Route MTU Probe")
            .setBlocking(false)
            .setMtu(settings.tunMtu)
            .addAddress(settings.tunAddress, 32)
            .routeAroundPrivateLan(settings.tunRoute)
            .addDnsServer(settings.nativeDns)
            .addDisallowedApplication(packageName)
            .apply {
                setUnderlyingNetworks(arrayOf(underlyingNetwork))
                if (settings.ipv4Only) allowFamily(OsConstants.AF_INET)
            }
            .establish()
    }

    private suspend fun awaitRouteProbeNetwork(
        connectivityManager: ConnectivityManager,
        existingVpnNetworks: Set<Network>,
    ): Network {
        val deadline = SystemClock.elapsedRealtime() + ROUTE_VPN_NETWORK_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val available = vpnNetworks(connectivityManager)
            available.firstOrNull { it !in existingVpnNetworks }?.let { return it }
            delay(ROUTE_VPN_NETWORK_POLL_MS)
        }
        error("Android did not expose a new Route MTU VPN network")
    }

    private fun vpnNetworks(connectivityManager: ConnectivityManager): List<Network> =
        connectivityManager.allNetworks.filter { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }

    private fun finishIdleForegroundStart(startId: Int) {
        val foregroundStarted = runCatching { startForegroundNotification(connected = false) }.isSuccess
        val stopped = stopSelfResult(startId)
        if (foregroundStarted && stopped) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun cancelRouteMtuProbe(requestId: String?, startId: Int) {
        val id = requestId
        if (id == null || activeRouteProbeId != id) {
            if (!resourcesActive && connectJob?.isActive != true && routeProbeJob?.isActive != true) {
                stopSelfResult(startId)
            }
            return
        }
        activeRouteProbeStartId = startId
        routeProbeJob?.cancel()
    }

    private fun requestConnect() {
        VpnPauseStore.clear()
        PowSocksConnectOnly.setTrafficPaused(false)
        DomesticSocksSplit.setTrafficPaused(false)
        activeRouteProbeId?.let {
            routeProbeJob?.cancel()
        }
        if (disconnectInFlight) {
            reconnectAfterDisconnect = true
            runCatching { startForegroundNotification(connected = false) }
            AppLogRepository.info(LogSource.SERVICE, "Connect queued until the current disconnect finishes")
            return
        }
        if (resourcesActive || connectJob?.isActive == true) return
        val settings = advancedSettingsStore.snapshot()
        activeConnectionMode = settings.connectionMode
        activeEngine = engineModeStore.snapshot()
        sessionTunBackend = TunBackendStore(this).selected()
        if (!isProxyMode() && !activeEngine.isDirect) {
            AppLogRepository.info(LogSource.TUN, "[TUN] Selected backend: ${sessionTunBackend.label}")
        }
        ConnectRescueStore.hide()
        NetworkGuardStore.clearUserStopped()
        autoReconnectJob?.cancel()
        AppLogRepository.info(
            LogSource.SERVICE,
            "Connection requested engine=${activeEngine.id} mode=$activeConnectionMode",
        )
        if (activeEngine.isXray) {
            profileStore.clearActive()
        }
        ConnectionStateStore.markConnecting()
        try {
            startForegroundNotification(connected = false)
        } catch (error: Throwable) {
            Log.e(TAG, "foreground start failed", error)
            AppLogRepository.error(LogSource.SERVICE, "Foreground service start failed", error)
            ConnectionStateStore.markError()
            stopSelf()
            return
        }

        val token = generation.incrementAndGet()
        val job = serviceScope.launch {
            try {
                lifecycleMutex.withLock {
                    when {
                        activeEngine.isTor -> connectTorEngine(token, settings)
                        activeEngine.isPow -> connectPowEngine(token, settings)
                        activeEngine.isFoxy -> connectFoxyEngine(token, settings)
                        activeEngine.isDirect -> connectDirectEngine(token, settings)
                        else -> {
                            val profile = profileStore.selectedProfile()
                            connectXray(token, settings, profile)
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (activeEngine.isDirect && token != generation.get()) return@launch
                ConnectRescueStore.hide()
                if (
                    activeEngine.isTor &&
                    ConnectionStateStore.state.value != ConnectionState.CONNECTING
                ) {
                    TorStatusStore.reset()
                }
                if (
                    activeEngine.isPow &&
                    ConnectionStateStore.state.value != ConnectionState.CONNECTING
                ) {
                    PowStatusStore.reset()
                }
                if (activeEngine.isDirect && ConnectionStateStore.state.value != ConnectionState.CONNECTING) {
                    DirectStatusStore.reset()
                }
            } catch (error: Throwable) {
                if (activeEngine.isDirect && token != generation.get()) return@launch
                ConnectRescueStore.hide()
                if (error is TunBackendStartException) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(this@UacVpnService, error.message, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                if (activeEngine.isTor) {
                    TorStatusStore.update(TorPhase.FAILED, 0, error.message.orEmpty().ifBlank { "Tor connect failed" })
                }
                if (activeEngine.isPow) {
                    PowStatusStore.update(PowPhase.FAILED, 0, error.message.orEmpty().ifBlank { "UAC PoW connect failed" })
                }
                if (activeEngine.isDirect) {
                    DirectStatusStore.update(DirectPhase.FAILED, 0, error.message.orEmpty().ifBlank { "UAC Direct connect failed" })
                }
                Log.e(TAG, "connection worker failed", error)
                AppLogRepository.error(LogSource.SERVICE, "Connection worker failed", error)
                lifecycleMutex.withLock {
                    failClosedLocked(token)
                }
            }
        }
        connectJob = job
        job.invokeOnCompletion { if (connectJob === job) connectJob = null }
    }

    private fun requestPauseToggle() {
        if (ConnectionStateStore.state.value != ConnectionState.CONNECTED || !resourcesActive) {
            AppLogRepository.info(LogSource.SERVICE, "Pause ignored; not connected")
            return
        }
        val nowPaused = VpnPauseStore.toggle()
        AppLogRepository.info(LogSource.SERVICE, if (nowPaused) "Tunnel paused (direct)" else "Tunnel resumed")
        if (activeEngine.isFoxy) runCatching { foxyCoordinator.onPauseChanged(nowPaused) }
        serviceScope.launch {
            runCatching { applyPauseRouting(nowPaused) }
                .onFailure {
                    AppLogRepository.error(LogSource.SERVICE, "Pause apply failed; reverting", it)
                    VpnPauseStore.setPaused(!nowPaused)
                    PowSocksConnectOnly.setTrafficPaused(!nowPaused)
                    DomesticSocksSplit.setTrafficPaused(!nowPaused)
                }
            updateNotification(connected = true)
        }
    }

    private suspend fun applyPauseRouting(paused: Boolean) {
        PowSocksConnectOnly.setTrafficPaused(paused)
        DomesticSocksSplit.setTrafficPaused(paused)
        when {
            activeEngine.isPow || activeEngine.isTor -> {
                AppLogRepository.info(
                    LogSource.SERVICE,
                    if (paused) "Pause applied (PoW/Tor SOCKS direct-only)" else "Resume applied (PoW/Tor tunnel restored)",
                )
            }
            activeEngine.isFoxy -> {
                AppLogRepository.info(
                    LogSource.SERVICE,
                    if (paused) "Pause applied (Foxy relays go direct)" else "Resume applied (Foxy relays use the tunnel)",
                )
            }
            activeEngine.isDirect -> {
                val settings = advancedSettingsStore.snapshot()
                if (isProxyMode()) {
                    directCoordinator.reloadForPause(settings, proxyMode = true)
                } else {
                    directCoordinator.reloadKeepingTun(settings)
                }
                AppLogRepository.info(
                    LogSource.SERVICE,
                    "Direct config reloaded pause=$paused (default route plain/direct)",
                )
            }
            else -> {
                val edge = activeEdge
                val candidate = activeCandidate
                if (edge == null || candidate == null) {
                    error("Pause: missing active edge/candidate while connected")
                }
                val profile = profileStore.activeProfile() ?: profileStore.selectedProfile()
                if (isProxyMode()) {
                    proxyCore.start(edge, candidate.settings, profile, candidate.runtimeOptions)
                } else {
                    nativeTunEngine.reloadKeepingTun(
                        edge,
                        candidate.settings,
                        profile,
                        candidate.runtimeOptions,
                        aiRoute = aiRoutePlan,
                    )
                }
                AppLogRepository.info(
                    LogSource.SERVICE,
                    if (paused) "Xray reloaded: all traffic -> direct (pause)" else "Xray reloaded: tunnel routing restored",
                )
            }
        }
    }

    private fun requestApplyDirectWhitelist() {
        if (ConnectionStateStore.state.value != ConnectionState.CONNECTED || !resourcesActive) {
            AppLogRepository.info(LogSource.SERVICE, "Direct whitelist apply skipped; not connected")
            return
        }
        serviceScope.launch {
            runCatching { applyDirectWhitelistRouting() }
                .onFailure {
                    AppLogRepository.error(LogSource.SERVICE, "Direct whitelist apply failed", it)
                }
        }
    }

    private suspend fun applyDirectWhitelistRouting() {
        val hosts = com.uacspoofer.mobile.settings.DirectDomainWhitelist.snapshotOrEmpty()
        AppLogRepository.info(
            LogSource.SERVICE,
            "Applying direct whitelist (${hosts.size}): ${hosts.take(8).joinToString()}",
        )
        when {
            activeEngine.isPow || activeEngine.isTor -> {
                AppLogRepository.info(LogSource.SERVICE, "Whitelist live for PoW/Tor SOCKS (no reload)")
            }
            activeEngine.isDirect -> {
                val settings = advancedSettingsStore.snapshot()
                if (isProxyMode()) {
                    directCoordinator.reloadForPause(settings, proxyMode = true)
                } else {
                    directCoordinator.reloadKeepingTun(settings)
                }
            }
            else -> {
                val edge = activeEdge
                val candidate = activeCandidate
                if (edge == null || candidate == null) {
                    AppLogRepository.warning(LogSource.SERVICE, "Whitelist apply: missing edge/candidate")
                    return
                }
                val profile = profileStore.activeProfile() ?: profileStore.selectedProfile()
                if (isProxyMode()) {
                    proxyCore.start(edge, candidate.settings, profile, candidate.runtimeOptions)
                } else {
                    nativeTunEngine.reloadKeepingTun(
                        edge,
                        candidate.settings,
                        profile,
                        candidate.runtimeOptions,
                        aiRoute = aiRoutePlan,
                    )
                }
            }
        }
    }

    private fun requestDisconnect(closeAppTasks: Boolean = false) {
        VpnPauseStore.clear()
        PowSocksConnectOnly.setTrafficPaused(false)
        DomesticSocksSplit.setTrafficPaused(false)
        AppLogRepository.info(LogSource.SERVICE, "Disconnect requested")
        NetworkGuardStore.markUserStopped()
        autoReconnectJob?.cancel()
        ConnectRescueStore.hide()
        reconnectAfterDisconnect = false
        if (closeAppTasks) closeTasksAfterDisconnect = true
        if (disconnectInFlight && disconnectJob?.isActive == true) {
            AppLogRepository.info(LogSource.SERVICE, "Disconnect already in progress")
            if (activeEngine.isPow) runCatching { powCoordinator.signalStop() }
            return
        }
        activeRouteProbeId?.let {
            routeProbeJob?.cancel()
        }
        ConnectionStateStore.tryBeginDisconnect()
        val stopToken = generation.incrementAndGet()
        disconnectInFlight = true
        if (activeEngine.isPow) runCatching { powCoordinator.signalStop() }
        val pendingConnect = connectJob
        val pendingHealth = healthJob
        val pendingStats = statsJob
        val pendingLatency = latencyJob
        val pendingLearning = adaptiveLearningJob
        val pendingNetworkWatch = networkWatchJob
        val pendingRouteProbe = routeProbeJob
        val job = serviceScope.launch {
            try {
                pendingRouteProbe?.cancelAndJoin()
                pendingConnect?.cancelAndJoin()
                pendingHealth?.cancelAndJoin()
                pendingStats?.cancelAndJoin()
                pendingLatency?.cancelAndJoin()
                pendingLearning?.cancelAndJoin()
                pendingNetworkWatch?.cancelAndJoin()
                healthJob = null
                statsJob = null
                latencyJob = null
                adaptiveLearningJob = null
                networkWatchJob = null
                lifecycleMutex.withLock {
                    if (generation.get() == stopToken) {
                        cleanupRoute()
                        resourcesActive = false
                    }
                }
                AppLogRepository.info(LogSource.SERVICE, "Disconnected; connection resources released")
            } catch (cancelled: CancellationException) {
                AppLogRepository.info(LogSource.SERVICE, "Disconnect teardown interrupted")
            } catch (error: Throwable) {
                AppLogRepository.error(LogSource.SERVICE, "Disconnect teardown failed", error)
            } finally {
                withContext(NonCancellable) { finishDisconnect(stopToken, forced = false) }
            }
        }
        disconnectJob = job
        serviceScope.launch {
            delay(DISCONNECT_HARD_TIMEOUT_MS)
            if (job.isCompleted || finishedStopToken.get() == stopToken) return@launch
            AppLogRepository.warning(
                LogSource.SERVICE,
                "Disconnect did not finish in ${DISCONNECT_HARD_TIMEOUT_MS / 1000}s; forcing teardown",
            )
            forceTeardown(stopToken)
        }
    }

    private fun forceTeardown(stopToken: Long) {
        if (generation.get() != stopToken) return
        if (activeEngine.isPow) runCatching { powCoordinator.forceRelease() }
        connectJob?.cancel()
        connectJob = null
        healthJob?.cancel()
        statsJob?.cancel()
        latencyJob?.cancel()
        networkWatchJob?.cancel()
        adaptiveLearningJob?.cancel()
        runCatching { LanShareProxy.stop() }
        runCatching { TunPacketFilter.stop() }
        closeKillSwitchTun()
        NetworkGuardStore.setBlocking(false)
        finishDisconnect(stopToken, forced = true)
    }

    private fun finishDisconnect(stopToken: Long, forced: Boolean) {
        if (finishedStopToken.getAndSet(stopToken) == stopToken) return
        disconnectInFlight = false
        if (generation.get() != stopToken) {
            return
        }
        resourcesActive = false
        ConnectionStateStore.markDisconnected()
        if (forced) {
            AppLogRepository.warning(LogSource.SERVICE, "Disconnected (forced after timeout)")
        }
        if (reconnectAfterDisconnect) {
            reconnectAfterDisconnect = false
            closeTasksAfterDisconnect = false
            AppLogRepository.info(LogSource.SERVICE, "Running the connect that was queued during disconnect")
            requestConnect()
            return
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (closeTasksAfterDisconnect) {
            closeTasksAfterDisconnect = false
            runCatching { finishAppTasks() }
        }
        stopSelf()
    }

    private fun finishAppTasks() {
        getSystemService(ActivityManager::class.java).appTasks.forEach { task ->
            runCatching { task.finishAndRemoveTask() }
        }
    }

    private fun requestSwitchProfile() {
        if (engineModeStore.snapshot().isTor || engineModeStore.snapshot().isPow) {
            AppLogRepository.info(LogSource.SERVICE, "Profile switch ignored while a dedicated engine is selected")
            return
        }
        val selected = profileStore.selectedProfile()
        val active = profileStore.activeProfile()
        if (active?.id == selected.id) {
            AppLogRepository.info(LogSource.SERVICE, "Profile switch skipped; ${selected.name} is already active")
            return
        }
        if (ConnectionStateStore.state.value != ConnectionState.CONNECTED || !resourcesActive) {
            AppLogRepository.info(LogSource.SERVICE, "Profile switch deferred; ${selected.name} is selected for the next connection")
            return
        }

        AppLogRepository.info(LogSource.SERVICE, "Switching active profile to ${selected.name}")
        val token = generation.incrementAndGet()
        ConnectionStateStore.markConnecting()
        runCatching { updateNotification(connected = false) }

        val pendingHealth = healthJob
        val pendingStats = statsJob
        val pendingLatency = latencyJob
        val pendingLearning = adaptiveLearningJob
        val pendingNetworkWatch = networkWatchJob
        val job = serviceScope.launch {
            try {
                pendingHealth?.cancelAndJoin()
                pendingStats?.cancelAndJoin()
                pendingLatency?.cancelAndJoin()
                pendingLearning?.cancelAndJoin()
                pendingNetworkWatch?.cancelAndJoin()
                healthJob = null
                statsJob = null
                latencyJob = null
                adaptiveLearningJob = null
                networkWatchJob = null
                lifecycleMutex.withLock {
                    cleanupRoute(holdVpn = true)
                    resourcesActive = false
                    profileStore.clearActive()
                    val settings = advancedSettingsStore.snapshot()
                    val latestSelection = profileStore.selectedProfile()
                    AppLogRepository.info(LogSource.SERVICE, "Reconnecting with ${latestSelection.name}")
                    connectXray(token, settings, latestSelection)
                }
            } catch (_: CancellationException) {
            } catch (error: Throwable) {
                Log.e(TAG, "profile switch failed", error)
                AppLogRepository.error(LogSource.SERVICE, "Profile switch failed", error)
                lifecycleMutex.withLock {
                    failClosedLocked(token)
                }
            }
        }
        connectJob = job
        job.invokeOnCompletion { if (connectJob === job) connectJob = null }
    }

    private fun requestApplyTorExit() {
        if (!engineModeStore.snapshot().isTor) return
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.CONNECTED && state != ConnectionState.CONNECTING) {
            AppLogRepository.info(LogSource.TOR, "Exit country saved for the next Tor connection")
            return
        }
        val raw = torEngineStore.snapshot()
        val torSettings = if (raw.validated().exitCountryCode.isNotEmpty() && !raw.exitStrict) {
            raw.copy(exitStrict = true).validated().also { torEngineStore.save(it) }
        } else {
            raw
        }
        val country = torSettings.validated().exitCountryCode.ifBlank { if (torSettings.fastExit) "fast" else "auto" }
        if (state == ConnectionState.CONNECTED && torCoordinator.isDaemonRunning()) {
            serviceScope.launch {
                runCatching { torCoordinator.applyExitCountry(torSettings) }
                    .onFailure { AppLogRepository.error(LogSource.TOR, "Live ExitNodes={$country} failed", it) }
            }
            return
        }
        AppLogRepository.info(LogSource.TOR, "Reconnecting Tor engine for ExitNodes={$country}")
        ConnectRescueStore.hide()
        activeEngine = EngineMode.TOR_WEBTUNNEL
        val token = generation.incrementAndGet()
        ConnectionStateStore.markConnecting()
        TorStatusStore.update(TorPhase.STARTING, 0, "Reconnecting for ExitNodes={$country}")
        runCatching { updateNotification(connected = false) }

        val pendingConnect = connectJob
        val pendingHealth = healthJob
        val pendingStats = statsJob
        val pendingLatency = latencyJob
        val pendingLearning = adaptiveLearningJob
        val pendingNetworkWatch = networkWatchJob
        val pendingRouteProbe = routeProbeJob
        val job = serviceScope.launch {
            try {
                pendingRouteProbe?.cancelAndJoin()
                pendingConnect?.cancelAndJoin()
                pendingHealth?.cancelAndJoin()
                pendingStats?.cancelAndJoin()
                pendingLatency?.cancelAndJoin()
                pendingLearning?.cancelAndJoin()
                pendingNetworkWatch?.cancelAndJoin()
                healthJob = null
                statsJob = null
                latencyJob = null
                adaptiveLearningJob = null
                networkWatchJob = null
                routeProbeJob = null
                if (token != generation.get()) return@launch
                lifecycleMutex.withLock {
                    if (token != generation.get()) return@withLock
                    cleanupRoute(holdVpn = true)
                    resourcesActive = false
                    TorStatusStore.update(
                        TorPhase.STARTING,
                        0,
                        "Reconnecting for ExitNodes={$country}",
                    )
                    AppLogRepository.info(LogSource.TOR, "Starting Tor connect cycle for ExitNodes={$country}")
                    connectTorEngine(token, advancedSettingsStore.snapshot())
                }
            } catch (_: CancellationException) {
                ConnectRescueStore.hide()
            } catch (error: Throwable) {
                ConnectRescueStore.hide()
                TorStatusStore.update(
                    TorPhase.FAILED,
                    0,
                    error.message.orEmpty().ifBlank { "Tor reconnect failed" },
                )
                Log.e(TAG, "Tor exit country reconnect failed", error)
                AppLogRepository.error(LogSource.TOR, "Tor exit country reconnect failed", error)
                lifecycleMutex.withLock {
                    failClosedLocked(token)
                }
            }
        }
        connectJob = job
        job.invokeOnCompletion { if (connectJob === job) connectJob = null }
    }

    private fun requestLatencyRefresh() {
        if (
            ConnectionStateStore.state.value != ConnectionState.CONNECTED ||
            !resourcesActive
        ) {
            return
        }

        latencyJob?.cancel()
        ConnectionMetricsStore.beginLatencyMeasurement()
        val job = serviceScope.launch {
            try {
                LivePing.awaitChipSlot(this@UacVpnService) {
                    resourcesActive &&
                        ConnectionStateStore.state.value == ConnectionState.CONNECTED
                }
                if (!resourcesActive) return@launch
                val sample = runCatching { LivePing.measure(this@UacVpnService) }.getOrNull()
                if (sample != null) ConnectionMetricsStore.publishLivePing(sample)
                else ConnectionMetricsStore.finishLatencyMeasurement()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLogRepository.warning(LogSource.SERVICE, "Latency sampling failed", error)
                ConnectionMetricsStore.finishLatencyMeasurement()
            }
        }
        latencyJob = job
        job.invokeOnCompletion { if (latencyJob === job) latencyJob = null }
    }

    private suspend fun connectXray(
        token: Long,
        settings: AdvancedSettingsData,
        profile: ProxyProfile,
        recovering: Boolean = false,
    ) {
        if (!profile.isAuto) {
            AutoBootstrapStore.reset()
            activeAutoUri = null
            com.uacspoofer.mobile.auto.XrayLiveFlow.beginManual(profile.name)
            com.uacspoofer.mobile.auto.XrayLiveFlow.start(com.uacspoofer.mobile.auto.XrayFlowStageId.CONNECT, profile.name)
            connectRoutes(token, settings, profile)
            return
        }
        connectAuto(token, settings, recovering)
    }

    private var autoSpeedJob: kotlinx.coroutines.Job? = null

    private fun scheduleAutoSpeedRanking(
        token: Long,
        snapshot: UnderlyingNetworkSnapshot,
        settings: AdvancedSettingsData,
        systemDns: List<java.net.InetAddress>,
    ) {
        autoSpeedJob?.cancel()
        val power = getSystemService(PowerManager::class.java)
        fun wanted() = token == generation.get() && power?.isInteractive != false
        autoSpeedJob = serviceScope.launch {
            delay(AUTO_SPEED_DELAY_MS)
            if (!wanted()) return@launch
            com.uacspoofer.mobile.auto.XrayLiveFlow.start(com.uacspoofer.mobile.auto.XrayFlowStageId.SPEED_RANK, "دانلود ۲۵۶KB از کانفیگ‌های برتر")
            val self = coroutineContext[Job]
            val watcher = launch {
                while (wanted()) delay(1_000)
                self?.cancel()
            }
            try {
                runCatching { autoBootstrapper.measureSpeeds(snapshot, settings, systemDns, ::wanted) }
            } finally {
                watcher.cancel()
                com.uacspoofer.mobile.auto.XrayLiveFlow.done(com.uacspoofer.mobile.auto.XrayFlowStageId.SPEED_RANK)
            }
        }
    }

    private suspend fun connectAuto(token: Long, settings: AdvancedSettingsData, recovering: Boolean) {
        AutoBootstrapStore.begin()
        com.uacspoofer.mobile.auto.XrayLiveFlow.reset()
        if (recovering) com.uacspoofer.mobile.auto.XrayLiveFlow.branch("پایش سلامت", "کانفیگ فعلی جواب نداد", "۳ کانفیگ بعدی")
        val snapshot = fingerprintResolver.captureAdaptiveContext()
        val systemDns = runCatching {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            snapshot.network?.let { cm?.getLinkProperties(it)?.dnsServers }.orEmpty()
                .filterIsInstance<java.net.Inet4Address>()
        }.getOrDefault(emptyList())
        val failedUri = activeAutoUri.takeIf { recovering }
        activeAutoUri = null
        if (failedUri != null) {
            autoBootstrapper.recordFailure(snapshot, failedUri)
            AppLogRepository.warning(LogSource.ADAPTIVE, "AUTO config failed health check; trying the next cached configs")
        }

        suspend fun tryEntries(uris: List<String>): Boolean {
            for (uri in uris) {
                coroutineContext.ensureActive()
                if (token != generation.get()) throw CancellationException("stale connect generation")
                val candidate = autoBootstrapper.profileFor(uri, snapshot, systemDns) ?: continue
                AutoBootstrapStore.stage(AutoStage.CONNECT, AutoStageState.RUNNING, candidate.name.removePrefix("Auto · "))
                com.uacspoofer.mobile.auto.XrayLiveFlow.start(com.uacspoofer.mobile.auto.XrayFlowStageId.CONNECT, candidate.name.removePrefix("Auto · "))
                AppLogRepository.info(LogSource.ADAPTIVE, "AUTO connecting with ${candidate.name}")
                if (connectRoutes(token, settings, candidate, failClosed = false, allowRescue = false)) {
                    activeAutoUri = uri
                    autoBootstrapper.recordSuccess(snapshot, uri)
                    AutoBootstrapStore.stage(AutoStage.CONNECT, AutoStageState.DONE)
                    scheduleAutoSpeedRanking(token, snapshot, settings, systemDns)
                    return true
                }
                autoBootstrapper.recordFailure(snapshot, uri)
                com.uacspoofer.mobile.auto.XrayLiveFlow.branch("اتصال", candidate.name.removePrefix("Auto · "), "کانفیگ بعدی")
            }
            return false
        }

        val cached = autoBootstrapper.healthy(snapshot).map(AutoRankedEntry::uri).filter { it != failedUri }
        if (cached.isNotEmpty()) {
            AppLogRepository.info(LogSource.ADAPTIVE, "AUTO using ${cached.size} cached configs for this network")
            listOf(AutoStage.OPERATOR, AutoStage.LIST, AutoStage.CLEAN_IP, AutoStage.TEST).forEach {
                AutoBootstrapStore.stage(it, AutoStageState.SKIPPED)
            }
            com.uacspoofer.mobile.auto.XrayLiveFlow.AUTO_STAGES.forEach {
                com.uacspoofer.mobile.auto.XrayLiveFlow.skip(it, "از رتبه‌بندی ذخیره‌شده‌ی این شبکه (${cached.size})")
            }
            if (tryEntries(cached.take(AUTO_FAILOVER_TRIES))) return
            AppLogRepository.warning(LogSource.ADAPTIVE, "AUTO cached configs failed; re-bootstrapping")
            AutoBootstrapStore.begin()
            com.uacspoofer.mobile.auto.XrayLiveFlow.branch("کانفیگ‌های ذخیره‌شده", "هیچ‌کدام وصل نشد", "جستجوی تازه")
        }

        cleanupRoute(holdVpn = true)
        val ranked = autoBootstrapper.bootstrap(snapshot, settings, systemDns)
            .map(AutoRankedEntry::uri)
            .filter { it != failedUri }
        if (ranked.isNotEmpty() && tryEntries(ranked.take(AUTO_FAILOVER_TRIES))) return
        if (AutoBootstrapStore.snapshot.value.error.isBlank()) {
            AutoBootstrapStore.fail("اتصال به کانفیگ‌های تست‌شده ناموفق بود؛ دوباره تلاش کنید یا کانفیگ خودتان را وارد کنید")
        }
        AppLogRepository.error(LogSource.SERVICE, "AUTO found no working config for this network")
        failClosedLocked(token)
    }

    private suspend fun connectRoutes(
        token: Long,
        settings: AdvancedSettingsData,
        profile: ProxyProfile,
        failClosed: Boolean = true,
        allowRescue: Boolean = true,
    ): Boolean {
        activeConnectionMode = settings.connectionMode
        var lastFailure: Throwable? = null
        var bestReport: AdaptiveProbeReport? = null
        val networkContext = fingerprintResolver.captureAdaptiveContext()
        val fingerprint = networkContext.fingerprint
        val signature = adaptivePlanner.signature(settings, profile)
        val savedChampionId = adaptiveProfileStore.savedRoute(fingerprint, profile, signature)?.id
        val savedBackupId = adaptiveProfileStore.savedBackupRoute(fingerprint, profile, signature)?.id
        val learnedWinnerId = adaptiveProfileStore.winner(fingerprint, profile, signature)
        fun routeSource(candidate: AdaptiveCandidate): String = when (candidate.id) {
            savedChampionId -> "SAVED_CHAMPION"
            savedBackupId -> "SAVED_BACKUP"
            AdaptiveCandidatePlanner.CONNECT_LAST_GOOD_ID -> "CONNECT_LAST_GOOD"
            learnedWinnerId -> "LEARNED_WINNER"
            else -> "ADAPTIVE_FALLBACK"
        }
        fun persistWorkingPool(pool: ConnectPoolSelection, candidate: AdaptiveCandidate) {
            val workingEdge = candidate.edge.takeIf(::persistableConnectEdge)
            if (workingEdge != null) {
                connectEdgePoolStore.saveChampion(fingerprint, profile.id, workingEdge)
            }
            val usedPoolEdge = pool.edges.any { edge ->
                canonicalEndpointKey(edge.address, edge.port) ==
                    canonicalEndpointKey(candidate.edge.address, candidate.edge.port)
            }
            val poolToSave = poolWithChampionFirst(
                pool = if (usedPoolEdge) pool.edges else emptyList(),
                champion = workingEdge,
            )
            if (poolToSave.isEmpty()) return
            connectEdgePoolStore.save(fingerprint, profile.id, poolToSave)
            AppLogRepository.info(
                LogSource.ADAPTIVE,
                "Saved connect edge pool profile=${profile.id} operator=${fingerprint.learningKey()} " +
                    "source=${pool.source} champion=${workingEdge?.let { "${it.address}:${it.port}" } ?: "none"} " +
                    "edges=${poolToSave.joinToString { "${it.address}:${it.port}" }}",
            )
        }
        suspend fun tryCandidateBatch(
            candidates: List<AdaptiveCandidate>,
            pool: ConnectPoolSelection,
            rescueGeneration: Long = 0L,
            progressOffset: Int = 0,
        ): Boolean {
            val progressTotal = progressOffset + candidates.size
            for ((index, candidate) in candidates.withIndex()) {
                coroutineContext.ensureActive()
                if (token != generation.get()) throw CancellationException("stale connect generation")
                ConnectionStateStore.updateConnectRouteProgress(progressOffset + index + 1, progressTotal)
                try {
                    cleanupRoute(holdVpn = true)
                    val edge = candidate.edge
                    if (rescueGeneration != 0L) {
                        ConnectRescueStore.update(rescueGeneration) { current ->
                            current.copy(
                                phase = ConnectRescuePhase.RETRYING,
                                retryIndex = index + 1,
                                retryTotal = candidates.size,
                                currentTarget = "${edge.address}:${edge.port}",
                                foundCount = pool.edges.size,
                            )
                        }
                    }
                    val candidateSettings = candidate.settings
                    val source = routeSource(candidate)
                    val routeAttempt =
                        "ROUTE TRY source=$source position=${index + 1}/${candidates.size} " +
                            "id=${candidate.id} label=${candidate.label} edge=${edge.address}:${edge.port} " +
                            "resolver=${AdaptiveDnsResolvers.idFor(candidate.settings.dnsResolverUrl)}"
                    when (source) {
                        "SAVED_CHAMPION", "LEARNED_WINNER", "CONNECT_LAST_GOOD" ->
                            AppLogRepository.success(LogSource.ADAPTIVE, routeAttempt)
                        "SAVED_BACKUP" ->
                            AppLogRepository.warning(LogSource.ADAPTIVE, routeAttempt)
                        else -> AppLogRepository.info(LogSource.ADAPTIVE, routeAttempt)
                    }
                    Log.i(TAG, "starting adaptive candidate ${candidate.id} ${edge.role}=${edge.address}:${edge.port}")
                    AppLogRepository.info(
                        LogSource.ADAPTIVE,
                        "Candidate ${index + 1}/${candidates.size} start ${candidate.summary()}",
                    )
                    activeConnectionMode = candidateSettings.connectionMode
                    if (isProxyMode()) {
                        val timing = proxyCore.start(edge, candidateSettings, profile, candidate.runtimeOptions)
                        AppLogRepository.info(
                            LogSource.PROXY,
                            "Local SOCKS5 ready ${candidateSettings.socksAddress}:${candidateSettings.socksPort} " +
                                "config=${timing.configPrepareMs}ms core=${timing.coreStartupMs}ms ready=${timing.proxyReadyMs}ms",
                        )
                    } else {
                        aiRoutePlan = runCatching { aiRouteController.planFor(profile, edge) }.getOrNull()
                        nativeTunEngine.start(
                            edge = edge,
                            settings = candidateSettings,
                            profile = profile,
                            runtimeOptions = candidate.runtimeOptions,
                            aiRoute = aiRoutePlan,
                            backend = sessionTunBackend,
                        ) { establishTun(candidateSettings) }
                    }
                    delay(ADAPTIVE_PROBE_WARMUP_MS)
                    val report = adaptiveProbe.verify(candidate)
                    if (bestReport == null || report.score > bestReport!!.score) bestReport = report
                    AppLogRepository.info(LogSource.ADAPTIVE, "Candidate ${candidate.id} result ${report.detail()}")
                    check(report.accepted) { report.detail() }
                    coroutineContext.ensureActive()
                    if (token != generation.get()) throw CancellationException("stale connect generation")

                    resourcesActive = true
                    runtimeHealthSuccesses.set(0L)
                    activeEdge = edge
                    activeCandidate = candidate
                    activeFingerprint = fingerprint
                    activeSignature = signature
                    profileStore.markActive(
                        profile.id,
                        com.uacspoofer.mobile.profiles.ProfileEndpoint(edge.address, edge.port),
                    )
                    if (!ConnectionStateStore.markConnected()) {
                        cleanupRoute()
                        resourcesActive = false
                        return true
                    }
                    persistWorkingPool(pool, candidate)
                    if (activeEngine.isXray) publishXrayConnected(profile, candidate, candidateSettings)
                    startAiRouteMaintenance(candidateSettings)
                    if (rescueGeneration != 0L) {
                        ConnectRescueStore.update(rescueGeneration) { current ->
                            current.copy(
                                phase = ConnectRescuePhase.SUCCEEDED,
                                retryIndex = index + 1,
                                retryTotal = candidates.size,
                                currentTarget = "${edge.address}:${edge.port}",
                                foundCount = pool.edges.size.coerceAtLeast(1),
                            )
                        }
                    }
                    adaptiveProfileStore.recordWinner(
                        network = fingerprint,
                        profile = profile,
                        signature = signature,
                        candidate = candidate,
                        score = report.score,
                    )
                    AppLogRepository.info(
                        LogSource.ADAPTIVE,
                        "Stored probe winner ${candidate.id} fingerprint=${fingerprint.key} " +
                            "cohort=${fingerprint.learningKey()} score=${report.score}",
                    )
                    Log.i(TAG, "adaptive connectivity gate passed on ${candidate.id}: ${report.detail()}")
                    AppLogRepository.info(
                        LogSource.SERVICE,
                        "Connected with ${candidate.label}: score=${report.score}, ${report.http.detail}",
                    )
                    AppLogRepository.success(
                        LogSource.ADAPTIVE,
                        "ROUTE ACTIVE source=${routeSource(candidate)} id=${candidate.id} " +
                            "label=${candidate.label} score=${report.score} edge=${edge.address}:${edge.port}",
                    )
                    runCatching { updateNotification(connected = true) }
                        .onFailure { Log.w(TAG, "connected notification update failed", it) }
                    startHealthMonitor(token)
                    startStatsMonitor(token)
                    startAdaptiveLearningMonitor(token, candidate, fingerprint, profile, signature, report.score)
                    startNetworkWatch(token, fingerprint)
                    onSessionUp()
                    return true
                } catch (cancelled: CancellationException) {
                    cleanupRoute()
                    resourcesActive = false
                    throw cancelled
                } catch (error: Throwable) {
                    if (error is TunBackendStartException) throw error
                    lastFailure = error
                    adaptiveProfileStore.recordFailure(fingerprint, profile, signature, candidate.id)
                    Log.w(TAG, "adaptive candidate ${candidate.id} failed", error)
                    AppLogRepository.warning(LogSource.ADAPTIVE, "Candidate ${candidate.id} rejected", error)
                    cleanupRoute(holdVpn = true)
                    resourcesActive = false
                    if (index + 1 < candidates.size) {
                        val next = candidates[index + 1]
                        val reason = error.message
                            ?.substringBefore('\n')
                            ?.take(220)
                            ?.ifBlank { error.javaClass.simpleName }
                            ?: error.javaClass.simpleName
                        AppLogRepository.warning(
                            LogSource.ADAPTIVE,
                            "ROUTE SWITCH from=${routeSource(candidate)}:${candidate.id} " +
                                "to=${routeSource(next)}:${next.id} reason=[$reason]",
                        )
                        val settleDelayMs = candidateRouteSettleDelayMs(fingerprint.transport)
                        delay(settleDelayMs)
                        AppLogRepository.debug(
                            LogSource.ADAPTIVE,
                            "Underlying ${fingerprint.transport} route settled for ${settleDelayMs}ms " +
                                "before candidate ${index + 2}/${candidates.size}",
                        )
                    }
                }
            }
            return false
        }

        AppLogRepository.info(LogSource.SERVICE, "Selected ${profile.protocol.name} profile: ${profile.name}")
        AppLogRepository.info(LogSource.ADAPTIVE, "Session=$token network fingerprint ${fingerprint.summary()}")
        AppLogRepository.debug(
            LogSource.ADAPTIVE,
            "ROUTE COLOR LEGEND green=SAVED/ACTIVE amber=BACKUP/SWITCH blue=ADAPTIVE red=FAILED",
        )
        if (savedChampionId != null) {
            AppLogRepository.success(
                LogSource.ADAPTIVE,
                "ROUTE SAVED_CHAMPION ready id=$savedChampionId fingerprint=${fingerprint.learningKey()}",
            )
        }
        if (savedBackupId != null) {
            AppLogRepository.warning(
                LogSource.ADAPTIVE,
                "ROUTE SAVED_BACKUP ready id=$savedBackupId fingerprint=${fingerprint.learningKey()}",
            )
        }
        val plan = adaptivePlanner.connectPlan(settings, fingerprint, profile)
        AppLogRepository.info(
            LogSource.ADAPTIVE,
            "Connect edge pool source=${plan.pool.source} profile=${profile.id} " +
                "operator=${fingerprint.learningKey()} " +
                "edges=${plan.pool.edges.joinToString { "${it.address}:${it.port}" }.ifEmpty { "hardcoded-default" }}",
        )
        AppLogRepository.info(
            LogSource.ADAPTIVE,
            "Planner signature=$signature candidates=${plan.candidates.joinToString(",") { it.id }}",
        )
        if (tryCandidateBatch(plan.candidates, plan.pool)) return true

        val pinnedIdentity = if (profile.usesAdvancedSettingsIdentity()) {
            null
        } else {
            DirectCompatProfileParser.parse(profile)?.identity
        }
        if (pinnedIdentity?.pinnedToOwnAddress == true) {
            AppLogRepository.warning(
                LogSource.ADAPTIVE,
                "ECH/REALITY profile failed on its own address; clean-IP rescue skipped (it would break the handshake)",
            )
            Log.e(TAG, "pinned-address profile failed", lastFailure)
            AppLogRepository.error(
                LogSource.SERVICE,
                "All adaptive candidates failed; best=${bestReport?.detail() ?: "none"}",
                lastFailure,
            )
            if (failClosed) failClosedLocked(token)
            return false
        }
        if (!allowRescue) {
            AppLogRepository.warning(LogSource.ADAPTIVE, "Candidates for ${profile.name} failed; rescue skipped")
            if (failClosed) failClosedLocked(token)
            return false
        }

        AppLogRepository.info(
            LogSource.ADAPTIVE,
            "Connect edge pool exhausted; searching for clean Cloudflare IPs",
        )
        val rescueGeneration = ConnectRescueStore.begin()
        if (activeEngine.isXray) {
            com.uacspoofer.mobile.auto.XrayLiveFlow.branch("همه مسیرها", "هیچ کاندیدی وصل نشد", "نجات با IP تمیز")
            com.uacspoofer.mobile.auto.XrayLiveFlow.start(com.uacspoofer.mobile.auto.XrayFlowStageId.RESCUE, "جستجوی IP تمیز Cloudflare")
        }
        val rescuedEdges = latencyTester.discoverConnectEdgePool(
            settings = settings,
            profile = profile,
            networkContext = networkContext,
            profileSignature = signature,
            rescueGeneration = rescueGeneration,
        )
        val triedEndpoints = plan.candidates
            .filter { it.id != AdaptiveCandidatePlanner.MCI_DIRECT_COMPAT_ID }
            .map { canonicalEndpointKey(it.edge.address, it.edge.port) }
            .toSet()
        val freshEdges = rescuedEdges.filter { edge ->
            canonicalEndpointKey(edge.address, edge.port) !in triedEndpoints
        }
        if (freshEdges.isNotEmpty()) {
            val rescuePlan = adaptivePlanner.connectPlan(
                base = settings,
                network = fingerprint,
                profile = profile,
                poolOverride = freshEdges,
                includeSavedRoutes = false,
            )
            AppLogRepository.info(
                LogSource.ADAPTIVE,
                "Connect rescue retry edges=${freshEdges.joinToString { "${it.address}:${it.port}" }} " +
                    "candidates=${rescuePlan.candidates.joinToString(",") { it.id }}",
            )
            if (tryCandidateBatch(
                    rescuePlan.candidates,
                    rescuePlan.pool,
                    rescueGeneration,
                    progressOffset = plan.candidates.size,
                )
            ) return true
        } else {
            AppLogRepository.warning(
                LogSource.ADAPTIVE,
                "Connect rescue found no new Cloudflare edges after the exhausted pool",
            )
        }
        ConnectRescueStore.update(rescueGeneration) { current ->
            current.copy(phase = ConnectRescuePhase.FAILED, foundCount = freshEdges.size)
        }

        Log.e(TAG, "all adaptive candidates failed", lastFailure)
        AppLogRepository.error(
            LogSource.SERVICE,
            "All adaptive candidates failed; best=${bestReport?.detail() ?: "none"}",
            lastFailure,
        )
        if (failClosed) failClosedLocked(token)
        return false
    }

    private suspend fun connectTorEngine(token: Long, settings: AdvancedSettingsData) {
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        torCoordinator.connect(settings, sessionTunBackend) { candidateSettings ->
            establishTun(candidateSettings)
        }
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        resourcesActive = true
        if (!ConnectionStateStore.markConnected()) {
            cleanupRoute()
            resourcesActive = false
            return
        }
        runCatching { updateNotification(connected = true) }
            .onFailure { Log.w(TAG, "connected notification update failed", it) }
        if (!isProxyMode()) startStatsMonitor(token)
        startHealthMonitor(token)
        onSessionUp()
        AppLogRepository.success(LogSource.TOR, "Tor / WebTunnel engine is active")
    }

    private suspend fun connectPowEngine(token: Long, settings: AdvancedSettingsData) {
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        activeEngine = EngineMode.UAC_POW
        powCoordinator.connect(settings, sessionTunBackend) { address, mtu ->
            establishPowTun(address, mtu)
        }
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        resourcesActive = true
        if (!ConnectionStateStore.markConnected()) {
            cleanupRoute()
            resourcesActive = false
            return
        }
        runCatching { updateNotification(connected = true) }
            .onFailure { Log.w(TAG, "connected notification update failed", it) }
        if (!isProxyMode()) startStatsMonitor(token)
        startHealthMonitor(token)
        onSessionUp()
        AppLogRepository.success(LogSource.POW, "UAC PoW engine is active")
    }

    private suspend fun connectFoxyEngine(token: Long, settings: AdvancedSettingsData) {
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        activeEngine = EngineMode.UAC_FOXY
        foxyCoordinator.connect(settings, sessionTunBackend) { backendSettings ->
            establishFoxyTun(backendSettings)
        }
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        resourcesActive = true
        if (!ConnectionStateStore.markConnected()) {
            cleanupRoute()
            resourcesActive = false
            return
        }
        runCatching { updateNotification(connected = true) }
            .onFailure { Log.w(TAG, "connected notification update failed", it) }
        if (!isProxyMode()) startStatsMonitor(token)
        startHealthMonitor(token)
        onSessionUp()
        AppLogRepository.success(LogSource.APP, "Foxy engine is active")
    }

    private fun establishFoxyTun(settings: AdvancedSettingsData): ParcelFileDescriptor? =
        establishTun(settings, dnsOverride = FoxyTunRelayConfig.MAP_DNS)

    private suspend fun connectDirectEngine(token: Long, settings: AdvancedSettingsData) {
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        activeEngine = EngineMode.UAC_DIRECT
        DirectStatusStore.reset()
        runCatching { torCoordinator.stop() }
        runCatching { powCoordinator.stop() }
        runCatching { foxyCoordinator.stop() }
        runCatching { nativeTunEngine.stop() }
        runCatching { proxyCore.stop() }
        directCoordinator.connect(settings, isProxyMode()) { establishTun(settings) }
        coroutineContext.ensureActive()
        if (token != generation.get()) throw CancellationException("stale connect generation")
        resourcesActive = true
        if (!ConnectionStateStore.markConnected()) {
            cleanupRoute()
            resourcesActive = false
            return
        }
        directCoordinator.markConnected()
        runCatching { updateNotification(connected = true) }
            .onFailure { Log.w(TAG, "connected notification update failed", it) }
        if (!isProxyMode()) startStatsMonitor(token)
        startHealthMonitor(token)
        onSessionUp()
        AppLogRepository.success(LogSource.XRAY, DirectStatusStore.status.value.detail)
    }

    private fun requestApplyDirectExit() {
        if (!activeEngine.isDirect || disconnectInFlight) return
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.CONNECTED && state != ConnectionState.CONNECTING) return
        scheduleRuntimeRecovery(
            generation.get(), "Direct exit selection changed",
            penalizeCandidate = false, replacePendingConnect = true,
        )
    }

    private fun requestApplyPowExit() {
        if (!engineModeStore.snapshot().isPow) return
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.CONNECTED && state != ConnectionState.CONNECTING) {
            AppLogRepository.info(LogSource.POW, "Exit country saved for the next UAC PoW connection")
            return
        }
        val country = powEngineStore.snapshot().exitCountryCode.ifBlank { "auto" }
        AppLogRepository.info(LogSource.POW, "Reconnecting UAC PoW for egress=$country")
        ConnectRescueStore.hide()
        activeEngine = EngineMode.UAC_POW
        val token = generation.incrementAndGet()
        ConnectionStateStore.markConnecting()
        PowStatusStore.update(PowPhase.STARTING, 0, "Reconnecting for country $country")
        runCatching { updateNotification(connected = false) }

        val pendingConnect = connectJob
        val pendingHealth = healthJob
        val pendingStats = statsJob
        val pendingLatency = latencyJob
        val pendingLearning = adaptiveLearningJob
        val pendingNetworkWatch = networkWatchJob
        val pendingRouteProbe = routeProbeJob
        val job = serviceScope.launch {
            try {
                pendingRouteProbe?.cancelAndJoin()
                pendingConnect?.cancelAndJoin()
                pendingHealth?.cancelAndJoin()
                pendingStats?.cancelAndJoin()
                pendingLatency?.cancelAndJoin()
                pendingLearning?.cancelAndJoin()
                pendingNetworkWatch?.cancelAndJoin()
                healthJob = null
                statsJob = null
                latencyJob = null
                adaptiveLearningJob = null
                networkWatchJob = null
                routeProbeJob = null
                if (token != generation.get()) return@launch
                lifecycleMutex.withLock {
                    if (token != generation.get()) return@withLock
                    cleanupRoute(holdVpn = true)
                    resourcesActive = false
                    connectPowEngine(token, advancedSettingsStore.snapshot())
                }
            } catch (_: CancellationException) {
                if (ConnectionStateStore.state.value != ConnectionState.CONNECTING) {
                    PowStatusStore.reset()
                }
            } catch (error: Throwable) {
                PowStatusStore.update(
                    PowPhase.FAILED,
                    0,
                    error.message.orEmpty().ifBlank { "UAC PoW reconnect failed" },
                )
                Log.e(TAG, "pow reconnect failed", error)
                AppLogRepository.error(LogSource.POW, "UAC PoW reconnect failed", error)
                lifecycleMutex.withLock {
                    failClosedLocked(token)
                }
            }
        }
        connectJob = job
        job.invokeOnCompletion { if (connectJob === job) connectJob = null }
    }

    private fun requestApplyFoxyExit() {
        if (!engineModeStore.snapshot().isFoxy) return
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.CONNECTED && state != ConnectionState.CONNECTING) {
            AppLogRepository.info(LogSource.APP, "Foxy: location saved for the next connection")
            return
        }
        val location = FoxyStatusStore.status.value.countryCode.ifBlank { "auto" }
        AppLogRepository.info(LogSource.APP, "Foxy: reconnecting for location=$location")
        ConnectRescueStore.hide()
        activeEngine = EngineMode.UAC_FOXY
        val token = generation.incrementAndGet()
        ConnectionStateStore.markConnecting()
        FoxyStatusStore.update(FoxyPhase.STARTING, 5, "Reconnecting to the new location…")
        runCatching { updateNotification(connected = false) }

        val pendingConnect = connectJob
        val pendingHealth = healthJob
        val pendingStats = statsJob
        val job = serviceScope.launch {
            try {
                pendingConnect?.cancelAndJoin()
                pendingHealth?.cancelAndJoin()
                pendingStats?.cancelAndJoin()
                healthJob = null
                statsJob = null
                if (token != generation.get()) return@launch
                lifecycleMutex.withLock {
                    if (token != generation.get()) return@withLock
                    cleanupRoute(holdVpn = true)
                    resourcesActive = false
                    connectFoxyEngine(token, advancedSettingsStore.snapshot())
                }
            } catch (_: CancellationException) {
                if (ConnectionStateStore.state.value != ConnectionState.CONNECTING) FoxyStatusStore.reset()
            } catch (error: Throwable) {
                FoxyStatusStore.update(
                    FoxyPhase.FAILED,
                    0,
                    error.message.orEmpty().ifBlank { "Foxy reconnect failed" },
                )
                Log.e(TAG, "foxy reconnect failed", error)
                AppLogRepository.error(LogSource.APP, "Foxy reconnect failed", error)
                lifecycleMutex.withLock { failClosedLocked(token) }
            }
        }
        connectJob = job
        job.invokeOnCompletion { if (connectJob === job) connectJob = null }
    }

    private fun establishTun(
        settings: AdvancedSettingsData,
        dnsOverride: String? = null,
    ): android.os.ParcelFileDescriptor? {
        val routing = AppRoutingPreferences.snapshot(this)
        val torRelay = activeEngine.isTor
        val mapDnsRelay = torRelay || activeEngine.isFoxy
        val dns = when {
            dnsOverride != null -> dnsOverride
            torRelay -> TorTunRelayConfig.MAP_DNS
            else -> settings.nativeDns
        }
        AppLogRepository.debug(
            LogSource.TUN,
            "Establish request mtu=${settings.tunMtu} address=${settings.tunAddress} route=${settings.tunRoute} " +
                "dns=$dns ipv4Only=${settings.ipv4Only || mapDnsRelay} " +
                "routing=${routing.mode.name.lowercase()} selected=${routing.selectedPackages.size}",
        )
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setBlocking(false)
            .setMtu(settings.tunMtu)
            .addAddress(settings.tunAddress, 32)
            .routeAroundPrivateLan(settings.tunRoute)
            .addDnsServer(dns)
            .apply { if (settings.ipv4Only || mapDnsRelay) allowFamily(OsConstants.AF_INET) }
        AppRoutingPreferences.applyTo(builder, this)
        return attachPacketFilter(builder.establish(), settings.tunMtu)
    }

    private fun establishPowTun(
        address: PowTun2Socks.PrivateAddress,
        mtu: Int,
    ): android.os.ParcelFileDescriptor? {
        val routing = AppRoutingPreferences.snapshot(this)
        val tunMtu = PowTunRelayConfig.mtuForChain(mtu, ceiling = PowTunRelayConfig.MAX_CUSTOM_MTU)
        AppLogRepository.debug(
            LogSource.TUN,
            "PoW TUN mtu=$tunMtu address=${address.ipAddress}/${address.prefixLength} " +
                "router=${address.router} routing=${routing.mode.name.lowercase()} " +
                "selected=${routing.selectedPackages.size}",
        )
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setBlocking(false)
            .setMtu(tunMtu)
            .addAddress(address.ipAddress, address.prefixLength)
            .routeAroundPrivateLan("0.0.0.0/0")
            .addDnsServer(address.router)
            .allowFamily(OsConstants.AF_INET)
        AppRoutingPreferences.applyTo(builder, this)
        return attachPacketFilter(builder.establish(), tunMtu)
    }

    private fun Builder.routeAroundPrivateLan(configured: String): Builder {
        TunLanBypass.routesFor(configured).forEach { (address, prefix) ->
            addRoute(address, prefix)
        }
        return this
    }

    private fun attachPacketFilter(
        pfd: ParcelFileDescriptor?,
        mtu: Int,
    ): ParcelFileDescriptor? {
        val adopted = adoptEstablishedTun(pfd) ?: return null
        TunPacketFilter.applyFlags(networkGuardStore.snapshot())
        val rejectQuic = activeEngine.isDirect && !VpnPauseStore.isPaused() &&
            DirectEngineStore.get(this).snapshot().blockQuic
        return runCatching { TunPacketFilter.attach(adopted, mtu, rejectQuic) }
            .onFailure { error ->
                AppLogRepository.warning(LogSource.TUN, "Packet filter unavailable; passing TUN through", error)
            }
            .getOrDefault(adopted)
    }

    private fun startAiRouteMaintenance(settings: AdvancedSettingsData) {
        if (isProxyMode()) return
        aiRouteJob?.cancel()
        val plan = aiRoutePlan
        val job = serviceScope.launch {
            delay(AI_ROUTE_SETTLE_MS)
            runCatching {
                aiRouteController.verifyAfterConnect(plan, settings.socksAddress, settings.socksPort)
            }
        }
        aiRouteJob = job
        job.invokeOnCompletion { if (aiRouteJob === job) aiRouteJob = null }
    }

    private suspend fun cleanupRoute(holdVpn: Boolean = false) {
        val armed = holdVpn && shouldHoldKillSwitch()
        if (armed) {
            establishKillSwitchTun()
        }
        LanShareProxy.stop()
        profileStore.clearActive()
        aiRouteJob?.cancel()
        aiRouteJob = null
        aiRoutePlan = null
        adaptiveLearningJob?.cancel()
        adaptiveLearningJob = null
        networkWatchJob?.cancel()
        networkWatchJob = null
        statsJob?.cancel()
        statsJob = null
        stopNotificationTraffic(resetCounters = true)
        latencyJob?.cancel()
        latencyJob = null
        runCatching { torCoordinator.stop() }
        runCatching { directCoordinator.stop() }
        runCatching { powCoordinator.stop() }
        runCatching { foxyCoordinator.stop() }
        runCatching { FoxyStatusStore.reset() }
        nativeTunEngine.stop()
        proxyCore.stop()
        TunPacketFilter.stop()
        activeEdge = null
        activeCandidate = null
        activeFingerprint = null
        activeSignature = null
        runtimeHealthSuccesses.set(0L)
        ConnectionMetricsStore.reset()
        TrafficStatsStore.reset()
        runCatching { MonthlyTrafficStore.get(this).flush() }
        if (!armed) {
            closeKillSwitchTun()
            NetworkGuardStore.setBlocking(false)
        }
    }

    private fun activeStats(): TunStats = when {
        isProxyMode() -> TunStats.ZERO
        activeEngine.isTor -> torCoordinator.tunStats()
        activeEngine.isPow -> powCoordinator.tunStats()
        activeEngine.isFoxy -> foxyCoordinator.stats()
        activeEngine.isDirect -> directCoordinator.tunStats()
        else -> nativeTunEngine.stats()
    }

    private fun activeProbeStats(): TunStats = when {
        isProxyMode() -> TunStats.ZERO
        activeEngine.isTor -> TunStats.ZERO
        activeEngine.isPow -> TunStats.ZERO
        activeEngine.isFoxy -> TunStats.ZERO
        activeEngine.isDirect -> TunStats.ZERO
        else -> nativeTunEngine.probeStats()
    }

    private fun activeCoreRunning(): Boolean = when {
        activeEngine.isTor && isProxyMode() -> torCoordinator.isDaemonRunning()
        activeEngine.isTor -> torCoordinator.isDaemonRunning() && torCoordinator.isRelayRunning()
        activeEngine.isPow && isProxyMode() -> powCoordinator.isOuterRunning() && powCoordinator.isRunning()
        activeEngine.isPow -> powCoordinator.isRunning()
        activeEngine.isFoxy -> foxyCoordinator.isRunning() || foxyCoordinator.isRelayRunning()
        activeEngine.isDirect -> directCoordinator.isRunning()
        isProxyMode() -> proxyCore.isRunning()
        else -> nativeTunEngine.isRunning()
    }

    private fun isProxyMode(): Boolean = activeConnectionMode == CONNECTION_MODE_PROXY

    private fun activeModeLabel(): String = if (isProxyMode()) "proxy" else "tunnel"

    private fun startAdaptiveLearningMonitor(
        token: Long,
        candidate: AdaptiveCandidate,
        fingerprint: NetworkFingerprint,
        profile: ProxyProfile,
        signature: String,
        initialScore: Int,
    ) {
        adaptiveLearningJob?.cancel()
        val initialStats = activeStats()
        val job = serviceScope.launch {
            delay(ADAPTIVE_STABILITY_WINDOW_MS)
            if (token != generation.get() || !resourcesActive || activeCandidate?.id != candidate.id) return@launch
            val currentNetwork = fingerprintResolver.captureAdaptive()
            if (!currentNetwork.isSameUnderlyingNetwork(fingerprint)) {
                AppLogRepository.warning(
                    LogSource.ADAPTIVE,
                    "Learning skipped for ${candidate.id}; network changed ${fingerprint.key}->${currentNetwork.key}",
                )
                return@launch
            }
            val currentStats = activeStats()
            val stable = if (candidate.settings.connectionMode == CONNECTION_MODE_PROXY) {
                try {
                    val http = connectivityProbe.verifyRuntime()
                    val dns = dnsProbe.verify(candidate.settings)
                    AppLogRepository.debug(
                        LogSource.ADAPTIVE,
                        "Proxy stability gate candidate=${candidate.id} http=${http.success} dns=${dns.success} " +
                            "detail=[${http.detail}; ${dns.detail}]",
                    )
                    http.success && dns.success
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppLogRepository.warning(LogSource.ADAPTIVE, "Proxy stability gate failed", error)
                    false
                }
            } else {
                currentStats.hasBidirectionalGrowthSince(initialStats) || runtimeHealthSuccesses.get() >= 2L
            }
            if (!activeCoreRunning()) {
                adaptiveProfileStore.recordFailure(fingerprint, profile, signature, candidate.id)
                AppLogRepository.warning(
                    LogSource.ADAPTIVE,
                    "Candidate ${candidate.id} was not learned because the ${activeModeLabel()} core stopped",
                )
                return@launch
            }
            if (!stable) {
                AppLogRepository.info(
                    LogSource.ADAPTIVE,
                    "Learning deferred for ${candidate.id}; ${activeModeLabel()} stability gate was not satisfied",
                )
                return@launch
            }
            adaptiveProfileStore.recordWinner(currentNetwork, profile, signature, candidate, initialScore)
            if (currentNetwork.learningKey() != fingerprint.learningKey()) {
                adaptiveProfileStore.recordWinner(fingerprint, profile, signature, candidate, initialScore)
            }
            AppLogRepository.info(
                LogSource.ADAPTIVE,
                "Learned stable candidate ${candidate.id} mode=${candidate.settings.connectionMode} " +
                    "network=${currentNetwork.key} cohort=${currentNetwork.learningKey()} score=$initialScore " +
                    "healthPasses=${runtimeHealthSuccesses.get()} tx=${currentStats.txBytes - initialStats.txBytes} " +
                    "rx=${currentStats.rxBytes - initialStats.rxBytes}",
            )
        }
        adaptiveLearningJob = job
        job.invokeOnCompletion { if (adaptiveLearningJob === job) adaptiveLearningJob = null }
    }

    private fun startNetworkWatch(token: Long, initial: NetworkFingerprint) {
        networkWatchJob?.cancel()
        val job = serviceScope.launch {
            var mismatchKey: String? = null
            var mismatchCount = 0
            var observedIdentity = "${initial.carrierClass}|${initial.networkAsn}|${initial.networkProvider}"
            while (true) {
                delay(NETWORK_WATCH_INTERVAL_MS)
                if (token != generation.get() || !resourcesActive) return@launch
                val current = fingerprintResolver.captureAdaptive()
                if (current.isSameUnderlyingNetwork(initial)) {
                    val currentIdentity = "${current.carrierClass}|${current.networkAsn}|${current.networkProvider}"
                    if (currentIdentity != observedIdentity) {
                        observedIdentity = currentIdentity
                        AppLogRepository.info(
                            LogSource.ADAPTIVE,
                            "Underlying network metadata updated without reconnect carrier=${current.carrierClass} " +
                                "asn=${current.networkAsn} provider=${current.networkProvider}",
                        )
                    }
                    mismatchKey = null
                    mismatchCount = 0
                    if (LanShareProxy.isRunning) LanShareProxy.refreshAdvertisedAddress()
                    continue
                }
                val currentMismatchKey = "${current.networkHandle}:${current.key}"
                if (mismatchKey == currentMismatchKey) {
                    mismatchCount += 1
                } else {
                    mismatchKey = currentMismatchKey
                    mismatchCount = 1
                }
                AppLogRepository.debug(
                    LogSource.ADAPTIVE,
                    "Underlying network mismatch sample=$mismatchCount old=${initial.key} new=${current.key} transport=${current.transport}",
                )
                if (mismatchCount >= NETWORK_CHANGE_CONFIRMATIONS) {
                    AppLogRepository.info(
                        LogSource.ADAPTIVE,
                        "Underlying network changed; adaptive reconnect old=${initial.key} new=${current.key}",
                    )
                    scheduleRuntimeRecovery(token, "underlying network changed", penalizeCandidate = false)
                    return@launch
                }
            }
        }
        networkWatchJob = job
        job.invokeOnCompletion { if (networkWatchJob === job) networkWatchJob = null }
    }

    private fun startStatsMonitor(token: Long) {
        statsJob?.cancel()
        TrafficStatsStore.reset()
        val job = serviceScope.launch {
            while (true) {
                if (token != generation.get() || !resourcesActive) return@launch
                TrafficStatsStore.update(activeStats(), SystemClock.elapsedRealtime())
                delay(statsIntervalMs())
            }
        }
        statsJob = job
        job.invokeOnCompletion { if (statsJob === job) statsJob = null }
    }

    private fun statsIntervalMs(): Long =
        if (
            (batterySettings.snapshot().slowBackgroundStats ||
                (activeEngine.isPow && powEngineStore.snapshot().optimizedMode)) &&
            !isScreenInteractive()
        ) {
            STATS_INTERVAL_SCREEN_OFF_MS
        } else {
            STATS_INTERVAL_MS
        }

    @Volatile private var lastPrewarmAt = 0L

    private fun publishXrayConnected(profile: ProxyProfile, candidate: AdaptiveCandidate, s: AdvancedSettingsData) {
        val flow = com.uacspoofer.mobile.auto.XrayLiveFlow
        val identity = candidate.runtimeOptions.identityOverride
        val type = when {
            identity?.usesEch == true -> "ECH"
            identity?.finalmask?.isNotBlank() == true -> "fm+cs"
            candidate.edge.address.contains(':') -> "IPv6"
            else -> identity?.network ?: "built-in"
        }
        if (flow.isRunning(com.uacspoofer.mobile.auto.XrayFlowStageId.RESCUE)) flow.done(com.uacspoofer.mobile.auto.XrayFlowStageId.RESCUE, candidate.edge.address)
        flow.done(
            com.uacspoofer.mobile.auto.XrayFlowStageId.CONNECT,
            profile.name.removePrefix("Auto · "),
            listOf(
                "type" to type,
                "server" to "${candidate.edge.address}:${candidate.edge.port}",
                "route" to candidate.id,
            ) + xrayConfigSpecs(profile, candidate, s),
        )
        flow.done(
            com.uacspoofer.mobile.auto.XrayFlowStageId.DNS_ROUTING,
            AdaptiveDnsResolvers.idFor(s.dnsResolverUrl),
            listOf(
                "DoH" to AdaptiveDnsResolvers.idFor(s.dnsResolverUrl),
                "Iran direct" to s.iranDirect.toString(),
                "IPv6" to if (s.ipv4Only) "block" else "allow",
                "mode" to s.connectionMode,
            ),
        )
        flow.start(com.uacspoofer.mobile.auto.XrayFlowStageId.HEALTH, "هر ۳۰ ثانیه در بیکاری")
        flow.finish(profile.name.removePrefix("Auto · "))
    }

    private fun xrayConfigSpecs(profile: ProxyProfile, candidate: AdaptiveCandidate, s: AdvancedSettingsData): List<Pair<String, String>> {
        val id = candidate.runtimeOptions.identityOverride ?: runCatching { profile.runtimeIdentity(s) }.getOrNull() ?: return emptyList()
        val opts = candidate.runtimeOptions
        val fragment = when {
            id.finalmask.isNotBlank() -> "fm: " + id.finalmask.take(180)
            opts.finalmaskEnabled && id.usesTls -> "fragment ${s.finalmaskPacket} · len ${s.finalmaskLength} · delay ${s.finalmaskDelayMs}"
            else -> ""
        }
        val path = when (id.network) {
            "grpc" -> id.serviceName
            else -> id.path
        }
        return listOf(
            "protocol" to id.protocol.name.lowercase(),
            "network" to id.network + if (id.network == "xhttp" && id.xhttpMode.isNotBlank()) " (${id.xhttpMode})" else "",
            "security" to id.security.ifBlank { "none" },
            "ECH" to if (id.usesEch) "yes" else "no",
            "fingerprint" to id.fingerprint,
            "SNI" to id.sni,
            "ALPN" to id.alpn,
            "host" to id.host.ifBlank { id.authority },
            "path" to path,
            "fragment" to fragment,
            "cipher suites" to id.cipherSuites,
            "Mux" to if (opts.muxEnabledOverride ?: s.muxEnabled) "on · ${s.muxConcurrency}" else "off",
            "port" to candidate.edge.port.toString(),
            "flow" to id.flow,
            "REALITY sid" to (if (id.usesReality) id.realityShortId else ""),
            "header" to id.headerType,
        ).filter { it.second.isNotBlank() }
    }

    private val screenOnReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            maybePrewarm("screen-on")
        }
    }

    private fun maybePrewarm(reason: String) {
        if (!resourcesActive || ConnectionStateStore.state.value != ConnectionState.CONNECTED) return
        if (activeEngine.isTor || activeEngine.isPow || activeEngine.isDirect) return
        if (!advancedSettingsStore.snapshot().prewarm) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastPrewarmAt < PREWARM_MIN_GAP_MS) return
        lastPrewarmAt = now
        serviceScope.launch {
            val (host, port) = LivePing.socksEndpoint(this@UacVpnService)
            val ms = runCatching { LivePing.measureChip(host, port, PREWARM_TIMEOUT_MS) }.getOrNull()
            AppLogRepository.debug(LogSource.SERVICE, "Pre-warm $reason ${ms ?: -1} ms")
            com.uacspoofer.mobile.auto.XrayLiveFlow.fact(com.uacspoofer.mobile.auto.XrayFlowStageId.HEALTH, "Pre-warm", if (ms != null) "$ms ms" else "—")
        }
    }

    private fun isScreenInteractive(): Boolean = runCatching {
        getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }.getOrDefault(true)

    private fun startHealthMonitor(token: Long) {
        healthJob?.cancel()
        val job = serviceScope.launch {
            val guard = RuntimeHealthGuard(MciConfig.RUNTIME_HEALTH_MAX_FAILURES)
            var nextDelayMs = POST_CONNECT_HEALTH_DELAY_MS
            var previousStats = activeStats()
            var lastHealthyDirectNetwork: NetworkFingerprint? = null
            var consecutiveLightDirectChecks = 0
            while (true) {
                delay(nextDelayMs)
                if (token != generation.get() || !resourcesActive) return@launch

                if (activeEngine.isTor) {
                    if (!activeCoreRunning()) {
                        AppLogRepository.warning(LogSource.TOR, "Tor engine process exited; recovering")
                        scheduleRuntimeRecovery(token, "Tor engine process exited", penalizeCandidate = false)
                        return@launch
                    }
                    if (!torCoordinator.watchdogTick(isScreenInteractive())) {
                        if (token != generation.get() || !resourcesActive) return@launch
                        AppLogRepository.warning(LogSource.TOR, "Tor watchdog: no stream gets through; recovering")
                        scheduleRuntimeRecovery(token, "Tor watchdog failed", penalizeCandidate = false)
                        return@launch
                    }
                    nextDelayMs = TOR_WATCHDOG_INTERVAL_MS
                    continue
                }
                if (activeEngine.isPow) {
                    if (
                        powCoordinator.isAwaitingNetworkRestore() ||
                        powCoordinator.isRetuning()
                    ) {
                        nextDelayMs = 2_000L
                        continue
                    }
                    nextDelayMs = MciConfig.HEALTH_CHECK_INTERVAL_MS
                    continue
                }
                if (activeEngine.isDirect) {
                    if (!activeCoreRunning()) {
                        scheduleRuntimeRecovery(token, "UAC Direct core exited", penalizeCandidate = false)
                        return@launch
                    }
                    nextDelayMs = MciConfig.HEALTH_CHECK_INTERVAL_MS
                    if (VpnPauseStore.isPaused()) {
                        lastHealthyDirectNetwork = null
                        continue
                    }
                    val network = if (batterySettings.snapshot().lightDirectChecks && !isScreenInteractive()) {
                        runCatching { fingerprintResolver.capture() }.getOrNull()?.takeIf { it.networkHandle >= 0 }
                    } else {
                        null
                    }
                    val lightCheck = network != null &&
                        lastHealthyDirectNetwork?.isSameUnderlyingNetwork(network) == true &&
                        consecutiveLightDirectChecks < MAX_LIGHT_DIRECT_CHECKS
                    consecutiveLightDirectChecks = if (lightCheck) consecutiveLightDirectChecks + 1 else 0
                    val result = directCoordinator.verify(advancedSettingsStore.snapshot(), tryLightCheck = lightCheck)
                    if (token != generation.get() || !resourcesActive) return@launch
                    lastHealthyDirectNetwork = network.takeIf { result.ok }
                    if (result.ok) {
                        guard.recordHealthy()
                        continue
                    }
                    AppLogRepository.warning(LogSource.XRAY, "UAC Direct payload check failed: ${result.detail}")
                    if (guard.recordFailure(coreRunning = true) == RuntimeHealthAction.RECOVER) {
                        scheduleRuntimeRecovery(token, result.detail, penalizeCandidate = false)
                        return@launch
                    }
                    nextDelayMs = 10_000L
                    continue
                }

                if (!activeCoreRunning()) {
                    AppLogRepository.warning(LogSource.SERVICE, "Active ${activeModeLabel()} core exited; recovering")
                    scheduleRuntimeRecovery(token, "active ${activeModeLabel()} core exited")
                    return@launch
                }

                val currentStats = activeStats()
                val hasUplink = currentStats.hasUplinkGrowthSince(previousStats)
                val hasDownlink = currentStats.hasDownlinkGrowthSince(previousStats)
                if (hasDownlink) {
                    previousStats = currentStats
                    guard.recordHealthy()
                    runtimeHealthSuccesses.incrementAndGet()
                    nextDelayMs = MciConfig.HEALTH_CHECK_INTERVAL_MS
                    AppLogRepository.debug(
                        LogSource.TUN,
                        "Runtime user traffic healthy tx=${currentStats.txBytes} rx=${currentStats.rxBytes}",
                    )
                    continue
                }
                previousStats = currentStats

                val settings = activeCandidate?.settings ?: advancedSettingsStore.snapshot()
                val control = try {
                    val http = connectivityProbe.verifyRuntime()
                    val dns = dnsProbe.verify(settings)
                    val tun = if (isProxyMode()) null else tunConnectivityProbe.verifyTunRuntime()
                    val tunReady = tun == null || tun.success || tun.hasSuccessfulPayload()
                    val dnsReady = dns.success || (!isProxyMode() && http.success && tunReady)
                    RuntimeControlGate(
                        healthy = isRuntimeControlHealthy(isProxyMode(), http, dns, tun),
                        latencyMs = tun?.latencyMs ?: http.latencyMs,
                        detail = "http=[${http.detail}] dns=[${dns.detail}] " +
                            "dnsDegraded=${!dns.success && dnsReady} " +
                            "tun=[${tun?.detail ?: "proxy-mode"}] tunCounters=${tun?.success ?: true}",
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    RuntimeControlGate(false, null, "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                }

                if (control.healthy) {
                    guard.recordHealthy()
                    runtimeHealthSuccesses.incrementAndGet()
                    ConnectionMetricsStore.updateLatency(control.latencyMs)
                    nextDelayMs = MciConfig.HEALTH_CHECK_INTERVAL_MS
                    AppLogRepository.debug(
                        LogSource.SERVICE,
                        "Runtime control gate passed uplinkOnly=$hasUplink ${control.detail}",
                    )
                    continue
                }

                val failureDetail = if (hasUplink) {
                    "user TUN uplink advanced without downlink and control gate failed; ${control.detail}"
                } else {
                    control.detail
                }

                when (guard.recordFailure(coreRunning = true)) {
                    RuntimeHealthAction.KEEP_CONNECTED -> {
                        nextDelayMs = MciConfig.RUNTIME_HEALTH_RETRY_DELAY_MS
                        AppLogRepository.warning(
                            LogSource.SERVICE,
                            "Transient health failure ${guard.consecutiveFailures}/${MciConfig.RUNTIME_HEALTH_MAX_FAILURES}; ${activeModeLabel()} kept active: $failureDetail",
                        )
                    }
                    RuntimeHealthAction.RECOVER -> {
                        AppLogRepository.warning(
                            LogSource.SERVICE,
                            "Runtime health failed ${guard.consecutiveFailures} times; reconnecting: $failureDetail",
                        )
                        scheduleRuntimeRecovery(token, failureDetail)
                        return@launch
                    }
                }
            }
        }
        healthJob = job
        job.invokeOnCompletion { if (healthJob === job) healthJob = null }
    }

    private fun scheduleRuntimeRecovery(
        failedToken: Long,
        reason: String,
        penalizeCandidate: Boolean = true,
        replacePendingConnect: Boolean = false,
    ) {
        val recoveryToken = failedToken + 1L
        if (!generation.compareAndSet(failedToken, recoveryToken)) return
        val pendingConnect = if (replacePendingConnect) connectJob else null
        pendingConnect?.cancel()

        val failedEdge = activeEdge
        val failedCandidate = activeCandidate
        val failedFingerprint = activeFingerprint
        val failedSignature = activeSignature
        val profile = profileStore.activeProfile() ?: profileStore.selectedProfile()
        if (activeEngine.isXray) {
            com.uacspoofer.mobile.auto.XrayLiveFlow.fail(com.uacspoofer.mobile.auto.XrayFlowStageId.HEALTH, reason)
            com.uacspoofer.mobile.auto.XrayLiveFlow.branch("پایش سلامت", reason, "اتصال دوباره / کانفیگ بعدی")
        }
        if (activeEngine.isXray && penalizeCandidate && failedCandidate != null && failedFingerprint != null && failedSignature != null) {
            adaptiveProfileStore.recordFailure(failedFingerprint, profile, failedSignature, failedCandidate.id)
            AppLogRepository.warning(
                LogSource.ADAPTIVE,
                "Runtime failure recorded candidate=${failedCandidate.id} network=${failedFingerprint.key} reason=$reason",
            )
        }
        ConnectionStateStore.markConnecting()
        runCatching { updateNotification(connected = false) }
        AppLogRepository.warning(
            LogSource.SERVICE,
            "Self-healing connection${failedEdge?.let { " from ${it.role}" }.orEmpty()}: $reason",
        )

        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                pendingConnect?.join()
                lifecycleMutex.withLock {
                    if (recoveryToken != generation.get()) return@withLock
                    cleanupRoute(holdVpn = true)
                    resourcesActive = false
                    delay(MciConfig.RUNTIME_RECOVERY_BACKOFF_MS)
                    if (recoveryToken != generation.get()) throw CancellationException("stale recovery generation")
                    val settings = advancedSettingsStore.snapshot()
                    when {
                        activeEngine.isTor -> connectTorEngine(recoveryToken, settings)
                        activeEngine.isPow -> connectPowEngine(recoveryToken, settings)
                        activeEngine.isFoxy -> connectFoxyEngine(recoveryToken, settings)
                        activeEngine.isDirect -> connectDirectEngine(recoveryToken, settings)
                        else -> connectXray(recoveryToken, settings, profile, recovering = true)
                    }
                }
            } catch (_: CancellationException) {
            } catch (error: Exception) {
                Log.e(TAG, "runtime recovery failed", error)
                AppLogRepository.error(LogSource.SERVICE, "Runtime recovery failed", error)
                lifecycleMutex.withLock {
                    if (recoveryToken == generation.get() && activeEngine.isDirect) {
                        DirectStatusStore.update(DirectPhase.FAILED, 0, error.message.orEmpty())
                    }
                    failClosedLocked(recoveryToken)
                }
            }
        }
        connectJob = job
        job.invokeOnCompletion { if (connectJob === job) connectJob = null }
        job.start()
    }

    private fun shouldHoldKillSwitch(): Boolean =
        NetworkGuardPolicy.holdOnFailure(networkGuardStore.snapshot().killSwitch, isProxyMode())

    private fun adoptEstablishedTun(pfd: ParcelFileDescriptor?): ParcelFileDescriptor? {
        if (pfd == null) return null
        val previous = killSwitchFd
        killSwitchFd = null
        if (previous != null && previous !== pfd && previous.fd != pfd.fd) {
            runCatching { previous.close() }
        }
        NetworkGuardStore.setBlocking(false)
        return pfd
    }

    private fun establishKillSwitchTun(): Boolean {
        if (isProxyMode()) return false
        return runCatching {
            val builder = Builder()
                .setSession("${getString(R.string.app_name)} Kill Switch")
                .setBlocking(true)
                .setMtu(1280)
                .addAddress("10.255.255.1", 32)
                .routeAroundPrivateLan("0.0.0.0/0")
                .addDnsServer("192.0.2.1")
                .allowFamily(OsConstants.AF_INET)
                .addDisallowedApplication(packageName)
            val next = builder.establish() ?: return@runCatching false
            val previous = killSwitchFd
            killSwitchFd = next
            if (previous != null && previous !== next && previous.fd != next.fd) {
                runCatching { previous.close() }
            }
            AppLogRepository.warning(LogSource.TUN, "Kill switch is holding the VPN interface")
            true
        }.getOrElse {
            AppLogRepository.error(LogSource.TUN, "Kill switch TUN failed", it)
            false
        }
    }

    private fun closeKillSwitchTun() {
        val held = killSwitchFd
        killSwitchFd = null
        runCatching { held?.close() }
    }

    private suspend fun failClosedLocked(token: Long) {
        if (token != generation.get()) return
        cleanupRoute(holdVpn = true)
        resourcesActive = false
        if (token != generation.get()) return
        ConnectionStateStore.markError()
        if (activeEngine.isXray) com.uacspoofer.mobile.auto.XrayLiveFlow.failRunning("اتصال ناموفق بود")
        val held = shouldHoldKillSwitch() && killSwitchFd != null
        if (held) {
            NetworkGuardStore.setBlocking(true)
            runCatching { updateKillSwitchNotification() }
            maybeScheduleAutoReconnect()
        } else {
            runCatching { updateFailureNotification() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun maybeScheduleAutoReconnect() {
        autoReconnectJob?.cancel()
        if (!networkGuardStore.snapshot().autoConnect) return
        if (NetworkGuardStore.userStoppedThisProcess) return
        if (autoReconnectAttempts >= 8) return
        val delayMs = (3_000L * (1L shl autoReconnectAttempts.coerceAtMost(4))).coerceAtMost(60_000L)
        autoReconnectAttempts += 1
        val job = serviceScope.launch {
            delay(delayMs)
            if (resourcesActive || connectJob?.isActive == true) return@launch
            if (!networkGuardStore.snapshot().autoConnect) return@launch
            if (NetworkGuardStore.userStoppedThisProcess) return@launch
            val state = ConnectionStateStore.state.value
            if (state != ConnectionState.ERROR && state != ConnectionState.DISCONNECTED) return@launch
            requestConnect()
        }
        autoReconnectJob = job
    }

    private fun onSessionUp() {
        NetworkGuardStore.setBlocking(false)
        autoReconnectAttempts = 0
        autoReconnectJob?.cancel()
        startLanShare()
    }

    private fun lanShareUpstreamPort(): Int = when {
        activeEngine.isPow -> powCoordinator.socksPort().takeIf { it > 0 } ?: PowCoreConfig.SOCKS_PORT
        activeEngine.isDirect -> directCoordinator.socksPort()
        activeEngine.isTor -> torCoordinator.publicSocksPort().takeIf { it > 0 }
            ?: torEngineStore.snapshot().socksPort
        else -> advancedSettingsStore.snapshot().socksPort
    }

    private fun startLanShare() {
        val guard = networkGuardStore.snapshot()
        if (!guard.lanShare || !resourcesActive) {
            LanShareProxy.stop()
            return
        }
        runCatching {
            LanShareProxy.start(
                listenPort = guard.lanSharePort,
                mode = guard.lanShareMode,
                upstreamHost = "127.0.0.1",
                upstreamPort = lanShareUpstreamPort(),
                protect = { socket -> protectOutbound(socket) },
            )
        }.onFailure { error ->
            AppLogRepository.warning(LogSource.SERVICE, "LAN share failed", error)
            LanShareStatus.update(LanShareEndpoint(port = guard.lanSharePort, detail = error.message.orEmpty(), mode = guard.lanShareMode))
        }
    }

    private fun applyNetworkGuard() {
        TunPacketFilter.applyFlags(networkGuardStore.snapshot())
        serviceScope.launch {
            lifecycleMutex.withLock {
                if (resourcesActive) {
                    startLanShare()
                } else {
                    LanShareProxy.stop()
                }
                if (
                    !resourcesActive &&
                    connectJob?.isActive != true &&
                    NetworkGuardStore.blocking.value &&
                    !networkGuardStore.snapshot().killSwitch
                ) {
                    closeKillSwitchTun()
                    NetworkGuardStore.setBlocking(false)
                    ConnectionStateStore.markDisconnected()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun updateKillSwitchNotification() {
        stopNotificationTraffic()
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(R.string.vpn_kill_switch_notification),
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL,
            getString(R.string.vpn_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.vpn_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun startForegroundNotification(connected: Boolean) {
        val notification = buildNotification(
            connectionNotificationText(connected),
            trafficParts(connected),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(connected: Boolean) {
        val live = connected && !VpnPauseStore.isPaused()
        if (!live) stopNotificationTraffic()
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(
                connectionNotificationText(connected),
                trafficParts(connected),
            ),
        )
        if (live) startNotificationTraffic()
    }

    private fun trafficParts(connected: Boolean): Pair<String, String>? {
        if (!connected) return null
        val traffic = notificationTrafficMeter.last
        val live = !VpnPauseStore.isPaused()
        return NotificationTrafficMeter.downText(traffic, live) to NotificationTrafficMeter.upText(traffic, live)
    }

    private fun startNotificationTraffic() {
        synchronized(notificationTrafficLock) {
            val token = generation.get()
            notificationTrafficLive = true
            if (notificationTrafficJob?.isActive == true && notificationTrafficToken == token) return
            notificationTrafficJob?.cancel()
            notificationTrafficToken = token
            val uid = android.os.Process.myUid()
            val job = serviceScope.launch {
                while (true) {
                    if (token != generation.get() || !resourcesActive || !notificationTrafficLive) return@launch
                    val interactive = isScreenInteractive()
                    if (
                        ConnectionStateStore.state.value == ConnectionState.CONNECTED &&
                        !VpnPauseStore.isPaused() &&
                        interactive
                    ) {
                        val traffic = notificationTrafficMeter.sample(
                            activeStats(),
                            android.net.TrafficStats.getUidRxBytes(uid),
                            android.net.TrafficStats.getUidTxBytes(uid),
                            SystemClock.elapsedRealtime(),
                        )
                        val notification = buildNotification(
                            connectionNotificationText(true),
                            NotificationTrafficMeter.downText(traffic, true) to
                                NotificationTrafficMeter.upText(traffic, true),
                        )
                        synchronized(notificationTrafficLock) {
                            if (notificationTrafficLive && notificationTrafficToken == token) {
                                runCatching {
                                    getSystemService(NotificationManager::class.java)
                                        .notify(NOTIFICATION_ID, notification)
                                }
                            }
                        }
                    }
                    delay(
                        when {
                            !batterySettings.snapshot().slowNotification -> NOTIFICATION_TRAFFIC_INTERVAL_MS
                            interactive -> BATTERY_NOTIFICATION_INTERVAL_MS
                            else -> STATS_INTERVAL_SCREEN_OFF_MS
                        },
                    )
                }
            }
            notificationTrafficJob = job
            job.invokeOnCompletion {
                synchronized(notificationTrafficLock) {
                    if (notificationTrafficJob === job) notificationTrafficJob = null
                }
            }
        }
    }

    private fun stopNotificationTraffic(resetCounters: Boolean = false) {
        synchronized(notificationTrafficLock) {
            notificationTrafficLive = false
            notificationTrafficToken = -1L
            notificationTrafficJob?.cancel()
            notificationTrafficJob = null
        }
        if (resetCounters) notificationTrafficMeter.reset()
    }

    private fun connectionNotificationText(connected: Boolean): Int = when {
        connected && VpnPauseStore.isPaused() && isProxyMode() -> R.string.proxy_paused_notification
        connected && VpnPauseStore.isPaused() -> R.string.vpn_paused_notification
        isProxyMode() && connected -> R.string.proxy_connected_notification
        isProxyMode() -> R.string.proxy_connecting_notification
        connected -> R.string.vpn_connected_notification
        else -> R.string.vpn_connecting_notification
    }

    private fun updateFailureNotification() {
        stopNotificationTraffic()
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(R.string.vpn_failed_notification),
        )
    }

    private fun buildNotification(textRes: Int, traffic: Pair<String, String>? = null): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnect = PendingIntent.getService(
            this,
            NOTIFICATION_DISCONNECT_REQUEST,
            Intent(this, UacVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val close = PendingIntent.getService(
            this,
            NOTIFICATION_CLOSE_REQUEST,
            Intent(this, UacVpnService::class.java).setAction(ACTION_CLOSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pause = PendingIntent.getService(
            this,
            NOTIFICATION_PAUSE_REQUEST,
            Intent(this, UacVpnService::class.java).setAction(ACTION_PAUSE_TOGGLE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val engineStatus = textRes == R.string.vpn_connected_notification ||
            textRes == R.string.proxy_connected_notification
        val message = if (engineStatus) engineConnectedLabel() else getString(textRes)
        val country = connectedCountryFor(textRes)
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_uac)
            .setContentTitle(message)
        if (country != null) {
            val label = countryLabel(country)
            val views = RemoteViews(packageName, R.layout.notification_vpn_status)
            val flag = CountryFlagResources.drawableFor(country.countryCode)
            if (flag != null) {
                views.setImageViewResource(R.id.notification_flag, flag)
                views.setViewVisibility(R.id.notification_flag, View.VISIBLE)
            } else {
                views.setViewVisibility(R.id.notification_flag, View.GONE)
            }
            views.setTextViewText(R.id.notification_country, label)
            views.setContentDescription(R.id.notification_flag, label)
            views.setTextViewText(R.id.notification_status, message)
            val detail = traffic?.let { (down, up) -> "$down   $up" }
            if (traffic == null) {
                views.setViewVisibility(R.id.notification_traffic, View.GONE)
            } else {
                views.setViewVisibility(R.id.notification_traffic, View.VISIBLE)
                views.setTextViewText(R.id.notification_down, traffic.first)
                views.setTextViewText(R.id.notification_up, traffic.second)
            }
            val marked = country.flagEmoji?.let { "$it  $label" } ?: label
            builder
                .setContentTitle("$marked  ·  $message")
                .setContentText(detail ?: message)
                .setCustomContentView(views)
                .setCustomBigContentView(views)
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        } else if (traffic != null) {
            val detail = "${traffic.first}   ${traffic.second}"
            builder
                .setContentText(detail)
                .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle(message).bigText(detail))
        }
        return builder
            .setContentIntent(openApp)
            .setColor(ContextCompat.getColor(this, R.color.notification_accent))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .addAction(
                R.drawable.ic_notification_disconnect,
                getString(R.string.notification_disconnect),
                disconnect,
            )
            .addAction(
                R.drawable.ic_notification_pause,
                getString(if (VpnPauseStore.isPaused()) R.string.notification_resume else R.string.notification_pause),
                pause,
            )
            .addAction(
                R.drawable.ic_notification_close,
                getString(R.string.notification_close),
                close,
            )
            .build()
    }

    private fun engineShortName(): String {
        val engine = engineModeStore.snapshot()
        return when {
            engine.isTor -> "Tor"
            engine.isPow -> "PoW"
            engine.isFoxy -> "Foxy"
            engine.isDirect -> "Direct"
            else -> "Xray"
        }
    }

    private fun engineConnectedLabel(): String =
        getString(R.string.notification_engine_connected, engineShortName())

    private fun connectedCountryFor(textRes: Int): CountryMetadata? {
        if (textRes != R.string.vpn_connected_notification && textRes != R.string.proxy_connected_notification) {
            return null
        }
        return connectedCountry()
    }

    private fun connectedCountry(): CountryMetadata? {
        val engine = engineModeStore.snapshot()
        if (engine.isDirect) {
            val verified = DirectStatusStore.status.value.exitCountryCode
            if (verified.isNotEmpty()) return CountryMetadata.resolve(verified, null)
        }
        val exitState = ExitIpInfoRepository.get(this).state.value
        if (exitState.profileId == currentExitLookupId()) {
            val fromExit = exitState.info
                ?.let { CountryMetadata.resolve(it.countryCode, it.country) }
                ?.takeIf { it.isKnown }
            if (fromExit != null) return fromExit
        }
        val raw = when {
            engine.isPow -> PowStatusStore.status.value.exitRegion.ifBlank {
                powEngineStore.snapshot().exitCountryCode
            }
            engine.isTor -> torEngineStore.snapshot().exitCountryCode
            engine.isDirect -> ""
            else -> profileStore.selectedProfile().country.countryCode
        }
        return CountryMetadata.resolve(raw, null).takeIf { it.isKnown }
    }

    private fun currentExitLookupId(): String {
        val engine = engineModeStore.snapshot()
        val powWarpOnly = engine.isPow && PowLiveExit.warpOnly
        val exitCountry = when {
            engine.isTor -> torEngineStore.snapshot().exitCountryCode
            powWarpOnly -> ""
            engine.isPow -> powEngineStore.snapshot().exitCountryCode
            engine.isFoxy -> FoxyStatusStore.status.value.countryCode
            else -> ""
        }
        return ExitIpInfoRepository.lookupId(
            profileId = profileStore.selectedProfile().id,
            torEngine = engine.isTor,
            exitCountryCode = exitCountry,
            powEngine = engine.isPow,
            powWarpOnly = powWarpOnly,
            directModeKey = DirectStatusStore.status.value.exitLookupKey.takeIf { engine.isDirect },
            foxyEngine = engine.isFoxy,
        )
    }

    private fun countryLabel(country: CountryMetadata): String {
        val persian = resources.configuration.locales[0].language.equals("fa", ignoreCase = true)
        return GpsSpoofTarget.displayName(country.countryCode, persian).ifBlank { country.countryName }
    }

    fun protectSocket(fd: Int): Boolean = protectOutbound(fd)

    fun protectOutbound(fd: Int): Boolean {
        if (!SocketProtectGate.isEnabled(this)) return true
        return protect(fd)
    }

    fun protectOutbound(socket: java.net.Socket): Boolean {
        if (!SocketProtectGate.isEnabled(this)) return true
        return protect(socket)
    }

    fun onEvent(json: String) {
        if (activeEngine.isPow) powCoordinator.onNativeEvent(json)
    }

    companion object {
        private const val DISCONNECT_HARD_TIMEOUT_MS = 5_000L
        const val ACTION_CONNECT = "com.uacspoofer.mobile.CONNECT"
        const val ACTION_DISCONNECT = "com.uacspoofer.mobile.DISCONNECT"
        const val ACTION_PAUSE_TOGGLE = "com.uacspoofer.mobile.PAUSE_TOGGLE"
        const val ACTION_CLOSE = "com.uacspoofer.mobile.CLOSE"
        const val ACTION_SWITCH_PROFILE = "com.uacspoofer.mobile.SWITCH_PROFILE"
        const val ACTION_APPLY_TOR_EXIT = "com.uacspoofer.mobile.APPLY_TOR_EXIT"
        const val ACTION_APPLY_POW_EXIT = "com.uacspoofer.mobile.APPLY_POW_EXIT"
        const val ACTION_APPLY_FOXY_EXIT = "com.uacspoofer.mobile.APPLY_FOXY_EXIT"
        const val ACTION_APPLY_DIRECT_EXIT = "com.uacspoofer.mobile.APPLY_DIRECT_EXIT"
        const val ACTION_APPLY_NETWORK_GUARD = "com.uacspoofer.mobile.APPLY_NETWORK_GUARD"
        const val ACTION_APPLY_DIRECT_WHITELIST = "com.uacspoofer.mobile.APPLY_DIRECT_WHITELIST"
        const val ACTION_ROUTE_MTU_PROBE = "com.uacspoofer.mobile.ROUTE_MTU_PROBE"
        const val ACTION_CANCEL_ROUTE_MTU_PROBE = "com.uacspoofer.mobile.CANCEL_ROUTE_MTU_PROBE"
        const val ACTION_REFRESH_LATENCY = "com.uacspoofer.mobile.REFRESH_LATENCY"
        const val EXTRA_ROUTE_PROBE_ID = "route_probe_id"

        private const val TAG = "UAC-SNI"
        private const val AUTO_FAILOVER_TRIES = 3
        private const val AUTO_SPEED_DELAY_MS = 20_000L
        private const val NOTIFICATION_CHANNEL = "uac_mci_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_DISCONNECT_REQUEST = 1002
        private const val NOTIFICATION_PAUSE_REQUEST = 1004
        private const val NOTIFICATION_CLOSE_REQUEST = 1003
        private const val STATS_INTERVAL_MS = 5_000L
        private const val NOTIFICATION_TRAFFIC_INTERVAL_MS = 1_000L
        private const val BATTERY_NOTIFICATION_INTERVAL_MS = 3_000L
        private const val MAX_LIGHT_DIRECT_CHECKS = 3
        private const val STATS_INTERVAL_SCREEN_OFF_MS = 15_000L
        private const val ADAPTIVE_STABILITY_WINDOW_MS = 60_000L
        private const val ADAPTIVE_PROBE_WARMUP_MS = 800L
        private const val TOR_WATCHDOG_INTERVAL_MS = 60_000L
        private const val POST_CONNECT_HEALTH_DELAY_MS = 8_000L
        private const val PREWARM_MIN_GAP_MS = 60_000L
        private const val PREWARM_TIMEOUT_MS = 4_000
        private const val NETWORK_WATCH_INTERVAL_MS = 3_000L
        private const val NETWORK_CHANGE_CONFIRMATIONS = 2
        private const val AI_ROUTE_SETTLE_MS = 2_500L
        private const val ROUTE_MTU_PROBE_WARMUP_MS = 300L
        private const val ROUTE_STATS_SETTLE_MS = 50L
        private const val ROUTE_VPN_NETWORK_TIMEOUT_MS = 5_000L
        private const val ROUTE_VPN_NETWORK_POLL_MS = 50L

    }
}

private data class RuntimeControlGate(
    val healthy: Boolean,
    val latencyMs: Long?,
    val detail: String,
)
