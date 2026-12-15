package com.uacspoofer.mobile.engine.sni

import android.content.Context
import android.system.Os
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.direct.DirectH2Profiles
import com.uacspoofer.mobile.engine.direct.ipv4H2Peer
import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.vpn.NetworkFingerprintResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class SniRoute(
    val engine: EngineMode,
    val network: Long,
    val fingerprint: String,
    val peer: String,
    val options: String,
    val identity: File,
    val revision: String,
    val parallelism: Int,
    val alternatives: List<String>,
    val preferred: String?,
) {
    val fixedPeer get() = peer.takeIf { engine == EngineMode.UAC_POW || engine == EngineMode.UAC_DIRECT }

    fun request(names: List<String>): String = JSONObject()
        .apply { if (fixedPeer != null) put("mode", "pow_windows") }
        .put("peer", peer)
        .apply { if (fixedPeer == null) put("alternate", alternatives.firstOrNull()) }
        .put("parallelism", parallelism)
        .put("config", JSONObject(options))
        .put("names", JSONArray(names))
        .toString()

    fun isCurrent(resolver: NetworkFingerprintResolver): Boolean {
        val now = resolver.capture()
        val key = now.powStorageKey()
        return now.networkHandle == network && key == fingerprint &&
            identity.isFile && revision == revisionOf(identity)
    }

    companion object {
        private fun revisionOf(file: File) = runCatching {
            val stat = Os.stat(file.absolutePath)
            "${stat.st_ino}:${stat.st_size}:${file.lastModified()}"
        }.getOrNull()

        fun resolve(
            context: Context, engine: EngineMode, resolver: NetworkFingerprintResolver, single: String?,
        ): SniRoute {
            val pow = engine == EngineMode.UAC_POW
            if (!pow && engine != EngineMode.UAC_DIRECT) throw ScanFailure(ScanStatus.UNAVAILABLE)
            val network = resolver.capture()
            if (network.networkHandle <= 0L) throw ScanFailure(ScanStatus.NO_NETWORK)
            val key = network.powStorageKey() ?: throw ScanFailure(ScanStatus.NO_NETWORK)
            val profile = DirectH2Profiles.find(context, network, null, pow)
            val directory = File(context.filesDir, "direct-wireguard")
            val android = File(directory, "android-carrier.toml")
            val legacy = File(directory, "carrier.toml")
            val powFile = PowCoreConfig.identityPath(context)
            val preferred = if (profile?.settings?.optBoolean("direct_android_identity") == true) android else legacy
            val identity = if (pow) powFile else listOfNotNull(
                preferred.takeIf { profile != null }, android, legacy, powFile,
            ).firstOrNull { it.isFile } ?: throw ScanFailure(ScanStatus.NO_IDENTITY)
            if (!identity.isFile) throw ScanFailure(ScanStatus.NO_IDENTITY)
            val revision = revisionOf(identity) ?: throw ScanFailure(ScanStatus.INVALID_IDENTITY)
            val saved = profile?.takeIf { pow || identity == preferred }
            val powSettings = if (pow) PowEngineStore.get(context).snapshot() else null
            val directSettings = if (!pow) DirectEngineStore.get(context).snapshot() else null
            val selected = powSettings?.masqueH2Sni ?: directSettings?.masqueH2Sni
            val config = JSONObject()
                .put("protocol", "masque")
                .put("masque_transport", "h2")
                .put("config_path", identity.absolutePath)
            when {
                saved != null -> {
                    saved.applyTo(config)
                    config.remove("forced_peer")
                }
                pow -> {
                    val settings = checkNotNull(powSettings)
                    val outer = JSONObject(PowCoreConfig.chainOuterJson(
                        context, "masque", settings,
                        mci = PowCoreConfig.usesMciFirewall(context, settings),
                    ))
                    listOf("h2_fragmentation", "h2_fingerprint", "tls_curve_preset", "h2_large_windows",
                        "h2_socket_tuning", "perf_profile",
                    ).forEach { name -> outer.opt(name)?.let { config.put(name, it) } }
                }
                else -> {
                    val settings = checkNotNull(directSettings)
                    val bootstrap = identity == android
                    config.put("h2_fragmentation", !bootstrap && (settings.adaptiveClientHello || settings.fragmentEnabled))
                    if (bootstrap) {
                        config.put("tls_curve_preset", "chrome").put("perf_profile", "high")
                            .put("h2_large_windows", true).put("h2_socket_tuning", true)
                    }
                }
            }
            val history = PowCoreConfig.historyFile(context.filesDir, key)
            val peer = powPeer(saved?.peer, history)
            return SniRoute(
                engine, network.networkHandle, key, peer, config.toString(), identity, revision,
                3, emptyList(), selected,
            )
        }

        internal fun powPeer(profile: String?, history: File): String {
            profile?.let(::ipv4H2Peer)?.let { return it }
            val peers = runCatching { JSONObject(history.readText()).optJSONArray("peers") }.getOrNull()
            if (peers != null) for (index in 0 until peers.length()) {
                ipv4H2Peer(peers.optString(index))?.let { return it }
            }
            return "162.159.198.2:443"
        }

        internal fun parallelism(downKbps: Int, upKbps: Int, lowRam: Boolean): Int = when {
            downKbps in 1..900 || upKbps in 1..180 -> 8
            lowRam -> 10
            downKbps in 1..3500 || upKbps in 1..600 -> 14
            downKbps in 1..9000 || upKbps in 1..1200 -> 18
            downKbps <= 0 -> 20
            else -> 24
        }

        private data class Peers(val preferred: String?, val peers: List<String>)

        internal fun savedPeer(file: File, key: String, name: String? = null): String? {
            val result = savedPeers(file, key, name)
            return result.preferred ?: result.peers.firstOrNull()
        }

        private fun savedPeers(file: File, key: String, name: String?): Peers {
            val data = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return Peers(null, emptyList())
            val routes = data.optJSONArray("routes")
            var preferred: String? = null
            val candidates = linkedSetOf<String>()
            if (routes != null) for (i in 0 until routes.length()) {
                val pair = routes.optJSONArray(i) ?: continue
                if (pair.optString(0) != key) continue
                val route = pair.optJSONObject(1) ?: continue
                val peer = ipv4H2Peer(route.optString("peer")) ?: continue
                if (preferred == null && name == route.optString("sni")) preferred = peer
                candidates.add(peer)
            }
            val peers = data.optJSONArray("peers")
            if (peers != null) for (i in 0 until peers.length()) {
                ipv4H2Peer(peers.optString(i))?.let(candidates::add)
            }
            return Peers(preferred, candidates.toList())
        }
    }
}
