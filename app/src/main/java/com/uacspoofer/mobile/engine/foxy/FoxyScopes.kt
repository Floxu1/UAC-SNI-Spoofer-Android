package com.uacspoofer.mobile.engine.foxy

import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

internal fun foxyCoroutineGuard(tag: String): CoroutineExceptionHandler = CoroutineExceptionHandler { _, error ->
    if (error is CancellationException) return@CoroutineExceptionHandler
    runCatching {
        AppLogRepository.warning(LogSource.APP, "Foxy: background task ($tag) failed", error)
    }
}

internal suspend fun foxyRunQuietly(tag: String, block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        runCatching {
            AppLogRepository.warning(LogSource.APP, "Foxy: background task ($tag) failed", error)
        }
    }
}
