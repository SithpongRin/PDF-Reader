package com.sithpong.pdfreader.office

import org.xmlpull.v1.XmlPullParser
import java.util.zip.ZipFile

/** Paragraph properties (null = not set here, inherit). */
internal class PProps {
    var align: String? = null
    var left: Float? = null       // pt
    var firstLine: Float? = null  // pt, negative = hanging
    var before: Float? = null     // pt
    var after: Float? = null      // pt
    var line: Float? = null       // multiplier
    var numId: String? = null
    var ilvl: Int? = null
    var outline: Int? = null      // 0 = Heading 1 …

    /** Fills every unset value from [o] (so: direct formatting first, then styles, then defaults). */
    fun inherit(o: PProps): PProps {
        if (align == null) align = o.align
        if (left == null) left = o.left
        if (firstLine == null) firstLine = o.firstLine
        if (before == null) before = o.before
        if (after == null) after = o.after
        if (line == null) line = o.line
        if (numId == null) numId = o.numId
        if (ilvl == null) ilvl = o.ilvl
        if (outline == null) outline = o.outline
        return this
    }
}

/** Run (character) properties. *Cs values are the ones Word uses for complex scripts such as Khmer. */
internal class RProps {
    var bold: Boolean? = null
    var boldCs: Boolean? = null
    var italic: Boolean? = null
    var italicCs: Boolean? = null
    var underline: Boolean? = null
    var strike: Boolean? = null
    var color: String? = null
    var size: Float? = null
    var sizeCs: Float? = null
    var font: String? = null
    var fontCs: String? = null
    var highlight: String? = null
    var vert: String? = null

    fun inherit(o: RProps): RProps {
        if (bold == null) bold = o.bold
        if (boldCs == null) boldCs = o.boldCs
        if (italic == null) italic = o.italic
        if (italicCs == null) italicCs = o.italicCs
        if (underline == null) underline = o.underline
        if (strike == null) strike = o.strike
        if (color == null) color = o.color
        if (size == null) size = o.size
        if (sizeCs == null) sizeCs = o.sizeCs
        if (font == null) font = o.font
        if (fontCs == null) fontCs = o.fontCs
        if (highlight == null) highlight = o.highlight
        if (vert == null) vert = o.vert
        return this
    }
}

/** Reads paragraph / run property elements; shared by styles.xml and document.xml. */
internal object DocxProps {
    private val HEX = Regex("[0-9A-Fa-f]{6}")

    /** OOXML ST_HighlightColor -> CSS colour (only known names, no raw text in CSS). */
    private val HIGHLIGHTS = mapOf(
        "yellow" to "#ffff00", "green" to "#00ff00", "cyan" to "#00ffff", "magenta" to "#ff00ff",
        "blue" to "#0000ff", "red" to "#ff0000", "darkBlue" to "#000080", "darkCyan" to "#008080",
        "darkGreen" to "#008000", "darkMagenta" to "#800080", "darkRed" to "#800000",
        "darkYellow" to "#808000", "darkGray" to "#808080", "lightGray" to "#c0c0c0", "black" to "#000000",
        "white" to "#ffffff",
    )

    private fun XmlPullParser.attr(n: String): String? = getAttributeValue(null, n)
    private fun XmlPullParser.twips(n: String): Float? = attr(n)?.toFloatOrNull()?.div(20f)
    /** <w:b/> = on; w:val="0"/"false"/"none" = off. */
    private fun XmlPullParser.on(): Boolean = attr("w:val").let { it == null || (it != "0" && it != "false" && it != "none") }

    /** Handles one start tag inside <w:pPr> (not its <w:rPr>). Returns false if it isn't a paragraph property. */
    fun readP(p: XmlPullParser, t: PProps): Boolean {
        when (p.name) {
            "w:jc" -> t.align = when (p.attr("w:val")) {
                "center" -> "center"
                "right", "end" -> "right"
                "both", "distribute" -> "justify"
                else -> "left"
            }
            "w:spacing" -> {
                p.twips("w:before")?.let { t.before = it }
                p.twips("w:after")?.let { t.after = it }
                val line = p.attr("w:line")?.toFloatOrNull()
                val rule = p.attr("w:lineRule")
                if (line != null && (rule == null || rule == "auto")) t.line = line / 240f
            }
            "w:ind" -> {
                (p.twips("w:left") ?: p.twips("w:start"))?.let { t.left = it }
                p.twips("w:firstLine")?.let { t.firstLine = it }
                p.twips("w:hanging")?.let { t.firstLine = -it }
            }
            "w:numId" -> t.numId = p.attr("w:val")
            "w:ilvl" -> t.ilvl = p.attr("w:val")?.toIntOrNull()
            "w:outlineLvl" -> t.outline = p.attr("w:val")?.toIntOrNull()
            else -> return false
        }
        return true
    }

