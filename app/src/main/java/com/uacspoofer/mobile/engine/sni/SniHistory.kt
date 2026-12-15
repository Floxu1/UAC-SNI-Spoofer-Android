package com.uacspoofer.mobile.engine.sni

import android.content.Context
import org.json.JSONObject

internal class SniHistory(context: Context, route: SniRoute) {
    private val storage = context.getSharedPreferences("sni_recent_verified", Context.MODE_PRIVATE)
    private val scope = "${route.engine.name}/${route.fingerprint}"
    private val hits = load()

    private fun load(): Map<String, Long> {
        val obj = runCatching { JSONObject(storage.getString(scope, null) ?: "{}") }.getOrNull() ?: return emptyMap()
        return obj.keys().asSequence().associateWith { obj.optLong(it, 0) }
    }

    fun prioritize(names: List<String>) = order(names, hits, System.currentTimeMillis())

    fun record(verified: Collection<String>) {
        if (verified.isEmpty()) return
        val now = System.currentTimeMillis()
        val recent = (hits + verified.associateWith { now }).entries
            .filter { now - it.value in 0..MAX_AGE }
            .sortedByDescending { it.value }.take(48)
        val data = JSONObject()
        recent.forEach { data.put(it.key, it.value) }
        storage.edit().putString(scope, data.toString()).apply()
    }

    companion object {
        private const val MAX_AGE = 24 * 60 * 60 * 1000L

        fun order(names: List<String>, hits: Map<String, Long>, now: Long) =
            names.sortedByDescending { name -> hits[name]?.takeIf { now - it in 0..MAX_AGE } ?: 0L }
    }
}
