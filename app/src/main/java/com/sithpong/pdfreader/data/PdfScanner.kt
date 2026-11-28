package com.sithpong.pdfreader.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Finds every PDF, Word and Excel file on the phone using the system media index (fast, no folder walking). */
object PdfScanner {

    data class PdfFile(
        val uri: String,
        val name: String,
        val folder: String,
        val size: Long,
        val modified: Long,
        val kind: DocKind,
    )

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Blocking; call from a background thread. */
    fun scan(context: Context): List<PdfFile> {
        val result = ArrayList<PdfFile>()
        val seen = HashSet<String>()
        val collection = MediaStore.Files.getContentUri("external")
        @Suppress("DEPRECATION")
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
        )
        val mimes = listOf("application/pdf", DocKind.MIME_DOCX, DocKind.MIME_XLSX)
        val exts = listOf("%.pdf", "%.docx", "%.xlsx")
        val mimeCol = MediaStore.Files.FileColumns.MIME_TYPE
        @Suppress("DEPRECATION")
        val dataCol = MediaStore.Files.FileColumns.DATA
        val selection = (mimes.map { "$mimeCol = ?" } + exts.map { "$dataCol LIKE ?" }).joinToString(" OR ")
        val args = (mimes + exts).toTypedArray()
        context.contentResolver.query(
            collection, projection, selection, args,
            "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                val path = c.getString(0) ?: continue
                if (!seen.add(path)) continue
                val file = File(path)
                if (!file.exists() || file.isDirectory) continue
                val name = c.getString(1) ?: file.name
                val kind = DocKind.fromName(file.name) ?: continue
                if (kind == DocKind.OLD_OFFICE) continue
                result.add(
                    PdfFile(
                        uri = Uri.fromFile(file).toString(),
                        name = name,
                        folder = file.parentFile?.name ?: "",
                        size = c.getLong(2),
                        modified = c.getLong(3) * 1000,
                        kind = kind,
                    )
                )
            }
        }
        return result
    }
}
