package com.sithpong.pdfreader.data

import android.content.Context
import android.content.Intent
import android.net.Uri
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
    /**
     * Copies to a unique temp file while hashing the bytes, then keeps it as "<content hash>.<ext>".
     * The same file opened twice reuses one copy; different files can never collide.
     */
    @Suppress("UNUSED_PARAMETER")
    fun import(context: Context, uri: Uri, displayName: String?, ext: String = "pdf"): File {
        val dir = dir(context)
        val tmp = File.createTempFile("import-", ".tmp", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot read $uri")
            input.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }.take(32)
            val target = File(dir, "$hash.$ext")
            if (target.exists() && target.length() == tmp.length()) {
                tmp.delete()
                return target
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return target
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    fun isPrivateCopy(context: Context, uri: String): Boolean {
        val u = Uri.parse(uri)
        return u.scheme == "file" && u.path?.startsWith(dir(context).path + "/") == true
    }

    /** Delete private copies that nothing refers to any more. */
    fun cleanUp(context: Context, stillUsed: Set<String>) {
        val used = stillUsed.mapNotNull { Uri.parse(it).takeIf { u -> u.scheme == "file" }?.path }.toSet()
        val hourAgo = System.currentTimeMillis() - 60 * 60 * 1000L
        dir(context).listFiles()?.forEach { f ->
            val isTemp = f.name.endsWith(".tmp")
            // Temp files of an import in progress are young; old ones are leftovers from a crash.
            if (if (isTemp) f.lastModified() < hourAgo else f.path !in used) f.delete()
        }
    }
}
