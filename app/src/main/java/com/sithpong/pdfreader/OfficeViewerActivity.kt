package com.sithpong.pdfreader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.sithpong.pdfreader.data.DocKind
import com.sithpong.pdfreader.data.DocStore
import com.sithpong.pdfreader.data.Library
import com.sithpong.pdfreader.office.DocxToHtml
import com.sithpong.pdfreader.office.OfficeHtml
import com.sithpong.pdfreader.office.XlsxToHtml
import java.io.File
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/** Shows Word (.docx) and Excel (.xlsx) files by converting them to HTML. */
class OfficeViewerActivity : Activity() {

    private lateinit var library: Library
    private lateinit var web: WebView
    private var uri: Uri? = null
    private var name = ""
    private var kind = DocKind.WORD

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_office)
        library = Library(this)
        web = findViewById(R.id.web)
        setupWebView()

        val topBar = findViewById<View>(R.id.topBar)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topBar.updatePadding(top = bars.top, left = bars.left, right = bars.right)
            v.updatePadding(bottom = bars.bottom)
            insets
        }
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.share).setOnClickListener { uri?.let { Sharing.share(this, it, kind) } }
        findViewById<View>(R.id.ai).setOnClickListener { askAi() }

        val target = resolveUri(intent) ?: return fail()
        val givenName = intent.getStringExtra(EXTRA_NAME)
        val ctx = applicationContext
        val fromOtherApp = intent.getStringExtra(EXTRA_URI) == null
        val mime = intent.type ?: runCatching { contentResolver.getType(target) }.getOrNull()

        thread(name = "office-open") {
            val rawName = givenName ?: queryName(target) ?: "Document"
            val detected = intent.getStringExtra(EXTRA_KIND)?.let { DocKind.fromKey(it) }
                ?: DocKind.fromMime(mime) ?: DocKind.fromName(rawName) ?: DocKind.WORD
            if (detected == DocKind.OLD_OFFICE) {
                runOnUiThread { showOldFormatMessage() }
                return@thread
            }
            var u = target
            if (fromOtherApp && target.scheme == "content" &&
                !DocStore.isStable(ctx, target) && !DocStore.tryPersist(ctx, target)
            ) {
                runCatching { DocStore.import(ctx, target, rawName, detected.ext) }.onSuccess { u = Uri.fromFile(it) }
            }
            val saved = library.nameFor(u.toString())
            val result = runCatching { convert(u, detected) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                uri = u
                kind = detected
                name = saved ?: rawName
                findViewById<TextView>(R.id.title).text = name
                result.onSuccess { r ->
                    html = r.html
                    findViewById<View>(R.id.loading).visibility = View.GONE
                    web.visibility = View.VISIBLE
                    web.loadDataWithBaseURL(null, r.html, "text/html", "utf-8", null)
                    if (r.truncated) Toast.makeText(this, R.string.doc_truncated, Toast.LENGTH_LONG).show()
                    library.touch(u.toString(), name, 0, 0, detected)
                }.onFailure {
                    if (u.toString().isNotEmpty()) library.removeRecent(u.toString())
                    fail()
                }
            }
        }
    }

    /** Converted page, kept so the AI can read the document's text. */
    private var html: String? = null

    /** Gemini can't read .docx/.xlsx files, so it gets the document's text (tables as tab-separated rows). */
    private fun askAi() {
        val page = html ?: return
        val u = uri ?: return
        val docName = name
        thread(name = "ai-text") {
            val file = runCatching {
                val dir = File(cacheDir, "ai_text").apply { mkdirs() }
                File(dir, com.sithpong.pdfreader.ai.GeminiClient.sha1(u.toString()) + ".txt").apply {
                    writeText(OfficeHtml.toPlainText(page))
                }
            }.getOrNull()
            runOnUiThread {
                if (file == null || isDestroyed) return@runOnUiThread
                com.sithpong.pdfreader.ai.AiActivity.openText(this, u.toString(), docName, file.path)
            }
        }
    }

    private fun setupWebView() {
        web.settings.apply {
            javaScriptEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true      // everything (incl. images) is inside the page
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            textZoom = 100
        }
        web.setBackgroundColor(0)
        // Allow only jumps inside the page (sheet links "#s1"); block any other navigation.
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                return !(url.startsWith("about:blank#") || url.startsWith("data:") && url.contains('#'))
            }
        }
    }

    /** Blocking: unzip and convert. Content Uris are copied to a temp file first (ZipFile needs a file). */
    private fun convert(u: Uri, kind: DocKind): OfficeHtml.Result {
        var temp: File? = null
        try {
            val file = if (u.scheme == "file") File(u.path!!) else {
                val t = File.createTempFile("office-", ".zip", cacheDir)
                temp = t
                val input = contentResolver.openInputStream(u) ?: throw java.io.IOException("Cannot read file")
                input.use { inp -> t.outputStream().use { inp.copyTo(it) } }
                t
            }
            return ZipFile(file).use { zip ->
                if (kind == DocKind.EXCEL) XlsxToHtml.convert(zip) else DocxToHtml.convert(zip)
            }
        } finally {
            temp?.delete()
        }
    }

    private fun resolveUri(i: Intent): Uri? {
        i.getStringExtra(EXTRA_URI)?.let { return Uri.parse(it) }
        if (i.action == Intent.ACTION_SEND) return IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
        return i.data
    }

    private fun queryName(u: Uri): String? {
        if (u.scheme == "file") return u.path?.let { File(it).name }
        return try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showOldFormatMessage() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setMessage(R.string.unsupported_old_office)
            .setPositiveButton(R.string.ok) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun fail() {
        Toast.makeText(this, R.string.cannot_open, Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_NAME = "name"
        const val EXTRA_KIND = "kind"
    }
}
