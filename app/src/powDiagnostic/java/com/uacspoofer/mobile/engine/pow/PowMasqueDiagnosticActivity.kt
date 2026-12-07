package com.uacspoofer.mobile.engine.pow

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicBoolean

/** Local test activity included only in the opt-in lab APK. */
class PowMasqueDiagnosticActivity : ComponentActivity() {
    private val interrupted = AtomicBoolean()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val label = TextView(this).apply { text = "MASQUE H2 diagnostic" }
        val stop = Button(this).apply {
            text = "Stop test"
            setOnClickListener { interrupt() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
            addView(label)
            addView(stop)
        })
        val transport = intent.getStringExtra("transport") ?: "wifi"
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { runTest(transport) }
                label.text = if (interrupted.get()) "Test stopped" else "Test finished"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "STOP ${error.message}")
                label.text = error.message
            } finally {
                stop.isEnabled = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    override fun onDestroy() {
        interrupt()
        super.onDestroy()
    }

    private fun interrupt() {
        interrupted.set(true)
        AetherNative.stop()
    }

    private fun runTest(transport: String) {
        val required = when (transport) {
            "wifi" -> NetworkCapabilities.TRANSPORT_WIFI
            "cellular" -> NetworkCapabilities.TRANSPORT_CELLULAR
            else -> error("Unknown diagnostic transport")
        }
        val manager = getSystemService(ConnectivityManager::class.java)
        val network = checkNotNull(manager.activeNetwork) { "No active physical network" }
        fun matches(): Boolean {
            val caps = manager.getNetworkCapabilities(network) ?: return false
            return manager.activeNetwork == network && caps.hasTransport(required) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        check(matches()) { "The requested physical network is unavailable or a VPN is active" }
        check(manager.bindProcessToNetwork(network)) { "Couldn't bind diagnostic sockets to the phone network" }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lost: Network) {
                if (lost == network) interrupt()
            }
            override fun onAvailable(current: Network) {
                if (current != network) interrupt()
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
        } catch (error: Exception) {
            manager.bindProcessToNetwork(null)
            throw error
        }
        try {
            val identity = PowCoreConfig.identityPath(this)
            check(identity.isFile) { "The existing WARP identity is unavailable" }
            val identityStamp = identity.lastModified() to identity.length()
            Log.i(TAG, "BEGIN transport=$transport network=${network.networkHandle} TLS=WebPKI fingerprint=default fragmentation=off")
            for (family in listOf("v4", "v6")) {
                val completeRounds = mutableListOf<JSONObject>()
                for (round in 0..2) {
                    if (interrupted.get() || !matches()) break
                    val link = checkNotNull(manager.getLinkProperties(network))
                    val path = ipPath(link, family)
                    if (path == null) {
                        Log.i(TAG, "UNAVAILABLE family=$family reason=no_route")
                        break
                    }
                    check(identityStamp == (identity.lastModified() to identity.length())) { "WARP identity changed during the test" }
                    Log.i(TAG, "ROUND transport=$transport family=$family path=$path round=${round + 1}")
                    val config = JSONObject()
                        .put("protocol", "masque")
                        .put("masque_transport", "h2")
                        .put("config_path", identity.absolutePath)
                        .put("ip_scan", family)
                        .put("ip_scan_strict", true)
                        .put("pow_diagnostic_round", round)
                    val status = AetherNative.startProxy(config.toString())
                    val comparable = !interrupted.get() && matches() &&
                        path == manager.getLinkProperties(network)?.let { ipPath(it, family) } &&
                        identityStamp == (identity.lastModified() to identity.length())
                    if (!comparable) {
                        Log.i(TAG, "DISCARDED family=$family round=${round + 1} reason=network_identity_or_cancellation")
                        break
                    }
                    check(status == 0) { AetherNative.lastError().ifBlank { "Diagnostic core failed" } }
                    val response = JSONObject(AetherNative.lastResult())
                    val rows = response.getJSONArray("rows")
                    check(response.getInt("round") == round + 1 && rows.length() == 6) { "Incomplete diagnostic round" }
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i).put("path", path)
                        completeRounds += row
                        Log.i(TAG, "RESULT $row")
                    }
                }
                summarize(completeRounds)
            }
            Log.i(TAG, if (interrupted.get()) "END stopped" else "END complete")
        } finally {
            manager.unregisterNetworkCallback(callback)
            manager.bindProcessToNetwork(null)
        }
    }

    private fun ipPath(link: LinkProperties, family: String): String? {
        val addresses = link.linkAddresses.map { it.address }
        return when {
            family == "v6" && addresses.any { it is Inet6Address && !it.isLinkLocalAddress && !it.isLoopbackAddress } &&
                link.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address } -> "IPv6"
            family == "v4" && addresses.any { it is Inet4Address && !it.isLinkLocalAddress } &&
                link.routes.any { it.isDefaultRoute && it.destination.address is Inet4Address } -> "IPv4_native"
            family == "v4" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && link.nat64Prefix != null -> "IPv4_CLAT_expected"
            else -> null
        }
    }

    private fun summarize(rows: List<JSONObject>) {
        rows.groupBy { it.getString("peer") }.forEach { (peer, group) ->
            val ranked = group.groupBy { it.getString("sni") }.map { (sni, attempts) ->
                val elapsed = attempts.mapNotNull {
                    val timing = it.getJSONObject("timings")
                    timing.optLong("https_total_ms", -1L).takeIf { ms ->
                        ms >= 0 && it.getBoolean("complete") && timing.getBoolean("certificate_verified")
                    }
                }.sorted()
                val midpoint = elapsed.size / 2
                val median = if (elapsed.isEmpty()) null else (elapsed[(elapsed.size - 1) / 2] + elapsed[midpoint]) / 2
                JSONObject().put("sni", sni).put("peer", peer).put("path", attempts.first().getString("path"))
                    .put("attempts", attempts.size).put("successes", elapsed.size).put("median_ms", median ?: JSONObject.NULL)
            }.sortedWith(compareByDescending<JSONObject> { it.getInt("successes") }.thenBy { it.optLong("median_ms", Long.MAX_VALUE) })
            ranked.forEach { Log.i(TAG, "SUMMARY $it") }
        }
    }

    private companion object {
        const val TAG = "UAC-MASQUE-TEST"
    }
}
