package com.sithpong.pdfreader.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thin wrapper around the built-in Android [PdfRenderer].
 *
 * PdfRenderer is not thread safe and can only have one page open at a time,
 * so every call that touches it runs on one dedicated background thread.
 */
class PdfEngine(context: Context) {

    sealed class OpenResult {
        data class Success(val pageCount: Int) : OpenResult()
        data class NeedsPassword(val wrongPassword: Boolean) : OpenResult()
        data object PasswordUnsupported : OpenResult()
        data class Failed(val error: Throwable) : OpenResult()
    }

    /** Work order on the render thread: visible pages first, then search, then thumbnails. */
    enum class Priority { HIGH, SEARCH, THUMB }

    private class Job(val priority: Int, val seq: Long, val body: Runnable) : Runnable, Comparable<Job> {
        override fun run() = body.run()
        override fun compareTo(other: Job): Int =
            if (priority != other.priority) priority.compareTo(other.priority) else seq.compareTo(other.seq)
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val seq = AtomicLong()
    private val executor: ExecutorService = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, PriorityBlockingQueue<Runnable>(),
    ) { r -> Thread(r, "pdf-render").apply { priority = Thread.NORM_PRIORITY - 1 } }

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private val closed = AtomicBoolean(false)
    /** Private copy of a non-seekable document; one per engine, deleted on close. */
    private var cacheCopy: File? = null

    /** Page sizes in PDF points. Written once on the render thread before [OpenResult.Success]. */
    @Volatile var pageWidths = FloatArray(0); private set
    @Volatile var pageHeights = FloatArray(0); private set
    val pageCount get() = pageWidths.size

    fun open(uri: Uri, password: String?, callback: (OpenResult) -> Unit) {
        submit {
            val result = try {
                openInternal(uri, password)
            } catch (t: Throwable) {
                OpenResult.Failed(t)
            }
            main.post { if (!closed.get()) callback(result) }
        }
    }

    private fun openInternal(uri: Uri, password: String?): OpenResult {
        closeRenderer(deleteCopy = false)
        // Already copied (e.g. password retry): use the copy directly.
        cacheCopy?.let { return tryOpen(ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY), password) }
        val first = try {
            tryOpen(openFd(uri), password)
        } catch (t: Throwable) {
            OpenResult.Failed(t)
        }
        if (first !is OpenResult.Failed || uri.scheme == "file") return first
        // Some apps (Telegram, Gmail, …) hand out non-seekable streams. Copy to cache and retry.
        val copy = copyToCache(uri)
        return tryOpen(ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY), password)
    }

    private fun openFd(uri: Uri): ParcelFileDescriptor =
        if (uri.scheme == "file") {
            ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
        } else {
            appContext.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Cannot open $uri")
        }

    private fun tryOpen(fd: ParcelFileDescriptor, password: String?): OpenResult {
        var r: PdfRenderer? = null
        try {
            r = if (Build.VERSION.SDK_INT >= 35 && password != null) {
                openWithPassword(fd, password)
            } else {
                PdfRenderer(fd)
            }
            val n = r.pageCount
            if (n <= 0) throw IllegalStateException("PDF has no pages")
            val w = FloatArray(n)
            val h = FloatArray(n)
            for (i in 0 until n) {
                r.openPage(i).use { p ->
                    w[i] = p.width.toFloat().coerceAtLeast(1f)
                    h[i] = p.height.toFloat().coerceAtLeast(1f)
                }
            }
            pfd = fd
            renderer = r
            pageWidths = w
            pageHeights = h
            return OpenResult.Success(n)
        } catch (e: SecurityException) {
            try { r?.close() } catch (_: Throwable) {}
            fd.closeQuietly()
            return if (Build.VERSION.SDK_INT >= 35) OpenResult.NeedsPassword(password != null)
            else OpenResult.PasswordUnsupported
        } catch (t: Throwable) {
            try { r?.close() } catch (_: Throwable) {}
            fd.closeQuietly()
            return OpenResult.Failed(t)
        }
    }

    @RequiresApi(35)
    private fun openWithPassword(fd: ParcelFileDescriptor, password: String): PdfRenderer =
        PdfRenderer(fd, LoadParams.Builder().setPassword(password).build())

    private fun copyToCache(uri: Uri): File {
        val out = File.createTempFile("opened-", ".pdf", appContext.cacheDir)
        try {
            val input = appContext.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot read $uri")
            input.use { inp -> out.outputStream().use { inp.copyTo(it, 256 * 1024) } }
        } catch (t: Throwable) {
            out.delete()
            throw t
        }
        cacheCopy = out
        return out
    }

    /** Runs [task] on the render thread, by [priority] then FIFO. Silently ignored after [close]. */
    fun submit(priority: Priority = Priority.HIGH, task: Runnable) {
        if (closed.get()) return
        try {
            executor.execute(Job(priority.ordinal, seq.incrementAndGet(), Runnable { if (!closed.get()) task.run() }))
        } catch (_: RejectedExecutionException) {
            // Engine was closed concurrently; nothing to do.
        }
    }

    /** Render a whole page into a [width]x[height] bitmap. Render thread only. */
    fun renderPage(index: Int, width: Int, height: Int): Bitmap? {
        val r = renderer ?: return null
        val bmp = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        r.openPage(index).use { it.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
        return bmp
    }

    /**
     * Render only part of a page, as if the page were [pageW]x[pageH] pixels big,
     * starting at ([left],[top]) of that big page. Used for sharp zoomed views. Render thread only.
     */
    fun renderRegion(index: Int, pageW: Float, pageH: Float, left: Float, top: Float, outW: Int, outH: Int): Bitmap? {
        val r = renderer ?: return null
        if (outW <= 0 || outH <= 0) return null
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val m = Matrix()
        m.setScale(pageW / pageWidths[index], pageH / pageHeights[index])
        m.postTranslate(-left, -top)
        r.openPage(index).use { it.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
        return bmp
    }

    /** Text search on one page. Returns match rectangles in PDF points. Render thread only. */
    @RequiresApi(35)
    fun searchPage(index: Int, query: String): List<RectF> {
        val r = renderer ?: return emptyList()
        return r.openPage(index).use { page ->
            page.searchText(query).flatMap { it.bounds }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            // Highest priority (-1) so it runs before any queued work, which is skipped anyway.
            executor.execute(Job(-1, seq.incrementAndGet(), Runnable { closeRenderer(deleteCopy = true) }))
        } catch (_: RejectedExecutionException) {
        }
        executor.shutdown()
    }

    private fun closeRenderer(deleteCopy: Boolean) {
        try { renderer?.close() } catch (_: Throwable) {}
        pfd.closeQuietly()
        renderer = null
        pfd = null
        if (deleteCopy) {
            cacheCopy?.delete()
            cacheCopy = null
        }
    }

    private fun ParcelFileDescriptor?.closeQuietly() {
        try { this?.close() } catch (_: Throwable) {}
    }

    companion object {
        val searchSupported: Boolean get() = Build.VERSION.SDK_INT >= 35
    }
}
