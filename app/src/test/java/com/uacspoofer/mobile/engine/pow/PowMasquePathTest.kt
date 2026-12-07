package com.uacspoofer.mobile.engine.pow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowMasquePathTest {
    @Test
    fun `a peer picked before the recovery deadline can still validate`() = runBlocking {
        withTimeout(2_000) {
            val path = PowMasquePath()
            val graceStarted = CompletableDeferred<Unit>()
            var now = 0L
            val recovery = async {
                path.awaitRecovery(
                    scanMs = 30,
                    peerStartupMs = 500,
                    nowMs = { now },
                    peerSelectedAtMs = {
                        now = 30L
                        graceStarted.complete(Unit)
                        20L
                    },
                    verify = { true },
                )
            }
            graceStarted.await()
            path.reportReady()
            assertTrue(path.isCurrent(checkNotNull(recovery.await())))
        }
    }

    @Test
    fun `a peer picked after the deadline cannot prolong recovery`() = runBlocking {
        val path = PowMasquePath()
        val lease = path.awaitRecovery(
            scanMs = 10,
            peerStartupMs = 500,
            nowMs = { 0L },
            peerSelectedAtMs = { 11L },
            verify = { error("a late peer should not be verified") },
        )
        assertNull(lease)
    }

    @Test
    fun `waits for native readiness and the SOCKS listener`() = runBlocking {
        withTimeout(2_000) {
            val path = PowMasquePath()
            val probed = CompletableDeferred<Unit>()
            var accepts = false
            val ready = async { path.awaitVerified { probed.complete(Unit); accepts } }
            yield()
            assertFalse(probed.isCompleted)
            path.reportReady()
            probed.await()
            assertFalse(ready.isCompleted)
            accepts = true
            assertTrue(path.isCurrent(ready.await()))
        }
    }

    @Test
    fun `path loss cancels a running attempt and the new path can start it again`() = runBlocking {
        withTimeout(2_000) {
            val path = PowMasquePath()
            path.reportReady()
            val first = path.awaitVerified { true }
            val sent = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val attempt = async {
                path.runWhileCurrent(first) {
                    sent.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }
            }
            sent.await()
            path.reportUnavailable()
            assertNull(attempt.await())
            assertTrue(stopped.isCompleted)

            val next = async { path.awaitVerified { true } }
            yield()
            assertFalse(next.isCompleted)
            path.reportReady()
            val replacement = next.await()
            assertNotSame(first, replacement)
            assertEquals("fresh attempt", path.runWhileCurrent(replacement) { "fresh attempt" })
        }
    }

    @Test
    fun `rapid recovery cannot make an old path eligible to start`() = runBlocking {
        withTimeout(2_000) {
            val path = PowMasquePath()
            path.reportReady()
            val old = path.awaitVerified { true }
            path.reportUnavailable()
            path.reportReady()
            assertNull(path.runWhileCurrent(old) { error("stale attempt was dispatched") })
        }
    }

    @Test
    fun `cancellation while waiting survives later native readiness`() = runBlocking {
        val path = PowMasquePath()
        var testedSocks = false
        val waiting = async { path.awaitVerified { testedSocks = true; true } }
        yield()
        waiting.cancelAndJoin()
        path.reportReady()
        yield()
        assertFalse(testedSocks)
    }
}
