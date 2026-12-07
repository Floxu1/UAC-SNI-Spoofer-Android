package com.uacspoofer.mobile.engine.pow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowRecoveryTimingTest {
    @Test
    fun `failed stop send skips acknowledgement and still cleans up`() = runBlocking {
        val calls = mutableListOf<String>()
        completePsiphonStop(
            sendStop = {
                calls += "send"
                error("Inner hop is not bound")
            },
            awaitAck = { calls += "await" },
            cleanup = { calls += "cleanup" },
        )
        assertEquals(listOf("send", "cleanup"), calls)
    }

    @Test
    fun `successful send waits for acknowledgement before releasing the binding`() = runBlocking {
        val calls = mutableListOf<String>()
        completePsiphonStop(
            sendStop = { calls += "send" },
            awaitAck = { calls += "ack" },
            cleanup = { calls += "cleanup" },
        )
        assertEquals(listOf("send", "ack", "cleanup"), calls)
    }

    @Test
    fun `cancelling the acknowledgement wait still releases the binding`() = runBlocking {
        val waitingForAck = CompletableDeferred<Unit>()
        var cleanedUp = false
        val stopping = launch {
            completePsiphonStop(
                sendStop = {},
                awaitAck = {
                    waitingForAck.complete(Unit)
                    awaitCancellation()
                },
                cleanup = {
                    yield()
                    cleanedUp = true
                },
            )
        }
        waitingForAck.await()
        stopping.cancelAndJoin()
        assertTrue(cleanedUp)
    }

    @Test
    fun `peer selected just before scan deadline keeps its setup time`() {
        assertEquals(11_840L, powOuterStartupRemainingMs(14_000, 14_000, 13_840, 12_000))
        assertEquals(0L, powOuterStartupRemainingMs(25_840, 14_000, 13_840, 12_000))
    }

    @Test
    fun `scan without a live selected peer cannot use setup time`() {
        assertEquals(0L, powOuterStartupRemainingMs(14_000, 14_000, null, 12_000))
        assertEquals(0L, powOuterStartupRemainingMs(14_001, 14_000, 14_001, 12_000))
        assertEquals(0L, powOuterStartupRemainingMs(14_000, 14_000, 13_840, 0))
    }

    @Test
    fun `setup window cannot expire before the scan budget`() {
        assertEquals(1_000L, powOuterStartupRemainingMs(13_000, 14_000, 500, 12_000))
        assertEquals(1_000L, powOuterStartupRemainingMs(13_000, 14_000, null, 12_000))
    }
}
