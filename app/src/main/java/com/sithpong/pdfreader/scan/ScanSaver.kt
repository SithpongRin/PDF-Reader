package com.sithpong.pdfreader.scan

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves new PDFs (scans, converted images) where the user can find them:
 * Download/PDF Reader on Android 10+, or the app's Documents folder on older phones.
 */
object ScanSaver {

    const val FOLDER = "PDF Reader"

    fun defaultName(prefix: String): String =
        prefix + "_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /** File name safe for every file system, always ending in .pdf. */
    fun fileName(name: String): String {
        val clean = name.trim().replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").take(100).ifBlank { defaultName("Scan") }
        return if (clean.endsWith(".pdf", ignoreCase = true)) clean.dropLast(4) + ".pdf" else "$clean.pdf"
    }

    /**
     * Blocking. Creates the file, lets [write] fill it, and returns its Uri.
     * The file is removed again if [write] fails.
     */
    fun save(context: Context, name: String, write: (OutputStream) -> Unit): Uri {
        val display = fileName(name)
        return if (Build.VERSION.SDK_INT >= 29) saveMediaStore(context, display, write) else saveLegacy(context, display, write)
    }

    @androidx.annotation.RequiresApi(29)
    private fun saveMediaStore(context: Context, display: String, write: (OutputStream) -> Unit): Uri {
        val cr = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, display)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Cannot create file")
        try {
            cr.openOutputStream(uri)!!.use(write)
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            cr.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun saveLegacy(context: Context, display: String, write: (OutputStream) -> Unit): Uri {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir, FOLDER).apply { mkdirs() }
        var file = File(dir, display)
        var n = 1
        while (file.exists()) file = File(dir, display.dropLast(4) + " (${n++}).pdf")
        try {
            file.outputStream().use(write)
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
        return Uri.fromFile(file)
    }
}
