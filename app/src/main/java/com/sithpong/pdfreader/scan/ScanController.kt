package com.sithpong.pdfreader.scan

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.sithpong.pdfreader.R
import com.sithpong.pdfreader.showRenameDialog
import kotlin.concurrent.thread

/**
 * "Scan" button: camera scan of many pages (Google document scanner, auto edge detection)
 * or turning existing photos into one PDF. Calls [onSaved] with the new file and its name.
 */
class ScanController(
    private val activity: Activity,
    private val onSaved: (uri: Uri, name: String, pages: Int) -> Unit,
) {

    fun showChooser() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.scan_title)
            .setItems(arrayOf(activity.getString(R.string.scan_camera), activity.getString(R.string.scan_images))) { _, which ->
                if (which == 0) startCamera() else pickImages()
            }
            .show()
    }

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        val options = GmsDocumentScannerOptions.Builder()
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .setGalleryImportAllowed(true)
            .setPageLimit(MAX_PAGES)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
            .build()
        GmsDocumentScanning.getClient(options).getStartScanIntent(activity)
            .addOnSuccessListener { sender ->
                if (!alive) return@addOnSuccessListener
                try {
                    activity.startIntentSenderForResult(sender, REQ_SCAN, null, 0, 0, 0)
                } catch (e: Exception) {
                    scannerUnavailable()
                }
            }
            .addOnFailureListener { scannerUnavailable() }
    }

    private val alive get() = !activity.isFinishing && !activity.isDestroyed
    private var progressDialog: AlertDialog? = null

    /** Call from Activity.onDestroy(). */
    fun onDestroy() {
        try { progressDialog?.dismiss() } catch (_: Exception) {}
        progressDialog = null
    }

    private fun scannerUnavailable() {
        if (!alive) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.scan_camera)
            .setMessage(R.string.scanner_unavailable)
            .setPositiveButton(R.string.scan_images) { _, _ -> pickImages() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ images

    private fun pickImages() {
        val intent = if (Build.VERSION.SDK_INT >= 33) {
            Intent(MediaStore.ACTION_PICK_IMAGES)
                .setType("image/*") // photos only, no videos
                .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, minOf(MAX_PAGES, MediaStore.getPickImagesMaxLimit()))
        } else {
            Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQ_IMAGES)
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.cannot_open, Toast.LENGTH_SHORT).show()
        }
    }

    // ------------------------------------------------------------------ results

    /** Forward Activity.onActivityResult here; returns true if it was ours. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        when (requestCode) {
            REQ_SCAN -> {
                if (resultCode == Activity.RESULT_OK) {
                    val pdf = GmsDocumentScanningResult.fromActivityResultIntent(data)?.pdf
                    if (pdf != null) saveScan(pdf.uri, pdf.pageCount)
                }
                return true
            }
            REQ_IMAGES -> {
                if (resultCode == Activity.RESULT_OK && data != null) {
                    val uris = ArrayList<Uri>()
                    data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
                    if (uris.isEmpty()) data.data?.let { uris.add(it) }
                    if (uris.isNotEmpty()) saveImages(uris.take(MAX_PAGES))
                }
                return true
            }
        }
        return false
    }

    private fun saveScan(pdf: Uri, pages: Int) {
        askName(ScanSaver.defaultName("Scan")) { name ->
            runSaving(name, total = 0) { out, _ ->
                activity.contentResolver.openInputStream(pdf)!!.use { it.copyTo(out, 256 * 1024) }
                pages
            }
        }
    }

    private fun saveImages(images: List<Uri>) {
        askName(ScanSaver.defaultName("Images")) { name ->
            runSaving(name, total = images.size) { out, progress ->
                ImagesToPdf.convert(activity, images, out, progress)
            }
        }
    }

    private fun askName(default: String, onName: (String) -> Unit) {
        showRenameDialog(activity, default, title = R.string.save_as) { onName(it) }
    }

    /** Shows a progress dialog while [work] writes the PDF on a background thread. */
    private fun runSaving(
        name: String,
        total: Int,
        work: (java.io.OutputStream, (Int, Int) -> Unit) -> Int,
    ) {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = total <= 0
            max = total.coerceAtLeast(1)
        }
        val label = TextView(activity).apply { gravity = Gravity.END }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
            addView(bar)
            addView(label)
        }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.saving_pdf).setView(box).setCancelable(false).show()
        progressDialog = dialog
        thread(name = "save-pdf") {
            var pages = 0
            val result = runCatching {
                ScanSaver.save(activity, name) { out ->
                    pages = work(out) { done, all ->
                        activity.runOnUiThread {
                            bar.progress = done
                            if (all > 0) label.text = "$done / $all"
                        }
                    }
                    if (pages == 0) throw IllegalStateException("No pages")
                }
            }
            activity.runOnUiThread {
                if (progressDialog === dialog) progressDialog = null
                try { dialog.dismiss() } catch (_: Exception) {}
                if (!alive) return@runOnUiThread
                result.onSuccess { uri ->
                    Toast.makeText(activity, activity.getString(R.string.saved_to, ScanSaver.FOLDER), Toast.LENGTH_SHORT).show()
                    onSaved(uri, ScanSaver.fileName(name), pages)
                }.onFailure {
                    Toast.makeText(activity, R.string.save_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        private const val MAX_PAGES = 100
        private const val REQ_SCAN = 20
        private const val REQ_IMAGES = 21
    }
}
