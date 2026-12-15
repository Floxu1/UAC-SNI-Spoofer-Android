// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.net.VpnService
import com.uacspoofer.mobile.engine.pow.OobKeyFetch
import com.uacspoofer.mobile.engine.pow.PowEngineSettings
import com.uacspoofer.mobile.settings.SniCatalog
import org.json.JSONArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import android.os.SystemClock
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import com.uacspoofer.mobile.vpn.NetworkFingerprint
import com.uacspoofer.mobile.vpn.NetworkFingerprintResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

internal class DirectWireGuard(private val service: VpnService) {
    private companion object {
        val nativeWorkerLock = Any()
        var nativeWorker: Thread? = null
    }

    @Volatile private var worker: Thread? = null
    private val networkResolver by lazy { NetworkFingerprintResolver(service) }
    private var pendingVerification: Triple<NetworkFingerprint, String, JSONObject>? = null

    suspend fun start(settings: DirectEngineSettings, excludedCarrierIp: String?): Int {
        pendingVerification = null
        val directory = File(service.filesDir, "direct-wireguard")
        val androidIdentity = File(directory, "android-carrier.toml")
        val needsEnrollment = !androidIdentity.isFile
        val extra = if (needsEnrollment) 25_000L else 0L
        return withTimeoutOrNull(settings.scanMode.startupTimeoutMs + extra) {
            tryRememberedProfile(settings, excludedCarrierIp)?.let { return@withTimeoutOrNull it }
            val androidFirst = androidIdentity.isFile || !File(directory, "carrier.toml").isFile
            suspend fun attempt(android: Boolean): Int {
                if (android) prepareAndroidIdentity()
                return startProfile(settings, excludedCarrierIp, androidBootstrap = android)
            }
            startDirectH2WithFallback(
                allowRetry = true,
                startPrimary = { attempt(androidFirst) },
                startWithoutFragments = { attempt(!androidFirst) },
            )
        } ?: error("Direct carrier startup budget expired")
    }

    private suspend fun prepareAndroidIdentity() {
        val directory = File(service.filesDir, "direct-wireguard")
        check(directory.isDirectory || directory.mkdirs()) { "Could not create Direct identity directory" }
        val carrier = File(directory, "android-carrier.toml")
        if (carrier.isFile) return
        val temp = File.createTempFile("enroll-", ".tmp", directory)
        try {
            val issued = withTimeoutOrNull(25_000L) {
                runInterruptible(Dispatchers.IO) { OobKeyFetch.tryFetch(temp, service) }
            } == true
            if (issued) {
                check(temp.renameTo(carrier)) { "Could not save Direct identity" }
                AppLogRepository.info(LogSource.XRAY, "Direct Android carrier identity enrolled")
            } else AppLogRepository.info(LogSource.XRAY, "Direct Android enrollment unavailable; trying native enrollment")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogRepository.warning(LogSource.XRAY, "Direct Android enrollment unavailable: " + e.javaClass.simpleName)
        } finally {
            temp.delete()
        }
    }

    private suspend fun tryRememberedProfile(settings: DirectEngineSettings, excludedCarrierIp: String?): Int? {
        if (!settings.learnRoutes) return null
        val remembered = DirectH2Profiles.find(service, captureNetwork(), excludedCarrierIp)
        if (remembered == null) {
            AppLogRepository.debug(LogSource.XRAY, "Direct fallback decision: no verified H2 profile for this network")
            return null
        }
        currentCoroutineContext().ensureActive()
        DirectStatusStore.update(DirectPhase.BUILDING, 10, "Trying a verified route")
        return try {
            startProfile(settings, excludedCarrierIp, remembered = remembered)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IllegalStateException) {
            val reason = when (error.message) {
                "Network changed before trying verified H2 route" -> "network_changed"
                "Verified H2 identity is missing or was changed since the last successful connection" -> "identity_changed_or_missing"
                "other: Verified HTTP/2 identity is missing or invalid" -> "identity_unreadable"
                else -> "native_startup_failed"
            }
            AppLogRepository.warning(
                LogSource.XRAY,
                "Direct fallback decision: remembered ${remembered.source} H2 route failed reason=$reason; returning to route search",
            )
            null
        }
    }

    fun rememberVerifiedCompatibilityRoute() {
        val verified = pendingVerification
        pendingVerification = null
        if (verified != null) {
            val (original, peer, options) = verified
            val current = captureNetwork()
            if (current != null && original.isSameUnderlyingNetwork(current) && original.powStorageKey() == current.powStorageKey()) {
                runCatching { DirectH2Profiles.save(service, current, "direct", peer, options) }
                    .onSuccess {
                        AppLogRepository.debug(LogSource.XRAY, "Direct learned H2 route: peer=$peer payload_verified=true")
                    }
                    .onFailure {
                        AppLogRepository.debug(LogSource.XRAY, "Direct verified H2 route could not be recorded")
                    }
            }
        }

    }

    private fun captureNetwork(): NetworkFingerprint? =
        runCatching { networkResolver.capture() }.getOrNull()?.takeIf { it.networkHandle >= 0L }

