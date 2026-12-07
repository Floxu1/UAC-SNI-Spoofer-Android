// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.util.encoders.Base64
import org.bouncycastle.util.encoders.Hex
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.HttpsURLConnection

internal class OpenRungRelay(val id: String, val address: String, val port: Int, val credential: String,
    val serverName: String, val publicKey: String, val shortId: String, val country: String = "")

internal class OpenRungLease(val relays: List<OpenRungRelay>, val renewAt: Long, val expiresAt: Long)

internal class OpenRungNetwork(val network: Network, val iface: String, val address: String) {
    companion object {
        fun select(context: Context): OpenRungNetwork {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val active = cm.activeNetwork
            val activeCaps = active?.let(cm::getNetworkCapabilities)
            val transports = listOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_ETHERNET,
                NetworkCapabilities.TRANSPORT_CELLULAR)
            val selectedTransports = transports.filter { activeCaps?.hasTransport(it) == true }
            // A VPN inherits its underlying transport. Keep the user's selected network
            // ahead of an idle cellular or Wi-Fi connection that Android also keeps alive.
            val networks = (listOfNotNull(active) + cm.allNetworks).distinct().sortedByDescending { network ->
                val caps = cm.getNetworkCapabilities(network)
                network == active || transports.any { activeCaps?.hasTransport(it) == true && caps?.hasTransport(it) == true }
            }
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    (selectedTransports.isNotEmpty() && selectedTransports.none { caps.hasTransport(it) }) ||
                    transports.none { caps.hasTransport(it) }) continue
                val links = cm.getLinkProperties(network) ?: continue
                val iface = links.interfaceName ?: continue
                val ip = links.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress ?: continue
                return OpenRungNetwork(network, iface, ip)
            }
            throw IOException("OpenDirect requires an active internet connection with IPv4")
        }
    }
}

internal class OpenRungBroker(private val network: Network, private val context: Context) {
    val identityGeneration = OpenRungIdentity.generation
    private var token = ""
    private var tokenUntil = 0L
    private var publicDirectory: JSONObject? = null
    private val limits = context.getSharedPreferences("openrung_broker_limits", Context.MODE_PRIVATE)

    internal class Response(val body: ByteArray, val signature: String?)
    class Status(val code: Int, detail: String) : IOException("OpenDirect broker HTTP $code $detail")

