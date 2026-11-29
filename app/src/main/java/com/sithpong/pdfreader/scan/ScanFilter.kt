package com.sithpong.pdfreader.scan

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * "Enhance" for scanned pages, done on raw ARGB pixels (no Android classes, so it is unit-tested).
 *
 * 1. Estimate the paper's colour across the page (light, shadows, yellow tint) on a coarse grid.
 * 2. Divide every pixel by it: the paper becomes white and shadows disappear, ink keeps its colour.
 * 3. Stretch the contrast (dark ink darker, near-white paper pure white).
 * 4. Print look: grey-ish ink becomes neutral (true black, no blue/brown tint), letters are
 *    sharpened and slightly bolder, so the page looks like a document printed to PDF.
 * B&W then turns that into clean black text on white with soft (anti-aliased) edges.
 */
enum class ScanFilter { ORIGINAL, ENHANCED, BLACK_WHITE;

    /** Returns the filtered pixels (a new array); [px] is left as is. */
    fun apply(px: IntArray, w: Int, h: Int): IntArray {
        if (this == ORIGINAL || w < 2 || h < 2) return px.copyOf()
        var out = flatten(px, w, h)
        levels(out)
        neutralize(out)
        out = sharpen(out, w, h)
        if (this == BLACK_WHITE) toBlackWhite(out) else inkCurve(out)
        return out
    }

    private companion object {
        const val GRID = 32           // cells along the longer side
        const val MIN_BG = 60         // never brighten very dark areas more than ~4x (noise)
        const val WHITE_POINT = 222   // normalised values above this become pure white (clean paper)
        const val SATURATION = 1.2f
        const val GREY_CHROMA = 48    // colour spread below this counts as black/grey ink
        const val SHARPEN = 0.8f

        fun lum(c: Int): Int = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8

        /** Steps 1 + 2. */
        fun flatten(px: IntArray, w: Int, h: Int): IntArray {
            val cell = max(8, (max(w, h) + GRID - 1) / GRID)
            val gw = (w + cell - 1) / cell
            val gh = (h + cell - 1) / cell
            // Paper colour of each cell: average of its brightest ~15 % pixels (text and noise ignored).
            val bg = Array(3) { FloatArray(gw * gh) }
            val hist = IntArray(256)
            for (gy in 0 until gh) for (gx in 0 until gw) {
                val x0 = gx * cell; val x1 = min(w, x0 + cell)
                val y0 = gy * cell; val y1 = min(h, y0 + cell)
                hist.fill(0)
                for (y in y0 until y1) for (x in x0 until x1) hist[lum(px[y * w + x])]++
                val n = (x1 - x0) * (y1 - y0)
                var cut = 255; var seen = 0
                while (cut > 0 && seen + hist[cut] < n * 0.15f) { seen += hist[cut]; cut-- }
                var r = 0L; var g = 0L; var b = 0L; var k = 0
                for (y in y0 until y1) for (x in x0 until x1) {
                    val c = px[y * w + x]
                    if (lum(c) >= cut) { r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; k++ }
                }
                val i = gy * gw + gx
                bg[0][i] = r.toFloat() / k; bg[1][i] = g.toFloat() / k; bg[2][i] = b.toFloat() / k
            }
            // Cells that are all ink (a heading, a photo) take the paper colour of a brighter neighbour,
            // then a light blur so the correction has no visible cell edges.
            for (ch in bg) {
                val dil = grid3x3(ch, gw, gh) { a, b -> max(a, b) }
                val sum = grid3x3(dil, gw, gh) { a, b -> a + b }
                val cnt = grid3x3(FloatArray(gw * gh) { 1f }, gw, gh) { a, b -> a + b }
                for (i in ch.indices) ch[i] = max(MIN_BG.toFloat(), sum[i] / cnt[i])
            }
            // Divide by the bilinear-interpolated paper colour (grid points sit at cell centres).
            val out = IntArray(px.size)
            val rowBg = Array(3) { FloatArray(w) }
            for (y in 0 until h) {
                val fy = ((y + 0.5f) / cell - 0.5f).coerceIn(0f, (gh - 1).toFloat())
                val gy0 = fy.toInt(); val gy1 = min(gh - 1, gy0 + 1); val ty = fy - gy0
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) / cell - 0.5f).coerceIn(0f, (gw - 1).toFloat())
                    val gx0 = fx.toInt(); val gx1 = min(gw - 1, gx0 + 1); val tx = fx - gx0
                    for (c in 0 until 3) {
                        val g = bg[c]
                        val top = g[gy0 * gw + gx0] * (1 - tx) + g[gy0 * gw + gx1] * tx
                        val bot = g[gy1 * gw + gx0] * (1 - tx) + g[gy1 * gw + gx1] * tx
                        rowBg[c][x] = top * (1 - ty) + bot * ty
                    }
                }
                for (x in 0 until w) {
                    val c = px[y * w + x]
                    val r = min(255, (((c shr 16) and 0xFF) * 255f / rowBg[0][x]).roundToInt())
                    val g = min(255, (((c shr 8) and 0xFF) * 255f / rowBg[1][x]).roundToInt())
                    val b = min(255, ((c and 0xFF) * 255f / rowBg[2][x]).roundToInt())
                    out[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            return out
        }

        inline fun grid3x3(src: FloatArray, gw: Int, gh: Int, op: (Float, Float) -> Float): FloatArray {
            val dst = FloatArray(src.size)
            for (y in 0 until gh) for (x in 0 until gw) {
                var acc = src[y * gw + x]
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx; val ny = y + dy
                    if (nx in 0 until gw && ny in 0 until gh) acc = op(acc, src[ny * gw + nx])
                }
                dst[y * gw + x] = acc
            }
            return dst
        }