    private suspend fun startProfile(
        settings: DirectEngineSettings,
        excludedCarrierIp: String?,
        remembered: DirectH2Profiles.Profile? = null,
        androidBootstrap: Boolean = false,
    ): Int {
        val profile = when {
            remembered != null -> "verified_${remembered.source}_h2"
            androidBootstrap -> "android_direct_h2"
            excludedCarrierIp != null -> "alternate_carrier"
            else -> "primary"
        }
        val scanMode = if (androidBootstrap || remembered != null) DirectScanMode.TURBO else settings.scanMode
        val fragmentation = remembered?.settings?.optBoolean("h2_fragmentation")
            ?: (!androidBootstrap && (settings.adaptiveClientHello || settings.fragmentEnabled))
        val startupBudgetMs = when {
            androidBootstrap -> settings.scanMode.startupTimeoutMs / 2
            remembered != null -> 20_000L
            else -> scanMode.startupTimeoutMs / 2
        }
        val startedAt = SystemClock.elapsedRealtime()
        val network = captureNetwork()
        if (remembered != null) {
            check(remembered.networkKey == network?.powStorageKey()) { "Network changed before trying verified H2 route" }
        }
        val learned = remembered ?: if (settings.learnRoutes && scanMode != DirectScanMode.DEEP)
            DirectH2Profiles.find(service, network, excludedCarrierIp) else null
        val preferredPeer = learned?.peer
        // Public H2 seed already shipped in Aether's MASQUE_SEEDS. Full discovery runs alongside it.
        val warmPeer = preferredPeer ?: if (androidBootstrap) "162.159.199.2:443" else null
        AppLogRepository.info(
            LogSource.XRAY,
            "Direct native startup: profile=$profile scan=${scanMode.id} h2_fragmentation=$fragmentation " +
                "budget_ms=$startupBudgetMs excluded_ip=${excludedCarrierIp ?: "none"} " +
                "transport=${network?.transport ?: "unknown"} carrier=${network?.carrierClass ?: "unknown"} " +
                "peer=${remembered?.peer ?: warmPeer ?: "auto"} h2_fingerprint=${remembered?.settings?.optString("h2_fingerprint")?.ifBlank { "default" } ?: "default"} " +
                "h2_identity=direct",
        )
        if (network != null) {
            AppLogRepository.debug(
                LogSource.XRAY,
                "Direct network: mtu=${network.mtu} ipv4=${network.hasIpv4} ipv6=${network.hasIpv6} " +
                    "validated=${network.validated} captive_portal=${network.captivePortal} dns_count=${network.dnsCount}",
            )
        }
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val directory = File(service.filesDir, "direct-wireguard")
        check(directory.isDirectory || directory.mkdirs()) { "Could not create the WireGuard identity directory" }
        val carrier = File(directory, "android-carrier.toml").takeIf {
            (androidBootstrap || remembered?.settings?.optBoolean("direct_android_identity") == true) && it.isFile
        } ?: File(directory, "carrier.toml")
        val config = JSONObject()
            .put("config_path", carrier.absolutePath)
            .put("wireguard_config_path", File(directory, "wireguard.toml").absolutePath)
            .put("protocol", "masque")
            .put("masque_transport", "h2")
            .put("direct_h2_sni", settings.masqueH2Sni)
            .apply {
                if (settings.masqueH2Sni == PowEngineSettings.MASQUE_SNI_AUTO) {
                    put("pow_h2_candidates", JSONArray(SniCatalog.all))
                    learned?.settings?.optString("direct_verified_sni")?.takeIf { it in SniCatalog.all }
                        ?.let { put("pow_h2_sni", it) }
                }
            }
            .put("scan_mode", scanMode.id)
            .put("direct_retry_skip_ip", excludedCarrierIp)
            .put("direct_preferred_peer", warmPeer)
            .apply {
                if (androidBootstrap) {
                    put("tls_curve_preset", "chrome")
                    put("perf_profile", "high")
                    put("h2_large_windows", true)
                    put("h2_socket_tuning", true)
                }
            }
            .put("listen", "127.0.0.1:$port")
            .put("h2_fragmentation", fragmentation)
            .put("api_camo", "auto")
            .put("log_level", "info")
            .apply { remembered?.applyTo(this) }
        val (task, previousLog) = synchronized(nativeWorkerLock) {
            check(nativeWorker?.isAlive != true) { "Previous Direct WireGuard session is still stopping" }
            DirectNative.attach(service)
            val baseline = DirectNative.lastLog()
            DirectStatusStore.beginIpScan()
            val newWorker = Thread({ DirectNative.startProxy(config.toString()) }, "direct-wireguard")
            worker = newWorker
            nativeWorker = newWorker
            try {
                newWorker.start()
            } catch (error: Throwable) {
                worker = null
                nativeWorker = null
                DirectNative.detach()
                throw error
            }
            newWorker to baseline
        }
        var lastLog = previousLog
        fun collectProgress() {
            val log = DirectNative.lastLog()
            if (log == lastLog) return
            lastLog = log
            DirectIpScan.fromNativeLog(log)?.let(DirectStatusStore::updateIpScan)
        }
        var budgetExpired = false
        try {
            val ready = withTimeoutOrNull(startupBudgetMs) {
                while (task.isAlive) {
                    collectProgress()
                    if (DirectNative.isReady() && runCatching {
                            Socket().use { it.connect(InetSocketAddress(loopback, port), 250) }
                        }.isSuccess
                    ) return@withTimeoutOrNull true
                    delay(200)
                }
                false
            }
            budgetExpired = ready == null
            collectProgress()
            check(ready == true) {
                if (budgetExpired) "Direct carrier startup budget expired"
                else DirectNative.lastError().ifBlank { "WireGuard over Direct did not become ready" }
            }
            val peer = DirectIpScan.selectedCarrierIp(lastLog)
            if (peer != null && network != null) {
                val verified = JSONObject(config.toString()).put("direct_android_identity", carrier.name == "android-carrier.toml")
                DirectIpScan.selectedSni(lastLog)?.let { verified.put("direct_verified_sni", it) }
                pendingVerification = Triple(network, peer, verified)
            }
            AppLogRepository.success(
                LogSource.XRAY,
                "Direct native ready: profile=$profile peer=${peer ?: "unknown"} h2=ok wireguard=ok socks=ready " +
                    "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}",
            )
            lastLog.lineSequence().lastOrNull { it.startsWith("Direct range summary:") }?.let {
                AppLogRepository.debug(LogSource.XRAY, it)
            }
            return port
        } catch (error: Throwable) {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            stopWorker(task)
            if (error !is CancellationException) {
                AppLogRepository.warning(
                    LogSource.XRAY,
                    "Direct native startup failed: profile=$profile elapsed_ms=$elapsed budget_expired=$budgetExpired",
                )
                val snapshot = runCatching { DirectNative.lastLog() }.getOrDefault("")
                    .takeUnless { it == previousLog }.orEmpty()
                directStartupReport(snapshot).forEach { AppLogRepository.debug(LogSource.XRAY, it) }
            }
            throw error
        }
    }

