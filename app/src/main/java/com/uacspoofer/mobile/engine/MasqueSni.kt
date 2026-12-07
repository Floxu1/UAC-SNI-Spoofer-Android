package com.uacspoofer.mobile.engine

internal const val DEFAULT_MASQUE_SNI = "chatgpt.com"

private val dnsLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

internal fun normalizeSniHostname(raw: String): String? {
    val name = raw.trim().removeSuffix(".").lowercase()
    if (name.length > 253 || '.' !in name || name.substringAfterLast('.').none { it in 'a'..'z' }) return null
    return name.takeIf { it.split('.').all(dnsLabel::matches) }
}
