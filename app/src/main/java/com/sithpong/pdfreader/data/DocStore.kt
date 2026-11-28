package com.sithpong.pdfreader.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest

/**
 * Keeps private copies of PDFs opened from other apps (Telegram, Gmail, …).
 *
 * Those apps only allow reading the file once, so reopening it later from "Recent" would fail.
 * A copy in app storage can always be reopened. Copies are deleted when the file is no longer
 * in Recent or Bookmarks.
 */
object DocStore {

    private fun dir(context: Context) = File(context.filesDir, "docs").apply { mkdirs() }

    /** True if we can open [uri] again later without help from the app that sent it. */
    fun isStable(context: Context, uri: Uri): Boolean {
        if (uri.scheme == "file") return true
        return context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
    }

    /** Try to keep long-term access (works for the system file picker and some file managers). */
    fun tryPersist(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        return try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Blocking. Copies [uri] into app storage (reusing an identical earlier copy) and returns the file. */
    fun import(context: Context, uri: Uri, displayName: String?, ext: String = "pdf"): File {
        val size = querySize(context, uri)
        val key = sha1("${displayName ?: uri}|$size").take(20)
        val out = File(dir(context), "$key.$ext")
        if (out.exists() && size > 0 && out.length() == size) return out
        val tmp = File(dir(context), "$key.tmp")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot read $uri")
            input.use { inp -> tmp.outputStream().use { inp.copyTo(it, 256 * 1024) } }
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return out
    }

    fun isPrivateCopy(context: Context, uri: String): Boolean {
        val u = Uri.parse(uri)
        return u.scheme == "file" && u.path?.startsWith(dir(context).path + "/") == true
    }

    /** Delete private copies that nothing refers to any more. */
    fun cleanUp(context: Context, stillUsed: Set<String>) {
        val used = stillUsed.mapNotNull { Uri.parse(it).takeIf { u -> u.scheme == "file" }?.path }.toSet()
        dir(context).listFiles()?.forEach { f ->
            if (!f.name.endsWith(".tmp") && f.path !in used) f.delete()
        }
    }

    private fun querySize(context: Context, uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
        } ?: -1L
    } catch (_: Exception) {
        -1L
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
