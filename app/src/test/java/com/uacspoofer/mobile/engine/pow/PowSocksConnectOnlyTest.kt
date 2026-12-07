package com.uacspoofer.mobile.engine.pow

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowSocksConnectOnlyTest {
    private val clockStartedAt = System.nanoTime()
    private val request = byteArrayOf(5, 1, 0, 1, 1, 2, 3, 4, 1, 2)
    private val ipv4Reply = byteArrayOf(5, 0, 0, 1, 4, 3, 2, 1, 0, 80)
    private val domainReply = byteArrayOf(5, 0, 0, 3, 3, 97, 98, 99, 0, 80)
    private val ipv6Reply = byteArrayOf(5, 0, 0, 4) + ByteArray(16) + byteArrayOf(0, 80)

    @Test
    fun fragmentedConnectRepliesAreForwardedBeforeFirstPayloadIsMeasured() {
        for (reply in listOf(ipv4Reply, domainReply, ipv6Reply)) {
            val payload = byteArrayOf(11, 12, 13)
            val upload = byteArrayOf(21, 22)
            relay(upstream = { peer ->
                // The client must see the reply prefix even while uploading an early request.
                peer.getOutputStream().write(reply, 0, 4)
                assertBytes(peer, upload)
                assertEquals(-1, peer.getInputStream().read())
                val remainder = reply.copyOfRange(4, reply.lastIndex)
                for (byte in remainder) peer.getOutputStream().write(byte.toInt())
                peer.getOutputStream().write(byteArrayOf(reply.last()) + payload)
            }) { client ->
                assertBytes(client, reply.copyOf(4))
                assertTrue(PowSocksConnectOnly.takeRecentLatencies().isEmpty())
                assertEquals(Long.MAX_VALUE, PowSocksConnectOnly.msSinceLastActivity())
                client.getOutputStream().write(upload)
                client.shutdownOutput()
                assertBytes(client, reply.copyOfRange(4, reply.size) + payload)
                assertEquals(-1, client.getInputStream().read())
                assertEquals(1, PowSocksConnectOnly.takeRecentLatencies().size)
                assertTrue(PowSocksConnectOnly.takeRecentLatencies().isEmpty())
                assertEquals((upload.size + payload.size).toLong(), PowSocksConnectOnly.relayedPayloadBytes())
            }
        }
    }

    @Test
    fun connectOnlyReplyDoesNotCountAsPayloadOrActivity() {
        relay(upstream = { it.getOutputStream().write(domainReply) }) { client ->
            assertBytes(client, domainReply)
            assertEquals(-1, client.getInputStream().read())
            assertTrue(PowSocksConnectOnly.takeRecentLatencies().isEmpty())
            assertEquals(Long.MAX_VALUE, PowSocksConnectOnly.msSinceLastActivity())
        }
    }

    @Test
    fun negativeReplyAndTrailingBytesPassThroughWithoutAQualitySample() {
        val rejected = ipv4Reply.copyOf().apply { this[1] = 5 } + byteArrayOf(6, 7)
        relay(upstream = { it.getOutputStream().write(rejected) }) { client ->
            assertBytes(client, rejected)
            assertEquals(-1, client.getInputStream().read())
            assertTrue(PowSocksConnectOnly.takeRecentLatencies().isEmpty())
            assertEquals(Long.MAX_VALUE, PowSocksConnectOnly.msSinceLastActivity())
        }
    }

    @Test
    fun successfulUploadKeepsTunnelActiveWithoutDownstreamPayload() {
        relay(upstream = { peer ->
            peer.getOutputStream().write(ipv4Reply)
            assertBytes(peer, byteArrayOf(21))
            assertEquals(-1, peer.getInputStream().read())
        }) { client ->
            assertBytes(client, ipv4Reply)
            client.getOutputStream().write(21)
            client.shutdownOutput()
            assertEquals(-1, client.getInputStream().read())
            assertTrue(PowSocksConnectOnly.msSinceLastActivity() < 5_000L)
            assertTrue(PowSocksConnectOnly.takeRecentLatencies().isEmpty())
            assertEquals(1L, PowSocksConnectOnly.relayedPayloadBytes())
        }
    }

    @Test
    fun secondaryPayloadCountsAsTrafficWithoutDrivingPrimaryQuality() {
        val payload = byteArrayOf(21, 22)
        relay(upstream = { it.getOutputStream().write(ipv4Reply + payload) }, useSecondary = true) { client ->
            assertBytes(client, ipv4Reply + payload)
            assertEquals(-1, client.getInputStream().read())
            assertTrue(PowSocksConnectOnly.takeRecentLatencies().isEmpty())
            assertEquals(payload.size.toLong(), PowSocksConnectOnly.relayedPayloadBytes())
        }
    }

    @Test
    fun elapsedTimeExpiresUnreadLatencyAndAgesActivity() {
        val now = AtomicLong(1_000L)
        val payload = byteArrayOf(21, 22)
        relay(upstream = { it.getOutputStream().write(ipv4Reply + payload) }, clock = now::get) { client ->
            assertBytes(client, ipv4Reply + payload)
            assertEquals(-1, client.getInputStream().read())
            assertEquals(0L, PowSocksConnectOnly.msSinceLastActivity())
            val missedTime = PowQualityPolicy.RECENT_ACTIVITY_MS + 1
            now.addAndGet(missedTime)
            assertTrue(PowSocksConnectOnly.takeRecentLatencies().isEmpty())
            assertEquals(missedTime, PowSocksConnectOnly.msSinceLastActivity())
        }
    }

    private fun relay(
        upstream: (Socket) -> Unit,
        useSecondary: Boolean = false,
        clock: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - clockStartedAt) },
        client: (Socket) -> Unit,
    ) {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 5_000
            val peer = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    assertBytes(socket, byteArrayOf(5, 1, 0))
                    socket.getOutputStream().write(byteArrayOf(5, 0))
                    assertBytes(socket, request)
                    upstream(socket)
                }
            }
            Thread(peer).apply {
                isDaemon = true
                start()
            }
            val primary = if (useSecondary) ServerSocket(0, 1, loopback) else null
            val relayPort = ServerSocket(0, 1, loopback).use { it.localPort }
            try {
                if (useSecondary) {
                    val choice = PowStickyRoute.choose("1.2.3.4", tunnel2Up = true)
                    PowStickyRoute.moveTo(choice.group, PowStickyRoute.TUNNEL_2)
                    PowSocksConnectOnly.setSecondaryPort(server.localPort)
                }
                assertTrue(PowSocksConnectOnly.start(relayPort, primary?.localPort ?: server.localPort, clock))
                Socket(loopback, relayPort).use { socket ->
                    socket.soTimeout = 5_000
                    socket.getOutputStream().write(byteArrayOf(5, 1, 0))
                    assertBytes(socket, byteArrayOf(5, 0))
                    socket.getOutputStream().write(request)
                    client(socket)
                }
                peer.get(5, TimeUnit.SECONDS)
            } finally {
                PowSocksConnectOnly.stop()
                if (useSecondary) {
                    PowSocksConnectOnly.setSecondaryPort(0)
                    PowStickyRoute.reset()
                }
                primary?.close()
            }
        }
    }

    private fun assertBytes(socket: Socket, expected: ByteArray) {
        val input = socket.getInputStream()
        val received = ByteArray(expected.size) { input.read().also { assertTrue(it >= 0) }.toByte() }
        assertArrayEquals(expected, received)
    }
}
