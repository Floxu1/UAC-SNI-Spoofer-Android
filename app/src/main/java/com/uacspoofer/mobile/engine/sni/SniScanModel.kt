package com.uacspoofer.mobile.engine.sni

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.normalizeSniHostname
import com.uacspoofer.mobile.vpn.NetworkFingerprintResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal data class SniScanState(
    val engine: EngineMode? = null,
    val route: SniRoute? = null,
    val status: ScanStatus = ScanStatus.IDLE,
    val targets: Set<String> = emptySet(),
    val rows: Map<String, SniRow> = emptyMap(),
    val elapsedMs: Long = 0,
) {
    val pow get() = engine == EngineMode.UAC_POW
    val running get() = status == ScanStatus.RUNNING
    val completed get() = targets.count { rows[it]?.final == true }
    val verified get() = targets.count { rows[it]?.verified == true }
    val responded get() = targets.count { (rows[it]?.replies ?: 0) > 0 }
    val waiting get() = targets.count { rows[it]?.phase == RowPhase.QUEUED }
    val rechecking get() = targets.count { rows[it]?.phase == RowPhase.RECHECKING }

    fun visible(names: List<String>, query: String, verifiedOnly: Boolean, webOnly: Boolean = false): List<String> {
        val text = query.trim()
        val result = names.filter {
            it.contains(text, true) && (!verifiedOnly || rows[it]?.verified == true) &&
                (!webOnly || (rows[it]?.replies ?: 0) > 0)
        }
        if (running || rows.isEmpty()) return result
        return result.sortedWith(compareBy<String> { rows[it]?.rank ?: 5 }
            .thenByDescending { rows[it]?.replies ?: 0 }
            .thenBy { rows[it]?.latency ?: Int.MAX_VALUE })
    }

    fun finish(reason: ScanStatus): SniScanState {
        if (reason in setOf(ScanStatus.CHANGED, ScanStatus.NO_IDENTITY, ScanStatus.INVALID_IDENTITY, ScanStatus.NO_NETWORK)) {
            return SniScanState(engine, status = reason)
        }
        val remaining = rows.filterValues { it.first != null }.mapValues { (_, row) ->
            if (row.final) row else row.copy(phase = RowPhase.INCOMPLETE)
        }
        return copy(status = reason, rows = remaining)
    }
}

internal class SniScanModel(private val app: Application) : AndroidViewModel(app) {
    private val resolver = NetworkFingerprintResolver(app)
    private val mutable = MutableStateFlow(SniScanState())
    val state = mutable.asStateFlow()
    private var job: Job? = null

    fun select(engine: EngineMode) {
        if (mutable.value.engine == engine) return
        stop()
        mutable.value = SniScanState(engine)
    }

    fun start(engine: EngineMode, input: List<String>) {
        if (mutable.value.running) return
        val names = input.mapNotNull(::normalizeSniHostname).toSet()
        if (names.isEmpty()) return
        val started = SystemClock.elapsedRealtime()
        val previous = mutable.value
        mutable.value = SniScanState(engine, status = ScanStatus.RUNNING, targets = names)
        job = viewModelScope.launch(Dispatchers.IO) {
            val session = coroutineContext[Job]!!
            fun publish(block: (SniScanState) -> SniScanState) {
                mutable.update { if (session.isActive && it.running && it.targets === names) block(it) else it }
            }
            val result = try {
                val initial = SniRoute.resolve(app, engine, resolver, names.singleOrNull())
                val history = if (initial.fixedPeer == null) SniHistory(app, initial) else null
                val ordered = history?.prioritize(names.sortedByDescending { it == initial.preferred }) ?: names.toList()
                val retained = if (previous.route == initial) previous.rows - names else emptyMap()
                publish { it.copy(route = initial, rows = retained) }
                val current = { initial.isCurrent(resolver) }
                val verified = mutableSetOf<String>()
                var payloadSeen = false
                val runner = SniBatch(current, { name, row ->
                    if (row.replies > 0) payloadSeen = true
                    if (row.verified) verified.add(name)
                    publish { it.copy(rows = it.rows + (name to row)) }
                }, initial.fixedPeer)
                coroutineScope {
                    val watcher = launch {
                        while (isActive) {
                            delay(1500)
                            if (!current()) throw ScanFailure(ScanStatus.CHANGED)
                        }
                    }
                    try {
                        runner.run(ordered) { batch, send ->
                            val events = app.sniRound(initial, batch)
                            val waves = (batch.size + initial.parallelism - 1) / initial.parallelism
                            val waveLimit = if (initial.fixedPeer != null) 43_000L else 74_000L
                            withTimeout(12_000L + waveLimit * waves) { events.collect { send(it) } }
                        }
                    } finally {
                        watcher.cancel()
                    }
                }
                if (session.isActive) history?.record(verified)
                if (payloadSeen || names.size == 1) ScanStatus.COMPLETE else ScanStatus.NO_PATH
            } catch (e: ScanFailure) {
                e.reason
            } catch (_: TimeoutCancellationException) {
                ScanStatus.FAILED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ScanStatus.FAILED
            }
            publish { it.finish(result).copy(elapsedMs = SystemClock.elapsedRealtime() - started) }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        mutable.update { if (it.running) it.finish(ScanStatus.STOPPED) else it }
    }
}
