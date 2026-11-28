package com.sithpong.pdfreader.office

import android.util.Base64
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Converts a Word .docx file into simple HTML: paragraphs, headings, bold/italic/underline,
 * colours, sizes, alignment, lists (as bullets), tables (with merged columns), images and text boxes.
 */
object DocxToHtml {

    private const val MAX_HTML = 6_000_000
    private const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

    fun convert(zip: ZipFile): OfficeHtml.Result {
        val rels = OfficeHtml.readRels(zip, "word/_rels/document.xml.rels")
        val entry = zip.getEntry("word/document.xml") ?: throw IllegalArgumentException("Not a Word document")
        val body = StringBuilder()
        val numbering = runCatching { DocxNumbering(zip) }.getOrNull()
        val baseSize = runCatching { defaultFontSize(zip) }.getOrNull() ?: 11f
        val truncated = zip.getInputStream(entry).use { Converter(zip, rels, body, numbering, baseSize).run(it) }
        return OfficeHtml.Result(OfficeHtml.page(body.toString(), DOC_CSS), truncated)
    }

    /** Document's normal text size in pt (docDefaults, else the "Normal" style), so sizes are relative to it. */
    private fun defaultFontSize(zip: ZipFile): Float? {
        val entry = zip.getEntry("word/styles.xml") ?: return null
        var defaults: Float? = null
        var normal: Float? = null
        zip.getInputStream(entry).use { input ->
            val p = OfficeHtml.newParser(input)
            var inDefaults = false
            var inNormal = false
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG) when (p.name) {
                    "w:rPrDefault" -> inDefaults = true
                    "w:style" -> inNormal = p.getAttributeValue(null, "w:styleId") == "Normal"
                    "w:sz" -> {
                        val pt = p.getAttributeValue(null, "w:val")?.toFloatOrNull()?.div(2f)
                        if (inDefaults && defaults == null) defaults = pt
                        if (inNormal && normal == null) normal = pt
                    }
                } else if (p.eventType == XmlPullParser.END_TAG) when (p.name) {
                    "w:rPrDefault" -> inDefaults = false
                    "w:style" -> inNormal = false
                }
            }
        }
        return (normal ?: defaults)?.takeIf { it in 6f..40f }
    }

    private class Para {
        val html = StringBuilder()
        var style = ""
        var align = ""
        var numId: String? = null
        var ilvl = 0
        var left: Float? = null       // pt
        var firstLine: Float? = null  // pt, negative = hanging
        var before: Float? = null     // pt
        var after: Float? = null      // pt
        var line: Float? = null       // line height multiplier
    }

    private class Run {
        var bold = false
        var italic = false
        var underline = false
        var strike = false
        var color = ""
        var sizePt = 0f
        var highlight = ""
        var vert = ""
    }

    private class Converter(
        val zip: ZipFile,
        val rels: Map<String, String>,
        val out: StringBuilder,
        val numbering: DocxNumbering?,
        val baseSize: Float,
    ) {
        private var inTcPr = false
        private val paras = ArrayDeque<Para>()
        // Runs can nest (a text box inside a run contains its own runs), so keep a stack.
        private val runs = ArrayDeque<Run>()
        private val run: Run get() = runs.last()
        private val inRun: Boolean get() = runs.isNotEmpty()
        private var inPPr = false
        private var inRPr = false
        private var inText = false
        private val cellStart = ArrayDeque<Int>()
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
                        "w:tbl" -> sink().append("<div class=\"tw\"><table>")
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
                        "w:pStyle" -> if (inPPr) paras.lastOrNull()?.style = p.attr("w:val") ?: ""
                        "w:jc" -> if (inPPr && !inRPr) paras.lastOrNull()?.align = when (p.attr("w:val")) {
                            "center" -> "center"
                            "right", "end" -> "right"
                            "both", "distribute" -> "justify"
                            else -> ""
                        }
                        "w:numId" -> if (inPPr) paras.lastOrNull()?.numId = p.attr("w:val")
                        "w:ilvl" -> if (inPPr) paras.lastOrNull()?.ilvl = p.attr("w:val")?.toIntOrNull() ?: 0
                        "w:spacing" -> if (inPPr && !inRPr) paras.lastOrNull()?.let { para ->
                            p.twips("w:before")?.let { para.before = it }
                            p.twips("w:after")?.let { para.after = it }
                            val line = p.attr("w:line")?.toFloatOrNull()
                            val rule = p.attr("w:lineRule")
                            if (line != null && (rule == null || rule == "auto")) para.line = line / 240f
                        }
                        "w:ind" -> if (inPPr && !inRPr) paras.lastOrNull()?.let { para ->
                            (p.twips("w:left") ?: p.twips("w:start"))?.let { para.left = it }
                            p.twips("w:firstLine")?.let { para.firstLine = it }
                            p.twips("w:hanging")?.let { para.firstLine = -it }
                        }
                        "w:tcPr" -> inTcPr = true
                        // Cell background colour (validated hex only).
                        "w:shd" -> if (inTcPr) cellStart.lastOrNull()?.let { pos ->
                            p.attr("w:fill")?.takeIf { it.matches(HEX) && !it.equals("FFFFFF", true) }?.let {
                                sink().insert(pos + 3, " style=\"background:#$it\"")
                            }
                        }
                        "w:r" -> runs.addLast(Run())
                        "w:rPr" -> inRPr = true
                        "w:b" -> if (inRun && inRPr) run.bold = p.on()
                        "w:i" -> if (inRun && inRPr) run.italic = p.on()
                        "w:u" -> if (inRun && inRPr) run.underline = p.attr("w:val") != "none"
                        "w:strike", "w:dstrike" -> if (inRun && inRPr) run.strike = p.on()
                        "w:color" -> if (inRun && inRPr) run.color = p.attr("w:val")?.takeIf { it.matches(HEX) } ?: ""
                        "w:sz" -> if (inRun && inRPr) run.sizePt = (p.attr("w:val")?.toFloatOrNull() ?: 0f) / 2f
                        // Only known OOXML highlight names, mapped to fixed colours (no raw text in CSS).
                        "w:highlight" -> if (inRun && inRPr) run.highlight = HIGHLIGHTS[p.attr("w:val")] ?: ""
                        "w:vertAlign" -> if (inRun && inRPr) run.vert = p.attr("w:val") ?: ""
                        "w:t" -> inText = true
                        "w:tab" -> if (inRun) para()?.append("&emsp;")
                        "w:br", "w:cr" -> if (inRun) para()?.append(if (p.attr("w:type") == "page") "<hr>" else "<br>")
                        "a:blip" -> image(p.attr("r:embed"))
                        "v:imagedata" -> image(p.attr("r:id"))
                    }
                    XmlPullParser.TEXT -> if (inText && inRun) para()?.append(styled(p.text))
                    XmlPullParser.END_TAG -> when (p.name) {
                        "w:t" -> inText = false
                        "w:rPr" -> inRPr = false
                        "w:pPr" -> inPPr = false
                        "w:tcPr" -> inTcPr = false
                        "w:r" -> runs.removeLastOrNull()
                        "w:p" -> closeParagraph()
                        "w:tc" -> {
                            cellStart.removeLastOrNull()
                            sink().append("</td>")
                        }
                        "w:tr" -> sink().append("</tr>")
                        "w:tbl" -> sink().append("</table></div>")
                    }
                }
            }
            return false
        }

        private fun para(): StringBuilder? = paras.lastOrNull()?.html

        private fun closeParagraph() {
            val para = paras.removeLastOrNull() ?: return
            val tag = headingTag(para.style)
            val content = para.html.toString()
            val target = sink()
            if (content.isBlank()) {
                if (cellStart.isEmpty()) target.append("<p class=\"e\">&nbsp;</p>")
                return
            }
            // List label from Word's own numbering ("1.", "a)", "•" …).
            val label = para.numId?.let { numbering?.next(it, para.ilvl) ?: "•" }
            var left = para.left
            var first = para.firstLine
            if (label != null && left == null) {
                left = 18f * (para.ilvl + 1)
                first = -18f
            }
            val css = StringBuilder()
            if (para.align.isNotEmpty()) css.append("text-align:${para.align};")
            // Indents are capped so deep indents still fit a phone screen.
            left?.takeIf { it > 0f }?.let { css.append("margin-left:${it.coerceAtMost(54f)}pt;") }
            first?.takeIf { it != 0f }?.let { css.append("text-indent:${it.coerceIn(-36f, 36f)}pt;") }
            para.before?.let { css.append("margin-top:${it.coerceAtMost(24f)}pt;") }
            para.after?.let { css.append("margin-bottom:${it.coerceAtMost(24f)}pt;") }
            para.line?.let { css.append("line-height:${it.coerceIn(1f, 3f)};") }
            val style = if (css.isNotEmpty()) " style=\"$css\"" else ""
            val text = if (label != null) OfficeHtml.escape(label) + "&ensp;" + content else content
            target.append("<$tag$style>$text</$tag>")
        }

        /** Twips (1/20 pt) attribute as points. */
        private fun XmlPullParser.twips(name: String): Float? = attr(name)?.toFloatOrNull()?.div(20f)

        private fun headingTag(style: String): String {
            val s = style.lowercase()
            return when {
                s == "title" -> "h1"
                s.startsWith("heading") || s.startsWith("berschrift") -> {
                    val n = s.filter { it.isDigit() }.toIntOrNull() ?: 1
                    "h" + (n + 1).coerceIn(2, 6)
                }
                else -> "p"
            }
        }

        private fun styled(text: String): String {
            var html = OfficeHtml.escape(text)
            val css = StringBuilder()
            if (run.color.isNotEmpty()) css.append("color:#${run.color};")
            // Relative to the document's normal size, so "normal" text stays the phone's reading size.
            if (run.sizePt in 6f..72f && run.sizePt != baseSize) css.append("font-size:${run.sizePt / baseSize}em;")
            if (run.highlight.isNotEmpty()) css.append("background:${run.highlight};")
            if (run.bold) html = "<b>$html</b>"
            if (run.italic) html = "<i>$html</i>"
            if (run.underline) html = "<u>$html</u>"
            if (run.strike) html = "<s>$html</s>"
            if (run.vert == "superscript") html = "<sup>$html</sup>"
            if (run.vert == "subscript") html = "<sub>$html</sub>"
            return if (css.isNotEmpty()) "<span style=\"$css\">$html</span>" else html
        }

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

        /** <w:b/> means on; <w:b w:val="0"/> or "false" means off. */
        private fun XmlPullParser.on(): Boolean = attr("w:val").let { it == null || (it != "0" && it != "false") }

        companion object {
            val HEX = Regex("[0-9A-Fa-f]{6}")

            /** OOXML ST_HighlightColor -> CSS colour. */
            val HIGHLIGHTS = mapOf(
                "yellow" to "#ffff00", "green" to "#00ff00", "cyan" to "#00ffff", "magenta" to "#ff00ff",
                "blue" to "#0000ff", "red" to "#ff0000", "darkBlue" to "#000080", "darkCyan" to "#008080",
                "darkGreen" to "#008000", "darkMagenta" to "#800080", "darkRed" to "#800000",
                "darkYellow" to "#808000", "darkGray" to "#808080", "lightGray" to "#c0c0c0", "black" to "#000000",
                "white" to "#ffffff",
            )
        }
    }

    private const val DOC_CSS = """
        body{background:#e9e9ee;margin:0;padding:10px}
        .doc{background:#fff;color:#111;padding:18px 16px;border-radius:6px;box-shadow:0 1px 3px rgba(0,0,0,.2)}
        p{margin:0 0 .5em 0;line-height:1.55} p.e{margin:0;line-height:1} p.li{padding-left:1.1em;text-indent:-1.1em}
        h1{font-size:1.6em} h2{font-size:1.35em} h3{font-size:1.2em} h4,h5,h6{font-size:1.05em}
        h1,h2,h3,h4,h5,h6{margin:.6em 0 .4em}
        img{max-width:100%;height:auto}
        .tw{overflow-x:auto;margin:.6em 0} table{border-collapse:collapse;width:100%}
        td{border:1px solid #b9b9c0;padding:5px 7px;vertical-align:top} td p,td h2,td h3{margin:0}
        hr{border:0;border-top:1px dashed #bbb;margin:1em 0}
    """
}
