package com.uacspoofer.mobile.engine.sni

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import com.uacspoofer.mobile.engine.pow.AetherNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val START = 1
private const val EVENT = 2
private const val FINISHED = 3
private const val NO_LIBRARY = 3
private const val NETWORK_LOST = 4

private class SniBridge(private val active: () -> Boolean, private val events: Messenger) {
    external fun run(request: String): Int

    fun accept(json: String?): Boolean {
        if (!active()) return false
        if (json == null) return true
        return events.post(EVENT, json)
    }
}

private fun Messenger.post(type: Int, value: String? = null, code: Int = 0): Boolean = try {
    send(Message.obtain(null, type, code, 0).apply { if (value != null) data.putString("event", value) })
    true
} catch (_: RemoteException) {
    false
}

class SniProbeService : Service() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what != START) return@Handler false
        val target = msg.replyTo ?: return@Handler false
        val request = msg.data.getString("request") ?: return@Handler false
        val network = msg.data.getLong("network")
        running?.cancel()
        running = worker.launch {
            val code = synchronized(SniBridge::class.java) {
                if (!isActive) return@launch
                val cm = getSystemService(ConnectivityManager::class.java)
                try {
                    when {
                        !AetherNative.available -> NO_LIBRARY
                        !cm.bindProcessToNetwork(Network.fromNetworkHandle(network)) -> NETWORK_LOST
                        else -> SniBridge({ isActive }, target).run(request)
                    }
                } catch (_: LinkageError) {
                    NO_LIBRARY
                } catch (_: Exception) {
                    -1
                } finally {
                    runCatching { cm.bindProcessToNetwork(null) }
                }
            }
            if (isActive) target.post(FINISHED, code = code)
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    override fun onUnbind(intent: Intent): Boolean {
        running?.cancel()
        return false
    }

    override fun onDestroy() {
        worker.cancel()
        super.onDestroy()
    }
}

internal fun Context.sniRound(route: SniRoute, names: List<String>) = callbackFlow<JSONObject> {
    val request = route.request(names)
    val receiver = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            EVENT -> {
                val item = runCatching { JSONObject(msg.data.getString("event") ?: "") }.getOrNull()
                if (item == null || !trySend(item).isSuccess) close(ScanFailure(ScanStatus.FAILED))
            }
            FINISHED -> when (msg.arg1) {
                0 -> close()
                2 -> close(ScanFailure(ScanStatus.INVALID_IDENTITY))
                NO_LIBRARY -> close(ScanFailure(ScanStatus.UNAVAILABLE))
                NETWORK_LOST -> close(ScanFailure(ScanStatus.CHANGED))
                else -> close(ScanFailure(ScanStatus.FAILED))
            }
        }
        true
    })
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            try {
                Messenger(service).send(Message.obtain(null, START).apply {
                    replyTo = receiver
                    data.putString("request", request)
                    data.putLong("network", route.network)
                })
            } catch (_: RemoteException) {
                close(ScanFailure(ScanStatus.FAILED))
            }
        }

        override fun onServiceDisconnected(name: ComponentName) { close(ScanFailure(ScanStatus.FAILED)) }
        override fun onBindingDied(name: ComponentName) { close(ScanFailure(ScanStatus.FAILED)) }
        override fun onNullBinding(name: ComponentName) { close(ScanFailure(ScanStatus.UNAVAILABLE)) }
    }
    val bound = bindService(Intent(this@sniRound, SniProbeService::class.java), connection, Context.BIND_AUTO_CREATE)
    if (!bound) close(ScanFailure(ScanStatus.UNAVAILABLE))
    awaitClose { if (bound) unbindService(connection) }
}.buffer(Channel.UNLIMITED)
