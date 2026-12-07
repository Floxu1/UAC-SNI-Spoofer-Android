package com.uacspoofer.mobile.settings

import java.io.ByteArrayInputStream
import java.nio.charset.CharacterCodingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DirectDomainImportTest {
    @Test
    fun previewFindsNewHostsAndCountsDuplicatesAndInvalidEntries() {
        val result = DirectDomainImport.preview(
            "\uFEFFhttps://WWW.Example.com:443/path?q=1\r\n\r\nexample.com\r\n" +
                "saved.ir\r\nbad domain\r\napi.example.com",
            existing = listOf("saved.ir"),
        )

        assertEquals(listOf("example.com", "api.example.com"), result.newHosts)
        assertEquals(2, result.duplicateCount)
        assertEquals(1, result.invalidCount)
    }

    @Test
    fun invalidAuthoritiesDoNotTurnIntoDirectRoutingRules() {
        for (entry in listOf(
            "https://example.com@other.net",
            "example.com:foo",
            "ftp://example.com",
            "*.example.com",
            "example.com-.ir",
            "https://example.com other.net",
        )) {
            assertNull(entry, DirectDomainImport.normalizeEntry(entry))
        }
        assertEquals("shop.example.com", DirectDomainImport.normalizeEntry("shop.example.com?ref=2"))
    }

    @Test
    fun fileInputIsBoundedAndChecksUtf8() {
        val text = "نمونه.ir"
        assertEquals(text, DirectDomainImport.read(ByteArrayInputStream(text.toByteArray())))
        assertNull(DirectDomainImport.read(ByteArrayInputStream(ByteArray(DirectDomainImport.MAX_FILE_BYTES + 1))))
        assertThrows(CharacterCodingException::class.java) {
            DirectDomainImport.read(ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28)))
        }
    }
}
