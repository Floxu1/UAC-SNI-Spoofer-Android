package com.uacspoofer.mobile.engine.pow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PowMasqueSniSettingsTest {
    @Test
    fun normalizesPlainHostnames() {
        assertEquals("chatgpt.com", PowEngineSettings.normalizeMasqueH2Sni(" ChatGPT.COM. "))
        assertEquals("chatgpt.com", PowEngineSettings().validated().masqueH2Sni)
        assertEquals("auto", PowEngineSettings(masqueH2Sni = "auto").validated().masqueH2Sni)
    }

    @Test
    fun rejectsPatternsAndIpAddresses() {
        val invalid = listOf("https://chatgpt.com", "*.cloudflare.com", "www\\.cloudflare.com", "192.0.2.1")
        for (name in invalid) {
            assertNull(name, PowEngineSettings.normalizeMasqueH2Sni(name))
            assertEquals("chatgpt.com", PowEngineSettings(masqueH2Sni = name).validated().masqueH2Sni)
        }
    }
}
