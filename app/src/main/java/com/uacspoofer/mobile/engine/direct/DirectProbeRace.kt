// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import java.net.Proxy
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Successful payload wins. Late probes never escape the parent's lifetime. */
internal suspend fun <T, R> firstVerified(
    candidates: List<T>,
    staggerMs: Long,
    passes: (R) -> Boolean,
    probe: suspend (T) -> R,
): R = coroutineScope {
    require(candidates.isNotEmpty())
    val results = Channel<R>(candidates.size)
    val slots = Semaphore(3)
    val jobs = candidates.mapIndexed { index, candidate ->
        launch {
            delay(index * staggerMs)
            results.send(slots.withPermit { probe(candidate) })
        }
    }
    try {
        var value = results.receive()
        var remaining = candidates.size - 1
        while (!passes(value) && remaining-- > 0) value = results.receive()
        value
    } finally {
        jobs.forEach { it.cancel() }
    }
}

internal suspend fun <T> withDirectHttps(url: URL, proxy: Proxy, read: (HttpsURLConnection) -> T): T =
    withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val conn = url.openConnection(proxy) as HttpsURLConnection
            continuation.invokeOnCancellation { conn.disconnect() }
            try {
                if (continuation.isActive) continuation.resume(read(conn))
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(e)
            } finally {
                conn.disconnect()
            }
        }
    }
