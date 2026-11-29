package com.sithpong.pdfreader.scan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanFilterTest {

    private fun gray(v: Int) = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    private fun lum(c: Int) = (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)) / 3

    /** A photographed page: paper that gets darker to the right (shadow), with ink strokes. */
    private val w = 400
    private val h = 300
    private val page = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        val paper = 215 - x * 90 / w        // 215 on the left, ~125 in the shadow on the right
        val ink = (y % 30 < 3) && (x % 50 < 40)
        gray(if (ink) paper / 4 else paper)
    }

    private fun at(px: IntArray, x: Int, y: Int) = lum(px[y * w + x])

    @Test fun originalIsUnchanged() {
        assertArrayEquals(page, ScanFilter.ORIGINAL.apply(page, w, h))
    }

    @Test fun enhancedMakesPaperWhiteEvenInShadow() {
        val out = ScanFilter.ENHANCED.apply(page, w, h)
        assertTrue("left paper ${at(out, 45, 15)}", at(out, 45, 15) >= 245)
        assertTrue("shadow paper ${at(out, 380, 15)}", at(out, 380, 15) >= 245)
        assertTrue("ink stays dark ${at(out, 360, 1)}", at(out, 360, 1) <= 80)
    }

    @Test fun blackWhiteIsPureBlackAndWhite() {
        val out = ScanFilter.BLACK_WHITE.apply(page, w, h)
        assertEquals(255, at(out, 380, 15))
        assertEquals(0, at(out, 360, 1))
        out.forEach { c -> assertTrue((c shr 16 and 0xFF) == (c and 0xFF)) } // gray only
    }

    @Test fun tinyAndAllDarkImagesDoNotCrash() {
        ScanFilter.ENHANCED.apply(IntArray(1) { gray(10) }, 1, 1)
        ScanFilter.BLACK_WHITE.apply(IntArray(9) { gray(0) }, 3, 3)
        ScanFilter.ENHANCED.apply(IntArray(64 * 3) { gray(0) }, 64, 3)
    }
}
