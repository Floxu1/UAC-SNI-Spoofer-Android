package com.uacspoofer.mobile.engine.sni

import com.uacspoofer.mobile.engine.normalizeSniHostname
import com.uacspoofer.mobile.engine.direct.ipv4H2Peer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import kotlin.math.roundToInt

internal enum class ScanStatus { IDLE, RUNNING, COMPLETE, STOPPED, NO_IDENTITY, INVALID_IDENTITY, NO_NETWORK, NO_PATH, CHANGED, UNAVAILABLE, FAILED }
internal class ScanFailure(val reason: ScanStatus) : Exception(reason.name)

internal data class SniSample(
    val status: Int?, val stage: String, val timedOut: Boolean,
    val attempts: Int, val passed: Int, val checks: Int, val elapsed: Long, val latency: Int?,
    val error: Boolean, val peer: String?, val reopened: Boolean,
) {
    val replies: Int
        get() = if (!error && peer != null && status != null && status in 200..299 && checks == 4 &&
            attempts in 1..checks && passed in 1..attempts && stage in setOf("ready", "web", "closed")) passed else 0

    val passedRound get() = stage == "ready" && !timedOut && attempts == 4 && replies == 4

    companion object {
        private fun gateway(raw: String): String? {
            ipv4H2Peer(raw)?.let { return it }
            if (!raw.startsWith("[") || !raw.endsWith("]:443")) return null
            val literal = raw.substring(1, raw.length - 5)
            if (':' !in literal || literal.any { it !in "0123456789abcdefABCDEF:" }) return null
            return raw.takeIf { runCatching { java.net.InetAddress.getByName(literal) }.getOrNull() is java.net.Inet6Address }
        }

        fun parse(json: JSONObject) = SniSample(
            json.opt("status") as? Int, json.optString("stage"), json.optBoolean("timeout"),
            json.opt("attempted") as? Int ?: 0, json.opt("passed") as? Int ?: 0,
            json.opt("checks") as? Int ?: 0, json.optLong("ms", 0), json.opt("web_ms") as? Int,
            !json.isNull("error") || json.opt("timeout") !is Boolean,
            gateway(json.optString("peer")), json.optBoolean("reopened"),
        )
    }
}

internal enum class RowPhase { PROBING, QUEUED, RECHECKING, INCOMPLETE, FINAL }

internal data class SniRow(
    val first: SniSample? = null,
    val second: SniSample? = null,
    val phase: RowPhase = RowPhase.PROBING,
    val singleRound: Boolean = false,
) {
    val final get() = phase == RowPhase.FINAL
    val connected get() = first?.passedRound == true
    val verified get() = final && connected && if (singleRound) second == null
        else second?.passedRound == true && first?.peer == second.peer
    val replies get() = (first?.replies ?: 0) + (second?.replies ?: 0)
    val latency = listOfNotNull(first?.latency, second?.latency).takeIf { it.isNotEmpty() }?.average()?.roundToInt()
    val rank get() = when {
        verified -> 0
        connected -> 1
        replies > 0 -> 2
        !final -> 3
        else -> 4
    }
}

internal class SniBatch(
    private val isCurrent: () -> Boolean,
    private val update: (String, SniRow) -> Unit,
    private val fixedPeer: String? = null,
) {
    suspend fun run(names: List<String>, measure: suspend (List<String>, (JSONObject) -> Unit) -> Unit) {
        val valid = names.mapNotNull(::normalizeSniHostname).distinct()
        if (valid.isEmpty()) throw ScanFailure(ScanStatus.FAILED)
        for (batch in valid.chunked(512)) {
            val context = currentCoroutineContext()
            fun validate() {
                context.ensureActive()
                if (!isCurrent()) throw ScanFailure(ScanStatus.CHANGED)
            }
            validate()
            val pending = batch.toMutableSet()
            val progress = mutableMapOf<String, SniRow>()
            measure(batch) { event ->
                context.ensureActive()
                val started = event.optString("started")
                val name = started.ifEmpty { event.optString("name") }
                if (name !in pending) return@measure
                val round = event.opt("round") as? Int ?: return@measure
                if (fixedPeer != null && round != 1) return@measure
                val last = progress[name]
                val row = when {
                    started.isNotEmpty() && round == 1 && last == null -> SniRow(singleRound = fixedPeer != null)
                    started.isNotEmpty() && round == 2 && last?.phase == RowPhase.QUEUED -> {
                        validate()
                        last.copy(phase = RowPhase.RECHECKING)
                    }
                    started.isNotEmpty() -> return@measure
                    round == 1 && last?.phase == RowPhase.PROBING -> {
                        val sample = sample(event)
                        if (last.singleRound && sample.passedRound) validate()
                        val recheck = !last.singleRound && sample.passedRound
                        last.copy(first = sample, phase = if (recheck) RowPhase.QUEUED else RowPhase.FINAL)
                    }
                    round == 2 && last?.phase == RowPhase.RECHECKING -> {
                        validate()
                        last.copy(second = sample(event), phase = RowPhase.FINAL)
                    }
                    else -> return@measure
                }
                progress[name] = row
                if (row.final) pending.remove(name)
                update(name, row)
            }
            validate()
            if (pending.isNotEmpty()) throw ScanFailure(ScanStatus.FAILED)
        }
    }

    private fun sample(event: JSONObject): SniSample {
        if (fixedPeer != null && event.optString("peer") != fixedPeer) throw ScanFailure(ScanStatus.CHANGED)
        return SniSample.parse(event)
    }
}
