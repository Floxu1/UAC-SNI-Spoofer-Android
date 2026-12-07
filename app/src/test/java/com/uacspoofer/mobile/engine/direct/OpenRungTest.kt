// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import java.security.KeyPairGenerator
import java.security.Signature
import org.bouncycastle.util.encoders.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OpenRungTest {
    private fun statsEnvelope(vararg rows: JSONObject) = JSONObject().put("channel", "api").put("limit", 20)
        .put("count", rows.size).put("relays", org.json.JSONArray(rows.toList()))

    @Test fun networkStatisticsUseThePublicDirectoryAndOnlyCompletePublishedCounters() {
        fun row(country: String) = JSONObject().put("country_code", country)
            .put("max_sessions", 75).put("max_mbps", 100)
        val rows = arrayOf(row("DE"), row("de"), row("FI"))
        val stats = OpenRungNetworkStats.from(statsEnvelope(*rows), 1234)
        assertEquals(3, stats.relayCount)
        assertEquals(2, stats.countryCount)
        assertEquals(225L, stats.maxSessions)
        assertEquals(300L, stats.maxMbps)
        assertNull(stats.activeSessions)
        assertEquals(1234L, stats.fetchedAt)
        rows.forEach { it.put("active_sessions", 0) }
        assertEquals(0L, OpenRungNetworkStats.from(statsEnvelope(*rows), 1234).activeSessions)
        rows.last().remove("max_mbps")
        val partial = OpenRungNetworkStats.from(statsEnvelope(*rows), 1234)
        assertNull(partial.maxMbps)
        assertEquals(225L, partial.maxSessions)
    }

    @Test fun networkStatisticsHideInvalidOrUnknownValuesInsteadOfFabricatingTotals() {
        for (invalid in listOf(-1, "75", 75.5, JSONObject.NULL)) {
            val row = JSONObject().put("max_sessions", invalid)
            val stats = OpenRungNetworkStats.from(statsEnvelope(row), 1)
            assertNull(stats.maxSessions)
            assertNull(stats.countryCount)
        }
        val overflow = statsEnvelope(JSONObject().put("max_sessions", Long.MAX_VALUE), JSONObject().put("max_sessions", 1))
        assertNull(OpenRungNetworkStats.from(overflow, 1).maxSessions)
        val empty = OpenRungNetworkStats.from(statsEnvelope(), 1)
        assertEquals(0, empty.relayCount)
        assertEquals(0, empty.countryCount)
        assertNull(empty.maxSessions)
        assertNull(empty.activeSessions)
        assertNull(empty.maxMbps)
        assertThrows(IllegalArgumentException::class.java) {
            OpenRungNetworkStats.from(statsEnvelope().put("count", 1), 1)
        }
    }

    @Test fun alternateAddressRequiresTheSameSignedRelayAndKeepsTheUserLease() {
        val credential = "01234567-89ab-cdef-0123-456789abcdef"
        val issued = OpenRungRelay("relay-a", "93.184.215.14", 443, credential, "example.org",
            "A".repeat(43), "abcd", "fi")
        val row = JSONObject().put("id", issued.id).put("public_host", "93.184.215.15").put("public_port", 443)
            .put("protocol", "vless-reality-vision").put("flow", "xtls-rprx-vision").put("exit_mode", "direct")
            .put("transport", "direct").put("reality_public_key", issued.publicKey).put("short_id", issued.shortId)
            .put("server_name", issued.serverName).put("country_code", "FI")
            .put("client_id", "11111111-2222-3333-4444-555555555555")
        fun directory(peer: JSONObject) = JSONObject().put("channel", "api").put("limit", 20)
            .put("count", 1).put("relays", org.json.JSONArray().put(peer))
        val alternate = checkNotNull(OpenRungBroker.alternateAddress(issued, directory(row)))
        assertEquals("93.184.215.15", alternate.address)
        assertEquals(credential, alternate.credential)
        assertEquals("fi", alternate.country)
        val mismatches = mapOf(
            "id" to "another-relay", "public_port" to 444, "country_code" to "DE",
            "reality_public_key" to "B".repeat(43), "short_id" to "abcdef",
            "server_name" to "other.example.org", "transport" to "tunnel",
            "public_host" to issued.address,
        )
        for ((field, value) in mismatches) {
            assertNull(field, OpenRungBroker.alternateAddress(issued, directory(JSONObject(row.toString()).put(field, value))))
        }
    }

    @Test fun onlyAuthenticatedUnexpiredAccessEnvelopeIsAccepted() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val pub = pair.public.encoded.takeLast(32).toByteArray()
        val now = 1_700_000_000_000
        fun signed(channel: String, expires: String, tamper: Boolean = false, trusted: Boolean = true,
            expectedChannel: String = "access") {
            val bytes = JSONObject().put("channel", channel).put("server_time", "2023-11-14T22:13:20Z")
                .put("not_after", expires).toString().toByteArray()
            val sig = Signature.getInstance("Ed25519").run { initSign(pair.private); update(bytes); sign() }
            if (tamper) bytes[0] = 32
            OpenRungBroker.verifyEnvelope(bytes, "ed25519;test;${Base64.toBase64String(sig)}", now,
                listOf(if (trusted) pub else ByteArray(32)), expectedChannel)
        }
        val future = "2023-11-14T22:43:20Z"
        signed("access", future)
        assertThrows(IllegalArgumentException::class.java) { signed("api", future) }
        signed("api", future, expectedChannel = "api")
        assertThrows(IllegalArgumentException::class.java) { signed("access", future, expectedChannel = "api") }
        assertThrows(IllegalArgumentException::class.java) { signed("access", "2023-11-14T22:13:19Z") }
        assertThrows(IllegalArgumentException::class.java) { signed("access", future, tamper = true) }
        assertThrows(IllegalArgumentException::class.java) { signed("access", future, trusted = false) }
    }

    @Test fun countrySelectionIsIndependentAndProducesAnExclusiveBrokerTarget() {
        val settings = DirectEngineSettings(openRung = true, openRungCountry = "DE",
            exitProvider = DirectExitProvider.RISEUP, riseupCountry = "fr").validated()
        assertEquals("de", settings.requestedCountry)
        assertEquals("fr", settings.copy(openRung = false).requestedCountry)
        val country = OpenRungBroker.accessRequest(null, settings.openRungCountry)
        assertEquals("DE", country.getString("country"))
        assertFalse(country.has("relay_id"))
        assertFalse(OpenRungBroker.accessRequest(null, "").has("country"))
        assertFalse(OpenRungBroker.accessRequest("relay", "").has("country"))
        assertThrows(IllegalArgumentException::class.java) { OpenRungBroker.accessRequest("relay", "de") }
        assertThrows(IllegalArgumentException::class.java) { OpenRungBroker.accessRequest(null, "Germany") }
    }

    @Test fun countryDirectoryContainsOnlyDistinctCompatibleRelays() {
        fun row(country: String, ip: String = "93.184.215.14") = JSONObject()
            .put("id", "relay-$country").put("protocol", "vless-reality-vision")
            .put("flow", "xtls-rprx-vision").put("exit_mode", "direct").put("public_host", ip)
            .put("public_port", 443).put("server_name", "example.org").put("short_id", "abcd")
            .put("reality_public_key", "A".repeat(43)).put("client_id", "01234567-89ab-cdef-0123-456789abcdef")
            .put("country_code", country)
        val rows = org.json.JSONArray().put(row("DE")).put(row("FI")).put(row("de"))
            .put(row("US", "::1")).put(row("GB").put("protocol", "unsupported"))
        val envelope = JSONObject().put("channel", "api").put("limit", 20).put("count", rows.length()).put("relays", rows)
        assertEquals(listOf("de", "fi"), OpenRungBroker.directoryCountries(envelope))
        assertThrows(IllegalArgumentException::class.java) {
            OpenRungBroker.directoryCountries(envelope.put("channel", "access"))
        }
    }

    @Test fun trafficAndDnsHaveNoDirectFallbackEvenWhenPaused() {
        val peer = OpenRungRelay("example", "192.0.2.1", 443, "example-id", "example.org", "test", "abcd")
        for (paused in listOf(true, false)) {
            val cfg = JSONObject(DirectXrayConfig.openRung(peer, "wlan0", "192.0.2.2", "127.0.0.1", 1080, 1280, true, paused))
            val out = cfg.getJSONArray("outbounds")
            assertEquals(listOf("blackhole", "vless", "dns"), (0 until out.length()).map { out.getJSONObject(it).getString("protocol") })
            val stream = out.getJSONObject(1).getJSONObject("streamSettings")
            assertEquals("reality", stream.getString("security"))
            assertEquals("wlan0", stream.getJSONObject("sockopt").getString("interface"))
            val rules = cfg.getJSONObject("routing").getJSONArray("rules")
            assertEquals(if (paused) "block" else "dns-out", rules.getJSONObject(0).getString("outboundTag"))
            assertEquals(if (paused) "block" else DirectXrayConfig.TAG_OPENRUNG, rules.getJSONObject(1).getString("outboundTag"))
        }
    }
}
