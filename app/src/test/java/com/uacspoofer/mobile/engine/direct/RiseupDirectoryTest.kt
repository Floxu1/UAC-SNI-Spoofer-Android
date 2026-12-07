// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import org.junit.Assert.*
import org.junit.Test

class RiseupDirectoryTest {
    private fun directory(ip: String = "1.1.1.1", host: String = "vpn01.riseup.net", transport: String = "openvpn") = """
        {"locations":{"Paris":{"country_code":"FR"}},"openvpn_configuration":{
        "auth":"SHA512","data-ciphers":"AES-256-GCM","tls-cipher":"TLS-ECDHE-ECDSA-WITH-AES-256-GCM-SHA384","tls-version-min":"1.2"},
        "gateways":[{"host":"$host","ip_address":"$ip","location":"Paris","capabilities":{"transport":[
        {"type":"$transport","ports":["1194","80","0"],"protocols":["tcp"]},
        {"type":"openvpn","ports":["444"],"protocols":["udp"]}]}}]}"""

    @Test fun onlyPublishedTcpPortsAndGatewayIdentityAreUsed() {
        val rows = RiseupDirectory.parse(directory())
        assertEquals(listOf(1194, 80), rows.map { it.port })
        assertTrue(rows.all { it.country == "fr" && it.serverName == "vpn01" && it.config.isEmpty() })
    }

    @Test fun invalidTargetsAndUnsupportedCryptoFailClosed() {
        for (data in listOf(directory("10.0.0.1"), directory(host = "evil.example"), directory(transport = "obfs4"),
            directory().replace("AES-256-GCM\"", "AES-128-CBC\""))) {
            assertTrue(runCatching { RiseupDirectory.parse(data) }.isFailure)
        }
    }

    @Test fun countriesAreIndependentAcrossProviders() {
        val settings = DirectEngineSettings.DEFAULT.copy(openRung = false, exitProvider = DirectExitProvider.RISEUP, riseupCountry = "FR",
            exitCountryCode = "fi", gateCountry = "jp", wireGuardOverDirect = false).validated()
        assertEquals("fr", settings.requestedCountry)
        assertTrue(settings.wireGuardOverDirect)
        assertEquals("jp", settings.copy(exitProvider = DirectExitProvider.VPN_GATE).requestedCountry)
        assertEquals("fi", settings.copy(exitProvider = DirectExitProvider.PSIPHON).requestedCountry)
        assertEquals("", settings.copy(exitProvider = DirectExitProvider.AUTOMATIC).requestedCountry)
    }
}
