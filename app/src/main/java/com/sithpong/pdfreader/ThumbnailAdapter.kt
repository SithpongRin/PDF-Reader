package com.sithpong.pdfreader

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sithpong.pdfreader.pdf.PdfEngine
import kotlin.math.roundToInt

/**
 * Horizontal strip of small page previews. Rendering is low priority so it never slows down
 * the main page view, and only pages near the visible part of the strip are rendered.
 */
class ThumbnailAdapter(
    private val engine: PdfEngine,
    private val strip: RecyclerView,
    private val onPageClick: (Int) -> Unit,
) : RecyclerView.Adapter<ThumbnailAdapter.Holder>() {

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val frame: View = v.findViewById(R.id.frame)
        val image: ImageView = v.findViewById(R.id.image)
        val number: TextView = v.findViewById(R.id.number)
    }

    private val layoutManager = LinearLayoutManager(strip.context, LinearLayoutManager.HORIZONTAL, false)
    private val cache = object : LruCache<Int, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val pending = HashSet<Int>()
    private val thumbWidthPx = (54 * strip.resources.displayMetrics.density * 0.9f).roundToInt()
    @Volatile private var wantedFirst = 0
    @Volatile private var wantedLast = -1
    private var userScrolling = false
    private var released = false

    var pageCount = 0
        private set
    var current = 0
        private set
    var nightMode = false
        set(value) {
            field = value
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

    private val invert = ColorMatrixColorFilter(
        ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))
    )

    init {
        strip.layoutManager = layoutManager
        strip.adapter = this
        strip.setHasFixedSize(true)
        strip.itemAnimator = null
        strip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                userScrolling = newState == RecyclerView.SCROLL_STATE_DRAGGING ||
                    (userScrolling && newState == RecyclerView.SCROLL_STATE_SETTLING)
                if (newState == RecyclerView.SCROLL_STATE_IDLE) userScrolling = false
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = updateWanted()
        })
    }

    fun setPageCount(count: Int) {
        pageCount = count
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
        strip.post { updateWanted() }
    }

    /** Highlight [page] and keep it in view (unless the user is swiping the strip). */
    fun setCurrent(page: Int) {
        if (page == current && page != 0) return
        val old = current
        current = page
        notifyItemChanged(old)
        notifyItemChanged(page)
        if (userScrolling) return
        if (strip.width > 0) centerOn(page)
        else strip.post { if (!released && current == page) centerOn(page) } // not laid out yet
    }

    private fun centerOn(page: Int) {
        val itemW = strip.resources.displayMetrics.density * 60
        layoutManager.scrollToPositionWithOffset(page, ((strip.width - itemW) / 2).roundToInt())
    }

    private fun updateWanted() {
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        wantedFirst = (first - 3).coerceAtLeast(0)
        wantedLast = last + 3
    }

    override fun getItemCount() = pageCount

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_thumb, parent, false))

    override fun onBindViewHolder(h: Holder, position: Int) {
        h.number.text = (position + 1).toString()
        h.frame.setBackgroundResource(if (position == current) R.drawable.bg_thumb_selected else R.drawable.bg_thumb)
        h.image.colorFilter = if (nightMode) invert else null
        h.itemView.setOnClickListener { onPageClick(h.bindingAdapterPosition.takeIf { it >= 0 } ?: position) }
        val bmp = cache.get(position)
        h.image.setImageBitmap(bmp)
        if (bmp == null) request(position)
    }

    private fun request(page: Int) {
        if (released || !pending.add(page)) return
        updateWanted()
        val widths = engine.pageWidths
        val heights = engine.pageHeights
        if (page >= widths.size) {
            pending.remove(page)
            return
        }
        val w = thumbWidthPx
        val h = (w * heights[page] / widths[page]).roundToInt().coerceIn(1, w * 3)
        engine.submit(PdfEngine.Priority.THUMB) {
            // Skip pages the user already swiped past (unknown range = render anyway).
            if (wantedLast >= 0 && (page < wantedFirst || page > wantedLast)) {
                strip.post {
                    pending.remove(page)
                    updateWanted()
                    // Came back into view meanwhile: bind again so it gets requested.
                    if (page in wantedFirst..wantedLast) notifyItemChanged(page)
                }
                return@submit
            }
            val bmp = try { engine.renderPage(page, w, h) } catch (_: Throwable) { null }
            strip.post {
                pending.remove(page)
                if (bmp != null && !released) {
                    cache.put(page, bmp)
                    notifyItemChanged(page)
                }
            }
        }
    }

    fun release() {
        released = true
        cache.evictAll()
    }
}
