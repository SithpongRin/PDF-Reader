package com.sithpong.pdfreader.update

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.Formatter
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.sithpong.pdfreader.BuildConfig
import com.sithpong.pdfreader.R
import com.sithpong.pdfreader.data.Library
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Dialogs for "update available", the install permission and the download progress. */
class UpdateUi(private val activity: Activity, private val library: Library) {

    private val main = Handler(Looper.getMainLooper())
    private var checking = false
    private var downloading = false
    private var waitingForPermission: Updater.Release? = null

    /** Automatic check, at most once an hour. Silent unless an update exists. */
    fun autoCheck() {
        if (!library.autoCheckUpdates) return
        if (System.currentTimeMillis() - library.lastUpdateCheck < 60 * 60 * 1000L) return
        check(userInitiated = false)
    }

    fun check(userInitiated: Boolean) {
        if (checking || downloading) return
        checking = true
        val wait = if (userInitiated) {
            AlertDialog.Builder(activity).setMessage(R.string.checking_updates).setCancelable(false).show()
        } else null
        thread(name = "update-check") {
            val result = runCatching { Updater.checkForUpdate() }
            main.post {
                checking = false
                wait?.dismiss()
                if (activity.isFinishing || activity.isDestroyed) return@post
                result.onSuccess { release ->
                    library.lastUpdateCheck = System.currentTimeMillis()
                    when {
                        release != null -> showAvailable(release)
                        userInitiated -> toast(R.string.up_to_date)
                    }
                }.onFailure {
                    if (userInitiated) toast(R.string.update_failed)
                }
            }
        }
    }

    /** Call from Activity.onResume(): continues an update after the user allowed installs. */
    fun onResume() {
        val pending = waitingForPermission ?: return
        if (Updater.canInstall(activity)) {
            waitingForPermission = null
            download(pending)
        }
    }

    private fun showAvailable(release: Updater.Release) {
        val size = if (release.apkSize > 0) " (${Formatter.formatShortFileSize(activity, release.apkSize)})" else ""
        val notes = release.notes.ifBlank { "Bug fixes and improvements." }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available))
            .setMessage("Version ${release.version}$size\nYou have ${BuildConfig.VERSION_NAME}\n\n$notes")
            .setPositiveButton(R.string.update_now) { _, _ -> start(release) }
            .setNegativeButton(R.string.later, null)
            .show()
    }

    private fun start(release: Updater.Release) {
        if (!Updater.canInstall(activity)) {
            waitingForPermission = release
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_available)
                .setMessage(R.string.install_permission_msg)
                .setPositiveButton(R.string.open_settings) { _, _ ->
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                    )
                }
                .setNegativeButton(R.string.cancel) { _, _ -> waitingForPermission = null }
                .show()
            return
        }
        download(release)
    }

    private fun download(release: Updater.Release) {
        if (downloading) return
        downloading = true
        val cancelled = AtomicBoolean(false)
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
        }
        val label = TextView(activity).apply {
            gravity = Gravity.END
            setPadding(0, pad / 3, 0, 0)
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(bar)
            addView(label)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.downloading)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> cancelled.set(true) }
            .show()

        thread(name = "update-download") {
            val result = runCatching {
                Updater.download(activity, release, { cancelled.get() }) { done, total ->
                    main.post {
                        if (total > 0) {
                            bar.isIndeterminate = false
                            bar.progress = (done * 1000 / total).toInt()
                            label.text = "${Formatter.formatShortFileSize(activity, done)} / " +
                                Formatter.formatShortFileSize(activity, total)
                        } else {
                            label.text = Formatter.formatShortFileSize(activity, done)
                        }
                    }
                }
            }
            main.post {
                downloading = false
                if (dialog.isShowing) dialog.dismiss()
                if (cancelled.get() || activity.isDestroyed) return@post
                result.onSuccess { apk ->
                    try {
                        Updater.install(activity, apk)
                    } catch (e: Exception) {
                        Toast.makeText(activity, "Update failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }.onFailure { e ->
                    Toast.makeText(
                        activity, activity.getString(R.string.download_failed) + "\n" + (e.message ?: ""),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun toast(res: Int) = Toast.makeText(activity, res, Toast.LENGTH_SHORT).show()
}
