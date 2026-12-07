// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

internal data class OpenRungNetworkStats(
    val relayCount: Int,
    val countryCount: Int?,
    val maxSessions: Long?,
    val activeSessions: Long?,
    val maxMbps: Long?,
    val fetchedAt: Long,
) {
    companion object {
        fun from(envelope: JSONObject, fetchedAt: Long): OpenRungNetworkStats {
            OpenRungBroker.directoryCountries(envelope)
            val array = envelope.getJSONArray("relays")
            val rows = (0 until array.length()).map(array::getJSONObject)
            val codes = rows.map { it.optString("country_code").uppercase(Locale.ROOT) }
            // A partial total would look like the whole directory's capacity.
            fun total(field: String): Long? {
                if (rows.isEmpty()) return null
                var sum = 0L
                for (row in rows) {
                    val raw = row.opt(field)
                    if (raw !is Int && raw !is Long) return null
                    val value = (raw as Number).toLong()
                    if (value < 0 || sum > Long.MAX_VALUE - value) return null
                    sum += value
                }
                return sum
            }
            return OpenRungNetworkStats(rows.size,
                codes.takeIf { it.all { code -> code.matches(Regex("[A-Z]{2}")) } }?.distinct()?.size,
                total("max_sessions"), total("active_sessions"), total("max_mbps"), fetchedAt)
        }
    }
}

/** Refreshes on user interaction only. Cached bodies retain their broker signature. */
internal object OpenRungDirectory {
    val countries = MutableStateFlow<List<String>>(emptyList())
    val stats = MutableStateFlow<OpenRungNetworkStats?>(null)
    val loading = MutableStateFlow(false)
    val failed = MutableStateFlow(false)
    private val mutex = Mutex()

    internal fun cached(context: Context, now: Long = System.currentTimeMillis()): JSONObject? = runCatching {
        val prefs = context.getSharedPreferences("openrung_directory", Context.MODE_PRIVATE)
        val body = Base64.decode(prefs.getString("body", "").orEmpty(), Base64.NO_WRAP)
        OpenRungBroker.verified(body, prefs.getString("signature", null), now, "api").also {
            OpenRungBroker.directoryCountries(it)
        }
    }.getOrNull()

    suspend fun refresh(context: Context, force: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val prefs = context.getSharedPreferences("openrung_directory", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val envelope = cached(context, now)
            val cached = envelope?.let(OpenRungBroker::directoryCountries)
            countries.value = cached.orEmpty()
            stats.value = envelope?.let { OpenRungNetworkStats.from(it, prefs.getLong("updated", 0)) }
            failed.value = false
            if (!force && cached != null && now - prefs.getLong("updated", 0) in 0..300_000L) return@withLock
            loading.value = true
            try {
                val network = OpenRungNetwork.select(context)
                val response = OpenRungBroker(network.network, context).directory()
                val envelope = OpenRungBroker.verified(response.body, response.signature, System.currentTimeMillis(), "api")
                val available = OpenRungBroker.directoryCountries(envelope)
                prefs.edit().putString("body", Base64.encodeToString(response.body, Base64.NO_WRAP))
                    .putString("signature", response.signature).putLong("updated", now).apply()
                countries.value = available
                stats.value = OpenRungNetworkStats.from(envelope, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed.value = true
            } finally {
                loading.value = false
            }
        }
    }
}
