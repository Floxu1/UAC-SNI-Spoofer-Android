// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.os.SystemClock
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

internal class GateExit(private val context: Context, private val provider: DirectExitProvider) {
    private val label = if (provider == DirectExitProvider.RISEUP) "RiseupVPN" else "VPN Gate"
    private var connection: GateProcess? = null

    var activeRelay: String? = null
        private set

    suspend fun start(base: Int, port: Int, country: String, hours: Int, previous: String?, preferred: String?): String = withContext(Dispatchers.IO) {
        val rows = if (provider == DirectExitProvider.RISEUP) RiseupDirectory.candidates(context, base, country, previous, preferred)
        else orderExitRelays(GateDirectory.candidates(context, base, country, hours), previous, preferred)
        val baseIp = trace(base).first
        var last: Exception? = null
        for ((index, relay) in rows.take(3).withIndex()) {
            if (previous != null && index > 0) kotlinx.coroutines.delay(1_000L * index)
            val candidate = GateProcess(context)
            connection = candidate
            try {
                candidate.start(relay, base, port)
                val (ip, observed) = trace(port)
                check(ip != baseIp && observed.equals(relay.country, true)) { "Exit IP or country did not match " + relay.country }
                val began = SystemClock.elapsedRealtime()
                val bytes = withDirectHttps(URL("https://speed.cloudflare.com/__down?bytes=16384"), proxy(port)) { c ->
                    c.connectTimeout = 5000; c.readTimeout = 6000; c.useCaches = false
                    c.instanceFollowRedirects = false
                    check(c.responseCode == 200)
                    c.inputStream.use { input ->
                        val buffer = ByteArray(4096)
                        var size = 0
                        while (size < 16384) { val n = input.read(buffer); if (n < 0) break; size += n }
                        size
                    }
                }
                check(bytes == 16384) { "$label HTTPS payload truncated" }
                GateDirectory.record(context, provider, relay, bytes * 1000L / (SystemClock.elapsedRealtime() - began).coerceAtLeast(1))
                if (provider == DirectExitProvider.RISEUP) android.util.Log.i("UAC-Riseup", "Verified $observed changed_ip=true https_bytes=$bytes")
                AppLogRepository.info(LogSource.XRAY, "$label verified country=$observed HTTPS bytes=$bytes")
                activeRelay = relay.id
                return@withContext observed
            } catch (e: CancellationException) { candidate.stop(); connection = null; throw e }
            catch (e: Exception) {
                candidate.stop()
                connection = null
                // All candidates use the same local files. Retrying here would penalize healthy relays.
                if (e is OpenVpnLocalOptionsException) throw IOException("$label: ${e.message}", e)
                last = e
                AppLogRepository.warning(LogSource.XRAY, "$label relay failed (" + relay.country + "): " + e.message)
                GateDirectory.record(context, provider, relay, null)
            }
        }
        throw IOException("$label: " + last?.message, last)
    }

    private fun proxy(port: Int) = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
    private suspend fun trace(port: Int): Pair<String, String> =
        withDirectHttps(URL("https://www.cloudflare.com/cdn-cgi/trace"), proxy(port)) { c ->
            c.connectTimeout = 6000; c.readTimeout = 6000; c.useCaches = false; c.instanceFollowRedirects = false
            check(c.responseCode == 200) { "Exit lookup HTTP " + c.responseCode }
            val values = c.inputStream.bufferedReader().useLines { rows -> rows.take(48).associate { it.substringBefore('=') to it.substringAfter('=') } }
            val ip = values["ip"].orEmpty()
            val country = values["loc"].orEmpty()
            check(ip.matches(Regex("[0-9a-fA-F:.]{3,45}")) && country.matches(Regex("[A-Z]{2}"))) { "Invalid exit lookup" }
            ip to country
        }

    fun isRunning() = connection?.isRunning() == true
    fun stop() { connection?.stop(); connection = null }
}

internal fun orderExitRelays(rows: List<GateRelay>, previous: String?, preferred: String?): List<GateRelay> =
    rows.sortedWith(compareBy<GateRelay> { it.id == previous }.thenByDescending { it.id == preferred })
