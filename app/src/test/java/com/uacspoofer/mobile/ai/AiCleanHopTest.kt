package com.uacspoofer.mobile.ai

import com.uacspoofer.mobile.mci.MciConfig
import com.uacspoofer.mobile.mci.MciNativeXrayConfig
import com.uacspoofer.mobile.profiles.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiCleanHopTest {
    private val plan = AiRoutePlan(
        profile = ProxyProfile.ADVANCED_SETTINGS_TEMPLATE,
        edge = MciConfig.PRIMARY_EDGE,
    )

    @Test
    fun nativeConfigIsUnchangedWithoutAPlan() {
        assertEquals(
            MciNativeXrayConfig.build(),
            MciNativeXrayConfig.build(aiRoute = null),
        )
    }

    @Test
    fun aiExitIsAdditiveAndKeepsEveryExistingRule() {
        val baseline = MciNativeXrayConfig.build()

        val withHop = MciNativeXrayConfig.build(aiRoute = plan)

        assertFalse(baseline.contains("ai-out"))
        assertTrue(withHop.contains("\"tag\":\"ai-out\""))
        assertFalse(withHop.contains("wireguard"))
        assertFalse(withHop.contains("\"proxySettings\""))
        assertTrue(withHop.contains("domain:chatgpt.com"))
        assertTrue(withHop.contains("full:gemini.google.com"))
        assertTrue(withHop.indexOf("\"tag\":\"proxy\"") < withHop.indexOf("\"tag\":\"ai-out\""))
        assertTrue(withHop.contains("\"outboundTag\":\"dns-out\""))
        assertTrue(withHop.contains("\"inboundTag\":[\"dns-query\"],\"outboundTag\":\"proxy\""))
        assertTrue(withHop.contains("\"network\":\"tcp,udp\",\"outboundTag\":\"probe-proxy\""))
        assertTrue(withHop.contains("\"inboundTag\":[\"socks-in\",\"tun-in\"]"))
        assertTrue(
            withHop.indexOf("\"outboundTag\":\"ai-out\"") <
                withHop.indexOf("\"outboundTag\":\"probe-proxy\""),
        )
    }

    @Test
    fun aiRuleReachesBothTunAndSocksSoTheProbeMeasuresTheSamePath() {
        val withHop = MciNativeXrayConfig.build(aiRoute = plan)

        val rule = withHop.lines().first { it.contains("\"outboundTag\":\"ai-out\"") }
        assertTrue(rule.contains("\"socks-in\""))
        assertTrue(rule.contains("\"tun-in\""))
    }

    @Test
    fun anUnusableExitIsIgnoredSoTheTunnelNeverBreaks() {
        val broken = plan.copy(domains = emptyList())

        assertFalse(broken.isUsable)
        assertEquals(
            MciNativeXrayConfig.build(),
            MciNativeXrayConfig.build(aiRoute = broken),
        )
    }

    @Test
    fun aiDomainsDoNotSwallowUnrelatedGoogleTraffic() {
        val rules = AiRouteDomains.RULES

        assertTrue(rules.none { it == "domain:google.com" || it == "domain:googleapis.com" })
        assertTrue(rules.all(String::isNotBlank))
        assertEquals(rules.distinct().size, rules.size)
    }
}
