package com.uacspoofer.mobile.settings

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

class DirectDomainExportProvider : FileProvider()

internal object DirectDomainExportFiles {
    private const val DIRECTORY = "direct-domain-exports"
    private const val PREFIX = "domains-"
    private const val SUFFIX = ".txt"
    private const val RETENTION_MS = 24 * 60 * 60 * 1000L

    fun stage(context: Context, hosts: List<String>): File {
        val dir = File(context.cacheDir, DIRECTORY)
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Export cache unavailable")
        val expiredBefore = System.currentTimeMillis() - RETENTION_MS
        dir.listFiles()?.forEach { file ->
            if (isExportName(file.name) && file.lastModified() < expiredBefore) file.delete()
        }
        val temp = File.createTempFile(PREFIX, SUFFIX, dir)
        try {
            DirectDomainExport.write(hosts, temp.outputStream())
        } catch (error: IOException) {
            temp.delete()
            throw error
        }
        return temp
    }

    fun save(context: Context, token: String, uri: Uri?) {
        if (!isExportName(token)) throw IOException("Invalid export name")
        val file = File(context.cacheDir, "$DIRECTORY/$token")
        try {
            if (uri == null) return
            file.inputStream().use { input ->
                val output = context.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("Export destination unavailable")
                output.use { input.copyTo(it) }
            }
        } finally {
            file.delete()
        }
    }

    fun shareIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.direct-domain-exports", file, DirectDomainExport.FILE_NAME,
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = DirectDomainExport.MIME_TYPE
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(DirectDomainExport.FILE_NAME, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun isExportName(name: String): Boolean =
        name.startsWith(PREFIX) && name.endsWith(SUFFIX) && '/' !in name && '\\' !in name
}
