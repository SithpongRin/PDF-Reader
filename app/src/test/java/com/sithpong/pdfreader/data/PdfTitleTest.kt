package com.sithpong.pdfreader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PdfTitleTest {

    /** A tiny "PDF": enough structure for PdfTitle (objects + trailer). */
    private fun pdf(vararg objects: String, trailer: String): File {
        val f = File.createTempFile("title", ".pdf")
        f.deleteOnExit()
        val body = StringBuilder("%PDF-1.4\n")
        objects.forEach { body.append(it).append('\n') }
        body.append("trailer\n$trailer\nstartxref\n0\n%%EOF\n")
        f.writeBytes(body.toString().toByteArray(Charsets.ISO_8859_1))
        return f
    }

    private fun khmerHex(s: String) = "FEFF" + s.toByteArray(Charsets.UTF_16BE).joinToString("") { "%02X".format(it) }

    @Test fun readsKhmerHexTitle() {
        val f = pdf("10 0 obj\n<< /Title <${khmerHex("មេរៀនរូបវិទ្យា")}> >>\nendobj", trailer = "<< /Root 1 0 R /Info 10 0 R >>")
        assertEquals("មេរៀនរូបវិទ្យា", PdfTitle.read(f))
    }

    @Test fun ignoresBookmarkTitles() {
        // Outline items also have /Title but are not the Info dictionary.
        val f = pdf(
            "5 0 obj\n<< /Title (Chapter 9: Appendix) /Parent 4 0 R >>\nendobj",
            "10 0 obj\n<< /Title (Real document title) >>\nendobj",
            "6 0 obj\n<< /Title (Last bookmark) >>\nendobj",
            trailer = "<< /Info 10 0 R >>",
        )
        assertEquals("Real document title", PdfTitle.read(f))
    }

    @Test fun keepsBalancedParentheses() {
        val f = pdf("3 0 obj\n<< /Title (Report \\(final\\) (2026)) >>\nendobj", trailer = "<< /Info 3 0 R >>")
        assertEquals("Report (final) (2026)", PdfTitle.read(f))
    }

    @Test fun handlesCrLfLineContinuation() {
        val f = pdf("3 0 obj\n<< /Title (Long \\\r\ntitle) >>\nendobj", trailer = "<< /Info 3 0 R >>")
        assertEquals("Long title", PdfTitle.read(f))
    }

    @Test fun newestInfoObjectWins() {
        val f = pdf(
            "3 0 obj\n<< /Title (Old) >>\nendobj",
            "trailer\n<< /Info 3 0 R >>",
            "3 0 obj\n<< /Title (New) >>\nendobj",
            trailer = "<< /Info 3 0 R >>",
        )
        assertEquals("New", PdfTitle.read(f))
    }

    @Test fun noInfoMeansNoTitle() {
        val f = pdf("5 0 obj\n<< /Title (Only a bookmark) >>\nendobj", trailer = "<< /Root 1 0 R >>")
        assertNull(PdfTitle.read(f))
    }

    @Test fun meaninglessNames() {
        assertTrue(PdfTitle.looksMeaningless("5_607811642829204037.pdf"))
        assertTrue(PdfTitle.looksMeaningless("document (3).pdf"))
        assertFalse(PdfTitle.looksMeaningless("Physics grade 7.pdf"))
    }
}
