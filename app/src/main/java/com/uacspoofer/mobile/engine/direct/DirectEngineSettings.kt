// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import com.uacspoofer.mobile.engine.DEFAULT_MASQUE_SNI
import com.uacspoofer.mobile.engine.normalizeSniHostname
import com.uacspoofer.mobile.engine.pow.PowRegions

enum class DirectExitProvider(val id: String) {
    AUTOMATIC("automatic"), VPN_GATE("vpngate"), PSIPHON("psiphon"), RISEUP("riseup");

    val usesOpenVpn get() = this == VPN_GATE || this == RISEUP

    companion object {
        fun stored(id: String?, legacyCountry: String = "") = entries.firstOrNull { it.id == id }
            ?: if (id == null && legacyCountry.isNotBlank()) PSIPHON else AUTOMATIC
    }
}

enum class DirectScanMode(val id: String, internal val startupTimeoutMs: Long) {
    TURBO("turbo", 75_000),
    BALANCED("balanced", 90_000),
    DEEP("thorough", 105_000);

    companion object {
        fun fromStored(id: String?, legacyRangeScan: Boolean = false): DirectScanMode =
            entries.firstOrNull { it.id == id } ?: if (legacyRangeScan) DEEP else BALANCED
    }
}

/** Engine 4 connects directly to the original destination and preserves end-to-end TLS. */
data class DirectEngineSettings(
    val adaptiveClientHello: Boolean = true,
    val wireGuardOverDirect: Boolean = true,
    val scanMode: DirectScanMode = DirectScanMode.BALANCED,
    val autoSelectDns: Boolean = true,
    val strictDns: Boolean = false,
    val learnRoutes: Boolean = true,
    val exitProvider: DirectExitProvider = DirectExitProvider.AUTOMATIC,
    val exitCountryCode: String = "",
    val riseupCountry: String = "",
    val gateCountry: String = "",
    val gateCacheHours: Int = 6,
    val fragmentEnabled: Boolean = false,
    val variant: String = VARIANT_A,
    val helloLengths: String = HELLO_LENGTHS_A,
    val helloDelays: String = "0",
    val helloMaxSplit: Int = 0,
    val secondStageEnabled: Boolean = true,
    val secondLengths: String = "114,1",
    val secondDelays: String = "1",
    val secondMaxSplit: Int = 11,
    val tcpFragmentEnabled: Boolean = false,
    val tcpLengths: String = "1",
    val tcpDelays: String = "1",
    val tcpMaxSplit: Int = 201,
    val udpNoise: Boolean = false,
    val blockQuic: Boolean = true,
    val ipv6: Boolean = false,
    val iranDirect: Boolean = true,
    val unfilteredDns: String = DEFAULT_UNFILTERED_DNS,
    val domesticDns: String = DEFAULT_DOMESTIC_DNS,
    val openRung: Boolean = false,
    val openRungCountry: String = "",
    val masqueH2Sni: String = DEFAULT_MASQUE_SNI,
) {
    val requestedCountry: String get() = if (openRung) openRungCountry else when (exitProvider) {
        DirectExitProvider.AUTOMATIC -> ""
        DirectExitProvider.PSIPHON -> exitCountryCode
        DirectExitProvider.RISEUP -> riseupCountry
        DirectExitProvider.VPN_GATE -> gateCountry
    }

    fun validated(): DirectEngineSettings = copy(
        masqueH2Sni = normalizeSniHostname(masqueH2Sni) ?: DEFAULT_MASQUE_SNI,
        wireGuardOverDirect = wireGuardOverDirect || exitProvider != DirectExitProvider.AUTOMATIC,
        riseupCountry = PowRegions.normalize(riseupCountry),
        openRungCountry = PowRegions.normalize(openRungCountry),
        gateCountry = PowRegions.normalize(gateCountry),
        gateCacheHours = gateCacheHours.takeIf { it in listOf(1, 6, 24) } ?: 6,
        exitCountryCode = PowRegions.normalize(exitCountryCode),
        variant = if (variant == VARIANT_B) VARIANT_B else VARIANT_A,
        helloLengths = cleanList(helloLengths, HELLO_LENGTHS_A)
            .split(',').joinToString(",") { if (it.startsWith("0") && it.substringBefore('-').toInt() == 0) "1" else it },
        helloDelays = cleanList(helloDelays, "0"),
        helloMaxSplit = helloMaxSplit.coerceIn(0, 1000),
        secondLengths = cleanList(secondLengths, "114,1"),
        secondDelays = cleanList(secondDelays, "1"),
        secondMaxSplit = secondMaxSplit.coerceIn(0, 1000),
        tcpLengths = cleanList(tcpLengths, "1"),
        tcpDelays = cleanList(tcpDelays, "1"),
        tcpMaxSplit = tcpMaxSplit.coerceIn(0, 1000),
        unfilteredDns = unfilteredDns.trim().takeIf {
            it != LEGACY_UNFILTERED_DNS && (it.startsWith("https://") || it.startsWith("tcp://") || it.isIpLiteral())
        } ?: DEFAULT_UNFILTERED_DNS,
        domesticDns = domesticDns.trim().ifBlank { DEFAULT_DOMESTIC_DNS },
    )

    fun withVariant(v: String): DirectEngineSettings = when (v) {
        VARIANT_B -> copy(variant = VARIANT_B, helloLengths = HELLO_LENGTHS_B)
        else -> copy(variant = VARIANT_A, helloLengths = HELLO_LENGTHS_A)
    }

    companion object {
        const val VARIANT_A = "A"
        const val VARIANT_B = "B"
        const val HELLO_LENGTHS_A = "6,98,1"
        const val HELLO_LENGTHS_B = "1,103,1"
        private const val LEGACY_UNFILTERED_DNS = "https://cloudflare-dns.com/dns-query"
        const val DEFAULT_UNFILTERED_DNS = "https://1.1.1.1/dns-query"
        const val DEFAULT_DOMESTIC_DNS = "localhost"
        val DEFAULT = DirectEngineSettings()

        internal fun cleanList(raw: String, fallback: String): String {
            val parts = raw.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
            val ok = parts.isNotEmpty() && parts.all { Regex("^\\d{1,5}(-\\d{1,5})?$").matches(it) }
            return if (ok) parts.joinToString(",") else fallback
        }

        private fun String.isIpLiteral(): Boolean =
            Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(this) || (contains(':') && !contains('/'))
    }
}
