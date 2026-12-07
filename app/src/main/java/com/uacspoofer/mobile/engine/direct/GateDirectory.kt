// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

internal data class GateRelay(val ip: String, val port: Int, val country: String, val score: Long, val config: String, val serverName: String = "opengw.net") {
    val id get() = "$ip:$port"
}

internal object GateDirectory {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val WEEK = 7 * 24 * 3_600_000L
    val countries = MutableStateFlow<List<String>>(emptyList())
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("direct_gate_directory", Context.MODE_PRIVATE)
    fun loadCountries(ctx: Context) {
        val p = prefs(ctx)
        val age = System.currentTimeMillis() - p.getLong("updated", 0)
        countries.value = if (age in 0..WEEK) p.getStringSet("countries", emptySet()).orEmpty().sorted()
        else if (System.currentTimeMillis() - SEED_AT in 0..WEEK) SEED_COUNTRIES else emptyList()
    }

    suspend fun candidates(ctx: Context, basePort: Int, country: String, hours: Int): List<GateRelay> = withContext(Dispatchers.IO) {
        val directory = AtomicFile(File(ctx.noBackupFilesDir, "direct-gate.csv"))
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val age = now - p.getLong("updated", 0)
        fun cached() = runCatching { directory.openRead().use { parse(it.readBytes()) } }.getOrDefault(emptyList())
        var rows = if (age in 0..hours * 3_600_000L) cached() else emptyList()
        if (rows.isEmpty()) {
            try {
                val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", basePort))
                val bytes = withDirectHttps(URL("https://www.vpngate.net/api/iphone/"), proxy) { conn ->
                    conn.connectTimeout = 6_000
                    conn.readTimeout = 10_000
                    conn.instanceFollowRedirects = false
                    check(conn.responseCode == 200) { "VPN Gate directory HTTP " + conn.responseCode }
                    conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16_384)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            check(out.size() + n <= MAX_BYTES) { "VPN Gate directory too large" }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }
                rows = parse(bytes)
                check(rows.isNotEmpty()) { "VPN Gate directory contained no supported TCP relays" }
                val file = directory.startWrite()
                try { file.write(bytes); directory.finishWrite(file) } catch (e: Exception) { directory.failWrite(file); throw e }
                val codes = rows.map { it.country }.toSet()
                p.edit().putLong("updated", now).putStringSet("countries", codes).apply()
                countries.value = codes.sorted()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                rows = if (age in 0..WEEK) cached() else emptyList()
                if (rows.isEmpty() && now - SEED_AT in 0..WEEK) {
                    rows = ctx.assets.open("direct/gate-seed.csv.gz").use { src -> GZIPInputStream(src).use { parse(it.readBytes()) } }
                }
                if (rows.isEmpty()) throw IllegalStateException("VPN Gate directory unavailable: " + e.message, e)
            }
        }
        val candidates = rows.filter { country.isBlank() || it.country.equals(country, true) }
        check(candidates.isNotEmpty()) { "No current VPN Gate TCP relay for $country" }
        ranked(candidates, p, now)
    }

    internal fun ranked(candidates: List<GateRelay>, p: android.content.SharedPreferences, now: Long) =
        candidates.sortedWith(compareBy<GateRelay> { p.getLong("failed/" + it.id, 0) > now - 900_000 }
            .thenByDescending { p.getLong("good/" + it.id, 0) > now - WEEK }
            .thenByDescending { p.getLong("rate/" + it.id, 0) }.thenByDescending { it.score })

    fun record(ctx: Context, provider: DirectExitProvider, relay: GateRelay, rate: Long?) {
        val p = if (provider == DirectExitProvider.RISEUP) RiseupDirectory.prefs(ctx) else prefs(ctx)
        val edit = p.edit()
        val now = System.currentTimeMillis()
        if (rate == null) edit.putLong("failed/" + relay.id, now)
        else {
            val old = p.getLong("rate/" + relay.id, rate)
            edit.putLong("good/" + relay.id, now).putLong("rate/" + relay.id, (old + rate) / 2).remove("failed/" + relay.id)
        }
        for ((key, timestamp) in p.all) {
            if ((key.startsWith("failed/") || key.startsWith("good/")) && timestamp is Long && now - timestamp > WEEK) {
                edit.remove(key)
                if (key.startsWith("good/")) edit.remove("rate/" + key.substringAfter('/'))
            }
        }
        edit.apply()
    }

    private val ipv4 = Regex("""(?:[0-9]{1,3}\.){3}[0-9]{1,3}""")
    private val whitespace = Regex("\\s+")
    private val countryCode = Regex("[A-Z]{2}")
    private val blocks = listOf("ca", "cert", "key").associateWith { name ->
        Regex("(?ms)^<$name>\\s*(-----BEGIN [A-Z ]+-----[A-Za-z0-9+/=\\s-]+-----END [A-Z ]+-----)\\s*</$name>")
    }

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    internal fun parse(data: ByteArray): List<GateRelay> {
        if (data.size > MAX_BYTES) return emptyList()
        val lines = data.toString(Charsets.UTF_8).lineSequence()
        return lines.filter { it.isNotEmpty() && it[0] !in "#*" && it.length <= 65_536 }.mapNotNull { line ->
            val head = line.split(',', limit = 8)
            if (head.size != 8) return@mapNotNull null
            val ip = head[1]
            val code = head[6]
            if (!ipv4.matches(ip) || !countryCode.matches(code)) return@mapNotNull null
            val octets = ip.split('.').map { it.toInt() }
            if (octets.any { it > 255 } || octets[0] in listOf(0, 10, 127) || octets[0] >= 224 ||
                (octets[0] == 169 && octets[1] == 254) || (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 192 && octets[1] == 168) || (octets[0] == 100 && octets[1] in 64..127)) return@mapNotNull null
            val config = runCatching { kotlin.io.encoding.Base64.decode(line.substringAfterLast(',').trim()).toString(Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
            val fields = config.lineSequence().map { it.trim() }.filter { it.startsWith("proto ") || it.startsWith("remote ") }.map { it.split(whitespace) }.toList()
            if (fields.singleOrNull { it.first() == "proto" }?.getOrNull(1) !in listOf("tcp", "tcp-client", "tcp4-client")) return@mapNotNull null
            val remote = fields.singleOrNull { it.first() == "remote" } ?: return@mapNotNull null
            val port = remote.getOrNull(2)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return@mapNotNull null
            if (remote.getOrNull(1) != ip) return@mapNotNull null
            val profile = StringBuilder("client\ndev tun\nproto tcp-client\nremote $ip $port\nremote-cert-tls server\nverify-x509-name opengw.net name\ntls-version-min 1.2\ndata-ciphers AES-256-GCM:AES-128-GCM:AES-128-CBC\ndata-ciphers-fallback AES-128-CBC\nauth SHA1\nnobind\nauth-nocache\nconnect-retry-max 1\nconnect-timeout 7\nverb 3\n")
            for ((name, pattern) in blocks) {
                val pem = pattern.find(config)?.groupValues?.get(1) ?: return@mapNotNull null
                profile.append("<$name>\n$pem\n</$name>\n")
            }
            GateRelay(ip, port, code.lowercase(java.util.Locale.US), head[2].toLongOrNull() ?: 0, profile.toString())
        }.distinctBy { it.id }.take(256).toList()
    }

    private const val SEED_AT = 1795877922809L
    private val SEED_COUNTRIES = listOf("in", "jp", "kr", "ro", "ru", "th", "us", "vn")
}
