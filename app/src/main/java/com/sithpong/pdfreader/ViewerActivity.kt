package com.sithpong.pdfreader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import com.sithpong.pdfreader.data.DocStore
import com.sithpong.pdfreader.data.Library
import com.sithpong.pdfreader.data.PdfTitle
import kotlin.concurrent.thread
import com.sithpong.pdfreader.pdf.DocumentView
import com.sithpong.pdfreader.pdf.PdfEngine
import java.io.File

class ViewerActivity : Activity(), DocumentView.Listener {

    private lateinit var library: Library
    private lateinit var engine: PdfEngine
    private lateinit var doc: DocumentView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var toolbarRow: View
    private lateinit var searchRow: View
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView
    private lateinit var pageLabel: TextView
    private lateinit var pageBadge: TextView
    private lateinit var thumbs: ThumbnailAdapter
    private lateinit var bookmarkButton: ImageButton
    private lateinit var insetsController: WindowInsetsControllerCompat

    private var uri: Uri? = null
    private var uriKey = ""
    private var name = "PDF"
    private var opened = false
    private var barsVisible = true
    private var bookmarks = emptySet<Int>()

    // search state
    @Volatile private var searchToken = 0
    private val matchList = ArrayList<Pair<Int, RectF>>()
    private val matchMap = HashMap<Int, List<RectF>>()
    private var matchIndex = -1
    private var searchDone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_viewer)
        library = Library(this)
        engine = PdfEngine(this)

        doc = findViewById(R.id.doc)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        toolbarRow = findViewById(R.id.toolbarRow)
        searchRow = findViewById(R.id.searchRow)
        searchInput = findViewById(R.id.searchInput)
        searchCount = findViewById(R.id.searchCount)
        pageLabel = findViewById(R.id.pageLabel)
        pageBadge = findViewById(R.id.pageBadge)
        bookmarkButton = findViewById(R.id.bookmark)
        insetsController = WindowInsetsControllerCompat(window, doc).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        doc.listener = this
        doc.horizontal = library.horizontalMode
        doc.nightMode = library.nightMode

        setupBars()
        applyInsets()
        val padListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            doc.setContentPadding(topBar.height, bottomBar.height)
            // After rotation the bars change height: keep hidden bars fully off screen.
            if (!barsVisible) {
                topBar.translationY = -topBar.height.toFloat()
                bottomBar.translationY = bottomBar.height.toFloat()
            }
        }
        topBar.addOnLayoutChangeListener(padListener)
        bottomBar.addOnLayoutChangeListener(padListener)

        val target = resolveUri(intent)
        if (target == null) {
            fail()
            return
        }
        prepareAndOpen(target)
    }

    /**
     * Files sent by other apps (Telegram…) can only be read once, so we keep a private copy
     * that can be reopened from Recent. Also find a readable name for files called "5_6078….pdf".
     */
    private fun prepareAndOpen(target: Uri) {
        findViewById<View>(R.id.loading).visibility = View.VISIBLE
        val fromOtherApp = intent.getStringExtra(EXTRA_URI) == null
        val givenName = intent.getStringExtra(EXTRA_NAME) ?: intent.getStringExtra(Intent.EXTRA_TITLE)
        val ctx = applicationContext
        thread(name = "prepare-doc") {
            var u = target
            var file: File? = if (target.scheme == "file") target.path?.let { File(it) } else null
            val rawName = givenName ?: queryName(target)
            if (fromOtherApp && target.scheme == "content" &&
                !DocStore.isStable(ctx, target) && !DocStore.tryPersist(ctx, target)
            ) {
                runCatching { DocStore.import(ctx, target, rawName) }.onSuccess {
                    file = it
                    u = Uri.fromFile(it)
                }
            }
            val saved = library.nameFor(u.toString())
            var title = saved ?: rawName
            val f = file
            if (saved == null && f != null && (title == null || PdfTitle.looksMeaningless(title))) {
                PdfTitle.read(f)?.let { title = it }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                uri = u
                uriKey = u.toString()
                name = title ?: "PDF"
                findViewById<TextView>(R.id.title).text = name
                openDocument(null)
            }
        }
    }

    private fun resolveUri(i: Intent): Uri? {
        i.getStringExtra(EXTRA_URI)?.let { return Uri.parse(it) }
        if (i.action == Intent.ACTION_SEND) {
            return IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
        }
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

    private fun openDocument(password: String?) {
        val u = uri ?: return
        findViewById<View>(R.id.loading).visibility = View.VISIBLE
        engine.open(u, password) { result ->
            if (isFinishing || isDestroyed) return@open
            findViewById<View>(R.id.loading).visibility = View.GONE
            when (result) {
                is PdfEngine.OpenResult.Success -> onOpened(result.pageCount)
                is PdfEngine.OpenResult.NeedsPassword -> askPassword(result.wrongPassword)
                PdfEngine.OpenResult.PasswordUnsupported -> {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.password_title)
                        .setMessage(R.string.password_needs_android15)
                        .setPositiveButton(R.string.ok) { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                        .show()
                }
                is PdfEngine.OpenResult.Failed -> fail()
            }
        }
    }

    private fun onOpened(pageCount: Int) {
        opened = true
        bookmarks = library.bookmarkedPages(uriKey)
        val requested = intent.getIntExtra(EXTRA_PAGE, -1)
        val start = if (requested >= 0) requested else library.lastPage(uriKey)
        thumbs.setPageCount(pageCount)
        doc.setDocument(engine, start)
        onPageChanged(doc.currentPage, pageCount)
        library.touch(uriKey, name, doc.currentPage, pageCount)
    }

    private fun askPassword(wrong: Boolean) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.password_hint)
        }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.password_title)
            .setMessage(if (wrong) getString(R.string.password_wrong) else null)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ -> openDocument(input.text.toString()) }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
        input.requestFocus()
    }

    private fun fail() {
        // The file was moved/deleted or the other app's permission expired.
        if (uriKey.isNotEmpty()) library.removeRecent(uriKey)
        Toast.makeText(this, R.string.cannot_open, Toast.LENGTH_LONG).show()
        finish()
    }

    // ------------------------------------------------------------------ bars

    private fun setupBars() {
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.search).setOnClickListener { openSearch() }
        findViewById<View>(R.id.more).setOnClickListener { showMoreMenu(it) }
        findViewById<View>(R.id.closeSearch).setOnClickListener { closeSearch() }
        findViewById<View>(R.id.prevMatch).setOnClickListener { stepMatch(-1) }
        findViewById<View>(R.id.nextMatch).setOnClickListener { stepMatch(1) }
        bookmarkButton.setOnClickListener { toggleBookmark() }
        findViewById<TextView>(R.id.title).setOnClickListener {
            if (!opened) return@setOnClickListener
            showRenameDialog(this, name) { newName ->
                name = newName
                findViewById<TextView>(R.id.title).text = newName
                library.touch(uriKey, newName, doc.currentPage, doc.pageCount)
                library.rename(uriKey, newName)
            }
        }
        pageLabel.setOnClickListener { askGoToPage() }

        searchInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                startSearch(searchInput.text.toString().trim())
                hideKeyboard()
                true
            } else false
        }

        thumbs = ThumbnailAdapter(engine, findViewById(R.id.thumbs)) { page -> doc.goToPage(page) }
        thumbs.nightMode = library.nightMode
    }

    private fun applyInsets() {
        val badgeMargin = (28 * resources.displayMetrics.density).toInt()
        val barPadLeft = bottomBar.paddingLeft
        val barPadRight = bottomBar.paddingRight
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBar.updatePadding(top = bars.top, left = bars.left, right = bars.right)
            bottomBar.updatePadding(bottom = bars.bottom, left = barPadLeft + bars.left, right = barPadRight + bars.right)
            (pageBadge.layoutParams as FrameLayout.LayoutParams).bottomMargin = badgeMargin + bars.bottom
            pageBadge.requestLayout()
            insets
        }
    }

    override fun onSingleTap() {
        if (searchRow.visibility == View.VISIBLE) {
            hideKeyboard()
            return
        }
        setBarsVisible(!barsVisible)
    }

    private fun setBarsVisible(visible: Boolean) {
        barsVisible = visible
        topBar.animate().translationY(if (visible) 0f else -topBar.height.toFloat()).setDuration(180).start()
        bottomBar.animate().translationY(if (visible) 0f else bottomBar.height.toFloat()).setDuration(180).start()
        if (visible) insetsController.show(WindowInsetsCompat.Type.systemBars())
        else insetsController.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onPageChanged(page: Int, pageCount: Int) {
        pageLabel.text = "${page + 1} / $pageCount"
        thumbs.setCurrent(page)
        bookmarkButton.setImageResource(if (page in bookmarks) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border)
        if (!barsVisible) showBadge(page)
    }

    private fun showBadge(page: Int) {
        pageBadge.text = "${page + 1} / ${doc.pageCount}"
        pageBadge.animate().cancel()
        pageBadge.alpha = 1f
        pageBadge.animate().alpha(0f).setStartDelay(1200).setDuration(400).start()
    }

    // ------------------------------------------------------------------ menu actions

    private fun showMoreMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, R.string.night_mode).apply { isCheckable = true; isChecked = doc.nightMode }
        popup.menu.add(0, 2, 1, R.string.mode_horizontal).apply { isCheckable = true; isChecked = doc.horizontal }
        popup.menu.add(0, 3, 2, R.string.go_to_page)
        popup.menu.add(0, 4, 3, R.string.share)
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> {
                    doc.nightMode = !doc.nightMode
                    thumbs.nightMode = doc.nightMode
                    library.nightMode = doc.nightMode
                }
                2 -> {
                    doc.horizontal = !doc.horizontal
                    library.horizontalMode = doc.horizontal
                }
                3 -> askGoToPage()
                4 -> share()
            }
            true
        }
        popup.show()
    }

    private fun askGoToPage() {
        if (!opened) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 – ${doc.pageCount}"
        }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.go_to_page)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                input.text.toString().toIntOrNull()?.let { doc.goToPage(it - 1) }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    private fun toggleBookmark() {
        if (!opened) return
        val page = doc.currentPage
        val added = library.toggleBookmark(uriKey, name, page)
        bookmarks = library.bookmarkedPages(uriKey)
        onPageChanged(page, doc.pageCount)
        Toast.makeText(this, if (added) R.string.bookmark_added else R.string.bookmark_removed, Toast.LENGTH_SHORT).show()
    }

    private fun share() {
        val u = uri ?: return
        if (u.scheme == "file") {
            Toast.makeText(this, "Open this file from “Open PDF” to share it.", Toast.LENGTH_SHORT).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, u)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    // ------------------------------------------------------------------ search

    private fun openSearch() {
        if (!PdfEngine.searchSupported) {
            Toast.makeText(this, R.string.search_needs_android15, Toast.LENGTH_LONG).show()
            return
        }
        if (!opened) return
        toolbarRow.visibility = View.GONE
        searchRow.visibility = View.VISIBLE
        searchInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeSearch() {
        searchToken++
        hideKeyboard()
        searchRow.visibility = View.GONE
        toolbarRow.visibility = View.VISIBLE
        searchInput.setText("")
        searchCount.text = ""
        matchList.clear()
        matchMap.clear()
        doc.clearSearch()
    }

    private fun startSearch(query: String) {
        if (query.isEmpty() || Build.VERSION.SDK_INT < 35) return
        val token = ++searchToken
        matchList.clear()
        matchMap.clear()
        matchIndex = -1
        searchDone = false
        doc.clearSearch()
        searchCount.text = "…"
        val count = doc.pageCount
        searchPageAsync(token, query, 0, count)
    }

    /** Searches one page at a time so page rendering can run in between. */
    private fun searchPageAsync(token: Int, query: String, page: Int, count: Int) {
        if (Build.VERSION.SDK_INT < 35) return
        engine.submit(PdfEngine.Priority.SEARCH) {
            if (token != searchToken) return@submit
            val rects = try { engine.searchPage(page, query) } catch (_: Throwable) { emptyList() }
            runOnUiThread {
                if (token != searchToken) return@runOnUiThread
                if (rects.isNotEmpty()) {
                    val sorted = rects.sortedWith(compareBy({ it.top }, { it.left }))
                    matchMap[page] = sorted
                    sorted.forEach { matchList.add(page to it) }
                    doc.setSearchMatches(HashMap(matchMap))
                    if (matchIndex < 0) {
                        matchIndex = 0
                        doc.showMatch(page, sorted[0])
                    }
                }
                searchDone = page >= count - 1
                updateSearchCount()
            }
            if (page + 1 < count) searchPageAsync(token, query, page + 1, count)
        }
    }

    private fun updateSearchCount() {
        searchCount.text = when {
            matchList.isEmpty() && searchDone -> getString(R.string.no_matches)
            matchList.isEmpty() -> "…"
            else -> "${matchIndex + 1}/${matchList.size}" + if (searchDone) "" else "+"
        }
    }

    private fun stepMatch(delta: Int) {
        if (matchList.isEmpty()) return
        matchIndex = (matchIndex + delta + matchList.size) % matchList.size
        val (page, rect) = matchList[matchIndex]
        doc.showMatch(page, rect)
        updateSearchCount()
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    // ------------------------------------------------------------------ lifecycle

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (searchRow.visibility == View.VISIBLE) closeSearch()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        if (opened) library.touch(uriKey, name, doc.currentPage, doc.pageCount)
    }

    override fun onDestroy() {
        super.onDestroy()
        searchToken++
        doc.release()
        if (::thumbs.isInitialized) thumbs.release()
        engine.close()
    }

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_NAME = "name"
        const val EXTRA_PAGE = "page"
    }
}
