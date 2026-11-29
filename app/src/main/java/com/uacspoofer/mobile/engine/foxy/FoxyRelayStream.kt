package com.uacspoofer.mobile.engine.foxy

import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

internal interface FoxyRelayStream {
    suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int
    suspend fun write(buffer: ByteArray, offset: Int, length: Int)
    suspend fun sendEndStream()
    fun dispose()
}

internal class FoxyDirectStream(
    host: String,
    port: Int,
    private val protect: ((Socket) -> Unit)? = null,
) : FoxyRelayStream {
    private val socket: Socket
    private val input: InputStream
    private val output: OutputStream

    init {
        val system = runCatching { java.net.InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
        var winner = dialAny(system, host, port)
        if (winner == null) {
            runCatching {
                AppLogRepository.debug(
                    LogSource.APP,
                    "Foxy: paused dial to $host:$port fell back to DNS-over-HTTPS resolution",
                )
            }
            val doh = runCatching {
                kotlinx.coroutines.runBlocking { FoxyNetwork.resolveHostAddresses(host).toList() }
            }.getOrDefault(emptyList())
            winner = dialAny(doh, host, port)
        }
        socket = winner ?: throw java.io.IOException("cannot reach $host:$port directly")
        input = socket.getInputStream()
        output = socket.getOutputStream()
    }

    private fun dialAny(addresses: List<InetAddress>, host: String, port: Int): Socket? {
        for (address in addresses) {
            val candidate = Socket()
            candidate.tcpNoDelay = true
            candidate.soTimeout = 20_000
            runCatching { protect?.invoke(candidate) }
            try {
                candidate.connect(InetSocketAddress(address, port), DIRECT_CONNECT_TIMEOUT_MS)
                return candidate
            } catch (_: Exception) {
                runCatching { candidate.close() }
            }
        }
        if (addresses.isNotEmpty()) return null
        return runCatching {
            Socket().apply {
                tcpNoDelay = true
                soTimeout = 20_000
                runCatching { protect?.invoke(this) }
                connect(InetSocketAddress(host, port), DIRECT_CONNECT_TIMEOUT_MS)
            }
        }.getOrNull()
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        withContext(Dispatchers.IO) { input.read(buffer, offset, length) }

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) =
        withContext(Dispatchers.IO) {
            output.write(buffer, offset, length)
            output.flush()
        }

    override suspend fun sendEndStream() {
        runCatching { withContext(Dispatchers.IO) { socket.shutdownOutput() } }
    }

    override fun dispose() {
        runCatching { socket.close() }
    }

    private companion object {
        const val DIRECT_CONNECT_TIMEOUT_MS = 8_000
    }
}
