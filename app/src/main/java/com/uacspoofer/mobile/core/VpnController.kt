// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

package com.uacspoofer.mobile.core

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.uacspoofer.mobile.engine.direct.DirectExitProvider
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.settings.NetworkGuardStore
import com.uacspoofer.mobile.vpn.UacVpnService

object VpnController {
    fun start(context: Context) {
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_CONNECT)
        ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_DISCONNECT)
        context.startService(intent)
    }

    fun close(context: Context) {
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_CLOSE)
        context.startService(intent)
    }

    fun switchProfile(context: Context) {
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_SWITCH_PROFILE)
        context.startService(intent)
    }

    fun applyTorExit(context: Context) {
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.CONNECTED && state != ConnectionState.CONNECTING) return
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_APPLY_TOR_EXIT)
        context.startService(intent)
    }

    fun applyPowExit(context: Context) {
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.CONNECTED && state != ConnectionState.CONNECTING) return
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_APPLY_POW_EXIT)
        context.startService(intent)
    }

    fun selectDirectExit(context: Context, countryCode: String) {
        updateDirectExit(context) { current ->
            if (current.openRung) current.copy(openRungCountry = countryCode) else when (current.exitProvider) {
                DirectExitProvider.RISEUP -> current.copy(riseupCountry = countryCode)
                DirectExitProvider.VPN_GATE -> current.copy(gateCountry = countryCode)
                DirectExitProvider.PSIPHON -> current.copy(exitCountryCode = countryCode)
                DirectExitProvider.AUTOMATIC -> current
            }
        }
    }

    fun selectDirectProvider(context: Context, provider: DirectExitProvider) =
        updateDirectExit(context) { it.copy(exitProvider = provider, wireGuardOverDirect = true) }

    private fun updateDirectExit(context: Context, change: (com.uacspoofer.mobile.engine.direct.DirectEngineSettings) -> com.uacspoofer.mobile.engine.direct.DirectEngineSettings) {
        val store = DirectEngineStore.get(context)
        val current = store.snapshot()
        val next = change(current).validated()
        if (next == current) return
        store.save(next)
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.CONNECTED && state != ConnectionState.CONNECTING) return
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_APPLY_DIRECT_EXIT)
        context.startService(intent)
    }

    fun applyNetworkGuard(context: Context) {
        val state = ConnectionStateStore.state.value
        val live = state == ConnectionState.CONNECTED ||
            state == ConnectionState.CONNECTING ||
            state == ConnectionState.DISCONNECTING ||
            NetworkGuardStore.blocking.value
        if (!live) return
        val intent = Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_APPLY_NETWORK_GUARD)
        context.startService(intent)
    }

    /** Rebuild routing so newly added/removed direct domains take effect without reconnect. */
    fun applyDirectWhitelist(context: Context) {
        if (ConnectionStateStore.state.value != ConnectionState.CONNECTED) return
        val intent = Intent(context, UacVpnService::class.java)
            .setAction(UacVpnService.ACTION_APPLY_DIRECT_WHITELIST)
        context.startService(intent)
    }
}
