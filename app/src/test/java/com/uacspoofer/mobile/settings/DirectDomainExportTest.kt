package com.uacspoofer.mobile.settings

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectDomainExportTest {
    @Test
    fun utf8FileAndClipboardUseTheSameLineFormat() {
        val hosts = listOf("example.net", "نمونه.ir")
        val file = ByteArrayOutputStream()
        DirectDomainExport.write(hosts, file)

        assertEquals("example.net\nنمونه.ir", file.toString("UTF-8"))
        assertEquals(file.toString("UTF-8"), DirectDomainExport.clipboardText(hosts))
        assertEquals(hosts, DirectDomainImport.preview(file.toString("UTF-8"), emptyList()).newHosts)
    }

    @Test
    fun largeListCanBeReimportedFromAFile() {
        val hosts = List(12_000) { "host-$it.testing-domains.example.net" }
        val file = ByteArrayOutputStream()
        DirectDomainExport.write(hosts, file)

        assertTrue(file.size() > DirectDomainImport.MAX_CLIPBOARD_BYTES)
        assertNull(DirectDomainExport.clipboardText(hosts))
        val text = DirectDomainImport.read(ByteArrayInputStream(file.toByteArray()))!!
        assertEquals(hosts, DirectDomainImport.preview(text, emptyList()).newHosts)
    }
}
