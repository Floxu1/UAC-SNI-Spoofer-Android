package com.uacspoofer.mobile.engine.pow

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class PowPsiphonProtocolsTest {
    private fun config(
        strategy: PowPsiphonStrategy,
        country: String? = null,
        direct: Boolean = false,
        regionBias: Boolean = false,
        warpChain: Boolean = !direct,
    ) = JSONObject(PowPsiphonProtocols.buildConfig(
        socksPort = 1819,
        dataDirectory = "/test/pow",
        preferredRegion = country,
        strategy = strategy,
        direct = direct,
        regionBias = regionBias,
        warpChain = warpChain,
    ))

    private fun protocols(config: JSONObject, key: String): List<String> {
        val values = config.getJSONArray(key)
        return (0 until values.length()).map(values::getString)
    }

    @Test
    fun manualGermanyKeepsTheSameLightProtocolLimitsAsAutomatic() {
        val light = PowPsiphonProtocols.ladder(direct = false).first()
        val automatic = config(light)
        val germany = config(light, country = "DE")
        assertEquals("DE", germany.getString("EgressRegion"))
        for (key in listOf("LimitTunnelProtocols", "InitialLimitTunnelProtocols")) {
            assertEquals(PowPsiphonProtocols.FAST_DIRECT, protocols(germany, key))
            assertEquals(protocols(automatic, key), protocols(germany, key))
        }
        assertEquals(16, germany.getInt("InitialLimitTunnelProtocolsCandidateCount"))
        assertEquals(25, germany.getInt("EstablishTunnelTimeoutSeconds"))
        assertEquals(20, automatic.getInt("EstablishTunnelTimeoutSeconds"))
        assertEquals(automatic.getString("UpstreamProxyURL"), germany.getString("UpstreamProxyURL"))
    }

    @Test
    fun manualGermanyAlsoKeepsTheFallbackStrategyLimits() {
        val fallback = PowPsiphonProtocols.ladder(direct = false)[1]
        val germany = config(fallback, country = "DE")
        assertEquals(PowPsiphonProtocols.FRONTED.filter(PowPsiphonProtocols.CHAINABLE::contains),
            protocols(germany, "LimitTunnelProtocols"))
        assertEquals(
            PowPsiphonProtocols.FRONTED.filter(PowPsiphonProtocols.CHAINABLE::contains),
            protocols(germany, "InitialLimitTunnelProtocols"),
        )
        assertEquals(24, germany.getInt("InitialLimitTunnelProtocolsCandidateCount"))
    }

    @Test
    fun nearbyCountryRetainsTheLightStrategyTimeout() {
        val light = PowPsiphonProtocols.ladder(direct = false).first()
        val nearby = config(light, country = "DE", regionBias = true)
        assertEquals("DE", nearby.getString("EgressRegion"))
        assertEquals(20, nearby.getInt("EstablishTunnelTimeoutSeconds"))
        assertEquals(PowPsiphonProtocols.FAST_DIRECT, protocols(nearby, "LimitTunnelProtocols"))
    }

    @Test
    fun directPsiphonKeepsItsExistingCarrierOverrides() {
        val light = PowPsiphonProtocols.LADDER.first { it.name == "F" }
        val germany = config(light, country = "DE", direct = true)
        assertEquals("DE", germany.getString("EgressRegion"))
        assertEquals(listOf("TLS-OSSH", "SHADOWSOCKS-OSSH"), protocols(germany, "LimitTunnelProtocols"))
        assertEquals(35, germany.getInt("EstablishTunnelTimeoutSeconds"))
        assertEquals(false, germany.has("UpstreamProxyURL"))
    }

    private val seeds get() = File("src/main/assets/server_entries.txt").readLines()
    private val fronted get() = PowPsiphonProtocols.LADDER.first { it.name == "A" }

    @Test
    fun chainedFrontsRetainOriginalSignedEntriesAndExcludeQuicOnly() {
        val cfg = config(fronted)
        val rows = seeds
        val expected = listOf(3, 36, 39, 375, 376).map { rows[it - 1] }
        assertEquals(expected, PowPsiphonEntries.select(rows.joinToString("\n"), cfg).lines())
        assertEquals(false, cfg.has("MeekSNIServerName"))
        assertEquals(false, cfg.has("MeekTransformedHostName"))
        val quicOnly = """a b c d {"capabilities":["FRONTED-MEEK-QUIC"]}"""
            .toByteArray().joinToString("") { "%02x".format(it) }
        assertEquals("", PowPsiphonEntries.select(quicOnly, cfg))
    }

    @Test
    fun damagedSeedsCannotDiscardValidNeighbors() {
        val rows = seeds
        val mixed = listOf(rows[2], "xyz", "ff", "61206220632064207b", rows[38])
        assertEquals(listOf(rows[2], rows[38]), PowPsiphonEntries.select(
            mixed.joinToString("\n"), config(fronted)).lines())
    }

    @Test
    fun directAndLegacyFrontsKeepTheirBootstrapAndOverrides() {
        val rows = seeds
        for (cfg in listOf(config(fronted, direct = true), config(fronted, warpChain = false))) {
            assertEquals("cdnjs.cloudflare.com", cfg.getString("MeekSNIServerName"))
            assertEquals("cdnjs.cloudflare.com", cfg.getString("MeekTransformedHostName"))
            assertEquals(listOf(36).map { rows[it - 1] },
                PowPsiphonEntries.select(rows.joinToString("\n"), cfg).lines())
            assertEquals(rows[2], PowPsiphonEntries.select(rows[2], cfg))
        }
    }

    @Test
    fun lightStrategyIsIdenticalWithWarpPolicyAndReceivesAllSeeds() {
        val light = PowPsiphonProtocols.ladder(false).first()
        val cfg = config(light)
        assertEquals(config(light, warpChain = false).toString(), cfg.toString())
        val raw = seeds.joinToString("\n")
        assertEquals(raw, PowPsiphonEntries.select(raw, cfg))
    }

    private fun manual(selection: String, expectedCount: Int): JSONObject {
        val strategy = PowPsiphonProtocols.selectedLadder(false, selection).single()
        assertEquals(selection, strategy.name)
        val cfg = config(strategy)
        assertEquals(true, cfg.getBoolean("DisableTactics"))
        val raw = seeds.joinToString("\n")
        val kept = PowPsiphonEntries.select(raw, cfg).lines()
        assertEquals(expectedCount, kept.size)
        assertEquals(kept, PowPsiphonEntries.select("broken\n$raw", cfg).lines())
        assertEquals(kept.drop(1), PowPsiphonEntries.select(kept.drop(1).joinToString("\n"), cfg).lines())
        return cfg
    }

    @Test fun autoPreservesBothLaddersAndDoesNotDisableTactics() {
        for (direct in listOf(false, true)) {
            assertEquals(PowPsiphonProtocols.ladder(direct), PowPsiphonProtocols.selectedLadder(direct, "auto"))
        }
        assertEquals(false, config(PowPsiphonProtocols.ladder(false).first()).has("DisableTactics"))
        assertEquals("auto", PowEngineSettings(psiphonStrategy = "unknown").validated().psiphonStrategy)
        for (id in listOf("auto", "F", "A", "S", "U")) {
            assertEquals(id, PowEngineSettings(psiphonStrategy = id).validated().psiphonStrategy)
        }
    }

    @Test fun h2AutoLetsPsiphonSelectProxyCompatibleProtocolsInOneAttempt() {
        val strategy = PowPsiphonProtocols.selectedLadder(false, "auto", masqueH2 = true).single()
        val cfg = config(strategy)
        assertEquals("socks5://127.0.0.1:1820", cfg.getString("UpstreamProxyURL"))
        assertEquals(180, cfg.getInt("EstablishTunnelTimeoutSeconds"))
        for (key in listOf("LimitTunnelProtocols", "InitialLimitTunnelProtocols", "DisableTactics", "SplitTunnelRegions")) {
            assertEquals(key, false, cfg.has(key))
        }
        val raw = seeds.joinToString("\n")
        assertEquals(raw, PowPsiphonEntries.select(raw, cfg))
        assertEquals("DE", config(strategy, country = "DE").getString("EgressRegion"))
    }

    @Test fun h2AutoPolicyDoesNotChangeExplicitMethodsOrDirectPsiphon() {
        for (method in listOf("A", "F", "U", "S")) {
            assertEquals(
                config(PowPsiphonProtocols.selectedLadder(false, method).single()).toString(),
                config(PowPsiphonProtocols.selectedLadder(false, method, masqueH2 = true).single()).toString(),
            )
        }
        assertEquals(
            PowPsiphonProtocols.ladder(true),
            PowPsiphonProtocols.selectedLadder(true, "auto", masqueH2 = true),
        )
    }

    @Test fun manualAUsesTcpSeedsWithoutACommonFront() {
        val cfg = manual("A", 5)
        assertEquals(listOf("FRONTED-MEEK-OSSH", "FRONTED-MEEK-HTTP-OSSH"), protocols(cfg, "LimitTunnelProtocols"))
        assertEquals(false, cfg.has("MeekSNIServerName"))
    }

    @Test fun manualFUsesTheSameProtocolsAndTimeout() {
        val cfg = manual("F", 418)
        assertEquals(PowPsiphonProtocols.FAST_DIRECT, protocols(cfg, "LimitTunnelProtocols"))
        assertEquals(20, cfg.getInt("EstablishTunnelTimeoutSeconds"))
    }

    @Test fun manualUnfrontedIncludesPassthroughSeeds() {
        val cfg = manual("U", 303)
        assertEquals(listOf("UNFRONTED-MEEK-OSSH", "UNFRONTED-MEEK-HTTPS-OSSH", "UNFRONTED-MEEK-SESSION-TICKET-OSSH"),
            protocols(cfg, "LimitTunnelProtocols"))
        assertEquals(false, cfg.has("MeekSNIServerName"))
    }

    @Test fun manualShadowsocksUsesOnlyShadowsocks() {
        assertEquals(listOf("SHADOWSOCKS-OSSH"), protocols(manual("S", 16), "LimitTunnelProtocols"))
    }
}
