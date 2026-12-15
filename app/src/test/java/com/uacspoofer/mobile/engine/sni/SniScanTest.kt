package com.uacspoofer.mobile.engine.sni

import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import com.uacspoofer.mobile.vpn.NetworkFingerprint

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SniScanTest {
    @Test fun directAndPowUseTheSameSingleRoundContract() {
        for (engine in listOf(com.uacspoofer.mobile.engine.EngineMode.UAC_DIRECT,
            com.uacspoofer.mobile.engine.EngineMode.UAC_POW)) {
            val route = SniRoute(engine, 1, "key", fixed, "{}", java.io.File("identity"),
                "rev", 3, listOf("192.0.2.3:443"), null)
            val request = JSONObject(route.request(listOf("example.net")))
            assertEquals(fixed, route.fixedPeer)
            assertEquals("pow_windows", request.getString("mode"))
            assertFalse(request.has("alternate"))
            assertEquals(3, request.getInt("parallelism"))
        }
    }

    @Test fun powHistoryFollowsTheOperatorAndSubscriptionAcrossReconnects() {
        val first = NetworkFingerprint(
            key = "a", networkHandle = 51L, transport = "cellular", carrier = "Irancell",
            carrierClass = "irancell", networkAsn = "unknown", networkProvider = "unknown",
            dataSubscriptionId = 1, metered = true, roaming = false, validated = true,
            captivePortal = false, mtu = 1500, hasIpv4 = true, hasIpv6 = false, dnsCount = 1,
            downstreamKbps = 0, upstreamKbps = 0, powNetworkId = "43235",
        )
        val second = first.copy(powNetworkId = "43211", carrier = "MCI", dataSubscriptionId = 2)
        val base = kotlin.io.path.createTempDirectory("pow-net").toFile()
        fun history(net: NetworkFingerprint) = PowCoreConfig.historyFile(base, requireNotNull(net.powStorageKey()))
        try {
            assertNotEquals(history(first), history(first.copy(dataSubscriptionId = 2)))
            assertNotEquals(history(first), history(first.copy(powNetworkId = "43211")))
            assertNull(first.copy(networkHandle = -1L).powStorageKey())
            history(first).parentFile!!.mkdirs()
            history(first).writeText("""{"peers":["192.0.2.1:443"]}""")
            assertTrue(PowCoreConfig.networkPeers(history(second)).isEmpty())
            history(second).writeText("""{"peers":["192.0.2.2:443"]}""")
            val returned = first.copy(networkHandle = 88L, key = "new-dns", mtu = 1460)
            assertEquals("192.0.2.1:443", SniRoute.powPeer(null, history(returned)))
            assertEquals("192.0.2.2:443", SniRoute.powPeer(null, history(second)))
            assertNotEquals(history(first), history(first.copy(transport = "wifi")))
            assertNotEquals(history(first.copy(transport = "wifi", powNetworkId = "")),
                history(returned.copy(transport = "wifi", powNetworkId = "")))
        } finally {
            base.deleteRecursively()
        }
    }

    private val one = "one.test"
    private val two = "two.test"
    private val three = "three.test"
    private fun report(name: String, n: Int = 4, status: Int = 200, ms: Int = 90) = JSONObject()
        .put("name", name).put("peer", "192.0.2.1:443").put("stage", if (n == 4) "ready" else "web")
        .put("checks", 4).put("attempted", 4).put("passed", n).put("status", status)
        .put("timeout", false).put("ms", 4500).put("web_ms", ms)

    private fun start(name: String, round: Int = 1) = JSONObject().put("started", name).put("round", round)
    private fun result(name: String, round: Int, passed: Int = 4) = report(name, passed).put("round", round)

    private val fixed = "192.0.2.1:443"

    @Test fun powConfirmsFourOfFourImmediatelyWithWebLatencyAndNoRetry() = runBlocking {
        val rows = mutableMapOf<String, SniRow>()
        var calls = 0
        SniBatch({ true }, { name, row -> rows[name] = row }, fixed).run(listOf(one, two, three)) { names, send ->
            calls++
            assertEquals(listOf(one, two, three), names)
            names.forEach { send(start(it)) }
            send(result(one, 1).put("web_ms", 237))
            val passed = rows.getValue(one)
            assertTrue(passed.final)
            assertTrue(passed.verified)
            assertEquals(4, passed.replies)
            assertEquals(237, passed.latency)
            assertNull(passed.second)
            send(start(two, 2))
            send(result(two, 2))
            send(result(two, 1, 3))
            send(result(three, 1).put("timeout", true))
        }
        assertEquals(1, calls)
        assertTrue(rows.values.all { it.final })
        assertFalse(rows.getValue(two).verified)
        assertFalse(rows.getValue(three).verified)
        val state = SniScanState(targets = rows.keys, rows = rows)
        assertEquals(1, state.verified)
        assertEquals(3, state.completed)
        assertEquals(0, state.waiting)
        assertEquals(0, state.rechecking)
        assertEquals(listOf(one), state.visible(rows.keys.toList(), "", true))
    }

    @Test fun powCannotConfirmAfterOneTransfer() = runBlocking {
        var calls = 0
        SniBatch({ true }, { _, row -> assertFalse(row.verified) }, fixed).run(listOf(one)) { _, send ->
            calls++
            send(start(one))
            send(result(one, 1).put("checks", 1).put("attempted", 1).put("passed", 1))
        }
        assertEquals(1, calls)
    }

    @Test fun powDiscardsAnotherGatewayAndChangedNetworkBeforeShowingSuccess() {
        for (differentPeer in listOf(true, false)) {
            var current = true
            var calls = 0
            val failure = runCatching {
                runBlocking {
                    SniBatch({ current }, { _, row -> assertFalse(row.verified) }, fixed).run(listOf(one)) { _, send ->
                        calls++
                        send(start(one))
                        current = differentPeer
                        send(result(one, 1).put("peer", if (differentPeer) "192.0.2.3:443" else fixed))
                    }
                }
            }.exceptionOrNull()
            assertEquals(ScanStatus.CHANGED, (failure as ScanFailure).reason)
            assertEquals(1, calls)
        }
    }

    @Test fun powUsesOneProfileOrFirstSavedAddressOrDesktopDefault() {
        val file = java.io.File.createTempFile("pow-fixed", ".json")
        try {
            assertEquals("162.159.198.2:443", SniRoute.powPeer(null, file))
            file.writeText("""{"peers":["bad","192.0.2.2:1701","192.0.2.3:443"]}""")
            assertEquals("192.0.2.2:443", SniRoute.powPeer(null, file))
            assertEquals(fixed, SniRoute.powPeer(fixed, file))
        } finally {
            file.delete()
        }
    }

    @Test fun interleavedRoundsCanFinishBeforeSlowerNamesAndNeverReuseAReport() = runBlocking {
        val rows = mutableMapOf<String, SniRow>()
        var batches = 0
        SniBatch({ true }, { name, row -> rows[name] = row }).run(listOf(one, two, three, one)) { names, send ->
            batches++
            assertEquals(listOf(one, two, three), names)
            send(start(two))
            send(start(one))
            send(result("unknown.test", 1))
            send(result(one, 1))
            send(result(one, 1))
            send(result(one, 2))
            assertEquals(RowPhase.QUEUED, rows[one]?.phase)
            send(start(one, 2))
            assertEquals(RowPhase.RECHECKING, rows[one]?.phase)
            send(result(one, 2).put("web_ms", 110))
            assertTrue(rows[one]!!.verified)
            assertFalse(rows[two]!!.final)
            send(result(two, 1, 1))
            send(start(two, 2))
            send(result(two, 2))
            send(start(three))
            send(result(three, 1))
            send(start(three, 2))
            send(result(three, 2, 0).put("status", 400))
        }
        assertEquals(1, batches)
        assertEquals(3, rows.values.count { it.final })
        assertEquals(listOf(one), rows.filterValues { it.verified }.keys.toList())
        assertEquals(100, rows[one]?.latency)
        assertEquals(400, rows[three]?.second?.status)
    }

    @Test fun aChangeDuringConfirmationInvalidatesThePair() {
        var current = true
        val rows = mutableListOf<SniRow>()
        val failed = runCatching {
            runBlocking {
                SniBatch({ current }, { _, row -> rows.add(row) }).run(listOf(one)) { _, send ->
                    send(start(one))
                    send(result(one, 1))
                    send(start(one, 2))
                    current = false
                    send(result(one, 2))
                }
            }
        }.exceptionOrNull()
        assertEquals(ScanStatus.CHANGED, (failed as ScanFailure).reason)
        assertTrue(rows.none { it.verified })
    }

    @Test fun workingWebSurvivesARejectedSecondStartupWithoutCountingAsStable() {
        val first = SniSample.parse(report(one))
        val failed = SniSample.parse(report(one, 0, 400).put("attempted", 0))
        val working = SniRow(first, failed, RowPhase.FINAL)
        val partial = SniRow(SniSample.parse(report(two, 1)), phase = RowPhase.FINAL)
        val rejected = SniRow(failed, phase = RowPhase.FINAL)
        val state = SniScanState(status = ScanStatus.COMPLETE, targets = setOf(one, two, three),
            rows = mapOf(one to working, two to partial, three to rejected))
        assertTrue(working.connected)
        assertFalse(working.verified)
        assertFalse(partial.connected)
        assertEquals(2, state.responded)
        assertEquals(0, state.verified)
        assertEquals(listOf(one, two), state.visible(listOf(three, two, one), "", false, webOnly = true))
        assertEquals(emptyList<String>(), state.visible(listOf(one, two, three), "", true))
    }

    @Test fun missingOrDifferentGatewayNeverProducesEightOfEight() {
        val first = SniSample.parse(report(one))
        val other = SniSample.parse(report(one).put("peer", "192.0.2.2:443"))
        val missing = SniSample.parse(report(one).put("peer", JSONObject.NULL))
        assertFalse(SniRow(first, other, RowPhase.FINAL).verified)
        assertFalse(SniRow(missing, missing, RowPhase.FINAL).verified)
        assertEquals(0, SniRow(SniSample.parse(report(two, 4, 400)), phase = RowPhase.FINAL).replies)
        assertTrue(SniRow(first, first, RowPhase.FINAL).verified)
    }

    @Test fun recentSuccessOnlyChangesOrderAndExpires() {
        val names = listOf(one, two, three)
        val now = 120_000_000L
        val hits = mapOf(one to 1L, three to now - 20, two to now + 500)
        val result = SniHistory.order(names, hits, now)
        assertEquals(listOf(three, one, two), result)
        assertEquals(names, SniHistory.order(names, emptyMap(), now))
    }

    @Test fun networkAndDeviceLimitsBoundParallelism() {
        assertTrue(SniRoute.parallelism(100, 50, false) <= 8)
        assertTrue(SniRoute.parallelism(100_000, 10_000, true) <= 10)
        assertTrue(SniRoute.parallelism(100_000, 10_000, false) in 18..24)
        assertTrue(SniRoute.parallelism(0, 0, false) in 6..24)
    }

    @Test fun noGreenForHeaderOnlyBadStatusTimeoutOrPartial() {
        val valid = SniSample.parse(report(one))
        assertTrue(valid.passedRound)
        assertFalse(SniRow(first = valid).verified)
        listOf(
            JSONObject().put("status", 200), report(one, 0), report(one, 3),
            report(one, status = 400), report(one).put("stage", "closed"),
            report(one).put("attempted", 2), report(one).put("timeout", true),
            report(one).put("error", "closed"), report(one).put("checks", 3),
            report(one).put("status", "200")
        ).forEach {
            val sample = SniSample.parse(it)
            assertFalse(sample.passedRound)
            assertFalse(SniRow(first = valid, second = sample, phase = RowPhase.FINAL).verified)
        }
    }

    @Test fun changedContextAndMissingRowsCannotComplete() {
        for (failRoute in listOf(false, true)) {
            var current = true
            val runner = SniBatch({ current }, { _, _ -> })
            val error = runCatching {
                runBlocking {
                    runner.run(listOf(one, two)) { _, send ->
                        send(start(one))
                        send(result(one, 1))
                        if (failRoute) {
                            send(start(two))
                            send(result(two, 1))
                            current = false
                        }
                    }
                }
            }.exceptionOrNull()
            assertEquals(if (failRoute) ScanStatus.CHANGED else ScanStatus.FAILED, (error as ScanFailure).reason)
        }
    }

    @Test fun stoppingAndFilteringKeepOnlyConfirmedRows() {
        val pass = SniSample.parse(report(one))
        val fast = SniSample.parse(report(two, ms = 25))
        val state = SniScanState(status = ScanStatus.RUNNING, targets = setOf(one, two, three), rows = mapOf(
            one to SniRow(pass, pass, RowPhase.FINAL), two to SniRow(fast, fast, RowPhase.FINAL),
            three to SniRow(pass, phase = RowPhase.RECHECKING),
        ))
        val names = listOf(one, two, three)
        assertEquals(2, state.completed)
        assertEquals(1, state.rechecking)
        assertEquals(names, state.visible(names, "", false))
        val stopped = state.finish(ScanStatus.STOPPED)
        assertEquals(RowPhase.INCOMPLETE, stopped.rows[three]?.phase)
        assertEquals(listOf(two, one), stopped.visible(names, "", true))
        assertEquals(listOf(one), stopped.visible(names, "ONE", true))
        assertTrue(state.finish(ScanStatus.CHANGED).rows.isEmpty())
    }

    @Test fun onlyMatchingNetworkTakesPriorityOverSavedPeers() {
        val file = java.io.File.createTempFile("sni-route", ".json")
        try {
            file.writeText("""{"peers":["bad","192.0.2.1:1701"],"routes":[["wifi",{"peer":"192.0.2.2:443"}]]}""")
            assertEquals("192.0.2.2:443", SniRoute.savedPeer(file, "wifi"))
            assertEquals("192.0.2.1:443", SniRoute.savedPeer(file, "cell"))
        } finally {
            file.delete()
        }
    }

    @Test fun savedGatewayIsScopedToTheRightNetworkAndName() {
        val file = java.io.File.createTempFile("sni-routes", ".json")
        try {
            file.writeText("""{"routes":[["wifi",{"peer":"192.0.2.3:443","sni":"other.test"}],["cell",{"peer":"192.0.2.2:443","sni":"one.test"}],["wifi",{"peer":"192.0.2.1:443","sni":"one.test"}]]}""")
            assertEquals("192.0.2.1:443", SniRoute.savedPeer(file, "wifi", one))
        } finally {
            file.delete()
        }
    }

    @Test fun allRejectedSkipsConfirmationAndUsesBoundedBatches() = runBlocking {
        val sizes = mutableListOf<Int>()
        SniBatch({ true }, { _, _ -> }).run((0..512).map { "host$it.test" }) { names, send ->
            sizes.add(names.size)
            names.forEach { send(start(it)); send(result(it, 1, 0)) }
        }
        assertEquals(listOf(512, 1), sizes)
    }
}
