// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import com.uacspoofer.mobile.vpn.NetworkFingerprintResolver
import org.json.JSONObject

/** Private, expiring route hints. Never stores hostnames, destinations or payload. */
internal class DirectPathMemory(context: Context) {
    private val networks = NetworkFingerprintResolver(context)
    private val prefs = context.getSharedPreferences("direct_path_memory", Context.MODE_PRIVATE)
    fun network(): String? = runCatching { networks.capture() }.getOrNull()
        ?.takeIf { it.networkHandle >= 0 }?.exactStorageKey()

    fun recall(network: String?, name: String): String? {
        if (network == null) return null
        val entry = prefs.getString("$network/$name", null) ?: return null
        return runCatching {
            val record = JSONObject(entry)
            record.getString("value").takeIf { System.currentTimeMillis() - record.getLong("at") in 0..MAX_AGE }
        }.getOrNull()
    }

    fun remember(network: String?, name: String, value: String) {
        if (network == null) return
        val now = System.currentTimeMillis()
        val records = prefs.all
        val key = "$network/$name"
        val edit = prefs.edit()
        if (records.size >= 32 && key !in records) {
            records.minByOrNull { runCatching { JSONObject(it.value.toString()).getLong("at") }.getOrDefault(0L) }
                ?.let { edit.remove(it.key) }
        }
        edit.putString(key, JSONObject().put("at", now).put("value", value).toString()).apply()
    }

    fun forget(network: String?, name: String? = null) {
        if (network == null) return
        val edit = prefs.edit()
        if (name == null) prefs.all.keys.filter { it.startsWith("$network/") }.forEach { edit.remove(it) }
        else edit.remove("$network/$name")
        edit.apply()
    }

    companion object { private const val MAX_AGE = 24 * 60 * 60 * 1000L }
}
