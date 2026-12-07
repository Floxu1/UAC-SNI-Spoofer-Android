// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DirectH2StartupTest {

    @Test fun registrationFailureCanTryTheOtherDirectIdentity() = runBlocking {
        val port = startDirectH2WithFallback(true, { error("api: connection timeout") }, { 10808 })
        assertEquals(10808, port)
    }

    @Test fun typedNetworkErrorsRetryAndLocalPermissionErrorsStop() = runBlocking {
        for (code in listOf("wireguard_data_timeout", "permission_denied", "cancelled")) {
            var retries = 0
            val result = runCatching {
                startDirectH2WithFallback(true, { error("direct_route/$code: detail") },
                    { retries++; 10808 })
            }
            assertEquals(if (code == "wireguard_data_timeout") 1 else 0, retries)
            assertEquals(code == "wireguard_data_timeout", result.isSuccess)
        }
    }

    @Test
    fun connectIpRejectTriesVerifiedProfileEvenWithoutFragmentation() = runBlocking {
        val port = startDirectH2WithFallback(
            allowRetry = false,
            startPrimary = { error("masque: h2 connect-ip status 400") },
            startWithoutFragments = { error("Unverified profile must not run") },
            startRemembered = { 4321 },
        )
        assertEquals(4321, port)
    }

    @Test
    fun savedGatewayIsLimitedToSupportedIpv4H2Peers() {
        assertEquals("192.0.2.1:443", ipv4H2Peer("192.0.2.1:1701"))
        assertEquals("192.0.2.1:443", ipv4H2Peer("192.0.2.1:443"))
        assertNull(ipv4H2Peer("192.0.2.256:443"))
        assertNull(ipv4H2Peer("192.0.2.1:2408"))
        assertNull(ipv4H2Peer("[2001:db8::1]:443"))
    }

    @Test
    fun aSuccessfulPrimaryKeepsItsOriginalRoute() = runBlocking {
        val port = startDirectH2WithFallback(
            allowRetry = true,
            startPrimary = { 1234 },
            startWithoutFragments = { error("Fallback must never run after a successful startup") },
        )
        assertEquals(1234, port)
    }

    @Test
    fun masqueCandidateTimeoutTriesTheCompatibilityProfileOnce() = runBlocking {
        var fallbackCalls = 0
        val port = startDirectH2WithFallback(
            allowRetry = true,
            startPrimary = { error("masque: candidate startup timed out") },
            startWithoutFragments = { fallbackCalls++; 4321 },
        )
        assertEquals(4321, port)
        assertEquals(1, fallbackCalls)
    }

    @Test
    fun otherErrorsAndDisabledRetriesKeepTheOriginalFailure() = runBlocking {
        val cases = listOf(
            IllegalStateException("masque: candidate startup timed out") to false,
            IllegalStateException("UAC Direct native core failed to load") to true,
        )
        for ((failure, allowRetry) in cases) {
            val result = runCatching {
                startDirectH2WithFallback(
                    allowRetry,
                    startPrimary = { throw failure },
                    startWithoutFragments = { error("Fallback must not run") },
                )
            }
            assertSame(failure, result.exceptionOrNull())
        }
    }
}