        /** Step 3: black point from the darkest 1 % (ink), fixed white point, a little more colour. */
        fun levels(px: IntArray) {
            val hist = IntArray(256)
            for (c in px) hist[lum(c)]++
            var lo = 0; var seen = 0
            while (lo < 255 && seen + hist[lo] < px.size * 0.01f) { seen += hist[lo]; lo++ }
            lo = min(lo, 90)
            val range = (WHITE_POINT - lo).toFloat()
            val lut = IntArray(256) { (((it - lo) * 255f / range).roundToInt()).coerceIn(0, 255) }
            for (i in px.indices) {
                val c = px[i]
                var r = lut[(c shr 16) and 0xFF].toFloat()
                var g = lut[(c shr 8) and 0xFF].toFloat()
                var b = lut[c and 0xFF].toFloat()
                val l = (r * 77 + g * 150 + b * 29) / 256f
                r = l + (r - l) * SATURATION; g = l + (g - l) * SATURATION; b = l + (b - l) * SATURATION
                px[i] = (0xFF shl 24) or (r.roundToInt().coerceIn(0, 255) shl 16) or
                    (g.roundToInt().coerceIn(0, 255) shl 8) or b.roundToInt().coerceIn(0, 255)
            }
        }

        /** Ink that is almost grey (pen, toner, photo tint) becomes pure grey; real colour stays. */
        fun neutralize(px: IntArray) {
            for (i in px.indices) {
                val c = px[i]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                val chroma = max(r, max(g, b)) - min(r, min(g, b))
                if (chroma >= GREY_CHROMA) continue
                val l = lum(c)
                // Fade the colour out smoothly so slightly coloured edges don't band.
                val t = chroma.toFloat() / GREY_CHROMA
                val nr = (l + (r - l) * t).roundToInt(); val ng = (l + (g - l) * t).roundToInt(); val nb = (l + (b - l) * t).roundToInt()
                px[i] = (0xFF shl 24) or (nr.coerceIn(0, 255) shl 16) or (ng.coerceIn(0, 255) shl 8) or nb.coerceIn(0, 255)
            }
        }

        /** Unsharp mask (3x3 box blur): crisper letter edges. White paper stays white. */
        fun sharpen(px: IntArray, w: Int, h: Int): IntArray {
            if (w < 3 || h < 3) return px
            val out = px.copyOf()
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                val c = px[i]
                if (c == -1) {
                    // Pure white with pure white neighbours above and below: nothing to sharpen.
                    if (px[i - w] == -1 && px[i + w] == -1 && px[i - 1] == -1 && px[i + 1] == -1) continue
                }
                var sr = 0; var sg = 0; var sb = 0
                for (dy in -1..1) {
                    val row = i + dy * w
                    for (dx in -1..1) {
                        val n = px[row + dx]
                        sr += (n shr 16) and 0xFF; sg += (n shr 8) and 0xFF; sb += n and 0xFF
                    }
                }
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                val nr = (r + (r - sr / 9f) * SHARPEN).roundToInt().coerceIn(0, 255)
                val ng = (g + (g - sg / 9f) * SHARPEN).roundToInt().coerceIn(0, 255)
                val nb = (b + (b - sb / 9f) * SHARPEN).roundToInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            return out
        }

        /** Darkens the mid-tones a little: thin, light strokes print bolder; white stays white. */
        fun inkCurve(px: IntArray) {
            val lut = IntArray(256) { (255.0 * Math.pow(it / 255.0, 1.35)).roundToInt() }
            for (i in px.indices) {
                val c = px[i]
                if (c == -1) continue
                px[i] = (0xFF shl 24) or (lut[(c shr 16) and 0xFF] shl 16) or (lut[(c shr 8) and 0xFF] shl 8) or lut[c and 0xFF]
            }
        }

        /** Soft threshold: ≤ 120 black, ≥ 200 white, a short ramp between keeps letter edges smooth. */
        fun toBlackWhite(px: IntArray) {
            for (i in px.indices) {
                val v = ((lum(px[i]) - 120) * 255 / 80).coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
    }
}
