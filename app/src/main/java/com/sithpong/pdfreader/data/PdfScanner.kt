package com.sithpong.pdfreader.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Finds every PDF on the phone using the system media index (fast, no folder walking). */
object PdfScanner {

    data class PdfFile(val uri: String, val name: String, val folder: String, val size: Long, val modified: Long)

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
        @Suppress("DEPRECATION")
        val selection = "${MediaStore.Files.FileColumns.MIME_TYPE} = ? OR ${MediaStore.Files.FileColumns.DATA} LIKE ?"
        val args = arrayOf("application/pdf", "%.pdf")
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
                result.add(
                    PdfFile(
                        uri = Uri.fromFile(file).toString(),
                        name = name,
                        folder = file.parentFile?.name ?: "",
                        size = c.getLong(2),
                        modified = c.getLong(3) * 1000,
                    )
                )
            }
        }
        return result
    }
}
