package com.gibox.tool

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream

/** Copy the selected archive to seekable storage. The header determines its format. */
class SafSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val cache: File,
) : Importer.Source {
    private val displayName: String by lazy { queryName() }

    override fun name(): String = displayName

    override fun copyTo(dir: File, log: StringBuilder) {
        val archive = File.createTempFile("import-", ".tmp", cache)
        try {
            val input = resolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
            input.use { FileOutputStream(archive).use { out -> it.copyTo(out) } }
            ModLibrary.unpack(archive, dir)
            log.append("已解压：").append(displayName).append('\n')
        } finally {
            archive.delete()
        }
    }

    private fun queryName(): String {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return (uri.lastPathSegment ?: "mod").substringAfterLast('/').substringAfterLast(':').ifBlank { "mod" }
    }
}
