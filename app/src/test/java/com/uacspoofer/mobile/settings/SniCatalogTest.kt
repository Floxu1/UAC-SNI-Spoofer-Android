package com.uacspoofer.mobile.settings

import com.uacspoofer.mobile.engine.direct.DirectEngineSettings
import com.uacspoofer.mobile.engine.normalizeSniHostname
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SniCatalogTest {
    @Test
    fun allInitialNamesAreValidAndUnique() {
        assertEquals(79, SniCatalog.initial.size)
        assertEquals(79, SniCatalog.initial.toSet().size)
        assertTrue(SniCatalog.initial.all { normalizeSniHostname(it) == it })
    }

    @Test
    fun manualPasteNormalizesNamesAndOmitsDuplicatesAndInvalidLines() {
        val pasted = " CHATGPT.COM.\r\n First.Example.\r\nfirst.example\nsecond\\.example\nhttps://third.example\n1.2.3.4\nauto"
        assertEquals(setOf("first.example", "second.example"), SniCatalog.parseManual(pasted))
    }

    @Test
    fun directDefaultsToChatGptAndPreservesSavedHostnames() {
        assertEquals("chatgpt.com", DirectEngineSettings.DEFAULT.validated().masqueH2Sni)
        assertEquals("openlibrary.org", DirectEngineSettings(masqueH2Sni = " OpenLibrary.ORG. ").validated().masqueH2Sni)
    }
}
