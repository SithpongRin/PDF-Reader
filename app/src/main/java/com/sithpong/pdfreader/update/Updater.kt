package com.sithpong.pdfreader.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.sithpong.pdfreader.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for a newer version, downloads the APK and installs it.
 *
 * Release convention: tag "v1.2.3" with one attached .apk file.
 */
object Updater {

    data class Release(
        val version: String,
        val notes: String,
        val apkUrl: String,
        val apkSize: Long,
    )

    private const val API =
        "https://api.github.com/repos/${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}/releases/latest"

    /** Blocking. Returns the latest release if it is newer than this app, else null. */
    @Throws(IOException::class)
    fun checkForUpdate(): Release? {
        val conn = (URL(API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "PDF-Reader-Android")
        }
        try {
            if (conn.responseCode == 404) return null // no releases yet
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val version = json.getString("tag_name").removePrefix("v").removePrefix("V")
            if (!isNewer(version, BuildConfig.VERSION_NAME)) return null
            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk", ignoreCase = true)) {
                    return Release(
                        version = version,
                        notes = json.optString("body", "").trim(),
                        apkUrl = a.getString("browser_download_url"),
                        apkSize = a.optLong("size", -1),
                    )
                }
            }
            return null
        } finally {
            conn.disconnect()
        }
    }

    /** "1.10.0" > "1.9.3" */
    fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split(".", "-").map { it.toIntOrNull() ?: 0 }
        val l = local.split(".", "-").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /** Blocking download with progress (bytes done, total or -1). */
    @Throws(IOException::class)
    fun download(
        context: Context,
        release: Release,
        isCancelled: () -> Boolean,
        progress: (Long, Long) -> Unit,
    ): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "PDF-Reader-${release.version}.apk")
        try {
            downloadTo(out, release, isCancelled, progress)
            verify(context, out)
        } catch (e: Exception) {
            out.delete() // never leave a partial or invalid APK behind
            throw e
        }
        return out
    }

    private fun downloadTo(
        out: File,
        release: Release,
        isCancelled: () -> Boolean,
        progress: (Long, Long) -> Unit,
    ) {
        var url = URL(release.apkUrl)
        var conn: HttpURLConnection
        // Follow redirects manually (GitHub -> objects.githubusercontent.com), HTTPS only.
        var hops = 0
        while (true) {
            if (url.protocol != "https") throw IOException("Refusing non-HTTPS download")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "PDF-Reader-Android")
            }
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect(); throw e
            }
            if (code in 300..399 && hops++ < 5) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc == null) throw IOException("Bad redirect")
                url = URL(url, loc)
                continue
            }
            if (code != 200) {
                conn.disconnect()
                if (code == 404) throw FileNotFoundException("APK not found")
                throw IOException("HTTP $code")
            }
            break
        }
        try {
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.apkSize
            conn.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        if (isCancelled()) throw IOException("Cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 128 * 1024) {
                            lastReport = done
                            progress(done, total)
                        }
                    }
                    progress(done, total)
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Make sure the file is really a newer build of this app before installing. */
    private fun verify(context: Context, apk: File) {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(apk.path, 0) ?: throw IOException("Downloaded file is not a valid APK")
        if (info.packageName != context.packageName) throw IOException("APK is for a different app")
        val newCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        if (newCode <= BuildConfig.VERSION_CODE) throw IOException("APK is not newer than the installed app")
    }

    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Hand the APK to the system installer. Result arrives in [InstallReceiver]. */
    @Throws(IOException::class)
    fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out, 256 * 1024) }
                session.fsync(out)
            }
            val intent = Intent(context, InstallReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            session.commit(pending.intentSender)
            session.close()
        } catch (e: Exception) {
            // Don't leak half-written sessions (the system limits how many an app may have).
            try { session.abandon() } catch (_: Exception) {}
            throw e
        }
    }
}
