package com.uacspoofer.mobile.engine.pow

import com.uacspoofer.mobile.engine.DEFAULT_MASQUE_SNI
import com.uacspoofer.mobile.engine.normalizeSniHostname

data class PowEngineSettings(
    val exitCountryCode: String = "",
    val outerTransport: String = PowCoreConfig.OUTER_AUTO,
    val obfuscationProfile: String = "balanced",
    val h2Fragmentation: Boolean = true,
    val scanMode: String = PowCoreConfig.SCAN_BALANCED,
    val optimizedMode: Boolean = true,
    val firewallProfile: String = PowCoreConfig.FIREWALL_AUTO,
    val linkRecipe: String = PowCoreConfig.RECIPE_MASQUE_H2,
    val chainPsiphon: Boolean = true,
    /** chain = Psiphon over WARP, warp = WARP only, psiphon = Psiphon direct (no WARP leg). */
    val exitMode: String = EXIT_CHAIN,
    val keyFetch: String = PowCoreConfig.KEY_AUTO,
    val psiphonTunnelPool: Boolean = false,
    val quicTuned: Boolean = false,
    // Advanced settings (تنظیمات پیشرفته)
    val ghostHandover: Boolean = true,
    val logcatMirror: Boolean = true,
    val h2LargeWindows: Boolean = true,
    val h2SocketTuning: Boolean = true,
    val h2SpeedPick: Boolean = true,
    /** Optional real-download comparison, only before MASQUE H2 + Psiphon connects. */
    val psiphonStrategy: String = "auto",
    val startupSpeedTest: Boolean = false,
    val h2Obfuscation: String = H2_OBFS_UNCHANGED,
    val tunMtu: Int = TUN_MTU_DEFAULT,
    val h2FragmentMode: String = H2_FRAG_AUTO,
    /** When true, sockets call VpnService.protect (bypass tunnel). Off for emulator testing. */
    val socketProtectEnabled: Boolean = true,
    /** MASQUE HTTP/2 TLS ClientHello shape; "default" = the hello the core always sent. */
    val h2Fingerprint: String = H2_FP_DEFAULT,
    /** MASQUE IP family: "auto" = the recipe decides (old behaviour), else v4 / v6 / both. */
    val masqueIpVersion: String = MASQUE_IP_AUTO,
    val masqueH2Sni: String = MASQUE_SNI_CHATGPT,
) {
    fun validated(): PowEngineSettings = validatedRaw().let { it.copy(chainPsiphon = it.exitMode != EXIT_WARP) }

    private fun validatedRaw(): PowEngineSettings {
        val country = PowRegions.normalize(exitCountryCode)
        val transport = outerTransport.trim().lowercase().ifBlank { PowCoreConfig.OUTER_AUTO }
        val obfuscation = obfuscationProfile.trim().lowercase().ifBlank { "balanced" }
        val firewall = firewallProfile.trim().lowercase()
        val recipe = linkRecipe.trim().lowercase()
        val fetch = keyFetch.trim().lowercase()
        return copy(
            psiphonStrategy = psiphonStrategy.takeIf { it in setOf("A", "F", "U", "S") } ?: "auto",
            exitCountryCode = country,
            outerTransport = if (transport == PowCoreConfig.OUTER_AUTO || transport in PowCoreConfig.OUTER_LADDER) {
                transport
            } else {
                PowCoreConfig.OUTER_AUTO
            },
            obfuscationProfile = if (obfuscation in OBFUSCATION_PROFILES) obfuscation else "balanced",
            scanMode = PowCoreConfig.normalizeScanMode(scanMode),
            firewallProfile = if (firewall in PowCoreConfig.FIREWALLS) firewall else PowCoreConfig.FIREWALL_AUTO,
            linkRecipe = if (recipe in PowCoreConfig.RECIPES) recipe else PowCoreConfig.RECIPE_AUTO,
            keyFetch = if (fetch in PowCoreConfig.KEY_FETCHES) fetch else PowCoreConfig.KEY_AUTO,
            h2Obfuscation = h2Obfuscation.trim().lowercase().let { if (it in H2_OBFS_CHOICES) it else H2_OBFS_UNCHANGED },
            exitMode = exitMode.trim().lowercase().let { if (it in EXIT_MODES) it else EXIT_CHAIN },
            tunMtu = tunMtu.takeIf { it in TUN_MTU_MIN..TUN_MTU_MAX } ?: TUN_MTU_DEFAULT,
            h2FragmentMode = h2FragmentMode.trim().lowercase().let { if (it in H2_FRAG_CHOICES) it else H2_FRAG_AUTO },
            h2Fingerprint = h2Fingerprint.trim().lowercase().let { if (it in H2_FP_CHOICES) it else H2_FP_DEFAULT },
            masqueIpVersion = masqueIpVersion.trim().lowercase().let { if (it in MASQUE_IP_CHOICES) it else MASQUE_IP_AUTO },
            masqueH2Sni = normalizeMasqueH2Sni(masqueH2Sni) ?: MASQUE_SNI_CHATGPT,
            // Always on — toggles removed from UI; ignore any old off prefs.
            ghostHandover = true,
            h2LargeWindows = true,
            h2SocketTuning = true,
            h2SpeedPick = true,
        )
    }

    companion object {
        val OBFUSCATION_PROFILES = setOf("off", "light", "balanced", "aggressive")
        val DEFAULT = PowEngineSettings()
        const val H2_OBFS_UNCHANGED = "unchanged"
        val H2_OBFS_CHOICES = setOf(H2_OBFS_UNCHANGED, "light", "off")
        const val TUN_MTU_DEFAULT = 1_400
        const val TUN_MTU_MIN = 1_000
        const val TUN_MTU_MAX = 1_500
        const val EXIT_CHAIN = "chain"
        const val EXIT_WARP = "warp"
        const val EXIT_PSIPHON = "psiphon"
        val EXIT_MODES = setOf(EXIT_CHAIN, EXIT_WARP, EXIT_PSIPHON)
        const val H2_FRAG_AUTO = "auto"
        const val H2_FRAG_ON = "on"
        const val H2_FRAG_OFF = "off"
        val H2_FRAG_CHOICES = setOf(H2_FRAG_AUTO, H2_FRAG_ON, H2_FRAG_OFF)
        val TUN_MTU_CHOICES = setOf(1280, 1350, TUN_MTU_DEFAULT)
        const val H2_FP_DEFAULT = "default"
        val H2_FP_CHOICES = listOf(H2_FP_DEFAULT, "chrome", "firefox", "safari", "android", "random")
        const val MASQUE_IP_AUTO = "auto"
        val MASQUE_IP_CHOICES = listOf(MASQUE_IP_AUTO, "v4", "v6", "both")
        const val MASQUE_SNI_AUTO = "auto"
        const val MASQUE_SNI_CHATGPT = DEFAULT_MASQUE_SNI
        const val MASQUE_SNI_WARP = "consumer-masque.cloudflareclient.com"

        fun normalizeMasqueH2Sni(raw: String): String? {
            if (raw.trim().removeSuffix(".").equals(MASQUE_SNI_AUTO, ignoreCase = true)) return MASQUE_SNI_AUTO
            return normalizeSniHostname(raw)
        }
    }
}
