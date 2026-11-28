package com.sithpong.pdfreader.office

import org.xmlpull.v1.XmlPullParser
import java.util.zip.ZipFile

/**
 * Word list numbering (word/numbering.xml): turns a paragraph's numId + level into its label,
 * e.g. "1.", "a)", "iv.", "•", counting like Word does (deeper levels restart).
 */
internal class DocxNumbering(zip: ZipFile) {

    private class Level(var format: String = "decimal", var text: String = "%1.", var start: Int = 1)

    private val abstracts = HashMap<String, HashMap<Int, Level>>()
    private val nums = HashMap<String, String>()          // numId -> abstractNumId
    private val counters = HashMap<String, IntArray>()    // numId -> current value per level

    init {
        zip.getEntry("word/numbering.xml")?.let { entry ->
            zip.getInputStream(entry).use { input ->
                val p = OfficeHtml.newParser(input)
                var abstractId: String? = null
                var level: Level? = null
                var numId: String? = null
                while (p.next() != XmlPullParser.END_DOCUMENT) {
                    if (p.eventType == XmlPullParser.START_TAG) {
                        val v = p.getAttributeValue(null, "w:val")
                        when (p.name) {
                            "w:abstractNum" -> abstractId = p.getAttributeValue(null, "w:abstractNumId")
                            "w:lvl" -> if (abstractId != null) {
                                val ilvl = p.getAttributeValue(null, "w:ilvl")?.toIntOrNull() ?: 0
                                level = Level().also { abstracts.getOrPut(abstractId!!) { HashMap() }[ilvl] = it }
                            }
                            "w:start" -> level?.start = v?.toIntOrNull() ?: 1
                            "w:numFmt" -> level?.format = v ?: "decimal"
                            "w:lvlText" -> level?.text = v ?: ""
                            "w:num" -> numId = p.getAttributeValue(null, "w:numId")
                            "w:abstractNumId" -> if (numId != null && v != null) nums[numId!!] = v
                        }
                    } else if (p.eventType == XmlPullParser.END_TAG) {
                        when (p.name) {
                            "w:lvl" -> level = null
                            "w:abstractNum" -> abstractId = null
                            "w:num" -> numId = null
                        }
                    }
                }
            }
        }
    }

    /** Next label for a paragraph in list [numId] at [ilvl]; null if it isn't a real list. */
    fun next(numId: String, ilvl: Int): String? {
        if (numId == "0") return null
        val levels = abstracts[nums[numId] ?: return "•"] ?: return "•"
        val lvl = levels[ilvl] ?: return "•"
        val c = counters.getOrPut(numId) { IntArray(9) { Int.MIN_VALUE } }
        val i = ilvl.coerceIn(0, 8)
        c[i] = if (c[i] == Int.MIN_VALUE) lvl.start else c[i] + 1
        for (d in i + 1 until 9) c[d] = Int.MIN_VALUE // deeper levels start again
        return when (lvl.format) {
            "bullet" -> bullet(lvl.text)
            "none" -> lvl.text.replace(Regex("%\\d"), "").ifBlank { null }
            else -> Regex("%(\\d)").replace(lvl.text) { m ->
                val k = (m.groupValues[1].toInt() - 1).coerceIn(0, 8)
                val l = levels[k] ?: lvl
                val n = if (c[k] == Int.MIN_VALUE) l.start else c[k]
                format(n, l.format)
            }
        }
    }

    private fun bullet(text: String): String = when (text.firstOrNull()) {
        null -> "•"
        '', '·', '' -> "•"
        'o' -> "◦"
        '', '' -> "▪"
        '', '' -> "➢"
        '' -> "❖"
        '' -> "✓"
        '-', '–', '•', '◦', '▪', '■', '●', '○', '➢', '✓', '*' -> text.first().toString()
        else -> if (text.first().code in 0xF000..0xF0FF) "•" else text.first().toString()
    }

    private fun format(n: Int, fmt: String): String = when (fmt) {
        "lowerLetter" -> letters(n).lowercase()
        "upperLetter" -> letters(n)
        "lowerRoman" -> roman(n).lowercase()
        "upperRoman" -> roman(n)
        "decimalZero" -> if (n < 10) "0$n" else n.toString()
        else -> n.toString()
    }

    private fun letters(n: Int): String {
        if (n <= 0) return n.toString()
        val ch = 'A' + (n - 1) % 26
        return ch.toString().repeat((n - 1) / 26 + 1) // Word style: Z, AA, BB, …
    }

    private fun roman(n: Int): String {
        if (n <= 0 || n >= 4000) return n.toString()
        val vals = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val syms = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var x = n
        val sb = StringBuilder()
        for (i in vals.indices) while (x >= vals[i]) { sb.append(syms[i]); x -= vals[i] }
        return sb.toString()
    }
}
