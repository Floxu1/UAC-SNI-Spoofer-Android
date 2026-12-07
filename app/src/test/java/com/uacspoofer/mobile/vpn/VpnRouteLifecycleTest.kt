package com.uacspoofer.mobile.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRouteLifecycleTest {
    @Test
    fun queuedConnectStaysQueuedWhileStopIsDraining() {
        val gate = VpnDisconnectGate()
        gate.begin(10, closeTasks = false)
        assertTrue(gate.queueConnect())
        assertTrue(gate.isStopping(10))
        assertNull(gate.finish(9))
        assertTrue(gate.isStopping(10))

        assertEquals(VpnDisconnectGate.Completion(reconnect = true, closeTasks = false), gate.finish(10))
        assertFalse(gate.queueConnect())
        assertNull(gate.finish(10))
    }

    @Test
    fun repeatedStopCancelsAQueuedConnectAndOlderCallbacksCannotClaimNewerStop() {
        val gate = VpnDisconnectGate()
        gate.begin(1, closeTasks = false)
        assertTrue(gate.queueConnect())
        assertTrue(gate.repeatStop(closeTasks = true))
        assertEquals(VpnDisconnectGate.Completion(reconnect = false, closeTasks = true), gate.finish(1))

        gate.begin(2, closeTasks = false)
        assertNull(gate.finish(1))
        assertTrue(gate.isStopping(2))
        assertEquals(VpnDisconnectGate.Completion(reconnect = false, closeTasks = false), gate.finish(2))
    }

    @Test
    fun aRecreatedServiceWaitsForPreviousWorkersAndTheirCleanup() = runBlocking {
        withTimeout(3_000) {
            val routes = VpnRouteLifecycle(this)
            val finishOldWorker = CompletableDeferred<Unit>()
            val finishCleanup = CompletableDeferred<Unit>()
            val cleanupEntered = CompletableDeferred<Unit>()
            val oldWorker = launch(start = CoroutineStart.UNDISPATCHED) {
                routes.mutex.withLock { finishOldWorker.await() }
            }
            val retirement = routes.retire(oldWorker) {
                cleanupEntered.complete(Unit)
                finishCleanup.await()
            }
            val newConnection = async(start = CoroutineStart.UNDISPATCHED) {
                routes.awaitRetirement()
                routes.mutex.withLock { "new engine running" }
            }

            assertFalse(newConnection.isCompleted)
            finishOldWorker.complete(Unit)
            cleanupEntered.await()
            assertFalse(newConnection.isCompleted)
            finishCleanup.complete(Unit)

            assertEquals("new engine running", newConnection.await())
            assertTrue(retirement.isCompleted)
        }
    }
}