    private fun request(path: String, payload: JSONObject? = null, bearer: String? = null): Response {
        OpenRungIdentity.ensureCurrent(identityGeneration)
        if (System.currentTimeMillis() < limits.getLong("retryAfter", 0)) throw IOException("OpenDirect broker requested a retry delay")
        val url = URL("https://cdn-edge-cxdnhsg2aadmaubj.z02.azurefd.net/api/v1/$path")
        val conn = network.openConnection(url, Proxy.NO_PROXY) as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 8_000
            conn.readTimeout = 14_000
            conn.useCaches = false
            conn.setRequestProperty("Cache-Control", "no-store")
            bearer?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
            if (payload != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val seconds = conn.getHeaderField("Retry-After")?.toLongOrNull() ?: if (code == 429) 60L else 0L
                if (seconds > 0) limits.edit().putLong("retryAfter", System.currentTimeMillis() + seconds.coerceAtMost(604800) * 1000).apply()
                throw Status(code, "at ${path.substringBefore('?')}")
            }
            val body = ByteArrayOutputStream()
            conn.inputStream.use { stream ->
                val buffer = ByteArray(4096)
                while (true) {
                    val size = stream.read(buffer)
                    if (size < 0) break
                    require(body.size() + size <= 65_536) { "Oversized OpenDirect broker response" }
                    body.write(buffer, 0, size)
                }
            }
            OpenRungIdentity.ensureCurrent(identityGeneration)
            return Response(body.toByteArray(), conn.getHeaderField("X-OpenRung-Relays-Signature"))
        } finally { conn.disconnect() }
    }

    private fun authenticate(progress: (OpenDirectStep) -> Unit) {
        progress(OpenDirectStep.IDENTITY)
        val entry = OpenRungIdentity.key(context, identityGeneration)
        val pub = entry.certificate.publicKey as ECPublicKey
        fun fixed(number: java.math.BigInteger) = org.bouncycastle.util.BigIntegers.asUnsignedByteArray(32, number)
        val point = byteArrayOf(4) + fixed(pub.w.affineX) + fixed(pub.w.affineY)
        progress(OpenDirectStep.AUTHENTICATING)
        val challenge = JSONObject(request("users/challenge", JSONObject()).body.toString(Charsets.UTF_8)).getString("challenge")
        require(challenge.matches(Regex("[A-Za-z0-9_-]{16,256}")))
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(entry.privateKey)
            update("openrung-user-auth-v1\n$challenge\n${Base64.toBase64String(point)}".toByteArray(Charsets.UTF_8))
            ASN1Sequence.getInstance(sign())
        }
        val raw = (0..1).map { fixed(ASN1Integer.getInstance(signature.getObjectAt(it)).positiveValue) }
        val reply = request("users/auth", JSONObject().put("public_key", Base64.toBase64String(pub.encoded))
            .put("challenge", challenge).put("signature", Base64.toBase64String(raw[0] + raw[1])))
        val auth = JSONObject(reply.body.toString(Charsets.UTF_8))
        check(auth.getString("status") == "enabled")
        token = auth.getString("access_token").also { require(it.isNotBlank()) }
        tokenUntil = timestamp(auth.getString("token_expires_at"))
        OpenRungIdentity.authenticated(context, identityGeneration, auth.getString("user_id"), tokenUntil)
    }

    fun directory(): Response = request("relays?limit=20").also {
        directoryCountries(verified(it.body, it.signature, System.currentTimeMillis(), "api"))
    }

    fun publicAddress(leased: OpenRungRelay): OpenRungRelay? {
        OpenRungIdentity.ensureCurrent(identityGeneration)
        val now = System.currentTimeMillis()
        val envelope = publicDirectory?.takeIf { timestamp(it.getString("not_after")) > now }
            ?: (OpenRungDirectory.cached(context, now) ?: directory().let { verified(it.body, it.signature, now, "api") })
                .also { publicDirectory = it }
        return alternateAddress(leased, envelope)
    }

    fun access(relayId: String? = null, country: String = "", progress: (OpenDirectStep) -> Unit = {}): OpenRungLease {
        val data = accessRequest(relayId, country)
        if (token.isEmpty() || tokenUntil <= System.currentTimeMillis() + 30_000) authenticate(progress)
        progress(OpenDirectStep.SERVERS)
        val response = try { request("access", data, token) } catch (e: Status) {
            if (e.code != 401) throw e
            authenticate(progress)
            progress(OpenDirectStep.SERVERS)
            request("access", data, token)
        }
        progress(OpenDirectStep.VALIDATING)
        val envelope = verified(response.body, response.signature, System.currentTimeMillis())
        val server = timestamp(envelope.getString("server_time"))
        val expires = timestamp(envelope.getString("lease_expires_at"))
        val lifetime = expires - maxOf(server, System.currentTimeMillis())
        require(lifetime > 0) { "OpenDirect relay credential expired" }
        val rows = envelope.getJSONArray("relays")
        require(rows.length() <= data.getInt("limit") && rows.length() == envelope.getInt("count"))
        val relays = buildList {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val relay = descriptor(row) ?: continue
                if ((relayId == null || relay.id == relayId) && (country.isEmpty() || relay.country.equals(country, true))) add(relay)
            }
        }
        AppLogRepository.info(LogSource.XRAY,
            "OpenDirect access pool country=${country.ifEmpty { "auto" }} issued=${rows.length()} usable_ipv4=${relays.size}")
        check(relays.isNotEmpty()) { "No compatible OpenDirect relay with an active lease for ${country.ifEmpty { "automatic" }}" }
        val now = SystemClock.elapsedRealtime()
        OpenRungIdentity.leased(context, identityGeneration, System.currentTimeMillis() + lifetime,
            relays, envelope.getString("key_id"))
        return OpenRungLease(relays, now + lifetime / 2, now + lifetime)
    }

    companion object {
        // Production trust anchors published in OpenRung brokerapi/signing.go (active and standby).
        private val keys = listOf("176c03cbc70833285abcea75f2a0e137bd687629142408c22806a86308bd4974",
            "5b2698cfa7a796c671a30aabd5475d55095b91464221f051837eb8fe01f36ea2").map { Hex.decode(it) }
        private fun timestamp(value: String): Long {
            val seconds = value.replace(Regex("\\.\\d{1,9}Z$"), "Z")
            require(seconds.matches(Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z")))
            return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(seconds)!!.time
        }
        internal fun verified(body: ByteArray, header: String?, now: Long, channel: String = "access"): JSONObject {
            return verifyEnvelope(body, header, now, keys, channel)
        }

        internal fun verifyEnvelope(body: ByteArray, header: String?, now: Long, trustedKeys: List<ByteArray>,
            channel: String = "access"): JSONObject {
            val parts = header.orEmpty().split(';')
            require(parts.size == 3 && parts[0] == "ed25519") { "Missing OpenDirect signature" }
            val sig = Base64.decode(parts[2])
            require(sig.size == 64 && trustedKeys.any { key ->
                Ed25519Signer().run {
                    init(false, Ed25519PublicKeyParameters(key, 0))
                    update(body, 0, body.size)
                    verifySignature(sig)
                }
            }) { "Invalid OpenDirect signature" }
            return JSONObject(body.toString(Charsets.UTF_8)).also {
                require(it.getString("channel") == channel && timestamp(it.getString("not_after")) > now &&
                    timestamp(it.getString("server_time")) <= now + 300_000) { "Invalid or expired OpenDirect access response" }
            }
        }

        internal fun accessRequest(relayId: String?, country: String): JSONObject {
            require(relayId == null || country.isEmpty()) { "OpenDirect accepts one selection target" }
            require(country.isEmpty() || country.matches(Regex("[A-Za-z]{2}"))) { "Invalid OpenDirect country" }
            return JSONObject().put("limit", if (relayId == null) 5 else 1).apply {
                relayId?.let { put("relay_id", it) }
                if (country.isNotEmpty()) put("country", country.uppercase(Locale.US))
            }
        }

        internal fun directoryCountries(envelope: JSONObject): List<String> {
            val rows = envelope.getJSONArray("relays")
            require(envelope.getString("channel") == "api" && envelope.getInt("limit") == 20 &&
                envelope.getInt("count") == rows.length() && rows.length() <= 20)
            return (0 until rows.length()).mapNotNull { descriptor(rows.getJSONObject(it))?.country?.takeIf(String::isNotEmpty) }
                .distinct().sorted()
        }

        /** Both signed descriptors must name the same listener. Keep the user's issued credential. */
        internal fun alternateAddress(leased: OpenRungRelay, directory: JSONObject): OpenRungRelay? {
            directoryCountries(directory)
            val rows = directory.getJSONArray("relays")
            for (index in 0 until rows.length()) {
                val peer = descriptor(rows.getJSONObject(index)) ?: continue
                if (peer.id != leased.id || peer.address == leased.address || peer.port != leased.port ||
                    peer.publicKey != leased.publicKey || peer.shortId != leased.shortId || peer.serverName != leased.serverName ||
                    (leased.country.isNotEmpty() && peer.country != leased.country)) continue
                return OpenRungRelay(leased.id, peer.address, leased.port, leased.credential,
                    leased.serverName, leased.publicKey, leased.shortId, leased.country)
            }
            return null
        }

        internal fun descriptor(row: JSONObject): OpenRungRelay? {
            if (row.optString("protocol") != "vless-reality-vision" || row.optString("flow") != "xtls-rprx-vision" ||
                row.optString("exit_mode") != "direct" || row.optString("transport", "direct") != "direct") return null
            val ip = row.optString("public_host")
            if (!org.bouncycastle.util.IPAddress.isValidIPv4(ip)) return null
            val addr = InetAddress.getByName(ip)
            if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
                addr.isMulticastAddress || addr.isAnyLocalAddress || (addr.address[0].toInt() and 255) >= 224) return null
            val port = row.optInt("public_port")
            val name = row.optString("server_name")
            val short = row.optString("short_id")
            val key = row.optString("reality_public_key")
            val uuid = row.optString("client_id")
            val id = row.optString("id")
            if (port !in 1..65535 || id.isBlank() || !name.matches(Regex("[A-Za-z0-9.-]{1,253}")) ||
                !short.matches(Regex("(?:[A-Fa-f0-9]{2}){0,8}")) || !key.matches(Regex("[A-Za-z0-9_-]{43}")) ||
                !uuid.matches(Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))) return null
            val country = com.uacspoofer.mobile.engine.pow.PowRegions.normalize(row.optString("country_code"))
            return OpenRungRelay(id, ip, port, uuid, name, key, short, country)
        }
    }
}
