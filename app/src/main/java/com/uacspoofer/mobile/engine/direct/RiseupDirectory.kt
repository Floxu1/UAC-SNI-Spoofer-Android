// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

internal object RiseupDirectory {
    private const val ORIGIN = "https://api.black.riseup.net"
    private const val DAY = 86_400_000L
    // Initial country choices from Riseup's EIP directory. Every connection reconciles with the directory.
    private val initialCountries = listOf("ca", "fr", "nl", "us")
    val countries = MutableStateFlow(initialCountries)
    internal fun prefs(ctx: Context) = ctx.getSharedPreferences("direct_riseup", Context.MODE_PRIVATE)

    fun loadCountries(ctx: Context) {
        val p = prefs(ctx)
        if (System.currentTimeMillis() - p.getLong("updated", 0) in 0..7 * DAY)
            countries.value = p.getStringSet("countries", null)?.sorted() ?: initialCountries
        else countries.value = initialCountries
    }

    private val hostname = Regex("""([a-z0-9][a-z0-9-]{0,62})\.riseup\.net""")
    private val code = Regex("[A-Z]{2}")
    private fun publicIpv4(address: String): Boolean {
        val parts = address.split('.').map { part ->
            if (!part.matches(Regex("0|[1-9][0-9]{0,2}"))) return false
            part.toInt().takeIf { it <= 255 } ?: return false
        }
        if (parts.size != 4) return false
        val (a, b) = parts
        return a in 1..223 && a != 10 && a != 127 && !(a == 169 && b == 254) &&
            !(a == 172 && b in 16..31) && !(a == 192 && b == 168) && !(a == 100 && b in 64..127) &&
            !(a == 198 && b in 18..19)
    }

    internal fun parse(json: String): List<GateRelay> {
        val doc = JSONObject(json)
        val locations = doc.getJSONObject("locations")
        val defaults = doc.getJSONObject("openvpn_configuration")
        require(defaults.getString("auth") == "SHA512" && defaults.getString("data-ciphers") == "AES-256-GCM" &&
            defaults.getString("tls-cipher") == "TLS-ECDHE-ECDSA-WITH-AES-256-GCM-SHA384" &&
            defaults.getString("tls-version-min") == "1.2") { "Unsupported Riseup OpenVPN profile" }
        val gateways = doc.getJSONArray("gateways")
        return buildList {
            for (i in 0 until minOf(128, gateways.length())) {
                val gateway = gateways.getJSONObject(i)
                val ip = gateway.optString("ip_address")
                val name = hostname.matchEntire(gateway.optString("host"))?.groupValues?.get(1) ?: continue
                val country = locations.optJSONObject(gateway.optString("location"))?.optString("country_code") ?: continue
                if (!code.matches(country) || !publicIpv4(ip)) continue
                val transports = gateway.optJSONObject("capabilities")?.optJSONArray("transport") ?: continue
                for (j in 0 until transports.length()) {
                    val t = transports.getJSONObject(j)
                    val protocols = t.optJSONArray("protocols") ?: continue
                    if (t.optString("type") != "openvpn" || (0 until protocols.length()).none { protocols.optString(it) == "tcp" }) continue
                    val ports = t.optJSONArray("ports") ?: continue
                    for (k in 0 until ports.length()) {
                        val port = ports.optString(k).toIntOrNull()?.takeIf { it in 1..65535 } ?: continue
                        val priority = when (port) { 443 -> 4L; 1194 -> 3L; 80 -> 2L; else -> 1L }
                        add(GateRelay(ip, port, country.lowercase(java.util.Locale.ROOT), priority, "", name))
                    }
                }
            }
        }.distinctBy { it.id }.also { check(it.isNotEmpty()) { "Riseup published no compatible TCP gateways" } }
    }

    private suspend fun fetch(url: String, proxy: Proxy, limit: Int, sockets: SSLSocketFactory? = null): String =
        withDirectHttps(URL(url), proxy) { c ->
            sockets?.let { c.sslSocketFactory = it }
            c.connectTimeout = 7000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            c.useCaches = false
            check(c.responseCode == 200) { "Riseup API returned HTTP " + c.responseCode }
            c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(out.size() + n <= limit) { "Riseup API response too large" }
                    out.write(buffer, 0, n)
                }
                out.toString("UTF-8")
            }
        }

    private fun apiTrust(ca: String): SSLSocketFactory {
        val root = CertificateFactory.getInstance("X.509").generateCertificate(ca.byteInputStream()) as X509Certificate
        root.checkValidity()
        val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("riseup", root)
        }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
        return SSLContext.getInstance("TLS").apply { init(null, tm.trustManagers, null) }.socketFactory
    }

    private val keyBlock = Regex("""-----BEGIN ((?:RSA |EC )?PRIVATE KEY)-----[\r\n]+[A-Za-z0-9+/=\r\n]+-----END \1-----""")
    private val certBlock = Regex("""-----BEGIN CERTIFICATE-----[\r\n]+[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----""")

    suspend fun candidates(ctx: Context, base: Int, country: String, previous: String?, preferred: String?): List<GateRelay> {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", base))
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val age = now - p.getLong("updated", 0)
        val cached = p.getString("directory", null)?.takeIf { age in 0..7 * DAY }
            ?.let { runCatching { parse(it) }.getOrNull() }
        val rows = if (cached != null && age <= 6 * 3_600_000L) cached else try {
            val json = fetch("$ORIGIN/3/config/eip-service.json", proxy, 256 * 1024)
            parse(json).also { relays ->
                val codes = relays.map { it.country }.toSet()
                p.edit().putString("directory", json).putLong("updated", now).putStringSet("countries", codes).apply()
                countries.value = codes.sorted()
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { cached ?: throw e }

        val selected = GateDirectory.ranked(rows.filter { country.isEmpty() || it.country.equals(country, true) }, p, now)
        check(selected.isNotEmpty()) { "No Riseup TCP gateway for $country" }
        val ca = ctx.assets.open("direct/riseup-ca.pem").bufferedReader().use { it.readText() }.trim()
        // LEAP serves anonymous credentials on its own CA-authenticated TLS listener.
        val bundle = fetch("$ORIGIN:4430/3/cert", proxy, 32 * 1024, apiTrust(ca))
        val key = keyBlock.find(bundle)?.value ?: error("Invalid Riseup private key")
        val cert = certBlock.find(bundle)?.value ?: error("Invalid Riseup certificate")
        (CertificateFactory.getInstance("X.509").generateCertificate(cert.byteInputStream()) as X509Certificate).checkValidity()
        return orderExitRelays(selected, previous, preferred).take(3).map { r ->
            val profile = """client
                |dev tun
                |proto tcp-client
                |remote ${r.ip} ${r.port}
                |remote-cert-tls server
                |tls-version-min 1.2
                |tls-cipher TLS-ECDHE-ECDSA-WITH-AES-256-GCM-SHA384
                |data-ciphers AES-256-GCM
                |auth SHA512
                |nobind
                |persist-key
                |auth-nocache
                |connect-retry-max 1
                |connect-timeout 7
                |verb 3
                |<ca>
                |$ca
                |</ca>
                |<cert>
                |$cert
                |</cert>
                |<key>
                |$key
                |</key>
                |""".trimMargin()
            r.copy(config = profile)
        }
    }
}
