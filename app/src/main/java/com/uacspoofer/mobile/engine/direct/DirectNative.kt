// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.net.VpnService

internal object DirectNative {
    private val loadError = runCatching {
        System.loadLibrary("Direct")
        System.loadLibrary("direct_jni")
    }.exceptionOrNull()

    private var idle = false

    @Synchronized
    fun attach(service: VpnService) {
        check(loadError == null) { "UAC Direct native core failed to load: ${loadError?.message}" }
        nativeAttach(service)
        nativeSetIdle(false)
        idle = false
    }

    @Synchronized
    fun setIdle(value: Boolean) {
        if (idle != value) {
            nativeSetIdle(value)
            idle = value
        }
    }

    @JvmStatic external fun nativeGateStack(fd: Int, address: Int, mtu: Int, port: Int): Int
    @JvmStatic private external fun nativeSetIdle(idle: Boolean)
    fun detach() = nativeDetach()
    fun startProxy(config: String): Int = nativeStart(config)
    fun stop(): Int = nativeStop()
    fun isRunning(): Boolean = nativeIsRunning()
    fun isReady(): Boolean = nativeIsReady()
    fun lastError(): String = nativeLastError()
    fun lastLog(): String = nativeLastLog()

    @JvmStatic private external fun nativeAttach(service: VpnService)
    @JvmStatic private external fun nativeDetach()
    @JvmStatic private external fun nativeStart(config: String): Int
    @JvmStatic private external fun nativeStop(): Int
    @JvmStatic private external fun nativeIsRunning(): Boolean
    @JvmStatic private external fun nativeIsReady(): Boolean
    @JvmStatic private external fun nativeLastError(): String
    @JvmStatic private external fun nativeLastLog(): String
}
