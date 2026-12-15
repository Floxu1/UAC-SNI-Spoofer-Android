package com.uacspoofer.mobile.engine.pow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PowMasqueSniSettingsTest {
    @Test
    fun updatesOneSniStepAndKeepsFailedAttempts() {
        PowStatusStore.reset()
        try {
            PowStatusStore.update(PowPhase.OUTER)
            PowStatusStore.sni("sni_check", "chess.com · 0/4")
            PowStatusStore.sni("sni_retry", "chess.com")
            PowStatusStore.sni("sni_check", "example.com · 1/4")
            assertEquals(PowStepState.RUNNING, PowStatusStore.status.value.steps.single().state)
            PowStatusStore.sni("sni_ready", "example.com · 4/4 · 240 ms")
            val row = PowStatusStore.status.value.steps.single()
            assertEquals(PowStepState.DONE, row.state)
            assertEquals(listOf("chess.com"), row.sniAttempts)
            PowStatusStore.update(PowPhase.INNER)
            PowStatusStore.sni("sni_failed", "")
            assertEquals(row, PowStatusStore.status.value.steps.single())
        } finally {
            PowStatusStore.reset()
        }
    }

    @Test
    fun normalizesPlainHostnames() {
        assertEquals("chatgpt.com", PowEngineSettings.normalizeMasqueH2Sni(" ChatGPT.COM. "))
        assertEquals("auto", PowEngineSettings().validated().masqueH2Sni)
        assertEquals("chatgpt.com", PowEngineSettings(masqueH2Sni = "ChatGPT.com").validated().masqueH2Sni)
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
