package com.uacspoofer.mobile.engine.pow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowOptionalQualityTest {
    @Test
    fun optionalWorkRequiresRecentTrafficAndAnInteractiveDeviceOutsidePowerSave() {
        assertTrue(PowQualityPolicy.allowsOptionalWork(true, false, true, 4_096L, 1))
        assertFalse(PowQualityPolicy.allowsOptionalWork(false, false, true, 4_096L, 1))
        assertFalse(PowQualityPolicy.allowsOptionalWork(true, true, true, 4_096L, 1))
        assertFalse(PowQualityPolicy.allowsOptionalWork(true, false, false, 0L, 1))
    }

    @Test
    fun optionalWorkYieldsToBulkTrafficEvenWhenOnlyOneStreamIsBusy() {
        assertFalse(PowQualityPolicy.allowsOptionalWork(true, false, true, 250L * 1024L, 1))
        assertFalse(PowQualityPolicy.allowsOptionalWork(true, false, true, 40L * 1024L, 16))
    }
    @Test
    fun aRecoveredPrimaryMustPassDataVerificationBeforeAHandback() = kotlinx.coroutines.runBlocking {
        val actions = mutableListOf<String>()
        val failed = PowGhostHandover.verifiedHandback(
            primaryPort = 1819,
            isCurrent = { true },
            probe = { actions += "probe"; -1L },
            beforeRetry = {},
            switch = { _, _ -> actions += "switch" },
        )
        assertFalse(failed)
        org.junit.Assert.assertEquals(listOf("probe", "probe"), actions)

        actions.clear()
        val switched = PowGhostHandover.verifiedHandback(
            primaryPort = 1819,
            isCurrent = { true },
            probe = { actions += "probe"; 200L },
            switch = { port, ms -> actions += "switch:$port:$ms" },
        )
        assertTrue(switched)
        org.junit.Assert.assertEquals(listOf("probe", "switch:1819:200"), actions)
    }

    @Test
    fun aSessionChangeWhileProbingDoesNotSwitchTheNewSession() = kotlinx.coroutines.runBlocking {
        var current = true
        var switched = false
        assertFalse(PowGhostHandover.verifiedHandback(
            primaryPort = 1819,
            isCurrent = { current },
            probe = { current = false; 200L },
            switch = { _, _ -> switched = true },
        ))
        assertFalse(switched)
    }
    @Test
    fun aTransientFailedProbeIsRetriedBeforeReleasingTheCurrentPath() = kotlinx.coroutines.runBlocking {
        var probes = 0
        var waits = 0
        val switched = PowGhostHandover.verifiedHandback(
            primaryPort = 1819,
            isCurrent = { true },
            probe = { if (++probes == 1) -1L else 200L },
            beforeRetry = { waits++ },
            switch = { _, _ -> org.junit.Assert.assertEquals(2, probes) },
        )
        assertTrue(switched)
        org.junit.Assert.assertEquals(1, waits)
    }
}
