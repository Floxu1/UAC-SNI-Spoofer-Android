package com.uacspoofer.mobile.settings

import com.uacspoofer.mobile.engine.direct.DirectEngineSettings
import com.uacspoofer.mobile.engine.normalizeSniHostname
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SniCatalogTest {
    @Test
    fun allInitialNamesAreValidAndUnique() {
        assertEquals(33, SniCatalog.initial.size)
        assertEquals(SniCatalog.initial.size, SniCatalog.initial.toSet().size)
        assertEquals("www.chatgpt.com", SniCatalog.initial[1])
        assertEquals("moj.ir", SniCatalog.initial.last())
        assertTrue(SniCatalog.initial.all { normalizeSniHostname(it) == it })
        assertEquals(106, SniCatalog.all.size)
        assertEquals(SniCatalog.initial, SniCatalog.all.take(33))
        assertTrue("openlibrary.org" in SniCatalog.all)
        assertTrue(SniCatalog.parseManual("chess.com\nOPENLIBRARY.ORG\nmoj.ir").isEmpty())
    }

    @Test
    fun manualPasteNormalizesNamesAndOmitsDuplicatesAndInvalidLines() {
        val pasted = " CHATGPT.COM.\r\n First.Example.\r\nfirst.example\nsecond\\.example\nhttps://third.example\n1.2.3.4\nauto"
        assertEquals(setOf("first.example", "second.example"), SniCatalog.parseManual(pasted))
    }

    @Test
    fun directDefaultsToChatGptAndPreservesSavedHostnames() {
        assertEquals("auto", DirectEngineSettings.DEFAULT.validated().masqueH2Sni)
        assertEquals("auto", DirectEngineSettings(masqueH2Sni = " AUTO ").validated().masqueH2Sni)
        assertEquals("chatgpt.com", DirectEngineSettings(masqueH2Sni = "chatgpt.com").validated().masqueH2Sni)
        assertEquals("openlibrary.org", DirectEngineSettings(masqueH2Sni = " OpenLibrary.ORG. ").validated().masqueH2Sni)
    }
}
