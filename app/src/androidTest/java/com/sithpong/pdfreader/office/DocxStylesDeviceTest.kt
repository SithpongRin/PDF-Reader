package com.sithpong.pdfreader.office

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Builds a small .docx in code and checks that Word styles, Khmer sizes and table borders come through. */
@RunWith(AndroidJUnit4::class)
class DocxStylesDeviceTest {

    private val w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\""

    private val styles = """<?xml version="1.0" encoding="UTF-8"?>
        <w:styles $w>
          <w:docDefaults>
            <w:rPrDefault><w:rPr><w:sz w:val="22"/><w:szCs w:val="22"/></w:rPr></w:rPrDefault>
            <w:pPrDefault><w:pPr><w:spacing w:after="160" w:line="259" w:lineRule="auto"/></w:pPr></w:pPrDefault>
          </w:docDefaults>
          <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/>
            <w:rPr><w:szCs w:val="24"/></w:rPr></w:style>
          <w:style w:type="paragraph" w:styleId="Title"><w:name w:val="Title"/><w:basedOn w:val="Normal"/>
            <w:pPr><w:jc w:val="center"/></w:pPr><w:rPr><w:b/><w:bCs/><w:sz w:val="44"/><w:szCs w:val="48"/></w:rPr></w:style>
          <w:style w:type="paragraph" w:styleId="1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/>
            <w:rPr><w:color w:val="2F5496"/><w:sz w:val="32"/></w:rPr></w:style>
          <w:style w:type="table" w:default="1" w:styleId="TableNormal"><w:name w:val="Normal Table"/></w:style>
          <w:style w:type="table" w:styleId="TableGrid"><w:name w:val="Table Grid"/><w:basedOn w:val="TableNormal"/>
            <w:tblPr><w:tblBorders><w:top w:val="single" w:sz="4"/><w:insideH w:val="single" w:sz="4"/></w:tblBorders></w:tblPr></w:style>
        </w:styles>"""

    private fun table(style: String?) = "<w:tbl><w:tblPr>" + (style?.let { "<w:tblStyle w:val=\"$it\"/>" } ?: "") +
        "</w:tblPr><w:tr><w:tc><w:p><w:r><w:t>cell-$style</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"

    private val document = """<?xml version="1.0" encoding="UTF-8"?>
        <w:document $w><w:body>
          <w:p><w:pPr><w:pStyle w:val="Title"/></w:pPr><w:r><w:t>Big title</w:t></w:r></w:p>
          <w:p><w:pPr><w:pStyle w:val="1"/></w:pPr><w:r><w:t>Chapter</w:t></w:r></w:p>
          <w:p><w:r><w:t>ខ្មែរ</w:t></w:r></w:p>
          <w:p><w:r><w:rPr><w:b/></w:rPr><w:t>bold latin</w:t></w:r><w:r><w:rPr><w:b/></w:rPr><w:t>មិនដិត</w:t></w:r></w:p>
          <w:p><w:pPr><w:pStyle w:val="Title"/></w:pPr><w:r><w:rPr><w:b w:val="0"/></w:rPr><w:t>not bold</w:t></w:r></w:p>
          ${table("TableGrid")}
          ${table(null)}
        </w:body></w:document>"""

    private fun html(): String {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val f = File(ctx.cacheDir, "styles-test.docx")
        ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("word/document.xml")); z.write(document.toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("word/styles.xml")); z.write(styles.toByteArray()); z.closeEntry()
        }
        return ZipFile(f).use { DocxToHtml.convert(it).html }.also { f.delete() }
    }

    @Test fun stylesKhmerAndBorders() {
        val h = html()
        // Title: h1, centred, bold, its own size (22pt / 11pt = 2em), no extra tag size.
        assertTrue(h, h.contains("<h1 class=\"s\" style=\"text-align:center;"))
        assertTrue(h, h.contains("<b><span") || h.contains("font-size:2em;\"><b>Big title</b>"))
        // Heading 1 found by its name even though the style id is "1"; colour from the style.
        assertTrue(h, h.contains("<h2 class=\"s\""))
        assertTrue(h, h.contains("color:#2F5496;font-size:1.455em;\"><b>Chapter</b>") || h.contains("color:#2F5496;font-size:1.455em;\">Chapter"))
        // Defaults: 8pt after, line 1.08 * 1.4.
        assertTrue(h, h.contains("margin-bottom:8.0pt;line-height:1.511;"))
        // Khmer at Normal's complex-script size: no size of its own.
        assertTrue(h, h.contains(">ខ្មែរ</p>"))
        // w:b only (no bCs): Latin bold, Khmer not.
        assertTrue(h, h.contains("<b>bold latin</b>"))
        assertTrue(h, h.contains("bold latin</b>មិនដិត"))
        // Direct "not bold" beats the style.
        assertFalse(h, h.contains("<b>not bold</b>"))
        // Table Grid has borders, a plain table doesn't.
        assertTrue(h, h.contains("<table><tr><td><p") && h.contains("cell-TableGrid"))
        assertTrue(h, h.contains("<table class=\"nb\"><tr><td><p") && h.contains("cell-null"))
    }
}
