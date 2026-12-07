// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import com.uacspoofer.mobile.settings.NetworkGuardStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DirectEngineStore private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    init {
        if (!prefs.contains(KEY_MASQUE_H2_SNI)) {
            prefs.edit().putString(KEY_MASQUE_H2_SNI, DirectEngineSettings.DEFAULT.masqueH2Sni).apply()
        }
    }

    private val mutable = MutableStateFlow(load())
    val settings: StateFlow<DirectEngineSettings> = mutable.asStateFlow()

    fun snapshot(): DirectEngineSettings =
        mutable.value.copy(iranDirect = NetworkGuardStore.get(appContext).snapshot().iranDirect)

    @Synchronized
    fun save(value: DirectEngineSettings) {
        val v = value.copy(
            adaptiveClientHello = true,
            openRung = value.openRung && (com.uacspoofer.mobile.BuildConfig.OPENRUNG_TEST || com.uacspoofer.mobile.BuildConfig.DEBUG),
        ).validated()
        NetworkGuardStore.get(appContext).setIranDirect(v.iranDirect)
        prefs.edit()
            .remove("openRungCellular")
            .putString("openRungCountry", v.openRungCountry)
            .putBoolean("openRung", v.openRung)
            .remove("googleFronting")
            .remove("echEnabled")
            .remove("adaptiveClientHello")
            .remove("wireGuardOverDirect")
            .putBoolean(UNLOCKED_CONNECTION_METHOD, v.wireGuardOverDirect)
            .putString(KEY_MASQUE_H2_SNI, v.masqueH2Sni)
            .remove("scanRangesByLatency")
            .putString("scanMode", v.scanMode.id)
            .putBoolean("strictDns", v.strictDns)
            .putBoolean("learnRoutes", v.learnRoutes)
            .putBoolean("autoSelectDns", v.autoSelectDns)
            .putString("exitProvider", v.exitProvider.id)
            .putString("riseupCountry", v.riseupCountry)
            .putString("gateCountry", v.gateCountry)
            .putInt("gateCacheHours", v.gateCacheHours)
            .putString("exitCountryCode", v.exitCountryCode)
            .putBoolean("fragmentEnabled", v.fragmentEnabled)
            .putString("variant", v.variant)
            .putString("helloLengths", v.helloLengths)
            .putString("helloDelays", v.helloDelays)
            .putInt("helloMaxSplit", v.helloMaxSplit)
            .putBoolean("secondStageEnabled", v.secondStageEnabled)
            .putString("secondLengths", v.secondLengths)
            .putString("secondDelays", v.secondDelays)
            .putInt("secondMaxSplit", v.secondMaxSplit)
            .putBoolean("tcpFragmentEnabled", v.tcpFragmentEnabled)
            .putString("tcpLengths", v.tcpLengths)
            .putString("tcpDelays", v.tcpDelays)
            .putInt("tcpMaxSplit", v.tcpMaxSplit)
            .putBoolean("udpNoise", v.udpNoise)
            .putBoolean("blockQuic", v.blockQuic)
            .putBoolean("ipv6", v.ipv6)
            .putBoolean("iranDirect", v.iranDirect)
            .putString("unfilteredDns", v.unfilteredDns)
            .putString("domesticDns", v.domesticDns)
            .apply()
        mutable.value = v.copy(iranDirect = NetworkGuardStore.get(appContext).snapshot().iranDirect)
    }

    fun resetToDefaults() = save(DirectEngineSettings.DEFAULT)

    private fun load(): DirectEngineSettings {
        val d = DirectEngineSettings.DEFAULT
        fun s(k: String, def: String) = prefs.getString(k, def) ?: def
        fun b(k: String, def: Boolean) = prefs.getBoolean(k, def)
        val iran = runCatching { NetworkGuardStore.get(appContext).snapshot().iranDirect }
            .getOrElse { b("iranDirect", d.iranDirect) }
        return DirectEngineSettings(
            openRungCountry = s("openRungCountry", ""),
            openRung = (com.uacspoofer.mobile.BuildConfig.OPENRUNG_TEST || com.uacspoofer.mobile.BuildConfig.DEBUG) && b("openRung", d.openRung),
            wireGuardOverDirect = b(UNLOCKED_CONNECTION_METHOD, d.wireGuardOverDirect),
            masqueH2Sni = s(KEY_MASQUE_H2_SNI, d.masqueH2Sni),
            scanMode = DirectScanMode.fromStored(prefs.getString("scanMode", null), b("scanRangesByLatency", false)),
            strictDns = b("strictDns", d.strictDns),
            learnRoutes = b("learnRoutes", d.learnRoutes),
            autoSelectDns = b("autoSelectDns", d.autoSelectDns),
            exitProvider = DirectExitProvider.stored(prefs.getString("exitProvider", null), s("exitCountryCode", "")),
            riseupCountry = s("riseupCountry", ""),
            gateCountry = s("gateCountry", ""),
            gateCacheHours = prefs.getInt("gateCacheHours", 6),
            exitCountryCode = prefs.getString("exitCountryCode", d.exitCountryCode) ?: d.exitCountryCode,
            fragmentEnabled = b("fragmentEnabled", d.fragmentEnabled),
            variant = s("variant", d.variant),
            helloLengths = s("helloLengths", d.helloLengths),
            helloDelays = s("helloDelays", d.helloDelays),
            helloMaxSplit = prefs.getInt("helloMaxSplit", d.helloMaxSplit),
            secondStageEnabled = b("secondStageEnabled", d.secondStageEnabled),
            secondLengths = s("secondLengths", d.secondLengths),
            secondDelays = s("secondDelays", d.secondDelays),
            secondMaxSplit = prefs.getInt("secondMaxSplit", d.secondMaxSplit),
            tcpFragmentEnabled = b("tcpFragmentEnabled", d.tcpFragmentEnabled),
            tcpLengths = s("tcpLengths", d.tcpLengths),
            tcpDelays = s("tcpDelays", d.tcpDelays),
            tcpMaxSplit = prefs.getInt("tcpMaxSplit", d.tcpMaxSplit),
            udpNoise = b("udpNoise", d.udpNoise),
            blockQuic = b("blockQuic", d.blockQuic),
            ipv6 = b("ipv6", d.ipv6),
            iranDirect = iran,
            unfilteredDns = s("unfilteredDns", d.unfilteredDns),
            domesticDns = s("domesticDns", d.domesticDns),
        ).validated()
    }

    companion object {
        private const val PREFS = "engine_direct_v2"
        private const val KEY_MASQUE_H2_SNI = "masqueH2Sni"
        // Only choices made after the connection menu became hidden may override the default.
        private const val UNLOCKED_CONNECTION_METHOD = "unlockedWireGuardOverDirect"
        @Volatile private var instance: DirectEngineStore? = null
        fun get(context: Context): DirectEngineStore = instance ?: synchronized(this) {
            instance ?: DirectEngineStore(context.applicationContext).also { instance = it }
        }
    }
}
