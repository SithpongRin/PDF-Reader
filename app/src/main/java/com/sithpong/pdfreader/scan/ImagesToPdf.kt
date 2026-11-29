package com.sithpong.pdfreader.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Turns images into a PDF. Every image becomes one page that has the image's shape
 * (595 pt wide, like A4). Pages are stored as JPEG, so a photo page is only a few hundred KB.
 */
object ImagesToPdf {

    private const val MAX_SIDE = 2000      // px; ~240 dpi on A4, and the filters fit in memory
    private const val JPEG_QUALITY = 85
    private const val PAGE_WIDTH = 595f    // pt (A4 width)
    private const val PREVIEW_SIDE = 1000

    /** Blocking. Writes the PDF to [out]; returns the number of pages written. */
    fun convert(
        context: Context,
        images: List<Uri>,
        out: OutputStream,
        filter: ScanFilter = ScanFilter.ORIGINAL,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): Int {
        val writer = JpegPdfWriter(out)
        var pages = 0
        images.forEachIndexed { i, uri ->
            progress(i, images.size)
            val bmp = decode(context, uri)?.let { applyFilter(it, filter) } ?: return@forEachIndexed
            val jpeg = ByteArrayOutputStream().use { b ->
                // Cleaned pages are mostly flat white: higher quality keeps letter edges free of JPEG blur.
                bmp.compress(Bitmap.CompressFormat.JPEG, if (filter == ScanFilter.ORIGINAL) JPEG_QUALITY else 92, b)
                b.toByteArray()
            }
            writer.addPage(jpeg, bmp.width, bmp.height, PAGE_WIDTH, PAGE_WIDTH * bmp.height / bmp.width)
            bmp.recycle()
            pages++
        }
        writer.finish()
        progress(images.size, images.size)
        return pages
    }

    /** Small decoded copy of [uri] for the save dialog's preview. */
    fun decodePreview(context: Context, uri: Uri): Bitmap? = decode(context, uri, PREVIEW_SIDE)

    /** Returns a filtered copy ([src] is recycled), or [src] itself for ORIGINAL / when memory runs out. */
    fun applyFilter(src: Bitmap, filter: ScanFilter, recycleSource: Boolean = true): Bitmap {
        if (filter == ScanFilter.ORIGINAL) return src
        return try {
            val w = src.width
            val h = src.height
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, 0, 0, w, h)
            val outPx = filter.apply(px, w, h)
            val out = Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
            if (recycleSource) src.recycle()
            out
        } catch (_: OutOfMemoryError) {
            src
        }
    }

    /** Decode at most [maxSide] px, upright (camera rotation applied), on white. */
    private fun decode(context: Context, uri: Uri, maxSide: Int = MAX_SIDE): Bitmap? = try {
        val bmp = if (Build.VERSION.SDK_INT >= 28) {
            val src = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                val scale = maxSide.toFloat() / max(w, h)
                if (scale < 1f) {
                    // coerceAtLeast(1): very long panoramas must not round a side to 0 px.
                    decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            } // ImageDecoder applies the EXIF rotation itself.
        } else {
            decodeLegacy(context, uri, maxSide)
        }
        bmp?.let { flattenOnWhite(it) }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    private fun decodeLegacy(context: Context, uri: Uri, maxSide: Int): Bitmap? {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        // A broken EXIF header must not drop the image: just don't rotate it.
        val rotation = runCatching {
            cr.openInputStream(uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        }.getOrNull() ?: 0f
        val scale = minOf(1f, maxSide.toFloat() / max(bmp.width, bmp.height))
        if (rotation != 0f || scale < 1f) {
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotation) }
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (r != bmp) bmp.recycle()
            bmp = r
        }
        return bmp
    }

    /** JPEG has no transparency: put PNG/WebP images with alpha on a white background. */
    private fun flattenOnWhite(src: Bitmap): Bitmap {
        if (!src.hasAlpha()) return src
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        out.eraseColor(android.graphics.Color.WHITE)
        android.graphics.Canvas(out).drawBitmap(src, 0f, 0f, null)
        src.recycle()
        return out
    }
}

/** Minimal PDF writer: one JPEG image per page (DCTDecode), streamed to [out]. */
class JpegPdfWriter(private val out: OutputStream) {
    private var offset = 0L
    private val offsets = ArrayList<Long>()      // index = object number - 1
    private val pageObjs = ArrayList<Int>()

    init {
        write("%PDF-1.4\n%âãÏÓ\n")
        // Objects 1 (catalog) and 2 (page tree) are written at the end.
        offsets.add(0); offsets.add(0)
    }

    fun addPage(jpeg: ByteArray, pxW: Int, pxH: Int, ptW: Float, ptH: Float) {
        val imgObj = nextObj()
        write("$imgObj 0 obj\n<< /Type /XObject /Subtype /Image /Width $pxW /Height $pxH " +
            "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.size} >>\nstream\n")
        writeBytes(jpeg)
        write("\nendstream\nendobj\n")

        val w = "%.2f".format(java.util.Locale.US, ptW)
        val h = "%.2f".format(java.util.Locale.US, ptH)
        val content = "q $w 0 0 $h 0 0 cm /Im0 Do Q\n"
        val contentObj = nextObj()
        write("$contentObj 0 obj\n<< /Length ${content.length} >>\nstream\n$content\nendstream\nendobj\n")

        val pageObj = nextObj()
        write("$pageObj 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $w $h] " +
            "/Resources << /XObject << /Im0 $imgObj 0 R >> >> /Contents $contentObj 0 R >>\nendobj\n")
        pageObjs.add(pageObj)
    }

    fun finish() {
        offsets[0] = offset
        write("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        offsets[1] = offset
        write("2 0 obj\n<< /Type /Pages /Kids [${pageObjs.joinToString(" ") { "$it 0 R" }}] /Count ${pageObjs.size} >>\nendobj\n")
        val xref = offset
        val sb = StringBuilder("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { sb.append("%010d 00000 n \n".format(java.util.Locale.US, it)) }
        sb.append("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        write(sb.toString())
        out.flush()
    }

    private fun nextObj(): Int {
        offsets.add(offset)
        return offsets.size
    }

    private fun write(s: String) = writeBytes(s.toByteArray(Charsets.ISO_8859_1))

    private fun writeBytes(b: ByteArray) {
        out.write(b)
        offset += b.size
    }
}
