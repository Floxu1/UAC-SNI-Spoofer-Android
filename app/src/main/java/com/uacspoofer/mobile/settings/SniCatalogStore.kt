package com.uacspoofer.mobile.settings

import android.content.Context
import com.uacspoofer.mobile.engine.DEFAULT_MASQUE_SNI
import com.uacspoofer.mobile.engine.normalizeSniHostname
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object SniCatalog {
    val initial = listOf(DEFAULT_MASQUE_SNI) + """
        www.chatgpt.com
        chat.openai.com
        ws.chatgpt.com
        android.chat.openai.com
        tcr9i.chat.openai.com
        chess.com
        cloudflareinsights.com
        grok.com
        elsevier.com
        qaraati.ir
        iranva.ir
        app.hubspot.com
        masterwow.ir
        ilovepdf.com
        tgju.org
        hcaptcha.com
        github.com
        sciencedirect.com
        researchgate.net
        hyundai.com
        verizon.com
        scopus.com
        sourceforge.net
        speedtest.net
        npmjs.com
        tandfonline.com
        speedtest.org
        yahoo.com
        openai.com
        uploadina.com
        letsencrypt.org
        moj.ir
    """.trimIndent().lines()

    private val previous = listOf(DEFAULT_MASQUE_SNI) + """
        openlibrary.org
        www.hcaptcha.com
        dash.cloudflare.com
        api.nuget.org
        nuget.org
        debian.org
        archive.ubuntu.com
        letsencrypt.org
        digicert.com
        playstation.com
        cloudflare.com
        vercel.com
        nextjs.org
        react.dev
        vitejs.dev
        npmjs.com
        pypi.org
        sourceforge.net
        tandfonline.com
        stackoverflow.com
        sciencedirect.com
        coingecko.cfd
        cdnjs.cloudflare.com
        ajax.cloudflare.com
        workers.dev
        pages.dev
        api.cloudflare.com
        www.cloudflare.com
        blog.cloudflare.com
        images.unsplash.com
        cdn.jsdelivr.net
        fonts.googleapis.com
        fonts.gstatic.com
        www.bootstrapcdn.com
        unpkg.com
        api.github.com
        raw.githubusercontent.com
        avatars.githubusercontent.com
        www.reddit.com
        static.reddit.com
        cdn.sstatic.net
        www.cloudflarestatus.com
        developers.cloudflare.com
        fastly.jsdelivr.net
        esm.sh
        cdn.skypack.dev
        source.unsplash.com
        images.pexels.com
        static.pexels.com
        use.fontawesome.com
        kit.fontawesome.com
        camo.githubusercontent.com
        gist.githubusercontent.com
        styles.redditmedia.com
        www.redditstatic.com
        stackexchange.com
        superuser.com
        developer.mozilla.org
        mdn.mozilla.org
        docs.gitlab.com
        about.gitlab.com
        status.cloudflare.com
        stackpath.bootstrapcdn.com
        www.npmjs.com
        registry.npmjs.org
        one.one.one.one
        api.mixpanel.com
        api.segment.io
        api.amplitude.com
        static.cloudflare.com
        cdn.cloudflare.net
        assets.cloudflare.com
        api.intercom.io
        community.cloudflare.com
        support.cloudflare.com
        radar.cloudflare.com
        jspm.dev
        cdn.materialdesignicons.com
    """.trimIndent().lines()
    val all = (initial + previous).distinct()
    private val builtIn = all.toSet()

    fun parseManual(raw: String): Set<String> = raw.lineSequence()
        .mapNotNull { normalizeSniHostname(it.replace("\\.", ".")) }
        .filterNot(builtIn::contains)
        .toSet()
}

internal class SniCatalogStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("sni_catalog", Context.MODE_PRIVATE)
    private val mutableManual = MutableStateFlow(SniCatalog.parseManual(prefs.getString(MANUAL, "").orEmpty()))
    val manual = mutableManual.asStateFlow()

    @Synchronized
    fun add(raw: String): Int {
        val before = mutableManual.value
        val updated = before + SniCatalog.parseManual(raw)
        if (updated != before) save(updated)
        return updated.size - before.size
    }

    @Synchronized
    fun remove(hostname: String) {
        val before = mutableManual.value
        if (hostname in before) save(before - hostname)
    }

    private fun save(names: Set<String>) {
        prefs.edit().putString(MANUAL, names.joinToString("\n")).apply()
        mutableManual.value = names
    }

    companion object {
        private const val MANUAL = "manual"
        @Volatile private var instance: SniCatalogStore? = null

        fun get(context: Context): SniCatalogStore = instance ?: synchronized(this) {
            instance ?: SniCatalogStore(context.applicationContext).also { instance = it }
        }
    }
}
