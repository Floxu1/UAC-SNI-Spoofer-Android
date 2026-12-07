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

class OpenVpnStartupDiagnosticTest {
    @Test fun localPreflightKeepsTheSpecificError() {
        val diagnostic = OpenVpnStartupDiagnostic()
        val reason = "Options error: Temporary directory (--tmp-dir) fails with '/tmp': Permission denied (errno=13)"
        diagnostic.record(reason)
        diagnostic.record("Options error: Please correct these errors.")
        diagnostic.record("Exiting due to fatal error")
        val error = diagnostic.exitError()
        assertTrue(error is OpenVpnLocalOptionsException)
        assertEquals(reason, error.message)
    }

    @Test fun relayErrorRemainsRetryable() {
        val diagnostic = OpenVpnStartupDiagnostic()
        diagnostic.record("TLS Error: TLS handshake failed")
        diagnostic.record("Exiting due to fatal error")
        assertFalse(diagnostic.exitError() is OpenVpnLocalOptionsException)
        assertEquals("TLS Error: TLS handshake failed", diagnostic.detail)
    }
}