    /** Handles one start tag inside a <w:rPr>. */
    fun readR(p: XmlPullParser, t: RProps): Boolean {
        when (p.name) {
            "w:b" -> t.bold = p.on()
            "w:bCs" -> t.boldCs = p.on()
            "w:i" -> t.italic = p.on()
            "w:iCs" -> t.italicCs = p.on()
            "w:u" -> t.underline = p.attr("w:val") != "none"
            "w:strike", "w:dstrike" -> t.strike = p.on()
            "w:color" -> t.color = p.attr("w:val")?.takeIf { it.matches(HEX) } ?: ""
            "w:sz" -> p.attr("w:val")?.toFloatOrNull()?.let { t.size = it / 2f }
            "w:szCs" -> p.attr("w:val")?.toFloatOrNull()?.let { t.sizeCs = it / 2f }
            "w:rFonts" -> {
                (p.attr("w:ascii") ?: p.attr("w:hAnsi"))?.let { t.font = it }
                p.attr("w:cs")?.let { t.fontCs = it }
            }
            "w:highlight" -> t.highlight = HIGHLIGHTS[p.attr("w:val")] ?: ""
            "w:vertAlign" -> t.vert = p.attr("w:val") ?: ""
            else -> return false
        }
        return true
    }

    /**
     * Maps a Word font to a generic CSS family, or null for the normal sans-serif.
     * Only fixed strings are returned, never the font name itself.
     */
    fun cssFamily(font: String?): String? {
        val f = font?.lowercase() ?: return null
        return when {
            "muol" in f || "moul" in f -> "'Noto Serif Khmer',serif" // Khmer title fonts
            listOf("times", "cambria", "georgia", "garamond", "antiqua", "serif", "palatino", "batang").any { it in f } &&
                "sans" !in f -> "serif"
            listOf("courier", "consolas", "mono", "menlo").any { it in f } -> "monospace"
            else -> null
        }
    }

    fun isComplex(text: String): Boolean = text.any { it in 'ក'..'៿' || it in '᧠'..'᧿' }
}

/**
 * word/styles.xml: document defaults, paragraph / character / table styles with "based on"
 * inheritance, so text looks like it does in Word (Title, Heading, Normal spacing, Khmer sizes…).
 */
internal class DocxStyles(zip: ZipFile?) {

    private class Style(val type: String) {
        var name = ""
        var basedOn: String? = null
        val p = PProps()
        val r = RProps()
        var borders: Boolean? = null // table styles: visible borders?
    }

    private val styles = HashMap<String, Style>()
    private val defaultP = PProps()
    private val defaultR = RProps()
    private var defaultParaStyle: String? = null
    private var defaultTableStyle: String? = null
    private val pCache = HashMap<String, PProps>()
    private val rCache = HashMap<String, RProps>()

    init {
        zip?.getEntry("word/styles.xml")?.let { e -> runCatching { zip.getInputStream(e).use { parse(OfficeHtml.newParser(it)) } } }
    }

