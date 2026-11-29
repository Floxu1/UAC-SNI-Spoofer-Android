// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineDirectIntroTest {
    @Test
    fun firstOpenAfterUpdateUsesDirect() {
        for (stored in EngineMode.entries) {
            assertEquals(EngineMode.UAC_DIRECT, EngineDirectIntro.resolve(stored, introApplied = false))
        }
    }

    @Test
    fun laterOpensKeepUserChoice() {
        for (stored in EngineMode.entries) {
            assertEquals(stored, EngineDirectIntro.resolve(stored, introApplied = true))
        }
    }
}
