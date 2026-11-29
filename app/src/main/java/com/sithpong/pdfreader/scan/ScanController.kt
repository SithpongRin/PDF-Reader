package com.sithpong.pdfreader.scan

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.sithpong.pdfreader.R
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
            // Page images (not a ready PDF) so the save dialog can enhance them.
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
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
                    val pages = GmsDocumentScanningResult.fromActivityResultIntent(data)?.pages.orEmpty().map { it.imageUri }
                    if (pages.isNotEmpty()) showSaveDialog(pages, ScanSaver.defaultName("Scan"))
                }
                return true
            }
            REQ_IMAGES -> {
                if (resultCode == Activity.RESULT_OK && data != null) {
                    val uris = ArrayList<Uri>()
                    data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
                    if (uris.isEmpty()) data.data?.let { uris.add(it) }
                    if (uris.isNotEmpty()) showSaveDialog(uris.take(MAX_PAGES), ScanSaver.defaultName("Images"))
                }
                return true
            }
        }
        return false
    }

    /** Preview of page 1 with Original / Enhanced / B&W, and the file name; Save writes the PDF. */
    private fun showSaveDialog(images: List<Uri>, defaultName: String) {
        if (!alive) return
        val view = activity.layoutInflater.inflate(R.layout.dialog_scan_save, null)
        val preview = view.findViewById<ImageView>(R.id.preview)
        val spinner = view.findViewById<View>(R.id.previewProgress)
        val nameField = view.findViewById<EditText>(R.id.name)
        view.findViewById<TextView>(R.id.pageCount).apply {
            text = activity.getString(R.string.pages_count, images.size)
            visibility = if (images.size > 1) View.VISIBLE else View.GONE
        }
        nameField.setText(defaultName)

        val prefs = activity.getSharedPreferences("scan", Context.MODE_PRIVATE)
        var filter = ScanFilter.entries.firstOrNull { it.name == prefs.getString("filter", null) } ?: ScanFilter.ENHANCED
        val tabs = listOf(R.id.fOriginal, R.id.fEnhanced, R.id.fBw).map { view.findViewById<TextView>(it) }

        // Previews are made off the main thread from one small decode of page 1.
        val cache = HashMap<ScanFilter, Bitmap>()
        var base: Bitmap? = null
        var shown: ScanFilter? = null
        val lock = Object()
        fun showPreview(f: ScanFilter) {
            shown = f
            cache[f]?.let { preview.setImageBitmap(it); spinner.visibility = View.GONE; return }
            spinner.visibility = View.VISIBLE
            thread(name = "scan-preview") {
                val bmp = synchronized(lock) {
                    val src = base ?: ImagesToPdf.decodePreview(activity, images[0]).also { base = it }
                    src?.let { ImagesToPdf.applyFilter(it, f, recycleSource = false) }
                }
                activity.runOnUiThread {
                    if (bmp != null) cache[f] = bmp
                    if (shown == f && alive) {
                        spinner.visibility = View.GONE
                        preview.setImageBitmap(bmp)
                    }
                }
            }
        }
        fun select(f: ScanFilter) {
            filter = f
            tabs.forEachIndexed { i, t ->
                val on = ScanFilter.entries[i] == f
                t.setBackgroundResource(if (on) R.drawable.bg_tab_selected else 0)
                t.setTextColor(activity.getColor(if (on) R.color.text else R.color.text_secondary))
                t.paint.isFakeBoldText = on
                t.invalidate()
            }
            showPreview(f)
        }
        tabs.forEachIndexed { i, t -> t.setOnClickListener { select(ScanFilter.entries[i]) } }
        select(filter)

        AlertDialog.Builder(activity)
            .setTitle(R.string.save_as)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.edit().putString("filter", filter.name).apply()
                val name = nameField.text.toString().trim().ifEmpty { defaultName }
                val chosen = filter
                runSaving(name, total = images.size) { out, progress ->
                    ImagesToPdf.convert(activity, images, out, chosen, progress)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { shown = null; cache.clear() }
            .show()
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
