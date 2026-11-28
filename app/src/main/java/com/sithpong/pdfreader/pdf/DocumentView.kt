package com.sithpong.pdfreader.pdf

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Draws a PDF document and handles scrolling, flinging, pinch zoom and double-tap zoom.
 *
 * Two layers are drawn:
 *  1. a "base" bitmap per page, rendered at fit size and kept in an LRU cache;
 *  2. a "detail" bitmap per visible page, rendered at the current zoom for only the
 *     part that is on screen, so text stays sharp at any zoom level with little memory.
 *
 * Coordinates: "doc" space is pixels at zoom 1. Screen = doc * scale - (sx, sy).
 */
class DocumentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onPageChanged(page: Int, pageCount: Int)
        fun onSingleTap()
    }

    var listener: Listener? = null

    private var engine: PdfEngine? = null
    private var pageW = FloatArray(0)
    private var pageH = FloatArray(0)
    val pageCount get() = pageW.size

    /** false = continuous vertical scroll, true = page by page (swipe left/right). */
    var horizontal = false
        set(value) {
            if (field == value) return
            val p = currentPage
            field = value
            relayout(p)
        }

    var nightMode = false
        set(value) {
            field = value
            bitmapPaint.colorFilter = if (value) invertFilter else null
            pagePaint.color = if (value) Color.BLACK else Color.WHITE
            // Keep the gaps between pages dark too, even in the light app theme.
            setBackgroundColor(if (value) NIGHT_BG else Color.TRANSPARENT)
            invalidate()
        }

    var currentPage = 0
        private set

    private val density = resources.displayMetrics.density
    private val gap = 8f * density
    private val minScale = 1f
    private val maxScale = 8f

    // ---- layout ----
    private var rects: Array<RectF> = emptyArray()
    private var docW = 0f
    private var docH = 0f
    @Volatile private var layoutGen = 0
    private var pendingPage = 0
    private val failedPages = HashSet<Int>()
    private var padTop = 0
    private var padBottom = 0

    // ---- viewport ----
    private var scale = 1f
    private var sx = 0f
    private var sy = 0f
    private var hPage = 0 // current page in horizontal mode
    private var edgePull = 0f

    // ---- bitmaps ----
    private val cache = object : LruCache<Int, Bitmap>(cacheBytes()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val pendingBase = HashSet<Int>()
    @Volatile private var wantedFirst = 0
    @Volatile private var wantedLast = -1

    private class Detail(val bitmap: Bitmap, val docRect: RectF)
    private val details = HashMap<Int, Detail>()
    @Volatile private var detailGen = 0

    // ---- search highlights (rects in PDF points) ----
    private var matches: Map<Int, List<RectF>> = emptyMap()
    private var activeMatchPage = -1
    private var activeMatchRect: RectF? = null

    // ---- paint ----
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val shadowPaint = Paint().apply { color = 0x22000000 }
    private val matchPaint = Paint().apply { color = 0x66FFD400 }
    private val activeMatchPaint = Paint().apply { color = 0x99FF7A00.toInt() }
    private val invertFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            )
        )
    )
    private val tmp = RectF()
    private val tmp2 = RectF()

    // ---- gestures ----
    private val scroller = OverScroller(context)
    private var flinging = false
    private var flungThisGesture = false
    private var scaledThisGesture = false
    private var animator: ValueAnimator? = null
    private val flingThreshold = 600f * density

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var lastFx = 0f
        private var lastFy = 0f

        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            stopMotion()
            edgePull = 0f
            // A page snap may have been interrupted: zoom into the page that is actually shown.
            if (horizontal && scale <= 1.01f && width > 0) {
                hPage = (sx / width).roundToInt().coerceIn(0, max(0, pageCount - 1))
            }
            lastFx = d.focusX
            lastFy = d.focusY
            scaledThisGesture = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val newScale = (scale * d.scaleFactor).coerceIn(minScale, maxScale)
            zoomTo(newScale, lastFx, lastFy, d.focusX, d.focusY)
            lastFx = d.focusX
            lastFy = d.focusY
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scheduleDetail()
        }
    }).apply { isQuickScaleEnabled = true }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaleDetector.isInProgress) return true
            panBy(dx, dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaledThisGesture) return false
            flungThisGesture = true
            fling(vx, vy)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            listener?.onSingleTap()
            return true
        }

        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            // Act on the second tap's UP so a double-tap-and-drag (quick zoom) still works.
            if (e.actionMasked == MotionEvent.ACTION_UP && !scaledThisGesture) {
                val target = if (scale > 1.3f) 1f else 2.5f
                animateZoom(target, e.x, e.y)
            }
            return true
        }
    })

    init {
        isFocusable = true
    }

    // =====================================================================
    // Public API
    // =====================================================================

    fun setDocument(engine: PdfEngine, startPage: Int) {
        this.engine = engine
        pageW = engine.pageWidths
        pageH = engine.pageHeights
        pendingPage = startPage.coerceIn(0, max(0, pageCount - 1))
        currentPage = pendingPage
        relayout(pendingPage)
    }

    fun goToPage(page: Int) {
        if (pageCount == 0) return
        val p = page.coerceIn(0, pageCount - 1)
        if (width == 0 || rects.isEmpty()) {
            pendingPage = p
            return
        }
        stopMotion()
        if (horizontal) {
            scale = 1f
            hPage = p
            sx = p * width.toFloat()
            sy = 0f
        } else {
            sy = rects[p].top * scale - gap - padTop
        }
        details.clear()
        clamp()
        afterViewportChange()
        scheduleDetail()
    }

    /** Extra space above the first page and below the last one (continuous mode), e.g. for toolbars. */
    fun setContentPadding(top: Int, bottom: Int) {
        if (top == padTop && bottom == padBottom) return
        padTop = top
        padBottom = bottom
        if (!horizontal) relayout(currentPage)
    }

    /** Search results: page -> match rects in PDF points. */
    fun setSearchMatches(m: Map<Int, List<RectF>>) {
        matches = m
        invalidate()
    }

    fun clearSearch() {
        matches = emptyMap()
        activeMatchPage = -1
        activeMatchRect = null
        invalidate()
    }

    /** Highlight one match and scroll so it is visible. */
    fun showMatch(page: Int, rect: RectF) {
        activeMatchPage = page
        activeMatchRect = rect
        if (rects.isEmpty()) return
        if (horizontal) {
            if (page != hPage || scale > 1.01f) goToPage(page) else invalidate()
            return
        }
        stopMotion()
        val r = rects[page]
        val k = r.width() / pageW[page]
        val docTop = r.top + rect.top * k
        val docLeft = r.left + rect.left * k
        sy = docTop * scale - height / 3f
        if (scale > 1.01f) sx = docLeft * scale - width / 4f
        clamp()
        afterViewportChange()
        scheduleDetail()
    }

    fun release() {
        stopMotion()
        removeCallbacks(detailRunnable)
        engine = null
        cache.evictAll()
        details.clear()
    }

    // =====================================================================
    // Layout
    // =====================================================================

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        relayout(if (oldw == 0) pendingPage else currentPage)
    }

    private fun relayout(keepPage: Int) {
        if (width == 0 || height == 0 || pageCount == 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        layoutGen++
        cache.evictAll()
        pendingBase.clear()
        failedPages.clear()
        details.clear()
        stopMotion()
        scale = 1f
        rects = Array(pageCount) { RectF() }
        if (horizontal) {
            for (i in 0 until pageCount) {
                val fit = min(w / pageW[i], h / pageH[i])
                val pw = pageW[i] * fit
                val ph = pageH[i] * fit
                val left = i * w + (w - pw) / 2f
                val top = (h - ph) / 2f
                rects[i].set(left, top, left + pw, top + ph)
            }
            docW = pageCount * w
            docH = h
        } else {
            var y = gap + padTop
            for (i in 0 until pageCount) {
                val ph = w * pageH[i] / pageW[i]
                rects[i].set(0f, y, w, y + ph)
                y += ph + gap
            }
            docW = w
            docH = y + padBottom
        }
        goToPage(keepPage)
    }

    // =====================================================================
    // Viewport math
    // =====================================================================

    private fun xBounds(): Pair<Float, Float> {
        val w = width.toFloat()
        if (horizontal && scale > 1.01f) {
            val slot = w * scale
            val left = hPage * slot
            return left to (left + slot - w)
        }
        val cw = docW * scale
        if (cw <= w) {
            val c = (cw - w) / 2f
            return c to c
        }
        return 0f to (cw - w)
    }

    private fun yBounds(): Pair<Float, Float> {
        val h = height.toFloat()
        val ch = docH * scale
        if (ch <= h) {
            val c = (ch - h) / 2f
            return c to c
        }
        return 0f to (ch - h)
    }

    private fun clamp() {
        val (x0, x1) = xBounds()
        val (y0, y1) = yBounds()
        sx = sx.coerceIn(x0, x1)
        sy = sy.coerceIn(y0, y1)
    }

    private fun panBy(dx: Float, dy: Float) {
        if (horizontal && scale > 1.01f) {
            val (x0, x1) = xBounds()
            val want = sx + dx
            sx = want.coerceIn(x0, x1)
            val overflow = want - sx
            // Only count pulling while pressed against an edge; moving back inside resets it.
            edgePull = if (overflow != 0f) edgePull + overflow else 0f
        } else {
            sx += dx
        }
        sy += dy
        clamp()
        afterViewportChange()
    }

    /** Zoom so the doc point under (fromX, fromY) ends up under (toX, toY). */
    private fun zoomTo(newScale: Float, fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val docX = (sx + fromX) / scale
        val docY = (sy + fromY) / scale
        scale = newScale
        sx = docX * scale - toX
        sy = docY * scale - toY
        if (horizontal && scale <= 1.01f) {
            scale = 1f
            sx = hPage * width.toFloat()
        }
        clamp()
        afterViewportChange()
    }

    private fun afterViewportChange() {
        updateCurrentPage()
        invalidate()
    }

    private fun updateCurrentPage() {
        if (rects.isEmpty()) return
        val page = if (horizontal) {
            if (scale <= 1.01f) (sx / width).roundToInt().coerceIn(0, pageCount - 1) else hPage
        } else {
            val (y0, y1) = yBounds()
            when {
                // At the very end the last page may be too short to reach the screen centre:
                // still count it as the current page (so "9 / 9" shows and its thumbnail lights up).
                y1 > y0 && sy >= y1 - 1f -> pageCount - 1
                sy <= y0 + 1f -> 0
                else -> firstPageWithBottomAfter((sy + height / 2f) / scale)
            }
        }
        if (page != currentPage) {
            currentPage = page
            listener?.onPageChanged(page, pageCount)
        }
    }

    private fun firstPageWithBottomAfter(docY: Float): Int {
        var lo = 0
        var hi = pageCount - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (rects[mid].bottom < docY) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun visibleRange(): IntRange {
        if (rects.isEmpty()) return IntRange.EMPTY
        return if (horizontal) {
            val slot = width * scale
            val first = floor(sx / slot).toInt().coerceIn(0, pageCount - 1)
            val last = floor((sx + width - 1) / slot).toInt().coerceIn(0, pageCount - 1)
            first..last
        } else {
            val top = sy / scale
            val bottom = (sy + height) / scale
            val first = firstPageWithBottomAfter(top)
            var last = first
            while (last + 1 < pageCount && rects[last + 1].top <= bottom) last++
            first..last
        }
    }

    // =====================================================================
    // Touch
    // =====================================================================

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            stopMotion()
            flungThisGesture = false
            scaledThisGesture = false
            edgePull = 0f
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        scaleDetector.onTouchEvent(e)
        gestureDetector.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (!flungThisGesture && animator?.isRunning != true) settle(0f, 0f)
            scheduleDetail()
        }
        return true
    }

    private fun stopMotion() {
        if (!scroller.isFinished) scroller.forceFinished(true)
        flinging = false
        animator?.cancel()
        animator = null
    }

    private fun fling(vx: Float, vy: Float) {
        if (horizontal) {
            if (scale <= 1.01f) {
                settle(vx, vy)
                return
            }
            val (x0, x1) = xBounds()
            val sideways = abs(vx) > abs(vy)
            if (sideways && vx < -flingThreshold && sx >= x1 - 1f && hPage < pageCount - 1) {
                switchPage(hPage + 1); return
            }
            if (sideways && vx > flingThreshold && sx <= x0 + 1f && hPage > 0) {
                switchPage(hPage - 1); return
            }
        }
        val (x0, x1) = xBounds()
        val (y0, y1) = yBounds()
        scroller.fling(
            sx.roundToInt(), sy.roundToInt(), (-vx).roundToInt(), (-vy).roundToInt(),
            x0.roundToInt(), x1.roundToInt(), y0.roundToInt(), y1.roundToInt(),
        )
        flinging = true
        postInvalidateOnAnimation()
    }

    /** Horizontal mode: snap to a page after the finger lifts. */
    private fun settle(vx: Float, vy: Float) {
        if (!horizontal || rects.isEmpty()) return
        if (scale <= 1.01f) {
            val pos = sx / width
            var target = pos.roundToInt()
            if (abs(vx) > flingThreshold && abs(vx) > abs(vy)) {
                // Fling goes to the next page in the fling direction from where the page is now.
                target = if (vx < 0) floor(pos).toInt() + 1 else ceil(pos).toInt() - 1
            }
            animateToPage(target.coerceIn(0, pageCount - 1))
        } else {
            val limit = width * 0.18f
            if (edgePull > limit && hPage < pageCount - 1) switchPage(hPage + 1)
            else if (edgePull < -limit && hPage > 0) switchPage(hPage - 1)
        }
    }

    /** Zoomed-in page change: reset zoom and jump to the neighbouring page. */
    private fun switchPage(page: Int) {
        stopMotion()
        scale = 1f
        details.clear()
        hPage = page
        sx = page * width.toFloat()
        clamp()
        afterViewportChange()
        scheduleDetail()
    }

    private fun animateToPage(page: Int) {
        stopMotion()
        val to = page * width.toFloat()
        animator = ValueAnimator.ofFloat(sx, to).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                sx = it.animatedValue as Float
                sy = 0f
                afterViewportChange()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) {
                    // cancel() also calls onAnimationEnd: don't jump under the user's finger.
                    if (cancelled) return
                    hPage = page
                    sx = to
                    afterViewportChange()
                    scheduleDetail()
                }
            })
            start()
        }
    }

    private fun animateZoom(target: Float, fx: Float, fy: Float) {
        stopMotion()
        animator = ValueAnimator.ofFloat(scale, target).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                // Keep the tapped point fixed while zooming.
                zoomTo(it.animatedValue as Float, fx, fy, fx, fy)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) {
                    if (!cancelled) scheduleDetail()
                }
            })
            start()
        }
    }

    override fun computeScroll() {
        if (flinging) {
            if (scroller.computeScrollOffset()) {
                sx = scroller.currX.toFloat()
                sy = scroller.currY.toFloat()
                clamp()
                afterViewportChange()
                postInvalidateOnAnimation()
            } else {
                flinging = false
                scheduleDetail()
            }
        }
    }

    // =====================================================================
    // Drawing
    // =====================================================================

    override fun onDraw(canvas: Canvas) {
        val eng = engine ?: return
        if (rects.isEmpty()) return
        val range = visibleRange()
        if (range.isEmpty()) return
        wantedFirst = (range.first - 1).coerceAtLeast(0)
        wantedLast = (range.last + 1).coerceAtMost(pageCount - 1)

        for (i in range) {
            val r = rects[i]
            tmp.set(r.left * scale - sx, r.top * scale - sy, r.right * scale - sx, r.bottom * scale - sy)
            if (!nightMode) {
                canvas.drawRect(tmp.left, tmp.top + density, tmp.right, tmp.bottom + density * 1.5f, shadowPaint)
            }
            canvas.drawRect(tmp, pagePaint)
            val base = cache.get(i)
            if (base != null) {
                canvas.drawBitmap(base, null, tmp, bitmapPaint)
            } else {
                requestBase(eng, i)
            }
            details[i]?.let { d ->
                val dr = d.docRect
                tmp2.set(dr.left * scale - sx, dr.top * scale - sy, dr.right * scale - sx, dr.bottom * scale - sy)
                canvas.drawBitmap(d.bitmap, null, tmp2, bitmapPaint)
            }
            drawMatches(canvas, i, tmp)
        }
        // Prefetch neighbours so scrolling never shows blank pages.
        for (i in wantedFirst..wantedLast) if (i !in range && cache.get(i) == null) requestBase(eng, i)
    }

    private fun drawMatches(canvas: Canvas, page: Int, screen: RectF) {
        val list = matches[page] ?: return
        val k = screen.width() / pageW[page]
        for (m in list) {
            val paint = if (page == activeMatchPage && m == activeMatchRect) activeMatchPaint else matchPaint
            canvas.drawRect(
                screen.left + m.left * k, screen.top + m.top * k,
                screen.left + m.right * k, screen.top + m.bottom * k, paint,
            )
        }
    }

    // =====================================================================
    // Rendering
    // =====================================================================

    private fun baseSize(i: Int): Pair<Int, Int> {
        val r = rects[i]
        var w = r.width()
        var h = r.height()
        val px = w * h
        if (px > MAX_BASE_PIXELS) {
            val k = sqrt(MAX_BASE_PIXELS / px)
            w *= k
            h *= k
        }
        // GPU texture limit: keep both sides at most 4096 px.
        val big = max(w, h)
        if (big > MAX_SIDE) {
            w = w * MAX_SIDE / big
            h = h * MAX_SIDE / big
        }
        return w.roundToInt().coerceAtLeast(1) to h.roundToInt().coerceAtLeast(1)
    }

    private fun requestBase(eng: PdfEngine, i: Int) {
        if (i in failedPages || !pendingBase.add(i)) return
        val gen = layoutGen
        val (w, h) = baseSize(i)
        eng.submit {
            if (gen != layoutGen || i < wantedFirst || i > wantedLast) {
                post { if (gen == layoutGen) pendingBase.remove(i) }
                return@submit
            }
            val bmp = try { eng.renderPage(i, w, h) } catch (_: Throwable) { null }
            post {
                if (gen != layoutGen) return@post
                pendingBase.remove(i)
                if (bmp == null) {
                    failedPages.add(i) // don't retry a broken page on every frame
                } else {
                    cache.put(i, bmp)
                    // Prefetched pages off screen don't need a redraw (avoids evict/redraw loops).
                    if (i in visibleRange()) invalidate()
                }
            }
        }
    }

    private val detailRunnable = Runnable { renderDetails() }

    private fun scheduleDetail() {
        removeCallbacks(detailRunnable)
        postDelayed(detailRunnable, 140)
    }

    private fun renderDetails() {
        val eng = engine ?: return
        if (rects.isEmpty() || flinging || scaleDetector.isInProgress || animator?.isRunning == true) return
        val gen = ++detailGen
        val layout = layoutGen
        val range = visibleRange()
        details.keys.retainAll { it in range }
        val w = width.toFloat()
        val h = height.toFloat()
        for (i in range) {
            val r = rects[i]
            val needW = r.width() * scale
            if (baseSize(i).first >= needW * 0.95f) {
                details.remove(i)
                continue
            }
            // Page rect on screen, and the part of it that is visible.
            val left = r.left * scale - sx
            val top = r.top * scale - sy
            val pw = r.width() * scale
            val ph = r.height() * scale
            val visL = max(left, 0f)
            val visT = max(top, 0f)
            val visR = min(left + pw, w)
            val visB = min(top + ph, h)
            if (visR <= visL || visB <= visT) continue
            val docRect = RectF((visL + sx) / scale, (visT + sy) / scale, (visR + sx) / scale, (visB + sy) / scale)
            val srcL = visL - left
            val srcT = visT - top
            val outW = (visR - visL).roundToInt()
            val outH = (visB - visT).roundToInt()
            eng.submit {
                if (gen != detailGen || layout != layoutGen) return@submit
                val bmp = try { eng.renderRegion(i, pw, ph, srcL, srcT, outW, outH) } catch (_: Throwable) { null }
                if (bmp != null) post {
                    if (gen == detailGen && layout == layoutGen) {
                        details[i] = Detail(bmp, docRect)
                        invalidate()
                    }
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopMotion()
        removeCallbacks(detailRunnable)
    }

    companion object {
        private const val MAX_BASE_PIXELS = 3_000_000f
        private const val MAX_SIDE = 4096f
        private const val NIGHT_BG = 0xFF0E0E10.toInt()

        private fun cacheBytes(): Int {
            val max = Runtime.getRuntime().maxMemory()
            return min(max / 4, 160L * 1024 * 1024).toInt()
        }
    }
}
