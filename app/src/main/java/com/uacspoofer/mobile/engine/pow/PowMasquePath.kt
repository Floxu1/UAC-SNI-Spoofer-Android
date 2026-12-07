package com.uacspoofer.mobile.engine.pow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

internal class PowMasquePath {
    class Lease internal constructor() {
        internal val released = CompletableDeferred<Unit>()
    }

    private val current = MutableStateFlow<Lease?>(null)

    @Synchronized
    fun reportReady() {
        if (current.value == null) current.value = Lease()
    }

    @Synchronized
    fun reportUnavailable() {
        val previous = current.value ?: return
        current.value = null
        previous.released.complete(Unit)
    }

    fun isCurrent(lease: Lease): Boolean = current.value === lease

    suspend fun awaitVerified(verify: () -> Boolean): Lease {
        while (true) {
            val lease = current.filterNotNull().first()
            if (verify() && isCurrent(lease)) return lease
            // Readiness and the local listener can become visible in either order.
            delay(100)
        }
    }

    suspend fun awaitRecovery(
        scanMs: Long,
        peerStartupMs: Long,
        nowMs: () -> Long,
        peerSelectedAtMs: () -> Long?,
        verify: () -> Boolean,
    ): Lease? {
        val scanDeadline = nowMs() + scanMs
        withTimeoutOrNull(scanMs) { awaitVerified(verify) }?.let { return it }

        val selected = peerSelectedAtMs() ?: return null
        if (selected > scanDeadline) return null
        // Reserve setup time for the peer already selected when the scan budget ran out.
        while (peerSelectedAtMs() == selected) {
            val remaining = powOuterStartupRemainingMs(nowMs(), scanDeadline, selected, peerStartupMs)
            if (remaining == 0L) return null
            val lease = current.value
            if (lease != null && verify() && isCurrent(lease) && peerSelectedAtMs() == selected) {
                return lease
            }
            delay(minOf(100L, remaining))
        }
        return null
    }

    suspend fun <T : Any> runWhileCurrent(lease: Lease, attempt: suspend () -> T): T? = supervisorScope {
        if (!isCurrent(lease)) return@supervisorScope null
        val work = async { if (isCurrent(lease)) attempt() else null }
        try {
            select {
                lease.released.onAwait { null }
                work.onAwait { if (isCurrent(lease)) it else null }
            }
        } finally {
            work.cancel()
        }
    }
}
