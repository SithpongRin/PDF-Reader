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
import java.util.concurrent.Executors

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

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pdf-render").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    @Volatile private var closed = false

    /** Page sizes in PDF points. Written once on the render thread before [OpenResult.Success]. */
    @Volatile var pageWidths = FloatArray(0); private set
    @Volatile var pageHeights = FloatArray(0); private set
    val pageCount get() = pageWidths.size

    fun open(uri: Uri, password: String?, callback: (OpenResult) -> Unit) {
        executor.execute {
            val result = try {
                openInternal(uri, password)
            } catch (t: Throwable) {
                OpenResult.Failed(t)
            }
            main.post { if (!closed) callback(result) }
        }
    }

    private fun openInternal(uri: Uri, password: String?): OpenResult {
        closeRenderer()
        val first = tryOpen(openFd(uri), password)
        if (first !is OpenResult.Failed) return first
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
        try {
            val r = if (Build.VERSION.SDK_INT >= 35 && password != null) {
                openWithPassword(fd, password)
            } else {
                PdfRenderer(fd)
            }
            val n = r.pageCount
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
            fd.closeQuietly()
            return if (Build.VERSION.SDK_INT >= 35) OpenResult.NeedsPassword(password != null)
            else OpenResult.PasswordUnsupported
        } catch (t: Throwable) {
            fd.closeQuietly()
            return OpenResult.Failed(t)
        }
    }

    @RequiresApi(35)
    private fun openWithPassword(fd: ParcelFileDescriptor, password: String): PdfRenderer =
        PdfRenderer(fd, LoadParams.Builder().setPassword(password).build())

    private fun copyToCache(uri: Uri): File {
        val out = File(appContext.cacheDir, "opened.pdf")
        appContext.contentResolver.openInputStream(uri)!!.use { input ->
            out.outputStream().use { input.copyTo(it, 256 * 1024) }
        }
        return out
    }

    /** Runs [task] on the render thread (FIFO). */
    fun submit(task: Runnable) {
        if (!closed) executor.execute { if (!closed) task.run() }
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
        closed = true
        executor.execute { closeRenderer() }
        executor.shutdown()
    }

    private fun closeRenderer() {
        try { renderer?.close() } catch (_: Throwable) {}
        pfd.closeQuietly()
        renderer = null
        pfd = null
    }

    private fun ParcelFileDescriptor?.closeQuietly() {
        try { this?.close() } catch (_: Throwable) {}
    }

    companion object {
        val searchSupported: Boolean get() = Build.VERSION.SDK_INT >= 35
    }
}
