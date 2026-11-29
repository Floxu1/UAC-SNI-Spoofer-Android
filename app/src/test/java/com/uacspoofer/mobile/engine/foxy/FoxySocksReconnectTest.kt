package com.uacspoofer.mobile.engine.foxy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FoxySocksReconnectTest {
    @Test
    fun twelveConnectDisconnectCyclesKeepTheSamePorts() = runBlocking {
        var cycle: Int
        val outcomes = mutableListOf<Int>()
        repeat(12) { index ->
            cycle = index + 1
            val server = FoxySocksServer(
                sessionProvider = { null },
                openTunnel = { _, _, _ -> null },
            )
            server.start(SOCKS_PORT, HTTP_PORT)
            try {
                assertEquals("cycle $cycle: SOCKS port must stay the requested one", SOCKS_PORT, server.socksPort)
                assertEquals("cycle $cycle: HTTP port must stay the requested one", HTTP_PORT, server.httpPort)
                val reply = socksGreeting(server.socksPort, cycle)
                outcomes += reply
                assertEquals("cycle $cycle: SOCKS greeting", 0, reply)
            } finally {
                server.dispose()
            }
            assertEquals("cycle $cycle: ports released on stop", 0, server.socksPort)
        }
        assertEquals(12, outcomes.size)
        assertTrue("every cycle answered", outcomes.all { it == 0 })
    }

    @Test
    fun httpRelayPortIsAlwaysSocksPlusOne() = runBlocking {
        repeat(3) {
            val server = FoxySocksServer(sessionProvider = { null }, openTunnel = { _, _, _ -> null })
            server.start(SOCKS_PORT, HTTP_PORT)
            try {
                assertEquals(HTTP_PORT, server.httpPort)
                assertEquals(SOCKS_PORT + 1, server.httpPort)
            } finally {
                server.dispose()
            }
        }
    }

    @Test
    fun coordinatorStopIsIdempotentAndClearsTheStatus() = runBlocking {
        val service = org.robolectric.Robolectric
            .buildService(com.uacspoofer.mobile.vpn.UacVpnService::class.java)
            .create()
            .get()
        FoxyStatusStore.update(FoxyPhase.CONNECTED, 100, "Connected to Firefox VPN")
        val coordinator = FoxyConnectionCoordinator(service)
        try {
            coordinator.stop()
            coordinator.stop()
            assertFalse("not running after stop", coordinator.isRunning())
            assertFalse("relay not running after stop", coordinator.isRelayRunning())
            assertEquals(0, coordinator.socksPort())
            assertEquals(0, coordinator.httpPort())
            assertEquals(FoxyPhase.IDLE, FoxyStatusStore.status.value.phase)
        } finally {
            coordinator.stop()
            coordinator.dispose()
        }
    }

    private suspend fun socksGreeting(port: Int, cycle: Int): Int = withTimeout(5_000) {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 2_000
            val out: OutputStream = socket.getOutputStream()
            val input: InputStream = socket.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val version = input.read()
            val method = input.read()
            assertEquals("cycle $cycle: SOCKS version", 5, version)
            assertEquals("cycle $cycle: no-auth method", 0, method)
            0
        }
    }

    private companion object {
        const val SOCKS_PORT = 19_060
        const val HTTP_PORT = 19_061
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FoxySocksPauseTest {
    @Test
    fun pausedRelayGoesDirectWithoutASession() = runBlocking {
        val echo = java.net.ServerSocket(0, 20, java.net.InetAddress.getByName("127.0.0.1"))
        val echoThread = Thread {
            runCatching {
                echo.accept().use { client ->
                    val input = client.getInputStream()
                    val output = client.getOutputStream()
                    val buffer = ByteArray(256)
                    val read = input.read(buffer)
                    if (read > 0) {
                        output.write("pong:".toByteArray() + buffer.copyOf(read))
                        output.flush()
                    }
                }
            }
        }.also { it.start() }

        var paused = true
        val server = FoxySocksServer(
            sessionProvider = { null },
            openTunnel = { _, _, _ -> null },
            bypassTunnel = { paused },
        )
        server.start(19_070, 19_071)
        try {
            withTimeout(10_000) {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", server.socksPort), 3_000)
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    output.write(byteArrayOf(5, 1, 0))
                    output.flush()
                    val greeting = ByteArray(2)
                    input.readFully(greeting)
                    assertEquals(5, greeting[0].toInt())
                    assertEquals(0, greeting[1].toInt())
                    val port = echo.localPort
                    output.write(
                        byteArrayOf(
                            5, 1, 0, 1, 127, 0, 0, 1,
                            ((port shr 8) and 0xff).toByte(), (port and 0xff).toByte(),
                        ),
                    )
                    output.flush()
                    val reply = ByteArray(10)
                    input.readFully(reply)
                    assertEquals("SOCKS CONNECT accepted while paused", 0, reply[1].toInt())
                    output.write("ping".toByteArray())
                    output.flush()
                    val echoed = ByteArray(9)
                    input.readFully(echoed)
                    assertEquals("pong:ping", String(echoed, Charsets.US_ASCII))
                }
            }
        } finally {
            server.dispose()
            runCatching { echo.close() }
            runCatching { echoThread.join(1_000) }
        }
    }

    private fun InputStream.readFully(target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val read = read(target, offset, target.size - offset)
            if (read <= 0) break
            offset += read
        }
    }

    @Test
    fun droppingLiveConnectionsClosesTheRunningRelay() = runBlocking {
        val silent = java.net.ServerSocket(0, 20, java.net.InetAddress.getByName("127.0.0.1"))
        val held = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        val acceptThread = Thread {
            runCatching {
                while (!silent.isClosed) {
                    val socket = silent.accept()
                    held.add(socket)
                }
            }
        }.also { it.isDaemon = true; it.start() }

        val server = FoxySocksServer(
            sessionProvider = { null },
            openTunnel = { _, _, _ -> null },
            bypassTunnel = { true },
        )
        server.start(19_080, 19_081)
        val client = java.net.Socket()
        try {
            client.connect(InetSocketAddress("127.0.0.1", server.socksPort), 3_000)
            client.soTimeout = 5_000
            val input = client.getInputStream()
            val output = client.getOutputStream()
            output.write(byteArrayOf(5, 1, 0))
            output.flush()
            input.readFully(ByteArray(2))
            val port = silent.localPort
            output.write(
                byteArrayOf(
                    5, 1, 0, 1, 127, 0, 0, 1,
                    (port shr 8).toByte(), port.toByte(),
                ),
            )
            output.flush()
            val reply = ByteArray(10)
            input.readFully(reply)
            assertEquals("CONNECT must be accepted before the drop", 0, reply[1].toInt())

            Thread.sleep(150)
            server.dropLiveConnections("pause")

            val deadline = System.currentTimeMillis() + 3_000
            var sawEnd = false
            while (System.currentTimeMillis() < deadline) {
                val read = runCatching { input.read(ByteArray(16)) }.getOrDefault(-1)
                if (read < 0) {
                    sawEnd = true
                    break
                }
                Thread.sleep(25)
            }
            assertTrue("the client connection must be closed by the drop", sawEnd)
        } finally {
            runCatching { client.close() }
            server.dispose()
            runCatching { silent.close() }
            held.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun ipAddressTypeDecidesTheDialOrder() {
        val v4a = java.net.InetAddress.getByName("23.235.42.1")
        val v4b = java.net.InetAddress.getByName("23.235.42.11")
        val v6 = java.net.InetAddress.getByName("2a04:4e42::1")
        val both = listOf(v4a, v6, v4b)

        fun order(mode: String, input: List<java.net.InetAddress>): List<java.net.InetAddress> =
            FoxyH2Session("edge.invalid", 2499, ipMode = mode).orderForIpMode(input)

        assertEquals(
            "auto keeps the previous behaviour: IPv4 first",
            listOf(v4a, v4b, v6),
            order(FoxyEngineSettings.IP_AUTO, both),
        )
        assertEquals(
            "IPv4 only",
            listOf(v4a, v4b),
            order(FoxyEngineSettings.IP_V4, both).filter { it is java.net.Inet4Address },
        )
        assertEquals(
            "IPv6 only when the network really has it",
            listOf(v6),
            order(FoxyEngineSettings.IP_V6, both).take(1),
        )
        assertEquals(
            "IPv6 falls back to IPv4 when no IPv6 address exists",
            listOf(v4a, v4b),
            order(FoxyEngineSettings.IP_V6, listOf(v4a, v4b)),
        )
        assertEquals(
            "both tries IPv6 first and keeps IPv4 as well",
            listOf(v6, v4a, v4b),
            order(FoxyEngineSettings.IP_BOTH, both),
        )
    }
}
