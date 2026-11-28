package com.sithpong.pdfreader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sithpong.pdfreader.data.DocKind
import com.sithpong.pdfreader.data.Library
import com.sithpong.pdfreader.data.PdfScanner
import com.sithpong.pdfreader.scan.ScanController
import com.sithpong.pdfreader.update.UpdateUi
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var library: Library
    private lateinit var updateUi: UpdateUi
    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var grant: Button
    private lateinit var loading: ProgressBar
    private lateinit var tabs: List<TextView>

    private var tab = TAB_RECENT
    private var allPdfs: List<PdfScanner.PdfFile>? = null
    private var scanning = false

    private val adapter = PdfListAdapter(::open, ::onLongPress)
    private lateinit var scanController: ScanController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        library = Library(this)
        updateUi = UpdateUi(this, library)

        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        emptyText = findViewById(R.id.emptyText)
        grant = findViewById(R.id.grant)
        loading = findViewById(R.id.loading)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.setHasFixedSize(true)

        tabs = listOf(findViewById(R.id.tabRecent), findViewById(R.id.tabAll), findViewById(R.id.tabBookmarks))
        tabs.forEachIndexed { i, t -> t.setOnClickListener { selectTab(i) } }
        tab = savedInstanceState?.getInt("tab") ?: TAB_RECENT

        findViewById<View>(R.id.openButton).setOnClickListener { pickFile() }
        scanController = ScanController(this) { uri, name, pages ->
            library.touch(uri.toString(), name, 0, pages)
            allPdfs = null // rescan so the new file shows up in "All files"
            Sharing.open(this, uri.toString(), name, DocKind.PDF, 0)
        }
        findViewById<View>(R.id.scanButton).setOnClickListener { scanController.showChooser() }
        findViewById<ImageButton>(R.id.menu).setOnClickListener { showMenu(it) }
        grant.setOnClickListener { requestStorageAccess() }

        applyInsets()
    }

    override fun onResume() {
        super.onResume()
        selectTab(tab)
        updateUi.onResume()
        updateUi.autoCheck()
    }

    override fun onPause() {
        super.onPause()
        updateUi.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        updateUi.onDestroy()
        scanController.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab)
    }

    private fun applyInsets() {
        val content = findViewById<View>(R.id.content)
        val openButton = findViewById<View>(R.id.fabRow)
        val margin = (20 * resources.displayMetrics.density).toInt()
        val listBottom = list.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            content.updatePadding(top = bars.top, left = bars.left, right = bars.right)
            list.updatePadding(bottom = listBottom + bars.bottom)
            openButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = margin + bars.bottom
                rightMargin = margin + bars.right
            }
            insets
        }
    }

    // ------------------------------------------------------------------ tabs

    private fun selectTab(i: Int) {
        tab = i
        tabs.forEachIndexed { index, t ->
            val selected = index == i
            t.setBackgroundResource(if (selected) R.drawable.bg_tab_selected else 0)
            t.setTextColor(getColor(if (selected) R.color.text else R.color.text_secondary))
            t.paint.isFakeBoldText = selected
            t.invalidate()
        }
        grant.visibility = View.GONE
        loading.visibility = View.GONE
        when (i) {
            TAB_RECENT -> showItems(recentItems(), getString(R.string.empty_recent))
            TAB_BOOKMARKS -> showItems(bookmarkItems(), getString(R.string.empty_bookmarks))
            TAB_ALL -> showAllPdfs()
        }
    }

    private fun showItems(items: List<PdfListAdapter.Item>, emptyMessage: String) {
        adapter.items = items
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        emptyText.text = emptyMessage
    }

    private fun recentItems() = library.recents().map {
        val pages = if (it.pageCount > 0) "Page ${it.page + 1} of ${it.pageCount}" else ""
        val now = System.currentTimeMillis()
        val time = if (now - it.time < DateUtils.MINUTE_IN_MILLIS) getString(R.string.just_now)
        else DateUtils.getRelativeTimeSpanString(it.time, now, DateUtils.MINUTE_IN_MILLIS)
        PdfListAdapter.Item(
            "r:" + it.uri, it.name, listOf(pages, time).filter { s -> s.isNotEmpty() }.joinToString(" · "),
            it.uri, it.page, kind = it.kind,
        )
    }

    private fun bookmarkItems() = library.bookmarks().map {
        PdfListAdapter.Item("b:${it.uri}#${it.page}", it.name, "Page ${it.page + 1}", it.uri, it.page, bookmark = true, payload = it)
    }

    private fun showAllPdfs() {
        if (!PdfScanner.hasAccess(this)) {
            showItems(emptyList(), getString(R.string.need_storage_msg))
            grant.visibility = View.VISIBLE
            return
        }
        val cached = allPdfs
        if (cached != null) {
            showItems(pdfItems(cached), getString(R.string.empty_all))
        } else {
            // First scan still running (or about to start): clear the old tab's list and show progress.
            adapter.items = emptyList()
            empty.visibility = View.GONE
            loading.visibility = View.VISIBLE
        }
        if (scanning) return
        scanning = true
        thread(name = "pdf-scan") {
            val found = runCatching { PdfScanner.scan(this) }.getOrDefault(emptyList())
            runOnUiThread {
                scanning = false
                allPdfs = found
                if (tab == TAB_ALL && !isDestroyed) {
                    loading.visibility = View.GONE
                    showItems(pdfItems(found), getString(R.string.empty_all))
                }
            }
        }
    }

    private fun pdfItems(files: List<PdfScanner.PdfFile>) = files.map {
        val info = listOf(
            it.folder,
            Formatter.formatShortFileSize(this, it.size),
            DateUtils.formatDateTime(this, it.modified, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH),
        ).filter { s -> s.isNotEmpty() }.joinToString(" · ")
        PdfListAdapter.Item("a:" + it.uri, it.name, info, it.uri, -1, kind = it.kind)
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) selectTab(TAB_ALL)
    }

    // ------------------------------------------------------------------ actions

    private fun open(item: PdfListAdapter.Item) {
        Sharing.open(this, item.uri, item.title, item.kind, item.page)
    }

    private fun onLongPress(item: PdfListAdapter.Item) {
        if (tab == TAB_ALL) return
        val removeLabel = if (tab == TAB_RECENT) getString(R.string.remove_from_recent) else getString(R.string.remove_bookmark)
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(arrayOf(getString(R.string.rename), removeLabel)) { _, which ->
                when (which) {
                    0 -> showRenameDialog(this, item.title) { newName ->
                        library.rename(item.uri, newName); selectTab(tab)
                    }
                    1 -> if (tab == TAB_RECENT) {
                        library.removeRecent(item.uri); selectTab(tab)
                    } else {
                        (item.payload as? Library.Bookmark)?.let { library.removeBookmark(it) }; selectTab(tab)
                    }
                }
            }
            .show()
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, DocKind.PICKER_MIMES)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (scanController.onActivityResult(requestCode, resultCode, data)) return
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        val name = queryName(uri)
        val kind = DocKind.fromMime(runCatching { contentResolver.getType(uri) }.getOrNull())
            ?: DocKind.fromName(name) ?: DocKind.PDF
        Sharing.open(this, uri.toString(), name, kind)
    }

    private fun queryName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 4, 0, R.string.ai_settings)
        popup.menu.add(0, 1, 0, R.string.check_updates)
        popup.menu.add(0, 2, 1, R.string.auto_check).apply {
            isCheckable = true
            isChecked = library.autoCheckUpdates
        }
        popup.menu.add(0, 3, 2, getString(R.string.version_label, BuildConfig.VERSION_NAME)).isEnabled = false
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> updateUi.check(userInitiated = true)
                2 -> library.autoCheckUpdates = !library.autoCheckUpdates
                4 -> com.sithpong.pdfreader.ai.AiSettingsActivity.open(this)
            }
            true
        }
        popup.show()
    }

    companion object {
        private const val TAB_RECENT = 0
        private const val TAB_ALL = 1
        private const val TAB_BOOKMARKS = 2
        private const val REQ_PICK = 10
        private const val REQ_STORAGE = 11
    }
}
