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
        val truncated = zip.getInputStream(entry).use { Converter(zip, rels, body).run(it) }
        return OfficeHtml.Result(OfficeHtml.page(body.toString(), DOC_CSS), truncated)
    }

    private class Para {
        val html = StringBuilder()
        var style = ""
        var align = ""
        var list = false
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

    private class Converter(val zip: ZipFile, val rels: Map<String, String>, val out: StringBuilder) {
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
                        "w:numPr" -> if (inPPr) paras.lastOrNull()?.list = true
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
            val style = if (para.align.isNotEmpty()) " style=\"text-align:${para.align}\"" else ""
            val content = para.html.toString()
            val target = sink()
            when {
                content.isBlank() && cellStart.isEmpty() -> target.append("<p class=\"e\">&nbsp;</p>")
                content.isBlank() -> {}
                para.list -> target.append("<p class=\"li\"$style>•&ensp;$content</p>")
                else -> target.append("<$tag$style>$content</$tag>")
            }
        }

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
            if (run.sizePt in 6f..72f) css.append("font-size:${run.sizePt / 11f}em;")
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
        .tw{overflow-x:auto;margin:.5em 0} table{border-collapse:collapse}
        td{border:1px solid #999;padding:4px 6px;vertical-align:top} td p{margin:0}
        hr{border:0;border-top:1px dashed #bbb;margin:1em 0}
    """
}
