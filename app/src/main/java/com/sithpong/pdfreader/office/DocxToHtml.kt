package com.sithpong.pdfreader.office

import android.util.Base64
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Converts a Word .docx file into simple HTML: paragraphs, headings, bold/italic/underline,
 * colours, sizes, fonts, alignment, spacing, lists, tables (merged columns, borders as in Word),
 * images and text boxes. Styles from styles.xml (Title, Heading, Normal…) are applied, and
 * Khmer text uses Word's complex-script size / bold / font.
 */
object DocxToHtml {

    private const val MAX_HTML = 6_000_000
    private const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

    fun convert(zip: ZipFile): OfficeHtml.Result {
        val rels = OfficeHtml.readRels(zip, "word/_rels/document.xml.rels")
        val entry = zip.getEntry("word/document.xml") ?: throw IllegalArgumentException("Not a Word document")
        val body = StringBuilder()
        val numbering = runCatching { DocxNumbering(zip) }.getOrNull()
        val styles = runCatching { DocxStyles(zip) }.getOrElse { DocxStyles(null) }
        val truncated = zip.getInputStream(entry).use { Converter(zip, rels, body, numbering, styles).run(it) }
        return OfficeHtml.Result(OfficeHtml.page(body.toString(), DOC_CSS), truncated)
    }

    private class Para {
        val html = StringBuilder()
        var style: String? = null
        val direct = PProps()
    }

    private class Run {
        var style: String? = null
        val direct = RProps()
        var effective: RProps? = null // direct + styles, worked out at the run's first text
    }

    /** An open table: where its "<table" starts, and what decides whether it has borders. */
    private class Table(val sink: StringBuilder, val pos: Int) {
        var style: String? = null
        var borders: Boolean? = null
        var cellBorders = false
    }

