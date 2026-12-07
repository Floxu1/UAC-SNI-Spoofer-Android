package com.uacspoofer.mobile.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Global native resources outlive an individual Android service instance. */
internal class VpnRouteLifecycle(private val scope: CoroutineScope) {
    val mutex = Mutex()
    @Volatile private var retirement: Deferred<Unit>? = null

    @Synchronized
    fun retire(workers: Job?, cleanup: suspend () -> Unit): Job {
        val previous = retirement
        val pending = scope.async {
            previous?.join()
            // A worker's cancellation handler may need the route lock itself.
            workers?.join()
            mutex.withLock { cleanup() }
        }
        retirement = pending
        return pending
    }

    suspend fun awaitRetirement() {
        while (true) {
            val pending = retirement ?: return
            pending.await()
            if (retirement === pending) return
        }
    }
}

internal class VpnDisconnectGate {
    data class Completion(val reconnect: Boolean, val closeTasks: Boolean)

    private data class Stop(val token: Long, var closeTasks: Boolean, var reconnect: Boolean = false)
    private var current: Stop? = null

    @Synchronized
    fun begin(token: Long, closeTasks: Boolean) {
        check(current == null)
        current = Stop(token, closeTasks)
    }

    @Synchronized
    fun repeatStop(closeTasks: Boolean): Boolean {
        val stop = current ?: return false
        stop.reconnect = false
        stop.closeTasks = stop.closeTasks || closeTasks
        return true
    }

    @Synchronized
    fun queueConnect(): Boolean {
        val stop = current ?: return false
        stop.reconnect = true
        return true
    }

    @Synchronized
    fun isStopping(token: Long): Boolean = current?.token == token

    @Synchronized
    fun isStopping(): Boolean = current != null

    @Synchronized
    fun finish(token: Long): Completion? {
        val stop = current?.takeIf { it.token == token } ?: return null
        current = null
        return Completion(stop.reconnect, stop.closeTasks)
    }
}
