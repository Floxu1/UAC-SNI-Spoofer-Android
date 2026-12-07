// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.net.InetAddress
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** The only outer destination OpenVPN can dial is the Direct loopback SOCKS proxy. */
internal class GateProcess(private val ctx: Context) {
    private var process: Process? = null
    private var server: LocalServerSocket? = null
    private var bound: LocalSocket? = null
    @Volatile private var peer: LocalSocket? = null
    @Volatile private var stack: Thread? = null
    @Volatile private var stopping = false
    private var directory: File? = null
    private val ready = CompletableDeferred<Unit>()
    private val diagnostic = OpenVpnStartupDiagnostic()

    suspend fun start(relay: GateRelay, base: Int, port: Int) {
        val dir = File(ctx.cacheDir, "gate-" + java.util.UUID.randomUUID().toString().take(8))
        check(dir.mkdir()) { "Could not create private OpenVPN directory" }
        directory = dir
        val path = File(dir, "mgmt").absolutePath
        val socket = LocalSocket().also { bound = it }
        socket.bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
        val listener = LocalServerSocket(socket.fileDescriptor).also { server = it }
        val lib = ctx.applicationInfo.nativeLibraryDir
        val child = ProcessBuilder(File(lib, "libovpnexec.so").absolutePath,
            "--config", "stdin", "--socks-proxy", "127.0.0.1", base.toString(),
            "--verify-x509-name", relay.serverName, "name", "--remote-cert-tls", "server",
            "--management", path, "unix", "--management-client", "--management-hold",
            "--management-query-passwords", "--script-security", "0")
            .directory(dir).redirectErrorStream(true).apply {
                environment()["LD_LIBRARY_PATH"] = lib
                // OpenVPN checks TMPDIR before opening management, even with all keys on stdin.
                environment()["TMPDIR"] = dir.absolutePath
            }.start()
        process = child
        child.outputStream.bufferedWriter(Charsets.US_ASCII).use { it.write(relay.config) }
        thread(isDaemon = true, name = "direct-gate-log") {
            runCatching { child.inputStream.bufferedReader().useLines { lines -> lines.forEach(diagnostic::record) } }
            runCatching { child.waitFor() }
            ready.completeExceptionally(diagnostic.exitError())
            runCatching { listener.close() }
        }
        thread(isDaemon = true, name = "direct-gate-control") {
            try {
                listener.accept().use { control ->
                    check(control.peerCredentials.uid == android.os.Process.myUid()) { "Unexpected OpenVPN management peer" }
                    peer = control
                    check(!stopping)
                    manage(control, port)
                }
            } catch (e: Exception) {
                ready.completeExceptionally(e)
            } finally {
                peer = null
                if (!stopping) child.destroy()
            }
        }
        check(withTimeoutOrNull(18_000) { ready.await(); true } == true) { "OpenVPN timed out: ${diagnostic.detail}" }
    }

    private fun manage(control: LocalSocket, port: Int) {
        val out = control.outputStream
        fun command(value: String) { out.write((value + "\n").toByteArray(Charsets.US_ASCII)); out.flush() }
        var address = 0
        var mtu = 1500
        val input = control.inputStream
        val buf = ByteArray(4096)
        val pending = StringBuilder()
        while (!stopping) {
            val n = input.read(buf)
            if (n < 0) break
            control.ancillaryFileDescriptors?.forEach { Os.close(it) }
            pending.append(String(buf, 0, n, Charsets.US_ASCII))
            check(pending.length < 65536)
            while ('\n' in pending) {
                val end = pending.indexOf("\n")
                val line = pending.substring(0, end).trimEnd()
                pending.delete(0, end + 1)
                when {
                    line.startsWith(">HOLD:") -> command("hold release")
                    line.startsWith(">PASSWORD:Need 'Auth'") -> {
                        command("username 'Auth' vpn")
                        command("password 'Auth' vpn")
                    }
                    line.startsWith(">FATAL:") -> throw IOException(line.take(230))
                    line.startsWith(">NEED-OK:") -> {
                        val kind = line.substringAfter("'").substringBefore("'")
                        val value = line.substringAfter("MSG:", "").trim()
                        when (kind) {
                            "IFCONFIG" -> {
                                val parts = value.split(' ')
                                require(parts.size >= 3 && parts[0].matches(Regex("[0-9.]+")))
                                val ip = InetAddress.getByName(parts[0]).address
                                require(ip.size == 4)
                                address = java.nio.ByteBuffer.wrap(ip).int
                                mtu = parts[2].toInt().coerceIn(576, 9000)
                            }
                            "OPENTUN" -> {
                                check(value == "tun" && address != 0 && stack?.isAlive != true)
                                val a = FileDescriptor()
                                val b = FileDescriptor()
                                Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, a, b)
                                try {
                                    val owned = ParcelFileDescriptor.dup(a).detachFd()
                                    stack = thread(isDaemon = true, name = "direct-gate-stack") {
                                        DirectNative.nativeGateStack(owned, address, mtu, port)
                                    }
                                    control.setFileDescriptorsForSend(arrayOf(b))
                                    try { command("needok 'OPENTUN' ok") } finally { control.setFileDescriptorsForSend(null) }
                                } finally { Os.close(a); Os.close(b) }
                                ready.complete(Unit)
                                continue
                            }
                            "PERSIST_TUN_ACTION" -> { command("needok 'PERSIST_TUN_ACTION' OPEN_BEFORE_CLOSE"); continue }
                            "PROTECTFD", "ROUTE", "ROUTE6", "DNS6SERVER", "DNSSERVER", "DNSDOMAIN", "IFCONFIG6", "HTTPPROXY" -> Unit
                            else -> throw IOException("Unsupported OpenVPN management request " + kind.take(32))
                        }
                        command("needok '$kind' ok")
                    }
                }
            }
        }
    }

    fun isRunning() = process?.let { runCatching { it.exitValue(); false }.getOrDefault(true) } == true && stack?.isAlive == true

    fun stop() {
        stopping = true
        runCatching { peer?.close() }
        runCatching { server?.close() }
        runCatching { bound?.close() }
        process?.let { child ->
            child.destroy()
            if (android.os.Build.VERSION.SDK_INT >= 26 && !child.waitFor(900, java.util.concurrent.TimeUnit.MILLISECONDS)) child.destroyForcibly()
        }
        stack?.join(500)
        directory?.let { dir ->
            File(dir, "mgmt").delete()
            dir.delete()
        }
    }
}

internal class OpenVpnLocalOptionsException(detail: String) : IOException(detail)

internal class OpenVpnStartupDiagnostic {
    @Volatile var detail = "OpenVPN exited"
        private set
    private var localFileCheckFailed = false

    fun record(line: String) {
        if (line.endsWith("Options error: Please correct these errors.")) {
            localFileCheckFailed = true
            if (detail == "OpenVPN exited") detail = "OpenVPN local option validation failed"
        } else if (!localFileCheckFailed && !line.contains("Exiting due to fatal error", ignoreCase = true) &&
            errorWords.any { line.contains(it, ignoreCase = true) }) {
            detail = encodedData.replace(line.take(230), "[redacted]")
        }
    }

    fun exitError(): IOException =
        if (localFileCheckFailed) OpenVpnLocalOptionsException(detail) else IOException(detail)

    private companion object {
        val errorWords = listOf("error", "fatal", "failed", "unrecognized", "cannot", "timeout")
        val encodedData = Regex("[A-Za-z0-9+/=]{40,}")
    }
}
