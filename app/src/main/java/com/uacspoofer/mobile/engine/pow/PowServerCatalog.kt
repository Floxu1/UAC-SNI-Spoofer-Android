package com.uacspoofer.mobile.engine.pow

import android.content.Context
import java.io.*
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.zip.InflaterInputStream
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal data class CatalogStats(val time: Long, val received: Int, val valid: Int, val added: Int, val duplicates: Int)
internal enum class CatalogStep { DOWNLOAD, VERIFY, SAVE }
internal data class CatalogState(
    val step: CatalogStep? = null,
    val percent: Int? = null,
    val stats: CatalogStats? = null,
    val error: CatalogStep? = null,
) {
    val busy get() = step != null
}

internal object PowServerCatalog {
    private const val URL_LIST = "https://s3.amazonaws.com//psiphon/web/mjr4-p23r-puwl/server_list_compressed"
    private const val LIMIT = 16 * 1024 * 1024
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(CatalogState())
    val state = mutable.asStateFlow()
    private fun file(c: Context) = File(c.noBackupFilesDir, "pow-psiphon-catalog-v1")
    private fun seed(c: Context) = c.assets.open(PowPsiphonIpc.ASSET_SERVER_ENTRIES).bufferedReader().use { it.readText().trim() }

    // One inode contains both the receipt and payload. Readers never observe a half-updated pair.
    private fun DataInputStream.stats() = CatalogStats(readLong(), readInt(), readInt(), readInt(), readInt())
    internal fun read(file: File): String = file.inputStream().buffered().let { DataInputStream(it) }.use {
        it.stats()
        val size = it.readInt()
        require(size in 1..LIMIT)
        ByteArray(size).also(it::readFully).decodeToString()
    }

    fun current(c: Context) = runCatching { read(file(c)) }.getOrElse { seed(c) }

    suspend fun loadReceipt(c: Context) = withContext(Dispatchers.IO) {
        val initial = mutable.value
        if (initial.stats == null && !initial.busy && file(c).isFile) {
            val receipt = runCatching { DataInputStream(file(c).inputStream()).use { it.stats() } }.getOrNull()
            mutable.compareAndSet(initial, initial.copy(stats = receipt))
        }
    }

    fun refresh(context: Context) {
        val c = context.applicationContext
        val initial = mutable.value
        if (initial.busy || !mutable.compareAndSet(initial, initial.copy(step = CatalogStep.DOWNLOAD, error = null))) return
        worker.launch {
            try {
                val connection = URL(URL_LIST).openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 20000
                connection.instanceFollowRedirects = false
                val compressed = try {
                    if (connection.responseCode != 200) throw IOException()
                    val length = connection.contentLength
                    connection.inputStream.use { input ->
                        input.limited(4 * 1024 * 1024) { received ->
                            if (length > 0) mutable.value = mutable.value.copy(
                                percent = (received * 100L / length).toInt().coerceIn(0, 100),
                            )
                        }
                    }
                } finally { connection.disconnect() }
                mutable.value = mutable.value.copy(step = CatalogStep.VERIFY, percent = null)
                val verified = verify(compressed)
                mutable.value = mutable.value.copy(step = CatalogStep.SAVE)
                val receipt = install(file(c), verified, current(c))
                mutable.value = CatalogState(stats = receipt)
            } catch (_: Exception) {
                val previous = initial.stats ?: runCatching { DataInputStream(file(c).inputStream()).use { it.stats() } }.getOrNull()
                mutable.value = CatalogState(stats = previous, error = mutable.value.step)
            }
        }
    }

    private fun InputStream.limited(max: Int, onRead: ((Int) -> Unit)? = null): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            require(out.size() + n <= max)
            out.write(buffer, 0, n)
            onRead?.invoke(out.size())
        }
        return out.toByteArray()
    }

    @OptIn(ExperimentalEncodingApi::class)
    internal fun verify(bytes: ByteArray, key: String = PowPsiphonProtocols.LIST_SIGNATURE_KEY): String {
        val pkg = JSONObject(InflaterInputStream(bytes.inputStream()).use { it.limited(LIMIT) }.decodeToString(throwOnInvalidSequence = true))
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        require(MessageDigest.isEqual(digest, Base64.decode(pkg.getString("signingPublicKeyDigest"))))
        val data = pkg.getString("data")
        val rsa = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(key)))
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(rsa)
        verifier.update(data.toByteArray())
        require(verifier.verify(Base64.decode(pkg.getString("signature"))))
        return data
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun identity(line: String): String? = runCatching {
        val json = JSONObject(line.hexToByteArray().decodeToString().split(' ', limit = 5)[4])
        val ip = json.getString("ipAddress")
        require(json.getJSONArray("capabilities").length() > 0)
        if (':' in ip) {
            require(ip.all { it in "0123456789abcdefABCDEF:." })
            InetAddress.getByName(ip).hostAddress
        } else {
            require(ip.split('.').let { parts -> parts.size == 4 && parts.all {
                val n = it.toIntOrNull()
                n != null && n in 0..255 && n.toString() == it
            } })
            ip
        }
    }.getOrNull()

    internal fun install(file: File, verified: String, previous: String): CatalogStats {
        val old = previous.lineSequence().mapNotNull(::identity).toHashSet()
        val unique = linkedMapOf<String, String>()
        var received = 0
        var duplicates = 0
        for (line in verified.lineSequence().filter { it.isNotBlank() }) {
            received++
            val id = identity(line) ?: continue
            if (unique.putIfAbsent(id, line) != null) duplicates++
        }
        require(unique.isNotEmpty())
        val receipt = CatalogStats(System.currentTimeMillis(), received, unique.size, unique.keys.count { it !in old }, duplicates)
        val data = unique.values.joinToString("\n").toByteArray()
        val tmp = File.createTempFile("pow-catalog-", ".tmp", file.parentFile)
        try {
            FileOutputStream(tmp).use { stream ->
                val out = DataOutputStream(stream.buffered())
                out.writeLong(receipt.time)
                out.writeInt(receipt.received)
                out.writeInt(receipt.valid)
                out.writeInt(receipt.added)
                out.writeInt(receipt.duplicates)
                out.writeInt(data.size)
                out.write(data)
                out.flush()
                stream.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Catalog replacement failed")
        } finally { tmp.delete() }
        return receipt
    }
}
