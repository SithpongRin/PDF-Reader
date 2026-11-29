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

    // Pages collected so far. "Add pages" on the save screen keeps them and scans / picks more.
    private var pending: ArrayList<Uri>? = null
    private var pendingName: String? = null

    fun showChooser() {
        pending = null
        pendingName = null
        clearPageCopies()
        chooseSource()
    }

    private fun chooseSource() {
        AlertDialog.Builder(activity)
            .setTitle(if (pending == null) R.string.scan_title else R.string.add_pages)
            .setItems(arrayOf(activity.getString(R.string.scan_camera), activity.getString(R.string.scan_images))) { _, which ->
                if (which == 0) startCamera() else pickImages()
            }
            // Backing out while adding returns to the save screen with the pages so far.
            .setOnCancelListener { reopenPending() }
            .show()
    }

    private val room get() = (MAX_PAGES - (pending?.size ?: 0)).coerceAtLeast(1)

    private fun reopenPending() {
        val pages = pending ?: return
        showSaveDialog(pages, pendingName ?: ScanSaver.defaultName("Scan"))
    }

    /** Adds new pages to what was collected before and shows the save screen. */
    private fun addPages(newPages: List<Uri>, defaultName: String) {
        val all = pending ?: ArrayList()
        all.addAll(newPages.take(room))
        pending = all
        val name = pendingName ?: defaultName
        pendingName = name
        showSaveDialog(all, name)
    }

    // The scanner may reuse its own page files in its next session: keep copies in our cache.
    private val pageDir get() = java.io.File(activity.cacheDir, "scan_pages")

    private fun clearPageCopies() {
        pageDir.listFiles()?.forEach { it.delete() }
    }

    private fun copyPage(uri: Uri): Uri? = runCatching {
        pageDir.mkdirs()
        val f = java.io.File(pageDir, "p${System.nanoTime()}.jpg")
        activity.contentResolver.openInputStream(uri)!!.use { input -> f.outputStream().use { input.copyTo(it) } }
        Uri.fromFile(f)
    }.getOrNull()

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        val options = GmsDocumentScannerOptions.Builder()
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .setGalleryImportAllowed(true)
            .setPageLimit(room)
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
            .setNegativeButton(R.string.cancel) { _, _ -> reopenPending() }
            .setOnCancelListener { reopenPending() }
            .show()
    }

    // ------------------------------------------------------------------ images

    private fun pickImages() {
        val intent = if (Build.VERSION.SDK_INT >= 33) {
            Intent(MediaStore.ACTION_PICK_IMAGES)
                .setType("image/*") // photos only, no videos
                .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, minOf(room, MediaStore.getPickImagesMaxLimit()).coerceAtLeast(2))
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
                val pages = if (resultCode == Activity.RESULT_OK) {
                    GmsDocumentScanningResult.fromActivityResultIntent(data)?.pages.orEmpty().mapNotNull { copyPage(it.imageUri) }
                } else emptyList()
                if (pages.isNotEmpty()) addPages(pages, ScanSaver.defaultName("Scan")) else reopenPending()
                return true
            }
            REQ_IMAGES -> {
                val uris = ArrayList<Uri>()
                if (resultCode == Activity.RESULT_OK && data != null) {
                    data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
                    if (uris.isEmpty()) data.data?.let { uris.add(it) }
                }
                if (uris.isNotEmpty()) addPages(uris, ScanSaver.defaultName("Images")) else reopenPending()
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
        nameField.setSelection(nameField.text.length)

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
            prefs.edit().putString("filter", f.name).apply()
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

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.save_as)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = nameField.text.toString().trim().ifEmpty { defaultName }
                val chosen = filter
                val pages = images.toList()
                pending = null
                pendingName = null
                runSaving(name, total = pages.size) { out, progress ->
                    ImagesToPdf.convert(activity, pages, out, chosen, progress)
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> pending = null; pendingName = null }
            .setOnCancelListener { pending = null; pendingName = null }
            .setOnDismissListener { shown = null; cache.clear() }
            .create()
        // "Add pages" (left button) keeps the pages and the typed name, then scans / picks more.
        if (images.size < MAX_PAGES) {
            dialog.setButton(AlertDialog.BUTTON_NEUTRAL, activity.getString(R.string.add_pages)) { _, _ ->
                pendingName = nameField.text.toString().trim().ifEmpty { defaultName }
                chooseSource()
            }
        }
        dialog.show()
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
