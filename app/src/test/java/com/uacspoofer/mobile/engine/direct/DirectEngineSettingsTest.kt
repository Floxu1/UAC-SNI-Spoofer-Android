// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectEngineSettingsTest {
    @Test
    fun defaultsUseDirectWithBalancedSearchAndAutomaticDns() {
        assertEquals(DirectScanMode.BALANCED, DirectEngineSettings.DEFAULT.scanMode)
        assertTrue(DirectEngineSettings.DEFAULT.autoSelectDns)
        assertTrue(DirectEngineSettings.DEFAULT.wireGuardOverDirect)
        assertFalse(DirectEngineSettings.DEFAULT.openRung)
    }

    @Test
    fun storedModeTakesPrecedenceOverLegacySwitch() {
        assertEquals(DirectScanMode.BALANCED, DirectScanMode.fromStored(null))
        assertEquals(DirectScanMode.DEEP, DirectScanMode.fromStored(null, legacyRangeScan = true))
        assertEquals(DirectScanMode.TURBO, DirectScanMode.fromStored("turbo", legacyRangeScan = true))
    }
}
