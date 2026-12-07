package com.uacspoofer.mobile.engine.pow

import org.json.JSONException
import org.json.JSONObject

internal object PowPsiphonEntries {
    fun select(raw: String, config: JSONObject): String {
        val protocols = config.optJSONArray("LimitTunnelProtocols") ?: return raw
        val allowed = (0 until protocols.length()).map(protocols::getString)
        val manual = config.optBoolean("DisableTactics")
        if (manual && allowed.isNotEmpty()) {
            val capabilities = allowed.map { it.removeSuffix("-OSSH") }.toSet()
            val source = if (config.has("MeekSNIServerName")) directFronts(raw) else raw
            return source.lineSequence().filter { supportsAny(it, capabilities) }.joinToString("\n")
        }
        if (allowed.isEmpty() || allowed.any { !it.startsWith("FRONTED-MEEK") }) return raw

        if (config.optString("UpstreamProxyURL") == "socks5://127.0.0.1:${PowCoreConfig.CHAIN_SOCKS_PORT}" &&
            !config.has("MeekSNIServerName")
        ) {
            val tcpCapabilities = allowed.filter(PowPsiphonProtocols.CHAINABLE::contains)
                .map { it.removeSuffix("-OSSH") }.toSet()
            return raw.lineSequence().filter { supportsAny(it, tcpCapabilities) }.joinToString("\n")
        }

        // Preserve the existing bootstrap policy on direct carrier connections.
        return directFronts(raw)
    }

    private fun directFronts(raw: String): String {
        return raw.lineSequence()
            .filter { "636c6f7564666c617265" in it || "666173746c79" in it }
            .joinToString("\n").ifBlank { raw }
    }

    /** Public front domains for the short diagnostic IDs emitted by ActiveTunnel. */
    @OptIn(ExperimentalStdlibApi::class)
    fun frontDomains(entries: String): Map<String, String> = buildMap {
        for (line in entries.lineSequence()) {
            val item = runCatching {
                val json = JSONObject(line.hexToByteArray().decodeToString().split(' ', limit = 5)[4])
                val front = json.optString("meekFrontingDomain").takeIf { it.matches(Regex("[A-Za-z0-9.-]{1,253}")) }
                    ?: return@runCatching null
                val mac = javax.crypto.Mac.getInstance("HmacSHA256")
                mac.init(javax.crypto.spec.SecretKeySpec(json.getString("webServerSecret").toByteArray(), "HmacSHA256"))
                val tag = android.util.Base64.encodeToString(mac.doFinal(json.getString("ipAddress").toByteArray()), android.util.Base64.NO_WRAP)
                tag.take(8) to front
            }.getOrNull()
            if (item != null) put(item.first, item.second)
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun supportsAny(line: String, allowed: Set<String>): Boolean {
        // Legacy server entries contain four space-delimited fields before the signed JSON.
        // Decode only for selection. Always pass the original entry verbatim to Psiphon.
        return try {
            val decoded = line.hexToByteArray().decodeToString()
            val json = decoded.split(' ', limit = 5).getOrNull(4) ?: return false
            val capabilities = JSONObject(json).getJSONArray("capabilities")
            (0 until capabilities.length()).any {
                val capability = capabilities.optString(it)
                capability.removeSuffix("-PASSTHROUGH-v2").removeSuffix("-PASSTHROUGH") in allowed ||
                    ("TLS" in allowed && (capability == "UNFRONTED-MEEK-HTTPS-PASSTHROUGH-v2" ||
                        capability == "UNFRONTED-MEEK-SESSION-TICKET-PASSTHROUGH-v2"))
            }
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: JSONException) {
            false
        }
    }
}