    fun isRunning() = worker?.isAlive == true && DirectNative.isRunning()

    fun selectedCarrierIp(): String? = DirectIpScan.selectedCarrierIp(DirectNative.lastLog())

    fun stop() {
        worker?.let(::stopWorker)
    }

    private fun stopWorker(task: Thread) {
        synchronized(nativeWorkerLock) {
            if (worker !== task || nativeWorker !== task) return
            val deadline = SystemClock.elapsedRealtime() + 2_000L
            while (task.isAlive) {
                DirectNative.stop()
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                task.join(minOf(remaining, 100L))
            }
            if (!task.isAlive) {
                DirectNative.detach()
                worker = null
                nativeWorker = null
            } else {
                AppLogRepository.warning(LogSource.XRAY, "Direct native worker still stopping")
            }
        }
    }
}

internal fun directStartupReport(snapshot: String): List<String> {
    val stage = snapshot.lineSequence().lastOrNull { it.startsWith("Direct startup stage=") }
    val rangeSummary = snapshot.lineSequence().lastOrNull { it.startsWith("Direct range summary:") }
    val identity = snapshot.lineSequence().lastOrNull { it.startsWith("Direct H2 identity source=") }
    val byAddress = snapshot.lineSequence()
        .filter { it.startsWith("Direct candidate ") }
        .toList().asReversed()
        .distinctBy { it.removePrefix("Direct candidate ").substringBefore(' ') }
        .asReversed()
    val known = byAddress.filter { it.removePrefix("Direct candidate ").substringAfter(' ').startsWith("known ") }
    // Include the first cached candidates even if later ranked attempts fill the remaining log.
    val priority = (known.take(4) + known.takeLast(4)).distinct()
    val recent = byAddress.asReversed().filterNot { it in priority }.take(12 - priority.size).asReversed()
    return listOfNotNull(identity, stage, rangeSummary) + priority + recent
}

internal suspend fun startDirectH2WithFallback(
    allowRetry: Boolean,
    startPrimary: suspend () -> Int,
    startWithoutFragments: suspend () -> Int,
    startRemembered: suspend () -> Int? = { null },
): Int = try {
    startPrimary()
} catch (error: IllegalStateException) {
    val reason = error.message.orEmpty()
    val routeCode = reason.substringBefore(':').removePrefix("direct_route/")
    val retryableRoute = reason.startsWith("direct_route/") &&
        routeCode !in setOf("cancelled", "permission_denied", "native_error")
    val carrierFailed = retryableRoute || reason.startsWith("api:") || reason.startsWith("masque:") || reason.startsWith("tls:") ||
        reason == "other: No usable Direct WireGuard path" || reason == "Direct carrier startup budget expired" ||
        reason.startsWith("other: WireGuard dataplane verify timed out", ignoreCase = true)
    if (error is CancellationException || !carrierFailed) throw error
    currentCoroutineContext().ensureActive()
    startRemembered() ?: if (allowRetry) startWithoutFragments() else throw error
}
