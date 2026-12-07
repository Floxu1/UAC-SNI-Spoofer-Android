package com.uacspoofer.mobile.settings

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException

internal object DirectDomainImport {
    const val MAX_CLIPBOARD_BYTES = 256 * 1024
    const val MAX_FILE_BYTES = 4 * 1024 * 1024

    data class Preview(
        val newHosts: List<String>,
        val duplicateCount: Int,
        val invalidCount: Int,
    )

    fun preview(text: String, existing: List<String>): Preview {
        val seen = existing.toHashSet()
        val newHosts = mutableListOf<String>()
        var duplicates = 0
        var invalid = 0
        text.removePrefix("\uFEFF").lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val host = normalizeEntry(line)
            when {
                host == null -> invalid++
                !seen.add(host) -> duplicates++
                else -> newHosts += host
            }
        }
        return Preview(newHosts, duplicates, invalid)
    }

    fun normalizeEntry(input: String): String? {
        val text = input.trim()
        val hasScheme = text.startsWith("https://", ignoreCase = true) ||
            text.startsWith("http://", ignoreCase = true)
        val authority = try {
            URI(if (hasScheme) text else "https://$text").rawAuthority
        } catch (_: URISyntaxException) {
            return null
        } ?: return null

        if (':' in authority) {
            val port = authority.substringAfter(':').toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }
        val host = authority.substringBefore(':')
        val labels = host.removeSuffix(".").split('.')
        if (labels.any { label ->
                label.length !in 1..63 || label.startsWith('-') || label.endsWith('-') ||
                    !label.all { it.isLetterOrDigit() || it == '-' }
            }
        ) return null
        return DirectDomainWhitelist.normalize(host)
    }

    fun read(input: InputStream): String? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > MAX_FILE_BYTES) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }
}