    private class Converter(
        val zip: ZipFile,
        val rels: Map<String, String>,
        val out: StringBuilder,
        val numbering: DocxNumbering?,
        val styles: DocxStyles,
    ) {
        // Normal text size for Latin and for Khmer text; other sizes are relative to these.
        private val normal = styles.run(null, null)
        private val baseSize = normal.size?.takeIf { it in 6f..40f } ?: 11f
        private val baseSizeCs = (normal.sizeCs ?: normal.size)?.takeIf { it in 6f..40f } ?: baseSize

        private var inTcPr = false
        private var inTblPr = false
        private val paras = ArrayDeque<Para>()
        // Runs can nest (a text box inside a run contains its own runs), so keep a stack.
        private val runs = ArrayDeque<Run>()
        private val run: Run get() = runs.last()
        private val inRun: Boolean get() = runs.isNotEmpty()
        private var inPPr = false
        private var inRPr = false
        private var inText = false
        private val cellStart = ArrayDeque<Int>()
        private val tables = ArrayDeque<Table>()
        private var tblBorders: DocxStyles.BorderReader? = null
        private var imageBytes = 0L

        /** Where block content goes: the open paragraph (text boxes), else the document. */
        private fun sink(): StringBuilder = paras.lastOrNull()?.html ?: out

        fun run(input: InputStream): Boolean {
            val p = XmlPullParserFactory.newInstance().newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(input, "UTF-8")
            var skipDepth = -1
            var events = 0
            while (true) {
                val ev = p.next()
                if (ev == XmlPullParser.END_DOCUMENT) break
                // Size limit counts text still waiting in open paragraphs too (checked now and then).
                if (++events % 256 == 0 && out.length + paras.sumOf { it.html.length } > MAX_HTML) return true
                if (skipDepth >= 0) {
                    if (ev == XmlPullParser.END_TAG && p.depth == skipDepth) skipDepth = -1
                    continue
                }
                when (ev) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        // Alternate content: use the modern choice, skip the old-format copy.
                        "mc:Fallback", "w:del", "w:instrText", "w:fldInstr" -> skipDepth = p.depth
                        "w:tbl" -> {
                            val sb = sink()
                            sb.append("<div class=\"tw\">")
                            tables.addLast(Table(sb, sb.length))
                            sb.append("<table>")
                        }
                        "w:tblPr" -> inTblPr = true
                        "w:tblStyle" -> if (inTblPr) tables.lastOrNull()?.style = p.attr("w:val")
                        "w:tblBorders" -> if (inTblPr) tblBorders = DocxStyles.BorderReader()
                        "w:tcBorders" -> if (inTcPr) tblBorders = DocxStyles.BorderReader()
                        "w:tr" -> sink().append("<tr>")
                        "w:tc" -> {
                            cellStart.addLast(sink().length)
                            sink().append("<td>")
                        }
                        "w:gridSpan" -> cellStart.lastOrNull()?.let { pos ->
                            val n = p.attr("w:val")?.toIntOrNull() ?: 1
                            if (n > 1) sink().insert(pos + 3, " colspan=\"$n\"")
                        }
                        "w:p" -> paras.addLast(Para())
                        "w:pPr" -> inPPr = true
                        "w:tcPr" -> inTcPr = true
                        // Cell background colour (validated hex only).
                        "w:shd" -> if (inTcPr) cellStart.lastOrNull()?.let { pos ->
                            p.attr("w:fill")?.takeIf { it.matches(HEX) && !it.equals("FFFFFF", true) }?.let {
                                sink().insert(pos + 3, " style=\"background:#$it\"")
                            }
                        }
                        "w:r" -> runs.addLast(Run())
                        "w:rPr" -> inRPr = true
                        "w:t" -> inText = true
                        "w:tab" -> if (inRun) para()?.append("&emsp;")
                        "w:br", "w:cr" -> if (inRun) para()?.append(if (p.attr("w:type") == "page") "<hr>" else "<br>")
                        "a:blip" -> image(p.attr("r:embed"))
                        "v:imagedata" -> image(p.attr("r:id"))
                        else -> when {
                            tblBorders != null -> tblBorders?.read(p)
                            // Run formatting (the paragraph mark's own rPr inside <w:pPr> is ignored).
                            inRun && inRPr -> if (p.name == "w:rStyle") run.style = p.attr("w:val") else DocxProps.readR(p, run.direct)
                            inPPr && !inRPr -> paras.lastOrNull()?.let { para ->
                                if (p.name == "w:pStyle") para.style = p.attr("w:val") else DocxProps.readP(p, para.direct)
                            }
                        }
                    }
                    XmlPullParser.TEXT -> if (inText && inRun) para()?.append(styled(p.text))
                    XmlPullParser.END_TAG -> when (p.name) {
                        "w:t" -> inText = false
                        "w:rPr" -> inRPr = false
                        "w:pPr" -> inPPr = false
                        "w:tcPr" -> inTcPr = false
                        "w:tblPr" -> inTblPr = false
                        "w:tblBorders" -> {
                            tblBorders?.visible?.let { v -> tables.lastOrNull()?.borders = v }
                            tblBorders = null
                        }
                        "w:tcBorders" -> {
                            if (tblBorders?.visible == true) tables.lastOrNull()?.cellBorders = true
                            tblBorders = null
                        }
                        "w:r" -> runs.removeLastOrNull()
                        "w:p" -> closeParagraph()
                        "w:tc" -> {
                            cellStart.removeLastOrNull()
                            sink().append("</td>")
                        }
                        "w:tr" -> sink().append("</tr>")
                        "w:tbl" -> {
                            sink().append("</table></div>")
                            tables.removeLastOrNull()?.let { t ->
                                // Word's plain "Normal Table" has no borders (layout tables): draw none.
                                val bordered = (t.borders ?: styles.tableBorders(t.style) ?: false) || t.cellBorders
                                if (!bordered) t.sink.insert(t.pos + "<table".length, " class=\"nb\"")
                            }
                        }
                    }
                }
            }
            return false
        }

        private fun para(): StringBuilder? = paras.lastOrNull()?.html

        private fun closeParagraph() {
            val para = paras.removeLastOrNull() ?: return
            val content = para.html.toString()
            val target = sink()
            if (content.isBlank()) {
                if (cellStart.isEmpty()) target.append("<p class=\"e\">&nbsp;</p>")
                return
            }
            val pp = PProps().inherit(para.direct).inherit(styles.para(para.style))
            val level = styles.headingLevel(para.style, para.direct)
            val tag = when (level) {
                null -> "p"
                0 -> "h1"
                else -> "h" + (level + 1).coerceAtMost(6)
            }
            // List label from Word's own numbering ("1.", "a)", "•" …). numId 0 = numbering switched off.
            val label = pp.numId?.takeIf { it != "0" }?.let { numbering?.next(it, pp.ilvl ?: 0) ?: "•" }
            var left = pp.left
            var first = pp.firstLine
            if (label != null && left == null) {
                left = 18f * ((pp.ilvl ?: 0) + 1)
                first = -18f
            }
            val css = StringBuilder()
            pp.align?.takeIf { it != "left" }?.let { css.append("text-align:$it;") }
            // Indents are capped so deep indents still fit a phone screen.
            left?.takeIf { it > 0f }?.let { css.append("margin-left:${it.coerceAtMost(54f)}pt;") }
            first?.takeIf { it != 0f }?.let { css.append("text-indent:${it.coerceIn(-36f, 36f)}pt;") }
            pp.before?.let { css.append("margin-top:${it.coerceAtMost(24f)}pt;") }
            pp.after?.let { css.append("margin-bottom:${it.coerceAtMost(24f)}pt;") }
            // Word's line spacing is relative to the font's own (tall) line; CSS's to the font size.
            pp.line?.let { css.append("line-height:${fmt((it * 1.4f).coerceIn(1.3f, 3f))};") }
            val style = if (css.isNotEmpty()) " style=\"$css\"" else ""
            // A heading whose style sets its own size: the runs carry it, so the tag must not add more.
            val cls = if (level != null && styles.run(para.style, null).size != null) " class=\"s\"" else ""
            val text = if (label != null) OfficeHtml.escape(label) + "&ensp;" + content else content
            target.append("<$tag$cls$style>$text</$tag>")
        }

        private fun styled(text: String): String {
            val r = run.effective ?: RProps().inherit(run.direct)
                .inherit(styles.run(paras.lastOrNull()?.style, run.style)).also { run.effective = it }
            // Khmer is a "complex script": Word uses the *Cs size, bold, italic and font for it
            // (Bold in Word sets both; a plain w:b does not make Khmer bold there either).
            val cs = DocxProps.isComplex(text)
            val bold = (if (cs) r.boldCs else r.bold) == true
            val italic = (if (cs) r.italicCs else r.italic) == true
            val size = if (cs) r.sizeCs ?: r.size else r.size
            val base = if (cs) baseSizeCs else baseSize
            var html = OfficeHtml.escape(text)
            val css = StringBuilder()
            r.color?.takeIf { it.isNotEmpty() && !it.equals("000000", true) }?.let { css.append("color:#$it;") }
            // Relative to the document's normal size, so "normal" text stays the phone's reading size.
            size?.takeIf { it in 6f..72f && it != base }?.let { css.append("font-size:${fmt(it / base)}em;") }
            DocxProps.cssFamily(if (cs) r.fontCs ?: r.font else r.font)?.let { css.append("font-family:$it;") }
            r.highlight?.takeIf { it.isNotEmpty() }?.let { css.append("background:$it;") }
            if (bold) html = "<b>$html</b>"
            if (italic) html = "<i>$html</i>"
            if (r.underline == true) html = "<u>$html</u>"
            if (r.strike == true) html = "<s>$html</s>"
            if (r.vert == "superscript") html = "<sup>$html</sup>"
            if (r.vert == "subscript") html = "<sub>$html</sub>"
            return if (css.isNotEmpty()) "<span style=\"$css\">$html</span>" else html
        }

        private fun fmt(v: Float) = "%.3f".format(Locale.US, v).trimEnd('0').trimEnd('.')

        private fun image(relId: String?) {
            val target = relId?.let { rels[it] } ?: return
            val path = OfficeHtml.resolve("word/", target)
            val entry = zip.getEntry(path) ?: return
            val mime = OfficeHtml.imageMime(path) ?: return
            val budget = MAX_IMAGE_BYTES - imageBytes
            if (budget <= 0 || entry.size > budget) return
            // entry.size can be -1 or wrong: read with a hard cap instead of trusting it.
            val bytes = zip.getInputStream(entry).use { OfficeHtml.readCapped(it, budget) } ?: return
            imageBytes += bytes.size
            val data = Base64.encodeToString(bytes, Base64.NO_WRAP)
            (para() ?: sink()).append("<img src=\"data:$mime;base64,$data\">")
        }

        private fun XmlPullParser.attr(name: String): String? = getAttributeValue(null, name)

        companion object {
            val HEX = Regex("[0-9A-Fa-f]{6}")
        }
    }

    private const val DOC_CSS = """
        body{background:#e9e9ee;margin:0;padding:10px}
        .doc{background:#fff;color:#111;padding:18px 16px;border-radius:6px;box-shadow:0 1px 3px rgba(0,0,0,.2)}
        p{margin:0 0 .5em 0;line-height:1.55} p.e{margin:0;line-height:1} p.li{padding-left:1.1em;text-indent:-1.1em}
        h1{font-size:1.6em} h2{font-size:1.35em} h3{font-size:1.2em} h4,h5,h6{font-size:1.05em}
        h1,h2,h3,h4,h5,h6{margin:.6em 0 .4em;line-height:1.45}
        h1.s,h2.s,h3.s,h4.s,h5.s,h6.s{font-size:1em;font-weight:normal}
        img{max-width:100%;height:auto}
        .tw{overflow-x:auto;margin:.6em 0} table{border-collapse:collapse;width:100%}
        td{border:1px solid #b9b9c0;padding:5px 7px;vertical-align:top} td p,td h2,td h3{margin:0}
        table.nb td{border:0;padding:3px 6px}
        hr{border:0;border-top:1px dashed #bbb;margin:1em 0}
    """
}