    private fun parse(p: XmlPullParser) {
        var style: Style? = null
        var inPDefault = false
        var inRDefault = false
        var inPPr = false
        var inRPr = false
        var borders: BorderReader? = null
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType == XmlPullParser.START_TAG) {
                when (p.name) {
                    "w:pPrDefault" -> inPDefault = true
                    "w:rPrDefault" -> inRDefault = true
                    "w:style" -> {
                        val id = p.getAttributeValue(null, "w:styleId") ?: ""
                        val type = p.getAttributeValue(null, "w:type") ?: "paragraph"
                        style = Style(type).also { if (id.isNotEmpty()) styles[id] = it }
                        if (p.getAttributeValue(null, "w:default") == "1") {
                            if (type == "paragraph") defaultParaStyle = id
                            if (type == "table") defaultTableStyle = id
                        }
                    }
                    "w:name" -> style?.name = p.getAttributeValue(null, "w:val")?.lowercase() ?: ""
                    "w:basedOn" -> style?.basedOn = p.getAttributeValue(null, "w:val")
                    "w:pPr" -> inPPr = true
                    "w:rPr" -> inRPr = true
                    "w:tblBorders" -> borders = BorderReader()
                    // Conditional parts of table styles (first row, banding…) are not used.
                    "w:tblStylePr" -> skip(p)
                    else -> when {
                        borders != null -> borders.read(p)
                        inRPr -> DocxProps.readR(p, if (style != null) style.r else defaultR)
                        inPPr -> DocxProps.readP(p, if (style != null) style.p else defaultP)
                    }
                }
            } else if (p.eventType == XmlPullParser.END_TAG) {
                when (p.name) {
                    "w:pPrDefault" -> inPDefault = false
                    "w:rPrDefault" -> inRDefault = false
                    "w:style" -> style = null
                    "w:pPr" -> inPPr = false
                    "w:rPr" -> inRPr = false
                    "w:tblBorders" -> { style?.borders = borders?.visible; borders = null }
                }
            }
            // Defaults are only read inside <w:docDefaults>; outside a style nothing else is.
            if (style == null && !inPDefault && !inRDefault) { inPPr = false; inRPr = false }
        }
    }

    private fun skip(p: XmlPullParser) {
        val depth = p.depth
        while (!(p.next() == XmlPullParser.END_TAG && p.depth == depth)) {
            if (p.eventType == XmlPullParser.END_DOCUMENT) return
        }
    }

    private fun chain(id: String?): List<Style> {
        val out = ArrayList<Style>()
        var cur = id
        while (cur != null && out.size < 20) {
            val s = styles[cur] ?: break
            out.add(s)
            cur = s.basedOn
        }
        return out
    }

    /** Paragraph properties of a paragraph style, including its parents and the defaults. */
    fun para(styleId: String?): PProps {
        val id = styleId ?: defaultParaStyle ?: ""
        return pCache.getOrPut(id) {
            val r = PProps()
            chain(id).forEach { r.inherit(it.p) }
            r.inherit(defaultP)
        }
    }

    /** Run properties from character style, then paragraph style, then the defaults. */
    fun run(paraStyle: String?, charStyle: String?): RProps {
        val pid = paraStyle ?: defaultParaStyle ?: ""
        return rCache.getOrPut("$pid|${charStyle ?: ""}") {
            val r = RProps()
            chain(charStyle).forEach { r.inherit(it.r) }
            chain(pid).forEach { r.inherit(it.r) }
            r.inherit(defaultR)
        }
    }

    /** Heading level: 0 for Title, 1..6 for Heading 1..6, null for normal text. */
    fun headingLevel(styleId: String?, direct: PProps): Int? {
        direct.outline?.let { return if (it in 0..5) it + 1 else null }
        for (s in chain(styleId)) {
            if (s.name == "title") return 0
            Regex("""^heading (\d)$""").find(s.name)?.let { return it.groupValues[1].toInt().coerceIn(1, 6) }
            s.p.outline?.let { return if (it in 0..5) it + 1 else null }
        }
        return null
    }

    /** Table style borders: true / false if the style (or a parent) says, else null. */
    fun tableBorders(styleId: String?): Boolean? = chain(styleId ?: defaultTableStyle).firstNotNullOfOrNull { it.borders }

    /** Collects <w:top w:val="single"/> etc. inside a borders element. */
    class BorderReader {
        var visible: Boolean? = null
        fun read(p: XmlPullParser) {
            if (p.name !in SIDES) return
            val v = p.getAttributeValue(null, "w:val") ?: return
            val shown = v != "nil" && v != "none"
            visible = (visible ?: false) || shown
        }
        private companion object {
            val SIDES = setOf("w:top", "w:left", "w:bottom", "w:right", "w:start", "w:end", "w:insideH", "w:insideV")
        }
    }
}
