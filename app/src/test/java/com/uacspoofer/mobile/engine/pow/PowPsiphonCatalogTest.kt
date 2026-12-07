package com.uacspoofer.mobile.engine.pow

import java.io.File
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PowPsiphonCatalogTest {
    @get:Rule val folder = TemporaryFolder()

    @OptIn(ExperimentalStdlibApi::class)
    private fun entry(ip: String) =
        """0 0 0 0 {"ipAddress":"$ip","capabilities":["SSH"]}""".toByteArray().toHexString()

    @Test fun persistsOnlyDistinctValidRecordsAndPreservesPreviousOnFailure() {
        val file = File(folder.root, "catalog")
        val old = entry("192.0.2.1")
        val fresh = entry("192.0.2.2")
        val receipt = PowServerCatalog.install(file, listOf(old, fresh, fresh, "invalid", entry("localhost")).joinToString("\n"), old)
        assertEquals(5, receipt.received)
        assertEquals(2, receipt.valid)
        assertEquals(1, receipt.duplicates)
        assertEquals(1, receipt.added)
        val before = file.readBytes()
        assertTrue(runCatching { PowServerCatalog.install(file, "bad", old) }.isFailure)
        assertArrayEquals(before, file.readBytes())
        assertEquals("$old\n$fresh", PowServerCatalog.read(File(folder.root, "catalog")))
    }

    @Test fun authenticatedDownloadAndTampering() {
        val path = System.getenv("UAC_TEST_SIGNED_LIST")
        assumeTrue(path != null)
        val bytes = File(path!!).readBytes()
        val data = PowServerCatalog.verify(bytes)
        val seed = sequenceOf(File("src/main/assets/server_entries.txt"), File("app/src/main/assets/server_entries.txt")).first { it.exists() }.readText()
        val file = File(folder.root, "catalog")
        val receipt = PowServerCatalog.install(file, data, seed)
        assertTrue(receipt.valid > 0)
        assertEquals(receipt.valid, PowServerCatalog.read(file).lines().size)
        val pkg = JSONObject(InflaterInputStream(bytes.inputStream()).bufferedReader().use { it.readText() })
        pkg.put("data", data + "00")
        val modified = ByteArrayOutputStream().also { out ->
            DeflaterOutputStream(out).use { it.write(pkg.toString().toByteArray()) }
        }.toByteArray()
        val before = file.readBytes()
        assertTrue(runCatching { PowServerCatalog.install(file, PowServerCatalog.verify(modified), seed) }.isFailure)
        assertArrayEquals(before, file.readBytes())
    }
}
